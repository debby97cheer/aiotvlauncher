package com.lagradost.nicehttp

import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

/**
 * NiceHttp 的**签名兼容实现**（对齐 Blatzar/NiceHttp 的 `Requests`）。
 *
 * 为什么自己写：官方 0.4.x 依赖 okhttp 5 / coroutines 1.10，直接引进来会和本工程
 * 的 okhttp 5.0 + media3 数据源打架。扩展在字节码层面只认**方法描述符**，所以这里按
 * 上游源码 1:1 复刻参数顺序。
 *
 * **踩过的坑（这次）**：参数顺序只要有两个同类型参数换位，JVM 描述符完全一样，
 * 不会报 NoSuchMethodError，只会"悄悄传错"。上游 `post` 的 5/6 位是
 * `cookies, data`，我们原来写成 `data, cookies`，于是扩展写 `post(url, data = 查询)`
 * 时那份查询被当成 Cookie 丢掉 → 请求体是空的 → AniList 返回
 * `No query or mutation provided`。这类错必须靠"对着上游源码核顺序"来避免，
 * 光看描述符是查不出来的。
 */

interface ResponseParser {
    fun <T : Any> parse(text: String, kClass: KClass<T>): T
    fun <T : Any> parseSafe(text: String, kClass: KClass<T>): T?
    fun writeValueAsString(value: Any?): String
}

/** 上游同名常量，扩展里会写 `RequestBodyTypes.JSON`。 */
object RequestBodyTypes {
    const val JSON = "application/json;charset=utf-8"
    const val TEXT = "text/plain;charset=utf-8"
}

/** `json = JsonAsString(str)`：强制按 application/json 发一个纯字符串体。 */
data class JsonAsString(val string: String)

/** 上游 `NiceFile`：multipart 里的一个字段（可以是纯文本，也可以是文件）。 */
class NiceFile(
    val name: String,
    val fileName: String? = null,
    val file: java.io.File? = null,
    val fileType: String? = null,
)

/** 扩展里到处写 `app.get(url).text` / `.document` / `.parsed()`。 */
class NiceResponse(
    val okhttpResponse: okhttp3.Response,
    val parser: ResponseParser?,
    @PublishedApi internal val bodyText: String,
) {
    val code: Int get() = okhttpResponse.code
    val url: String get() = okhttpResponse.request.url.toString()
    val text: String get() = bodyText

    /** `textLarge` 与 `text` 在上游只是"要不要截断日志"的区别，内容一致。 */
    val textLarge: String get() = bodyText

    /** 有些扩展直接拿 body 自己解（`.body?.bytes()`），所以这里给一份**可重读**的。 */
    val body: okhttp3.ResponseBody
        get() = bodyText.toByteArray().toResponseBody(
            okhttpResponse.body?.contentType() ?: "text/plain".toMediaTypeOrNull(),
        )

    val document: Document by lazy { Jsoup.parse(bodyText, url) }
    val isSuccessful: Boolean get() = code in 200..299
    val headers: Headers get() = okhttpResponse.headers
    val cookies: Map<String, String>
        get() = headers.values("Set-Cookie").mapNotNull { raw ->
            val pair = raw.substringBefore(';')
            val name = pair.substringBefore('=', "").trim()
            val value = pair.substringAfter('=', "").trim()
            if (name.isEmpty()) null else name to value
        }.toMap()

    inline fun <reified T : Any> parsed(): T? =
        runCatching { parser?.parse(bodyText, T::class) }.getOrNull()

    fun <T : Any> parsed(kClass: KClass<T>): T? =
        runCatching { parser?.parse(bodyText, kClass) }.getOrNull()

    override fun toString(): String = "NiceResponse($code $url ${bodyText.length}B)"
}

/**
 * `com.lagradost.nicehttp.Session`：带一套 cookie 的客户端会话。
 *
 * **必须继承 [Requests]**：扩展里存在 `(session as Requests)` 这种写法（Nekopoi 就是这样用的）。
 */
open class Session(val client: okhttp3.OkHttpClient) : Requests(baseClient = client)

open class Requests(
    var baseClient: OkHttpClient = defaultHttpClient(),
    var defaultHeaders: Map<String, String> = mapOf("User-Agent" to DEFAULT_UA),
    var defaultReferer: String? = null,
    var defaultData: Map<String, String> = emptyMap(),
    var defaultCookies: Map<String, String> = emptyMap(),
    var defaultCacheTime: Int = 0,
    var defaultCacheTimeUnit: TimeUnit = TimeUnit.MINUTES,
    var defaultTimeOut: Long = 30,
    var responseParser: ResponseParser? = null,
) {
    /**
     * 通用入口。参数顺序 = 上游 `Requests.custom`：
     * `(method, url, headers, referer, params, cookies, data, files, json, requestBody,
     *   allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser)`
     */
    open suspend fun custom(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String>? = defaultData,
        files: List<NiceFile>? = null,
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = execute(
        method = method,
        url = url,
        headers = headers,
        referer = referer,
        params = params,
        cookies = cookies,
        data = data,
        files = files,
        json = json,
        requestBody = requestBody,
        allowRedirects = allowRedirects,
        timeout = timeout,
        interceptor = interceptor,
        parser = responseParser,
    )

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "GET", url, headers, referer, params, cookies, null, null, null, null,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    suspend fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String>? = defaultData,
        files: List<NiceFile>? = null,
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "POST", url, headers, referer, params, cookies, data, files, json, requestBody,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    suspend fun put(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String>? = defaultData,
        files: List<NiceFile>? = null,
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "PUT", url, headers, referer, params, cookies, data, files, json, requestBody,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    suspend fun delete(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String>? = defaultData,
        files: List<NiceFile>? = null,
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "DELETE", url, headers, referer, params, cookies, data, files, json, requestBody,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    suspend fun patch(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String>? = defaultData,
        files: List<NiceFile>? = null,
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "PATCH", url, headers, referer, params, cookies, data, files, json, requestBody,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    suspend fun head(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
        cacheTime: Int = defaultCacheTime,
        cacheUnit: TimeUnit = defaultCacheTimeUnit,
        timeout: Long = defaultTimeOut,
        interceptor: Interceptor? = null,
        verify: Boolean = true,
        responseParser: ResponseParser? = this.responseParser,
    ): NiceResponse = custom(
        "HEAD", url, headers, referer, params, cookies, null, null, null, null,
        allowRedirects, cacheTime, cacheUnit, timeout, interceptor, verify, responseParser,
    )

    // ── 实现 ────────────────────────────────────────────────────────────

    private suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        referer: String?,
        params: Map<String, String>,
        cookies: Map<String, String>,
        data: Map<String, String>?,
        files: List<NiceFile>?,
        json: Any?,
        requestBody: RequestBody?,
        allowRedirects: Boolean,
        timeout: Long,
        interceptor: Interceptor?,
        parser: ResponseParser?,
    ): NiceResponse = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // params 直接拼在 URL 上（上游就是这么干的，不额外编码；okhttp 解析时会补百分号编码）
        val target = if (params.isEmpty()) url else {
            val q = params.entries.joinToString("&") { "${it.key}=${it.value}" }
            url + if (url.contains('?')) "&$q" else "?$q"
        }

        val allCookies = defaultCookies + cookies
        val requestHeaders = mergeHeaders(defaultHeaders + headers, referer ?: defaultReferer, allCookies)
        val body = buildBody(method, data, files, json, requestBody, parser)

        val builder = Request.Builder().url(target).headers(requestHeaders)
        runCatching {
            builder.method(method.uppercase(), body)
        }.onFailure {
            // GET/HEAD 不允许带 body：退回无 body 版本，别让整条请求挂掉
            when (method.uppercase()) {
                "GET" -> builder.get()
                "HEAD" -> builder.head()
                else -> builder.method(method.uppercase(), body ?: FormBody.Builder().build())
            }
        }

        val client = baseClient.newBuilder()
            .apply {
                followRedirects(allowRedirects)
                followSslRedirects(allowRedirects)
                if (timeout > 0) {
                    connectTimeout(timeout, TimeUnit.SECONDS)
                    writeTimeout(timeout, TimeUnit.SECONDS)
                    readTimeout(timeout, TimeUnit.SECONDS)
                    callTimeout(timeout, TimeUnit.SECONDS)
                }
                interceptor?.let { addInterceptor(it) }
            }
            .build()

        if (body != null) {
            // POST 发成表单还是 JSON，是"接口 400"最常见的成因，先把发出去的东西记下来
            val contentType = body.contentType()?.toString() ?: "?"
            com.aiotvlauncher.data.diag.LogFacade.d("NiceHttp", "REQ $method $contentType ${body.contentLength()}B $target")
        }

        val started = System.currentTimeMillis()
        try {
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                com.aiotvlauncher.data.diag.LogFacade.d(
                    "NiceHttp",
                    "${resp.code} ${System.currentTimeMillis() - started}ms ${text.length}B $target",
                )
                // 4xx/5xx 时把响应体前 400 字打出来：扩展只会抛一句"解析失败"，
                // 真正原因（AniList 的 validation error 之类）只在这里能看到。
                if (resp.code >= 400) {
                    com.aiotvlauncher.data.diag.LogFacade.w("NiceHttp", "HTTP ${resp.code} 响应体：${text.take(400)}")
                }
                NiceResponse(resp, parser, text)
            }
        } catch (t: Throwable) {
            com.aiotvlauncher.data.diag.LogFacade.w("NiceHttp", "请求失败 ${System.currentTimeMillis() - started}ms $target", t)
            throw t
        }
    }

    /** 上游 `getData()`：requestBody > data(表单) > json > files；POST/PUT 必须有 body。 */
    private fun buildBody(
        method: String,
        data: Map<String, String>?,
        files: List<NiceFile>?,
        json: Any?,
        requestBody: RequestBody?,
        parser: ResponseParser?,
    ): RequestBody? {
        val upper = method.uppercase()
        if (upper == "GET" || upper == "HEAD") return null
        if (requestBody != null) return requestBody

        val built: RequestBody? = when {
            !data.isNullOrEmpty() -> {
                val form = FormBody.Builder()
                data.forEach { (k, v) -> runCatching { form.addEncoded(k, v) } }
                form.build()
            }

            json != null -> {
                val jsonString = when (json) {
                    is JsonAsString -> json.string
                    is String -> json
                    is org.json.JSONObject -> json.toString()
                    is org.json.JSONArray -> json.toString()
                    else -> parser?.writeValueAsString(json) ?: json.toString()
                }
                val type = if (json is String) RequestBodyTypes.TEXT else RequestBodyTypes.JSON
                jsonString.toRequestBody(type.toMediaTypeOrNull())
            }

            !files.isNullOrEmpty() -> {
                val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                files.forEach { f ->
                    if (f.file != null) {
                        multipart.addFormDataPart(
                            f.name,
                            f.fileName ?: f.file.name,
                            f.file.asRequestBody(f.fileType?.toMediaTypeOrNull()),
                        )
                    } else {
                        multipart.addFormDataPart(f.name, f.fileName ?: "")
                    }
                }
                multipart.build()
            }

            else -> null
        }
        return built ?: if (upper == "POST" || upper == "PUT") FormBody.Builder().build() else null
    }

    /** 上游 `getHeaders()`：header 名统一小写，cookie 合并进 `Cookie`，referer 覆盖。 */
    private fun mergeHeaders(
        headers: Map<String, String>,
        referer: String?,
        cookies: Map<String, String>,
    ): Headers {
        val merged = LinkedHashMap<String, String>()
        headers.forEach { (k, v) -> merged[k.lowercase()] = v }
        if (cookies.isNotEmpty()) {
            merged["cookie"] = cookies.entries.joinToString(" ") { "${it.key}=${it.value};" }
        }
        referer?.let { merged["referer"] = it }
        if (!merged.containsKey("user-agent")) merged["user-agent"] = DEFAULT_UA
        return Headers.headersOf(*merged.flatMap { listOf(it.key, it.value) }.toTypedArray())
    }

    companion object {
        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /** 走工程的 TLS 兼容客户端（内置 ISRG Root X1，Android 6 也能握手）。 */
        fun defaultHttpClient(): OkHttpClient = com.aiotvlauncher.data.net.TlsCompat.builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
