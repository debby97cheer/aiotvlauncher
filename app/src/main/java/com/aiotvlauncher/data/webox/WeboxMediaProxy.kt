package com.aiotvlauncher.data.webox

import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater

/**
 * WeBox「内存 HLS」线路落地：把 `play()` 返回的 `manifest` 变成播放器能读的本地 URL。
 *
 * ## 为什么需要它
 * 肉視頻这类源不返回 `url`，而是把整份 HLS 清单留在 JS 内存里
 * （`play()` 里 `delete result.url`，改给 `manifest` + `processor`），因为：
 * - 清单本身可能是伪装成 PNG 的响应，直接把源 URL 丢给播放器只会拿到一张图片；
 * - 分片也带 `roUd` 载荷（甚至 zlib 压缩），需要每个响应都解一次；
 * - 分片请求要带 Referer / Origin / UA，ExoPlayer 的 DataSource 只能带一份全局头。
 *
 * WeBox 用 `mediaProcessor` 在播放器数据链路上回调脚本的 `media.request/response`。
 * 本工程不改播放器，改用工程里已有的本地代理范式（`LocalProxy` / `DramaStreamProxy`）：
 *
 * ```
 * play() → manifest ──注册──> /webox/<id>/master.m3u8
 *                              │ 重写每行 URI 为 /webox/<id>/media?u=...
 *                              └─> 播放器请求分片 → 代理回源 → 解 roUd → 回给播放器
 * ```
 *
 * `processor.response` 的两个分支（PNG 裁剪 / zlib 解压）在这里用 Kotlin 等价实现，
 * 不跑 JS 引擎：分片是高频并发请求，WebView 只能在主线程求值，逐片回调会堵死播放。
 * `processor.request` 的 headers 直接用 `play()` 返回的 `headers`（脚本已按
 * pageUrl/baseSite 构造好），并按同源规则剔除 Cookie，与脚本 `addCookie` 一致。
 */
object WeboxMediaProxy {

    private const val TAG = "WeboxMedia"
    private const val SESSION_TTL_MS = 30 * 60 * 1000L
    private const val MAX_SESSIONS = 24
    private const val MAX_INFLATE = 8 * 1024 * 1024

    private class Session(
        val id: String,
        val manifest: String,
        val baseUrl: String,
        val headers: Map<String, String>,
        val originHost: String?,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        @Volatile var lastUsed: Long = System.currentTimeMillis()
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val running = AtomicBoolean(false)

    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = 0

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "nexttv-webox-media").apply { isDaemon = true }
    }

    /** 注册一份内存清单，返回交给播放器的 URL；返回 null 表示服务没起来。 */
    fun publish(manifest: String, baseUrl: String, headers: Map<String, String>): String? {
        if (WeboxHost.appContext() == null) return null
        val p = ensureServer() ?: return null
        cleanup()
        val id = md5(manifest + System.nanoTime()).take(16)
        val host = runCatching { URI(baseUrl).host }.getOrNull()
        sessions[id] = Session(id, manifest, baseUrl, headers, host)
        val url = "http://127.0.0.1:$p/webox/$id/master.m3u8"
        Log.i(TAG, "内存 HLS 会话 $id · 清单 ${manifest.length} 字符 · $url")
        return url
    }

    /** 自检用：拉一次 master 和第一个分片，确认代理链路真的通。 */
    fun selfCheck(url: String): String = runCatching {
        val master = fetchLocal(url)
        val text = String(master, Charsets.UTF_8)
        val first = text.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return "master ${master.size}B，但清单里没有分片行"
        val seg = fetchLocal(first)
        "本地代理：master ${master.size}B · 首片 ${seg.size}B（${sniffMime(seg)}）"
    }.getOrElse { "本地代理自检失败：${it.message}" }

    private fun fetchLocal(url: String): ByteArray {
        val c = java.net.URL(url).openConnection()
        c.connectTimeout = 8_000
        c.readTimeout = 20_000
        return c.getInputStream().use { it.readBytes() }
    }

    // ───────────────────── 本地服务 ─────────────────────

    private fun ensureServer(): Int? {
        server?.let { return port }
        synchronized(this) {
            server?.let { return port }
            val s = try {
                ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            } catch (e: Exception) {
                Log.w(TAG, "本地服务启动失败：${e.message}")
                null
            } ?: return null
            server = s
            port = s.localPort
            running.set(true)
            Thread({ acceptLoop(s) }, "nexttv-webox-media-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "内存 HLS 本地服务 127.0.0.1:$port")
            return port
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running.get() && !s.isClosed) {
            val client = runCatching { s.accept() }.getOrNull() ?: break
            pool.execute { handle(client) }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 25_000
            val input = sock.getInputStream().bufferedReader()
            val line = input.readLine() ?: return
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
            }
            val out = sock.getOutputStream()
            if (!line.startsWith("GET ")) {
                write(out, 405, "text/plain", "method not allowed".toByteArray())
                return
            }
            val path = line.substringAfter("GET ").substringBefore(" HTTP/")
            val route = path.substringBefore('?')
            val parts = route.split('/').filter { it.isNotEmpty() }
            if (parts.size != 3 || parts[0] != "webox") {
                write(out, 404, "text/plain", "not found".toByteArray())
                return
            }
            val session = sessions[parts[1]] ?: run {
                write(out, 404, "text/plain", "session expired".toByteArray())
                return
            }
            session.lastUsed = System.currentTimeMillis()
            val body: ByteArray
            val type: String
            try {
                when (parts[2]) {
                    "master.m3u8" -> {
                        body = rewrite(session.manifest, session.baseUrl, session.id)
                            .toByteArray(Charsets.UTF_8)
                        type = "application/vnd.apple.mpegurl"
                    }
                    "media" -> {
                        val target = queryParams(path.substringAfter('?', ""))["u"].orEmpty()
                        if (!target.startsWith("http", true)) {
                            write(out, 400, "text/plain", "missing url".toByteArray())
                            return
                        }
                        val r = fetchMedia(session, target)
                        body = r.first
                        type = r.second
                    }
                    else -> {
                        write(out, 404, "text/plain", "not found".toByteArray())
                        return
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "取流失败 ${parts[2]}：${e.message}")
                write(out, 502, "text/plain", (e.message ?: "取流失败").toByteArray())
                return
            }
            write(out, 200, type, body)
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

    // ───────────────────── 清单重写 ─────────────────────

    private val uriAttr = Regex("URI=\"([^\"]+)\"", RegexOption.IGNORE_CASE)

    /**
     * 把清单里所有 URL 指回本地代理：
     * - 分片行（`seg.ts` / 子清单）整行替换；
     * - `#EXT-X-KEY` / `#EXT-X-MAP` 的 `URI="..."` 属性替换，密钥请求也要带同源头。
     */
    private fun rewrite(manifest: String, base: String, id: String): String =
        manifest.lineSequence().map { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") && uriAttr.containsMatchIn(t) -> uriAttr.replace(t) { m ->
                    "URI=\"" + proxyUrl(absolute(m.groupValues[1], base), id) + "\""
                }
                t.startsWith("#") -> line
                else -> proxyUrl(absolute(t, base), id)
            }
        }.joinToString("\n")

    private fun proxyUrl(target: String, id: String): String {
        if (!target.startsWith("http", true)) return target
        return "http://127.0.0.1:$port/webox/$id/media?u=" +
            URLEncoder.encode(target, "UTF-8")
    }

    private fun absolute(ref: String, base: String): String {
        if (ref.startsWith("http", true) || ref.startsWith("data:", true)) return ref
        return runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)
    }

    // ───────────────────── 分片请求 / 解码 ─────────────────────

    private fun fetchMedia(session: Session, target: String): Pair<ByteArray, String> {
        val builder = Request.Builder().url(target)
        val sameOrigin = runCatching { URI(target).host == session.originHost }.getOrDefault(false)
        for ((k, v) in session.headers) {
            if (k.equals("Host", true) || k.equals("Content-Length", true)) continue
            // 脚本 `media.request` 明确「不把源站 Cookie 带到 CDN」。
            if (k.equals("Cookie", true) && !sameOrigin) continue
            builder.header(k, v)
        }
        WeboxHost.client().newCall(builder.get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            var data = resp.body?.bytes() ?: ByteArray(0)
            var mime = resp.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
            // 伪装 PNG：解出 roUd 载荷后 mime 要重新嗅探，否则播放器拿到 image/png。
            unwrapRouPng(data)?.let {
                data = it
                mime = sniffMime(data)
            }
            if (isPlaylist(data, mime)) {
                // 子清单（可能也包在 PNG 里）递归重写，分片 URL 才能继续走代理。
                data = rewrite(String(data, Charsets.UTF_8), target, session.id)
                    .toByteArray(Charsets.UTF_8)
                mime = "application/vnd.apple.mpegurl"
            }
            return data to mime.ifBlank { sniffMime(data) }
        }
    }

    private fun isPlaylist(data: ByteArray, mime: String): Boolean {
        if (mime.contains("mpegurl", true) || mime.contains("m3u8", true)) return true
        if (data.isEmpty()) return false
        val head = String(data.copyOfRange(0, minOf(32, data.size)), Charsets.UTF_8)
        return head.trimStart('\uFEFF').startsWith("#EXTM3U")
    }

    private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /**
     * 还原 roUd 载荷：PNG chunk 布局是 length(4) + type(4) + data + crc(4)，
     * `roUd` 的 data 第 1 字节是 flags（0=裸数据，1=zlib），其后才是媒体字节。
     * 与脚本 `findRouPngPayload / inflateRouZlib` 等价。
     */
    private fun unwrapRouPng(data: ByteArray): ByteArray? {
        if (data.size < 8) return null
        for (i in pngSignature.indices) if (data[i] != pngSignature[i]) return null
        var offset = 8
        var payload: ByteArray? = null
        var chunks = 0
        while (offset + 12 <= data.size && chunks++ < 4096) {
            val len = u32(data, offset)
            if (len < 0 || len > data.size - offset - 12) return null
            val type = String(data, offset + 4, 4, Charsets.US_ASCII)
            if (type == "roUd" && len >= 2) {
                val flags = data[offset + 8].toInt() and 0xff
                if (flags != 0 && flags != 1) return null
                val raw = data.copyOfRange(offset + 9, offset + 9 + len - 1)
                payload = if (flags == 0) raw else inflateZlib(raw)
            }
            offset += len + 12
            if (type == "IEND") break
        }
        return payload
    }

    private fun inflateZlib(raw: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(raw)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (!inflater.finished() && out.size() < MAX_INFLATE) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /** 与脚本 `sniffMediaMime` 一致：TS 看 188 字节周期，MP4 看 box 类型。 */
    private fun sniffMime(data: ByteArray): String {
        if (data.size > 376 && data[0] == 0x47.toByte() &&
            data[188] == 0x47.toByte() && data[376] == 0x47.toByte()
        ) return "video/mp2t"
        if (data.size >= 8) {
            val tag = String(data, 4, 4, Charsets.US_ASCII)
            if (tag == "ftyp" || tag == "styp" || tag == "moof" || tag == "moov") return "video/mp4"
        }
        val head = String(data.copyOfRange(0, minOf(16, data.size)), Charsets.US_ASCII)
        if (head.startsWith("WEBVTT")) return "text/vtt"
        return "application/octet-stream"
    }

    private fun u32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    // ───────────────────── 杂项 ─────────────────────

    private fun queryParams(query: String): Map<String, String> =
        query.split('&').mapNotNull {
            val kv = it.split('=', limit = 2)
            if (kv.size != 2) null
            else kv[0] to runCatching { URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1])
        }.toMap()

    private fun cleanup() {
        val now = System.currentTimeMillis()
        for (e in sessions.entries) {
            if (now - e.value.createdAt > SESSION_TTL_MS) sessions.remove(e.key)
        }
        if (sessions.size > MAX_SESSIONS) {
            sessions.entries.sortedBy { it.value.lastUsed }
                .take(sessions.size - MAX_SESSIONS)
                .forEach { sessions.remove(it.key) }
        }
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
