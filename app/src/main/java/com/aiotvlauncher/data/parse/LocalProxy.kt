package com.aiotvlauncher.data.parse

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.PlaybackHttp
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地代理缓存：spider 的私有扩展点之一。
 *
 * 有些 spider 返回的播放地址需要带 Referer / UA / token 才拉得动，ExoPlayer 的
 * DataSource 只能带一份全局请求头；另一些 spider 直接返回 proxy:// 约定的地址，
 * 期望宿主起一个本地代理来转发。这里在 127.0.0.1 上起一个极小的 HTTP 服务：
 *
 *   GET /proxy?url=<encoded>&h=<encoded JSON headers>
 *
 * 服务端用 OkHttp 带上任意请求头去取，结果按 URL 落到磁盘缓存，
 * 之后同一个地址不再打网络。SpiderRuntime.proxy() 负责把原始地址包成这个 URL。
 */
object LocalProxy {

    private const val TAG = "LocalProxy"

    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = 0
    private var cacheDir: File? = null
    private val running = AtomicBoolean(false)
    // 使用有界线程池（8 线程）替代无界 CachedThreadPool，防止异常并发打爆电视进程线程/FD 上限
    private val pool = Executors.newFixedThreadPool(8) { r -> Thread(r, "nexttv-proxy").apply { isDaemon = true } }
    private const val MAX_CACHE_FILES = 64
    private const val MAX_CACHE_AGE_MS = 24L * 60 * 60 * 1000L
    // 仅磁盘缓存 <= 512KB 的小清单/小响应，大视频与 Range 请求一律边下边传避免内存暴涨与长阻塞
    private const val MAX_CACHEABLE_BYTES = 512 * 1024

    fun start(context: Context): Int {
        if (server != null) return port
        synchronized(this) {
            if (server != null) return port
            val dir = File(context.filesDir, "proxy_cache").apply { mkdirs() }
            cacheDir = dir
            pruneCacheDir(dir)
            val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            server = s
            port = s.localPort
            running.set(true)
            Thread({ acceptLoop(s) }, "nexttv-proxy-accept").apply { isDaemon = true }.start()
            Log.i(TAG, "本地代理已启动 127.0.0.1:$port")
            return port
        }
    }

    fun isRunning(): Boolean = server != null
    fun port(): Int = port

    /** 把原始地址包成本地代理地址；headers 会编码进 query，由代理端注入。 */
    fun wrap(original: String, headers: Map<String, String> = emptyMap()): String {
        if (!isRunning()) start(
            com.aiotvlauncher.data.spider.SpiderLoader.appContext()
                ?: return original
        )
        val h = if (headers.isEmpty()) "" else JSONObject(headers).toString()
        // 路径后缀要跟着源走：ExoPlayer 靠 URI 后缀判断 HLS，裸 /proxy 会被当成普通 MP4
        val suffix = when {
            original.contains(".m3u8", true) || original.contains(".mpd", true) -> ".m3u8"
            original.contains(".mp4", true) -> ".mp4"
            original.contains(".mkv", true) -> ".mkv"
            else -> ".m3u8"
        }
        return "http://127.0.0.1:$port/proxy$suffix?url=" +
            java.net.URLEncoder.encode(original, "UTF-8") +
            "&h=" + java.net.URLEncoder.encode(h, "UTF-8")
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        port = 0
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running.get() && !s.isClosed) {
            val client = try {
                s.accept()
            } catch (e: Throwable) {
                if (!running.get() || s.isClosed) break
                // 电视长待机网络抖动可能抛瞬时异常，短暂退避后继续接听而非直接退出线程
                runCatching { Thread.sleep(200) }
                continue
            }
            pool.execute { runCatching { handle(client) } }
        }
    }

    private fun pruneCacheDir(dir: File) {
        runCatching {
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.toList().orEmpty()
            val kept = files.filter { f ->
                if (now - f.lastModified() > MAX_CACHE_AGE_MS) {
                    f.delete()
                    false
                } else true
            }
            if (kept.size > MAX_CACHE_FILES) {
                kept.sortedBy { it.lastModified() }
                    .take(kept.size - MAX_CACHE_FILES)
                    .forEach { it.delete() }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15000
            val input = sock.getInputStream().bufferedReader()
            val line = input.readLine() ?: return
            // 解析上游可能需要的 Range 请求头（拖动进度条必走）
            var rangeHeader: String? = null
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = h.substringAfter(':').trim()
                }
            }
            if (!line.startsWith("GET ") && !line.startsWith("HEAD ")) {
                write(sock.getOutputStream(), 405, "text/plain", "method not allowed".toByteArray())
                return
            }
            val isHead = line.startsWith("HEAD ")
            val path = line.substringAfter(' ').substringBefore(" HTTP/")
            val query = path.substringAfter('?', "")
            val params = query.split("&").mapNotNull {
                val kv = it.split("=", limit = 2)
                if (kv.size != 2) null
                else kv[0] to runCatching { URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1])
            }.toMap()
            val target = params["url"].orEmpty()
            if (!target.startsWith("http", true)) {
                write(sock.getOutputStream(), 400, "text/plain", "missing url".toByteArray())
                return
            }
            val headers = mutableMapOf<String, String>()
            val h = params["h"].orEmpty()
            if (h.isNotBlank()) {
                runCatching {
                    val o = JSONObject(h)
                    o.keys().forEach { k -> headers[k] = o.optString(k) }
                }
            }
            val cached = cacheFile(target)
            if (rangeHeader.isNullOrBlank() && !isHead && cached.exists()) {
                Log.d(TAG, "命中缓存 $target")
                val bytes = cached.readBytes()
                val ct = cachedType(cached).ifBlank { "application/octet-stream" }
                write(sock.getOutputStream(), 200, ct, bytes)
                return
            }

            val reqBuilder = Request.Builder().url(target)
            if (isHead) reqBuilder.head()
            for ((k, v) in headers) {
                if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
            }
            if (!rangeHeader.isNullOrBlank()) {
                reqBuilder.header("Range", rangeHeader)
            }
            val (pickedClient, _) = PlaybackHttp.pickClientFor(target)
            try {
                pickedClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    val reason = resp.message.ifBlank { if (code == 206) "Partial Content" else "OK" }
                    val ct = resp.header("Content-Type") ?: "application/octet-stream"
                    val contentLength = resp.body.contentLength()
                    val contentRange = resp.header("Content-Range")
                    val acceptRanges = resp.header("Accept-Ranges") ?: "bytes"

                    val head = buildString {
                        append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                        append("Content-Type: ").append(ct).append("\r\n")
                        if (contentLength >= 0L) append("Content-Length: ").append(contentLength).append("\r\n")
                        if (!contentRange.isNullOrBlank()) append("Content-Range: ").append(contentRange).append("\r\n")
                        append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
                        append("Connection: close\r\n")
                        append("Access-Control-Allow-Origin: *\r\n\r\n")
                    }
                    val out = sock.getOutputStream()
                    out.write(head.toByteArray(Charsets.US_ASCII))
                    if (isHead) {
                        out.flush()
                        return
                    }

                    // 小清单（非 Range 且 <= 512KB）边透传边落盘缓存；大视频纯流式透传（零整包等待）
                    val canCache = rangeHeader.isNullOrBlank() && code in 200..299 &&
                        contentLength in 0..MAX_CACHEABLE_BYTES
                    val cap = if (canCache) ByteArrayOutputStream(contentLength.toInt().coerceAtLeast(4096)) else null
                    val buf = ByteArray(64 * 1024)
                    val stream = resp.body.byteStream()
                    var total = 0L
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                        if (cap != null && total <= MAX_CACHEABLE_BYTES) {
                            cap.write(buf, 0, n)
                        }
                    }
                    out.flush()
                    if (cap != null && total in 1..MAX_CACHEABLE_BYTES) {
                        runCatching {
                            cached.writeBytes(cap.toByteArray())
                            File(cached.absolutePath + ".type").writeText(ct)
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "代理取流失败 $target: ${e.message}")
                runCatching {
                    write(sock.getOutputStream(), 502, "text/plain", e.message.orEmpty().toByteArray())
                }
            }
        }
    }

    private fun write(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = if (code == 200) "OK" else "ERROR"
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "Access-Control-Allow-Origin: *\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun cacheFile(url: String): File =
        File(cacheDir ?: File("/tmp"), md5(url) + ".bin")

    private fun cachedType(file: File): String =
        runCatching { File(file.absolutePath + ".type").readText() }.getOrDefault("")

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
