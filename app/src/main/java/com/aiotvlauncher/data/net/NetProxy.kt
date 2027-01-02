package com.aiotvlauncher.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * 显式代理支持。
 *
 * 背景：模拟器/部分电视盒子需要挂 PC 上的代理才能访问境外站点（实测 `archive.org`、
 * `dailymotion.com` 直连都是超时，走宿主 mihomo 的 7890 立刻 200）。系统的
 * `http_proxy` 全局设置虽然会被 `ProxySelector` 读到，但**不同 HTTP 栈的读取时机不一样**：
 * OkHttp 在部分路径下拿不到，Coil 自己的图片客户端更是经常拿不到 ——
 * 表现就是"能搜到结果、封面全是空白"。
 *
 * 这里直接读 `Settings.Global.HTTP_PROXY`（就是 `adb shell settings put global http_proxy`
 * 写的那个键），给客户端设**显式代理**，不再依赖隐式的 ProxySelector。
 *
 * 代理关掉（值为空或 `:0`）时不做任何事，行为与原来完全一致。
 */
object NetProxy {

    /**
     * 代理模式（设置 → 网络 → 代理模式）。
     *
     * 默认 [Mode.DIRECT]。以前是"系统没代理、用户没填就自动去探本机 7890"，
     * 在模拟器上方便，在真机上等于偷偷改了全局出网路径 —— 代理软件一停，
     * 所有请求（含国内采集站、海报、播放）一起失败，且用户完全不知道发生了什么。
     */
    enum class Mode(val label: String, val hint: String) {
        AUTO(
            "自动识别（推荐·默认）",
            "实时感知第三方代理软件（Clash/Mihomo/v2rayNG 等 VPN 透明代理、系统 HTTP 代理或本机 7890/7897/10808 等端口）；代理关闭后自动恢复直连。",
        ),
        DIRECT(
            "强制直连",
            "不主动挂 HTTP 代理（系统级 VPN 透明代理仍按代理软件自身分流规则生效）。",
        ),
        MANUAL(
            "手动指定",
            "只使用下面填的代理地址（host:port，例如 192.168.1.5:7890 或 127.0.0.1:7890）。",
        ),
    }

    private const val PREF = "nexttv_net"
    private const val KEY_MODE = "proxy_mode"
    private const val KEY_MANUAL = "manual_proxy"

    /** 当前模式。默认 AUTO（自动识别本机第三方代理）。 */
    @Volatile
    var mode: Mode = Mode.AUTO
        private set

    /** 实时可观察的本机代理识别结果（供设置页与 WeBox 等界面实时展示）。 */
    var detectedVpn by mutableStateOf(false)
        private set
    var detectedSummary by mutableStateOf("正在检测本机代理…")
        private set

    fun loadMode(context: Context) {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_MODE, Mode.AUTO.name)
        }.getOrNull()
        mode = runCatching { Mode.valueOf(raw ?: Mode.AUTO.name) }.getOrDefault(Mode.AUTO)
    }

    /** 切换模式：立即清缓存、重装全局选择器，不需要重启 App。 */
    fun setMode(context: Context, value: Mode) {
        mode = value
        runCatching {
            context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, value.name).apply()
        }
        // 换了模式就作废上一次的探测结果，AUTO 才会重新探本机口
        autoProxy = null
        lastProbeAt = 0L
        invalidate()
        current()
    }

    @Volatile
    private var appContext: Context? = null

    /** 读出配置后缓存一小会儿，避免每帧/每个请求都去查 Settings。 */
    @Volatile
    private var cached: Proxy? = null

    @Volatile
    private var cachedAt: Long = 0L

    /** 上一次打日志时代理状态，只在变化时输出。 */
    @Volatile
    private var loggedProxy: Proxy? = null

    @Volatile
    private var loggedForceDirect = false

    /** 上一次装到全局的代理，避免每次刷新都重设 ProxySelector。 */
    @Volatile
    private var installed: Proxy? = null
    private var installedOnce = false

    /** 系统原来的 ProxySelector，代理关掉时要还回去（在 init 里抢先抓住，免得抓到自己）。 */
    private var systemDefault: ProxySelector? = null

    private const val TTL_MS = 10_000L

    /**
     * 5.7.15：盒子上装了 Clash/Bettbox 这类代理软件、开了 VPN，但 App 仍然超时 ——
     * 因为 VPN 模式**不会**写 `Settings.Global.HTTP_PROXY`，而 `Tmdb.autoDetect`
     * 又被 `hasKey()`（没配 TMDB API Key）挡住，于是 App 一个代理都发现不了，
     * 扩展请求直接走 tun0，TLS 握手超时（实测 `missav.live ... SSL handshake timed out`）。
     *
     * 这些软件一般同时开一个**本机 HTTP 入站**（7890/7891/1080…）。这里在
     * 系统代理与手填代理都为空时，后台探一次本机口，自动挂上。
     * 不写回用户配置，也不碰 TMDB 专用代理语义；用户一旦手填就永远优先手填值。
     */
    private val LOCAL_CANDIDATES = listOf(
        "127.0.0.1:7890", "127.0.0.1:7897", "127.0.0.1:7891", "127.0.0.1:7892",
        "127.0.0.1:10808", "127.0.0.1:10809", "127.0.0.1:1080",
        "127.0.0.1:2080", "127.0.0.1:2081", "127.0.0.1:8787", "127.0.0.1:9090", "10.0.2.2:7890",
    )
    private const val PROBE_INTERVAL_MS = 30_000L
    @Volatile
    private var netCallbackRegistered = false

    /** 自动发现到的本机代理（只存内存，不落盘、不改用户设置）。 */
    @Volatile
    private var autoProxy: String? = null

    /**
     * 排障开关：强制直连，连自动探测也停掉。
     *
     * 只由 `am start --es noproxy true` 打开（不落盘、UI 里没有入口）。
     * 用途是回答一个没法靠猜的问题：代理软件开着但源全挂时，
     * 到底是「走代理这条路不通」还是「直连也不通」——
     * 两者要修的东西完全不一样（前者换节点/改分流，后者换扩展/换线路）。
     */
    @Volatile
    var forceDirect: Boolean = false

    @Volatile
    private var lastProbeAt = 0L
    private val probeLock = Any()
    private const val TAG = "NetProxy"

    /**
     * 不走代理的地址。
     *
     * `localhost` 与私有网段一律直连：
     * - 本机的手机整理页（nanohttpd）、模拟器宿主的 mock 服务（10.0.2.2）
     *   都是内网地址，丢给代理只会超时；
     * - 代理本身通常也在 10.0.2.2 / 192.168.x，绕开它能省一次无谓的连接；
     * - `.local` / `.lan` 是 NAS/路由器常见的局域网域名（飞牛常填 `fnos.lan`），
     *   以前只认 `.local`，`.lan` 会被当成外网域名交给代理 → `connection closed`。
     *
     * 未做「域名解析结果为内网 IP」的判断：`bypass()` 挂在全局 ProxySelector 的
     * select() 上，每次建连接都会调用，同步 DNS 会拖慢所有请求、且可能在主线程触发
     * StrictMode。这一条要现场用真实 NAS 域名验证后再决定，不在此臆测加入。
     */
    private fun bypass(host: String?): Boolean {
        val h = host?.lowercase().orEmpty().trimEnd('.')
        if (h.isBlank()) return true
        if (h == "localhost" || h == "::1" || h == "0.0.0.0") return true
        if (h.startsWith("127.")) return true
        if (h.endsWith(".local") || h.endsWith(".lan")) return true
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

    fun init(context: Context) {
        appContext = context.applicationContext
        loadMode(context)
        if (systemDefault == null) {
            systemDefault = runCatching { ProxySelector.getDefault() }.getOrNull()
        }
        registerNetworkWatcher(context.applicationContext)
        cachedAt = 0L
        current()
        refreshDetectionSummary()
    }

    private val probeExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "netproxy-probe").apply { isDaemon = true }
    }
    @Volatile private var pendingProbe: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var lastCapKey: String = ""

    /** 监听系统网络/VPN 切换：用户开启或关闭第三方代理 App 时毫秒级自动感知，忽略高频 RSSI/带宽抖动。 */
    private fun registerNetworkWatcher(ctx: Context) {
        if (netCallbackRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetworkChanged()
                override fun onLost(network: Network) = onNetworkChanged()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val key = "${caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}:" +
                        "${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
                    if (key == lastCapKey) return
                    lastCapKey = key
                    onNetworkChanged()
                }
            })
            netCallbackRegistered = true
        }
    }

    private fun onNetworkChanged() {
        pendingProbe?.cancel(false)
        pendingProbe = probeExecutor.schedule({
            lastProbeAt = 0L
            invalidate()
            detectLocal()
            refreshDetectionSummary()
        }, 600L, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** 供设置页「立即重新检测」按钮调用。 */
    fun recheckNow() {
        pendingProbe?.cancel(false)
        probeExecutor.execute {
            autoProxy = null
            lastProbeAt = 0L
            invalidate()
            detectLocal()
            current()
            refreshDetectionSummary()
        }
    }

    fun refreshDetectionSummary() {
        val ctx = appContext ?: return
        val vpn = hasActiveVpn()
        detectedVpn = vpn
        val sys = readSystemHttpProxy(ctx)
        val appMan = appProxySetting()
        val local = autoProxy.orEmpty()
        detectedSummary = when {
            forceDirect -> "排障强制直连"
            mode == Mode.MANUAL && appMan.isNotBlank() -> "手动指定代理 $appMan"
            sys.isNotBlank() -> if (vpn) "已识别第三方 VPN + 系统代理 $sys" else "已识别系统代理 $sys"
            vpn -> if (local.isNotBlank()) "已识别第三方 VPN 透明代理（本机端口 $local）" else "已识别第三方 VPN 透明代理（按代理软件规则分流）"
            local.isNotBlank() -> "已自动识别本机代理端口 $local"
            appMan.isNotBlank() && mode == Mode.AUTO -> "使用已配置代理 $appMan"
            else -> "未检测到第三方代理（直连）"
        }
    }

    private fun readSystemHttpProxy(ctx: Context): String {
        val global = runCatching {
            Settings.Global.getString(ctx.contentResolver, Settings.Global.HTTP_PROXY)
        }.getOrNull()?.trim().orEmpty()
        if (parseProxy(global) != null) return global
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val cm = runCatching {
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull()
            val dp = runCatching { cm?.defaultProxy }.getOrNull()
            val host = dp?.host?.trim().orEmpty()
            val port = dp?.port ?: -1
            if (host.isNotBlank() && port in 1..65535) return "$host:$port"
        }
        return ""
    }

    fun invalidate() {
        cachedAt = 0L
    }

    /**
     * 当前生效的代理；没配就 null。
     *
     * 取值分两层，**先系统、后 App**：
     * 1. `Settings.Global.HTTP_PROXY`（`adb shell settings put global http_proxy` 写的那个）；
     * 2. 没设系统代理时，用 App 里配的代理（`源设置 → TMDB 代理` 那一栏，
     *    由 `MainActivity` 放进 [com.aiotvlauncher.data.tvbox.Http.fallbackProxy]）。
     *
     * ## 为什么补第 2 层
     *
     * 之前代理只认系统设置。用户在家里给电视配了代理（或在 App 里填了 mihomo 的
     * `192.168.x.x:7890`），扩展源的请求**仍然直连** —— 而 missav / javguru / jable
     * 这类站点在直连网络下全是 `ConnectException` / 超时。表现就是本次报的问题：
     * 「扩展源有片名、没有海报，点进去没有播放地址」，而采集站一切正常。
     * 根因不是扩展适配，是这些请求根本没走代理。
     */
    fun current(): Proxy? {
        if (forceDirect) {
            // 也要把已经装到进程上的全局代理摘掉，否则 HttpURLConnection /
            // media3 这些走 ProxySelector 的栈仍会继续用旧代理
            cached = null
            installGlobal(null)
            if (!loggedForceDirect) {
                loggedForceDirect = true
                com.aiotvlauncher.data.diag.LogFacade.i(TAG, "生效代理：强制直连（排障开关 --ez noproxy true）")
            }
            return null
        }
        val now = System.currentTimeMillis()
        if (now - cachedAt < TTL_MS) return cached
        val ctx = appContext ?: return null
        val system = readSystemHttpProxy(ctx)

        val proxy: Proxy? = when (mode) {
            Mode.DIRECT -> null
            Mode.MANUAL -> parseProxy(appProxySetting())
            Mode.AUTO -> {
                val explicit = parseProxy(system) ?: parseProxy(appProxySetting())
                if (explicit != null) {
                    explicit
                } else if (hasActiveVpn()) {
                    // 已开启第三方 VPN / TUN 透明代理（Clash/Mihomo/v2rayNG 等）：
                    // 流量已由系统 tun0 接管并按代理软件规则分流，不再强套 HTTP 代理避免双重绕路。
                    detectedVpn = true
                    null
                } else {
                    maybeProbeAsync()
                    parseProxy(autoProxy.orEmpty())
                }
            }
        }
        cached = proxy
        cachedAt = now
        installGlobal(proxy)
        // 状态变化才打一条，避免每次请求刷屏。排障时这一行能直接回答
        // 「到底走没走代理、走的是哪一个」，不用再猜。
        if (proxy != loggedProxy) {
            loggedProxy = proxy
            com.aiotvlauncher.data.diag.LogFacade.i(
                TAG,
                "生效代理：${proxy ?: "直连"}（模式=${mode.name} system=$system app=${appProxySetting()} auto=$autoProxy）",
            )
        }
        return proxy
    }

    /**
     * 只在「系统没代理、用户没手填」时才找本机代理口。
     * 起守护线程做，绝不阻塞 `current()` 的调用方（它可能在主线程）。
     * 失败后 60s 内不重试 —— 用户随时可能去开代理软件，间隔到了会再探一次。
     */
    private fun maybeProbeAsync() {
        if (autoProxy != null) return
        val now = System.currentTimeMillis()
        if (now - lastProbeAt < PROBE_INTERVAL_MS) return
        synchronized(probeLock) {
            if (autoProxy != null || now - lastProbeAt < PROBE_INTERVAL_MS) return
            lastProbeAt = now
            Thread({ detectLocal() }, "netproxy-probe").apply { isDaemon = true }.start()
        }
    }

    /** 探活一次本机代理口；若先前发现的端口已关闭则自动摘除恢复直连。 */
    fun detectLocal() {
        val ctx = appContext
        if (ctx != null) detectedVpn = hasActiveVpn()
        if (mode != Mode.AUTO || forceDirect) {
            refreshDetectionSummary()
            return
        }
        // 已缓存的本地端口若已关停（代理软件退出），立刻清掉恢复直连
        val curAuto = autoProxy
        if (curAuto != null && !probeConnect(curAuto)) {
            autoProxy = null
            invalidate()
            com.aiotvlauncher.data.diag.LogFacade.i(TAG, "本机代理 $curAuto 已停止，自动恢复直连")
        }
        if (autoProxy != null || hasManualProxy()) {
            refreshDetectionSummary()
            return
        }
        for (c in LOCAL_CANDIDATES) {
            if (!probeConnect(c)) continue
            autoProxy = c
            invalidate()
            com.aiotvlauncher.data.diag.LogFacade.i(TAG, "自动发现本机代理：$c")
            break
        }
        refreshDetectionSummary()
    }

    /** 系统或用户已经指定了代理时，不需要再做本机兜底探测。 */
    private fun hasManualProxy(): Boolean {
        val ctx = appContext ?: return false
        val system = runCatching {
            Settings.Global.getString(ctx.contentResolver, Settings.Global.HTTP_PROXY)
        }.getOrNull().orEmpty()
        return parseProxy(system) != null || parseProxy(appProxySetting()) != null
    }

    /**
     * 读取本机已配置的 HTTP 代理（系统全局代理 / App 手填代理 / JVM 属性），
     * 不受 `mode == Mode.DIRECT` 影响，供 Bangumi 等境外接口在「有代理优先走代理」策略下使用。
     */
    fun deviceSystemProxy(): Proxy? {
        if (forceDirect) return null
        current()?.let { return it }
        val ctx = appContext
        if (ctx != null) {
            val sys = runCatching {
                Settings.Global.getString(ctx.contentResolver, Settings.Global.HTTP_PROXY)
            }.getOrNull().orEmpty()
            parseProxy(sys)?.let { return it }
        }
        parseProxy(appProxySetting())?.let { return it }
        val jvmHost = System.getProperty("https.proxyHost")?.trim()
            ?.ifBlank { System.getProperty("http.proxyHost")?.trim() }
            .orEmpty()
        val jvmPort = System.getProperty("https.proxyPort")?.trim()
            ?.ifBlank { System.getProperty("http.proxyPort")?.trim() }
            .orEmpty()
        if (jvmHost.isNotBlank() && jvmPort.isNotBlank()) {
            parseProxy("$jvmHost:$jvmPort")?.let { return it }
        }
        return null
    }

    /** 检测本机是否开启了 VPN（Clash/Mihomo/v2rayNG 等 TUN 模式）。 */
    fun hasActiveVpn(): Boolean {
        if (forceDirect) return false
        val ctx = appContext
        if (ctx != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            val cm = runCatching {
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            }.getOrNull()
            if (cm != null) {
                val activeHasVpn = runCatching {
                    val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                }.getOrDefault(false)
                if (activeHasVpn) return true
                val anyVpn = runCatching {
                    @Suppress("DEPRECATION")
                    cm.allNetworks.any { net ->
                        cm.getNetworkCapabilities(net)
                            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                    }
                }.getOrDefault(false)
                if (anyVpn) return true
            }
        }
        return runCatching {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
            var found = false
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("wg")) {
                    found = true
                    break
                }
            }
            found
        }.getOrDefault(false)
    }

    /** 本机是否具备可用代理环境（显式系统/App 代理，或活动中的 VPN 隧道）。 */
    fun hasDeviceProxyOrVpn(): Boolean =
        !forceDirect && (deviceSystemProxy() != null || hasActiveVpn())

    /**
     * 用 CONNECT 探活，而不是只看端口是否 LISTEN：端口开着但不认 CONNECT
     * （比如某个无关服务）不能算代理，否则会把所有请求送进黑洞。
     * 只要回了一行 HTTP 状态就认为它是 HTTP 代理（407 需认证也算，用户可在设置里手填带认证的）。
     */
    private fun probeConnect(raw: String): Boolean {
        val p = parseProxy(raw) ?: return false
        val addr = p.address() as? InetSocketAddress ?: return false
        return runCatching {
            java.net.Socket().use { s ->
                s.connect(InetSocketAddress(addr.hostString, addr.port), 700)
                s.soTimeout = 1_500
                val req = "CONNECT www.gstatic.com:443 HTTP/1.1\r\nHost: www.gstatic.com:443\r\n\r\n"
                s.getOutputStream().apply {
                    write(req.toByteArray(Charsets.US_ASCII)); flush()
                }
                val line = java.io.BufferedReader(
                    java.io.InputStreamReader(s.getInputStream(), Charsets.US_ASCII),
                ).readLine()
                line?.startsWith("HTTP/") == true
            }
        }.getOrDefault(false)
    }

    /** 用户在「设置 → 网络 → 代理模式 → 手动指定」里填的地址（可能带 `http://` 前缀）。 */
    fun manualAddress(): String = runCatching {
        appContext?.applicationContext
            ?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.getString(KEY_MANUAL, "").orEmpty()
    }.getOrNull().orEmpty()

    fun setManualAddress(context: Context, value: String) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_MANUAL, value.trim()).apply()
        }
        invalidate()
        current()
    }

    /**
     * 当前可用的"用户指定代理"。
     *
     * 优先用网络设置页填的地址；没填才回退到 TMDB 那一栏（老用户升级上来时
     * 只有 TMDB 里填过，行为不会突然变空）。
     */
    private fun appProxySetting(): String {
        val own = manualAddress()
        if (own.isNotBlank()) return own
        return runCatching { com.aiotvlauncher.data.tvbox.Http.fallbackProxy }.getOrNull().orEmpty()
    }

    /** `host:port` / `http://host:port` / `:0` → Proxy。解析不出来返回 null。 */
    private fun parseProxy(rawValue: String): Proxy? {
        val raw = rawValue.trim()
            .removePrefix("http://").removePrefix("https://").removeSuffix("/")
        if (raw.isBlank() || raw == "null" || raw == ":0" || raw == "0") return null
        val host = raw.substringBefore(':').trim()
        val port = raw.substringAfter(':', "").trim().toIntOrNull()
        if (host.isBlank() || port == null || port <= 0) return null
        return runCatching { Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)) }.getOrNull()
    }

    /**
     * 把代理装成**进程级默认**，而不只是给我们自己的 OkHttpClient 用。
     *
     * 为什么必须这么做：内嵌的上游 Aerial 桌面自己取航拍影片（`RangedHttpSource` 用
     * `URL().openConnection()`、关键帧与播放用 media3 的 `DefaultHttpDataSource`），
     * 这些都不认识我们的 Builder。国内直连 Apple 的 CDN 会在 TLS 握手阶段被掐，
     * 日志里就是：
     * ```
     * AerialDiag: wallpaper film file not opened: RuntimeException
     * AerialDiag: wallpaper film file not opened through the app: SSLHandshakeException
     * ```
     * 表现正是"选了航拍壁纸但画面不动"。
     *
     * 两件事一起做：
     * 1. `ProxySelector.setDefault(...)`：HttpURLConnection、media3 的 Http 数据源都走它；
     * 2. `http(s).proxyHost/Port` 系统属性：JDK 内部与部分三方库只认这两个属性。
     */
    private fun installGlobal(proxy: Proxy?) {
        if (installedOnce && installed == proxy) return
        installedOnce = true
        installed = proxy

        val addr = proxy?.address() as? InetSocketAddress
        runCatching {
            if (addr == null) {
                listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "http.nonProxyHosts")
                    .forEach { System.clearProperty(it) }
                ProxySelector.setDefault(systemDefault)
            } else {
                val host = addr.hostString
                val port = addr.port.toString()
                System.setProperty("http.proxyHost", host)
                System.setProperty("http.proxyPort", port)
                System.setProperty("https.proxyHost", host)
                System.setProperty("https.proxyPort", port)
                System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]")
                ProxySelector.setDefault(object : ProxySelector() {
                    override fun select(uri: URI?): List<Proxy> {
                        val h = uri?.host
                        // 5.7.19：被本机 hosts 屏蔽的域名不能交给 HTTP 代理 ——
                        // 代理端同样读那张 hosts，CONNECT 200 之后仍会连到 0.0.0.0。
                        // 放行成 NO_PROXY，让调用方自己解析（OkHttp 会走 DohDns）。
                        return if (bypass(h) ||
                            (uri != null && com.aiotvlauncher.data.providers.FnOsProvider.isFnosUri(uri)) ||
                            DohDns.isBlockedBySystemDns(h)
                        ) {
                            listOf(Proxy.NO_PROXY)
                        } else {
                            listOf(proxy)
                        }
                    }

                    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
                })
            }
        }
    }

    /** 给客户端挂上显式代理（没有配代理时原样返回）。 */
    /**
     * 5.7.15：**动态**注入，而不是构建时 `builder.proxy(p)` 一次性写死。
     *
     * `NetworkHelper.client` 是 `by lazy` 单例，扩展 APK 的所有请求都复用它。
     * 以前客户端一建好代理就固定了：用户"先开 App、后开代理软件"、
     * 或运行中切换节点/端口，都得杀进程重启才生效 —— 这正是盒子上
     * 「代理软件明明开着，App 仍超时」的第二个原因。
     *
     * 改成 `proxySelector`：OkHttp 每次新建连接都会回调 `select()`，
     * 里面读 `current()`（10s 缓存 + 自动探测），运行期变化立刻生效。
     * 逻辑与 `ImagesProxySelector` 一致，全局只认这一套规则。
     */
    fun apply(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder.proxySelector(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                val host = uri?.host
                if (forceDirect || bypass(host) ||
                    (uri != null && com.aiotvlauncher.data.providers.FnOsProvider.isFnosUri(uri))
                ) return listOf(Proxy.NO_PROXY)
                // 直连模式必须在这里就断掉：current() 返回 null 后如果回落到
                // systemDefault，系统代理照样会被用上，「默认直连」就成了空话。
                if (mode == Mode.DIRECT) return listOf(Proxy.NO_PROXY)
                // 5.7.19：本机 hosts 把该域名解成 0.0.0.0 时，HTTP 代理的 CONNECT
                // 会在代理端撞上同一张 hosts。放行成直连，OkHttp 才会自己走 DohDns
                // 拿到真实 IP；流量仍由系统 VPN(tun0) 按 IP 正常分流。
                if (DohDns.isBlockedBySystemDns(host)) return listOf(Proxy.NO_PROXY)
                val p = current()
                    ?: return systemDefault?.select(uri) ?: listOf(Proxy.NO_PROXY)
                return listOf(p)
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        })
}
