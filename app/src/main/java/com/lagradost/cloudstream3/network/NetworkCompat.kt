package com.lagradost.cloudstream3.network

import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * 两个"网络中间件"类型。
 *
 * 扩展把它们当 okhttp 的 Interceptor 传给 `app.get(..., interceptor = ...)`，
 * 所以**必须是 Interceptor 的子类型**：只声明一个同名空类，会在 invoke-virtual
 * 的类型检查阶段就失败（参数类型不匹配），比 NoClassDefFoundError 还难查。
 */
class CloudflareKiller : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}

class WebViewResolver(
    val extractorUrlRegex: Regex = Regex(".*"),
    val browsers: List<String> = emptyList(),
    val userAgent: String? = null,
    val useCache: Boolean = true,
    val cacheKey: String? = null,
    val interceptor: ((String) -> String?)? = null,
    val timeout: Long = TimeUnit.SECONDS.toMillis(60),
) : Interceptor {
    /** 没有 WebView 环境时退化成"直连 + 交回原响应"，不伪造数据。 */
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
}
