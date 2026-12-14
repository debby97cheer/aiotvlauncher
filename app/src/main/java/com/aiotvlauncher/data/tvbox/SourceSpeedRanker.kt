package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.feature.player.HlsSegmentPrefetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 电影 / 剧集多片源并发「画质 + 速度」智能优选引擎。
 *
 * ## 设计目标
 * 用户点击「播放」不再先被弹窗拦住手动逐个试源，而是后台（或在点击瞬间最多 ~2.2s）
 * 对候选直链并发做轻量级真流探测：
 * 1. **HLS（`.m3u8`）**：拉取清单校验 `#EXTM3U`（立刻剔除 403/404/HTML 劫持页），若为 Master 清单则解析真实
 *    `RESOLUTION` / `BANDWIDTH`，再拉首片前 `256 KB`（或最多 `850ms`）实测吞吐（KB/s）与首包延迟（TTFB）；
 * 2. **直链（`.mp4` / `.mkv` 等）**：发送 `Range: bytes=0-262143` 校验非 HTML 且状态 `200/206`，实测吞吐与 TTFB；
 * 3. **综合评分（高画质优先 + 速度定胜负 + 慢源惩罚）**：
 *    - 失效 / 不可播 / 网页页：直接排到末尾，绝不作为默认起播源；
 *    - 达标流畅源之间优先选更高画质（4K > 1080P/蓝光 > HD > 720P > TC/抢先）；
 *    - 若高画质源实测吞吐 `< 450 KB/s`（播 1080P/4K 必卡），大幅扣分让位给真正流畅的高速高清源；
 *    - 同画质按实测吞吐 + 低 TTFB 排第一，全部候选源按优到劣保留在播放列表里供播放器随时一键换源。
 */
object SourceSpeedRanker {

    private const val TAG = "SourceRanker"
    private const val MAX_PROBE_CANDIDATES = 12
    private const val OVERALL_BUDGET_MS = 2_200L
    private const val SINGLE_PROBE_TIMEOUT_MS = 1_800L
    private const val SAMPLE_MAX_BYTES = 256 * 1024
    private const val SAMPLE_MAX_READ_MS = 850L
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    data class ProbeMetrics(
        val reachable: Boolean,
        val heightPx: Int = 0,
        val bandwidthBps: Long = 0L,
        val throughputKBps: Int = 0,
        val ttfbMs: Int = Int.MAX_VALUE,
        val qualityLabel: String = "",
    ) {
        /** 给人看的紧凑徽章（如 `4K · 5.2MB/s`、`1080P · 3.1MB/s`、`2.4MB/s`）。 */
        fun badge(): String {
            if (!reachable) return ""
            val res = when {
                heightPx >= 2000 -> "4K"
                heightPx >= 1000 -> "1080P"
                heightPx >= 700 -> "720P"
                qualityLabel.isNotBlank() -> qualityLabel
                else -> ""
            }
            val spd = when {
                throughputKBps >= 1024 -> "%.1fMB/s".format(throughputKBps / 1024.0)
                throughputKBps > 0 -> "${throughputKBps}KB/s"
                ttfbMs in 1..9999 -> "${ttfbMs}ms"
                else -> ""
            }
            return listOf(res, spd).filter { it.isNotBlank() }.joinToString(" · ")
        }
    }

    data class RankedRow(
        val group: SourceFinder.Group,
        val row: SourceFinder.Row,
        val episodeIndex: Int,
        val metrics: ProbeMetrics,
        val score: Int,
    ) {
        /** 供播放器「换源 / 选集」展示的带画质/测速徽章的线路名。 */
        fun displayLineName(): String {
            val base = "${group.siteName} · ${row.lineName}"
            val badge = metrics.badge()
            return if (badge.isNotBlank()) "$base [$badge]" else base
        }

        fun toCmsLine(): CmsApi.Line = CmsApi.Line(
            name = displayLineName(),
            episodes = row.episodes,
            headers = row.headers,
        )
    }

    /**
     * 对 [groups] 中的所有片源并发测画质与真实下载速度，返回按「画质最高 + 速度最快」排序的完整列表。
     *
     * @param preferredEpisodeNumber 剧集指定集号（1-based）；电影传 null（默认测第 0 集）。
     * @param extraDirectLines 当片源搜索结果为空或补充站点自带直链时，一并纳入排序。
     */
    suspend fun rank(
        groups: List<SourceFinder.Group>,
        preferredEpisodeNumber: Int? = null,
        extraDirectLines: List<CmsApi.Line> = emptyList(),
    ): List<RankedRow> = withContext(Dispatchers.IO) {
        val rawCandidates = buildList {
            val seenUrls = HashSet<String>()
            groups.forEach { g ->
                g.rows.forEach { r ->
                    if (r.episodes.isEmpty()) return@forEach
                    val epIdx = resolveEpisodeIndex(r.episodes, preferredEpisodeNumber)
                    val epUrl = r.episodes.getOrNull(epIdx)?.url.orEmpty()
                    if (epUrl.isNotBlank() && seenUrls.add(epUrl)) {
                        add(Triple(g, r, epIdx))
                    }
                }
            }
            if (extraDirectLines.isNotEmpty()) {
                val extraRows = extraDirectLines.mapIndexedNotNull { i, line ->
                    if (line.episodes.isEmpty()) return@mapIndexedNotNull null
                    val epIdx = resolveEpisodeIndex(line.episodes, preferredEpisodeNumber)
                    val epUrl = line.episodes.getOrNull(epIdx)?.url.orEmpty()
                    if (epUrl.isBlank() || !seenUrls.add(epUrl)) return@mapIndexedNotNull null
                    SourceFinder.Row(
                        id = "direct#$i",
                        siteName = "当前源",
                        siteKey = "direct",
                        lineName = line.name,
                        episodes = line.episodes,
                        headers = line.headers,
                    ) to epIdx
                }
                if (extraRows.isNotEmpty()) {
                    val directGroup = SourceFinder.Group("当前源", extraRows.map { it.first })
                    extraRows.forEach { (r, epIdx) -> add(Triple(directGroup, r, epIdx)) }
                }
            }
        }
        if (rawCandidates.isEmpty()) return@withContext emptyList()

        // 静态初筛：可直连流排前、画质标签高者排前，挑前 MAX_PROBE_CANDIDATES 条并发实测
        val preSorted = rawCandidates.sortedByDescending { (_, r, epIdx) ->
            staticHintScore(r, r.episodes.getOrNull(epIdx)?.name.orEmpty())
        }
        val toProbe = preSorted.filter { (_, r, _) -> r.isStream }.take(MAX_PROBE_CANDIDATES)
        val probeMap = HashMap<String, ProbeMetrics>(toProbe.size)

        if (toProbe.isNotEmpty()) {
            withTimeoutOrNull(OVERALL_BUDGET_MS) {
                coroutineScope {
                    toProbe.map { (_, row, epIdx) ->
                        async(Dispatchers.IO) {
                            val ep = row.episodes.getOrNull(epIdx)
                            val url = ep?.url.orEmpty()
                            val metrics = withTimeoutOrNull(SINGLE_PROBE_TIMEOUT_MS) {
                                probeUrl(url, row.headers, "${row.lineName} ${ep?.name.orEmpty()}")
                            } ?: ProbeMetrics(reachable = false)
                            url to metrics
                        }
                    }.awaitAll().forEach { (u, m) ->
                        synchronized(probeMap) { probeMap[u] = m }
                    }
                }
            }
        }

        val ranked = preSorted.map { (group, row, epIdx) ->
            val ep = row.episodes.getOrNull(epIdx)
            val url = ep?.url.orEmpty()
            val labelHint = "${group.siteName} ${row.lineName} ${ep?.name.orEmpty()}"
            val metrics = probeMap[url] ?: ProbeMetrics(
                reachable = false,
                qualityLabel = inferQualityLabel(labelHint),
            )
            val finalScore = computeScore(
                isStream = row.isStream,
                labelHint = labelHint,
                metrics = metrics,
                wasProbed = probeMap.containsKey(url),
            )
            RankedRow(
                group = group,
                row = row,
                episodeIndex = epIdx,
                metrics = metrics,
                score = finalScore,
            )
        }.sortedByDescending { it.score }

        runCatching {
            val top = ranked.firstOrNull()
            Log.i(
                TAG,
                "优选完成：共 ${ranked.size} 条（实测 ${probeMap.size} 条），冠军=${top?.displayLineName()} score=${top?.score}",
            )
        }
        ranked
    }

    /** 静态优先级分（用于决定先探测哪些候选源、以及未探测源的兜底顺序）。 */
    internal fun staticHintScore(row: SourceFinder.Row, episodeName: String): Int {
        if (!row.isStream) return -500
        val label = "${row.siteName} ${row.lineName} $episodeName"
        val q = inferQualityScore(label)
        val hlsBonus = if (row.url.contains(".m3u8", ignoreCase = true)) 15 else 10
        return q + hlsBonus
    }

    /**
     * 综合评分（纯函数，便于单元测试）：
     * - 不可播 / 网页源：垫底；
     * - 实测失效（403/404/超时/HTML 劫持页）：排在未测源之后；
     * - 实测可播源：画质分（4K=400 / 1080P=300 / 默认高清=260 / 720P=200 / 枪版TC=80）
     *   + 吞吐速度分（最高 +160，若 < 450KB/s 必卡则惩罚 -180）
     *   + 低首包延迟分（最高 +60）。
     */
    internal fun computeScore(
        isStream: Boolean,
        labelHint: String,
        metrics: ProbeMetrics,
        wasProbed: Boolean,
    ): Int {
        if (!isStream) return -1_000
        if (wasProbed && !metrics.reachable) return -600
        val baseQuality = when {
            metrics.heightPx >= 2000 -> 400
            metrics.heightPx >= 1000 -> 300
            metrics.heightPx >= 700 -> 200
            metrics.heightPx in 1..699 -> 130
            else -> inferQualityScore(labelHint)
        }
        if (!wasProbed) return baseQuality - 100 // 未实测源排在已验证连通的流畅源后面

        val speedScore = when {
            metrics.throughputKBps in 1..449 -> -180 + (metrics.throughputKBps / 25)
            metrics.throughputKBps >= 450 -> (metrics.throughputKBps / 25).coerceAtMost(160)
            else -> 0
        }
        val ttfbScore = if (metrics.ttfbMs in 1..1_500) {
            (60 - metrics.ttfbMs / 25).coerceAtLeast(0)
        } else 0
        val bwBonus = when {
            metrics.bandwidthBps >= 8_000_000L -> 25
            metrics.bandwidthBps >= 3_500_000L -> 12
            else -> 0
        }
        return 100 + baseQuality + speedScore + ttfbScore + bwBonus
    }

    internal fun inferQualityLabel(text: String): String {
        val u = text.uppercase()
        return when {
            u.contains("4K") || u.contains("2160") || u.contains("UHD") || u.contains("原画") || u.contains("杜比") -> "4K"
            u.contains("蓝光") || u.contains("1080") || u.contains("FHD") || u.contains("臻彩") -> "1080P"
            u.contains("TC") || u.contains("TS") || u.contains("抢先") || u.contains("枪版") || u.contains("CAM") -> "抢先"
            u.contains("720") || u.contains("标清") -> "720P"
            u.contains("超清") || u.contains("高清") || u.contains("HD") -> "HD"
            else -> ""
        }
    }

    internal fun inferQualityScore(text: String): Int {
        val u = text.uppercase()
        return when {
            u.contains("4K") || u.contains("2160") || u.contains("UHD") || u.contains("原画") || u.contains("杜比") -> 380
            u.contains("蓝光") || u.contains("1080") || u.contains("FHD") || u.contains("臻彩") -> 310
            u.contains("TC") || u.contains("TS") || u.contains("抢先") || u.contains("枪版") || u.contains("CAM") -> 80
            u.contains("720") || u.contains("标清") -> 200
            u.contains("超清") || u.contains("高清") || u.contains("HD") -> 270
            else -> 250
        }
    }

    /** 从 Master `.m3u8` 中解析最高画质变体的 `(heightPx, bandwidthBps, variantUrl)`。 */
    internal fun parseBestMasterVariant(baseUrl: String, m3u8Text: String): Triple<Int, Long, String>? {
        val lines = m3u8Text.lineSequence().map { it.trim() }.toList()
        var bestHeight = 0
        var bestBw = 0L
        var bestUrl: String? = null
        var pendingHeight = 0
        var pendingBw = 0L
        var expectingUrl = false
        for (line in lines) {
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                expectingUrl = true
                pendingBw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                    .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val res = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(line)
                pendingHeight = res?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                continue
            }
            if (line.startsWith("#")) continue
            if (expectingUrl) {
                val resolved = HlsSegmentPrefetcher.resolveUrl(baseUrl, line)
                if (bestUrl == null || pendingHeight > bestHeight ||
                    (pendingHeight == bestHeight && pendingBw > bestBw)
                ) {
                    bestHeight = pendingHeight
                    bestBw = pendingBw
                    bestUrl = resolved
                }
                expectingUrl = false
            }
        }
        return bestUrl?.let { Triple(bestHeight, bestBw, it) }
    }

    internal fun firstSegmentUrl(baseUrl: String, m3u8Text: String): String? {
        var expect = false
        for (raw in m3u8Text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXTINF:", ignoreCase = true)) expect = true
                continue
            }
            if (expect) {
                val resolved = HlsSegmentPrefetcher.resolveUrl(baseUrl, line)
                if (resolved.startsWith("http://", true) || resolved.startsWith("https://", true)) {
                    return resolved
                }
                expect = false
            }
        }
        return null
    }

    private fun resolveEpisodeIndex(episodes: List<CmsApi.Episode>, preferredEpisodeNumber: Int?): Int {
        if (episodes.isEmpty()) return 0
        if (preferredEpisodeNumber == null || preferredEpisodeNumber <= 0) return 0
        val exact = episodes.indexOfFirst { ep ->
            Regex("""(?:第\s*0*([0-9]+)\s*[集话期]|(?:EP?|E)\s*0*([0-9]+)|^0*([0-9]+)$)""", RegexOption.IGNORE_CASE)
                .find(ep.name.trim())
                ?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.toIntOrNull() == preferredEpisodeNumber
        }
        if (exact >= 0) return exact
        return (preferredEpisodeNumber - 1).coerceIn(0, episodes.lastIndex)
    }

    private fun probeUrl(url: String, headers: Map<String, String>, labelHint: String): ProbeMetrics {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return ProbeMetrics(reachable = false)
        }
        val (baseClient, _) = PlaybackHttp.pickClientFor(url)
        val probeClient = baseClient.newBuilder()
            .connectTimeout(1_400, TimeUnit.MILLISECONDS)
            .readTimeout(1_400, TimeUnit.MILLISECONDS)
            .callTimeout(SINGLE_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

        val looksLikeHls = url.contains(".m3u8", true) || url.contains("/m3u8", true) ||
            url.contains("type=m3u8", true) || url.contains("/hls", true)

        return if (looksLikeHls) {
            probeHls(probeClient, url, headers, labelHint)
        } else {
            probeProgressive(probeClient, url, headers, labelHint)
        }
    }

    private fun probeHls(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        labelHint: String,
    ): ProbeMetrics {
        val t0 = System.nanoTime()
        val firstResp = runCatching { fetchText(client, url, headers) }.getOrNull() ?: return ProbeMetrics(false)
        val ttfbMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
        val (finalUrl, text) = firstResp
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!trimmed.startsWith("#EXTM3U")) return ProbeMetrics(false)

        var heightPx = 0
        var bandwidthBps = 0L
        var mediaUrl = finalUrl
        var mediaText = trimmed

        if (trimmed.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val best = parseBestMasterVariant(finalUrl, trimmed)
            if (best != null) {
                heightPx = best.first
                bandwidthBps = best.second
                val sub = runCatching { fetchText(client, best.third, headers) }.getOrNull()
                if (sub != null && sub.second.trimStart().startsWith("#EXTM3U")) {
                    mediaUrl = sub.first
                    mediaText = sub.second
                }
            }
        }

        val segUrl = firstSegmentUrl(mediaUrl, mediaText)
        val throughputKBps = if (segUrl != null) {
            measureSampleThroughputKBps(client, segUrl, headers, useRange = false)
        } else {
            0
        }
        return ProbeMetrics(
            reachable = true,
            heightPx = heightPx,
            bandwidthBps = bandwidthBps,
            throughputKBps = throughputKBps,
            ttfbMs = ttfbMs,
            qualityLabel = inferQualityLabel(labelHint),
        )
    }

    private fun probeProgressive(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        labelHint: String,
    ): ProbeMetrics {
        val t0 = System.nanoTime()
        val req = buildRequest(url, headers, range = "bytes=0-${SAMPLE_MAX_BYTES - 1}")
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ProbeMetrics(false)
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json")) return@use ProbeMetrics(false)
                val ttfbMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                val readStart = System.nanoTime()
                val buf = ByteArray(16 * 1024)
                val stream = resp.body.byteStream()
                var total = 0L
                val deadline = System.nanoTime() + SAMPLE_MAX_READ_MS * 1_000_000L
                while (total < SAMPLE_MAX_BYTES && System.nanoTime() < deadline) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                }
                val elapsedMs = ((System.nanoTime() - readStart) / 1_000_000L).coerceAtLeast(1L)
                val kbps = if (total > 0L) ((total * 1000.0 / elapsedMs) / 1024.0).roundToInt() else 0
                ProbeMetrics(
                    reachable = total > 0L || resp.code == 206,
                    throughputKBps = kbps,
                    ttfbMs = ttfbMs,
                    qualityLabel = inferQualityLabel(labelHint),
                )
            }
        }.getOrDefault(ProbeMetrics(false))
    }

    private fun measureSampleThroughputKBps(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        useRange: Boolean,
    ): Int {
        val req = buildRequest(
            url,
            headers,
            range = if (useRange) "bytes=0-${SAMPLE_MAX_BYTES - 1}" else null,
        )
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use 0
                val readStart = System.nanoTime()
                val buf = ByteArray(16 * 1024)
                val stream = resp.body.byteStream()
                var total = 0L
                val deadline = System.nanoTime() + SAMPLE_MAX_READ_MS * 1_000_000L
                while (total < SAMPLE_MAX_BYTES && System.nanoTime() < deadline) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                }
                val elapsedMs = ((System.nanoTime() - readStart) / 1_000_000L).coerceAtLeast(1L)
                if (total <= 0L) 0 else ((total * 1000.0 / elapsedMs) / 1024.0).roundToInt()
            }
        }.getOrDefault(0)
    }

    private fun fetchText(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
    ): Pair<String, String>? {
        val req = buildRequest(url, headers, range = null)
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val bytes = ByteArray(16 * 1024)
            val stream = resp.body.byteStream()
            val out = java.io.ByteArrayOutputStream(32 * 1024)
            var total = 0
            while (total < 512 * 1024) {
                val n = stream.read(bytes)
                if (n <= 0) break
                out.write(bytes, 0, n)
                total += n
            }
            return resp.request.url.toString() to out.toString("UTF-8")
        }
    }

    private fun buildRequest(url: String, headers: Map<String, String>, range: String?): Request {
        val b = Request.Builder().url(url)
        var hasUa = false
        for ((k, v) in headers) {
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            b.header(k, v)
        }
        if (!hasUa) b.header("User-Agent", DEFAULT_UA)
        if (!range.isNullOrBlank()) b.header("Range", range)
        return b.build()
    }
}
