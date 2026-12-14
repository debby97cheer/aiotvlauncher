package com.aiotvlauncher.feature.player

import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.data.providers.LiveChannel
import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 直播相邻频道后台预热引擎：
 *
 * 观众停留在某频道播放 300ms 后，后台自动预热「下一台 (+1)」与「上一台 (-1)」：
 * 1. 提前走完 DNS / TCP / TLS 握手与 302 重定向（保留 OkHttp 长连接池）；
 * 2. 若目标是 HLS（`.m3u8`），将最新媒体清单与首片视频分片缓存在内存（短 TTL 9 秒，保证不落后直播进度）；
 * 3. 观众按 `↑`/`↓` 或上下滑换台时，[PrefetchingDataSource] 直接 0ms 命中内存清单与首片，
 *    配合 `keep_content_on_player_reset` 实现近乎无缝秒开切台。
 */
internal class LiveChannelPrewarmer(
    private val maxCacheBytes: Long = 6L * 1024 * 1024,
) {

    data class Entry(
        val finalUrl: String,
        val bytes: ByteArray,
        val cachedAtMs: Long,
    )

    private val lock = Any()
    private val cache = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var cachedBytes = 0L
    private val activeCalls = ArrayList<Call>()
    private val generation = AtomicInteger(0)
    private val released = AtomicBoolean(false)

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "live-prewarm").apply { isDaemon = true }
    }

    /** 预热当前频道的下一台与上一台（自动取消上一轮过期任务）。 */
    fun prewarmNeighbors(channels: List<LiveChannel>, currentIndex: Int) {
        if (released.get() || channels.size <= 1) return
        val gen = generation.incrementAndGet()
        cancelActiveCalls()

        val n = channels.size
        val nextIdx = (currentIndex + 1) % n
        val prevIdx = (currentIndex - 1 + n) % n
        val targets = buildList {
            channels.getOrNull(nextIdx)?.let { add(it) }
            if (prevIdx != nextIdx) channels.getOrNull(prevIdx)?.let { add(it) }
        }
        for (ch in targets) {
            val url = ch.urls.firstOrNull()?.trim().orEmpty()
            if (!url.startsWith("http://", ignoreCase = true) &&
                !url.startsWith("https://", ignoreCase = true)
            ) continue
            runCatching {
                executor.execute { prewarmOne(gen, url, ch.headers) }
            }
        }
    }

    /** 消费一条未过期的预热缓存（清单或首片分片），命中即 0ms 返回；过期或未命中返回 null。 */
    fun consume(url: String): Entry? {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val e = cache.remove(url) ?: return null
            cachedBytes = (cachedBytes - e.bytes.size).coerceAtLeast(0L)
            return if (now - e.cachedAtMs <= CACHE_TTL_MS) e else null
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        generation.incrementAndGet()
        cancelActiveCalls()
        synchronized(lock) {
            cache.clear()
            cachedBytes = 0L
        }
        runCatching { executor.shutdownNow() }
    }

    private fun prewarmOne(gen: Int, rawUrl: String, headers: Map<String, String>) {
        if (released.get() || generation.get() != gen) return
        val (client, _) = PlaybackHttp.pickClientFor(rawUrl)
        val (finalUrl, bytes) = fetchBounded(gen, client, rawUrl, headers, MAX_MANIFEST_BYTES, stopIfNotM3u8 = true)
            ?: return
        if (released.get() || generation.get() != gen) return

        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull().orEmpty()
        if (!text.trimStart().startsWith("#EXTM3U", ignoreCase = true)) return

        // 若是 Master 清单（#EXT-X-STREAM-INF），继续跟随第一路变体媒体清单
        val variantRef = parseFirstVariantUrl(text, finalUrl)
        val mediaUrl: String
        val mediaBytes: ByteArray
        val mediaText: String
        if (variantRef != null) {
            putCache(rawUrl, finalUrl, bytes)
            putCache(finalUrl, finalUrl, bytes)
            val (vFinal, vBytes) = fetchBounded(gen, client, variantRef, headers, MAX_MANIFEST_BYTES, stopIfNotM3u8 = true)
                ?: return
            val vText = runCatching { String(vBytes, Charsets.UTF_8) }.getOrNull().orEmpty()
            if (!vText.trimStart().startsWith("#EXTM3U", ignoreCase = true)) return
            mediaUrl = vFinal
            mediaBytes = vBytes
            mediaText = vText
            putCache(variantRef, vFinal, vBytes)
            putCache(vFinal, vFinal, vBytes)
        } else {
            mediaUrl = finalUrl
            mediaBytes = bytes
            mediaText = text
            putCache(rawUrl, finalUrl, mediaBytes)
            putCache(finalUrl, finalUrl, mediaBytes)
        }

        // 预取 1 个起播分片（ExoPlayer 直播默认从倒数第 3 片或首片起播，预取关键起播片即可大幅缩减首帧）
        val segUrls = pickInitialLiveSegments(mediaText, mediaUrl)
        for (segUrl in segUrls) {
            if (released.get() || generation.get() != gen) return
            val (sFinal, sBytes) = fetchBounded(gen, client, segUrl, headers, MAX_SEGMENT_BYTES, stopIfNotM3u8 = false)
                ?: continue
            putCache(segUrl, sFinal, sBytes)
            if (sFinal != segUrl) putCache(sFinal, sFinal, sBytes)
        }
    }

    private fun fetchBounded(
        gen: Int,
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
        stopIfNotM3u8: Boolean,
    ): Pair<String, ByteArray>? {
        val rb = Request.Builder().url(url).get()
        var hasUa = false
        for ((k, v) in headers) {
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            rb.header(k, v)
        }
        if (!hasUa) {
            rb.header("User-Agent", eu.kanade.tachiyomi.network.NetworkHelper.DEFAULT_USER_AGENT)
        }
        val call = client.newCall(rb.build())
        synchronized(lock) { activeCalls += call }
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful || released.get() || generation.get() != gen) return null
                val finalUrl = resp.request.url.toString()
                val body = resp.body ?: return null
                val cl = body.contentLength()
                if (cl > maxBytes) return null
                val ins = body.byteStream()
                val out = ByteArrayOutputStream(if (cl in 1..maxBytes) cl.toInt() else 32 * 1024)
                val buf = ByteArray(16 * 1024)
                var checkedHead = false
                while (true) {
                    if (released.get() || generation.get() != gen) {
                        call.cancel()
                        return null
                    }
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    if (stopIfNotM3u8 && !checkedHead && out.size() >= 16) {
                        checkedHead = true
                        val head = String(out.toByteArray(), 0, minOf(out.size(), 64), Charsets.UTF_8).trimStart()
                        if (!head.startsWith("#EXTM3U", ignoreCase = true)) {
                            // 连续流（如 FLV / MPEG-TS 直连）：已预热 DNS/TCP/TLS 通道，立刻断开避免空耗带宽
                            call.cancel()
                            return null
                        }
                    }
                    if (out.size() > maxBytes) {
                        call.cancel()
                        return null
                    }
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) null else finalUrl to bytes
            }
        } catch (_: Throwable) {
            null
        } finally {
            synchronized(lock) { activeCalls.remove(call) }
        }
    }

    private fun putCache(key: String, finalUrl: String, bytes: ByteArray) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            cache.remove(key)?.let { cachedBytes = (cachedBytes - it.bytes.size).coerceAtLeast(0L) }
            cache[key] = Entry(finalUrl = finalUrl, bytes = bytes, cachedAtMs = now)
            cachedBytes += bytes.size
            val it = cache.entries.iterator()
            while (cachedBytes > maxCacheBytes && it.hasNext()) {
                val oldest = it.next()
                cachedBytes = (cachedBytes - oldest.value.bytes.size).coerceAtLeast(0L)
                it.remove()
            }
        }
    }

    private fun cancelActiveCalls() {
        val snapshot = synchronized(lock) {
            val copy = activeCalls.toList()
            activeCalls.clear()
            copy
        }
        snapshot.forEach { runCatching { it.cancel() } }
    }

    companion object {
        private const val CACHE_TTL_MS = 9_000L
        private const val MAX_MANIFEST_BYTES = 512 * 1024
        private const val MAX_SEGMENT_BYTES = 2_500 * 1024

        internal fun parseFirstVariantUrl(masterText: String, baseUrl: String): String? {
            var expectUri = false
            for (raw in masterText.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    expectUri = true
                } else if (expectUri && !line.startsWith("#")) {
                    return HlsSegmentPrefetcher.resolveUrl(baseUrl, line)
                }
            }
            return null
        }

        /** 提取直播 HLS 起播最可能立刻请求的 1 个媒体分片（ExoPlayer 直播通常从倒数第 3 片开始）。 */
        internal fun pickInitialLiveSegments(mediaText: String, baseUrl: String): List<String> {
            val segs = ArrayList<String>(12)
            var expectSeg = false
            for (raw in mediaText.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    expectSeg = true
                } else if (expectSeg && !line.startsWith("#")) {
                    segs += HlsSegmentPrefetcher.resolveUrl(baseUrl, line)
                    expectSeg = false
                }
            }
            if (segs.isEmpty()) return emptyList()
            val startIdx = (segs.size - 3).coerceAtLeast(0)
            return listOf(segs[startIdx])
        }
    }
}
