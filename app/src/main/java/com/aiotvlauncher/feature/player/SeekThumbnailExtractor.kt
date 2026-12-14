package com.aiotvlauncher.feature.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.aiotvlauncher.data.net.PlaybackHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * 播放器进度条拖动 / 遥控器快进时的双引擎预览帧抽取器。
 *
 * 1. **HLS `.m3u8` 点播引擎**（解决 Android `MediaMetadataRetriever` 直接对 `.m3u8` 抽帧失败的问题）：
 *    - 使用独立短超时 `OkHttpClient`（继承 `PlaybackHttp.client` 的 DoH/代理/TLS，4s 连接 / 5s 读取 / 6s 总超时）
 *      并支持协程取消同步 `call.cancel()`，避免连续按方向键堆积慢请求；
 *    - 自动穿透 Master 清单选最低带宽轨道，解析 `#EXTINF`、`#EXT-X-MEDIA-SEQUENCE`、`#EXT-X-KEY`（AES-128）
 *      与 `#EXT-X-MAP`（fMP4 init 分片）；
 *    - 下载目标分片后自动剥离采集站常见的伪装 PNG/GIF 头至首个有效 `0x47` TS 同步字节（188 字节步长校验），
 *      再用本地 `MediaMetadataRetriever` 解码关键帧并缩放到 `240×135` 存入 32 帧 LRU 缓存。
 * 2. **直链 MP4 / MKV / 本地文件引擎**：
 *    - 带 4.5s 超时保护初始化，按 3 秒分桶抽帧并 LRU 缓存。
 * 3. **不可抽帧流（直播 / MPD / 连续解码失败）**：
 *    - 快速降级为 `UNSUPPORTED` 并通知 UI 折叠为紧凑时间胶囊，绝不长挂「正在加载预览帧…」。
 */
internal class SeekThumbnailExtractor(
    private val context: Context,
    private val clientProvider: () -> okhttp3.OkHttpClient = { PlaybackHttp.client },
    private val cachedSegmentProvider: ((String) -> ByteArray?)? = null,
    private val enablePrewarm: Boolean = true,
) {

    data class HlsSegment(
        val index: Int,
        val startMs: Long,
        val durationMs: Long,
        val url: String,
        val keyUrl: String? = null,
        val ivHex: String? = null,
        val mediaSequence: Long = 0L,
        val initUrl: String? = null,
    )

    private enum class Mode { NONE, PROGRESSIVE, HLS, UNSUPPORTED }

    private val lock = Any()
    private val configMutex = Mutex()
    @Volatile private var currentUrl: String = ""
    @Volatile private var mode: Mode = Mode.NONE
    private var retriever: MediaMetadataRetriever? = null
    private var hlsSegments: List<HlsSegment> = emptyList()
    private val aesKeys = ConcurrentHashMap<String, ByteArray>()
    private val initSegments = ConcurrentHashMap<String, ByteArray>()
    private val cache = LruCache<Long, ImageBitmap>(64)
    private val hlsConsecutiveFailures = AtomicInteger(0)
    private val prewarmExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexttv-thumb-prewarm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private fun activeProbeClient(): okhttp3.OkHttpClient =
        clientProvider().newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()

    /**
     * 零网络开销接入：ExoPlayer 通过 `PrefetchingDataSource` 刚拉完 `.m3u8` 清单时直接喂给这里，
     * 保证与播放器 100% 同一路径/同一清晰度分片表，避免二次请求或走错直连/代理通道。
     */
    fun ingestHlsPlaylist(playUrl: String, resolvedPlaylistUrl: String, m3u8Text: String) {
        val cleanKey = playUrl.trim()
        if (cleanKey.isBlank()) return
        val parsed = parseM3u8(resolvedPlaylistUrl, m3u8Text)
        if (parsed.variantUrl != null || parsed.segments.isEmpty()) return
        val totalMs = parsed.segments.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0L
        if (!parsed.isEndList && totalMs < 30_000L) return
        synchronized(lock) {
            if (currentUrl == cleanKey && mode == Mode.HLS && hlsSegments.size == parsed.segments.size) return
            resetLocked(cleanKey)
            hlsSegments = parsed.segments
            mode = Mode.HLS
        }
    }

    /**
     * 利用 `HlsSegmentPrefetcher` 已下载到内存的分片，后台低优先级提前解码出预览帧存入 LRU：
     * 零额外网络流量，用户按 → 快进未来 10–40 秒或 ← 回退时直接 0ms 出图。
     */
    fun prewarmFromCachedSegment(segUrl: String, rawBytes: ByteArray, headers: Map<String, String>) {
        if (!enablePrewarm || rawBytes.size < 188) return
        val seg: HlsSegment
        val expectedUrl: String
        synchronized(lock) {
            if (mode != Mode.HLS || hlsSegments.isEmpty()) return
            seg = hlsSegments.firstOrNull { it.url == segUrl } ?: return
            if (cache.get(seg.index.toLong()) != null) return
            expectedUrl = currentUrl
        }
        // 带外部 AES 密钥或 fMP4 init 分片的在预热阶段跳过网络拉 key，留给真正拖动时再解
        if (!seg.keyUrl.isNullOrBlank() || !seg.initUrl.isNullOrBlank()) return
        runCatching {
            prewarmExecutor.execute {
                val img = decodeRawSegmentToThumb(seg, rawBytes, offsetInSegMs = 0L, initData = null) ?: return@execute
                synchronized(lock) {
                    if (currentUrl == expectedUrl && mode == Mode.HLS) {
                        cache.put(seg.index.toLong(), img)
                    }
                }
            }
        }
    }

    /**
     * 播放起播后可在后台预热：仅提前解析轻量 `.m3u8` 分片表（纯文本几十 KB），
     * 绝不对远程 MP4/MKV 提前 `MediaMetadataRetriever.setDataSource(httpUrl)`，
     * 避免起播瞬间多开一条 Stagefright 竞争连接与播放器抢带宽或触发资源站单连接限流。
     */
    suspend fun prepare(url: String, headers: Map<String, String>) = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return@withContext
        val isHttp = cleanUrl.startsWith("http://", ignoreCase = true) ||
            cleanUrl.startsWith("https://", ignoreCase = true)
        val looksLikeHls = isHttp && (
            cleanUrl.contains(".m3u8", ignoreCase = true) ||
                cleanUrl.contains("/m3u8", ignoreCase = true) ||
                cleanUrl.contains("/hls", ignoreCase = true) ||
                cleanUrl.contains("type=m3u8", ignoreCase = true)
            )
        if (!looksLikeHls) return@withContext
        ensureConfigured(cleanUrl, headers)
    }

    private suspend fun ensureConfigured(cleanUrl: String, headers: Map<String, String>) {
        synchronized(lock) {
            if (cleanUrl == currentUrl && mode != Mode.NONE) return
        }
        configMutex.withLock {
            synchronized(lock) {
                if (cleanUrl == currentUrl && mode != Mode.NONE) return
            }
            if (cleanUrl.isBlank() || cleanUrl.contains(".mpd", ignoreCase = true)) {
                synchronized(lock) {
                    resetLocked(cleanUrl)
                    mode = Mode.UNSUPPORTED
                }
                return
            }

            val normalizedHeaders = normalizeHeaders(headers)
            val isHttp = cleanUrl.startsWith("http://", ignoreCase = true) ||
                cleanUrl.startsWith("https://", ignoreCase = true)
            val looksLikeHls = isHttp && (
                cleanUrl.contains(".m3u8", ignoreCase = true) ||
                    cleanUrl.contains("/m3u8", ignoreCase = true) ||
                    cleanUrl.contains("/hls", ignoreCase = true) ||
                    cleanUrl.contains("type=m3u8", ignoreCase = true)
                )

            // 1) 疑似 HLS 时优先解析 m3u8 清单
            if (looksLikeHls) {
                val segs = loadHlsPlaylist(cleanUrl, normalizedHeaders, depth = 0)
                synchronized(lock) {
                    resetLocked(cleanUrl)
                    if (segs.isNotEmpty()) {
                        hlsSegments = segs
                        mode = Mode.HLS
                    } else {
                        mode = Mode.UNSUPPORTED
                    }
                }
                return
            }

            // 2) 非 HLS 走直链/本地 MediaMetadataRetriever（带 4.5s 超时保护防止 Stagefright 假死）
            val r = withTimeoutOrNull(4_500L) {
                withContext(Dispatchers.IO) {
                    openProgressiveRetriever(cleanUrl, normalizedHeaders)
                }
            }
            if (r != null) {
                synchronized(lock) {
                    resetLocked(cleanUrl)
                    retriever = r
                    mode = Mode.PROGRESSIVE
                }
                return
            }

            // 3) 兜底：部分采集站/反代 URL 不含 `.m3u8` 后缀，但实际返回的是 `#EXTM3U` 文本清单
            if (isHttp) {
                val segs = loadHlsPlaylist(cleanUrl, normalizedHeaders, depth = 0)
                synchronized(lock) {
                    resetLocked(cleanUrl)
                    if (segs.isNotEmpty()) {
                        hlsSegments = segs
                        mode = Mode.HLS
                    } else {
                        mode = Mode.UNSUPPORTED
                    }
                }
                return
            }

            synchronized(lock) {
                resetLocked(cleanUrl)
                mode = Mode.UNSUPPORTED
            }
        }
    }

    suspend fun frameAt(url: String, headers: Map<String, String>, positionMs: Long): ImageBitmap? =
        withContext(Dispatchers.IO) {
            val cleanUrl = url.trim()
            if (positionMs < 0L || cleanUrl.isBlank()) return@withContext null
            ensureConfigured(cleanUrl, headers)

            val activeMode: Mode
            val segmentsSnap: List<HlsSegment>
            synchronized(lock) {
                if (cleanUrl != currentUrl) return@withContext null
                activeMode = mode
                segmentsSnap = hlsSegments
            }

            when (activeMode) {
                Mode.UNSUPPORTED, Mode.NONE -> null
                Mode.HLS -> {
                    val seg = findSegmentAt(segmentsSnap, positionMs) ?: return@withContext null
                    val cacheKey = seg.index.toLong()
                    synchronized(lock) {
                        cache.get(cacheKey)?.let { return@withContext it }
                    }
                    val offsetInSegMs = (positionMs - seg.startMs).coerceIn(0L, seg.durationMs)
                    val img = extractHlsSegmentFrame(seg, offsetInSegMs, normalizeHeaders(headers))
                    if (img != null) {
                        hlsConsecutiveFailures.set(0)
                        synchronized(lock) {
                            if (cleanUrl == currentUrl) cache.put(cacheKey, img)
                        }
                    } else {
                        val fails = hlsConsecutiveFailures.incrementAndGet()
                        synchronized(lock) {
                            if (cleanUrl == currentUrl && cache.size() == 0 && fails >= 3) {
                                mode = Mode.UNSUPPORTED
                            }
                        }
                    }
                    img
                }
                Mode.PROGRESSIVE -> {
                    val bucketMs = (positionMs / BUCKET_MS) * BUCKET_MS
                    val r: MediaMetadataRetriever
                    synchronized(lock) {
                        cache.get(bucketMs)?.let { return@withContext it }
                        r = retriever ?: return@withContext null
                    }
                    val bmp = withTimeoutOrNull(4_000L) {
                        decodeRetrieverFrame(r, bucketMs * 1000L)
                    }
                    if (bmp == null) {
                        synchronized(lock) {
                            if (cleanUrl == currentUrl && cache.size() == 0) mode = Mode.UNSUPPORTED
                        }
                        return@withContext null
                    }
                    val img = bmp.asImageBitmap()
                    synchronized(lock) {
                        if (cleanUrl == currentUrl) cache.put(bucketMs, img)
                    }
                    img
                }
            }
        }

    fun release() {
        synchronized(lock) {
            resetLocked("")
            mode = Mode.NONE
        }
        aesKeys.clear()
        initSegments.clear()
        runCatching { prewarmExecutor.shutdownNow() }
    }

    private fun resetLocked(newUrl: String) {
        runCatching { retriever?.release() }
        retriever = null
        hlsSegments = emptyList()
        cache.evictAll()
        hlsConsecutiveFailures.set(0)
        currentUrl = newUrl
    }

    private fun normalizeHeaders(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var hasUa = false
        for ((k, v) in raw) {
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            out[k] = v
        }
        if (!hasUa) out["User-Agent"] = DEFAULT_UA
        return out
    }

    private fun openProgressiveRetriever(url: String, headers: Map<String, String>): MediaMetadataRetriever? {
        val r = MediaMetadataRetriever()
        val ok = runCatching {
            when {
                url.startsWith("file://", ignoreCase = true) -> {
                    val path = Uri.parse(url).path.orEmpty()
                    if (path.isBlank()) error("empty file path")
                    r.setDataSource(path)
                }
                url.startsWith("content://", ignoreCase = true) -> {
                    r.setDataSource(context, Uri.parse(url))
                }
                url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true) -> {
                    r.setDataSource(url, HashMap(headers))
                }
                else -> r.setDataSource(url)
            }
            true
        }.getOrDefault(false)
        if (ok) return r
        runCatching { r.release() }
        return null
    }

    private suspend fun loadHlsPlaylist(url: String, headers: Map<String, String>, depth: Int): List<HlsSegment> {
        if (depth > 3) return emptyList()
        val text = fetchSmallText(url, headers, maxBytes = 1024 * 1024) ?: return emptyList()
        if (!text.trimStart().startsWith("#EXTM3U")) return emptyList()

        val parsed = parseM3u8(url, text)
        if (parsed.variantUrl != null) {
            return loadHlsPlaylist(parsed.variantUrl, headers, depth + 1)
        }
        // 只对点播流启用（带 ENDLIST 或总时长 >= 30s），避免误把直播流当作点播
        val totalMs = parsed.segments.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0L
        if (!parsed.isEndList && totalMs < 30_000L) return emptyList()
        return parsed.segments
    }

    private suspend fun extractHlsSegmentFrame(
        seg: HlsSegment,
        offsetInSegMs: Long,
        headers: Map<String, String>,
    ): ImageBitmap? {
        // 优先 0ms 复用 HlsSegmentPrefetcher 内存里的完整预读分片，未命中再走当前播放通道按需拉取
        val rawBytes = cachedSegmentProvider?.invoke(seg.url)
            ?: fetchBytes(seg.url, headers, maxBytes = MAX_SEGMENT_BYTES)
            ?: return null
        if (rawBytes.size < 188) return null
        val decrypted = if (!seg.keyUrl.isNullOrBlank()) {
            val key = fetchAesKey(seg.keyUrl, headers) ?: return null
            decryptAes128(rawBytes, key, seg.ivHex, seg.mediaSequence) ?: return null
        } else {
            rawBytes
        }
        val initData = if (!seg.initUrl.isNullOrBlank()) {
            fetchInitSegment(seg.initUrl, headers) ?: return null
        } else null
        return decodeRawSegmentToThumb(seg, decrypted, offsetInSegMs, initData)
    }

    private fun decodeRawSegmentToThumb(
        seg: HlsSegment,
        decrypted: ByteArray,
        offsetInSegMs: Long,
        initData: ByteArray?,
    ): ImageBitmap? {
        val isFmp4 = initData != null ||
            seg.url.substringBefore('?').endsWith(".m4s", ignoreCase = true) ||
            seg.url.substringBefore('?').endsWith(".mp4", ignoreCase = true)

        val finalBytes: ByteArray = if (initData != null) {
            ByteArray(initData.size + decrypted.size).also { out ->
                System.arraycopy(initData, 0, out, 0, initData.size)
                System.arraycopy(decrypted, 0, out, initData.size, decrypted.size)
            }
        } else if (isFmp4) {
            decrypted
        } else {
            stripFakeTsPrefix(decrypted)
        }

        val ext = if (isFmp4) "mp4" else "ts"
        val tmpFile = File(context.cacheDir, "seek_thumb_${System.nanoTime()}.$ext")
        val r = MediaMetadataRetriever()
        return try {
            tmpFile.writeBytes(finalBytes)
            r.setDataSource(tmpFile.absolutePath)
            // TS 分片常带绝对流 PTS（非 0 起算），优先 getFrameAtTime(-1L) 直接取该分片首个关键帧，
            // 兼顾 Amlogic/Rockchip 等电视芯片对 getScaledFrameAtTime(.ts) 返回 null 的兼容问题。
            val bmp = runCatching { r.getFrameAtTime(-1L) }.getOrNull()?.let { scaleThumb(it) }
                ?: decodeRetrieverFrame(r, offsetInSegMs * 1000L)
                ?: decodeRetrieverFrame(r, 0L)
                ?: runCatching { r.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST) }.getOrNull()
                    ?.let { scaleThumb(it) }
            bmp?.asImageBitmap()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { r.release() }
            runCatching { tmpFile.delete() }
        }
    }

    private fun decodeRetrieverFrame(r: MediaMetadataRetriever, timeUs: Long): Bitmap? = runCatching {
        val raw = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_NEXT_SYNC)
            ?: r.getFrameAtTime(-1L)
        raw?.let { scaleThumb(it) }
    }.getOrNull()

    private fun scaleThumb(raw: Bitmap): Bitmap =
        if (raw.width > THUMB_W || raw.height > THUMB_H) {
            val ratio = minOf(THUMB_W.toFloat() / raw.width, THUMB_H.toFloat() / raw.height)
            val w = (raw.width * ratio).toInt().coerceAtLeast(1)
            val h = (raw.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(raw, w, h, true).also {
                if (it !== raw) raw.recycle()
            }
        } else {
            raw
        }

    private suspend fun fetchAesKey(keyUrl: String, headers: Map<String, String>): ByteArray? {
        aesKeys[keyUrl]?.let { return it }
        val bytes = fetchBytes(keyUrl, headers, maxBytes = 1024) ?: return null
        if (bytes.size != 16) return null
        aesKeys[keyUrl] = bytes
        return bytes
    }

    private suspend fun fetchInitSegment(initUrl: String, headers: Map<String, String>): ByteArray? {
        initSegments[initUrl]?.let { return it }
        val bytes = fetchBytes(initUrl, headers, maxBytes = 512 * 1024) ?: return null
        if (bytes.isEmpty()) return null
        initSegments[initUrl] = bytes
        return bytes
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, ivHex: String?, seq: Long): ByteArray? {
        val iv = ByteArray(16)
        val cleanHex = ivHex?.removePrefix("0x")?.removePrefix("0X")?.trim().orEmpty()
        if (cleanHex.length == 32) {
            runCatching {
                for (i in 0 until 16) {
                    iv[i] = cleanHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            }
        } else {
            // RFC 8216: 未提供 IV 时用 128 位大端序 mediaSequence
            for (i in 0 until 8) {
                iv[15 - i] = ((seq ushr (i * 8)) and 0xFFL).toByte()
            }
        }
        val alignedLen = (data.size / 16) * 16
        if (alignedLen <= 0) return null
        val input = if (alignedLen == data.size) data else data.copyOf(alignedLen)
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(input)
        }.getOrElse {
            runCatching {
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                cipher.doFinal(input)
            }.getOrNull()
        }
    }

    private suspend fun fetchSmallText(url: String, headers: Map<String, String>, maxBytes: Int): String? {
        val bytes = fetchBytes(url, headers, maxBytes) ?: return null
        return runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
    }

    private suspend fun fetchBytes(url: String, headers: Map<String, String>, maxBytes: Int): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val rb = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> rb.header(k, v) }
            val call = activeProbeClient().newCall(rb.build())
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val body = resp.body ?: return@use null
                            val ins = body.byteStream()
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(16 * 1024)
                            var total = 0
                            while (total < maxBytes && cont.isActive) {
                                val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                                if (n < 0) break
                                if (n == 0) continue
                                out.write(buf, 0, n)
                                total += n
                            }
                            out.toByteArray()
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    companion object {
        private const val BUCKET_MS = 3_000L
        private const val THUMB_W = 240
        private const val THUMB_H = 135
        private const val MAX_SEGMENT_BYTES = 4_500_000
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"

        data class ParsedM3u8(
            val variantUrl: String? = null,
            val segments: List<HlsSegment> = emptyList(),
            val isEndList: Boolean = false,
        )

        /**
         * 剥离国内采集站 HLS 分片常见的伪装图片头（PNG / GIF / 填充字节）：
         * 扫描前 4KB 寻找满足连续 3 个 188 字节步长均为 `0x47` 同步字节的真实 MPEG-TS 起点。
         */
        fun stripFakeTsPrefix(data: ByteArray): ByteArray {
            if (data.size < 188) return data
            if (data[0] == 0x47.toByte() && (data.size < 376 || data[188] == 0x47.toByte())) {
                return data
            }
            val limit = minOf(data.size - 377, 4096)
            for (i in 1..limit) {
                if (data[i] == 0x47.toByte() &&
                    data[i + 188] == 0x47.toByte() &&
                    data[i + 376] == 0x47.toByte()
                ) {
                    return data.copyOfRange(i, data.size)
                }
            }
            return data
        }

        /** 解析 M3U8 清单（兼容 Master 多码率清单、相对路径、#EXT-X-KEY AES-128、#EXT-X-MAP 与 #EXT-X-MEDIA-SEQUENCE）。 */
        fun parseM3u8(playlistUrl: String, text: String): ParsedM3u8 {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            // 1) Master playlist：选最低带宽变体以加速预览分片下载
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                var bestUrl: String? = null
                var bestBw = Long.MAX_VALUE
                var pendingBw: Long? = null
                for (line in lines) {
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        pendingBw = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull()
                            ?: Long.MAX_VALUE
                    } else if (!line.startsWith("#") && pendingBw != null) {
                        val abs = resolveUrl(playlistUrl, line)
                        if (abs != null && (bestUrl == null || pendingBw < bestBw)) {
                            bestBw = pendingBw
                            bestUrl = abs
                        }
                        pendingBw = null
                    }
                }
                return ParsedM3u8(variantUrl = bestUrl)
            }

            // 2) Media playlist
            var mediaSeq = 0L
            var segCounter = 0L
            var curKeyUrl: String? = null
            var curIvHex: String? = null
            var curInitUrl: String? = null
            var unsupportedKey = false
            var pendingDurMs = -1L
            var cursorMs = 0L
            var isEndList = false
            val segs = ArrayList<HlsSegment>()

            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                        mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    }
                    line.startsWith("#EXT-X-ENDLIST") -> {
                        isEndList = true
                    }
                    line.startsWith("#EXT-X-MAP:") -> {
                        val rawUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                        curInitUrl = rawUri?.let { resolveUrl(playlistUrl, it) }
                    }
                    line.startsWith("#EXT-X-KEY:") -> {
                        val method = Regex("""METHOD=([A-Za-z0-9-]+)""").find(line)?.groupValues?.get(1).orEmpty()
                        when {
                            method.equals("NONE", ignoreCase = true) -> {
                                curKeyUrl = null
                                curIvHex = null
                                unsupportedKey = false
                            }
                            method.equals("AES-128", ignoreCase = true) -> {
                                val rawUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                                curKeyUrl = rawUri?.let { resolveUrl(playlistUrl, it) }
                                curIvHex = Regex("""IV=(0[xX][0-9a-fA-F]+)""").find(line)?.groupValues?.get(1)
                                unsupportedKey = curKeyUrl == null
                            }
                            else -> {
                                unsupportedKey = true
                            }
                        }
                    }
                    line.startsWith("#EXTINF:") -> {
                        val secStr = line.substringAfter(':').substringBefore(',').trim()
                        val sec = secStr.toDoubleOrNull() ?: 0.0
                        pendingDurMs = (sec * 1000.0).toLong().coerceAtLeast(100L)
                    }
                    !line.startsWith("#") && pendingDurMs > 0L -> {
                        val abs = resolveUrl(playlistUrl, line)
                        if (abs != null && !unsupportedKey) {
                            segs += HlsSegment(
                                index = segs.size,
                                startMs = cursorMs,
                                durationMs = pendingDurMs,
                                url = abs,
                                keyUrl = curKeyUrl,
                                ivHex = curIvHex,
                                mediaSequence = mediaSeq + segCounter,
                                initUrl = curInitUrl,
                            )
                        }
                        segCounter++
                        cursorMs += pendingDurMs
                        pendingDurMs = -1L
                    }
                }
            }
            return ParsedM3u8(segments = segs, isEndList = isEndList)
        }

        fun findSegmentAt(segments: List<HlsSegment>, positionMs: Long): HlsSegment? {
            if (segments.isEmpty()) return null
            if (positionMs <= 0L) return segments.first()
            var lo = 0
            var hi = segments.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val seg = segments[mid]
                val end = seg.startMs + seg.durationMs
                when {
                    positionMs < seg.startMs -> hi = mid - 1
                    positionMs >= end -> lo = mid + 1
                    else -> return seg
                }
            }
            return segments[lo.coerceIn(0, segments.lastIndex)]
        }

        internal fun resolveUrl(baseUrl: String, relative: String): String? {
            val rel = relative.trim()
            if (rel.isBlank()) return null
            if (rel.startsWith("http://", ignoreCase = true) || rel.startsWith("https://", ignoreCase = true)) {
                return rel
            }
            return runCatching { URI(baseUrl).resolve(rel).toString() }.getOrNull()
        }
    }
}
