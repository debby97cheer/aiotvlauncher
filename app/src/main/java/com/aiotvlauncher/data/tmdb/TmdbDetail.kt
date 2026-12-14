package com.aiotvlauncher.data.tmdb

import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.Http
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.json.JSONObject

/**
 * TMDB 详情（片长 / 类型 / 导演 / 演职员）。
 *
 * 首页只拿得到列表级字段（标题、海报、评分、简介），详情页要的「157 分钟」「导演：xxx」
 * 「演员与主创」得单独打一次 /movie|tv/{id}?append_to_response=credits。
 * 详情页每次进出都请求太浪费，这里做进程内缓存——同一部片子反复看不重复打网络。
 */
object TmdbDetail {

    data class Extra(
        val runtime: Int?,
        val genres: List<String>,
        val director: String?,
        val cast: List<CmsApi.Person>,
        val overview: String?,
        val backdrop: String?,
        val poster: String?,
        val seasons: List<CmsApi.TvSeason> = emptyList(),
    )

    private const val CAST_LIMIT = 12

    private val cache = HashMap<String, Extra?>()
    private val seasonCache = HashMap<String, List<CmsApi.TvEpisode>>()

    fun clear() {
        synchronized(cache) { cache.clear() }
        synchronized(seasonCache) { seasonCache.clear() }
    }

    fun cachedSeason(tmdbId: Int, seasonNumber: Int): List<CmsApi.TvEpisode>? =
        synchronized(seasonCache) { seasonCache["$tmdbId:$seasonNumber"] }

    suspend fun load(tmdbId: Int, isTv: Boolean): Extra? {
        // 没有用户自己的 key 就不打这次请求：带空 key 出去只会拿到 401
        if (!Tmdb.hasKey()) return null
        val key = "$isTv:$tmdbId"
        synchronized(cache) {
            if (cache.containsKey(key)) return cache[key]
        }

        val url = buildUrl(
            "${Tmdb.apiBase()}/${if (isTv) "tv" else "movie"}/$tmdbId",
            mapOf(
                "api_key" to Tmdb.apiKey,
                "language" to "zh-CN",
                "append_to_response" to "credits",
            ),
        )
        val extra = runCatching {
            val text = Http.getText(url, timeoutMs = 12_000, proxy = Tmdb.proxy.takeIf { it.isNotBlank() })
            val seasons = if (isTv) parseSeasonsJson(text) else emptyList()
            parse(JSONObject(text), isTv, seasons)
        }.getOrNull()

        if (extra != null) synchronized(cache) { cache[key] = extra }
        return extra
    }

    suspend fun loadSeason(tmdbId: Int, seasonNumber: Int): List<CmsApi.TvEpisode> {
        if (!Tmdb.hasKey() || tmdbId <= 0) return emptyList()
        cachedSeason(tmdbId, seasonNumber)?.let { return it }

        val url = buildUrl(
            "${Tmdb.apiBase()}/tv/$tmdbId/season/$seasonNumber",
            mapOf(
                "api_key" to Tmdb.apiKey,
                "language" to "zh-CN",
            ),
        )
        val episodes = runCatching {
            val text = Http.getText(
                url,
                timeoutMs = 12_000,
                proxy = Tmdb.proxy.takeIf { it.isNotBlank() },
                totalBudgetMs = 15_000,
            )
            parseSeasonEpisodesJson(text, fallbackSeason = seasonNumber)
        }.getOrDefault(emptyList())

        if (episodes.isNotEmpty()) {
            synchronized(seasonCache) { seasonCache["$tmdbId:$seasonNumber"] = episodes }
        }
        return episodes
    }

    private fun parse(
        root: JSONObject,
        isTv: Boolean,
        seasons: List<CmsApi.TvSeason> = emptyList(),
    ): Extra {
        val runtime = if (isTv) {
            root.optJSONArray("episode_run_time")?.let { arr ->
                if (arr.length() > 0) arr.optInt(0).takeIf { it > 0 } else null
            } ?: root.optJSONObject("last_episode_to_air")?.optInt("runtime")?.takeIf { it > 0 }
        } else {
            root.optInt("runtime", 0).takeIf { it > 0 }
        }

        val genres = buildList {
            root.optJSONArray("genres")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }

        val credits = root.optJSONObject("credits")

        val director = buildString {
            if (isTv) {
                // 剧集没有"导演"，用剧集主创（created_by）更贴切
                root.optJSONArray("created_by")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let {
                            if (isNotEmpty()) append("、")
                            append(it)
                        }
                    }
                }
            }
            if (isEmpty()) {
                credits?.optJSONArray("crew")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("job") == "Director") {
                            o.optString("name").takeIf { it.isNotBlank() }?.let {
                                if (isNotEmpty()) append("、")
                                append(it)
                            }
                        }
                    }
                }
            }
        }.ifBlank { null }

        val seenIds = HashSet<Int>()
        val seenNames = HashSet<String>()
        val cast = buildList {
            credits?.optJSONArray("cast")?.let { arr ->
                for (i in 0 until minOf(arr.length(), CAST_LIMIT)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val personId = o.optInt("id", 0).takeIf { it > 0 }
                    if (personId != null) seenIds.add(personId)
                    seenNames.add(name.trim().lowercase())
                    add(
                        CmsApi.Person(
                            name = name,
                            role = o.optString("character").takeIf { it.isNotBlank() } ?: "",
                            avatar = Tmdb.posterUrl(o.optString("profile_path").takeIf { it.isNotBlank() }, "w185"),
                            tmdbId = personId,
                        )
                    )
                }
            }

            // 补入至多 2 位不重复的主创 / 导演，让「演员与主创」列表也能直达导演全部作品
            var addedCrew = 0
            fun appendCrewPerson(o: JSONObject?, roleLabel: String) {
                if (o == null || addedCrew >= 2) return
                val name = o.optString("name").takeIf { it.isNotBlank() } ?: return
                val personId = o.optInt("id", 0).takeIf { it > 0 }
                val normName = name.trim().lowercase()
                if ((personId != null && !seenIds.add(personId)) || !seenNames.add(normName)) return
                add(
                    CmsApi.Person(
                        name = name,
                        role = roleLabel,
                        avatar = Tmdb.posterUrl(o.optString("profile_path").takeIf { it.isNotBlank() }, "w185"),
                        tmdbId = personId,
                    )
                )
                addedCrew++
            }
            if (isTv) {
                root.optJSONArray("created_by")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        appendCrewPerson(arr.optJSONObject(i), "主创")
                    }
                }
            }
            credits?.optJSONArray("crew")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("job") == "Director") {
                        appendCrewPerson(o, "导演")
                    }
                }
            }
        }

        return Extra(
            runtime = runtime,
            genres = genres,
            director = director,
            cast = cast,
            overview = root.optString("overview").takeIf { it.length > 12 },
            backdrop = Tmdb.backdropUrl(root.optString("backdrop_path").takeIf { it.isNotBlank() }),
            poster = Tmdb.posterUrl(root.optString("poster_path").takeIf { it.isNotBlank() }),
            seasons = seasons,
        )
    }

    internal fun parseSeasonsJson(
        json: String,
        imageBase: String = Tmdb.imageBase(),
    ): List<CmsApi.TvSeason> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.optArray("seasons") ?: return emptyList()
        val seasons = ArrayList<CmsApi.TvSeason>()
        for (i in 0 until arr.size()) {
            val el = arr.get(i)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val epCount = o.optInt("episode_count")
            val seasonNum = o.optInt("season_number", -1)
            if (epCount <= 0 || seasonNum < 0) continue
            val name = o.optStr("name") ?: if (seasonNum == 0) "特别篇" else "第${seasonNum}季"
            val poster = o.optStr("poster_path")?.let { "$imageBase/w500$it" }
            seasons += CmsApi.TvSeason(
                seasonNumber = seasonNum,
                name = name,
                episodeCount = epCount,
                airDate = o.optStr("air_date"),
                poster = poster,
            )
        }
        return seasons.sortedWith(compareBy<CmsApi.TvSeason> { it.seasonNumber == 0 }.thenBy { it.seasonNumber })
    }

    internal fun parseSeasonEpisodesJson(
        json: String,
        fallbackSeason: Int,
        imageBase: String = Tmdb.imageBase(),
    ): List<CmsApi.TvEpisode> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.optArray("episodes") ?: return emptyList()
        val episodes = ArrayList<CmsApi.TvEpisode>()
        for (i in 0 until arr.size()) {
            val el = arr.get(i)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val epNum = o.optInt("episode_number")
            if (epNum <= 0) continue
            val seasonNum = o.optInt("season_number", -1).takeIf { it >= 0 } ?: fallbackSeason
            val name = o.optStr("name") ?: "第 $epNum 集"
            val runtime = o.optInt("runtime").takeIf { it > 0 }
            val still = o.optStr("still_path")?.let { "$imageBase/w500$it" }
            val rating = o.optDouble("vote_average")
                .takeIf { it > 0 }
                ?.let { (it * 10).toInt() / 10.0 }
            episodes += CmsApi.TvEpisode(
                seasonNumber = seasonNum,
                episodeNumber = epNum,
                name = name,
                overview = o.optStr("overview"),
                runtime = runtime,
                airDate = o.optStr("air_date"),
                still = still,
                rating = rating,
            )
        }
        return episodes.sortedBy { it.episodeNumber }
    }

    private fun JsonObject.optArray(key: String): JsonArray? {
        val el = get(key) ?: return null
        return if (el.isJsonArray) el.asJsonArray else null
    }

    private fun JsonObject.optStr(key: String): String? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        return el.asString.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun JsonObject.optInt(key: String, default: Int = 0): Int {
        val el = get(key) ?: return default
        return if (el.isJsonPrimitive) runCatching { el.asInt }.getOrDefault(default) else default
    }

    private fun JsonObject.optDouble(key: String): Double {
        val el = get(key) ?: return 0.0
        return if (el.isJsonPrimitive) runCatching { el.asDouble }.getOrDefault(0.0) else 0.0
    }

    private fun buildUrl(base: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            k + "=" + java.net.URLEncoder.encode(v, "UTF-8")
        }
        return if (base.contains('?')) "$base&$query" else "$base?$query"
    }
}
