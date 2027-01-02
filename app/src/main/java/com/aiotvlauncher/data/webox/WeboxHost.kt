package com.aiotvlauncher.data.webox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.js.QuickJsBridge
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * WeBox 脚本宿主。
 *
 * ## 为什么复用 [QuickJsBridge] 而不是再引一个原生 QuickJS
 * 工程里已经有这层（WebView 模拟 `com.whl.quickjs` 的 API），spider.jar 与 Legado
 * 书源都在用。WeBox 脚本要的只是「有个 JS 引擎能 eval + 能回调 Java」，
 * 这层正好够；再引 `quickjs-android` 就要按 ABI 打三份 .so，和本工程
 * 「避免多余原生库」的取向冲突。
 *
 * ## HTTP 为什么不能用同步桥
 * `QuickJsBridge` 的 `@JavascriptInterface` 调用是**同步**的，而 JS 跑在 WebView 的
 * UI 线程上。真在桥里等一次 18 秒的网络请求，界面直接 ANR。
 * 所以这里拆成三步：
 *
 * 1. `__wbBegin(payload)` —— 立刻把请求丢给 OkHttp 的**异步**队列，返回一个 id；
 * 2. `__wbPoll(id)` —— 纯内存查询，没完成返回空串；
 * 3. JS 侧用 `setTimeout` 轮询，事件循环不被阻塞；
 *    上层 [run] 再从 Kotlin 侧定时 eval 一次 `window.__wbRes` 把结果取回来。
 *
 * ## 脚本契约（与 WeBox 对齐的部分）
 * ```
 * WeBox.define({
 *   api:"1.1", id:"...", name:"...", version:"...",
 *   async list(ctx, req){...}, async search(ctx, req){...},
 *   async detail(ctx, req){...}, async play(ctx, req){...}
 * })
 * ```
 * `ctx` 目前提供：settings / url.origin / url.resolve / signal / fail / store /
 * cache / binary.size / http.get / http.post。
 *
 * **未提供**：`ctx.html`（需要 cheerio）、`ctx.crypto`（需要 crypto-js）。
 * 依赖这两者的脚本会在调用点抛出中文错误，而不是静默返回空数据。
 */
object WeboxHost {

    private const val TAG = "WeboxHost"

    /** 单次脚本调用的总时限。WeBox 自己的 http 默认 18s，这里给够余量。 */
    var timeoutMs = 30_000L

    /**
     * 按脚本隔离的 Cookie 罐。
     *
     * 这些源几乎都是「先 GET 页面拿 set-cookie，再带着 cookie 请求接口」的两步流程。
     * 第一版没带 Cookie 罐，结果 6 个脚本都返回自己的 `INVALID_RESPONSE`
     * —— 看上去像解析失败，实际是第二步请求被当成了新会话。
     *
     * 用 `activeScript` 标记当前脚本而不是 ThreadLocal：CookieJar 的回调跑在
     * OkHttp 的调度线程上，拿不到调用线程的 ThreadLocal。代价是两个脚本同时跑
     * 时可能串号（当前调用都是串行的，日志里也能看出来）。
     */
    @Volatile
    private var activeScript: String? = null
    private val cookiesByScript = ConcurrentHashMap<String, MutableList<okhttp3.Cookie>>()

    private val cookieJar: okhttp3.CookieJar = object : okhttp3.CookieJar {
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            val key = activeScript ?: return
            val list = cookiesByScript.getOrPut(key) { mutableListOf() }
            synchronized(list) {
                for (c in cookies) {
                    list.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                    list.add(c)
                }
            }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            val key = activeScript
            val now = System.currentTimeMillis()
            val out = ArrayList<okhttp3.Cookie>()
            val seen = HashSet<String>()
            if (key != null) {
                val list = cookiesByScript[key]
                if (list != null) {
                    synchronized(list) {
                        list.removeAll { it.expiresAt < now }
                        list.filter { it.matches(url) }.forEach { c ->
                            out += c
                            seen += c.name
                        }
                    }
                }
            }
            // 自动合并系统 WebView 已通过验证的 Cookie（如 Cloudflare cf_clearance），供脚本免重复过检
            runCatching {
                val raw = android.webkit.CookieManager.getInstance().getCookie(url.toString()).orEmpty()
                if (raw.isNotBlank()) {
                    for (pair in raw.split(';')) {
                        val eq = pair.indexOf('=')
                        if (eq <= 0) continue
                        val name = pair.substring(0, eq).trim()
                        val value = pair.substring(eq + 1).trim()
                        if (name.isEmpty() || !seen.add(name)) continue
                        okhttp3.Cookie.Builder()
                            .name(name)
                            .value(value)
                            .domain(url.host)
                            .path("/")
                            .build()
                            .let { out += it }
                    }
                }
            }
            return out
        }
    }

    /**
     * 出站代理在设置里可改，改完不能还用旧连接池 —— 按「代理串」缓存客户端，
     * 换了代理就重建一个，其余情况复用（OkHttp 的连接池与线程池都不该每次重建）。
     */
    @Volatile
    private var httpCache: Pair<String, OkHttpClient>? = null
    private val httpCacheLock = Any()

    /** 内存 HLS 分片代理复用同一个客户端，出站代理/DNS/Cookie 配置才不会两套。 */
    internal fun client(): OkHttpClient {
        val manualProxy = runCatching { WeboxStore.proxy() }.getOrDefault("").trim()
        val globalProxy = if (manualProxy.isBlank()) {
            runCatching { com.aiotvlauncher.data.net.NetProxy.current() }.getOrNull()
        } else null
        val globalKey = (globalProxy?.address() as? java.net.InetSocketAddress)
            ?.let { "${it.hostString}:${it.port}" }.orEmpty()
        val cacheKey = if (manualProxy.isNotBlank()) "m:$manualProxy" else "g:$globalKey"
        httpCache?.let { (key, c) -> if (key == cacheKey) return c }
        return synchronized(httpCacheLock) {
            httpCache?.let { (key, c) -> if (key == cacheKey) return@synchronized c }
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .cookieJar(cookieJar)
                .apply {
                    // 第三方影视/WeBox 野站普遍存在自签证书、过期证书或中间证书链不全（如荐片 Chain validation failed），
                    // 脚本出站客户端统一启用宽容 TLS 信任，避免证书校验拦截正常片源。
                    runCatching {
                        val trustAll = object : javax.net.ssl.X509TrustManager {
                            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
                        }
                        val sc = javax.net.ssl.SSLContext.getInstance("TLS")
                        sc.init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), java.security.SecureRandom())
                        sslSocketFactory(sc.socketFactory, trustAll)
                        hostnameVerifier { _, _ -> true }
                    }
                }
                // 优先 IPv4。
                // 这台机器（以及不少电视盒子）有 IPv6 地址但没有可用的 IPv6 出口：
                // 站点同时给出 A 与 AAAA 时，OkHttp 默认按解析顺序先连 IPv6，
                // 要等满 15 秒连接超时才回落 —— MissAV / 肉視頻 之前就是这么「网络失败」的。
                // 排序不改候选集，只是把 IPv4 提前，IPv6 仍作为兜底。
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<java.net.InetAddress> =
                        okhttp3.Dns.SYSTEM.lookup(hostname)
                            .sortedBy { if (it.address.size == 4) 0 else 1 }
                })
            if (manualProxy.isNotBlank()) {
                val cleaned = manualProxy
                    .replace(Regex("^(https?|socks5?)://", RegexOption.IGNORE_CASE), "")
                    .trimEnd('/')
                val host = cleaned.substringBeforeLast(':', cleaned).trim().ifBlank { "127.0.0.1" }
                val port = cleaned.substringAfterLast(':', "7890").toIntOrNull()?.takeIf { it in 1..65535 } ?: 7890
                runCatching {
                    builder.proxy(
                        java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(host, port)),
                    )
                    Log.i(TAG, "脚本 HTTP 走手动代理 $host:$port")
                }
            } else if (globalProxy != null) {
                builder.proxy(globalProxy)
                Log.i(TAG, "脚本 HTTP 自动跟随全局代理 $globalKey")
            }
            val oldClient = httpCache?.second
            val built = builder.build()
            httpCache = cacheKey to built
            runCatching { oldClient?.connectionPool?.evictAll() }
            built
        }
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    @Volatile
    private var appCtx: android.content.Context? = null

    /** 两个库都比较大（156 KB + 72 KB），读一次缓存住，别每次调用都读 assets。 */
    private var cheerioCache: String? = null
    private var cryptoCache: String? = null

    fun init(context: android.content.Context) {
        // 剥离外置插件的 ContextWrapper，始终持有真正包含 assets/webox/cheerio.js 的宿主 ApplicationContext；
        // 绝不允许 plugin-boxmanager 等插件反射调用 WeboxStore.init(pluginCtx) 时把宿主 appCtx 覆盖掉！
        val resolved = resolveHostContext(context)
        if (appCtx == null || hasWeboxAssets(resolved)) {
            appCtx = resolved
        }
    }

    private fun hasWeboxAssets(ctx: android.content.Context): Boolean = runCatching {
        ctx.assets.open("webox/cheerio.js").use { true }
    }.getOrDefault(false)

    private fun resolveHostContext(ctx: android.content.Context): android.content.Context {
        if (hasWeboxAssets(ctx)) return ctx.applicationContext.takeIf { hasWeboxAssets(it) } ?: ctx
        var cur: android.content.Context? = ctx
        var guard = 0
        while (cur is android.content.ContextWrapper && guard < 8) {
            cur = cur.baseContext
            guard++
            if (cur != null && hasWeboxAssets(cur)) {
                return cur.applicationContext.takeIf { hasWeboxAssets(it) } ?: cur
            }
        }
        return ctx.applicationContext
    }

    /** 给 [WeboxMediaProxy] 起本地服务用（只取 applicationContext，不持有 Activity）。 */
    internal fun appContext(): android.content.Context? = appCtx

    private fun lib(name: String): String? {
        val isCheerio = name.startsWith("cheerio")
        (if (isCheerio) cheerioCache else cryptoCache)?.let { return it }
        val ctx = appCtx ?: return null
        val text = runCatching {
            ctx.assets.open("webox/$name").use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull() ?: return null
        if (isCheerio) cheerioCache = text else cryptoCache = text
        return text
    }

    private val seq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, String?>()

    // ───────────────────── 对外入口 ─────────────────────

    /**
     * 调一个脚本 handler。
     *
     * @param handler list / search / detail / play / filters
     * @param request 传给脚本的 req 对象（list 需要 group 之类的参数，play 需要 link）
     * @return 脚本返回值的 JSON 文本（数组或对象），失败抛 [IllegalStateException]
     */
    fun run(script: WeboxScript, handler: String, request: JSONObject = JSONObject()): String {
        val engine = QuickJsBridge.create("webox:${script.id}")
        check(engine > 0) { "JS 引擎创建失败：${QuickJsBridge.lastError ?: "未知"}" }
        val source = when (val res = WeboxStore.readSource(script.file)) {
            is WeboxEncCodec.ReadResult.Plain -> res.source
            is WeboxEncCodec.ReadResult.Failure -> {
                QuickJsBridge.destroy(engine)
                throw IllegalStateException(res.reason)
            }
        }
        activeScript = script.id
        try {
            // 0. 等引擎就绪。
            // WebView 是懒加载的：`create()` 返回时页面往往还没 onPageFinished，
            // 而 evalRaw 内部只等 6 秒。第一次求值撞上这个窗口就会静默失败
            // （表现为「垫片没生效 → WeBox is not defined」）。
            awaitEngine(engine)

            // 0.5 按需注入第三方库。
            // 用源码里是否出现 `ctx.html` / `ctx.crypto` 判断，而不是无脑全塞：
            // cheerio 156 KB + crypto-js 72 KB，每次调用都解析一遍纯属浪费。
            if (source.contains("ctx.html")) {
                val lib = lib("cheerio.js") ?: throw IllegalStateException("内置 cheerio 读取失败")
                QuickJsBridge.evaluate(engine, lib)
            }
            if (source.contains("ctx.crypto") || source.contains("CryptoJS")) {
                val lib = lib("cryptojs.js") ?: throw IllegalStateException("内置 crypto-js 读取失败")
                QuickJsBridge.evaluate(engine, lib)
                // 该 bundle 的导出名是 __compatCryptoJS，这里统一挂到 __wbCjs 与全局 CryptoJS，
                // 兼容直接调用 CryptoJS.RC4 / CryptoJS.TripleDES 的 WeBox 1.5 直播脚本（如央视频原生 0.2.5）。
                QuickJsBridge.evaluate(
                    engine,
                    "window.__wbCjs = globalThis.__compatCryptoJS || globalThis.CryptoJS; globalThis.CryptoJS = window.__wbCjs; window.CryptoJS = window.__wbCjs; 1",
                )
            }

            // 1. 宿主垫片
            QuickJsBridge.evaluate(engine, PRELUDE)
            val global = QuickJsBridge.globalObject(engine)
            check(global >= 0) { "取不到 JS 全局对象" }
            QuickJsBridge.registerFunction(engine, global, "__wbBegin", BeginFn())
            QuickJsBridge.registerFunction(engine, global, "__wbPoll", PollFn())
            QuickJsBridge.registerFunction(engine, global, "__wbRsa", RsaFn())
            QuickJsBridge.registerFunction(engine, global, "__wbGzip", GzipFn())
            QuickJsBridge.registerFunction(engine, global, "__wbStoreSet", StoreFn(script.id))

            // 2. 脚本本体
            QuickJsBridge.evaluate(engine, source)
            val defined = QuickJsBridge.evaluate(engine, "!!window.__wbDef")
            if (defined != true) {
                throw IllegalStateException("脚本没有调用 WeBox.define（${QuickJsBridge.lastError ?: "未知"}）")
            }

            // 3. ctx 与调用
            // settings / store 都从磁盘来：一次调用一个引擎，内存里的东西活不过这次 run()。
            // 瓜子把 deviceId/token 写进 store、one一个 把会话写进去，下一次调用必须读得回来。
            val settings = WeboxStore.settingsJson(script.id)
            val state = WeboxStore.stateJson(script.id)
            QuickJsBridge.evaluate(
                engine,
                "window.__wbMake(${JSONObject.quote(settings)}, ${JSONObject.quote(state)}); 1",
            )
            val expr = "window.__wbRun(${JSONObject.quote(handler)}, ${JSONObject.quote(request.toString())})"
            return evalAwait(engine, expr) ?: "null"
        } finally {
            activeScript = null
            runCatching { QuickJsBridge.destroy(engine) }
        }
    }

    /** 只取元数据（不跑 handler），给「测试」按钮用。 */
    fun describe(script: WeboxScript): String = script.summary

    /**
     * 取脚本的 `settings.fields`（声明式设置项），给手机端配置页用。
     *
     * 为什么不在 Kotlin 里用正则解析：这些字段有 `options`、`showWhen`、`default`，
     * 手写解析器迟早和 JS 字面量对不上。这里直接跑一次脚本、把 `WeBox.define`
     * 收到的对象里的 `settings.fields` 序列化出来 —— 与脚本自己看到的完全一致。
     * 只在用户点「配置」时调用，不会拖慢列表。
     */
    fun fields(script: WeboxScript): String {
        val engine = QuickJsBridge.create("webox:fields:${script.id}")
        check(engine > 0) { "JS 引擎创建失败：${QuickJsBridge.lastError ?: "未知"}" }
        val source = when (val res = WeboxStore.readSource(script.file)) {
            is WeboxEncCodec.ReadResult.Plain -> res.source
            is WeboxEncCodec.ReadResult.Failure -> {
                QuickJsBridge.destroy(engine)
                throw IllegalStateException(res.reason)
            }
        }
        try {
            awaitEngine(engine)
            QuickJsBridge.evaluate(engine, PRELUDE)
            QuickJsBridge.evaluate(engine, source)
            val raw = QuickJsBridge.evaluate(
                engine,
                "JSON.stringify((window.__wbDef&&window.__wbDef.settings&&window.__wbDef.settings.fields)||[])",
            ) as? String
            return raw ?: "[]"
        } finally {
            runCatching { QuickJsBridge.destroy(engine) }
        }
    }

    // ───────────────────── 等待异步结果 ─────────────────────

    /**
     * 等 WebView 真正可求值。
     *
     * `evaluate("1+1")` 返回 2 才算就绪；返回 null 说明还没 onPageFinished
     * 或引擎根本起不来（后者会在超时后把 lastError 抛出去）。
     */
    private fun awaitEngine(engine: Long, timeoutMs: Long = 20_000) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (QuickJsBridge.evaluate(engine, "1+1") == 2) return
            Thread.sleep(300)
        }
        throw IllegalStateException("JS 引擎 20 秒内未就绪：${QuickJsBridge.lastError ?: "未知"}")
    }

    /**
     * 执行一个可能返回 Promise 的表达式，并等它 settle。
     *
     * 关键点：每轮 `evaluate` 都会重新进入 JS 事件循环，脚本里 `setTimeout` 的轮询
     * 才有机会跑；如果只在 Kotlin 侧 sleep 而不进 JS，Promise 永远不会 resolve。
     */
    private fun evalAwait(engine: Long, expr: String, timeout: Long = timeoutMs): String? {
        val kick = buildString {
            append("window.__wbRes={s:'p'};")
            append("(function(){var p;")
            append("try{p=(function(){return ").append(expr).append(";})();}")
            append("catch(e){window.__wbRes={s:'err',v:String((e&&e.message)||e)};return;}")
            append("Promise.resolve(p).then(")
            append("function(v){window.__wbRes={s:'ok',v:(typeof v==='string')?v:JSON.stringify(v)};},")
            append("function(e){window.__wbRes={s:'err',v:String((e&&e.message)||e)};});")
            append("})();1")
        }
        QuickJsBridge.evaluate(engine, kick)

        val end = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < end) {
            val raw = QuickJsBridge.evaluate(engine, "JSON.stringify(window.__wbRes)") as? String
            if (raw != null) {
                val o = runCatching { JSONObject(raw) }.getOrNull()
                when (o?.optString("s")) {
                    "ok" -> return o.optString("v")
                    "err" -> throw IllegalStateException(o.optString("v"))
                }
            }
            Thread.sleep(40)
        }
        throw IllegalStateException("脚本执行超时（${timeout}ms）")
    }

    // ───────────────────── HTTP 桥 ─────────────────────

    private class BeginFn : com.whl.quickjs.wrapper.JSFunction(null) {
        override fun call(vararg args: Any?): Any? {
            val payload = args.getOrNull(0) as? String ?: return -1
            return begin(payload)
        }
    }

    private class PollFn : com.whl.quickjs.wrapper.JSFunction(null) {
        override fun call(vararg args: Any?): Any? {
            val id = (args.getOrNull(0) as? Number)?.toInt() ?: return ""
            val r = pending.remove(id) ?: return ""
            return r
        }
    }

    /**
     * 原生 RSA（`ctx.crypto.rsaEncrypt` / `rsaDecrypt`）。
     *
     * WeBox 自己就是走原生 `RSA/ECB/PKCS1Padding`（反编译里能看到
     * `KeyFactory.getInstance("RSA")` + `PKCS8EncodedKeySpec`（私钥）/
     * `X509EncodedKeySpec`（公钥）），并没有在 JS 里实现 bigint。
     * 所以这里也照同样语义实现：key 去掉 PEM 头尾与空白 → Base64 解 → 加/解密 →
     * 公钥加密输出 Base64，私钥解密把 Base64 解回 UTF-8 文本。
     *
     * 之前抛「需要 bigint 库」是错的判断 —— 根本不需要 JS 库。
     */
    private class RsaFn : com.whl.quickjs.wrapper.JSFunction(null) {
        override fun call(vararg args: Any?): Any? {
            val raw = args.getOrNull(0) as? String
                ?: return JSONObject().put("ok", false).put("e", "RSA 参数无效").toString()
            return runCatching {
                val o = JSONObject(raw)
                val text = o.optString("t")
                val key = o.optString("k")
                val decrypt = o.optBoolean("d", false)
                // 与 WeBox 同一条正则：去掉 -----BEGIN …----- 这类头尾与所有空白
                val der = android.util.Base64.decode(
                    key.replace(Regex("-----[^-]+-----|\\s"), ""),
                    android.util.Base64.DEFAULT,
                )
                val kf = java.security.KeyFactory.getInstance("RSA")
                val k = if (decrypt) {
                    kf.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(der))
                } else {
                    kf.generatePublic(java.security.spec.X509EncodedKeySpec(der))
                }
                val cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
                cipher.init(
                    if (decrypt) javax.crypto.Cipher.DECRYPT_MODE else javax.crypto.Cipher.ENCRYPT_MODE,
                    k,
                )
                val out = if (decrypt) {
                    String(
                        cipher.doFinal(android.util.Base64.decode(text, android.util.Base64.DEFAULT)),
                        Charsets.UTF_8,
                    )
                } else {
                    android.util.Base64.encodeToString(
                        cipher.doFinal(text.toByteArray(Charsets.UTF_8)),
                        android.util.Base64.NO_WRAP,
                    )
                }
                JSONObject().put("ok", true).put("v", out).toString()
            }.getOrElse {
                JSONObject().put("ok", false).put("e", "RSA 失败：${it.message ?: it.javaClass.simpleName}")
                    .toString()
            }
        }
    }

    /** 原生 GZIP 压缩（`ctx.crypto.gzip`），供 WeBox 1.5 二进制协议脚本（如央视频 QMF 封包）调用。 */
    private class GzipFn : com.whl.quickjs.wrapper.JSFunction(null) {
        override fun call(vararg args: Any?): Any? {
            val raw = args.getOrNull(0) as? String
                ?: return JSONObject().put("ok", false).put("e", "GZIP 参数无效").toString()
            return runCatching {
                val o = JSONObject(raw)
                val data = o.optString("d")
                val inEnc = o.optString("ie", "utf8").lowercase()
                val outEnc = o.optString("oe", "base64").lowercase()
                val inputBytes = when (inEnc) {
                    "base64" -> android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                    "hex" -> ByteArray(data.length / 2) { i ->
                        data.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                    }
                    else -> data.toByteArray(Charsets.UTF_8)
                }
                val baos = java.io.ByteArrayOutputStream()
                java.util.zip.GZIPOutputStream(baos).use { it.write(inputBytes) }
                val compressed = baos.toByteArray()
                val encoded = when (outEnc) {
                    "hex" -> compressed.joinToString("") { "%02x".format(it) }
                    else -> android.util.Base64.encodeToString(compressed, android.util.Base64.NO_WRAP)
                }
                JSONObject().put("ok", true).put("v", encoded).toString()
            }.getOrElse {
                JSONObject().put("ok", false).put("e", "GZIP 失败：${it.message ?: it.javaClass.simpleName}")
                    .toString()
            }
        }
    }

    /** `ctx.store.set/remove` 落盘。一次调用一个引擎，不落盘下次就读不到。 */
    private class StoreFn(private val scriptId: String) : com.whl.quickjs.wrapper.JSFunction(null) {
        override fun call(vararg args: Any?): Any? {
            val key = args.getOrNull(0) as? String ?: return 0
            val value = args.getOrNull(1) as? String
            runCatching { WeboxStore.stateSet(scriptId, key, value) }
            return 1
        }
    }

    /** 发起异步请求，立刻返回 id；结果放 [pending] 等 JS 来取。 */
    private fun begin(payloadJson: String): Int {
        val id = seq.getAndIncrement()
        runCatching {
            val p = JSONObject(payloadJson)
            val method = p.optString("m", "GET").uppercase()
            val url = p.optString("u")
            // 肉視頻等源用 responseType:"base64" 取二进制媒体（HLS 分片/伪装 PNG）。
            // 一律按 UTF-8 读成字符串会把 0x80 以上的字节替换掉，脚本 atob(res.data)
            // 只能得到一堆乱码，表现为「媒体接口返回的二进制数据无效」。
            val responseType = p.optString("rt", "")
            val headers = p.optJSONObject("h")
            val bodyB64 = if (p.has("b64")) p.optString("b64") else null
            val bodyText = if (p.has("b")) p.optString("b") else p.optJSONObject("j")?.toString()
            val builder = Request.Builder().url(url).header("User-Agent", UA)
            var explicitContentType: String? = null
            headers?.keys()?.forEach { k ->
                headers.optString(k)?.let { v ->
                    builder.header(k, v)
                    if (k.equals("Content-Type", ignoreCase = true)) explicitContentType = v
                }
            }
            val req = when (method) {
                "POST" -> {
                    val reqBody = if (bodyB64 != null) {
                        val rawBytes = android.util.Base64.decode(bodyB64, android.util.Base64.DEFAULT)
                        val mt = (explicitContentType ?: "application/octet-stream").toMediaTypeOrNull()
                        rawBytes.toRequestBody(mt)
                    } else {
                        (bodyText ?: "").toRequestBody(explicitContentType?.toMediaTypeOrNull())
                    }
                    builder.post(reqBody).build()
                }
                else -> builder.get().build()
            }
            client().newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(c: okhttp3.Call, e: java.io.IOException) {
                    // 脚本会把任何异常统一转成语焉不详的 NETWORK，必须在这里留下
                    // 「哪个 URL、什么异常」，否则排查只能靠猜。
                    Log.w(TAG, "$method $url 失败：${e.javaClass.simpleName} ${e.message}")
                    pending[id] = JSONObject().put("e", e.message ?: "网络错误").toString()
                }

                override fun onResponse(c: okhttp3.Call, resp: okhttp3.Response) {
                    resp.use { r ->
                        val text = if (responseType.equals("base64", ignoreCase = true)) {
                            val raw = runCatching { r.body?.bytes() }.getOrNull() ?: ByteArray(0)
                            android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)
                        } else {
                            runCatching { r.body?.string().orEmpty() }.getOrDefault("")
                        }
                        if (r.code >= 400) Log.w(TAG, "$method $url → HTTP ${r.code}")
                        val h = JSONObject()
                        r.headers.forEach { (k, v) -> h.put(k, v) }
                        pending[id] = JSONObject()
                            .put("s", r.code)
                            .put("u", r.request.url.toString())
                            .put("h", h)
                            .put("b", text)
                            .toString()
                    }
                }
            })
        }.onFailure {
            pending[id] = JSONObject().put("e", it.message ?: "请求构造失败").toString()
        }
        return id
    }

    // ───────────────────── JS 垫片 ─────────────────────

    /**
     * 宿主垫片：定义 `WeBox.define` 与 `ctx`。
     *
     * 注意 `ctx.html` / `ctx.crypto` 是**明确抛错**而不是返回空对象：
     * 脚本调用它们时应该让用户看到「这个脚本需要的能力当前没有」，
     * 而不是安静地返回空列表让人以为「这个源没内容」。
     */
    private val PRELUDE = """
(function(){
  if (window.WeBox) return;
  window.__wbDef = null;
  window.WeBox = { define: function(m){ window.__wbDef = m; } };

  function originOf(u){ try { var m = /^([a-z]+:\/\/[^\/]+)/i.exec(String(u)); return m ? m[1] : ''; } catch(e) { return ''; } }
  function resolveUrl(rel, base){ try { return new URL(String(rel), base || 'https://localhost/').toString(); } catch(e) { return String(rel); } }

  // `ctx.http.post(url, { json: {...} })` 的 body 是 JSON 文本，但宿主此前没给
  // Content-Type：黄果短剧的 /api/public/request 直接回 415 Unsupported Media Type，
  // 脚本再把它转成语焉不详的 NETWORK。脚本没显式指定时才补，避免覆盖
  // 其它源刻意用 text/plain 发裸 JSON 的情况。
  function withJsonContentType(headers){
    var h = headers || {};
    for (var k in h) {
      if (Object.prototype.hasOwnProperty.call(h, k) && String(k).toLowerCase() === 'content-type') return h;
    }
    return Object.assign({ 'Content-Type': 'application/json' }, h);
  }

  function withQuery(u, q){
    if (!q || typeof q !== 'object') return u;
    var parts = [], k, v;
    for (k in q) {
      if (!Object.prototype.hasOwnProperty.call(q, k)) continue;
      v = q[k];
      if (v === undefined || v === null) continue;
      parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(v));
    }
    if (!parts.length) return u;
    return u + (u.indexOf('?') >= 0 ? '&' : '?') + parts.join('&');
  }

  function request(method, url, body, opt){
    return new Promise(function(resolve, reject){
      var address = withQuery(String(url), opt && opt.query);
      var payload = { m: method, u: address, h: (opt && opt.headers) || {}, t: (opt && opt.timeoutMs) || 18000,
        rt: (opt && opt.responseType) || '' };
      if (opt && typeof opt.__b64 === 'string') payload.b64 = opt.__b64;
      else if (typeof body === 'string') payload.b = body;
      else if (body && typeof body === 'object') payload.j = body;
      var id = __wbBegin(JSON.stringify(payload));
      if (id < 0) { reject(new Error('宿主拒绝了请求')); return; }
      function tick(){
        var raw = __wbPoll(id);
        if (!raw) { setTimeout(tick, 40); return; }
        var o;
        try { o = JSON.parse(raw); } catch(e) { reject(new Error('宿主返回异常')); return; }
        if (o.e) { reject(new Error(o.e)); return; }
        resolve({
          status: o.s, url: o.u, headers: o.h || {},
          // `data` 是 WeBox 脚本里最常用的字段（实测 29 处），`text` / `body` 是别名。
          // 少给 data 会让 `ctx.html.load(res.data)` 拿到 undefined，
          // 解析出空文档，脚本再抛自己的 INVALID_RESPONSE —— 排查时极难看出是宿主的坑。
          data: o.b, text: o.b, body: o.b,
          responseText: o.b,
          json: function(){ return JSON.parse(o.b); }
        });
      }
      tick();
    });
  }

  function waParse(str, enc){
    var C = window.__wbCjs;
    if (!enc || enc === 'utf8') return C.enc.Utf8.parse(String(str == null ? '' : str));
    if (enc === 'hex') return C.enc.Hex.parse(String(str));
    if (enc === 'base64') return C.enc.Base64.parse(String(str));
    if (enc === 'latin1' || enc === 'binary') return C.enc.Latin1.parse(String(str));
    return C.enc.Utf8.parse(String(str == null ? '' : str));
  }
  function waString(wa, enc){
    var C = window.__wbCjs;
    if (!enc || enc === 'utf8') return wa.toString(C.enc.Utf8);
    if (enc === 'hex') return wa.toString(C.enc.Hex);
    if (enc === 'base64') return wa.toString(C.enc.Base64);
    if (enc === 'latin1' || enc === 'binary') return wa.toString(C.enc.Latin1);
    return wa.toString(C.enc.Utf8);
  }
  function aesCfg(opt){
    var C = window.__wbCjs;
    opt = opt || {};
    var cfg = {};
    if (opt.mode && C.mode[String(opt.mode).toUpperCase()]) cfg.mode = C.mode[String(opt.mode).toUpperCase()];
    if (opt.padding && C.pad[opt.padding]) cfg.pad = C.pad[opt.padding];
    if (opt.iv) cfg.iv = waParse(opt.iv, opt.ivEncoding || opt.keyEncoding || 'utf8');
    return cfg;
  }
  function need(lib){
    if (lib === 'cheerio' && !window.cheerio) throw new Error('cheerio 未加载：该脚本需要 ctx.html');
    if (lib === 'crypto' && !window.__wbCjs) throw new Error('crypto-js 未加载：该脚本需要 ctx.crypto');
  }

  // WeBox 的 settings 不是把用户填的原样丢给脚本：它以 manifest 的 fields 为准，
  // 补默认值、按 showWhen 决定某个字段「在不在」。脚本里到处是
  //   const s = ctx.settings || {}; s.mode || 'blog'
  // 少了默认值，有的脚本会直接读到 undefined 然后抛自己的错。
  function typedSettings(fields, supplied){
    var out = {}, byKey = {}, i, k;
    fields = fields || [];
    for (i = 0; i < fields.length; i++) byKey[fields[i].key] = fields[i];
    var put = function(f){
      if (Object.prototype.hasOwnProperty.call(out, f.key)) return;
      if (f.showWhen) {
        var p = byKey[f.showWhen.key];
        if (p) put(p);
        var cond = f.showWhen.oneOf ? f.showWhen.oneOf : [f.showWhen.equals];
        if (!Object.prototype.hasOwnProperty.call(out, f.showWhen.key)) return;
        if (cond.indexOf(out[f.showWhen.key]) < 0) return;
      }
      var v = (supplied && Object.prototype.hasOwnProperty.call(supplied, f.key)) ? supplied[f.key] : f['default'];
      if (v === undefined || v === null) return;
      if (f.type === 'number' && typeof v === 'string' && v !== '') v = Number(v);
      if (f.type === 'boolean') { if (v === 'true') v = true; else if (v === 'false') v = false; }
      out[f.key] = v;
    };
    for (i = 0; i < fields.length; i++) put(fields[i]);
    return out;
  }

  // RSA 走原生桥：KeyFactory + RSA/ECB/PKCS1Padding，与 WeBox 的实现同一条路径。
  // 公钥/私钥都接受带 PEM 头尾或纯 Base64；加密结果 Base64，解密入参也是 Base64。
  function rsaCall(text, key, decrypt){
    var raw;
    try { raw = __wbRsa(JSON.stringify({ t: String(text == null ? '' : text), k: String(key == null ? '' : key), d: !!decrypt })); }
    catch(e) { throw new Error('RSA 调用失败：' + ((e && e.message) || e)); }
    var r;
    try { r = JSON.parse(String(raw)); } catch(e) { throw new Error('RSA 返回异常'); }
    if (!r || !r.ok) throw new Error((r && r.e) || 'RSA 失败');
    return r.v;
  }

  function gzipCall(data, opt){
    opt = opt || {};
    var raw;
    try { raw = __wbGzip(JSON.stringify({ d: String(data == null ? '' : data), ie: opt.inputEncoding || 'utf8', oe: opt.outputEncoding || 'base64' })); }
    catch(e) { throw new Error('GZIP 调用失败：' + ((e && e.message) || e)); }
    var r;
    try { r = JSON.parse(String(raw)); } catch(e) { throw new Error('GZIP 返回异常'); }
    if (!r || !r.ok) throw new Error((r && r.e) || 'GZIP 失败');
    return r.v;
  }

  function b64Bytes(s){
    try {
      var bin = atob(s), a = new Uint8Array(bin.length), i;
      for (i = 0; i < bin.length; i++) a[i] = bin.charCodeAt(i);
      return a;
    } catch(e) { return new Uint8Array(0); }
  }

  // WeBox 把二进制以「句柄」交给脚本（实际是 base64 文本或字节数组），
  // ctx.binary.* 全在这个句柄上做裁剪/拼接，避免大块媒体在 JS 里来回拷贝。
  // 肉視頻的 mediaProcessor 会用到 read/slice/concat/write；只给 size 会在
  // 媒体处理分支直接抛 undefined is not a function。
  function asBytes(v){
    if (v == null) return new Uint8Array(0);
    if (v instanceof Uint8Array) return v;
    if (typeof ArrayBuffer !== 'undefined' && v instanceof ArrayBuffer) return new Uint8Array(v);
    if (typeof v === 'string') {
      var bin = null;
      try { bin = atob(v); } catch(e) {}
      if (bin !== null) {
        var out = new Uint8Array(bin.length);
        for (var j = 0; j < bin.length; j++) out[j] = bin.charCodeAt(j);
        return out;
      }
      var raw = new Uint8Array(v.length);
      for (var k = 0; k < v.length; k++) raw[k] = v.charCodeAt(k) & 255;
      return raw;
    }
    if (typeof v.length === 'number') {
      var a = new Uint8Array(v.length);
      for (var i = 0; i < v.length; i++) a[i] = Number(v[i]) & 255;
      return a;
    }
    return new Uint8Array(0);
  }
  function concatBytes(parts){
    var total = 0, bufs = [], n;
    for (n = 0; n < (parts || []).length; n++) { bufs[n] = asBytes(parts[n]); total += bufs[n].length; }
    var out = new Uint8Array(total), at = 0;
    for (n = 0; n < bufs.length; n++) { out.set(bufs[n], at); at += bufs[n].length; }
    return out;
  }

  function makeCtx(settings, state){
    var def = window.__wbDef || {};
    var typed = typedSettings(def.settings && def.settings.fields, settings || {});
    var ctx = {
      settings: typed,
      // 脚本不读 capabilities（实测 0 处），但 WeBox 有；某些新脚本会据此决定走哪条分支，
      // 给一份真实的能力表，避免它们退回「不支持」的降级路径。
      capabilities: {
        html: true, crypto: true, memoryHls: false, mediaProcessor: false, livePlaylist: true,
        binary: true, compute: true, dom: false, audio: true,
        episodeMetadata: true, imageDecoder: false
      },
      log: function(level, msg){ try { console.log('[' + level + '] ' + msg); } catch(e) {} },
      cache: {
        generation: 1,
        // 脚本里两种用法都有：`ctx.cache.seconds(180) * 1000`（当函数）和
        // `ctx.cache.seconds === "function"`（存在性判断）。所以它必须是函数，
        // 返回传入的秒数；不给参数就返回 0。
        seconds: function(n){ return (typeof n === 'number' && n > 0) ? n : 0; }
      },
      signal: {
        aborted: false,
        throwIfAborted: function(){ if (ctx.signal.aborted) throw new Error('aborted'); }
      },
      url: { origin: originOf, resolve: resolveUrl },
      // 契约是 ctx.fail(code, message) 两参数：
      //   ctx.fail("INVALID_RESPONSE", "详情页缺少有效视频数据，可能已下架或返回验证页面")
      // 第一版只取第一个参数，于是所有失败都只剩一个裸错误码，
      // 排查时完全看不出是「站点改版」还是「网络没通」。两个参数都带上。
      fail: function(code, msg){
        throw new Error(msg ? (String(code) + '：' + String(msg)) : String(code || '脚本失败'));
      },
      store: {
        _m: state || {},
        get: function(k){ return Object.prototype.hasOwnProperty.call(this._m, k) ? this._m[k] : undefined; },
        set: function(k, v){
          this._m[k] = v;
          // 必须落盘：本宿主每次调用都新建引擎，detail 里存的会话 play 时要能读到。
          try { __wbStoreSet(String(k), JSON.stringify(v === undefined ? null : v)); } catch(e) {}
        },
        remove: function(k){
          delete this._m[k];
          try { __wbStoreSet(String(k), ''); } catch(e) {}
        }
      },
      binary: {
        size: function(v){ return asBytes(v).length; },
        read: function(v, off, len){ var b = asBytes(v), s = Math.max(0, off | 0); return b.subarray(s, s + Math.max(0, len | 0)); },
        slice: function(v, off, len){ var b = asBytes(v), s = Math.max(0, off | 0); return b.slice(s, len == null ? b.length : s + Math.max(0, len | 0)); },
        concat: function(parts){ return concatBytes(parts); },
        write: function(v, off, data){ var b = asBytes(v).slice(), d = asBytes(data); b.set(d.subarray(0, Math.min(d.length, b.length - (off | 0))), off | 0); return b; },
        fromUtf8: function(s){ return asBytes(unescape(encodeURIComponent(String(s == null ? '' : s)))); },
        toUtf8: function(v){ try { return decodeURIComponent(escape(String.fromCharCode.apply(null, asBytes(v)))); } catch(e) { return ''; } },
        toBase64: function(v){ var b = asBytes(v), s = ''; for (var i = 0; i < b.length; i++) s += String.fromCharCode(b[i]); return btoa(s); },
        fromBase64: function(s){ return b64Bytes(String(s)); }
      },
      // WeBox 的 compute 是「把一段代码 + 输入 + 二进制丢进独立沙箱跑」。
      // 实测 4k影视 用它跑 wasm（`WebAssembly.instantiate(binaries.module, imports)`），
      // 代码本身是脚本里 `fn.toString()` 出来的纯 JS —— 同引擎执行即可，不需要额外进程。
      // binaries 的值是 base64，WeBox 在交给沙箱前解成字节，这里照做。
      compute: {
        run: function(o){
          o = o || {};
          var src = o.binaries || {}, bins = {};
          for (var k in src) {
            if (Object.prototype.hasOwnProperty.call(src, k)) bins[k] = b64Bytes(String(src[k]));
          }
          var fn;
          try { fn = (0, eval)('(' + String(o.code) + ')'); }
          catch(e) { throw new Error('计算代码无法解析：' + ((e && e.message) || e)); }
          if (typeof fn !== 'function') throw new Error('计算代码不是函数');
          return Promise.resolve(fn(o.input || {}, bins));
        }
      },
      http: {
        get: function(url, opt){ return request('GET', url, null, opt || {}); },
        post: function(url, body, opt){
          // 两种调用写法都见过：
          //   ctx.http.post(url, 'raw text', { headers })
          //   ctx.http.post(url, { text, headers, content_type, timeoutMs })   ← 瓜子
          // 后者把「请求体 + 选项」塞在同一个对象里，直接当 JSON 发出去就错了。
          var o = Object.assign({}, opt || {});
          var data = null;
          if (typeof body === 'string') {
            data = body;
          } else if (body && typeof body === 'object') {
            if (typeof body.bytes === 'string') {
              o = Object.assign({}, body, o);
              o.__b64 = body.bytes;
              data = null;
            } else if (body.bytes instanceof Uint8Array) {
              o = Object.assign({}, body, o);
              var s = '';
              for (var bi = 0; bi < body.bytes.length; bi++) s += String.fromCharCode(body.bytes[bi]);
              o.__b64 = btoa(s);
              data = null;
            } else if (typeof body.text === 'string') {
              data = body.text;
              o = Object.assign({}, body, o);
            } else if (body.json !== undefined) {
              data = JSON.stringify(body.json);
              o = Object.assign({}, body, o);
              o.headers = withJsonContentType(o.headers);
            } else {
              data = JSON.stringify(body);
              o.headers = withJsonContentType(o.headers);
            }
            if (body.content_type) {
              o.headers = Object.assign({}, o.headers || {}, { 'Content-Type': body.content_type });
            }
          }
          return request('POST', url, data, o);
        }
      },
      html: {
        load: function(text, opt){
          need('cheerio');
          return window.cheerio.load(String(text == null ? '' : text), opt || {});
        },
        parse: function(text, opt){ return this.load(text, opt); }
      },
      crypto: {
        md5: function(s){ need('crypto'); return waString(window.__wbCjs.MD5(String(s)), 'hex'); },
        hash: function(alg, s, opt){
          return this.md(alg, s, opt);
        },
        gzip: function(data, opt){
          return gzipCall(data, opt);
        },
        md: function(alg, s, opt){
          need('crypto');
          var C = window.__wbCjs;
          opt = opt || {};
          var name = String(alg || 'MD5').toUpperCase().replace(/-/g, '');
          var fn = C[name];
          if (typeof fn !== 'function') throw new Error('不支持的摘要算法：' + alg);
          return waString(fn(waParse(s, opt.inputEncoding || 'utf8')), opt.outputEncoding || 'hex');
        },
        hmac: function(alg, data, key, opt){
          need('crypto');
          var C = window.__wbCjs;
          opt = opt || {};
          var name = 'Hmac' + String(alg || 'SHA256').toUpperCase().replace(/-/g, '');
          var fn = C[name];
          if (typeof fn !== 'function') throw new Error('不支持的 HMAC 算法：' + alg);
          return waString(
            fn(waParse(data, opt.inputEncoding || 'utf8'), waParse(key, opt.keyEncoding || 'utf8')),
            opt.outputEncoding || 'hex'
          );
        },
        base64Encode: function(s){ need('crypto'); return waString(window.__wbCjs.enc.Utf8.parse(String(s == null ? '' : s)), 'base64'); },
        base64Decode: function(s){ need('crypto'); return waString(window.__wbCjs.enc.Base64.parse(String(s)), 'utf8'); },
        aesEncrypt: function(s, key, iv, opt){
          need('crypto');
          var C = window.__wbCjs;
          opt = Object.assign({}, opt || {});
          if (iv) opt.iv = iv;
          var cfg = aesCfg(opt);
          var out = C.AES.encrypt(waParse(s, opt.inputEncoding || 'utf8'), waParse(key, opt.keyEncoding || 'utf8'), cfg);
          return waString(out.ciphertext, opt.outputEncoding || 'base64');
        },
        aesDecrypt: function(s, key, iv, opt){
          need('crypto');
          var C = window.__wbCjs;
          opt = Object.assign({}, opt || {});
          if (iv) opt.iv = iv;
          var cfg = aesCfg(opt);
          var data = waParse(s, opt.inputEncoding || 'base64');
          var out = C.AES.decrypt({ ciphertext: data }, waParse(key, opt.keyEncoding || 'utf8'), cfg);
          return waString(out, opt.outputEncoding || 'utf8');
        },
        rsaEncrypt: function(t, k){ return rsaCall(t, k, false); },
        rsaDecrypt: function(t, k){ return rsaCall(t, k, true); }
      }
    };
    return ctx;
  }

  window.__wbMake = function(settingsJson, stateJson){
    var s = {}, st = {};
    try { s = JSON.parse(settingsJson || '{}'); } catch(e) { s = {}; }
    try { st = JSON.parse(stateJson || '{}'); } catch(e) { st = {}; }
    window.__wbCtx = makeCtx(s, st);
    return 1;
  };

  window.__wbRun = function(handler, reqJson){
    var def = window.__wbDef;
    if (!def) throw new Error('脚本没有调用 WeBox.define');
    var fn = def[handler];
    if (typeof fn !== 'function') throw new Error('脚本未实现 ' + handler);
    var req = {};
    try { req = JSON.parse(reqJson || '{}'); } catch(e) { req = {}; }
    return fn(window.__wbCtx, req);
  };
})();
"""
}
