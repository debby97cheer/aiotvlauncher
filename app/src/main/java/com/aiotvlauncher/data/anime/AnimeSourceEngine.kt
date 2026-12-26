package com.aiotvlauncher.data.anime

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.SourceFinder
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * AnimeFlow 播放源解析引擎：
 * 1. 内置 AnimeFlow `girigiri愛動漫` API v2 直连解析（返回可被 ExoPlayer 直接播放的 m3u8 / mp4 分集队列）；
 * 2. 支持用户导入 AnimeFlow API v2 (`delimited`) 自定义规则 JSON；
 * 3. 自动兜底接入 NextTV 现有的 TVBox/CMS `SourceFinder`，保证所有已配影视源都能用于看番。
 */
object AnimeSourceEngine {

    private const val TAG = "AnimeSourceEngine"
    private const val GIRIGIRI_SEARCH = "https://m3u8.girigirilove.com/api.php/Vod/get_list"
    private const val GIRIGIRI_DETAIL = "https://m3u8.girigirilove.com/api.php/Vod/get_detail"

    data class AnimePlayLine(
        val sourceName: String,
        val lineName: String,
        val episodes: List<CmsApi.Episode>,
        val headers: Map<String, String> = emptyMap(),
    )

    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    suspend fun resolveLines(
        subject: BangumiApi.AnimeSubject,
        onLines: (List<AnimePlayLine>) -> Unit = {},
    ): List<AnimePlayLine> =
        resolveLines(
            listOf(subject.displayTitle, subject.name).distinct().filter { it.isNotBlank() },
            onLines,
        )

    /**
     * 并发解析动漫播放源并支持流式回调：
     * - `girigiri`（限时 6s）与 CMS/扩展源兜底（总预算 10s）并发执行；
     * - 任意一路先返回可播线路立即通过 [onLines] 在主线程推送，无需苦等所有慢站超时。
     */
    suspend fun resolveLines(
        keywords: List<String>,
        onLines: (List<AnimePlayLine>) -> Unit = {},
    ): List<AnimePlayLine> = withContext(Dispatchers.IO) {
        val queries = keywords.distinct().filter { it.isNotBlank() }
        if (queries.isEmpty()) return@withContext emptyList()

        val collected = Collections.synchronizedList(ArrayList<AnimePlayLine>())
        val seenKeys = Collections.synchronizedSet(HashSet<String>())

        suspend fun emitNew(lines: List<AnimePlayLine>) {
            var added = false
            for (line in lines) {
                if (line.episodes.isEmpty()) continue
                val key = "${line.sourceName}|${line.lineName}|${line.episodes.size}"
                if (seenKeys.add(key)) {
                    collected += line
                    added = true
                }
            }
            if (added) {
                val snap = synchronized(collected) { collected.toList() }
                withContext(Dispatchers.Main) { onLines(snap) }
            }
        }

        withTimeoutOrNull(11_000L) {
            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                // 开源空壳版不内置第三方动漫采集站，仅使用用户自行配置的 TVBox/CMS/扩展片源
                if (AnimeSettings.useCmsFallback) {
                    val primaryQuery = queries.first()
                    jobs += async {
                        withTimeoutOrNull(10_000L) {
                            runCatching {
                                SourceFinder.find(
                                    title = primaryQuery,
                                    year = null,
                                    maxConcurrency = com.aiotvlauncher.data.prefs.DevicePerf.searchConcurrencyCached(),
                                ) { group ->
                                    val mapped = group.rows.mapNotNull { r ->
                                        if (r.episodes.isEmpty()) null
                                        else AnimePlayLine(
                                            sourceName = group.siteName,
                                            lineName = r.lineName,
                                            episodes = r.episodes,
                                            headers = r.headers,
                                        )
                                    }
                                    if (mapped.isNotEmpty()) {
                                        var added = false
                                        for (line in mapped) {
                                            val key = "${line.sourceName}|${line.lineName}|${line.episodes.size}"
                                            if (seenKeys.add(key)) {
                                                collected += line
                                                added = true
                                            }
                                        }
                                        if (added) {
                                            val snap = synchronized(collected) { collected.toList() }
                                            onLines(snap)
                                        }
                                    }
                                }
                            }
                        }
                        Unit
                    }
                }
                jobs.awaitAll()
            }
        }
        synchronized(collected) { collected.toList() }
    }

    private fun searchGirigiri(keyword: String): List<AnimePlayLine> {
        val enc = URLEncoder.encode(keyword, "UTF-8")
        val listJson = getText("$GIRIGIRI_SEARCH?vod_name=$enc&offset=0&limit=10")
        val root = JsonParser.parseString(listJson).asJsonObject
        val rows = root.get("info")?.asJsonObject?.get("rows")?.asJsonArray ?: return emptyList()
        if (rows.size() == 0) return emptyList()

        // 优先标题最贴合的结果
        var bestId: String? = null
        var bestScore = -1
        val normKw = keyword.lowercase().trim()
        for (el in rows) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("vod_id")?.asString?.takeIf { it.isNotBlank() } ?: continue
            val name = o.get("vod_name")?.asString.orEmpty().lowercase()
            val score = when {
                name == normKw -> 100
                name.startsWith(normKw) -> 80
                name.contains(normKw) -> 60
                else -> 10
            }
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        val vodId = bestId ?: return emptyList()
        val detailJson = getText("$GIRIGIRI_DETAIL?vod_id=$vodId")
        return parseGirigiriDetailJson(detailJson, sourceName = "girigiri愛動漫")
    }

    /** 解析 AnimeFlow API v2 `delimited`（`$$$` / `#` / `$`）格式剧集线路（兼容 MacCMS 返回）。 */
    fun parseGirigiriDetailJson(
        json: String,
        sourceName: String = "girigiri愛動漫",
    ): List<AnimePlayLine> {
        val root = JsonParser.parseString(json).asJsonObject
        val info = root.get("info")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return emptyList()
        val playFrom = info.get("vod_play_from")?.asString.orEmpty()
        val playUrl = info.get("vod_play_url")?.asString.orEmpty()
        if (playUrl.isBlank()) return emptyList()

        val roadNames = playFrom.split("$$$")
        val roadChunks = playUrl.split("$$$")
        val lines = mutableListOf<AnimePlayLine>()

        for ((idx, chunk) in roadChunks.withIndex()) {
            val roadName = roadNames.getOrNull(idx)?.trim().orEmpty().ifBlank { "线路${idx + 1}" }
            val episodes = chunk.split("#").mapIndexedNotNull { epIdx, rawEp ->
                val trimmed = rawEp.trim()
                if (trimmed.isEmpty()) return@mapIndexedNotNull null
                val parts = trimmed.split("$", limit = 2)
                val (epName, epUrl) = if (parts.size == 2) {
                    parts[0].trim() to parts[1].trim()
                } else {
                    "第${epIdx + 1}集" to parts[0].trim()
                }
                if (!epUrl.startsWith("http://", ignoreCase = true) &&
                    !epUrl.startsWith("https://", ignoreCase = true)
                ) {
                    return@mapIndexedNotNull null
                }
                CmsApi.Episode(
                    name = epName.ifBlank { "第${epIdx + 1}集" },
                    url = epUrl,
                )
            }
            if (episodes.isNotEmpty()) {
                lines += AnimePlayLine(
                    sourceName = sourceName,
                    lineName = roadName,
                    episodes = episodes,
                    headers = mapOf("Referer" to "https://ani.girigirilove.com/"),
                )
            }
        }
        return lines
    }

    private fun getText(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36")
            .header("Accept", "application/json")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            return resp.body?.string() ?: error("空响应")
        }
    }
}
