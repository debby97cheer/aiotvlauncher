package com.aiotvlauncher.data.net

import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 系统 DNS 被本机 hosts 屏蔽时的兜底解析（5.7.19）。
 *
 * ## 现场
 *
 * N1 盒子的 `/system/etc/hosts` 是 **PROJECT LITE / Kninja** 屏蔽表
 * （2024-02-01，100610 条 `0.0.0.0` 记录），其中明确有：
 * ```
 * 0.0.0.0 jav.guru
 * 0.0.0.0 www.jav.guru
 * 0.0.0.0 javgg.net
 * 0.0.0.0 jable.tv
 * ```
 * 而 Bettbox 的 Clash DNS 配了 `use-system-hosts: true` +
 * `nameserver-policy {"*": "system"}`，于是 App 里 `Dns.SYSTEM.lookup()` 直接拿到
 * `0.0.0.0`。这个地址和"解析失败"不同，它是**一个能用的 IP**，OkHttp 会老老实实
 * 去连 `0.0.0.0:443`，日志里就是：
 * ```
 * ExtHttp: GET https://javgg.net/jav/page/1?s=jav 失败：ConnectException
 *          Failed to connect to javgg.net/0.0.0.0:443
 * ```
 * `missav.live` 是 2024 年之后启用的新域名，不在这张表里，拿到 Bettbox 的
 * fake-ip `198.18.0.13` 正常进隧道 —— 这就是"四个 NSFW 源只有一个能用"的全部原因，
 * 与扩展解析规则、代理节点、App 的代理开关都无关。
 *
 * ## 做法
 *
 * 系统结果**正常时完全不介入**（不增加任何请求）；只有当它是空、
 * `0.0.0.0` / `127.x` / `::1` / 链路本地这类"明显不可能指向公网站点"的地址时，
 * 才用 DoH 重问一次，把真实 IP 交给 OkHttp。OkHttp 仍用**原域名**做 SNI / Host，
 * 所以 Cloudflare 前置、虚拟主机、证书校验都不受影响。
 *
 * 顺带提供 [isBlockedBySystemDns]：代理模式下 OkHttp 用 HTTP CONNECT 时**不会**
 * 调 `Dns`，被污染域名得由代理选择器提前放行成 NO_PROXY，才能走上面这条自解析路径
 * （否则代理端仍会用同一张 hosts 表把域名解成 0.0.0.0）。
 *
 * 注意：DoH 客户端自己钉死 `Dns.SYSTEM` + `Proxy.NO_PROXY`，否则会递归回本类。
 *
 * ## 5.7.57：IPv4 优先（黄果 / 华为机型差异的直接原因）
 *
 * 实测（N1，中国电信双栈）`huangguoai.com`、`huangguoai.ai`、`api.huangju.net`
 * 都同时有 A / AAAA 记录，系统 DNS 把 **AAAA 排在前面**；而设备虽拿到了
 * `240e:…` 的 IPv6 地址，IPv6 出口却连不通这些境外 CDN：
 * ```
 * failed to connect to huangguoai.com/2a03:2880:… (port 443) … after 15000ms
 * ```
 * `suspicious()` 只判「本机/环回/链路本地」，IPv6 公网地址完全合法，所以
 * DoH 不会被触发；OkHttp 按 DNS 返回的顺序建连，第一条 IPv6 就把 15 秒的
 * 连接超时耗尽，根本轮不到能通的 IPv4 —— 接口层直接失败，连播放器都进不去。
 *
 * 华为/鸿蒙在国内双栈网络里常出现「IPv6 已分配但出口异常」，OPPO 往往
 * 优先走 IPv4，这正是「两个黄果源在华为都放不了、OPPO 正常」的机型差异。
 * 这里只做**稳定排序**（不改集合、不丢 IPv6）：IPv4 排前、IPv6 留作备选，
 * 对本来就走 IPv4 的机器零影响。
 */
object DohDns : Dns {

    private const val TAG = "DohDns"

    /** DoH 成功结果缓存：海报墙一次几十张图，不能每张都去问一次 DoH。 */
    private const val POSITIVE_TTL_MS = 5 * 60 * 1000L

    /** DoH 全挂时的负缓存，避免每次连接都白等 3 个 6 秒超时。 */
    private const val NEGATIVE_TTL_MS = 30 * 1000L

    /** "系统解析是否被屏蔽"的判定缓存（给代理选择器用）。 */
    private const val SYSTEM_TTL_MS = 60 * 1000L

    /**
     * 只保留可信端点。
     *
     * - `doh.pub`（腾讯 DNSPod）：国内可直连，实测对这三个域名返回稳定的 CDN IP；
     * - `dns.google` / `cloudflare-dns`：结果干净，但需要境外出口，
     *   只在 `doh.pub` 不可达时兜底（代理软件开着时由 tun0 带出去）。
     *
     * ★ 刻意**不收阿里系 DoH**（`dns.alidns.com` / `223.5.5.5`）：实测对同一域名
     * 每次都返回不同的境外 IP（`31.13.75.12` / `69.171.247.71` /
     * `108.160.161.20` …，全是 Facebook / Dropbox 段），是典型的污染应答。
     * 拿它兜底只会把"立刻 ECONNREFUSED"换成"慢慢 TLS 超时"，更难排查。
     */
    private val ENDPOINTS = listOf(
        "https://doh.pub/dns-query",
        "https://dns.google/resolve",
        "https://cloudflare-dns.com/dns-query",
    )

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** DoH 查询专用客户端：沿用 TLS 兜底，但 DNS 与代理都必须绕开本类。 */
    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .dns(Dns.SYSTEM)
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private data class Cached(val addrs: List<InetAddress>, val at: Long)

    private val resolved = ConcurrentHashMap<String, Cached>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val systemState = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    /**
     * 「强制 DoH」的结果缓存，与 [resolved] 分开。
     *
     * [resolved] 存的是「系统解析被 hosts 污染后的替代结果」；
     * 这里存的是「不管系统给什么，都要一份真实 IP」——播放的双路兜底用。
     */
    private val dohOnly = ConcurrentHashMap<String, Cached>()

    /** 国内域名专用 DoH 缓存（优先走腾讯 doh.pub 获取真实大陆 CDN IP，避免 Cloudflare/Google 返回境外节点）。 */
    private val dohDomestic = ConcurrentHashMap<String, Cached>()

    /**
     * 国内域名专用 DoH：先问国内 `doh.pub`，保证拿到真正的大陆 GeoDNS IP（命中代理 `GEOIP,CN,DIRECT`），
     * 仅在 `doh.pub` 不可达时才回落多端点共识。
     */
    fun resolveDomesticViaDoh(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        dohDomestic[hostname]?.let {
            if (it.addrs.isNotEmpty() && now - it.at < POSITIVE_TTL_MS) return preferIpv4(it.addrs)
        }
        val cn = preferIpv4(runCatching { queryOne(ENDPOINTS.first(), hostname) }.getOrDefault(emptyList()))
        if (cn.isNotEmpty()) {
            dohDomestic[hostname] = Cached(cn, now)
            Log.i(TAG, "$hostname 国内 DoH(${ENDPOINTS.first()}) -> ${cn.joinToString { it.hostAddress.orEmpty() }}")
            return cn
        }
        return resolveViaDoh(hostname)
    }

    /**
     * 强制用 DoH 解析，不看系统结果。
     *
     * 为什么需要：代理的 fake-IP 模式下域名会解到 `198.18.x.x`，连接能否成立
     * 完全取决于中间设备有没有接管该域名。规则一漏，TLS 就被对端关掉
     * （现象是「解析正常却连不上」）。这时把 DoH 拿到的真实 IP 作为**第二条路由**
     * 交给 OkHttp，让它自己换着试。
     *
     * 有 5 分钟缓存，且只在系统结果看起来是 fake-IP 时才会调用，不会拖慢普通请求。
     */
    fun resolveViaDoh(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        dohOnly[hostname]?.let {
            if (it.addrs.isNotEmpty() && now - it.at < POSITIVE_TTL_MS) return preferIpv4(it.addrs)
        }
        val addrs = preferIpv4(runCatching { queryDoh(hostname) }.getOrDefault(emptyList()))
        if (addrs.isNotEmpty()) dohOnly[hostname] = Cached(addrs, now)
        return addrs
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        resolved[hostname]?.let {
            if (it.addrs.isNotEmpty() && now - it.at < POSITIVE_TTL_MS) return preferIpv4(it.addrs)
        }

        val system = preferIpv4(
            runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
        )
        val blocked = system.isEmpty() || system.any { suspicious(it) }
        systemState[hostname] = blocked to now
        if (!blocked) {
            // 系统只回了 IPv6 的情况要补一次 A 记录。
            //
            // 实测（N1 + 红果直链）：`v5-ex-reading-video.qznovelvod.com` 系统解析只给
            // `240e:...`，但该域名其实有 IPv4。电视的 IPv6 出口到 CDN 边缘拿回的是
            // 非视频内容，ExoPlayer 直接报 `3001 CONTAINER_MALFORMED`；补上 IPv4
            // 并把 A 记录排在前面（OkHttp 按顺序建连）就能正常播。
            if (system.none { it is java.net.Inet4Address }) {
                val doh = preferIpv4(queryDoh(hostname))
                val v4 = doh.filterIsInstance<java.net.Inet4Address>()
                if (v4.isNotEmpty()) {
                    val merged = preferIpv4((doh + system).distinctBy { it.hostAddress })
                    resolved[hostname] = Cached(merged, now)
                    Log.i(
                        TAG,
                        "$hostname 系统只给了 IPv6，补 A 记录：" +
                            merged.joinToString { it.hostAddress.orEmpty() },
                    )
                    return merged
                }
            }
            return system
        }

        if (now - (failedAt[hostname] ?: 0L) < NEGATIVE_TTL_MS) return system
        val doh = preferIpv4(queryDoh(hostname))
        if (doh.isNotEmpty()) {
            resolved[hostname] = Cached(doh, now)
            failedAt.remove(hostname)
            Log.i(
                TAG,
                "$hostname 系统解析=${system.joinToString { it.hostAddress.orEmpty() }.ifEmpty { "空" }}" +
                    " 被本机 hosts 屏蔽，DoH 改用 ${doh.joinToString { it.hostAddress.orEmpty() }}",
            )
            return doh
        }
        failedAt[hostname] = now
        Log.w(TAG, "$hostname 系统解析被屏蔽，但 DoH 未取到地址，保持原结果")
        return system
    }

    /**
     * 这个 host 的系统解析是否已经被本机 hosts 屏蔽。
     *
     * 给 [NetProxy] 的代理选择器用：HTTP 代理模式下 OkHttp 发 `CONNECT host:443`
     * 时**不会**调 [Dns]，必须在这里提前把该域名放行成 NO_PROXY，
     * 让 OkHttp 自己做 DNS（于是走到 [lookup]）并按真实 IP 直连进 tun0。
     * 判定结果缓存 60s，海报墙不会因此多出成百上千次 DNS 查询。
     */
    fun isBlockedBySystemDns(host: String?): Boolean {
        val h = host?.lowercase().orEmpty()
        if (h.isBlank() || h == "localhost" || IPV4.matches(h) || h.contains(':')) return false
        val now = System.currentTimeMillis()
        systemState[h]?.let { (bad, at) ->
            if (now - at < SYSTEM_TTL_MS) return bad
        }
        val bad = runCatching {
            val list = Dns.SYSTEM.lookup(h)
            list.isEmpty() || list.any { suspicious(it) }
        }.getOrDefault(false)
        systemState[h] = bad to now
        return bad
    }

    /**
     * IPv4 优先的稳定排序：只调整 OkHttp 的尝试顺序，IPv6 仍作为备选保留。
     * 详见类注释「5.7.57」一节：IPv6 排在前面会把连接超时耗光，导致 A 记录
     * 明明可用却连不上。
     */
    private fun preferIpv4(list: List<InetAddress>): List<InetAddress> =
        list.sortedBy { if (it is java.net.Inet4Address) 0 else 1 }

    /** 这个解析结果是否"看着就不对"：真实公网站点不会把域名指向本机/未指定地址。 */
    private fun suspicious(addr: InetAddress): Boolean =
        addr.isAnyLocalAddress || addr.isLoopbackAddress ||
            addr.isLinkLocalAddress || addr.isMulticastAddress

    /**
     * 多端点**共识查询**。
     *
     * 实测（2026-11-12，同一台 N1）：对 `jable.tv`，国内 `doh.pub` 偶尔返回
     * `128.242.240.125` 这种污染 IP（TLS 握手必然超时），而 `dns.google` /
     * `cloudflare-dns` 稳定返回 `104.20.42.172` / `172.66.167.218`。
     * 污染应答的特征就是**每次都不一样、且和其它端点对不上**，所以用投票筛：
     * 至少两个独立端点都给出的 IP 才采信。单端点可用时仍照用（总好过 0.0.0.0）。
     */
    private fun queryDoh(hostname: String): List<InetAddress> {
        // 并发问三个端点、最多等 5 秒：没开 VPN 时境外端点会连不上，
        // 串行等超时会把首次解析拖到十几秒；并发 + 上限把代价钉死。
        val results = java.util.Collections.synchronizedList(ArrayList<Pair<String, List<String>>>())
        val done = java.util.concurrent.CountDownLatch(ENDPOINTS.size)
        for (base in ENDPOINTS) {
            Thread({
                try {
                    val ok = runCatching { queryOne(base, hostname) }
                        .onFailure { Log.w(TAG, "DoH $base 查询 $hostname 失败：${it.javaClass.simpleName}") }
                        .getOrDefault(emptyList())
                    if (ok.isNotEmpty()) {
                        results += base to ok.mapNotNull { it.hostAddress }.filter { it.isNotBlank() }
                    }
                } finally {
                    done.countDown()
                }
            }, "doh-$hostname").apply { isDaemon = true }.start()
        }
        runCatching { done.await(5, TimeUnit.SECONDS) }
        val snapshot = synchronized(results) { results.toList() }

        val votes = HashMap<String, Int>()
        snapshot.forEach { (_, list) ->
            list.distinct().forEach { votes[it] = (votes[it] ?: 0) + 1 }
        }
        val agreed = votes.filterValues { it >= 2 }.keys.toList()
        if (agreed.isNotEmpty()) {
            Log.i(TAG, "$hostname DoH 共识 ${agreed.joinToString()}（端点 ${snapshot.joinToString { it.first }}）")
            return agreed.mapNotNull { literal(it) }
        }
        // 没有共识：优先用境外端点（境内端点更容易被投毒），否则用唯一拿到的那个结果
        val chosen = snapshot.firstOrNull { it.first != ENDPOINTS.first() } ?: snapshot.firstOrNull()
            ?: return emptyList()
        Log.w(TAG, "$hostname DoH 端点答案不一致，采用 ${chosen.first}: ${chosen.second.joinToString()}")
        return chosen.second.mapNotNull { literal(it) }
    }

    /** 只把字面 IP 转成 [InetAddress]，不会再触发一次系统 DNS。 */
    private fun literal(ip: String): InetAddress? =
        runCatching { InetAddress.getByName(ip) }.getOrNull()?.takeIf { !suspicious(it) }

    private fun queryOne(base: String, hostname: String): List<InetAddress> {
        val req = Request.Builder()
            .url("$base?name=$hostname&type=A")
            .header("Accept", "application/dns-json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val root = JSONObject(resp.body.string())
            if (root.optInt("Status", -1) != 0) return emptyList()
            val answers = root.optJSONArray("Answer") ?: return emptyList()
            val out = ArrayList<InetAddress>(answers.length())
            for (i in 0 until answers.length()) {
                val item = answers.optJSONObject(i) ?: continue
                // type 1 = A；只要 IPv4，避免 IPv6 在部分网络下更慢
                if (item.optInt("type", 1) != 1) continue
                val ip = item.optString("data").trim()
                // 只收字面 IP：CNAME 的名字若交给 InetAddress.getByName 又会走回系统 DNS
                if (!IPV4.matches(ip)) continue
                runCatching { InetAddress.getByName(ip) }.getOrNull()
                    ?.takeIf { !suspicious(it) }
                    ?.let { out += it }
            }
            return out
        }
    }
}
