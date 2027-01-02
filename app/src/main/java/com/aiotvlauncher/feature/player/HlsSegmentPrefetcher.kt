package com.aiotvlauncher.feature.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 播放器真实网络吞吐测速器（毫秒级线程安全）：
 *
 * 相比 `TrafficStats.getTotalRxBytes()`（会混入系统更新、其他 App 流量且无法感知并发预读），
 * 本类直接汇总 ExoPlayer 主读取链路 + [HlsSegmentPrefetcher] 并发预读线程的实际收到字节数，
 * 以 1 秒为周期计算最近 3 秒滑动平均网速，让右上角网速与缓冲提示真实反映当前影片下载速度。
 */
internal class PlayerTransferMeter {
    private val totalBytes = AtomicLong(0L)

    fun onBytesTransferred(bytes: Int) {
        if (bytes > 0) totalBytes.addAndGet(bytes.toLong())
    }

    fun totalBytes(): Long = totalBytes.get()

    fun reset() {
        totalBytes.set(0L)
    }
}

/**
 * 抗抖动分片重试策略：
 * - 对瞬时网络超时/断连给 4 次快速退避重试（0.5s → 1s → 2s → 3s），避免一次 CDN 抖动直接中断整部电影；
 * - 对明确的 HTTP 403/404/410 不做无意义重试，立刻把控制权交回线路容灾逻辑。
 */
@UnstableApi
internal class ResilientLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(4) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        if (ex is ParserException || ex is FileNotFoundException) return C.TIME_UNSET
        if (ex is HttpDataSource.InvalidResponseCodeException) {
            if (ex.responseCode in setOf(401, 403, 404, 410, 444, 451)) return C.TIME_UNSET
        }
        return when (loadErrorInfo.errorCount) {
            1 -> 500L
            2 -> 1_000L
            3 -> 2_000L
            else -> 3_000L
        }
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (dataType == C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE) 3 else 4
}

/**
 * HLS（`.m3u8`）多线程滑动窗口并发预读器。
 *
 * ## 为什么能显著改善电影反复缓冲
 * 大多数采集站 / 网盘反代 / 海外视频床对**单条 TCP 连接限速**（如 300–800 KB/s）或每个 `.ts` 分片
 * 存在 300–1500ms 首包延迟（TTFB）。原生 ExoPlayer 的 `HlsChunkSource` 严格串行拉取分片：
 * 必须等第 N 片 100% 下完才发第 N+1 片请求，单线速率一旦略低于 1080P 码率就会“播几秒卡半天”。
 *
 * 本预读器透明包裹在 `DataSource` 层：
 * 1. 当 ExoPlayer 拉取 `.m3u8` 媒体清单时，顺手解析点播分片列表（自动排除直播滑窗与 `#EXT-X-BYTERANGE`）；
 * 2. 当 ExoPlayer 请求第 `i` 片时，后台使用 **2–4 路并发**提前拉取第 `i+1..i+N` 片进有界内存环缓存；
 * 3. ExoPlayer 走到下一片时直接命中内存（0ms 延迟）；若该片已在后台下载中则直接复用在途请求，绝不重复下载；
 * 4. 快进/拖动时立刻 `call.cancel()` 废弃旧窗口在途请求，不与新位置抢带宽；
 * 5. 内置自适应熔断：若服务端连续返回 403/429/503（疑似限流），自动关闭当前 URL 并发预读，绝不误伤正常播放。
 */
internal class HlsSegmentPrefetcher(
    private val clientProvider: () -> OkHttpClient,
    private val headersProvider: () -> Map<String, String>,
    private val transferMeter: PlayerTransferMeter,
    private val maxCacheBytes: Long,
    private val prefetchAhead: Int,
    private val enabledProvider: () -> Boolean,
    private val onPlaylistCallback: ((resolvedUrl: String, m3u8Text: String) -> Unit)? = null,
    private val onSegmentCachedCallback: ((segUrl: String, bytes: ByteArray) -> Unit)? = null,
) {
    data class CachedSegment(
        val url: String,
        val finalUrl: String,
        val bytes: ByteArray,
        val contentType: String?,
    )

    private class InFlight(
        val index: Int,
        @Volatile var call: Call? = null,
    ) {
        private val latch = CountDownLatch(1)
        @Volatile private var done = false
        @Volatile private var value: CachedSegment? = null

        val isDone: Boolean get() = done

        fun complete(seg: CachedSegment?) {
            if (!done) {
                value = seg
                done = true
                latch.countDown()
            }
        }

        fun await(timeoutMs: Long): CachedSegment? {
            if (!done && !latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
            return value
        }
    }

    private val lock = Any()
    private val executor = Executors.newFixedThreadPool(prefetchAhead.coerceIn(1, 4)) { r ->
        Thread(r, "nexttv-hls-prefetch").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    @Volatile private var playlistKey: String = ""
    @Volatile private var segments: List<String> = emptyList()
    private var segmentIndexByUrl: Map<String, Int> = emptyMap()

    // LRU 内存缓存（按访问顺序，总字节数严格受 maxCacheBytes 约束）
    private val cache = LinkedHashMap<String, CachedSegment>(16, 0.75f, true)
    private var cachedBytes: Long = 0L

    // 正在下载中的分片（url -> InFlight），供 ExoPlayer 复用在途下载，避免重复请求
    private val inFlight = ConcurrentHashMap<String, InFlight>()

    // 自适应限流熔断：连续命中 403/429/503 两次即暂停本会话预读
    private val rateLimitHits = AtomicInteger(0)
    private val circuitOpen = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    // 统计信息（可用于日志/调试）
    val cacheHits = AtomicInteger(0)
    val inFlightJoins = AtomicInteger(0)

    fun isCircuitOpen(): Boolean = circuitOpen.get()

    fun activeWindowSize(): Int = if (enabledProvider() && !circuitOpen.get() && segments.isNotEmpty()) {
        prefetchAhead.coerceIn(1, 4)
    } else 0

    /** 供快进预览帧抽取器 0ms 复用已在内存中的预读/回退分片，零额外网络流量。 */
    fun getCachedBytes(url: String): ByteArray? = synchronized(lock) {
        cache[url]?.bytes
    }

    /**
     * 当 ExoPlayer 加载完一份 `.m3u8` 文本时调用。
     * 只索引点播媒体清单（排除 Master 清单、直播流和 ByteRange 清单）。
     */
    fun onPlaylistLoaded(resolvedPlaylistUrl: String, m3u8Text: String) {
        if (released.get()) return
        // 即便关闭并发预读，仍将 ExoPlayer 已拉到的清单零成本同步给预览帧引擎
        runCatching { onPlaylistCallback?.invoke(resolvedPlaylistUrl, m3u8Text) }
        if (!enabledProvider()) return
        val parsed = parseVodMediaPlaylist(resolvedPlaylistUrl, m3u8Text) ?: return
        synchronized(lock) {
            if (resolvedPlaylistUrl == playlistKey && segments.size == parsed.size) return
            cancelAllInFlightLocked()
            cache.clear()
            cachedBytes = 0L
            playlistKey = resolvedPlaylistUrl
            segments = parsed
            val map = HashMap<String, Int>(parsed.size * 2)
            parsed.forEachIndexed { idx, u -> map.putIfAbsent(u, idx) }
            segmentIndexByUrl = map
            rateLimitHits.set(0)
            circuitOpen.set(false)
        }
        runCatching {
            Log.i(TAG, "已索引 HLS 点播清单：${parsed.size} 片，并发预读=$prefetchAhead，内存上限=${maxCacheBytes / (1024 * 1024)}MB")
        }
    }

    /**
     * 判断该 URL 是否属于当前索引的 HLS 分片；若是则返回序号，否则返回 -1。
     */
    fun indexOfSegment(url: String): Int = synchronized(lock) {
        segmentIndexByUrl[url] ?: -1
    }

    /**
     * 当 ExoPlayer 请求第 [index] 片时：
     * 1. 先异步调度 `[index + 1 .. index + prefetchAhead]` 并发预读，并取消窗口外过期请求；
     * 2. 若第 [index] 片已在内存缓存或正在预读中，则返回对应字节数据（命中内存 0ms，命中在途直接复用）。
     */
    fun acquireOrSchedule(url: String, index: Int): CachedSegment? {
        if (released.get() || !enabledProvider()) return null
        if (!circuitOpen.get()) {
            scheduleWindow(index)
        }

        // 1) 内存缓存直接命中
        synchronized(lock) {
            cache[url]?.let {
                cacheHits.incrementAndGet()
                return it
            }
        }

        // 2) 在途预读复用（避免 ExoPlayer 与预读线程同时下载同一分片）
        val existing = inFlight[url] ?: return null
        inFlightJoins.incrementAndGet()
        return try {
            existing.await(INFLIGHT_JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun scheduleWindow(currentIndex: Int) {
        val toStart = mutableListOf<Pair<Int, String>>()
        val keepMin = (currentIndex - REWIND_KEEP_SEGMENTS).coerceAtLeast(0)
        val keepMax = currentIndex + prefetchAhead
        synchronized(lock) {
            val list = segments
            if (list.isEmpty() || currentIndex !in list.indices) return

            // 取消窗口之外的过期在途请求（例如用户快进跳到 50 分钟后，立刻停掉旧位置的下载）
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                val (_, entry) = it.next()
                if (entry.index < currentIndex || entry.index > keepMax) {
                    runCatching { entry.call?.cancel() }
                    entry.complete(null)
                    it.remove()
                }
            }

            // 主动清理太旧的缓存片（保留当前片前 REWIND_KEEP_SEGMENTS 片以便秒回退）
            if (cachedBytes > maxCacheBytes) {
                evictLocked(keepMin, keepMax)
            }

            val end = (currentIndex + prefetchAhead).coerceAtMost(list.lastIndex)
            for (idx in (currentIndex + 1)..end) {
                val segUrl = list[idx]
                if (cache.containsKey(segUrl) || inFlight.containsKey(segUrl)) continue
                inFlight[segUrl] = InFlight(idx)
                toStart.add(idx to segUrl)
            }
        }

        for ((idx, segUrl) in toStart) {
            if (released.get() || circuitOpen.get()) {
                inFlight.remove(segUrl)?.complete(null)
                continue
            }
            runCatching {
                executor.execute { downloadSegment(idx, segUrl) }
            }.onFailure {
                inFlight.remove(segUrl)?.complete(null)
            }
        }
    }

    private fun downloadSegment(index: Int, segUrl: String) {
        val entry = inFlight[segUrl] ?: return
        if (released.get() || circuitOpen.get()) {
            entry.complete(null)
            inFlight.remove(segUrl, entry)
            return
        }
        try {
            val reqBuilder = Request.Builder().url(segUrl)
            val hdrs = headersProvider()
            var hasUa = false
            for ((k, v) in hdrs) {
                if (k.isBlank() || v.isBlank()) continue
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                reqBuilder.header(k, v)
            }
            if (!hasUa) {
                reqBuilder.header("User-Agent", DEFAULT_UA)
            }
            val call = clientProvider().newCall(reqBuilder.build())
            entry.call = call
            // 再次检查是否已在提交瞬间被取消
            if (entry.isDone || released.get()) {
                call.cancel()
                return
            }

            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code in setOf(403, 429, 503)) {
                        if (rateLimitHits.incrementAndGet() >= 2) {
                            circuitOpen.set(true)
                            runCatching { Log.w(TAG, "检测到源站限流(HTTP ${resp.code})，自动暂停当前影片并发预读") }
                        }
                    }
                    entry.complete(null)
                    return
                }
                val contentLength = resp.body.contentLength()
                if (contentLength > MAX_SINGLE_SEGMENT_BYTES) {
                    // 超大分片跳过内存缓存，交给 ExoPlayer 流式直读，避免占爆电视内存
                    entry.complete(null)
                    return
                }
                val out = ByteArrayOutputStream(
                    if (contentLength in 1..MAX_SINGLE_SEGMENT_BYTES) contentLength.toInt() else 256 * 1024
                )
                val buf = ByteArray(16 * 1024)
                val stream = resp.body.byteStream()
                var total = 0L
                while (true) {
                    if (released.get() || entry.isDone) {
                        call.cancel()
                        return
                    }
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    transferMeter.onBytesTransferred(n)
                    if (total > MAX_SINGLE_SEGMENT_BYTES) {
                        call.cancel()
                        entry.complete(null)
                        return
                    }
                    out.write(buf, 0, n)
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) {
                    entry.complete(null)
                    return
                }
                rateLimitHits.set(0)
                val seg = CachedSegment(
                    url = segUrl,
                    finalUrl = resp.request.url.toString(),
                    bytes = bytes,
                    contentType = resp.header("Content-Type"),
                )
                var cachedNow = false
                synchronized(lock) {
                    if (!released.get() && segmentIndexByUrl[segUrl] == index) {
                        putCacheLocked(segUrl, seg, index)
                        cachedNow = true
                    }
                }
                entry.complete(seg)
                if (cachedNow) {
                    runCatching { onSegmentCachedCallback?.invoke(segUrl, bytes) }
                }
            }
        } catch (_: Throwable) {
            entry.complete(null)
        } finally {
            inFlight.remove(segUrl, entry)
        }
    }

    private fun putCacheLocked(url: String, seg: CachedSegment, currentIndex: Int) {
        val old = cache.put(url, seg)
        if (old != null) cachedBytes -= old.bytes.size
        cachedBytes += seg.bytes.size
        val keepMin = (currentIndex - REWIND_KEEP_SEGMENTS).coerceAtLeast(0)
        val keepMax = currentIndex + prefetchAhead + 1
        evictLocked(keepMin, keepMax)
    }

    private fun evictLocked(keepMin: Int, keepMax: Int) {
        if (cachedBytes <= maxCacheBytes) return
        // 第一轮：先淘汰远离当前播放窗口的旧分片
        val it1 = cache.entries.iterator()
        while (cachedBytes > maxCacheBytes && it1.hasNext()) {
            val (u, seg) = it1.next()
            val idx = segmentIndexByUrl[u] ?: -1
            if (idx < keepMin || idx > keepMax) {
                cachedBytes -= seg.bytes.size
                it1.remove()
            }
        }
        // 第二轮：仍超限时按 LRU 淘汰最老项
        val it2 = cache.entries.iterator()
        while (cachedBytes > maxCacheBytes && it2.hasNext()) {
            val (_, seg) = it2.next()
            cachedBytes -= seg.bytes.size
            it2.remove()
        }
    }

    private fun cancelAllInFlightLocked() {
        for ((_, entry) in inFlight) {
            runCatching { entry.call?.cancel() }
            entry.complete(null)
        }
        inFlight.clear()
    }

    /** 换集/换线路时清空缓存与在途请求，释放内存。 */
    fun reset() {
        synchronized(lock) {
            cancelAllInFlightLocked()
            cache.clear()
            cachedBytes = 0L
            playlistKey = ""
            segments = emptyList()
            segmentIndexByUrl = emptyMap()
            rateLimitHits.set(0)
            circuitOpen.set(false)
        }
    }

    /** 退出播放器时彻底关闭线程池并释放所有缓存。 */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        reset()
        runCatching { executor.shutdownNow() }
    }

    companion object {
        private const val TAG = "HlsPrefetch"
        private const val MAX_SINGLE_SEGMENT_BYTES = 12L * 1024 * 1024 // 单片上限 12 MB
        private const val INFLIGHT_JOIN_TIMEOUT_MS = 14_000L
        private const val REWIND_KEEP_SEGMENTS = 2

        /**
         * 按用户选择的缓冲策略计算实际 HLS 并发路数与内存缓存预算：
         * 严格尊重用户设置的 2/3/4 路并发（不再在电视/盒子上强行压成 2 路），
         * 仅通过有界缓存上限（低配 12/16/20MB，高配 24/36/48MB）保证低内存设备不 OOM。
         */
        internal fun resolvePrefetchConfig(
            policy: com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy,
            lowEndDevice: Boolean,
        ): Pair<Int, Long> {
            val concurrency = policy.prefetchConcurrency.coerceIn(1, 4)
            val cacheMb = if (lowEndDevice) {
                when (policy) {
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.SPEED -> 12L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.BALANCED -> 16L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.QUALITY -> 20L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.UNLIMITED -> 24L
                }
            } else {
                when (policy) {
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.SPEED -> 24L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.BALANCED -> 36L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.QUALITY -> 48L
                    com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.UNLIMITED -> 64L
                }
            }
            return concurrency to (cacheMb * 1024L * 1024L)
        }
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * 解析点播 HLS 媒体清单，返回所有分片的绝对 URL。
         * - Master 清单（含 `#EXT-X-STREAM-INF`）返回 null（等 ExoPlayer 选中具体清晰度变体后再索引）；
         * - 含 `#EXT-X-BYTERANGE` 返回 null（字节区间分片交由 ExoPlayer 直接 Range 请求）；
         * - 直播滑窗（无 `#EXT-X-ENDLIST` 且分片数 < 20）返回 null，避免浪费直播带宽。
         */
        internal fun parseVodMediaPlaylist(baseUrl: String, m3u8Text: String): List<String>? {
            val trimmed = m3u8Text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (!trimmed.startsWith("#EXTM3U")) return null
            if (trimmed.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return null
            if (trimmed.contains("#EXT-X-BYTERANGE", ignoreCase = true)) return null

            var hasEndList = false
            var expectSegment = false
            val out = ArrayList<String>(128)
            val lines = trimmed.lineSequence()
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#")) {
                    if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                        expectSegment = true
                    } else if (line.startsWith("#EXT-X-ENDLIST", ignoreCase = true)) {
                        hasEndList = true
                    }
                    continue
                }
                if (expectSegment) {
                    val resolved = resolveUrl(baseUrl, line)
                    if (resolved.startsWith("http://", ignoreCase = true) ||
                        resolved.startsWith("https://", ignoreCase = true)
                    ) {
                        out.add(resolved)
                    }
                    expectSegment = false
                }
            }
            if (out.isEmpty()) return null
            // 点播流通常带 #EXT-X-ENDLIST，少数不规范采集站漏写但分片数往往数十上百
            if (!hasEndList && out.size < 20) return null
            return out
        }

        internal fun resolveUrl(baseUrl: String, ref: String): String {
            if (ref.startsWith("http://", ignoreCase = true) ||
                ref.startsWith("https://", ignoreCase = true)
            ) return ref
            return runCatching { URI(baseUrl).resolve(ref).toString() }.getOrElse {
                when {
                    ref.startsWith("//") -> {
                        val scheme = baseUrl.substringBefore("://", "https")
                        "$scheme:$ref"
                    }
                    ref.startsWith("/") -> {
                        val origin = baseUrl.substringBefore("://", "https") + "://" +
                            baseUrl.substringAfter("://").substringBefore("/")
                        origin + ref
                    }
                    else -> {
                        val dir = baseUrl.substringBefore('?').substringBeforeLast('/') + "/"
                        dir + ref
                    }
                }
            }
        }
    }
}

/**
 * 透明包装 [DataSource]：
 * - 对 `.m3u8` 文本流旁路抄送给 [HlsSegmentPrefetcher.onPlaylistLoaded] 建立分片索引（不阻塞、不改内容）；
 * - 对命中的点播 HLS 分片直接从内存缓存返回或复用在途预读，同时触发后续分片并发预读；
 * - 实时向 [PlayerTransferMeter] 上报所有主链路下载字节数。
 */
@UnstableApi
internal class PrefetchingDataSource(
    private val upstream: DataSource,
    private val prefetcher: HlsSegmentPrefetcher?,
    private val transferMeter: PlayerTransferMeter,
    private val livePrewarmer: LiveChannelPrewarmer? = null,
) : DataSource {

    private var cachedBytes: ByteArray? = null
    private var cachedUri: Uri? = null
    private var cachedOffset: Int = 0
    private var cachedRemaining: Int = 0

    private var capturingPlaylist: Boolean = false
    private var playlistResolvedUrl: String = ""
    private var playlistCapture: ByteArrayOutputStream? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        clearLocalState()
        val uriStr = dataSpec.uri.toString()
        val isHttp = uriStr.startsWith("http://", ignoreCase = true) ||
            uriStr.startsWith("https://", ignoreCase = true)

        // 直播换台预热命中：清单或起播首片已在内存中，0ms 瞬时返回
        if (isHttp && livePrewarmer != null && dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
            val hit = livePrewarmer.consume(uriStr)
            if (hit != null) {
                cachedBytes = hit.bytes
                cachedUri = Uri.parse(hit.finalUrl)
                cachedOffset = 0
                cachedRemaining = hit.bytes.size
                return hit.bytes.size.toLong()
            }
        }

        // 仅对完整分片请求（非 Range 请求）尝试命中/触发 HLS 并发预读
        if (isHttp && prefetcher != null && dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
            val segIdx = prefetcher.indexOfSegment(uriStr)
            if (segIdx >= 0) {
                val hit = prefetcher.acquireOrSchedule(uriStr, segIdx)
                if (hit != null) {
                    cachedBytes = hit.bytes
                    cachedUri = Uri.parse(hit.finalUrl)
                    cachedOffset = 0
                    cachedRemaining = hit.bytes.size
                    return hit.bytes.size.toLong()
                }
            }
        }

        val length = upstream.open(dataSpec)
        val resolvedUri = (upstream.uri ?: dataSpec.uri).toString()
        if (isHttp && prefetcher != null && looksLikeM3u8(resolvedUri, upstream.responseHeaders)) {
            capturingPlaylist = true
            playlistResolvedUrl = resolvedUri
            playlistCapture = ByteArrayOutputStream(32 * 1024)
        }
        return length
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val cached = cachedBytes
        if (cached != null) {
            if (cachedRemaining <= 0) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length, cachedRemaining)
            System.arraycopy(cached, cachedOffset, buffer, offset, toRead)
            cachedOffset += toRead
            cachedRemaining -= toRead
            return toRead
        }

        val read = upstream.read(buffer, offset, length)
        if (read > 0) {
            transferMeter.onBytesTransferred(read)
            if (capturingPlaylist) {
                val cap = playlistCapture
                if (cap != null && cap.size() + read <= MAX_PLAYLIST_CAPTURE_BYTES) {
                    cap.write(buffer, offset, read)
                } else {
                    capturingPlaylist = false
                    playlistCapture = null
                }
            }
        } else if (read == C.RESULT_END_OF_INPUT && capturingPlaylist) {
            flushPlaylistCapture()
        }
        return read
    }

    override fun getUri(): Uri? = cachedUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (cachedBytes != null) emptyMap() else upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        if (capturingPlaylist) {
            flushPlaylistCapture()
        }
        val wasCached = cachedBytes != null
        clearLocalState()
        if (!wasCached) {
            upstream.close()
        }
    }

    private fun flushPlaylistCapture() {
        val cap = playlistCapture
        val url = playlistResolvedUrl
        capturingPlaylist = false
        playlistCapture = null
        playlistResolvedUrl = ""
        if (cap != null && cap.size() > 0 && url.isNotBlank()) {
            val text = runCatching { cap.toString("UTF-8") }.getOrNull()
            if (!text.isNullOrBlank()) {
                prefetcher?.onPlaylistLoaded(url, text)
            }
        }
    }

    private fun clearLocalState() {
        cachedBytes = null
        cachedUri = null
        cachedOffset = 0
        cachedRemaining = 0
        capturingPlaylist = false
        playlistResolvedUrl = ""
        playlistCapture = null
    }

    companion object {
        private const val MAX_PLAYLIST_CAPTURE_BYTES = 2 * 1024 * 1024 // 最多捕获 2 MB 清单文本

        private fun looksLikeM3u8(url: String, headers: Map<String, List<String>>): Boolean {
            val lower = url.lowercase()
            if (lower.contains(".m3u8") || lower.contains("/m3u8") ||
                lower.contains("type=m3u8") || lower.contains("/hls")
            ) return true
            for ((k, vals) in headers) {
                if (k.equals("Content-Type", ignoreCase = true)) {
                    if (vals.any { it.contains("mpegurl", ignoreCase = true) }) return true
                }
            }
            return false
        }
    }
}
