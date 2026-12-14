package com.aiotvlauncher.data.reader.legado

import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 书源的 HTTP 层。
 *
 * ## 为什么自己一个（不复用 [com.aiotvlauncher.data.tvbox.Http]）
 * 那边是"采集站接口"场景（UA 固定、只 GET、不关心字符集）；
 * 书源要的更多：
 * - **按规则指定 charset**（大量老站是 GBK，不按规则解会全是乱码）
 * - **按规则指定 POST body / headers**（搜索接口一半是 POST 表单）
 * - **失败的语义要分清**：403 是防盗链（改 Referer 有意义）、
 *   404 是规则路径错了、5xx/超时才是"可以重试"
 *
 * ## 一个关键细节：`webView:true` 无法满足
 * 这类地址要求浏览器执行完 JS 再取 DOM。这里只能发普通 HTTP，
 * 并且**明确抛 configError**，而不是返回一个空的页面让上层以为"这站没内容"。
 */
internal class LegadoHttp(
    private val client: OkHttpClient,
    private val source: BookSource,
) {

    private val TAG = "LegadoHttp"

    /** 源级请求头（书源的 `header` 字段）。 */
    private val baseHeaders: Map<String, String> by lazy {
        val out = LinkedHashMap<String, String>()
        out["User-Agent"] = DEFAULT_UA
        out["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        out["Accept-Language"] = "zh-CN,zh;q=0.9"
        UrlRule.parseHeaders(source.header).forEach { (k, v) -> out[k] = v }
        out
    }

    /** 普通 GET。 */
    suspend fun fetch(url: String): String = fetch(url, emptyMap(), post = false, body = "")

    /**
     * 按 URL 规则的选项发请求。
     *
     * @param extraHeaders 规则里给的 headers（优先于源级）
     * @param charset 规则指定的字符集
     */
    suspend fun fetch(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        post: Boolean = false,
        body: String = "",
        charset: String = "utf-8",
    ): String = withContext(Dispatchers.IO) {
        val headers = LinkedHashMap<String, String>()
        headers.putAll(baseHeaders)
        // 源级 Referer：多数站点的防盗链验的是 Referer 而非 UA
        if (headers.keys.none { it.equals("Referer", true) }) {
            headers["Referer"] = originOf(url).ifBlank { source.url }
        }
        extraHeaders.forEach { (k, v) -> headers[k] = v }

        val builder = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }

        if (post) {
            val media = (headers["Content-Type"] ?: "application/x-www-form-urlencoded")
                .toMediaType()
            builder.post(body.toRequestBody(media))
        }

        val raw: Triple<Int, ByteArray, String> = withTimeoutOrNull(TIMEOUT_MS) {
            // 很多书源站点是简易 HTTP/1.0 服务，发完就断开。OkHttp 的连接池会复用
            // 已关闭的连接，报 "unexpected end of stream" —— 这时换一个**零复用池**的
            // 客户端立刻重试就能成功（[com.aiotvlauncher.data.tvbox.Http] 里同样的处理）。
            runCatching {
                execute(builder.build())
            }.getOrElse { first ->
                if (first is com.aiotvlauncher.data.reader.ReaderException) throw first
                val msg = first.message.orEmpty()
                val isStaleConnection = msg.contains("unexpected end of stream", true) ||
                    msg.contains("Connection reset", true) ||
                    msg.contains("unexpected end of", true) ||
                    msg.contains("broken pipe", true)
                if (isStaleConnection) {
                    val retryClient = client.newBuilder()
                        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
                        .build()
                    runCatching {
                        retryClient.newCall(builder.build()).execute().use { r ->
                            val bytes = r.body?.bytes() ?: ByteArray(0)
                            Triple(r.code, bytes, r.header("Content-Type").orEmpty())
                        }
                    }.getOrElse { second ->
                        throw com.aiotvlauncher.data.reader.ReaderException(
                            "连接失败：${second.message ?: "未知网络错误"}",
                            retryable = true,
                            cause = second,
                        )
                    }
                } else {
                    throw com.aiotvlauncher.data.reader.ReaderException(
                        "连接失败：${msg.ifBlank { "未知网络错误" }}",
                        retryable = true,
                        cause = first,
                    )
                }
            }
        } ?: throw com.aiotvlauncher.data.reader.ReaderException(
            "请求超时（${TIMEOUT_MS / 1000}s）",
            retryable = true,
        )

        val (code, bytes, contentType) = raw
        if (code !in 200..299) {
            throw com.aiotvlauncher.data.reader.ReaderException(
                httpMessage(code),
                retryable = code >= 500 || code == 429,
                configError = code == 401 || code == 403 || code == 404,
            )
        }
        if (bytes.isEmpty()) return@withContext ""

        decode(bytes, charset, contentType)
    }

    /** 执行一次请求并读出全部字节。 */
    private fun execute(request: Request): Triple<Int, ByteArray, String> =
        client.newCall(request).execute().use { r ->
            val bytes = r.body?.bytes() ?: ByteArray(0)
            Triple(r.code, bytes, r.header("Content-Type").orEmpty())
        }

    /**
     * 字符集解码。
     *
     * 规则里写了 gbk 就照做；没写则先按 UTF-8 解，出现替换字符（U+FFFD）再试 GBK。
     * 这套判断比"看 Content-Type"可靠——很多站点声明 UTF-8 实际吐 GBK。
     */
    private fun decode(bytes: ByteArray, charsetName: String, contentType: String): String {
        val declared = charsetName.trim().lowercase()
        if (declared.isNotEmpty() && declared != "utf-8" && declared != "utf8" && declared != "auto") {
            val cs = runCatching { charset(declared) }.getOrNull()
            if (cs != null) return runCatching { String(bytes, cs) }.getOrDefault("")
        }
        // Content-Type 里显式声明了非 utf-8
        val fromHeader = Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1)?.lowercase()
        if (fromHeader != null && fromHeader !in listOf("utf-8", "utf8")) {
            val cs = runCatching { charset(fromHeader) }.getOrNull()
            if (cs != null) {
                val s = runCatching { String(bytes, cs) }.getOrDefault("")
                if (s.isNotBlank()) return s
            }
        }
        val utf8 = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        if (!utf8.contains('\uFFFD')) return utf8
        return runCatching { String(bytes, charset("GBK")) }.getOrDefault(utf8)
    }

    /**
     * js 的 `java.ajax` 用：**阻塞**取文本。
     *
     * 走独立的小客户端：js 是在规则求值的线程里同步调用的，
     * 不能借外层协程的取消语义，超时只能靠 OkHttp 自己。
     */
    fun fetchBlocking(
        url: String,
        headers: Map<String, String>,
        post: Boolean,
        body: String,
    ): String = runCatching {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(baseHeaders)
        if (merged.keys.none { it.equals("Referer", true) }) {
            merged["Referer"] = originOf(url).ifBlank { source.url }
        }
        merged.putAll(headers)

        val req = Request.Builder().url(url).apply {
            merged.forEach { (k, v) -> header(k, v) }
        }
        if (post) {
            val media = (merged["Content-Type"] ?: "application/x-www-form-urlencoded").toMediaType()
            req.post(body.toRequestBody(media))
        }
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
            .newCall(req.build())
            .execute().use { r ->
                if (!r.isSuccessful) return@runCatching ""
                val bytes = r.body?.bytes() ?: ByteArray(0)
                decode(bytes, "utf-8", r.header("Content-Type").orEmpty())
            }
    }.getOrElse {
        Log.d(TAG, "java.ajax 失败 $url：${it.message}")
        ""
    }

    /**
     * 取一个地址并按它的规则选项请求。
     *
     * 把「解析规则 → 展开占位符 → 发请求」收在一处，
     * 避免调用方在几个函数之间用成员变量传状态（那样并发搜索会互相串）。
     */
    suspend fun fetchRule(
        ruleText: String,
        key: String?,
        page: Int,
        base: String,
        expander: (String, String?, Int, String) -> String,
    ): String {
        val rule = UrlRule.parse(ruleText)
        val url = expander(rule.url, key, page, base)
        if (rule.warnings.isNotEmpty()) Log.d(TAG, rule.warnings.joinToString("；"))
        val body = if (rule.body.isBlank()) "" else expander(rule.body, key, page, base)
        return fetch(
            url = url,
            extraHeaders = rule.headers,
            post = rule.isPost,
            body = body,
            charset = rule.charset,
        )
    }

    /** 防盗链/路径错/限流给不同的说法，用户才知道该改什么。 */
    private fun httpMessage(code: Int): String = when (code) {
        401 -> "站点要求登录（HTTP 401）"
        403 -> "站点拒绝访问（HTTP 403，通常是防盗链；源里可能需要 Referer）"
        404 -> "地址不存在（HTTP 404，规则里的路径可能变了）"
        429 -> "请求太频繁被限流（HTTP 429）"
        in 500..599 -> "站点服务器错误（HTTP $code）"
        else -> "HTTP $code"
    }

    private fun originOf(url: String): String = runCatching {
        val u = java.net.URI(url)
        "${u.scheme}://${u.authority}/"
    }.getOrDefault("")

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 13; TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
