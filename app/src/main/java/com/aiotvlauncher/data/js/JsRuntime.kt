package com.aiotvlauncher.data.js

import android.annotation.SuppressLint
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.util.Base64
import com.aiotvlauncher.data.parse.LocalProxy
import com.aiotvlauncher.data.spider.SpiderRuntime
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.runtime.SpiderHostApi
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeBindings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * WebView 里跑 JS 的通用运行时。
 *
 * ## 5.7.9 起的使用范围（重要）
 *
 * 影视**站点源**的 JS 运行时已经移除：`JsHub` / `JsProvider` 连同 `ProviderHub.jsUrl`
 * 一并删除，订阅里 `api` 指向 `.js` 的站点现在只显示「本版本不支持 JS 源」。
 * 原因见 [com.aiotvlauncher.data.tvbox.SiteRuntimeKind]：WebView 在 2GB 电视盒子上
 * 常驻 80~150MB，而这类站点在实测订阅里只有 27/171，且语法子集覆盖不全，
 * 崩溃率与内存代价都不成比例。
 *
 * 现在这里只剩**小说/漫画阅读源**在用（`lnInstall` / `lnCall`，见 LnReaderSource）。
 * `load()` / `call()` 是 CatVod 契约的遗留入口，保留是因为阅读源的脚本外层
 * 仍复用同一套回调桥与垫片；它们已无影视侧调用方。
 *
 * ## 实现要点
 *
 * 不引入额外 JS 引擎依赖：Android 自带 WebView 就是完整的 V8，且模拟器/电视盒子上都有。
 *
 * 关键点：
 *  - 每个脚本用 `new Function` 装进独立闭包，导出到 window.__env[key]，
 *    多个脚本不会因为同名全局函数互相覆盖。
 *  - 调用走「回调桥」而不是 evaluateJavascript 的返回值：JS 里同步/异步（Promise）
 *    都能用，结果由 __nexttv.onResult(callId, ...) 回传，Kotlin 侧用 Deferred 等。
 *  - WebView 只能在主线程创建/调用，JsRuntime 把这部分封在 Dispatchers.Main 里，
 *    协程侧仍然是同步风格的 suspend 调用。
 *  - 垫片：__nexttv.req / reqStatus / proxy / resolve / get / set / log，
 *    以及 __ext（站点 ext）；对应 spider 的私有扩展点。
 */
object JsRuntime {

    private const val TAG = "JsRuntime"

    private val BOOTSTRAP = """
<html><body><script>
window.__env = {};
window.__install = function(payload) {
  var p = JSON.parse(payload);
  var names = ['homeContent','categoryContent','searchContent','detailContent','playerContent','init'];
  var body = p.code + "\n;return {" + names.map(function(n){
      return n + ": (typeof " + n + " !== 'undefined' && typeof " + n + " === 'function') ? " + n + " : null";
  }).join(',') + "};";
  var make = new Function('__nexttv', '__ext', body);
  var fn = make(__nexttv, p.ext);
  window.__env[p.key] = { fn: fn, ext: p.ext };
  return names.filter(function(n){ return !!fn[n]; }).join(',');
};
window.__call = function(key, name, argsJson, callId) {
  try {
    var env = window.__env[key];
    if (!env) throw new Error('script not loaded: ' + key);
    var fn = env.fn[name];
    if (typeof fn !== 'function') throw new Error('no function: ' + name);
    var args = JSON.parse(argsJson);
    Promise.resolve().then(function(){ return fn.apply(null, args); })
      .then(function(v){ __nexttv.onResult(callId, JSON.stringify({ok:true, value:v})); })
      .catch(function(e){ __nexttv.onResult(callId, JSON.stringify({ok:false, error:String(e)})); });
  } catch (e) {
    __nexttv.onResult(callId, JSON.stringify({ok:false, error:String(e)}));
  }
};
${SpiderHostApi.jsPrelude("__nexttv")}
</script></body></html>
"""

    var status by mutableStateOf("未加载")
    var error by mutableStateOf<String?>(null)
    var loadedScripts by mutableStateOf<List<String>>(emptyList())
        private set

    @Volatile private var app: Context? = null
    @Volatile private var web: WebView? = null
    @Volatile private var ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val seq = AtomicInteger(0)
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun init(context: Context) {
        if (app == null) app = context.applicationContext
    }

    /** 释放隐藏 WebView（低内存重压时归还 80~150MB 原生内存，下次用到自动重建）。 */
    fun destroy() {
        val old = web ?: return
        web = null
        ready = CompletableDeferred()
        loadedScripts = emptyList()
        status = "未加载"
        pending.values.forEach { it.cancel() }
        pending.clear()
        ioScope.launch(Dispatchers.Main) {
            runCatching { old.destroy() }
        }
    }

    /** 主线程起一个隐藏 WebView，等引导脚本就绪。 */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun ensure(): Result<Unit> = withContext(Dispatchers.Main) {
        if (web != null && ready.isCompleted) return@withContext Result.success(Unit)
        runCatching {
            val ctx = app ?: error("JS 运行时未初始化")
            WebViewGuard.blockReason(ctx)?.let { error(it) }
            // 让出当前触摸反馈帧，避免首次点歌瞬间同步创建 WebView 造成触摸掉帧假死
            kotlinx.coroutines.delay(32)
            val currentReady = CompletableDeferred<Boolean>().also { ready = it }
            val w = WebView(ctx).apply {
                // 隐藏的无头 JS 沙箱不参与上屏显示：使用软件层避免在平板/高分设备上额外占用 Vulkan 渲染管线
                setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                addJavascriptInterface(
                    Bridge(
                        deliver = { id, value -> pending.remove(id)?.complete(value) },
                        evalJs = { script ->
                            ioScope.launch(Dispatchers.Main) {
                                web?.evaluateJavascript(script, null)
                            }
                        },
                    ),
                    "__nexttv",
                )
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!currentReady.isCompleted) currentReady.complete(true)
                    }
                }
            }
            web = w
            w.loadDataWithBaseURL("http://localhost/", BOOTSTRAP, "text/html", "utf-8", null)
            withTimeout(6000) { currentReady.await() }
            Log.i(TAG, "WebView JS 引擎就绪")
            Unit
        }.recoverCatching {
            // 某些精简系统没有 WebView：如实报错，不让整个 App 挂掉
            error = "WebView 不可用：${it.message}"
            status = "引擎不可用"
            throw it
        }
    }

    /** 下载脚本并装进独立命名空间，返回该脚本实现了哪些 CatVod 方法。 */
    suspend fun load(key: String, url: String, ext: String = ""): Result<String> = runCatching {
        ensure().getOrThrow()
        val code = Http.getText(url, timeoutMs = 12_000)
        if (code.length < 20) error("脚本内容为空或过短")
        val payload = JSONObject().put("key", key).put("code", code).put("ext", ext).toString()
        val result = evaluate("window.__install(${jsLiteral(payload)})")
        val methods = result?.trim('"')?.removeSurrounding("\"").orEmpty()
        if (methods.endsWith("ERROR")) error("脚本注入失败")
        loadedScripts = (loadedScripts + key).distinct()
        status = "已加载 ${loadedScripts.size} 个 JS 脚本"
        Log.i(TAG, "$key 实现方法：$methods")
        methods
    }.onFailure {
        error = it.message ?: "脚本加载失败"
        status = "脚本加载失败"
    }

    /**
     * 调用脚本方法，兼容多种参数形态（和 SpiderLoader.call 一样的 duck typing）。
     * 返回的是脚本给出的 JSON 字符串；某个方法不存在就试下一组参数，全都不行返回 null。
     */
    suspend fun call(key: String, name: String, argSets: List<Array<Any?>>): String? {
        if (web == null) return null
        for (args in argSets) {
            val argsJson = JSONArray().apply { args.forEach { put(it ?: JSONObject.NULL) } }.toString()
            val callId = "c" + seq.incrementAndGet()
            val deferred = CompletableDeferred<String>()
            pending[callId] = deferred
            val js = "window.__call(${jsLiteral(key)}, ${jsLiteral(name)}, ${jsLiteral(argsJson)}, ${jsLiteral(callId)})"
            val sent = runCatching { evaluate(js) }.isSuccess
            if (!sent) {
                pending.remove(callId)
                continue
            }
            val raw = runCatching {
                withTimeout(12_000) { deferred.await() }
            }.getOrNull()
            pending.remove(callId)
            if (raw.isNullOrBlank()) continue
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (!o.optBoolean("ok", false)) {
                Log.d(TAG, "$key.$name 调用失败：${o.optString("error")}")
                continue
            }
            val value = o.opt("value")
            return when (value) {
                null, JSONObject.NULL -> null
                is String -> value
                else -> value.toString()
            }
        }
        return null
    }

    private suspend fun evaluate(js: String): String? = withContext(Dispatchers.Main) {
        val w = web ?: return@withContext null
        suspendCancellableCoroutine { cont ->
            w.evaluateJavascript(js) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }
    }

    // ───────────────────────── LNReader 插件（同为 WebView，共用页面） ─────────────────────────

    /** LNReader 垫片是否已注入。和 [ready] 分开：垫片是按需加载的，不是每次启动都要。 */
    @Volatile private var lnLoaded = false

    private suspend fun lnEnsure(): Result<Unit> = runCatching {
        ensure().getOrThrow()
        if (lnLoaded) return@runCatching Unit
        val ctx = app ?: error("JS 运行时未初始化")
        val code = withContext(Dispatchers.IO) {
            ctx.assets.open("ln_prelude.js").bufferedReader().use { it.readText() }
        }
        val r = evaluate(code)
        if (r == null) error("LNReader 运行时注入失败")
        lnLoaded = true
        Log.i(TAG, "LNReader 运行时就绪（cheerio 垫片 + require）")
    }

    /**
     * 装入一个 LNReader 插件（CommonJS 文本）。
     *
     * 返回值是插件自报的信息：`{name, site, version, methods}` —— 用来自检
     * "这个插件到底实现了哪些方法"，而不是装完就默认它能用。
     */
    suspend fun lnInstall(key: String, code: String): Result<JSONObject> = runCatching {
        lnEnsure().getOrThrow()
        val raw = evaluate("window.__lnInstall(${jsLiteral(key)}, ${jsLiteral(code)})")
            ?: error("插件注入无返回")
        val text = unquote(raw)
        JSONObject(text)
    }.onFailure { Log.w(TAG, "LNReader 插件装载失败 $key：${it.message}") }

    /** 调插件方法。参数/返回值都是 JSON 文本，插件返回的对象会原样序列化回来。 */
    suspend fun lnCall(
        key: String,
        method: String,
        argsJson: String = "[]",
        timeoutMs: Long = 30_000,
    ): Result<String> = runCatching {
        lnEnsure().getOrThrow()
        val callId = "ln" + seq.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pending[callId] = deferred
        val js = "window.__lnCall(${jsLiteral(key)}, ${jsLiteral(method)}, ${jsLiteral(argsJson)}, ${jsLiteral(callId)})"
        val sent = runCatching { evaluate(js) }.isSuccess
        if (!sent) {
            pending.remove(callId)
            error("调用未能下发")
        }
        val raw = runCatching { withTimeout(timeoutMs) { deferred.await() } }
            .getOrElse {
                pending.remove(callId)
                error(if (it is TimeoutCancellationException) "插件响应超时（${timeoutMs / 1000}s）" else (it.message ?: "调用失败"))
            }
        pending.remove(callId)
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) error(o.optString("error").ifBlank { "$method 执行失败" })
        val value = o.opt("value")
        when (value) {
            null, JSONObject.NULL -> "null"
            is String -> value
            else -> value.toString()
        }
    }

    /** evaluateJavascript 的返回值是 JSON 编码过的字符串，这里还原成原文本。 */
    private fun unquote(value: String): String = runCatching {
        when (val v = org.json.JSONTokener(value).nextValue()) {
            is String -> v
            null -> ""
            else -> v.toString()
        }
    }.getOrDefault(value.trim('"'))

    // ───────────────────────── LX-Music v2 音源沙箱运行时 ─────────────────────────

    @Volatile private var lxLoaded = false
    private val lxInstalled = ConcurrentHashMap<String, JSONObject>()

    suspend fun lxEnsure(): Result<Unit> = runCatching {
        ensure().getOrThrow()
        if (lxLoaded) return@runCatching Unit
        val ctx = app ?: error("JS 运行时未初始化")
        val code = withContext(Dispatchers.IO) {
            ctx.assets.open("lx_prelude.js").bufferedReader().use { it.readText() }
        }
        val r = evaluate(code)
        if (r == null) error("LX-Music 运行时注入失败")
        lxLoaded = true
        Log.i(TAG, "LX-Music v2 音源沙箱运行时就绪")
    }

    /** 安装并初始化一个洛雪 v2 `.js` 音源脚本；同一 key 已安装且未清空时不重复初始化。 */
    suspend fun lxInstall(key: String, code: String, metaJson: String = "{}"): Result<JSONObject> = runCatching {
        lxInstalled[key]?.let { return@runCatching it }
        lxEnsure().getOrThrow()
        val callId = "lxi" + seq.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pending[callId] = deferred
        val js = "window.__lxInstall(${jsLiteral(key)}, ${jsLiteral(code)}, ${jsLiteral(metaJson)}, ${jsLiteral(callId)})"
        val sent = runCatching { evaluate(js) }.isSuccess
        if (!sent) {
            pending.remove(callId)
            error("脚本注入调用未能下发")
        }
        val raw = runCatching { withTimeout(8_000) { deferred.await() } }
            .getOrElse {
                pending.remove(callId)
                error(if (it is TimeoutCancellationException) "音源初始化超时" else (it.message ?: "初始化失败"))
            }
        pending.remove(callId)
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) error(o.optString("error").ifBlank { "脚本初始化失败" })
        val initObj = o.optJSONObject("value") ?: JSONObject()
        lxInstalled[key] = initObj
        initObj
    }.onFailure { Log.w(TAG, "LX 音源装配失败 $key：${it.message}") }

    /** 调用洛雪 v2 脚本 `request({ source, action, info })`，返回真实音频地址。 */
    suspend fun lxRequest(
        key: String,
        source: String,
        action: String,
        infoJson: String,
        timeoutMs: Long = 5_500L,
    ): Result<String> = runCatching {
        lxEnsure().getOrThrow()
        val callId = "lxr" + seq.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pending[callId] = deferred
        val js = "window.__lxRequest(${jsLiteral(key)}, ${jsLiteral(source)}, ${jsLiteral(action)}, ${jsLiteral(infoJson)}, ${jsLiteral(callId)})"
        val sent = runCatching { evaluate(js) }.isSuccess
        if (!sent) {
            pending.remove(callId)
            error("请求未能下发")
        }
        val raw = runCatching { withTimeout(timeoutMs) { deferred.await() } }
            .getOrElse {
                pending.remove(callId)
                error(if (it is TimeoutCancellationException) "音源响应超时（${timeoutMs / 1000}s）" else (it.message ?: "取流失败"))
            }
        pending.remove(callId)
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) error(o.optString("error").ifBlank { "脚本取流失败" })
        o.optString("value").trim()
    }

    fun clear() {
        loadedScripts = emptyList()
        lxInstalled.clear()
        status = "未加载"
        error = null
        // WebView 不销毁：下次装脚本复用同一个引擎，避免反复初始化
    }

    /** JSON 字符串 → JS 字符串字面量，避免脚本里的引号/换行把表达式打断。 */
    private fun jsLiteral(text: String): String = JSONObject().put("v", text).toString()
        .let { it.substringAfter("\"v\":").removeSuffix("}").trim() }

    /** object 里不能用 inner class，改成把回调传进来的普通嵌套类。 */
    class Bridge(
        private val deliver: (String, String) -> Unit,
        private val evalJs: (String) -> Unit,
    ) {
        @JavascriptInterface
        fun onResult(callId: String, value: String) {
            deliver(callId, value)
        }

        /**
         * 5.7.4：宿主 API 表的统一入口。BOOTSTRAP 里的垫片把所有全局函数
         * （req / base64Encode / getConfig / antiBot / …）转发到这里。
         */
        @JavascriptInterface
        fun api(name: String, argsJson: String): String =
            TvBoxRuntimeBindings.invokeApi(name, argsJson)

        @JavascriptInterface
        fun req(url: String, headersJson: String): String = SpiderRuntime.req(url, headersJson)

        @JavascriptInterface
        fun reqStatus(url: String, headersJson: String): String =
            SpiderRuntime.reqStatus(url, headersJson)

        @JavascriptInterface
        fun proxy(url: String, headersJson: String): String =
            LocalProxy.wrap(url, parseHeaders(headersJson))

        @JavascriptInterface
        fun resolve(url: String, flag: String): String =
            SpiderRuntime.resolve(url, flag.takeIf { it.isNotBlank() })

        @JavascriptInterface
        fun get(key: String): String = SpiderRuntime.get(key)

        @JavascriptInterface
        fun set(key: String, value: String) = SpiderRuntime.set(key, value)

        @JavascriptInterface
        fun log(tag: String, message: String) = Log.d("Js/$tag", message)

        /**
         * LNReader 插件的网络出口：GET/POST + 自定义头 + 任意 body。
         *
         * 是**同步**的（跑在 WebView 的 JS 线程上，JS 侧用 Promise 包一层），
         * 这样插件里 `await fetchText(...)` 的写法不用改写。
         */
        @JavascriptInterface
        fun http(url: String, initJson: String): String = runCatching {
            val init = runCatching { JSONObject(initJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
            val headers = init.optJSONObject("headers")?.let { h ->
                h.keys().asSequence().associateWith { k -> h.optString(k) }
            }.orEmpty()
            val method = init.optString("method", "GET").ifBlank { "GET" }
            val body = when (val b = init.opt("body")) {
                null, JSONObject.NULL -> null
                is String -> b
                else -> b.toString()
            }
            val contentType = init.optString("contentType").takeIf { it.isNotBlank() }
                ?: headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
            val raw = com.aiotvlauncher.data.tvbox.Http.requestAnySync(
                url = url,
                method = method,
                headers = headers,
                body = body,
                contentType = contentType,
            )
            JSONObject()
                .put("code", raw.code)
                .put("body", String(raw.body, Charsets.UTF_8))
                .put("type", raw.contentType)
                .toString()
        }.getOrElse {
            JSONObject().put("code", -1).put("body", "").put("error", it.message.orEmpty()).toString()
        }

        @JavascriptInterface
        fun lxHttpAsync(reqId: String, url: String, initJson: String) {
            ioScope.launch {
                val resJson = runCatching {
                    val uri = runCatching { URI(url) }.getOrNull()
                        ?: error("非法 URL")
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    val host = uri.host?.lowercase().orEmpty()
                    if (scheme != "http" && scheme != "https") {
                        error("仅允许 http/https 请求")
                    }
                    if (host.isBlank() || host == "localhost" || host == "0.0.0.0" ||
                        host.startsWith("127.") || host == "::1" || host.startsWith("169.254.") ||
                        host.endsWith(".local")
                    ) {
                        error("禁止访问本机回环地址")
                    }

                    val init = runCatching { JSONObject(initJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                    val headers = init.optJSONObject("headers")?.let { h ->
                        h.keys().asSequence().associateWith { k -> h.optString(k) }
                    }.orEmpty()
                    val method = init.optString("method", "GET").ifBlank { "GET" }
                    val body = if (init.has("body") && !init.isNull("body")) init.optString("body") else null
                    val contentType = if (init.has("contentType") && !init.isNull("contentType")) {
                        init.optString("contentType").takeIf { it.isNotBlank() }
                    } else {
                        headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
                    }
                    val followRedirects = init.optBoolean("followRedirects", true)
                    val timeoutMs = init.optInt("timeout", 6_500).coerceIn(2_000, 8_500)

                    val raw = Http.requestAnySync(
                        url = url,
                        method = method,
                        headers = headers,
                        body = body,
                        contentType = contentType,
                        timeoutMs = timeoutMs,
                        followRedirects = followRedirects,
                    )
                    val respHeadersJson = JSONObject()
                    raw.headers.forEach { (k, v) -> respHeadersJson.put(k, v) }
                    if (!respHeadersJson.has("content-type") && raw.contentType.isNotBlank()) {
                        respHeadersJson.put("content-type", raw.contentType)
                    }
                    val bodyText = if (raw.contentType.lowercase().let {
                            it.startsWith("audio/") || it.startsWith("video/") || it.contains("octet-stream")
                        }
                    ) {
                        ""
                    } else {
                        String(raw.body, Charsets.UTF_8)
                    }
                    JSONObject()
                        .put("statusCode", raw.code)
                        .put("statusMessage", if (raw.code in 200..299) "OK" else "HTTP ${raw.code}")
                        .put("body", bodyText)
                        .put("headers", respHeadersJson)
                        .toString()
                }.getOrElse { err ->
                    JSONObject()
                        .put("statusCode", -1)
                        .put("statusMessage", "Error")
                        .put("body", "")
                        .put("error", err.message ?: "请求失败")
                        .toString()
                }
                evalJs("window.__lxHttpDone(${jsLiteral(reqId)}, ${jsLiteral(resJson)})")
            }
        }

        @JavascriptInterface
        fun lxMd5(text: String): String = runCatching {
            val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        @JavascriptInterface
        fun lxCrypto(op: String, payloadJson: String): String = runCatching {
            val o = JSONObject(payloadJson)
            val data = Base64.decode(o.optString("data"), Base64.DEFAULT)
            val out: ByteArray = when (op) {
                "aesEncrypt" -> {
                    val mode = o.optString("mode").lowercase()
                    val key = Base64.decode(o.optString("key"), Base64.DEFAULT)
                    val ivRaw = o.optString("iv")
                    val isCbc = "cbc" in mode
                    val trans = if (isCbc) "AES/CBC/PKCS5Padding" else "AES/ECB/PKCS5Padding"
                    val cipher = Cipher.getInstance(trans)
                    val sk = SecretKeySpec(key, "AES")
                    if (isCbc && ivRaw.isNotBlank()) {
                        cipher.init(Cipher.ENCRYPT_MODE, sk, IvParameterSpec(Base64.decode(ivRaw, Base64.DEFAULT)))
                    } else {
                        cipher.init(Cipher.ENCRYPT_MODE, sk)
                    }
                    cipher.doFinal(data)
                }
                "rsaEncrypt" -> {
                    val pem = o.optString("key")
                        .replace("-----BEGIN PUBLIC KEY-----", "")
                        .replace("-----END PUBLIC KEY-----", "")
                        .replace("-----BEGIN RSA PUBLIC KEY-----", "")
                        .replace("-----END RSA PUBLIC KEY-----", "")
                        .replace(Regex("\\s+"), "")
                    val keyBytes = Base64.decode(pem, Base64.DEFAULT)
                    val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
                    val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, pubKey)
                    cipher.doFinal(data)
                }
                "inflate" -> {
                    val inf = Inflater()
                    inf.setInput(data)
                    val bos = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (!inf.finished()) {
                        val n = inf.inflate(buf)
                        if (n <= 0) break
                        bos.write(buf, 0, n)
                    }
                    inf.end()
                    bos.toByteArray()
                }
                "deflate" -> {
                    val def = Deflater()
                    def.setInput(data)
                    def.finish()
                    val bos = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (!def.finished()) {
                        val n = def.deflate(buf)
                        if (n <= 0) break
                        bos.write(buf, 0, n)
                    }
                    def.end()
                    bos.toByteArray()
                }
                else -> ByteArray(0)
            }
            Base64.encodeToString(out, Base64.NO_WRAP)
        }.getOrDefault("")

        private fun parseHeaders(json: String): Map<String, String> = runCatching {
            val o = JSONObject(json)
            val out = mutableMapOf<String, String>()
            o.keys().forEach { k -> out[k] = o.optString(k) }
            out
        }.getOrDefault(emptyMap())
    }
}
