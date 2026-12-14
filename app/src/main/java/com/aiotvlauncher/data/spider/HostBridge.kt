package com.aiotvlauncher.data.spider

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * 宿主与 jar 之间的中间层。
 *
 * `com.github.catvod.crawler.Spider`（Java）要给 jar 里的子类提供网络能力，
 * 但不能直接依赖 Kotlin 的 object（互相引用会让混淆/初始化顺序变脆），
 * 所以统一从这里拿。
 */
object HostBridge {

    private const val TAG = "SpiderNet"

    /**
     * 没有 UA 的请求一律补一个浏览器 UA。
     *
     * 采集站/图床大量挂在 CF、WAF 后面，`okhttp/x.y` 这种默认 UA 会被直接 403，
     * 或者回一个**空 body**；而 spider 里最常见的写法是
     * `new JSONObject(OkHttp.string(url))` —— 空 body 一进去就是
     * `JSONException: End of input at character 0 of`，把真正的原因（403）藏在后面。
     * 上游 CatVod 的 `OkHttp` 助手同样会注入 UA，这里对齐它的行为。
     */
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 9; TV) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    /** 是否可调试：决定要不要把「成功」的请求也打出来。 */
    @Volatile
    private var debug = false

    @JvmStatic
    fun setDebuggable(flag: Boolean) {
        debug = flag
    }

    @JvmStatic
    fun debuggable(): Boolean = debug

    /**
     * 补默认请求头 + 记录失败原因。
     *
     * 逐条打印 URL / 状态码 / 耗时只在调试包发生：一个分类页能发十几条请求，
     * 正式包刷日志既浪费 IO，又会把 logcat 环形缓冲里真正的崩溃信息冲掉。
     * 但**异常 / 4xx / 空 body** 在正式包也记一条 —— 用户反馈「某个站点打不开」时，
     * 这一条是唯一能拿到的现场。
     */
    private val interceptor = Interceptor { chain ->
        val origin = chain.request()
        val req = if (origin.header("User-Agent") == null) {
            origin.newBuilder().header("User-Agent", DEFAULT_UA).build()
        } else {
            origin
        }
        val started = System.currentTimeMillis()
        try {
            val resp: Response = chain.proceed(req)
            val cost = System.currentTimeMillis() - started
            val preview = runCatching { resp.peekBody(2048).string() }.getOrNull()
            val empty = preview.isNullOrEmpty()
            val bad = !resp.isSuccessful || empty
            if (debug || bad) {
                Log.println(
                    if (bad) Log.WARN else Log.INFO,
                    TAG,
                    "${req.method} ${req.url} → ${resp.code} ${cost}ms " +
                        "类型=${resp.header("Content-Type")} 长度=${resp.header("Content-Length")} " +
                        if (empty) "【body 为空】" else "预览=${preview?.take(120)?.replace('\n', ' ')}",
                )
            }
            resp
        } catch (e: Exception) {
            Log.w(
                TAG,
                "${req.method} ${req.url} → 失败 ${System.currentTimeMillis() - started}ms " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
            throw e
        }
    }

    /** 与采集接口同一套 TLS 兼容策略（老的 TLS1.0/1.1 站点也能握手）。 */
    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(interceptor)
            .build()
    }

    @JvmStatic
    fun okHttpClient(): OkHttpClient = client
}
