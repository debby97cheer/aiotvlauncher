package com.aiotvlauncher.data.net

import android.content.Context
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit.MINUTES
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * 播放链路专用的 OkHttp 客户端。
 *
 * 为什么不再用 media3 默认的 `DefaultHttpDataSource`：
 *
 * 它的底层是 `HttpURLConnection`，有两条硬伤，N1 实测都能复现：
 *
 * 1. **DNS 被本机 hosts 污染**。盒子固件常预置几十万行广告/成人屏蔽表，
 *    把域名解成 `0.0.0.0`；`HttpURLConnection` 只认系统解析，于是直链一律
 *    `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`。而页面、海报走 OkHttp，
 *    带 `DohDns` 兜底，所以出现「海报能出、点了放不出来」这种割裂现象。
 * 2. **TLS 握手特征**。经 fake-IP 透明代理出去时，`HttpURLConnection` +
 *    全局 SSL 工厂会拿到 `SSLHandshakeException: Connection closed by peer`，
 *    同一个域名用 OkHttp 访问却完全正常（当时页面就是这么加载出来的）。
 *
 * [TlsCompat.builder] 是工程里唯一的 OkHttp Builder 出口，已经挂好
 * `DohDns`（系统解析被污染时自动改走 DoH）与 `NetProxy` 的 proxySelector，
 * 这里直接复用它，保证**播放、页面、图片三者的 DNS 与代理行为完全一致**。
 */
object PlaybackHttp {

    /**
     * 播放网络分流规则（设置 → 网络代理 → 播放分流）。
     *
     * 设备开着 Clash / Mihomo 等代理（尤其是 fake-IP TUN 模式）时：
     * - 境外流媒体域名走 fake-IP / 代理通道才能连通；
     * - 国内视频 CDN 若被送进境外节点常会返回 HTTP 403（2004）或限速，通过 DoH 拿真实国内 IP + `Proxy.NO_PROXY`
     *   即可命中代理软件的 `GEOIP,CN,DIRECT` 规则直接走宽带直连。
     */
    enum class RouteMode(val label: String, val hint: String) {
        AUTO(
            "智能分流（推荐）",
            "国内视频源（采集站 / 101Movies 直连线 / B站 / 短剧 / 直播等）自动解析真实国内 IP 直连，境外源走代理；任一通道报 2001/2004 时自动切另一通道重试。",
        ),
        DIRECT_FIRST(
            "优先国内直连",
            "所有视频优先用真实 IP 直连（跳过代理 fake-IP），失败后自动切代理通道重试。",
        ),
        PROXY_FIRST(
            "优先走代理",
            "所有视频优先沿系统/代理通道起播，失败后自动切国内直连真实 IP 重试。",
        ),
    }

    enum class StreamRegion { DOMESTIC, OVERSEAS, UNKNOWN }

    private const val PREF = "nexttv_net"
    private const val KEY_ROUTE_MODE = "playback_route_mode"

    @Volatile
    var routeMode: RouteMode = RouteMode.AUTO
        private set

    fun loadMode(context: Context) {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_ROUTE_MODE, RouteMode.AUTO.name)
        }.getOrNull()
        routeMode = runCatching { RouteMode.valueOf(raw ?: RouteMode.AUTO.name) }.getOrDefault(RouteMode.AUTO)
    }

    fun setRouteMode(context: Context, mode: RouteMode) {
        routeMode = mode
        runCatching {
            context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_ROUTE_MODE, mode.name).apply()
        }
    }

    private val OVERSEAS_HINTS = listOf(
        "missav", "surrit.com", "sixyik.com", "fourhoi.com", "mushroomtrack.com", "hanime1",
        "supjav", "hstream", "rouvideo", "jable", "javguru", "jav.guru", "javgg", "av01", "netflav",
        "javcl", "javct", "javhd", "javbangers",
        "maxstream", "streamwish", "vidhide", "filelions", "voe.sx", "turbovid", "emturbo",
        "streamhg", "vidmoly", "luluvdo", "mp4upload", "uqload", "vidoza", "rpmvid", "strp2p",
        "abyss", "bigwarp", "earnvids", "vidguard", "highload", "streamvid", "kwik", "sibnet",
        "sendvid", "megacloud", "vidcloud", "rabbitstream", "upcloud", "hydrax", "fembed",
        "supervideo", "dropload", "streamlare", "vudeo", "yourupload",
        "youtube.com", "googlevideo.com", "youtu.be", "twitch.tv", "vimeo.com", "dailymotion.com",
        "archive.org", "101movies.cc", "101movies.pages.dev", "101movies-backup.pages.dev",
        "pages.dev", "workers.dev", "r2.dev", "cloudflare", "themoviedb.org", "tmdb.org",
        "netflix.com", "nflxvideo.net", "disneyplus.com", "streamtape", "dood", "mixdrop", "filemoon",
    )

    private val DOMESTIC_HINTS = listOf(
        "bilivideo.", "bilibili.", "hdslb.", "acfun.", "kwimgs.", "kwaicdn.", "yximgs.",
        "douyin", "douyinvod", "douyincdn", "douyinliving", "bytefcdn", "bytedance", "huoshanlive", "amemv",
        "byteimg", "toutiao", "zjcdn", "snssdk",
        "bfikuncdn", "modujx", "fengbao", "ffzy", "dytt", "yzzy", "lzcdn", "cdnlz", "lz-cdn", "bfvvs", "feisuzy",
        "lfthirtytwo", "jisuzyv", "wolong", "guangsu", "kuaikan", "subo", "subokk", "ikcdn", "wlcdn", "ukzy", "hnzy",
        "hnm3u8", "suoni", "ijycnd", "xlzys", "hhuus", "dious", "bfzy", "lziplayer", "hmrvideo", "gsuus", "kkzy",
        "1080zyk", "heimuer", "m3u8.tv",
        "myqcloud", "qcloud", "aliyuncs", "alicdn", "qq.com", "iqiyi", "mgtv", "youku",
        "cctv", "ysp", "chinamobile", "ctyun", "189.cn", "10086.cn",
        "ottiptv.", "zbds.top", "fanmingming.", "miguvideo.", "cmvideo.", "iyouhun.",
    )

    /** 按域名识别视频流归属区域（纯函数，便于单测）。 */
    fun classifyStream(url: String): StreamRegion {
        val host = extractHost(url).lowercase()
        if (host.isBlank()) return StreamRegion.UNKNOWN
        if (host == "localhost" || host == "127.0.0.1" || host.endsWith(".local") || host.endsWith(".lan") ||
            host.startsWith("192.168.") || host.startsWith("10.") || host.matches(Regex("^172\\.(1[6-9]|2\\d|3[01])\\..*"))
        ) return StreamRegion.DOMESTIC
        if (OVERSEAS_HINTS.any { host == it || host.endsWith(".$it") || host.contains(it) }) {
            return StreamRegion.OVERSEAS
        }
        if (host.endsWith(".cn") || DOMESTIC_HINTS.any { host.contains(it) }) {
            return StreamRegion.DOMESTIC
        }
        return StreamRegion.UNKNOWN
    }

    /** 根据当前分流规则为即将起播的地址挑选首选用客户端，返回 (OkHttpClient, 是否直连真实IP通道)。 */
    fun pickClientFor(url: String): Pair<OkHttpClient, Boolean> = when (routeMode) {
        RouteMode.DIRECT_FIRST -> compatClient to true
        RouteMode.PROXY_FIRST -> client to false
        RouteMode.AUTO -> when (classifyStream(url)) {
            StreamRegion.DOMESTIC -> compatClient to true
            StreamRegion.OVERSEAS -> client to false
            StreamRegion.UNKNOWN -> client to false
        }
    }

    /** 失败重试时切到另一条网络通道（直连真实 IP ↔ 代理/默认通道）。 */
    fun alternateClient(currentlyDirect: Boolean): Pair<OkHttpClient, Boolean> =
        if (currentlyDirect) client to false else compatClient to true

    /** 供图片加载器等复用：fake-IP 优先，握手失败自动切 DoH 真实 IP。 */
    internal val dualPathDns: Dns get() = DualPathDns

    /** 供图片直连回退通道复用：滤掉 fake-IP / 污染地址，优先 DoH 真实 IP。 */
    internal val directDns: Dns get() = PlaybackDirectDns

    private fun extractHost(url: String): String {
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "http" && scheme != "https") return ""
        return runCatching { URI(url).host }.getOrNull()
            ?: url.removePrefix("https://").removePrefix("http://")
                .substringBefore('/').substringBefore(':').trim()
    }

    /**
     * 扩展取流与播放器共享的内存 CookieJar：
     * Aniyomi/CloudStream 扩展在提取外链（如 maxstream / streamwish / jav.guru 嵌页）时拿到的
     * 会话或防盗链 Cookie，ExoPlayer 实际拉流时自动带回同域及子域，避免缺 Cookie 返回 403。
     */
    val extensionCookieJar: okhttp3.CookieJar = object : okhttp3.CookieJar {
        private val lock = Any()
        private val store = LinkedHashMap<String, MutableList<okhttp3.Cookie>>()

        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            if (cookies.isEmpty()) return
            val now = System.currentTimeMillis()
            synchronized(lock) {
                for (c in cookies) {
                    val key = c.domain.lowercase().trimStart('.')
                    val list = store.getOrPut(key) { mutableListOf() }
                    list.removeAll { it.name == c.name && it.path == c.path }
                    if (c.expiresAt > now) list.add(c)
                }
                while (store.size > 128) {
                    val firstKey = store.keys.firstOrNull() ?: break
                    store.remove(firstKey)
                }
            }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            val now = System.currentTimeMillis()
            val host = url.host.lowercase()
            val matched = mutableListOf<okhttp3.Cookie>()
            synchronized(lock) {
                val it = store.entries.iterator()
                while (it.hasNext()) {
                    val (domain, list) = it.next()
                    if (host == domain || host.endsWith(".$domain")) {
                        list.removeAll { c -> c.expiresAt <= now }
                        if (list.isEmpty()) {
                            it.remove()
                        } else {
                            for (c in list) {
                                if (c.matches(url)) matched.add(c)
                            }
                        }
                    }
                }
            }
            return matched
        }
    }

    /**
     * 播放器只读视图：只把扩展抓取阶段存下的 Cookie 注入给匹配域名的视频请求，
     * 不会把普通播放器的 Cookie 反向污染扩展会话。
     */
    private val playbackReadOnlyCookieJar = object : okhttp3.CookieJar {
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) = Unit
        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> =
            extensionCookieJar.loadForRequest(url)
    }

    private fun playbackDispatcher(): Dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 12
    }

    /**
     * 播放主通道：
     * - 扩大连接池（16 条长连接保活 5 分钟）与单域并发（12 路），充分支撑 HLS 多分片并发预读与 Keep-Alive 复用；
     * - 适度收紧建连（10s）与读超时（12s），避免 CDN 某个边缘节点半死不活卡住 30 秒才触发重试。
     */
    val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .cookieJar(playbackReadOnlyCookieJar)
            .connectionPool(ConnectionPool(16, 5, MINUTES))
            .dispatcher(playbackDispatcher())
            .retryOnConnectionFailure(true)
            // 覆盖 TlsCompat 默认的 DohDns：多一层「fake-IP 时追加真实 IP」的路由兜底
            .dns(DualPathDns)
            .connectTimeout(10, SECONDS)
            .readTimeout(12, SECONDS)
            .writeTimeout(10, SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * 国内直连兼容通道：
     * 1. 显式 `Proxy.NO_PROXY` + `PlaybackDirectDns`，走国内真实 IP 宽带直连；
     * 2. 与 [client] 共享相同的长连接池参数、只读 CookieJar 与快速失败超时，避免直连多并发被 默认 5 路卡住。
     */
    val compatClient: OkHttpClient by lazy {
        com.aiotvlauncher.data.diag.LogFacade.i(
            "PlayCompat",
            "启用直连兼容通道：Proxy.NO_PROXY + 净化 DNS（绕开系统/全局代理与污染解析）",
        )
        TlsCompat.builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .cookieJar(playbackReadOnlyCookieJar)
            .connectionPool(ConnectionPool(16, 5, MINUTES))
            .dispatcher(playbackDispatcher())
            .retryOnConnectionFailure(true)
            .dns(PlaybackDirectDns)
            .connectTimeout(10, SECONDS)
            .readTimeout(12, SECONDS)
            .writeTimeout(10, SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}

/**
 * 兼容通道专用 DNS：净化系统解析 + 必要时把 DoH 真实 IP 追加在后面。
 *
 * [DohDns.lookup] 只在系统结果是 loopback / 0.0.0.0 这类「看着就不对」的地址时
 * 才接管；系统代理或私人 DNS 返回一个语法正常、但被劫持的 IP 时它不会介入。
 * 这里不看语法，只做两件事：滤掉不可能指向公网的地址（本机/链路本地/组播），
 * 以及在过滤后为空、或 [DohDns.isBlockedBySystemDns] 判定被污染时，
 * 再问一次 DoH，把真实 IP **追加**在系统结果后面，交给 OkHttp 的 RouteSelector
 * 按顺序逐个尝试（去重按 hostAddress，系统结果优先）。
 *
 * IPv4 排前面：部分机型只有 IPv6 出口而 CDN 不支持 IPv6，先试 A 记录能少一次超时。
 *
 * 全程 [runCatching]：任何一步 DNS 异常都不能让播放直接崩；全空时退回原始系统结果。
 */
private object PlaybackDirectDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
        val sys = sanitize(system)
        val blocked = runCatching { DohDns.isBlockedBySystemDns(hostname) }.getOrDefault(false)
        val doh = if (sys.isEmpty() || blocked) {
            val isOverseas = PlaybackHttp.classifyStream("https://$hostname/") == PlaybackHttp.StreamRegion.OVERSEAS
            val resolved = if (!isOverseas) {
                DohDns.resolveDomesticViaDoh(hostname)
            } else {
                DohDns.resolveViaDoh(hostname)
            }
            runCatching { sanitize(resolved) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val merged = (sys + doh).distinctBy { it.hostAddress }
        return merged.ifEmpty { system }
    }

    /** 滤掉不可能指向公网的地址以及代理 fake-IP（198.18.0.0/15），并让 IPv4 排在 IPv6 前面。 */
    private fun sanitize(list: List<InetAddress>): List<InetAddress> =
        list.filterNot {
            it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress ||
                it.isMulticastAddress || it.hostAddress == "0.0.0.0" || isFakeIp(it.hostAddress)
        }.sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
}

/**
 * 双路 DNS：系统给 fake-IP 时，把 DoH 拿到的真实 IP 追加在后面。
 *
 * OkHttp 的 RouteSelector 会按顺序尝试每个地址，前一条路建连/握手失败就换下一条，
 * 所以这里不需要包一层「失败重试」的 DataSource —— 只要把候选给全，重试是它自带的。
 *
 * 为什么不能直接用 DoH：fake-IP 在**规则覆盖到的域名上是正常路径**（MissAV 就是这么通的），
 * 强行改走真实 IP 反而可能被墙。追加而不是替换，才能两种网络环境都成立。
 */
private object DualPathDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val base = runCatching { DohDns.lookup(hostname) }.getOrDefault(emptyList())
        // 只有系统结果里出现 fake-IP 才去问 DoH，普通域名一次多余请求都不发
        if (base.none { isFakeIp(it.hostAddress) }) return base
        val isOverseas = PlaybackHttp.classifyStream("https://$hostname/") == PlaybackHttp.StreamRegion.OVERSEAS
        val real = (if (!isOverseas) DohDns.resolveDomesticViaDoh(hostname) else DohDns.resolveViaDoh(hostname))
            .filterNot { isFakeIp(it.hostAddress) }
        if (real.isEmpty()) return base
        return (base + real).distinctBy { it.hostAddress }
    }
}

/**
 * 代理的 fake-IP 网段（Clash / Sing-box / mihomo 默认 198.18.0.0/15）。
 *
 * 这不是错误——能走通的时候它就是正常路径；只有在**已经失败**时才拿来解释原因。
 */
private fun isFakeIp(addr: String?): Boolean {
    val p = addr?.split('.')?.mapNotNull { it.toIntOrNull() } ?: return false
    if (p.size != 4) return false
    return p[0] == 198 && (p[1] == 18 || p[1] == 19)
}

/**
 * 播放失败时的网络自检。
 *
 * 只诊断一件事：**这个 host 的系统解析是不是被本机 hosts 屏蔽了**。
 * 这是「能搜到内容却放不出来」最常见的环境原因，而且用户完全看不出来——
 * 界面上只有一句 2001，重试多少次都一样。
 *
 * 返回 null 表示解析正常（不是 DNS 的问题），调用方就不显示任何东西。
 */
object PlaybackDnsProbe {

    suspend fun hint(url: String, httpStatus: Int = 0): String? = withContext(Dispatchers.IO) {
        // 先记原始 URL：直链常带 token / 非 ASCII，解析失败也得留下现场。
        com.aiotvlauncher.data.diag.LogFacade.i("PlayDiag", "播放失败 url=$url")

        // 本地文件（离线缓存、解密后的短剧分片）根本不走网络。
        // 以前这里会继续解析出 host="file"，再被 fake-IP 分支认成「代理问题」，
        // 于是离线播放失败时弹一段完全误导人的网络诊断 —— 必须在入口就掐掉。
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "http" && scheme != "https") return@withContext null

        // java.net.URI 对非法字符很严格（直链常带 token / 非 ASCII），解析不出来就手工截一段。
        val host = runCatching { java.net.URI(url).host }.getOrNull()
            ?: url.removePrefix("https://").removePrefix("http://")
                .substringBefore('/').substringBefore(':').takeIf { it.isNotBlank() }
        if (host.isNullOrBlank()) {
            com.aiotvlauncher.data.diag.LogFacade.w("PlayDiag", "URL 解析不出主机，跳过 DNS 自检")
            return@withContext null
        }

        // 1) 系统解析（播放器原本走的就是这条）
        val system = runCatching { Dns.SYSTEM.lookup(host) }.getOrDefault(emptyList())
        val sysAddrs = system.mapNotNull { it.hostAddress }
        val poisoned = system.isEmpty() || system.any {
            it.isAnyLocalAddress || it.isLoopbackAddress || it.hostAddress == "0.0.0.0"
        }
        // 真机上「放不出来」十次有九次只能靠这行定位。
        com.aiotvlauncher.data.diag.LogFacade.i(
            "PlayDiag",
            "host=$host 系统解析=${sysAddrs.joinToString("、").ifBlank { "空" }} 污染=$poisoned",
        )
        // 2) 不是 hosts 污染，但落到了代理的 fake-IP 网段。
        //    这条链路完全依赖中间设备「按域名转发」，规则没覆盖该域名时就会
        //    握手被关闭/超时——界面上和普通 2001 长得一模一样，用户只会反复换线路。
        if (!poisoned) {
            val fake = sysAddrs.firstOrNull { isFakeIp(it) }
            if (fake != null) {
                if (httpStatus in setOf(403, 404, 444)) {
                    val region = PlaybackHttp.classifyStream(url)
                    return@withContext when (region) {
                        PlaybackHttp.StreamRegion.DOMESTIC ->
                            "网络诊断：$host 返回 HTTP $httpStatus（代理节点出口被国内片源 CDN 地域拦截）。\n" +
                                "该片源 CDN 使用了海外段 IP，即使 App 切到国内直连通道，代理软件（如 Bettbox/Clash TUN）仍会按非 CN IP 将其送入海外代理节点。\n" +
                                "解决方法：在代理软件的分流规则中将 $host（或本应用）设为 DIRECT 直连，或临时关闭代理后即可秒播。"
                        PlaybackHttp.StreamRegion.OVERSEAS ->
                            "网络诊断：$host 为境外视频床，返回 HTTP $httpStatus（防盗链校验 / 代理出口 IP 不一致或当前节点被拦截）。\n" +
                                "若代理开启了负载均衡或自动切节点，提取线路与播放出口 IP 不一致会直接触发 403。\n" +
                                "解决方法：在代理中固定单个海外节点（避免负载均衡），或在选集里切换其他视频床线路重试。"
                        PlaybackHttp.StreamRegion.UNKNOWN ->
                            "网络诊断：$host 经代理（fake-IP $fake）返回 HTTP $httpStatus。\n" +
                                "若是国内片源，请在代理规则中将 $host 设为 DIRECT 直连；若是境外视频床，请在代理中固定单个海外节点或换一条线路重试。"
                    }
                }
                return@withContext "网络诊断：$host 解析到代理的 fake-IP（$fake），" +
                    "连接要由中间设备按域名转发。\n" +
                    "若代理规则没覆盖这个域名，握手就会被对端关闭；" +
                    "可尝试切换代理节点，或把该域名设为直连。"
            }
            return@withContext null
        }

        // 2) 被污染了，看看 DoH 能不能救回来
        val doh = runCatching { DohDns.lookup(host) }
            .getOrDefault(emptyList())
            .mapNotNull { it.hostAddress }
            .filter { it.isNotBlank() && it != "0.0.0.0" }

        if (doh.isNotEmpty()) {
            "网络诊断：$host 的系统解析被本机 hosts 屏蔽" +
                "（解析成 ${sysAddrs.joinToString("、").ifBlank { "空" }}），" +
                "已改用 DoH 解析为 ${doh.joinToString("、")}。\n" +
                "若仍失败，多半是该站点只接受浏览器请求（防盗链 / Cloudflare 校验）。"
        } else {
            "网络诊断：$host 被本机 hosts 屏蔽" +
                "（解析成 ${sysAddrs.joinToString("、").ifBlank { "空" }}），" +
                "DoH 也没能取到真实 IP。\n" +
                "需要在路由器或系统的屏蔽表里移除该域名，或者换一条线路。"
        }
    }
}
