package com.aiotvlauncher.data.tmdb

import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.Http
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URLEncoder
import kotlin.math.ln

/**
 * TMDB 演职员详情与全部参演/主创作品。
 *
 * 通过 `/person/{id}?append_to_response=combined_credits` 一次拉取人物资料与电影/剧集全部作品，
 * 并过滤脱口秀/新闻访谈本人出镜、合并同一部作品的多重身份，结果按进程内缓存复用。
 */
object TmdbPerson {

    enum class SortMode { POPULAR, NEWEST }
    enum class WorkFilter { ALL, MOVIE, TV }

    data class Credit(
        val item: CmsApi.Item,
        val role: String,
        val isCrew: Boolean,
        val popularity: Double,
        val voteCount: Int,
        val releaseDate: String,
    )

    data class Profile(
        val personId: Int,
        val name: String,
        val avatar: String?,
        val department: String?,
        val birthday: String?,
        val placeOfBirth: String?,
        val biography: String?,
        val works: List<Credit>,
    )

    private val SELF_ROLE_PREFIXES = listOf(
        "self",
        "himself",
        "herself",
        "guest",
        "host",
        "本人",
        "嘉宾",
        "访谈",
    )

    private val cache = HashMap<String, Profile>()

    fun clear() = synchronized(cache) { cache.clear() }

    fun cached(person: CmsApi.Person): Profile? = synchronized(cache) {
        person.tmdbId?.takeIf { it > 0 }?.let { cache["id:$it"] }
            ?: person.name.trim().takeIf { it.isNotBlank() }?.let { cache["name:${it.lowercase()}"] }
    }

    suspend fun load(person: CmsApi.Person): Profile? {
        if (!Tmdb.hasKey()) return null
        cached(person)?.let { return it }

        val personId = person.tmdbId?.takeIf { it > 0 }
            ?: searchPersonId(person.name)
            ?: return null

        val url = buildUrl(
            "${Tmdb.apiBase()}/person/$personId",
            mapOf(
                "api_key" to Tmdb.apiKey,
                "language" to "zh-CN",
                "append_to_response" to "combined_credits",
            ),
        )
        val body = Http.getText(
            url,
            timeoutMs = 12_000,
            proxy = Tmdb.proxy.takeIf { it.isNotBlank() },
            totalBudgetMs = 15_000,
        )
        val profile = parseProfileJson(body, fallback = person, imageBase = Tmdb.imageBase())
        synchronized(cache) {
            cache["id:${profile.personId}"] = profile
            person.name.trim().takeIf { it.isNotBlank() }?.let {
                cache["name:${it.lowercase()}"] = profile
            }
            profile.name.trim().takeIf { it.isNotBlank() }?.let {
                cache["name:${it.lowercase()}"] = profile
            }
        }
        return profile
    }

    private suspend fun searchPersonId(name: String): Int? {
        val q = name.trim()
        if (q.isBlank()) return null
        val url = buildUrl(
            "${Tmdb.apiBase()}/search/person",
            mapOf(
                "api_key" to Tmdb.apiKey,
                "language" to "zh-CN",
                "include_adult" to "false",
                "query" to q,
            ),
        )
        val body = Http.getText(
            url,
            timeoutMs = 10_000,
            proxy = Tmdb.proxy.takeIf { it.isNotBlank() },
            totalBudgetMs = 12_000,
        )
        val root = JsonParser.parseString(body).asJsonObject
        val results = root.optArray("results") ?: return null
        var firstId: Int? = null
        for (el in results) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val id = obj.optInt("id")
            if (id <= 0) continue
            if (firstId == null) firstId = id
            val candidateName = obj.optStr("name").orEmpty().trim()
            if (candidateName.equals(q, ignoreCase = true)) return id
        }
        return firstId
    }

    internal fun parseProfileJson(
        json: String,
        fallback: CmsApi.Person? = null,
        imageBase: String = Tmdb.imageBase(),
    ): Profile {
        val root = JsonParser.parseString(json).asJsonObject
        val personId = root.optInt("id").takeIf { it > 0 } ?: (fallback?.tmdbId ?: 0)
        val name = root.optStr("name") ?: fallback?.name.orEmpty()
        val avatar = root.optStr("profile_path")?.let { "$imageBase/w342$it" } ?: fallback?.avatar
        val rawDept = root.optStr("known_for_department")
        val department = mapDepartment(rawDept)

        val credits = root.optObject("combined_credits")
        val merged = LinkedHashMap<String, Credit>()

        credits?.optArray("cast")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            if (o.optBool("adult")) return@forEach
            val mediaType = o.optStr("media_type") ?: return@forEach
            if (mediaType != "movie" && mediaType != "tv") return@forEach
            val id = o.optInt("id")
            if (id <= 0) return@forEach
            val isTv = mediaType == "tv"
            val title = (if (isTv) o.optStr("name") ?: o.optStr("title") else o.optStr("title") ?: o.optStr("name"))
                ?: return@forEach
            val character = o.optStr("character").orEmpty().trim()
            if (character.contains("archive footage", ignoreCase = true)) return@forEach

            if (isTv) {
                val genres = o.optArray("genre_ids")
                val isTalkOrNews = genres != null && genres.any { g ->
                    g.isJsonPrimitive && (g.asInt == 10767 || g.asInt == 10763)
                }
                if (isTalkOrNews && (character.isBlank() || isSelfRole(character))) return@forEach
            }

            val key = "$mediaType:$id"
            val candidate = buildCredit(o, id, isTv, title, character, isCrew = false, imageBase = imageBase)
            val existing = merged[key]
            if (existing == null) {
                merged[key] = candidate
            } else {
                merged[key] = mergeCast(existing, candidate)
            }
        }

        val allowWriting = rawDept == "Writing" || rawDept == "Directing"
        credits?.optArray("crew")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val o = el.asJsonObject
            if (o.optBool("adult")) return@forEach
            val mediaType = o.optStr("media_type") ?: return@forEach
            if (mediaType != "movie" && mediaType != "tv") return@forEach
            val id = o.optInt("id")
            if (id <= 0) return@forEach
            val job = o.optStr("job") ?: return@forEach
            val crewRole = when {
                job == "Director" || job == "Co-Director" -> "导演"
                job == "Creator" -> "主创"
                allowWriting && (job == "Screenplay" || job == "Writer") -> "编剧"
                else -> return@forEach
            }
            val isTv = mediaType == "tv"
            val title = (if (isTv) o.optStr("name") ?: o.optStr("title") else o.optStr("title") ?: o.optStr("name"))
                ?: return@forEach

            val key = "$mediaType:$id"
            val existing = merged[key]
            if (existing != null) {
                val updatedRole = when {
                    existing.role.isBlank() -> crewRole
                    crewRole == "导演" && !existing.role.contains("导演") -> "${existing.role} · 导演"
                    else -> existing.role
                }
                if (updatedRole != existing.role) {
                    merged[key] = existing.copy(role = updatedRole)
                }
            } else {
                merged[key] = buildCredit(o, id, isTv, title, crewRole, isCrew = true, imageBase = imageBase)
            }
        }

        return Profile(
            personId = personId,
            name = name,
            avatar = avatar,
            department = department,
            birthday = root.optStr("birthday"),
            placeOfBirth = root.optStr("place_of_birth"),
            biography = root.optStr("biography"),
            works = sortWorks(merged.values.toList(), SortMode.POPULAR),
        )
    }

    fun sortWorks(works: List<Credit>, mode: SortMode): List<Credit> = when (mode) {
        SortMode.POPULAR -> works.sortedWith(
            compareByDescending<Credit> { it.item.pic != null }
                .thenByDescending { popularScore(it) }
                .thenByDescending { it.releaseDate },
        )

        SortMode.NEWEST -> works.sortedWith(
            compareByDescending<Credit> { it.releaseDate.isNotBlank() }
                .thenByDescending { it.releaseDate }
                .thenByDescending { it.popularity },
        )
    }

    private fun popularScore(c: Credit): Double =
        c.popularity + ln((c.voteCount + 1).toDouble()) * 4.0 + (c.item.rating ?: 0.0)

    private fun buildCredit(
        o: JsonObject,
        id: Int,
        isTv: Boolean,
        title: String,
        role: String,
        isCrew: Boolean,
        imageBase: String,
    ): Credit {
        val posterPath = o.optStr("poster_path")
        val backdropPath = o.optStr("backdrop_path")
        val releaseDate = (if (isTv) o.optStr("first_air_date") else o.optStr("release_date")).orEmpty()
        val rating = o.optDouble("vote_average")
            .takeIf { it > 0 }
            ?.let { (it * 10).toInt() / 10.0 }
        val item = CmsApi.Item(
            id = "tmdb:$id",
            name = title,
            pic = posterPath?.let { "$imageBase/w500$it" },
            remarks = null,
            year = releaseDate.take(4).ifBlank { null },
            area = null,
            typeName = if (isTv) "剧集" else "电影",
            desc = o.optStr("overview"),
            lines = emptyList(),
            rating = rating,
            backdrop = backdropPath?.let { "$imageBase/w1280$it" },
            tmdbId = id,
            isTv = isTv,
            ratingSource = if (rating != null) "TMDB" else null,
            tmdbRating = rating,
        )
        return Credit(
            item = item,
            role = role,
            isCrew = isCrew,
            popularity = o.optDouble("popularity"),
            voteCount = o.optInt("vote_count"),
            releaseDate = releaseDate,
        )
    }

    private fun mergeCast(existing: Credit, incoming: Credit): Credit {
        val mergedRoles = listOf(existing.role, incoming.role)
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
            .joinToString(" / ")
        return existing.copy(
            role = mergedRoles,
            popularity = maxOf(existing.popularity, incoming.popularity),
            voteCount = maxOf(existing.voteCount, incoming.voteCount),
            releaseDate = existing.releaseDate.ifBlank { incoming.releaseDate },
            item = existing.item.copy(
                pic = existing.item.pic ?: incoming.item.pic,
                backdrop = existing.item.backdrop ?: incoming.item.backdrop,
                desc = existing.item.desc ?: incoming.item.desc,
            ),
        )
    }

    private fun isSelfRole(character: String): Boolean {
        val lower = character.trim().lowercase()
        return SELF_ROLE_PREFIXES.any { prefix ->
            lower == prefix || lower.startsWith("$prefix ") || lower.startsWith("$prefix(") || lower.startsWith("$prefix（")
        }
    }

    private fun mapDepartment(raw: String?): String? = when (raw) {
        "Acting" -> "演员"
        "Directing" -> "导演"
        "Writing" -> "编剧"
        "Production" -> "制片"
        "Creator" -> "主创"
        else -> raw?.takeIf { it.isNotBlank() }
    }

    private fun buildUrl(base: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            k + "=" + URLEncoder.encode(v, "UTF-8")
        }
        return if (base.contains('?')) "$base&$query" else "$base?$query"
    }

    private fun JsonObject.optObject(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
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

    private fun JsonObject.optInt(key: String): Int {
        val el = get(key) ?: return 0
        return if (el.isJsonPrimitive) runCatching { el.asInt }.getOrDefault(0) else 0
    }

    private fun JsonObject.optDouble(key: String): Double {
        val el = get(key) ?: return 0.0
        return if (el.isJsonPrimitive) runCatching { el.asDouble }.getOrDefault(0.0) else 0.0
    }

    private fun JsonObject.optBool(key: String): Boolean {
        val el = get(key) ?: return false
        return if (el.isJsonPrimitive) runCatching { el.asBoolean }.getOrDefault(false) else false
    }
}
