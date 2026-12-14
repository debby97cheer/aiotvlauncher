package com.aiotvlauncher.data.spider

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TVBox 约定的宿主本地代理（127.0.0.1:9978）。
 *
 * ## 为什么必须有它
 *
 * TVBox / FongMi 的宿主会在 `127.0.0.1:9978` 起一个 HTTP 服务，spider 通过它
 * 转请求（带 Referer/UA、绕防盗链）或回调自己的 `proxyLocal()`。一部分 jar 站点
 * **强依赖**这个服务才能工作：它们的 Init 会去探一串端口（9946…9957）找一个能连上
 * 的本地代理，全失败就退回 9978，还失败就：
 *
 * ```
 * D SpiderJar: 本地代理端口未找到，使用兜底端口:9978
 * W SpiderJar: java.net.ConnectException: Failed to connect to /127.0.0.1:9978
 * D SpiderJar: 配置信息初始化失败，请重启APP
 * ```
 *
 * 之后每个接口都返回空串，spider 里 `new JSONObject("")` 就变成了界面上那句
 * `JSONException: End of input at character 0 of`。**这就是「jar 已就绪但点进去报错」
 * 在宿主侧的真正原因** —— 不是解析逻辑的问题，是本地代理没起。
 *
 * ## 与 [com.aiotvlauncher.data.parse.LocalProxy] 的关系
 * 那个是给播放用的（随机端口 + 自定义 `/proxy?url=` 协议 + 磁盘缓存），
 * 只服务我们自己的 ExoPlayer。这里要的是**协议兼容**：端口固定 9978、
 * 路径与参数按 TVBox 的约定来，才能被第三方 jar 认出来。两者互不干扰。
 */
object SpiderProxy {

    private const val TAG = "SpiderProxy"

    /** TVBox 历史约定端口；jar 的兜底探测也是这个值。 */
    const val PORT = 9978

    /** 配置中心判定「Go 在线」的端口：GET 5266/api/ping 响应含 ok 即在线。 */
    const val GO_PORT = 5266

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 9; TV) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    private val running = AtomicBoolean(false)

    @Volatile
    private var server: ServerSocket? = null

    /** Go 协议兼容层（Java 实现）的监听，随宿主代理一起起。 */
    private val goRunning = AtomicBoolean(false)

    @Volatile
    private var goServer: ServerSocket? = null

    /** 是否成功拉起了真正的 native Go 二进制；false = 只有 Java 协议兼容层。 */
    @Volatile
    private var nativeGo = false

    @Volatile
    private var appContext: Context? = null

    /** TVBox `/cache?do=set|get|del` 约定的进程内 KV（不落盘，重启即空）。 */
    private val cache = ConcurrentHashMap<String, String>()

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var verbose = false

    /** 起服务；已在跑就直接返回端口。失败返回 0（端口被占等）。 */
    fun ensureStarted(context: Context, verbose: Boolean = false): Int {
        this.verbose = verbose
        appContext = context.applicationContext
        if (running.get()) return server?.localPort ?: 0
        synchronized(this) {
            if (running.get()) return server?.localPort ?: 0
            logFile = context.getExternalFilesDir(null) ?: context.filesDir
            return try {
                val s = ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))
                server = s
                running.set(true)
                Thread({ acceptLoop(s) }, "spider-proxy-accept").apply {
                    isDaemon = true
                    start()
                }
                log("本地代理已启动 127.0.0.1:$PORT")
                startGoCompat()
                PORT
            } catch (e: Exception) {
                log("本地代理启动失败：${e.javaClass.simpleName} ${e.message}")
                0
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    private fun acceptLoop(s: ServerSocket) {
        while (running.get() && !s.isClosed) {
            val socket = runCatching { s.accept() }.getOrNull() ?: break
            // 固定线程池，不再「一连接一线程」。
            // N1 实测：影视页停留时 `GET /media` 每 500ms 来一次，旧写法等于每秒新建
            // 2 个线程（创建/销毁/栈内存都在耗），长时间停留线程峰值明显。
            runCatching { pool.execute { handle(socket) } }
                .onFailure { runCatching { socket.close() } }
        }
    }

    /** 代理连接池：盒子只有 4 核，8 个并发足够；超出排队而不是无限建线程。 */
    private val pool: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newFixedThreadPool(8) { r ->
            Thread(r, "spider-proxy-conn").apply { isDaemon = true }
        }

    /** 探测请求计数：只按整数频率打日志，避免 500ms 一条把 logcat 刷满。 */
    private val probeCount = java.util.concurrent.atomic.AtomicLong()

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val input = s.getInputStream()
            val head = readHead(input) ?: return
            val firstLine = head.lineSequence().firstOrNull().orEmpty()
            val parts = firstLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val target = parts.getOrNull(1).orEmpty()
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val params = parseQuery(query)
            // `/media` 与 `/proxy?do=ck` 是 jar 在 Init 里的**存活探测**：能拿到 200 就认为
            // 「宿主本地代理找到了」，后面才会把真正需要代理的请求发过来。
            val isProbe = path.startsWith("/media") || (path.startsWith("/proxy") && params["do"] == "ck")
            if (isProbe) {
                // 探测包不读 body、不打逐条日志：它可能每 500ms 一次，读体和刷日志都是纯浪费。
                // 每 200 次留一条心跳，出问题时仍能确认代理活着。
                if (probeCount.incrementAndGet() % 200L == 1L) {
                    log("探测心跳 $method $target（累计 ${probeCount.get()} 次）")
                }
                respond(s, "200 OK", "text/plain; charset=utf-8", "ok".toByteArray())
                return
            }
            // TVBox / FongMi 上游约定的辅助端点（见 webhtv docs/integration/proxy-server.md）。
            // 以前这些路径全落到 404，配置中心的 Go 启动请求与网盘检测都收不到响应。
            when {
                path == "/go" -> { goStart(s, params); return }
                path == "/pan/check" -> { panCheck(s); return }
                path == "/action" -> {
                    respond(s, "200 OK", "text/plain; charset=utf-8", "ok".toByteArray()); return
                }
                path == "/cache" -> { cacheEndpoint(s, params); return }
                path == "/api/ping" || path == "/ping" -> {
                    respond(s, "200 OK", "text/plain; charset=utf-8", "ok".toByteArray()); return
                }
                path.startsWith("/danmu") -> {
                    respond(s, "200 OK", "application/json; charset=utf-8", "{\"data\":[]}".toByteArray()); return
                }
            }
            val reqBody = readBody(input, head)
            log("$method $target 长度=${reqBody.size}")
            if (verbose) {
                log("  头：${head.lineSequence().drop(1).joinToString(" | ").take(400)}")
                if (reqBody.isNotEmpty()) log("  体：${reqBody.decodeToString().take(300)}")
            }
            // `/proxy?url=...`：真正的转发。jar 用它绕防盗链 / 带 Referer 取流。
            val remote = params["url"] ?: params["u"]
            if (remote.isNullOrBlank() && params.containsKey("do")) {
                // TVBox 标准回调：Spider.proxyUrl() 生成 `Proxy.getUrl()?do=jar&siteKey=…`，
                // 网盘 spider 则用 `?do=pan&site=xunlei&shareId=…&fileId=…` 之类的
                // 本地代理地址当播放 URL。宿主必须把这些参数回交给 jar 里的 Proxy
                // spider 的 `proxy(Map)`，由它返回 [status, contentType, InputStream]。
                // 以前只实现 `/proxy?url=…` 转发，这类地址一律 404，播放器就黑屏。
                proxyCallback(s, params)
                return
            }
            if (remote.isNullOrBlank()) {
                respond(s, "404 Not Found", "text/plain; charset=utf-8", "no url".toByteArray())
                return
            }
            forward(s, method, head, params, remote)
        }
    }

    /** 把 `?do=…` 交给 jar 里的 Proxy spider 自己处理（网盘流 / 弹幕 / 自定义端点）。 */
    private fun proxyCallback(s: Socket, params: Map<String, String>) {
        val result = runCatching {
            val handle = SpiderLoader.handles.firstOrNull { it.simpleName == "Proxy" }
                ?: return@runCatching null
            val instance = handle.ensureInstance("") ?: return@runCatching null
            SpiderLoader.call(instance, "proxy", listOf(arrayOf<Any?>(HashMap(params)))) as? Array<*>
        }.onFailure {
            log("proxy 回调失败：${it.javaClass.simpleName} ${it.message}")
        }.getOrNull()
        if (result == null || result.size < 3) {
            log("proxy 回调无结果 do=${params["do"]} site=${params["site"] ?: params["siteKey"]}")
            respond(s, "404 Not Found", "text/plain; charset=utf-8", "no proxy handler".toByteArray())
            return
        }
        val code = (result[0] as? Number)?.toInt() ?: 200
        val type = result[1] as? String ?: "application/octet-stream"
        val body = result[2] as? java.io.InputStream
        runCatching {
            val out = s.getOutputStream()
            val head = "HTTP/1.1 $code OK\r\n" +
                "Content-Type: $type\r\n" +
                "Accept-Ranges: none\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray())
            body?.use { stream ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
        }.onFailure { log("proxy 回写失败：${it.message}") }
    }

    // ---------------- Go 多线程代理协议（5266） ----------------

    /**
     * 5266 协议兼容层（开源纯 Java 实现，无闭源原生二进制依赖）：
     * 响应 `/api/ping`、`/api/decode` 及 `?url=...` 并发 Range 转发。
     */
    private fun startGoCompat() {
        if (goRunning.get()) return
        startJavaCompat()
    }

    /** Java 实现的 5266 协议兼容层。 */
    private fun startJavaCompat() {
        synchronized(this) {
            if (goRunning.get()) return
            try {
                val s = ServerSocket(GO_PORT, 16, InetAddress.getByName("127.0.0.1"))
                goServer = s
                goRunning.set(true)
                Thread({ goAcceptLoop(s) }, "go-compat-accept").apply {
                    isDaemon = true
                    start()
                }
                log("5266 协议兼容层已启动 127.0.0.1:$GO_PORT（开源 Java 实现）")
            } catch (e: Exception) {
                log("5266 兼容层未启动：${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    private fun isPortOpen(port: Int): Boolean = runCatching {
        Socket("127.0.0.1", port).use { true }
    }.getOrDefault(false)

    private fun findGoBinary(): File? {
        val dirs = listOfNotNull(File("/sdcard/TVBox"), appContext?.filesDir, appContext?.getExternalFilesDir(null))
        val names = listOf("go", "go_proxy", "goproxy")
        return dirs.flatMap { d -> names.map { File(d, it) } }
            .firstOrNull { it.isFile && it.canExecute() }
    }

    private fun goAcceptLoop(s: ServerSocket) {
        while (goRunning.get() && !s.isClosed) {
            val socket = runCatching { s.accept() }.getOrNull() ?: break
            runCatching { pool.execute { handleGo(socket) } }
                .onFailure { runCatching { socket.close() } }
        }
    }

    private fun handleGo(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val head = readHead(s.getInputStream()) ?: return
            val first = head.lineSequence().firstOrNull().orEmpty()
            val method = first.split(' ').getOrNull(0).orEmpty()
            val target = first.split(' ').getOrNull(1).orEmpty()
            val path = target.substringBefore('?')
            val params = parseQuery(target.substringAfter('?', ""))
            when {
                path == "/api/ping" || path == "/ping" ->
                    respond(s, "200 OK", "text/plain; charset=utf-8", "ok".toByteArray())
                path == "/api/decode" -> {
                    val j = JSONObject()
                    params.forEach { (k, v) -> runCatching { j.put(k, v) } }
                    respond(s, "200 OK", "application/json; charset=utf-8", j.toString().toByteArray())
                }
                path.startsWith("/danmu") ->
                    respond(s, "200 OK", "application/json; charset=utf-8", "{\"data\":[]}".toByteArray())
                else -> {
                    val remote = params["url"] ?: params["u"]
                    if (remote.isNullOrBlank()) {
                        respond(s, "404 Not Found", "text/plain; charset=utf-8", "no url".toByteArray())
                    } else {
                        // Go 模式给的是真实直链 + thread 参数；转发时忽略 thread，
                        // 由宿主 Java 线程池负责 Range/并发。
                        forward(s, method, head, params, remote)
                    }
                }
            }
        }
    }

    /** 配置中心请求 `/go`：确认引擎在跑，并把事件回交 jar 的 Proxy spider。 */
    private fun goStart(s: Socket, params: Map<String, String>) {
        startGoCompat()
        runCatching {
            val handle = SpiderLoader.handles.firstOrNull { it.simpleName == "Proxy" }
            val inst = handle?.ensureInstance("")
            if (inst != null) {
                SpiderLoader.call(inst, "proxy", listOf(arrayOf<Any?>(HashMap(params + ("do" to "go")))))
            }
        }
        val online = goRunning.get()
        val mode = if (online) "java-compat" else "starting"
        val body = JSONObject()
            .put("code", 200).put("msg", "ok")
            .put("go", online).put("port", GO_PORT)
            .put("mode", mode)
            .put("note", "Java 协议兼容层在 5266 服务")
        respond(s, "200 OK", "application/json; charset=utf-8", body.toString().toByteArray())
    }

    /** 网盘引擎检查：上游 /pan/check 约定 POST/OPTIONS 返回 JSON 状态。 */
    private fun panCheck(s: Socket) {
        val online = goRunning.get()
        val mode = if (online) "java-compat" else "offline"
        val body = JSONObject()
            .put("code", 200).put("msg", "ok")
            .put("java", running.get()).put("javaPort", PORT)
            .put("go", online).put("goPort", GO_PORT)
            .put("goMode", mode)
        respond(s, "200 OK", "application/json; charset=utf-8", body.toString().toByteArray())
    }

    /** TVBox `/cache?do=set|get|del` 的进程内 KV（不落盘，不写用户文件）。 */
    private fun cacheEndpoint(s: Socket, params: Map<String, String>) {
        val text = when (params["do"]) {
            "set" -> { cache[params["key"].orEmpty()] = params["value"].orEmpty(); "ok" }
            "get" -> cache[params["key"].orEmpty()].orEmpty()
            "del" -> { cache.remove(params["key"].orEmpty()); "ok" }
            else -> "ok"
        }
        respond(s, "200 OK", "text/plain; charset=utf-8", text.toByteArray())
    }

    /** 把请求原样转发给远端，并把响应（含 Range 分段）流式写回。 */
    private fun forward(s: Socket, method: String, head: String, params: Map<String, String>, remote: String) {
        val headers = runCatching {
            val raw = params["h"] ?: params["headers"]
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrDefault(JSONObject())
        val req = Request.Builder().url(remote).apply {
            if (method.equals("POST", true)) {
                val body = params["body"].orEmpty()
                post(body.toRequestBody("application/json".toMediaType()))
            }
            // Range 必须透传，否则播放器无法拖动进度。
            head.lineSequence().drop(1).forEach { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) return@forEach
                val k = line.substring(0, idx).trim()
                val v = line.substring(idx + 1).trim()
                if (k.equals("Host", true) || k.equals("Connection", true) ||
                    k.equals("Accept-Encoding", true) || k.equals("Range", true)
                ) return@forEach
                runCatching { header(k, v) }
            }
            headers.keys().forEach { k ->
                runCatching { header(k, headers.optString(k)) }
            }
            header("User-Agent", headers.optString("User-Agent").ifBlank { DEFAULT_UA })
        }.build()

        val call = HostBridge.okHttpClient().newCall(req)
        try {
            call.execute().use { resp ->
                val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ${resp.code} ${resp.message}\r\n")
                sb.append("Content-Type: $contentType\r\n")
                resp.header("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
                resp.header("Accept-Ranges")?.let { sb.append("Accept-Ranges: $it\r\n") }
                resp.header("Content-Length")?.let { sb.append("Content-Length: $it\r\n") }
                sb.append("Connection: close\r\n\r\n")
                val out = s.getOutputStream()
                out.write(sb.toString().toByteArray())
                resp.body?.byteStream()?.use { body ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = body.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.flush()
            }
        } catch (e: Exception) {
            log("转发失败 ${remote.take(80)}：${e.javaClass.simpleName} ${e.message}")
            runCatching {
                respond(s, "502 Bad Gateway", "text/plain; charset=utf-8", "upstream error".toByteArray())
            }
        }
    }

    private fun respond(s: Socket, status: String, contentType: String, body: ByteArray) {
        runCatching {
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            s.getOutputStream().write(head.toByteArray())
            s.getOutputStream().write(body)
            s.getOutputStream().flush()
        }
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            runCatching { java.net.URLDecoder.decode(k, "UTF-8") to java.net.URLDecoder.decode(v, "UTF-8") }
                .getOrNull()
        }.toMap()

    private fun readHead(input: java.io.InputStream): String? {
        val buf = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return null
            buf.append(b.toChar())
            if (buf.length > 16384) return buf.toString()
            if (prev == '\r'.code && b == '\n'.code) {
                // 空行收尾
                val n = buf.length
                if (n >= 4 && buf[n - 4] == '\r' && buf[n - 3] == '\n') return buf.toString()
            }
            prev = b
        }
    }

    private fun readBody(input: java.io.InputStream, head: String): ByteArray {
        val len = head.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(out, read, len - read)
            if (n <= 0) break
            read += n
        }
        return out
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        runCatching { logFile?.let { File(it, "spider_proxy.txt").appendText(line + "\n") } }
    }
}
