package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 加密短剧的「在线播放」通道（本地代理，支持 Range，边读边解密）。
 *
 * ## 解决什么问题
 * 红果这类站点的 mp4 是 CENC(AES-128-CTR) 加密的：容器里 `tenc`/`senc` 齐全，
 * 但没有 `pssh`，ExoPlayer 的 DRM 会话起不来。
 * 旧做法是**整集下载 → 解密 → 播本地文件**，用户看到的就是"点一集先等它下完"。
 *
 * ## 现在的做法
 * 1. 只取文件头/尾（约 2 MB）解析出索引：每帧的偏移、长度、IV
 * 2. 起一个本地 HTTP 服务，**支持 Range 与 206 响应**
 * 3. 播放器请求哪一段，就回源取那一段、就地解密那一段、返回
 *
 * 播放器照常自己缓冲和 seek，观感与普通在线播放一致。
 * 这是 guoapp `app_stream.go` 的同款思路（代理按需处理密钥流），
 * 区别是它走 HLS 重写，我们走 Range 分段解密。
 *
 * ## 与「下载缓存」的分工
 * 这个类**不落盘**，纯转发。用户显式点「缓存」时才走 [DramaDownloader] 存到本地。
 */
object DramaStreamProxy {

    private const val TAG = "DramaProxy"

    /** 一个就绪的播放会话。 */
    data class Session(
        /** 交给播放器的 URL（带 .mp4 后缀，ExoPlayer 据此选 ProgressiveMediaSource）。 */
        val url: String,
        val length: Long,
        /** 会话 id，用于内部索引；URL 里也带它。 */
        val id: String,
    )

    private class Entry(
        val sourceUrl: String,
        val headers: Map<String, String>,
        val plan: DramaLocalDecoder.Index,
        val key: ByteArray,
        val length: Long,
    ) {
        @Volatile var lastUsed: Long = System.currentTimeMillis()
    }

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = 0
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "nexttv-drama-proxy").apply { isDaemon = true }
    }

    // ───────────────────── 对外 ─────────────────────

    /**
     * 准备一个可播的代理 URL。只解析索引，不下载整集。
     *
     * 失败抛 [DramaException]；调用方应回退到整集下载路径。
     */
    suspend fun prepare(
        context: Context,
        sourceUrl: String,
        keyHex: String,
        headers: Map<String, String> = emptyMap(),
    ): Session = withContext(Dispatchers.IO) {
        val key = DramaLocalDecoder.parseKey(keyHex)
            ?: throw DramaException("内容密钥格式不对（需 32 位 hex）", configError = true)

        ensureServer(context)
        cleanupStale()

        val id = Integer.toHexString((sourceUrl.hashCode() * 31 + keyHex.hashCode()))
        entries[id]?.let {
            it.lastUsed = System.currentTimeMillis()
            return@withContext session(it, id)
        }

        // 1) 探文件大小 + 抓头部找 moov
        val head = fetchRange(sourceUrl, 0, HEAD_BYTES, headers)
            ?: throw DramaException("取流失败：读不到文件头", retryable = true)
        val total = head.totalLength.takeIf { it > 0 } ?: head.data.size.toLong()

        var buf = head.data
        var plan = DramaLocalDecoder.buildIndex(buf)
        // moov 在文件尾（faststart=false）时，抓尾巴再试
        if (plan == null && total > HEAD_BYTES) {
            val tailStart = (total - TAIL_BYTES).coerceAtLeast(0)
            val tail = fetchRange(sourceUrl, tailStart, TAIL_BYTES, headers)
            if (tail != null) {
                buf = tail.data
                plan = DramaLocalDecoder.buildIndex(buf)
            }
        }
        val p = plan ?: throw DramaException("不是可解密的 MP4（找不到样本索引）")

        val e = Entry(sourceUrl, headers, p, key, total)
        entries[id] = e
        Log.i(TAG, "代理就绪 id=$id 帧=${p.sampleCount} 大小=${total / 1024}KB")
        session(e, id)
    }

    fun release(id: String) {
        entries.remove(id)
    }

    fun cleanupStale(maxAgeMs: Long = 15 * 60_000) {
        val now = System.currentTimeMillis()
        entries.entries.removeAll { now - it.value.lastUsed > maxAgeMs }
    }

    private fun session(e: Entry, id: String): Session {
        ensureServer(null)
        // 后缀必须是 .mp4：ExoPlayer 靠它选 ProgressiveMediaSource，
        // 裸路径会被当成"未知类型"而去猜 HLS。
        return Session(url = "http://127.0.0.1:$port/ds/$id.mp4", length = e.length, id = id)
    }

    // ───────────────────── 服务端 ─────────────────────

    @Synchronized
    private fun ensureServer(context: Context?) {
        if (server != null) return
        runCatching {
            val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server = s
            port = s.localPort
            running.set(true)
            Thread({ acceptLoop(s) }, "nexttv-drama-accept").apply { isDaemon = true }.start()
            Log.i(TAG, "本地解密代理启动 127.0.0.1:$port")
        }.onFailure { Log.w(TAG, "代理启动失败：${it.message}") }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running.get() && !s.isClosed) {
            val c = runCatching { s.accept() }.getOrNull() ?: break
            pool.execute { handle(c) }
        }
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 20_000
            val input = s.getInputStream().bufferedReader()
            val requestLine = input.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", true)) rangeHeader = h.substringAfter(':').trim()
            }
            if (!requestLine.startsWith("GET ")) {
                writeText(s.getOutputStream(), 405, "method not allowed")
                return
            }
            val path = requestLine.substringAfter("GET ").substringBefore(" HTTP/")
            // /ds/<id>.mp4
            val id = path.substringAfter("/ds/", "").substringBefore(".mp4")
            val e = entries[id]
            if (e == null) {
                writeText(s.getOutputStream(), 404, "session not found")
                return
            }
            e.lastUsed = System.currentTimeMillis()

            val (from, to) = parseRange(rangeHeader, e.length)
            if (from < 0) {
                writeText(s.getOutputStream(), 416, "range not satisfiable")
                return
            }
            val length = (to - from + 1).coerceAtLeast(0)
            val out = s.getOutputStream()

            // 206 + Content-Range：播放器据此 seek / 判断总长
            val head = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: video/mp4\r\n" +
                "Content-Length: $length\r\n" +
                "Content-Range: bytes $from-$to/${e.length}\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.flush()

            runCatching {
                streamDecrypted(e, from, to, out)
            }.onFailure { Log.w(TAG, "流式解密失败 ${it.message}") }
            runCatching { out.flush() }
        }
    }

    /**
     * 分段解密并写回。
     *
     * 按「样本」为最小单位处理：请求区间可能从某帧中间开始，
     * 这时把整帧取回来解密，再只写区间覆盖的那部分。
     * 因为 CTR 是流式密码，单帧从任意位置开始解需要推计数器；取整帧更简单可靠，
     * 单帧最多几百 KB，代价可以接受。
     */
    private fun streamDecrypted(e: Entry, from: Long, to: Long, out: OutputStream) {
        if (to < from) return
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        val keySpec = SecretKeySpec(e.key, "AES")

        var cursor = from
        while (cursor <= to) {
            val chunkEnd = minOf(to, cursor + STREAM_CHUNK_BYTES - 1L)
            val want = (chunkEnd - cursor + 1L).toInt()
            val raw = fetchRange(e.sourceUrl, cursor, want, e.headers)
                ?: throw DramaException("回源失败 $cursor-$chunkEnd", retryable = true)
            val buf = raw.data
            if (buf.isEmpty()) break
            val chunkStart = cursor
            val actualEnd = chunkStart + buf.size - 1L

            for (track in e.plan.tracks) {
                for (i in track.sampleOffsets.indices) {
                    val sOff = track.sampleOffsets[i]
                    val sSize = track.sampleSizes[i]
                    if (sSize <= 0) continue
                    val sEnd = sOff + sSize - 1L
                    if (sEnd < chunkStart || sOff > actualEnd) continue

                    val copyStart = maxOf(sOff, chunkStart)
                    val copyEnd = minOf(sEnd, actualEnd)
                    val copyLen = (copyEnd - copyStart + 1L).toInt()
                    if (copyLen <= 0) continue

                    val enc = ByteArray(sSize)
                    val preLen = (copyStart - sOff).toInt()
                    if (preLen > 0) {
                        val pre = fetchRange(e.sourceUrl, sOff, preLen, e.headers) ?: continue
                        if (pre.data.size < preLen) continue
                        System.arraycopy(pre.data, 0, enc, 0, preLen)
                    }
                    val bufOff = (copyStart - chunkStart).toInt()
                    System.arraycopy(buf, bufOff, enc, preLen, copyLen)
                    val postLen = sSize - preLen - copyLen
                    if (postLen > 0) {
                        val post = fetchRange(e.sourceUrl, copyEnd + 1L, postLen, e.headers) ?: continue
                        if (post.data.size < postLen) continue
                        System.arraycopy(post.data, 0, enc, preLen + copyLen, postLen)
                    }

                    cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(track.sampleIvs[i]))
                    val plain = runCatching { cipher.doFinal(enc) }.getOrNull() ?: continue
                    if (plain.size >= preLen + copyLen) {
                        System.arraycopy(plain, preLen, buf, bufOff, copyLen)
                    }
                }
            }
            out.write(buf)
            out.flush()
            cursor = actualEnd + 1L
        }
    }

    /** 解析 `bytes=a-b` / `bytes=a-`。无 Range 时返回全片。 */
    private fun parseRange(header: String?, total: Long): Pair<Long, Long> {
        if (header.isNullOrBlank()) return 0L to (total - 1)
        val spec = header.substringAfter("bytes=", "").substringBefore(',')
        val a = spec.substringBefore('-').trim()
        val b = spec.substringAfter('-', "").trim()
        return if (a.isEmpty()) {
            // bytes=-N 表示最后 N 字节
            val n = b.toLongOrNull() ?: return -1L to -1L
            (total - n).coerceAtLeast(0) to (total - 1)
        } else {
            val from = a.toLongOrNull() ?: return -1L to -1L
            val to = if (b.isEmpty()) total - 1 else (b.toLongOrNull() ?: (total - 1))
            if (from >= total) -1L to -1L else from to to.coerceAtMost(total - 1)
        }
    }

    private fun writeText(out: OutputStream, code: Int, msg: String) {
        val body = msg.toByteArray()
        val head = "HTTP/1.1 $code ERROR\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }

    // ───────────────────── 回源 ─────────────────────

    private class Chunk(val data: ByteArray, val totalLength: Long)

    private fun fetchRange(
        url: String,
        start: Long,
        size: Int,
        headers: Map<String, String>,
    ): Chunk? {
        if (size <= 0) return Chunk(ByteArray(0), -1)
        val end = start + size - 1
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=$start-$end")
            .header("User-Agent", UA)
            .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
            .build()
        // CDN 在播放中途常直接 RST（`Connection reset`）。OkHttp 的
        // retryOnConnectionFailure 只覆盖建连阶段，读到 body 时断开必须自己重发同一个 Range。
        // 之前这里一次失败就返回 null → 上游「流式解密失败」→ 播放器被释放回详情页。
        repeat(3) { attempt ->
            try {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body
                    if (!resp.isSuccessful || body == null) {
                        // 200 = 该 CDN 不支持 Range，重试也没用
                        if (resp.code == 200) return null
                        throw java.io.IOException("回源 HTTP ${resp.code}")
                    }
                    val total = resp.header("Content-Range")
                        ?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                    return Chunk(body.bytes(), total)
                }
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "回源重试 ${attempt + 1}/3：$start-$end " +
                        "${e.javaClass.simpleName} ${e.message?.take(40).orEmpty()}",
                )
                if (attempt == 2) return null
                runCatching { Thread.sleep(200L * (attempt + 1)) }
            }
        }
        return null
    }

    private const val STREAM_CHUNK_BYTES = 2 * 1024 * 1024
    private const val HEAD_BYTES = 2 * 1024 * 1024
    private const val TAIL_BYTES = 1024 * 1024
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
}
