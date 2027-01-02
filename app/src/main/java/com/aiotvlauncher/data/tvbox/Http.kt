package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.net.TlsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * 采集接口的网络层。
 *
 * 用 OkHttp 而不是 HttpURLConnection：很多采集站是简易 HTTP/1.0 服务，
 * 发完就关连接，HttpURLConnection 的连接池会复用已关闭的连接，报
 * "unexpected end of stream"；OkHttp 大多数情况会自己重试，
 * 但「写入请求后才发现连接已死」的场景重试不了，这里补一次零池重试。
 */
object Http {

    const val UA = "okhttp/3.12.0"

    /** 采集站直连失败时的兜底代理（由设置里的 TMDB 代理顺带提供）。 */
    var fallbackProxy: String? = null

    private val baseClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * GET 一段文本。
     *
     * @param timeoutMs **单次尝试**的上限。
     * @param totalBudgetMs 直连 + 兜底代理的**总预算**（含上面的单次上限）。
     *   传了就按死线切分：直连失败后只剩不到 800ms 就直接放弃，不再走兜底代理。
     *   搜索路径必须传——否则一个挂掉的站点要等「直连超时 + 代理超时」两份，
     *   12s 的配置会变成 24s，几十个源叠加就是「搜索要等很久」。
     *   不传（null）时保持旧行为：两次尝试各给一份 [timeoutMs]。
     */
    suspend fun getText(
        url: String,
        referer: String? = null,
        timeoutMs: Int = 12000,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
        totalBudgetMs: Int? = null,
    ): String = withContext(Dispatchers.IO) {
        val deadline = totalBudgetMs?.let { System.currentTimeMillis() + it.coerceAtLeast(500) }

        /** 距离总预算还剩多少毫秒；没有预算时退回单次上限。 */
        fun remaining(): Int = deadline?.let {
            (it - System.currentTimeMillis()).coerceAtLeast(0L).toInt()
        } ?: timeoutMs

        /** 本次尝试可用时长：单次上限与剩余预算取小，且不小于 300ms 让请求有机会成立。 */
        fun slice(): Int = minOf(timeoutMs, remaining()).coerceAtLeast(300)

        var direct = runCatching { exec(url, referer, slice(), proxy, headers) }
        if (direct.exceptionOrNull() is ProtocolException) {
            // 死连接复用：换一个不复用池的客户端立刻重试
            direct = runCatching { exec(url, referer, slice(), proxy, headers, reusePool = false) }
        }
        if (direct.isFailure) {
            Log.w("Http", "直连失败 $url: ${direct.exceptionOrNull()}")
        }
        direct.getOrElse { error ->
            // 直连挂了再试一次兜底代理（Cloudflare 前置的采集站国内经常直连不通）
            // 内网地址除外：代理绕不进去，再试只会把 502 当成站点错误。
            val fallback = if (isLocalHost(url)) null else (proxy ?: fallbackProxy)
            if (fallback.isNullOrBlank()) throw error
            // 总预算已用光（或剩不下一次有意义的连接）：直接交回直连的错误，
            // 让调用方立刻走「这个源这轮没结果」，而不是再等一份超时。
            if (deadline != null && remaining() < 800) throw error
            exec(url, referer, slice(), fallback, headers)
        }
    }

    /**
     * GET 一个必须是 JSON 的接口，并在解析前挡掉「200 + HTML」这类伪响应。
     *
     * 根因 case：飞牛 Web 前端对未知路径会 catch-all 返回 200 + `<!doctype html>` 登录页，
     * [getText] 只看 HTTP 2xx 就把它当正常文本返回，调用方 `JSONObject(...)` 直接抛
     * `Value <!doctype of type java.lang.String cannot be converted to JSONObject`。
     * 这里在解析前校验正文首字符，把这类情况翻译成可操作的中文提示。
     *
     * 不改 [getText] 的行为：其它采集站 / 直播源仍可返回非 JSON 文本。
     */
    suspend fun getJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject = parseJson(getText(url, headers = headers))

    /**
     * 把一段文本解析成 [JSONObject]，先校验它看起来确实像 JSON。
     *
     * 供 POST 路径（[postJson] 只返回文本）复用同一套校验，避免两套提示漂移。
     * 校验通过但仍解析失败（例如以 `[` 开头的数组、畸形 JSON）也统一成中文提示，
     * 不把 org.json 的英文 JSONException 直接抛给用户。
     */
    fun parseJson(text: String): JSONObject {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            throw IllegalStateException(
                "服务器返回内容为空，请检查服务地址、端口、协议(http/https)与登录态",
            )
        }
        val first = trimmed.first()
        if (first != '{' && first != '[') {
            val preview = trimmed.take(100)
            Log.w("Http", "响应不是 JSON（前 100 字符）：$preview")
            throw IllegalStateException(
                "服务器返回的不是 JSON（可能是网页/登录页），请检查服务地址、端口、协议(http/https)与登录态：$preview",
            )
        }
        return runCatching { JSONObject(trimmed) }.getOrElse { e ->
            throw IllegalStateException(
                "服务器返回内容不是合法 JSON，请检查服务地址、端口、协议(http/https)与登录态：${trimmed.take(100)}",
                e,
            )
        }
    }

    /**
     * 只探测"这个地址能不能出数据"，不把整个流读下来。
     *
     * 直播选线用：m3u8 需要看到 `#EXTM3U`，直链只需 200 + 有字节。
     * 用 `peekBody` 读前 4KB 就断开——否则一个 1080p 直链会把整段视频拖进内存。
     */
    suspend fun probe(
        url: String,
        timeoutMs: Int = 4000,
        headers: Map<String, String> = emptyMap(),
    ): Boolean = withContext(Dispatchers.IO) {
        if (!url.startsWith("http", ignoreCase = true)) return@withContext false
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .apply {
                headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) header(k, v)
                }
            }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val head = response.peekBody(4096).string()
                // 接口型直播源（如 wxty.php?id=xxx&type=m3u8）没有 .m3u8 后缀，
                // 但带 type=m3u8 标记，同样按 HLS 校验，避免把错误页当可用线路。
                val looksLikeHls = url.contains(".m3u8", ignoreCase = true) ||
                    url.contains("type=m3u8", ignoreCase = true)
                if (looksLikeHls) {
                    head.contains("#EXTM3U")
                } else {
                    head.isNotBlank() || (response.body?.contentLength() ?: 0L) > 0L
                }
            }
        } catch (e: Exception) {
            Log.w("Http", "探测失败 $url: ${e.message}")
            false
        }
    }

    /**
     * 下载二进制：spider.jar / 扩展 APK 这类本地运行时要走这条。
     *
     * 四个坑都在这条路上踩过：
     * 1. **必须关 gzip**。OkHttp 默认带 `Accept-Encoding: gzip`，而不少 CDN 返回的
     *    `Content-Length` 是压缩前的长度，读满就 `unexpected end of stream`——
     *    jar 明明 1 MB，程序却当成下载失败。改成 identity 走裸流最稳。
     * 2. **必须自己重试**。这类仓常用境外对象存储/图床，抖动很常见：
     *    实测同一地址第一次 EOF、第三次就完整下回来。以前只请求一次，失败就判死刑。
     * 3. **代理会截断大文件**。模拟器/盒子上常配了系统 HTTP 代理（`settings global http_proxy`），
     *    几十 KB 的配置 JSON 能过，1 MB 的 jar 就稳定 EOF —— 实测同一个地址 PC 直连 3/3 成功、
     *    走代理 9/9 失败。所以第一轮用默认（尊重系统代理），全失败后强制直连再来一轮。
     * 4. **反过来也要试用户自己填的代理**。设置里「代理」只喂给了 `getText`（采集/TMDB），
     *    二进制下载一直没走它——于是用户挂了梯子、JSON 拉得回来、插件却下载不了。
     *    现在三种线路都试：默认（跟随系统/VPN）→ 强制直连 → 用户代理。
     *
     * 失败时抛出的消息里带上每条线路各自的错误，用户/日志能一眼看出是"被墙超时"
     * 还是"代理截断"，而不是一句没头没尾的 `connection closed`。
     */
    suspend fun getBytes(
        url: String,
        timeoutMs: Int = 30000,
        retries: Int = 3,
        proxy: String? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        // 线路顺序：默认（系统代理 / VPN）→ 强制直连 → 用户填的代理
        val modes = ArrayList<Pair<String, Proxy?>>(3)
        modes += "默认" to null
        if (!isLocalHost(url)) modes += "直连" to Proxy.NO_PROXY
        val forced = parseProxy(proxy ?: fallbackProxy)
        if (forced != null && !isLocalHost(url)) modes += "代理" to forced

        val failures = LinkedHashMap<String, String>()
        for ((modeName, modeProxy) in modes) {
            for (attempt in 1..retries) {
                val result = runCatching {
                    requestSyncWith(
                        url,
                        headers = mapOf("Accept-Encoding" to "identity"),
                        timeoutMs = timeoutMs,
                        forcedProxy = modeProxy,
                    ).body
                }
                val bytes = result.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    if (modeName != "默认" || attempt > 1) {
                        Log.i("Http", "$modeName 第 $attempt 次下载成功 $url（${bytes.size} 字节）")
                    }
                    return@withContext bytes
                }
                val e = result.exceptionOrNull() ?: IllegalStateException("响应为空")
                failures[modeName] = "${e.javaClass.simpleName}: ${e.message}"
                Log.w("Http", "下载失败（$modeName 第 $attempt/$retries 次）$url: ${e.message}")
                if (attempt < retries) Thread.sleep(600L * attempt)
            }
        }
        // 全部线路都失败：把每条线路的最后一个错误一起交出去
        throw java.io.IOException(
            failures.entries.joinToString("；") { (k, v) -> "$k→$v" }.ifBlank { "无可用线路" },
        )
    }

    /**
     * 同步请求：给 JS 桥、本地代理、解析服务这些「非协程」调用方用。
     * 这些地方跑在 WebView 的 JS 线程 / ServerSocket 线程上，没法 withContext。
     */
    data class Raw(
        val body: ByteArray,
        val contentType: String,
        val code: Int,
        val headers: Map<String, String> = emptyMap(),
    )

    @JvmOverloads
    fun requestSync(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        direct: Boolean = false,
    ): Raw = requestSyncWith(
        url,
        headers,
        timeoutMs,
        // direct=true 是二进制下载的兜底：系统代理对大文件会截断
        forcedProxy = if (direct && !isLocalHost(url)) Proxy.NO_PROXY else null,
    )

    /**
     * [requestSync] 的底层实现：代理由调用方直接指定（null = 跟随系统代理 / VPN）。
     *
     * 抽出来是为了让 [getBytes] 能把「默认 / 强制直连 / 用户代理」三条线路
     * 用同一个请求函数跑，避免每条线路各写一份 OkHttp 调用。
     */
    private fun requestSyncWith(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
        forcedProxy: Proxy?,
    ): Raw {
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）；
            // forcedProxy 由下载层按线路传入。
            .apply {
                when {
                    forcedProxy != null -> proxy(forcedProxy)
                    isLocalHost(url) -> proxy(Proxy.NO_PROXY)
                }
            }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            val type = response.header("Content-Type").orEmpty()
            return Raw(
                body = response.body?.bytes() ?: ByteArray(0),
                contentType = type,
                code = response.code,
            )
        }
    }

    fun textSync(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 12000): String =
        String(requestSync(url, headers, timeoutMs).body, Charsets.UTF_8)

    /**
     * 任意方法/请求体的同步请求，给 JS 桥（LNReader 插件的 fetch 垫片）用。
     *
     * 与 [requestSync] 的区别：支持 POST / PUT，支持 form 与 json 两种 body，
     * 并把响应头一并带回去（插件偶尔要看 Content-Type 判断编码）。
     */
    fun requestAnySync(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String? = null,
        timeoutMs: Int = 20000,
        followRedirects: Boolean = true,
    ): Raw {
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val verb = method.uppercase().ifBlank { "GET" }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
        val payload = body.orEmpty()
        when (verb) {
            "HEAD" -> builder.head()
            "POST", "PUT", "PATCH", "DELETE" -> {
                val type = contentType
                    ?: if (payload.trimStart().startsWith("{") || payload.trimStart().startsWith("[")) {
                        "application/json; charset=utf-8"
                    } else {
                        "application/x-www-form-urlencoded; charset=utf-8"
                    }
                builder.method(verb, payload.toRequestBody(type.toMediaType()))
            }
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val type = response.header("Content-Type").orEmpty()
            val lowerType = type.lowercase()
            val respHeaders = LinkedHashMap<String, String>()
            for (i in 0 until response.headers.size) {
                val k = response.headers.name(i).lowercase()
                val v = response.headers.value(i)
                respHeaders[k] = if (k == "set-cookie" && respHeaders.containsKey(k)) {
                    "${respHeaders[k]}; $v"
                } else {
                    v
                }
            }
            // HEAD 或二进制音视频探活请求绝不把几十 MB 正文全量读进内存，避免电视端 OOM / 超时
            val isBinaryMedia = lowerType.startsWith("audio/") ||
                lowerType.startsWith("video/") ||
                lowerType.contains("octet-stream")
            val bytes = when {
                verb == "HEAD" -> ByteArray(0)
                isBinaryMedia -> readBoundedBytes(response.body, 8 * 1024)
                else -> readBoundedBytes(response.body, 2 * 1024 * 1024)
            }
            val finalBytes = if (isBinaryMedia || verb == "HEAD") {
                bytes
            } else {
                // 少数站点不带 charset，但正文是 GBK；按 meta 里声明的编码兜一次
                decodeBody(bytes, type).toByteArray(Charsets.UTF_8)
            }
            return Raw(
                body = finalBytes,
                contentType = type,
                code = response.code,
                headers = respHeaders,
            )
        }
    }

    private fun readBoundedBytes(body: okhttp3.ResponseBody?, maxBytes: Int): ByteArray {
        val stream = body?.byteStream() ?: return ByteArray(0)
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(4096)
        var remain = maxBytes
        while (remain > 0) {
            val n = stream.read(buf, 0, minOf(buf.size, remain))
            if (n <= 0) break
            out.write(buf, 0, n)
            remain -= n
        }
        return out.toByteArray()
    }

    private fun decodeBody(bytes: ByteArray, contentType: String): String {
        val lower = contentType.lowercase()
        val charset = Regex("charset=([\\w-]+)").find(lower)?.groupValues?.get(1)
        if (!charset.isNullOrBlank()) {
            return runCatching { String(bytes, charset(charset)) }
                .getOrElse { String(bytes, Charsets.UTF_8) }
        }
        val head = String(bytes, Charsets.ISO_8859_1).take(2000)
        val meta = Regex("charset=[\"']?([\\w-]+)").find(head, 0)?.groupValues?.get(1)
        if (!meta.isNullOrBlank() && !meta.equals("utf-8", true)) {
            runCatching { return String(bytes, charset(meta)) }
        }
        return String(bytes, Charsets.UTF_8)
    }

    /** 飞牛 /api/v1 的登录、播放地址都是 POST JSON。 */
    suspend fun postJson(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
    ): String = withContext(Dispatchers.IO) {
        val res = postRaw(url, body, null, headers, timeoutMs)
        if (res.code !in 200..299) throw RuntimeException("HTTP ${res.code}")
        res.body
    }

    /**
     * POST 任意 body，**不因为 4xx/5xx 抛异常**，把状态码 / 正文 / 响应头一起交回来。
     *
     * 飞牛这类私有接口用 body 里的 `code`/`msg` 表达失败，HTTP 状态却常常是 4xx；
     * 旧实现只看 HTTP 码，于是登录失败时用户只能看到一句 "HTTP 401"，
     * 真正的原因（账号错、需要验证码、路径不对）全被吞掉。
     */
    suspend fun postRaw(
        url: String,
        body: String,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        /** 整次调用（连接 + 发送 + 收完）的硬上限；null = 只按 connect/read 分别计时。 */
        hardTimeoutMs: Int? = null,
        /**
         * 飞牛这类「登录态失效就 302 到 Web 登录页」的接口必须传 false。
         * 默认跟随重定向时，OkHttp 会把 `<!doctype html>` 当成 200 正文交回来，
         * 调用方 `JSONObject(...)` 直接抛英文 JSONException，真正原因全被盖住。
         */
        followRedirects: Boolean = true,
    ): TextResponse = withContext(Dispatchers.IO) {
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .apply { hardTimeoutMs?.let { callTimeout(it.toLong(), TimeUnit.MILLISECONDS) } }
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val type = contentType
            ?: if (body.trimStart().startsWith("{") || body.trimStart().startsWith("[")) {
                "application/json; charset=utf-8"
            } else {
                "application/x-www-form-urlencoded; charset=utf-8"
            }
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(type.toMediaType()))
            .header("User-Agent", UA)
            .header("Accept", "application/json, */*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            TextResponse(
                body = response.body?.string().orEmpty(),
                code = response.code,
                headers = response.headers.toMultimap(),
            )
        }
    }

    /** 带响应头的文本结果：B 站扫码登录要把 Set-Cookie 里的 SESSDATA / bili_jct 取出来。 */
    data class TextResponse(
        val body: String,
        val code: Int,
        val headers: Map<String, List<String>>,
    )

    /**
     * GET 且带回响应头。B 站新版扫码轮询是 GET，登录成功时 SESSDATA / bili_jct
     * 在 Set-Cookie 里；只拿 body 会丢掉凭证。
     */
    suspend fun getWithHeaders(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        /** 飞牛接口传 false：跟随重定向会把 Web 登录页当 JSON 响应。 */
        followRedirects: Boolean = true,
    ): TextResponse = withContext(Dispatchers.IO) {
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            TextResponse(
                body = response.body?.string().orEmpty(),
                code = response.code,
                headers = response.headers.toMultimap(),
            )
        }
    }

    /**
     * GET 但**不跟随重定向**，只返回状态码与响应头，正文直接丢弃。
     *
     * 用于「302 就是结果」的接口：飞牛 `media/range/{guid}` 把原画直链放在 `Location` 里，
     * 跟随重定向会把整段视频当正文读进内存（[getWithHeaders] 正是这么做的）。
     * 与 [getWithHeaders] 并存，不影响既有调用方。
     */
    suspend fun getNoRedirect(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
    ): TextResponse = withContext(Dispatchers.IO) {
        val client = baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            response.body?.close()
            TextResponse(body = "", code = response.code, headers = response.headers.toMultimap())
        }
    }

    /**
     * POST application/x-www-form-urlencoded。
     *
     * B 站的点赞/投币/收藏都用表单而不是 JSON；响应头一并返回，便于排查。
     */
    suspend fun postForm(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
    ): TextResponse = withContext(Dispatchers.IO) {
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            // 内网地址绕开系统级代理（否则会拿到外网代理的 502）
            .apply { if (isLocalHost(url)) proxy(Proxy.NO_PROXY) }
            .build()
        val body = FormBody.Builder().apply {
            form.forEach { (k, v) -> add(k, v) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .post(body)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            val hdr = response.headers.toMultimap()
            TextResponse(
                body = response.body?.string().orEmpty(),
                code = response.code,
                headers = hdr,
            )
        }
    }

    private fun exec(
        url: String,
        referer: String?,
        timeoutMs: Int,
        proxy: String?,
        headers: Map<String, String>,
        reusePool: Boolean = true,
    ): String {
        val javaProxy = if (isLocalHost(url)) null else parseProxy(proxy)
        val builder = baseClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            // 硬上限：connect + 重定向 + 读完全部包在 timeoutMs 内。
            // 没有它时 `withTimeoutOrNull` 对**阻塞**的 execute() 是无效的
            // （协程没挂起点，取消只能等它自己返回），上层设的每源超时形同虚设。
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (!reusePool) builder.connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
        if (javaProxy != null) {
            builder.proxy(javaProxy)
        } else if (isLocalHost(url)) {
            // 内网/本机地址必须显式关掉代理。
            // 只把 proxy 传 null 是不够的：OkHttp 默认走 ProxySelector.getDefault()，
            // 而电视/模拟器上系统级 http_proxy 就在里面，于是 10.0.2.2 / 192.168.x
            // 的局域网地址照样被丢给外网代理，回来一个 502（"接口不可用"的假故障）。
            builder.proxy(Proxy.NO_PROXY)
        }

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .apply { referer?.let { header("Referer", it) } }
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()

        builder.build().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw RuntimeException("HTTP ${response.code}")
            return response.body?.string() ?: ""
        }
    }

    /**
     * 内网 / 本机地址一律直连，不套代理。
     *
     * 以前 `Http` 把「设置里填的代理」无条件套到所有地址上：拉取内网
     * `http://10.0.2.2:8000/config.json` 这种 mock/局域网 NAS 上的订阅时，请求被丢给
     * 外网代理，代理再回来就是 502——看起来像"地址失效"，实际是代理绕错了路。
     */
    private fun isLocalHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return true
        if (host == "localhost" || host == "::1" || host == "0.0.0.0") return true
        if (host.startsWith("127.")) return true
        if (host.endsWith(".local") || host.endsWith(".lan")) return true
        if (host.startsWith("10.") || host.startsWith("192.168.")) return true
        if (host.startsWith("172.")) {
            val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        if (host.startsWith("100.")) {
            val second = host.removePrefix("100.").substringBefore('.').toIntOrNull()
            if (second != null && second in 64..127) return true
        }
        return false
    }

    /** "10.0.2.2:7890" / "http://host:port" 都能认，非法端口安全回退 null。 */
    fun parseProxy(value: String?): Proxy? {
        val raw = value?.trim().orEmpty()
        if (raw.isBlank()) return null
        val cleaned = raw
            .replace(Regex("^(https?|socks5?)://", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')
        val host = cleaned.substringBeforeLast(':', cleaned).trim()
        val port = cleaned.substringAfterLast(':', "7890").toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return runCatching { Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)) }.getOrNull()
    }
}
