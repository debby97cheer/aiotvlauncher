package com.aiotvlauncher.data.tmdb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.ln

/**
 * 详情页内嵌背景预告片检索与直链解析。
 *
 * 全部走国内网络直连免登录源：
 * 1. **豆瓣官方预告**：`movie.douban.com/j/subject_suggest` + `m.douban.com/rexxar/api/v2/{movie|tv}/{id}/trailers`
 *    直接拿到官方片方 MP4（`vt1.doubanio.com` 直链），电影与剧集均适用；
 * 2. **猫眼电影预告**：`m.maoyan.com/apollo/ajax/search` + `m.maoyan.com/ajax/detailmovie`
 *    直接拿到腾讯云 VOD MP4（`vod.pipi.cn` 直链），对院线热片极稳；
 * 3. **B 站预告**：`BiliApi.search` + `resolveStream(qn = 64)` 720P 音视频合一 MP4，覆盖冷门剧与海外剧兜底。
 */
object TrailerFinder {

    data class Trailer(
        val id: String,
        val title: String,
        val cover: String?,
        val durationSec: Long,
        val sourceLabel: String = "B站",
        val bvid: String = "",
        val cid: Long = 0L,
        val directUrl: String? = null,
        val directHeaders: Map<String, String> = emptyMap(),
    )

    data class PlayableTrailer(
        val trailer: Trailer,
        val url: String,
        val headers: Map<String, String>,
    )

    private const val STREAM_TTL_MS = 30 * 60 * 1000L

    private const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1"

    internal val DOUBAN_VIDEO_HEADERS = mapOf(
        "User-Agent" to MOBILE_UA,
        "Referer" to "https://m.douban.com/",
    )

    internal val MAOYAN_VIDEO_HEADERS = mapOf(
        "User-Agent" to MOBILE_UA,
        "Referer" to "https://m.maoyan.com/",
    )

    private val NEGATIVE_KEYWORDS = listOf(
        "解说",
        "影评",
        "吐槽",
        "深度解析",
        "拉片",
        "reaction",
        "反应",
        "混剪",
        "盘点",
        "一口气看完",
        "分分钟看完",
        "剧透",
        "完整版",
        "全集",
        "剪辑",
    )

    private val TRAILER_KEYWORDS = listOf("预告", "trailer", "pv", "先导", "定档", "终极")
    private val OFFICIAL_KEYWORDS = listOf("官方", "正片预告", "首支", "终极", "定档", "先导", "中字")

    val httpClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val listCache = HashMap<String, List<Trailer>>()
    private val streamCache = HashMap<String, Pair<Long, BiliApi.BiliStream>>()

    fun clear() {
        synchronized(listCache) { listCache.clear() }
        synchronized(streamCache) { streamCache.clear() }
    }

    @Suppress("DEPRECATION")
    fun shouldAutoPlayTrailer(
        context: Context,
        mode: PlayerPrefs.DetailTrailerMode,
    ): Boolean {
        if (mode == PlayerPrefs.DetailTrailerMode.POSTER_ONLY) return false
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching mode == PlayerPrefs.DetailTrailerMode.ALWAYS_TRAILER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return@runCatching false
                val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
                val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                // 电视盒子开启 Clash/VPN 透明代理时，activeNetwork 会报 TRANSPORT_VPN 且不含 WIFI/ETHERNET；
                // 只要不是蜂窝移动流量（TRANSPORT_CELLULAR），就视为宽带/Wi-Fi 环境允许自动播预告。
                val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val isWifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    (isVpn && !isCellular)
                val unmetered = isVpn || !cm.isActiveNetworkMetered ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                evaluateNetworkPolicy(mode, connected, isWifiOrEth && unmetered)
            } else {
                val info = cm.activeNetworkInfo
                val connected = info != null && info.isConnected
                val isWifiOrEth = info != null && (
                    info.type == ConnectivityManager.TYPE_WIFI ||
                        info.type == ConnectivityManager.TYPE_ETHERNET
                    )
                evaluateNetworkPolicy(mode, connected, isWifiOrEth)
            }
        }.getOrDefault(false)
    }

    internal fun evaluateNetworkPolicy(
        mode: PlayerPrefs.DetailTrailerMode,
        connected: Boolean,
        unmeteredWifiOrEthernet: Boolean,
    ): Boolean = when (mode) {
        PlayerPrefs.DetailTrailerMode.POSTER_ONLY -> false
        PlayerPrefs.DetailTrailerMode.ALWAYS_TRAILER -> connected
        PlayerPrefs.DetailTrailerMode.AUTO_NETWORK -> connected && unmeteredWifiOrEthernet
    }

    suspend fun find(
        title: String,
        year: String? = null,
        isTv: Boolean = false,
        source: PlayerPrefs.TrailerSource = PlayerPrefs.trailerSource,
    ): List<Trailer> {
        val cleanTitle = cleanTitle(title)
        if (cleanTitle.length < 2) return emptyList()
        val key = "${cleanTitle.lowercase()}|${year.orEmpty()}|$isTv|${source.name}"
        synchronized(listCache) {
            listCache[key]?.let { return it }
        }

        val found = when (source) {
            PlayerPrefs.TrailerSource.DOUBAN -> findDouban(cleanTitle, year, isTv)
            PlayerPrefs.TrailerSource.MAOYAN -> findMaoyan(cleanTitle, year)
            PlayerPrefs.TrailerSource.BILI -> findBili(cleanTitle, year)
            PlayerPrefs.TrailerSource.AUTO -> {
                var list = findDouban(cleanTitle, year, isTv)
                if (list.isEmpty() && !isTv) {
                    list = findMaoyan(cleanTitle, year)
                }
                if (list.isEmpty()) {
                    list = findBili(cleanTitle, year)
                }
                list
            }
        }
        if (found.isNotEmpty()) {
            synchronized(listCache) { listCache[key] = found }
        }
        return found
    }

    private suspend fun findDouban(cleanTitle: String, year: String?, isTv: Boolean): List<Trailer> {
        val suggestUrl = "https://movie.douban.com/j/subject_suggest?q=${URLEncoder.encode(cleanTitle, "UTF-8")}"
        val suggestJson = runCatching {
            fetchDirectText(
                suggestUrl,
                mapOf(
                    "User-Agent" to MOBILE_UA,
                    "Referer" to "https://movie.douban.com/",
                    "Accept" to "application/json, text/plain, */*",
                ),
            )
        }.getOrNull() ?: return emptyList()

        val subjectId = parseDoubanSuggestIdJson(suggestJson, cleanTitle, year) ?: return emptyList()
        val kind = if (isTv) "tv" else "movie"
        val trailersUrl = "https://m.douban.com/rexxar/api/v2/$kind/$subjectId/trailers"
        val trailersJson = runCatching {
            fetchDirectText(
                trailersUrl,
                mapOf(
                    "User-Agent" to MOBILE_UA,
                    "Referer" to "https://m.douban.com/$kind/subject/$subjectId/",
                    "Accept" to "application/json, text/plain, */*",
                ),
            )
        }.getOrNull() ?: return emptyList()

        return parseDoubanTrailersJson(trailersJson)
    }

    private suspend fun findMaoyan(cleanTitle: String, year: String?): List<Trailer> {
        val searchUrl =
            "https://m.maoyan.com/apollo/ajax/search?kw=${URLEncoder.encode(cleanTitle, "UTF-8")}&cityId=1&stype=-1"
        val searchJson = runCatching {
            fetchDirectText(
                searchUrl,
                mapOf(
                    "User-Agent" to MOBILE_UA,
                    "Referer" to "https://m.maoyan.com/",
                    "Accept" to "application/json, text/plain, */*",
                ),
            )
        }.getOrNull() ?: return emptyList()

        val movieId = parseMaoyanSearchIdJson(searchJson, cleanTitle, year) ?: return emptyList()
        val detailUrl = "https://m.maoyan.com/ajax/detailmovie?movieId=$movieId"
        val detailJson = runCatching {
            fetchDirectText(
                detailUrl,
                mapOf(
                    "User-Agent" to MOBILE_UA,
                    "Referer" to "https://m.maoyan.com/",
                    "Accept" to "application/json, text/plain, */*",
                ),
            )
        }.getOrNull() ?: return emptyList()

        return parseMaoyanDetailTrailerJson(detailJson)
    }

    private suspend fun findBili(cleanTitle: String, year: String?): List<Trailer> {
        val firstRaw = runCatching { BiliApi.search("$cleanTitle 预告片") }.getOrDefault(emptyList())
        var ranked = rankTrailerCandidates(cleanTitle, year, firstRaw)
        if (ranked.isEmpty()) {
            val secondRaw = runCatching { BiliApi.search("$cleanTitle 预告") }.getOrDefault(emptyList())
            ranked = rankTrailerCandidates(cleanTitle, year, secondRaw)
        }
        return ranked
    }

    internal fun parseDoubanSuggestIdJson(json: String, title: String, year: String?): String? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("[")) return null
        val arr = JsonParser.parseString(trimmed).takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val normQuery = normalize(cleanTitle(title))
        if (normQuery.isEmpty()) return null
        val yearPrefix = year?.trim()?.take(4)

        var bestId: String? = null
        var bestScore = 0.0
        for (i in 0 until arr.size()) {
            val el = arr.get(i)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.optStr("id") ?: continue
            val candTitle = o.optStr("title") ?: continue
            val score = titleMatchScore(normQuery, normalize(candTitle)) +
                if (!yearPrefix.isNullOrBlank() && o.optStr("year")?.startsWith(yearPrefix) == true) 15.0 else 0.0
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return bestId?.takeIf { bestScore >= 50.0 }
    }

    internal fun parseDoubanTrailersJson(json: String, limit: Int = 6): List<Trailer> {
        val root = JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
        val arr = root.optArray("trailers") ?: return emptyList()

        data class ItemOrder(val priority: Int, val index: Int, val trailer: Trailer)

        val out = ArrayList<ItemOrder>()
        for (i in 0 until arr.size()) {
            val el = arr.get(i)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val videoUrl = o.optStr("video_url")?.takeIf { it.startsWith("http") } ?: continue
            val id = o.optStr("id") ?: "$i"
            val title = o.optStr("title") ?: "官方预告"
            val type = o.optStr("type").orEmpty()
            val cover = o.optStr("cover_url")?.takeIf { it.startsWith("http") }
            val durationSec = parseRuntimeSec(o.optStr("runtime"))
            val priority = if (type.equals("A", ignoreCase = true)) 0 else 1
            out += ItemOrder(
                priority = priority,
                index = i,
                trailer = Trailer(
                    id = "douban:$id",
                    title = title,
                    cover = cover,
                    durationSec = durationSec,
                    sourceLabel = "豆瓣",
                    directUrl = videoUrl,
                    directHeaders = DOUBAN_VIDEO_HEADERS,
                ),
            )
        }
        return out
            .sortedWith(compareBy<ItemOrder> { it.priority }.thenBy { it.index })
            .map { it.trailer }
            .distinctBy { it.directUrl }
            .take(limit)
    }

    internal fun parseMaoyanSearchIdJson(json: String, title: String, year: String?): String? {
        val root = JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val movies = root.optObject("movies") ?: return null
        val list = movies.optArray("list") ?: return null
        val normQuery = normalize(cleanTitle(title))
        if (normQuery.isEmpty()) return null
        val yearPrefix = year?.trim()?.take(4)

        var bestId: String? = null
        var bestScore = 0.0
        for (i in 0 until list.size()) {
            val el = list.get(i)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.optInt("id")
            if (id <= 0) continue
            val nm = o.optStr("nm") ?: continue
            val enm = o.optStr("enm").orEmpty()
            val nameScore = maxOf(
                titleMatchScore(normQuery, normalize(nm)),
                if (enm.isNotBlank()) titleMatchScore(normQuery, normalize(enm)) else 0.0,
            )
            if (nameScore <= 0.0) continue
            val pubDesc = o.optStr("pubDesc").orEmpty() + o.optStr("rt").orEmpty()
            val yearBonus = if (!yearPrefix.isNullOrBlank() && pubDesc.contains(yearPrefix)) 15.0 else 0.0
            val score = nameScore + yearBonus
            if (score > bestScore) {
                bestScore = score
                bestId = id.toString()
            }
        }
        return bestId?.takeIf { bestScore >= 50.0 }
    }

    internal fun parseMaoyanDetailTrailerJson(json: String): List<Trailer> {
        val root = JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
        val dm = root.optObject("detailMovie") ?: return emptyList()
        val vd = dm.optStr("vd")?.takeIf { it.startsWith("http") } ?: return emptyList()
        val mid = dm.optInt("id")
        val title = dm.optStr("videoName") ?: dm.optStr("nm")?.let { "$it 预告片" } ?: "官方预告片"
        val rawImg = dm.optStr("videoImg") ?: dm.optStr("img")
        val cover = rawImg?.replace("/w.h/", "/480.270/")?.takeIf { it.startsWith("http") }
        return listOf(
            Trailer(
                id = "maoyan:$mid",
                title = title,
                cover = cover,
                durationSec = 0L,
                sourceLabel = "猫眼",
                directUrl = vd,
                directHeaders = MAOYAN_VIDEO_HEADERS,
            )
        )
    }

    internal fun rankTrailerCandidates(
        title: String,
        year: String?,
        videos: List<BiliVideo>,
        limit: Int = 6,
    ): List<Trailer> {
        val cleanQuery = cleanTitle(title)
        val normQuery = normalize(cleanQuery)
        if (normQuery.isEmpty()) return emptyList()

        data class Scored(val score: Double, val trailer: Trailer)

        val scored = ArrayList<Scored>()
        for (v in videos) {
            if (v.bvid.isBlank()) continue
            if (v.durationSec !in 15L..600L) continue
            val candidateTitle = v.title.trim()
            if (candidateTitle.isBlank()) continue
            val lowerTitle = candidateTitle.lowercase()
            if (NEGATIVE_KEYWORDS.any { lowerTitle.contains(it) }) continue
            if (TRAILER_KEYWORDS.none { lowerTitle.contains(it) }) continue

            val normCandidate = normalize(candidateTitle)
            if (normCandidate.isEmpty()) continue
            val overlap = normQuery.count { it in normCandidate }.toDouble() / normQuery.length
            val containsMatch = normCandidate.contains(normQuery) ||
                (normCandidate.length >= 2 && normQuery.contains(normCandidate))
            if (!containsMatch && overlap < 0.65) continue

            var score = 0.0
            score += if (containsMatch) 40.0 else 20.0
            score += 35.0
            if (OFFICIAL_KEYWORDS.any { lowerTitle.contains(it) }) score += 25.0
            if (v.durationSec in 30L..240L) score += 20.0
            val yearTag = year?.trim()?.take(4)
            if (!yearTag.isNullOrBlank() && candidateTitle.contains(yearTag)) score += 15.0
            score += ln((v.views + 1).toDouble()) * 2.0

            scored += Scored(
                score = score,
                trailer = Trailer(
                    id = v.bvid,
                    title = candidateTitle,
                    cover = v.cover,
                    durationSec = v.durationSec,
                    sourceLabel = "B站",
                    bvid = v.bvid,
                    cid = v.cid,
                ),
            )
        }

        return scored
            .sortedByDescending { it.score }
            .map { it.trailer }
            .distinctBy { it.bvid }
            .take(limit)
    }

    suspend fun resolvePlayable(trailer: Trailer): PlayableTrailer? {
        val direct = trailer.directUrl
        if (!direct.isNullOrBlank() && direct.startsWith("http")) {
            return PlayableTrailer(trailer, direct, trailer.directHeaders)
        }
        val now = System.currentTimeMillis()
        synchronized(streamCache) {
            streamCache[trailer.bvid]?.let { (savedAt, cached) ->
                if (now - savedAt < STREAM_TTL_MS && cached.url.startsWith("http")) {
                    return PlayableTrailer(trailer, cached.url, cached.headers)
                }
            }
        }
        val cid = trailer.cid.takeIf { it > 0 }
            ?: runCatching { BiliApi.detail(trailer.bvid).cid }.getOrDefault(0L)
        if (cid <= 0L) return null
        val stream = runCatching { BiliApi.resolveStream(trailer.bvid, cid, qn = 64) }.getOrNull()
            ?: return null
        synchronized(streamCache) {
            streamCache[trailer.bvid] = now to stream
        }
        return PlayableTrailer(
            trailer = trailer.copy(cid = cid),
            url = stream.url,
            headers = stream.headers,
        )
    }

    private suspend fun fetchDirectText(url: String, headers: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
        }

    internal fun parseRuntimeSec(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val parts = raw.trim().split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            1 -> parts[0]
            else -> 0L
        }
    }

    private fun titleMatchScore(normQuery: String, normCandidate: String): Double = when {
        normQuery.isEmpty() || normCandidate.isEmpty() -> 0.0
        normQuery == normCandidate -> 100.0
        normCandidate.contains(normQuery) || normQuery.contains(normCandidate) -> 80.0
        else -> {
            val common = normQuery.count { it in normCandidate }.toDouble() / normQuery.length
            if (common >= 0.7) 55.0 else 0.0
        }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("(?i)\\[[^]]*]"), " ")
        .replace(Regex("""[（(【\[].*?[）)】\]]"""), " ")
        .replace(Regex("(?i)\\b(4k|1080p|720p|hdr|web-?dl|bluray)\\b"), " ")
        .replace(Regex("第[一二三四五六七八九十0-9]+季"), " ")
        .replace(Regex("(国语|粤语|英语|日语|韩语|中字|双字|全集|完结)版?"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun normalize(raw: String): String =
        raw.lowercase().replace(Regex("""[\s·:：\-—/,.!?，。！？'"]"""), "")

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
}
