package com.aiotvlauncher.data.tmdb

import com.aiotvlauncher.data.net.NetProxy
import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import android.content.pm.ApplicationInfo
import coil.Coil
import coil.ImageLoader
import coil.util.DebugLogger
import com.aiotvlauncher.data.drama.EdgeCoverFetcher
import com.aiotvlauncher.data.tvbox.Http
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * 图片加载器。
 *
 * 只有 tmdb.org 的图片走 TMDB 专用代理；内网地址一律直连，其余沿用系统代理。
 *
 * ## 为什么必须 `proxy(null)`
 * [TlsCompat.builder] 内部会调 `NetProxy.apply()` 设一个**显式** `builder.proxy(...)`。
 * OkHttp 里显式 proxy 的优先级高于 proxySelector —— 只要它非空，下面这个
 * `ImagesProxySelector` 一次都不会被调用，结果是所有图片（含 10.0.2.2 的采集站
 * 海报、NAS 缩略图）全被塞给宿主代理，界面上只剩一片黑块。
 * 实测现象：无 TMDB Key 时首页能出片名和评分，海报却全是空的。
 * `proxy(null)` 把显式 proxy 清掉，选择器才真正生效。
 */
object Images {

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    fun install(context: Context) {
        Coil.setImageLoader(build(context))
    }

    /**
     * 全应用**唯一**的图片加载器定义。
     *
     * 必须只有这一处：`install()` 走的是 `Coil.setImageLoader()`，会直接替换掉
     * [com.aiotvlauncher.AiTvApplication.newImageLoader] 造出来的那个实例。
     * 之前两边各写一份，结果 Application 那份的组件（封面解密 Fetcher）和性能
     * 策略全部被这里覆盖掉了 —— 表现是「黄果（HGhub 线路）的海报一律空白灰块，
     * 且 Coil 一条日志都不打」。
     */
    fun build(context: Context): ImageLoader {
        val lowRam = isLowRam(context)
        val appCtx = context.applicationContext
        val client = TlsCompat.builder()
            .proxy(null)
            .proxySelector(ImagesProxySelector)
            // 使用 DualPathDns：Clash TUN fake-IP 优先，握手失败自动切 DoH 真实 IP，
            // 修复黄果 AI / 帝果 / 笔盒 / 青空等短剧图床 SSLHandshakeException 导致有标题无海报。
            .dns(com.aiotvlauncher.data.net.PlaybackHttp.dualPathDns)
            // 图床防盗链是外部片源「有片名没海报」的头号原因：豆瓣图床不带 Referer
            // 直接 418，采集站/其它图床则常按 UA 或 Referer 拒绝裸请求。
            // 豆瓣用固定 Referer，其它一律按图片 URL 同源派生；调用方已指定的头不覆盖。
            .addInterceptor { chain ->
                val req = withImageHeaders(appCtx, chain.request())
                val startedAt = System.currentTimeMillis()
                try {
                    var resp = chain.proceed(req)
                    // 飞牛 NAS 海报容错：
                    // 1) 登录态过期时飞牛可能 302 到 /v/login（跟随重定向后变成 200 text/html）
                    //    或返回 200 application/json {"code":-2} / 401/403，此时自动重登一次并重发；
                    // 2) 极少数旧版飞牛固件的图片路径是 /api/v1/sys/img（无 /v 前缀），404/501 时回退试一次。
                    if (com.aiotvlauncher.data.providers.FnOsProvider.isFnosUrl(req.url)) {
                        val ct = resp.header("Content-Type").orEmpty()
                        val fakeOk = resp.isSuccessful &&
                            (ct.contains("text/html", true) || ct.contains("application/json", true))
                        if ((resp.code == 404 || resp.code == 501) &&
                            req.url.encodedPath.startsWith("/v/api/v1/sys/img/")
                        ) {
                            val legacyUrl = req.url.newBuilder()
                                .encodedPath(req.url.encodedPath.removePrefix("/v"))
                                .build()
                            val legacyReq = com.aiotvlauncher.data.providers.FnOsProvider.decorateImageRequest(
                                appCtx,
                                req.newBuilder().url(legacyUrl).build(),
                            )
                            val alt = runCatching { chain.proceed(legacyReq) }.getOrNull()
                            if (alt != null && alt.isSuccessful &&
                                !alt.header("Content-Type").orEmpty().contains("text/html", true)
                            ) {
                                resp.close()
                                resp = alt
                            } else {
                                alt?.close()
                            }
                        } else if (fakeOk || resp.code == 401 || resp.code == 403 || resp.code in 300..399) {
                            val fresh = com.aiotvlauncher.data.providers.FnOsProvider
                                .ensureTokenBlocking(appCtx, forceRefresh = true)
                            if (fresh.isNotBlank()) {
                                val retryReq = com.aiotvlauncher.data.providers.FnOsProvider
                                    .decorateImageRequest(appCtx, chain.request())
                                val alt = runCatching { chain.proceed(retryReq) }.getOrNull()
                                if (alt != null && alt.isSuccessful &&
                                    !alt.header("Content-Type").orEmpty().contains("text/html", true) &&
                                    !alt.header("Content-Type").orEmpty().contains("application/json", true)
                                ) {
                                    resp.close()
                                    resp = alt
                                } else {
                                    alt?.close()
                                }
                            }
                        }
                    }
                    // 某些短剧图床（如 pic.qnlycc.cn / pic.vojggi.cn）带条件头会回 304 空包，
                    // 先静默剥离条件头强制拉原图，再决定是否记录告警，避免刷屏。
                    if (resp.code == 304) {
                        val freshReq = req.newBuilder()
                            .removeHeader("If-None-Match")
                            .removeHeader("If-Modified-Since")
                            .header("Cache-Control", "no-cache")
                            .build()
                        val alt = runCatching { chain.proceed(freshReq) }.getOrNull()
                        if (alt != null && alt.isSuccessful) {
                            resp.close()
                            return@addInterceptor withImageContentType(alt)
                        }
                        alt?.close()
                    }
                    // 图片失败以前是**完全静默**的：界面上只是一块灰，日志里什么都没有，
                    // 分不清是站点 403、防盗链还是代理挂了。这里只打失败，正常请求不刷屏。
                    if (!resp.isSuccessful) {
                        com.aiotvlauncher.data.diag.LogFacade.w(
                            "PosterHttp",
                            "${req.url.host}${req.url.encodedPath} -> HTTP ${resp.code} referer=${req.header("Referer")}",
                        )
                        // Jav Guru 的旧图床 cdn.javmiku.com 已经整站 403：
                        // 换网络 / 换 Referer / 换 UA 全都是 403（构建机与盒子双侧实测）。
                        // 站点当前把同一路径的封面放在 cdn.javnorth.com（页面 preconnect 的新 CDN，
                        // 实测 200）。只对这个失效 host 做镜像重试，别的一律不碰。
                        if (req.url.host.equals("cdn.javmiku.com", ignoreCase = true)) {
                            for (mirror in listOf("cdn.javnorth.com", "cdn.javsts.com")) {
                                val altReq = req.newBuilder()
                                    .url(req.url.newBuilder().host(mirror).build())
                                    .build()
                                val alt = runCatching { chain.proceed(altReq) }.getOrNull()
                                if (alt != null && alt.isSuccessful) {
                                    com.aiotvlauncher.data.diag.LogFacade.i(
                                        "PosterHttp", "封面改用镜像 $mirror 成功",
                                    )
                                    resp.close()
                                    return@addInterceptor alt
                                }
                                alt?.close()
                            }
                        }
                    }
                    // quswer 反代偶发失败时回落官方图片域名，避免整屏灰块。
                    // 路径形状要换算：/image/{size}{path} → /t/p/{size}{path}
                    if (!resp.isSuccessful &&
                        req.url.host.equals("tmdb.quswer.com", ignoreCase = true)
                    ) {
                        val fallbackUrl = req.url.newBuilder()
                            .host("image.tmdb.org")
                            .encodedPath("/t/p" + req.url.encodedPath.removePrefix("/image"))
                            .build()
                        val alt = runCatching {
                            chain.proceed(req.newBuilder().url(fallbackUrl).build())
                        }.getOrNull()
                        if (alt != null && alt.isSuccessful) {
                            resp.close()
                            return@addInterceptor withImageContentType(alt)
                        }
                        alt?.close()
                    }
                    // 豆瓣高清大图 /view/photo/l/ 偶发 404/403 时，自动无感回落原 s_ratio_poster 缩略图兜底，确保绝不黑块
                    if (!resp.isSuccessful &&
                        req.url.host.endsWith("doubanio.com", ignoreCase = true) &&
                        req.url.encodedPath.contains("/view/photo/l/")
                    ) {
                        val fallbackPath = req.url.encodedPath.replace("/view/photo/l/", "/view/photo/s_ratio_poster/")
                        val fallbackReq = req.newBuilder()
                            .url(req.url.newBuilder().encodedPath(fallbackPath).build())
                            .build()
                        val alt = runCatching { chain.proceed(fallbackReq) }.getOrNull()
                        if (alt != null && alt.isSuccessful) {
                            resp.close()
                            return@addInterceptor withImageContentType(alt)
                        }
                        alt?.close()
                    }
                    // 部分短剧图床（黄果 AI / 笔盒 / 帝果等）拒收跨站或同源 Referer 返回 403/404/418，剥离 Referer 再试一次
                    if ((resp.code == 403 || resp.code == 404 || resp.code == 418) && req.header("Referer") != null) {
                        val noRefReq = req.newBuilder().removeHeader("Referer").build()
                        val alt = runCatching { chain.proceed(noRefReq) }.getOrNull()
                        if (alt != null && alt.isSuccessful) {
                            resp.close()
                            return@addInterceptor withImageContentType(alt)
                        }
                        alt?.close()
                    }
                    return@addInterceptor withImageContentType(resp)
                } catch (t: Throwable) {
                    com.aiotvlauncher.data.diag.LogFacade.w(
                        "PosterHttp",
                        "${req.url.host}${req.url.encodedPath} 失败：${t.javaClass.simpleName} ${t.message}",
                    )
                    // 无论是否设置显式 HTTP 代理（包括 Clash/Mihomo TUN 透明代理模式），
                    // 只要首次建连/TLS 握手失败，立刻换直连真实 IP 通道（PlaybackDirectDns）重试一次，
                    // 消除「黄果 AI / 帝果 / 笔盒 / 青空图床 SSLHandshakeException 导致整屏灰块」。
                    val quick = System.currentTimeMillis() - startedAt < 12_000L
                    if (quick) {
                        val direct = runCatching { directImageClient.newCall(req).execute() }.getOrNull()
                        if (direct != null) {
                            if (direct.isSuccessful) {
                                com.aiotvlauncher.data.diag.LogFacade.i("PosterHttp", "直连取图成功：${req.url.host}")
                                return@addInterceptor withImageContentType(direct)
                            }
                            direct.close()
                        }
                    }
                    throw t
                }
            }
            .build()
        return ImageLoader.Builder(context)
            .okHttpClient(client)
            // 「黄果（HGhub 线路）」的封面是 AES-128-CBC 密文，必须由专用 Fetcher
            // 取字节 → 解密 → 交给解码器；漏了这一行，海报就是空白灰块。
            .components { add(EdgeCoverFetcher.Factory()) }
            .apply {
                // 只在可调试包里打开 Coil 自己的日志：海报不出来时能直接看到
                // 「哪个模型、被谁取、为什么失败」，正式包不刷日志。
                val debuggable =
                    (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                if (debuggable) logger(DebugLogger())
            }
            // ── 图片内存预算（5.7.13 / 5.7.99 收紧）────────────────────────
            //
            // Coil 默认把内存缓存开到进程堆上限的 25%。N1 实测 heapgrowthlimit=256m，
            // 25% 就是 64MB 位图常驻；位图像素在原生堆里，dumpsys 里表现为
            // `[anon:libc_malloc]` 45–55MB，是这台设备最大的一块运存占用。
            //
            // 低内存机型：缓存压到 8%（256MB 堆 ≈ 20MB），并关掉 crossfade
            // （淡入要额外持有一张中间位图，切图时新旧两张同时在内存里）。
            // 普通机型 15%、保留淡入。磁盘缓存不动，翻回去最多重新解码一次。
            .memoryCache {
                coil.memory.MemoryCache.Builder(context)
                    .maxSizePercent(com.aiotvlauncher.data.prefs.DevicePerf.coilMemoryPercent(context))
                    .build()
            }
            .allowRgb565(com.aiotvlauncher.data.prefs.DevicePerf.coilAllowRgb565(context))
            .crossfade(com.aiotvlauncher.data.prefs.DevicePerf.coilCrossfadeMs(context))
            .build()
    }

    fun isLowEnd(context: Context): Boolean = com.aiotvlauncher.data.prefs.DevicePerf.isLowEnd(context)

    private fun isLowRam(context: Context): Boolean = isLowEnd(context)
}

/** 统一给图片请求补 Referer / UA（以及飞牛 NAS 的鉴权头）。 */
private fun withImageHeaders(context: Context?, req: okhttp3.Request): okhttp3.Request {
    if (context != null && com.aiotvlauncher.data.providers.FnOsProvider.isFnosUrl(req.url)) {
        return com.aiotvlauncher.data.providers.FnOsProvider.decorateImageRequest(context, req)
    }
    val host = req.url.host
    // 优先用扩展源登记的站点地址：图床（fourhoi.com 等）只认主站 Referer，
    // 同源派生会被 403。没登记过的图床再回落到「同源根路径」。
    val hinted = com.aiotvlauncher.data.net.PosterReferer.forHost(host)
    val derivedReferer = when {
        hinted != null -> hinted
        host.endsWith("doubanio.com") || host.endsWith("douban.com") -> "https://movie.douban.com/"
        else -> {
            val port = if (req.url.port > 0 && req.url.port != if (req.url.scheme == "https") 443 else 80) {
                ":${req.url.port}"
            } else ""
            "${req.url.scheme}://$host$port/"
        }
    }
    return req.newBuilder()
        .header("Referer", req.header("Referer") ?: derivedReferer)
        .header("User-Agent", req.header("User-Agent") ?: BROWSER_UA_STR)
        .build()
}

private const val BROWSER_UA_STR =
    "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

/** 取图的直连客户端（跳过代理 fake-IP，直接用 DoH 真实 IP 建连，只做一次回退避免递归）。 */
private val directImageClient: okhttp3.OkHttpClient by lazy {
    TlsCompat.builder()
        .proxy(null)
        .proxySelector(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        })
        .dns(com.aiotvlauncher.data.net.PlaybackHttp.directDns)
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .addInterceptor { chain -> chain.proceed(withImageHeaders(null, chain.request())) }
        .build()
}

/**
 * 修正少数图床「是图片却不声明图片类型」以及「短剧加密封面（AES-128-CBC / XOR data:image Base64）」的响应：
 * - 先用 `peekBody(16)` 窥视前 16 字节（普通 JPEG/PNG/WebP/GIF 零额外开销直接透传，仅在 Content-Type 缺失时补正）；
 * - 若前 16 字节不是明文图片（如黄果 AI `pic.qnlycc.cn`、野果 `pic.vojggi.cn` 的 AES 密文或笔盒 `sfsssi.com` 的 `.txt` XOR 0x12 data URI），
 *   自动在内存解码成标准图片字节并写入准确的 Content-Type 交给 Coil 解码展示。
 */
private fun withImageContentType(resp: okhttp3.Response): okhttp3.Response {
    if (!resp.isSuccessful) return resp
    val ct = resp.header("Content-Type").orEmpty()
    // HTML / JSON 错误页不碰
    if (ct.contains("text/html", true) || ct.contains("application/json", true)) return resp

    val head = runCatching { resp.peekBody(16).bytes() }.getOrNull() ?: return resp
    val plainMime = com.aiotvlauncher.data.drama.EdgeCover.detectPlainImageMime(head)
    if (plainMime != null) {
        return if (ct.contains("octet-stream", true) || ct.contains("text/plain", true) || ct.isBlank()) {
            resp.newBuilder().header("Content-Type", plainMime).build()
        } else {
            resp
        }
    }

    // 非明文图片头（<= 6 MiB）：尝试通用加密封面自动解码（AES-128-CBC / XOR data:image Base64）
    val contentLen = resp.body?.contentLength() ?: -1L
    if (contentLen in 0L..6L * 1024 * 1024 || contentLen == -1L) {
        val raw = runCatching { resp.peekBody(6L * 1024 * 1024).bytes() }.getOrNull()
        if (raw != null && raw.size in 16..(6 * 1024 * 1024)) {
            val decoded = com.aiotvlauncher.data.drama.EdgeCover.tryAutoDecodeImage(raw)
            if (decoded != null) {
                val (imgBytes, mime) = decoded
                val mediaType = mime.toMediaTypeOrNull()
                resp.body?.close()
                return resp.newBuilder()
                    .header("Content-Type", mime)
                    .header("Content-Length", imgBytes.size.toString())
                    .body(imgBytes.toResponseBody(mediaType))
                    .build()
            }
        }
    }

    val noExtension = !resp.request.url.encodedPath.substringAfterLast('/')
        .contains(Regex("""\.(jpe?g|png|webp|gif|avif)""", RegexOption.IGNORE_CASE))
    return if (noExtension && (ct.contains("octet-stream", true) || ct.isBlank())) {
        resp.newBuilder().header("Content-Type", "image/jpeg").build()
    } else resp
}

private object ImagesProxySelector : ProxySelector() {
    override fun select(uri: URI): List<Proxy> {
        val host = uri.host.orEmpty()
        // 局域网 / 本机 / 飞牛 NAS（含 Tailscale/DDNS）直连：这些地址交给外网代理只会超时或 502
        if (isLocal(host) || com.aiotvlauncher.data.providers.FnOsProvider.isFnosUri(uri)) {
            return listOf(Proxy.NO_PROXY)
        }
        // 5.7.19：本机 hosts 把域名解成 0.0.0.0 时，HTTP 代理端会撞同一张表，
        // 图床会静默变灰块。放行成直连，让 OkHttp 走 DohDns 拿真实 IP。
        if (com.aiotvlauncher.data.net.DohDns.isBlockedBySystemDns(host)) {
            return listOf(Proxy.NO_PROXY)
        }
        // quswer 图片反代本身就是「免代理」方案：它国内直连可达，
        // 再挂系统代理（尤其用户填了不可用节点时）反而会把请求带崩。
        // 这条必须放在 isTmdb 的代理分支之前。
        if (host.equals("tmdb.quswer.com", ignoreCase = true) ||
            host.endsWith(".quswer.com", ignoreCase = true)
        ) {
            return listOf(Proxy.NO_PROXY)
        }
        val isTmdb = host.endsWith("tmdb.org") || host.endsWith("themoviedb.org")
        val proxy = if (isTmdb) Http.parseProxy(Tmdb.proxy) else null
        // 豆瓣海报、扩展图标等：没配 TMDB 代理就沿用系统代理，没系统代理就直连
        return listOf(proxy ?: NetProxy.current() ?: Proxy.NO_PROXY)
    }

    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit

    private fun isLocal(host: String): Boolean {
        val h = host.lowercase()
        if (h.isBlank()) return true
        if (h == "localhost" || h == "::1" || h == "0.0.0.0") return true
        if (h.startsWith("127.") || h.endsWith(".local") || h.endsWith(".lan")) return true
        if (h.startsWith("10.") || h.startsWith("192.168.")) return true
        if (h.startsWith("172.")) {
            val second = h.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        // Tailscale / CGNAT 组网段（100.64.0.0/10）：异地连家庭飞牛 NAS 的主流方案，不能送外网代理
        if (h.startsWith("100.")) {
            val second = h.removePrefix("100.").substringBefore('.').toIntOrNull()
            if (second != null && second in 64..127) return true
        }
        return false
    }
}
