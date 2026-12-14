package eu.kanade.tachiyomi.network

import com.aiotvlauncher.data.net.NetProxy
import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.data.net.TlsCompat
import okhttp3.OkHttpClient
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * 扩展的网络工具。
 *
 * `RequestsKt.GET/POST` 是**顶层函数**（字节码里以静态方法 + `$default` 重载出现），
 * 扩展常写成 `GET(url, headers)`、`POST(url, headers, body)`。
 * 这些函数在 `Requests.kt` 里 —— 文件名决定 JVM 类名，扩展只认 `RequestsKt`。
 */

object NetworkHelper {
    /**
     * 扩展的默认 User-Agent。
     *
     * 这一条**不是可选项**：OkHttp 自己会补 `User-Agent: okhttp/5.0.0`，而不少站点
     * （实测 123animehub.cc 就是）见到 okhttp 的 UA 直接回 **Cloudflare 520**，
     * 表现是扩展"不报错但热门列表 0 条"——排查起来极费时间。
     * 上游 Aniyomi 的 UA 由用户设置提供（默认就是一个桌面 Chrome），这里照做。
     */
    const val DEFAULT_USER_AGENT: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    /** 上游是可变属性（`getDefaultUserAgentProvider()`），个别扩展会直接取。 */
    @Volatile
    var defaultUserAgentProvider: () -> String = { DEFAULT_USER_AGENT }

    /** 上游许多扩展直接写 `override val client = network.cloudflareClient`。 */
    val cloudflareClient: OkHttpClient get() = client

    /** 上游也有同名的普通函数写法，两个都留着，谁调都能通。 */
    fun defaultUserAgent(): String = defaultUserAgentProvider()

    /**
     * 全局共享客户端：走我们的 TLS 兜底与代理（见 NetProxy）。
     *
     * 扩展的请求日志挂在拦截器里：扩展本身不打印任何东西，一旦它「返回空列表」
     * 就完全没法判断是站点 5xx、被墙、还是选择器变了。日志只打 URL 与状态码，
     * 不碰 body（body 可能几十 MB 的图片流）。
     */
    val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .cookieJar(PlaybackHttp.extensionCookieJar)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val original = chain.request()
                // 兜底：扩展自己 new 出来的 Request 可能不带 UA（不走 headers 的写法），
                // 那就由这里补上，避免又变成 okhttp/5.0.0。
                val b = original.newBuilder()
                if (original.header("User-Agent").isNullOrBlank()) {
                    b.header("User-Agent", defaultUserAgent())
                }
                // 5.7.19：补一组**通用**浏览器指纹头（不针对任何站点）。
                //
                // Cloudflare 的 Managed Challenge 会按「请求是不是像浏览器」打分。
                // 实测 jable.tv：同样的出口 IP、同样的 UA，裸请求一律 403
                // （`Cf-Mitigated: challenge` / "Just a moment..."），
                // 只要多带 `Upgrade-Insecure-Requests` 或 `Sec-CH-UA*` 任一组就回 200。
                // 扩展通常只带 UA，于是「站点没挂、代理没挂，但列表 0 条」。
                // 这里只在扩展没自己指定时补齐，用户/扩展显式设的值一律保留。
                if (original.header("Accept-Language").isNullOrBlank()) {
                    b.header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                }
                if (original.header("Upgrade-Insecure-Requests").isNullOrBlank()) {
                    b.header("Upgrade-Insecure-Requests", "1")
                }
                if (original.header("Sec-CH-UA").isNullOrBlank()) {
                    b.header("Sec-CH-UA", "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\"")
                }
                if (original.header("Sec-CH-UA-Mobile").isNullOrBlank()) {
                    b.header("Sec-CH-UA-Mobile", "?0")
                }
                if (original.header("Sec-CH-UA-Platform").isNullOrBlank()) {
                    b.header("Sec-CH-UA-Platform", "\"Windows\"")
                }
                // 刻意不加 Sec-Fetch-*：那组头带跨站语义，个别站点拿它做 CSRF 判断，
                // 全局写死反而可能把本来正常的扩展请求挡掉。上面几组纯信息头已足够。
                val req = b.build()
                val startedAt = System.currentTimeMillis()
                val resp = try {
                    chain.proceed(req)
                } catch (t: Throwable) {
                    // 「代理通了但 TLS 被对端掐断」与「DNS 被污染」是两条完全不同的路：
                    // 前者换直连有时反而能通（有的网络 IPv6 出口是干净的），后者必须挂代理。
                    // 这里在确认走了代理、且失败得够快时，自动换直连重试一次。
                    // 只重试 GET：POST 重放可能造成重复提交。
                    val viaProxy = runCatching { NetProxy.current() }.getOrNull()
                    val quick = System.currentTimeMillis() - startedAt < 15_000L
                    if (viaProxy != null && quick && req.method == "GET") {
                        com.aiotvlauncher.data.diag.LogFacade.w(
                            "ExtHttp",
                            "${req.method} ${req.url} 走代理失败（${t.javaClass.simpleName}），回退直连重试",
                        )
                        val direct = runCatching { directClient.newCall(req).execute() }
                            .onFailure {
                                com.aiotvlauncher.data.diag.LogFacade.w(
                                    "ExtHttp",
                                    "直连重试也失败：${it.javaClass.simpleName} ${it.message}",
                                )
                            }
                            .getOrNull()
                        if (direct != null) {
                            com.aiotvlauncher.data.diag.LogFacade.w("ExtHttp", "直连重试成功：${req.url} -> ${direct.code}")
                            return@addInterceptor direct
                        }
                    }
                    com.aiotvlauncher.data.diag.LogFacade.w("ExtHttp", "${req.method} ${req.url} 失败：${t.javaClass.simpleName} ${t.message}")
                    throw t
                }
                com.aiotvlauncher.data.diag.LogFacade.d("ExtHttp", "${req.method} ${req.url} -> ${resp.code} len=${resp.body.contentLength()} ua=${req.header("User-Agent")?.take(24)}")
                // release 里 Log.d 被 R8 的 assumenosideeffects 抹掉了，
                // 但 4xx/5xx 恰恰是「扩展不报错、只返回空列表」的头号原因
                // （Cloudflare 403 / 站点下架）。用 WARN 留一条活口。
                if (resp.code >= 400) {
                    com.aiotvlauncher.data.diag.LogFacade.w("ExtHttp", "${req.method} ${req.url} -> HTTP ${resp.code}")
                }
                resp
            }
            .build()
    }

    /**
     * 直连客户端：只给「代理失败后回退一次」用。
     *
     * 复用同一套 TLS 兜底与超时，但把代理选择器钉成 NO_PROXY ——
     * 否则 TlsCompat.builder() 里已经装上的动态代理选择器会跟着过来，
     * 回退还是走同一条坏路。
     */
    private val directClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .proxySelector(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
            })
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
