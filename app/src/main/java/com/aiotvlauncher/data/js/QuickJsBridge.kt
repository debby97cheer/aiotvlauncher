package com.aiotvlauncher.data.js

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.aiotvlauncher.data.diag.LogFacade as Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.aiotvlauncher.data.tvbox.runtime.SpiderHostApi
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeBindings
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * `com.whl.quickjs` 宿主兼容层的引擎实现。
 *
 * ## 为什么需要
 *
 * 相当一部分 spider.jar 内部用 QuickJS 跑 JS 站点（`JsSpider` / `JsProxy` 那套）。
 * 它们的类里写着 `QuickJSContext.create()`、`ctx.evaluate(...)`、`obj.setProperty(...)`，
 * 但 QuickJS 是**宿主依赖**，不在 jar 里。宿主没这些类 → `NoClassDefFoundError`
 * → 整个类连实例化都到不了，日志表现为「构造失败」或「缺依赖类」。
 *
 * ## 为什么不用 quickjs-android 原生库
 *
 * 那个库要按 ABI 打 .so（arm64-v8a / armeabi-v7a / x86_64…）。我们已经因为加固 so
 * 的 ABI 问题吃过一次苦头，再引一个三架构原生库只会让「电视盒子上能跑、模拟器上不能跑」
 * 这个坑更深。Android 自带 WebView 就是完整的 JS 引擎，且**所有**电视盒子/模拟器都有。
 *
 * ## 同步 / 异步的桥
 *
 * QuickJS 的 `evaluate()` 是同步返回值的，WebView 的 `evaluateJavascript()` 是回调。
 * 这里用 `CountDownLatch` 把回调转成阻塞：调用线程（spider 的数据线程）等待主线程执行完。
 * 主线程**不能**阻塞自己，所以在主线程调用时直接返回 null 并记日志，不制造死锁。
 *
 * ## 对象句柄
 *
 * JS 侧不把对象序列化回来，而是登记到 `window.__qjsObjs` 并回传一个整型 id；
 * Kotlin 侧用 `JSHandle(id)` 表示它，后续 getProperty / setProperty / call 都带着 id 回去。
 * 这样 `JSObject` 的语义（引用而非快照）才是对的。
 */
object QuickJsBridge {

    private const val TAG = "QuickJsBridge"

    /** 单次求值的最长等待。spider 的 JS 里可能有同步请求，给宽一点但不能无限。 */
    const val TIMEOUT_MS = 15_000L

    /** 一个 JS 对象/函数的句柄（对应 JS 侧 `window.__qjsObjs[id]`）。 */
    data class JSHandle(val engine: Long, val id: Long, val kind: String)

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var app: Context? = null

    private val engines = ConcurrentHashMap<Long, Engine>()
    private val nextEngine = AtomicInteger(1)

    /** 最近一次执行失败的原因；UI 面板直接展示，省得让用户去翻 logcat。 */
    @Volatile
    var lastError: String? = null
        private set

    fun init(context: Context) {
        app = context.applicationContext
    }

    val isInited: Boolean get() = app != null

    /** 面板展示用的一行状态。 */
    fun describe(): String = when {
        !isInited -> "未初始化"
        engines.isEmpty() -> "待命（jar 里用到时才创建上下文）"
        else -> "就绪 · ${engines.size} 个上下文" +
            (lastError?.let { " · 最近：$it" } ?: "")
    }

    /**
     * 端到端自检：在真实 WebView 引擎上跑一轮「求值 / 对象属性 / Java 函数回调 / 数组」，
     * 结果拼成一行人话。
     *
     * 为什么要这个：jar 里到底有没有真用上这层，光看「没报错」是看不出来的 ——
     * 可能根本没走到。自检把每一环都实际跑一遍，界面上就能直接确认。
     * **必须从非主线程调用**（内部会阻塞等主线程）。
     */
    fun selfTest(): String {
        if (!isInited) return "✗ 未初始化"
        val id = create("selftest")
        if (id < 0) return "✗ 上下文创建失败：${lastError ?: "未知"}"
        val out = StringBuilder()
        try {
            val num = evaluate(id, "1+2*3")
            out.append(if (num == 7) "✓ 求值" else "✗ 求值=$num")

            val str = evaluate(id, "'a'+'b'+'c'")
            out.append(if (str == "abc") " ✓ 字符串" else " ✗ 字符串=$str")

            val obj = evaluate(id, "({name:'nexttv',n:3})")
            if (obj is JSHandle) {
                val name = getProperty(id, obj.id, "name")
                val before = getProperty(id, obj.id, "n")
                setProperty(id, obj.id, "n", 4)
                val after = getProperty(id, obj.id, "n")
                out.append(
                    if (name == "nexttv" && before == 3 && after == 4) " ✓ 对象属性读改写"
                    else " ✗ 属性 name=$name n=$before→$after"
                )
            } else {
                out.append(" ✗ 对象=$obj")
            }

            // Java 函数注入：CatVod 的 JsSpider 就是靠这个把 req/base64 提供给脚本的
            val global = globalObject(id)
            if (global >= 0) {
                val fn = object : com.whl.quickjs.wrapper.JSFunction(null) {
                    override fun call(vararg args: Any?): Any? {
                        val a = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                        val b = (args.getOrNull(1) as? Number)?.toInt() ?: 0
                        return a + b
                    }
                }
                registerFunction(id, global, "nexttvAdd", fn)
                val sum = evaluate(id, "nexttvAdd(20,22)")
                out.append(if (sum == 42) " ✓ Java 回调" else " ✗ Java 回调=$sum")
            } else {
                out.append(" ✗ 取不到全局对象")
            }

            val arr = evaluate(id, "[1,2,3]")
            out.append(
                if (arr is JSHandle && length(id, arr.id) == 3) " ✓ 数组"
                else " ✗ 数组=${(arr as? JSHandle)?.let { length(id, it.id) } ?: arr}"
            )
        } catch (e: Throwable) {
            out.append(" ✗ 异常 ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            destroy(id)
        }
        return out.toString()
    }

    // ═══════════════════ 引擎生命周期 ═══════════════════

    fun create(name: String?): Long {
        val ctx = app ?: run {
            lastError = "QuickJS 兼容层未初始化"
            return -1L
        }
        val id = nextEngine.getAndIncrement().toLong()
        val engine = Engine(id, name.orEmpty())
        engines[id] = engine
        onMain {
            runCatching { engine.bootstrap(ctx) }.onFailure {
                lastError = "WebView 初始化失败：${it.message}"
                Log.w(TAG, "bootstrap 失败", it)
            }
        }
        return id
    }

    fun destroy(engineId: Long) {
        val engine = engines.remove(engineId) ?: return
        engine.destroyed = true
        onMain {
            runCatching { engine.web?.destroy() }
            engine.web = null
        }
    }

    /**
     * 释放全部 WebView 上下文：一个 WebView 会带起 Chromium 的原生分配，
     * 站点引擎用完后不销毁就一直挂在进程里。下次用到按 lazy 重建即可。
     */
    fun destroyAll() {
        engines.keys.toList().forEach(::destroy)
    }

    fun alive(engineId: Long): Boolean = engines.containsKey(engineId)

    // ═══════════════════ 求值 / 调用 ═══════════════════

    fun evaluate(engineId: Long, script: String): Any? {
        val engine = engines[engineId] ?: return null
        val wrapped = buildString {
            append("(function(){try{\n")
            append("var __v = eval(").append(JSONObject.quote(script)).append(");\n")
            append("return window.__qjsPack(__v);\n")
            append("}catch(e){return JSON.stringify({t:'error',v:String((e&&e.message)||e)});}})()")
        }
        return decode(engineId, engine.evalRaw(wrapped))
    }

    fun globalObject(engineId: Long): Long =
        engines[engineId]?.let { engine ->
            val raw = engine.evalRaw("window.__qjsReg(window);")
            runCatching { JSONObject(unquote(raw).orEmpty()).optLong("id") }.getOrDefault(-1L)
        } ?: -1L

    fun getProperty(engineId: Long, objId: Long, name: String): Any? {
        val engine = engines[engineId] ?: return null
        val raw = engine.evalRaw(
            "(function(){var o=window.__qjsObjs[$objId];" +
                "if(!o)return JSON.stringify({t:'error',v:'对象已释放'});" +
                "return window.__qjsPack(o[${JSONObject.quote(name)}]);})()"
        )
        return decode(engineId, raw)
    }

    fun setProperty(engineId: Long, objId: Long, name: String, value: Any?) {
        val engine = engines[engineId] ?: return
        val encoded = encodeValue(engineId, value)
        engine.evalRaw(
            "window.__qjsObjs[$objId] && (window.__qjsObjs[$objId][${JSONObject.quote(name)}] = $encoded);"
        )
    }

    fun setGlobal(engineId: Long, name: String, value: Any?) {
        val engine = engines[engineId] ?: return
        val encoded = encodeValue(engineId, value)
        engine.evalRaw("window[${JSONObject.quote(name)}] = $encoded;")
    }

    fun getGlobal(engineId: Long, name: String): Any? {
        val engine = engines[engineId] ?: return null
        return decode(
            engineId,
            engine.evalRaw(
                "(function(){return window.__qjsPack(window[${JSONObject.quote(name)}]);})()"
            ),
        )
    }

    fun newObject(engineId: Long): Long {
        val engine = engines[engineId] ?: return -1L
        val raw = engine.evalRaw("window.__qjsReg({});")
        return runCatching { JSONObject(unquote(raw).orEmpty()).optLong("id") }.getOrDefault(-1L)
    }

    fun newArray(engineId: Long): Long {
        val engine = engines[engineId] ?: return -1L
        val raw = engine.evalRaw("window.__qjsReg([]);")
        return runCatching { JSONObject(unquote(raw).orEmpty()).optLong("id") }.getOrDefault(-1L)
    }

    fun length(engineId: Long, objId: Long): Int {
        val engine = engines[engineId] ?: return 0
        val raw = engine.evalRaw("(window.__qjsObjs[$objId]||[]).length")
        return unquote(raw)?.toIntOrNull() ?: 0
    }

    fun getIndex(engineId: Long, objId: Long, index: Int): Any? {
        val engine = engines[engineId] ?: return null
        return decode(
            engineId,
            engine.evalRaw(
                "(function(){var o=window.__qjsObjs[$objId];" +
                    "return window.__qjsPack(o ? o[$index] : undefined);})()"
            ),
        )
    }

    fun setIndex(engineId: Long, objId: Long, index: Int, value: Any?) {
        val engine = engines[engineId] ?: return
        val encoded = encodeValue(engineId, value)
        engine.evalRaw("var o=window.__qjsObjs[$objId]; if(o){o[$index]=$encoded;}")
    }

    fun keys(engineId: Long, objId: Long): Array<String> {
        val engine = engines[engineId] ?: return emptyArray()
        val raw = engine.evalRaw(
            "(function(){var o=window.__qjsObjs[$objId];" +
                "if(!o)return '[]';" +
                "try{return JSON.stringify(Object.getOwnPropertyNames(o));}catch(e){return '[]';}})()"
        )
        return runCatching {
            val arr = JSONArray(unquote(raw).orEmpty())
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                .toTypedArray()
        }.getOrDefault(emptyArray())
    }

    fun callFunction(engineId: Long, fnId: Long, args: Array<Any?>): Any? {
        val engine = engines[engineId] ?: return null
        val encoded = args.joinToString(",", "[", "]") { encodeValue(engineId, it) }
        val raw = engine.evalRaw(
            "(function(){var f=window.__qjsObjs[$fnId];" +
                "if(typeof f!=='function')return JSON.stringify({t:'error',v:'不是函数'});\n" +
                "try{return window.__qjsPack(f.apply(null,$encoded));}" +
                "catch(e){return JSON.stringify({t:'error',v:String((e&&e.message)||e)});}})()"
        )
        return decode(engineId, raw)
    }

    fun callMethod(engineId: Long, objId: Long, name: String, args: Array<Any?>): Any? {
        val engine = engines[engineId] ?: return null
        val encoded = args.joinToString(",", "[", "]") { encodeValue(engineId, it) }
        val raw = engine.evalRaw(
            "(function(){var o=window.__qjsObjs[$objId];" +
                "if(!o||typeof o[${JSONObject.quote(name)}]!=='function')" +
                "return JSON.stringify({t:'error',v:'方法不存在'});\n" +
                "try{return window.__qjsPack(o[${JSONObject.quote(name)}].apply(o,$encoded));}" +
                "catch(e){return JSON.stringify({t:'error',v:String((e&&e.message)||e)});}})()"
        )
        return decode(engineId, raw)
    }

    /**
     * 把一个 Java 函数挂到 JS 对象上（CatVod 的 JsSpider 靠这个提供 `req`、`base64` 之类的工具）。
     *
     * JS 侧生成一个包装函数，内部同步调 `__nexttvQuickJS.call(handleId, argsJson)` →
     * `@JavascriptInterface` → Java 的 `call(Object[])`。`addJavascriptInterface` 是
     * **同步**的（调用会一直等到 Java 返回），所以语义和真正的 QuickJS 一致。
     */
    fun registerFunction(engineId: Long, objId: Long, name: String, fn: Any) {
        val engine = engines[engineId] ?: return
        val handleId = engine.nextHandle.getAndIncrement()
        engine.handlers[handleId] = fn
        engine.evalRaw(
            "(function(){var hid=$handleId;" +
                "var f=function(){var a=[];for(var i=0;i<arguments.length;i++)a.push(arguments[i]);" +
                "var r=window.__nexttvQuickJS.call(hid, JSON.stringify(a));" +
                "try{return JSON.parse(r).value;}catch(e){return null;}};" +
                "var target = $objId>=0 ? window.__qjsObjs[$objId] : window;" +
                "if(!target) return;" +
                "var path=${JSONObject.quote(name)}.split('.');" +
                "for(var i=0;i<path.length-1;i++){target=target[path[i]]=target[path[i]]||{};}" +
                "target[path[path.length-1]]=f;})()"
        )
    }

    fun typeOf(engineId: Long, objId: Long): String {
        val engine = engines[engineId] ?: return "undefined"
        return unquote(engine.evalRaw("typeof window.__qjsObjs[$objId]")) ?: "undefined"
    }

    fun stringify(engineId: Long, objId: Long): String {
        val engine = engines[engineId] ?: return "undefined"
        return unquote(engine.evalRaw("String(window.__qjsObjs[$objId])")) ?: "undefined"
    }

    fun release(engineId: Long, objId: Long) {
        engines[engineId]?.evalRaw("delete window.__qjsObjs[$objId];")
    }

    // ═══════════════════ 值编解码 ═══════════════════

    private fun decode(engineId: Long, raw: String?): Any? {
        val text = unquote(raw) ?: return null
        if (text.isBlank() || text == "null") return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return when (val t = o.optString("t")) {
            "null", "undefined" -> null
            "number" -> {
                val d = o.optDouble("v", 0.0)
                // quickjs-android 对整数返回 Integer、小数返回 Double。
                // 这里跟着来，否则 jar 里 `(Integer) ctx.evaluate(...)` 会 ClassCastException。
                if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) <= Int.MAX_VALUE.toDouble()) {
                    d.toInt()
                } else d
            }
            "boolean" -> o.optBoolean("v")
            "string" -> o.optString("v", "")
            "object", "function", "array" -> JSHandle(engineId, o.optLong("id", -1L), t)
            "error" -> {
                val msg = o.optString("v")
                lastError = msg
                Log.w(TAG, "JS 执行出错：$msg")
                null
            }
            else -> null
        }
    }

    private fun encodeValue(engineId: Long, value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Int, is Long, is Short, is Byte, is Double, is Float -> value.toString()
        is String -> JSONObject.quote(value)
        is JSHandle -> "window.__qjsObjs[${value.id}]"
        is Map<*, *> -> {
            val body = value.entries.joinToString(",") { (k, v) ->
                JSONObject.quote(k.toString()) + ":" + encodeValue(engineId, v)
            }
            "({$body})"
        }
        is Iterable<*> -> "[" + value.joinToString(",") { encodeValue(engineId, it) } + "]"
        is Array<*> -> "[" + value.joinToString(",") { encodeValue(engineId, it) } + "]"
        is JSONObject -> value.toString()
        is JSONArray -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    /**
     * `evaluateJavascript` 回调给的是**JSON 字符串字面量**（带引号、内部转义）。
     * 这里剥一层，拿到真正的脚本返回值文本。
     */
    private fun unquote(raw: String?): String? {
        if (raw == null) return null
        val s = raw.trim()
        if (s.isEmpty() || s == "null") return null
        return runCatching { JSONArray("[$s]").optString(0, "") }.getOrNull() ?: s
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    // ═══════════════════ 单个引擎 ═══════════════════

    private class Engine(val id: Long, val name: String) {

        @Volatile
        var web: WebView? = null

        @Volatile
        var destroyed: Boolean = false

        /** 页面首次加载完成的信号；第一次 eval 前必须等它，否则脚本打在没有 window 的空白页上。 */
        val ready = CountDownLatch(1)

        val handlers = ConcurrentHashMap<Int, Any>()

        val nextHandle = AtomicInteger(1)

        @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
        fun bootstrap(context: Context) {
            try {
                if (destroyed) return
                val blocked = WebViewGuard.blockReason(context)
                if (blocked != null) {
                    lastError = blocked
                    Log.w(TAG, "跳过 WebView 创建：$blocked")
                    return
                }
                val view = WebView(context)
                if (destroyed) {
                    runCatching { view.destroy() }
                    return
                }
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.allowFileAccess = false
                view.settings.allowContentAccess = false
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        // 页面加载完才是「可以打脚本」的时刻；提前 evaluate 会打在空白页上。
                        ready.countDown()
                    }
                }
                view.addJavascriptInterface(JavaCalls(this), "__nexttvQuickJS")
                // about:blank 的 origin 是 null，某些盒子的 Chromium 对 file:// 有额外限制，
                // 用一个本地域名兜底，避免 storage 被禁用。
                view.loadDataWithBaseURL("https://nexttv.local/", PRELUDE, "text/html", "UTF-8", null)
                web = view
            } finally {
                // bootstrap 失败也必须放行等待方，否则调用方会白等 6 秒拿不到原因。
                if (web == null) ready.countDown()
            }
        }

        fun evalRaw(script: String): String? {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                // 主线程阻塞等待 = 死锁。宁可返回空并留痕，也不要把整个界面卡住。
                lastError = "QuickJS 兼容层不能在主线程求值（spider 应在线程池里调用）"
                Log.w(TAG, lastError!!)
                return null
            }
            // 必须先等页面就绪再取 web：create() 是从调用线程 post 到主线程去建 WebView 的，
            // 紧接着 evaluate 时 web 大概率还是 null（这是自检第一版全 null 的原因）。
            if (!ready.await(6, TimeUnit.SECONDS)) {
                lastError = "WebView 页面未在 6 秒内就绪"
                Log.w(TAG, lastError!!)
                return null
            }
            val view = web ?: run {
                lastError = "引擎未就绪（WebView 创建失败）"
                Log.w(TAG, lastError!!)
                return null
            }
            val latch = CountDownLatch(1)
            var result: String? = null
            main.post {
                runCatching {
                    view.evaluateJavascript(script) { value ->
                        result = value
                        latch.countDown()
                    }
                }.onFailure {
                    lastError = "evaluateJavascript 失败：${it.message}"
                    latch.countDown()
                }
            }
            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                lastError = "JS 执行超时（${TIMEOUT_MS}ms）"
                Log.w(TAG, lastError!!)
                return null
            }
            return result
        }

        /** JS → Java 的同步回调入口。 */
        inner class JavaCalls(private val engine: Engine) {

            /**
             * 5.7.4：完整宿主 API 的统一入口。
             *
             * 页面引导脚本（[PRELUDE]）把 req / base64Encode / getConfig / antiBot 等
             * 全部挂成全局函数，最终都汇聚到这里，再转给运行时上下文的 API 表。
             * jar 里用 registerFunction 单独注册的同名函数后注册、会覆盖垫片，互不干扰。
             */
            @JavascriptInterface
            fun api(name: String, argsJson: String): String =
                TvBoxRuntimeBindings.invokeApi(name, argsJson)

            @JavascriptInterface
            fun call(handleId: Int, argsJson: String): String {
                val fn = engine.handlers[handleId]
                    ?: return JSONObject().put("value", JSONObject.NULL).toString()
                val args = runCatching {
                    val arr = JSONArray(argsJson)
                    Array<Any?>(arr.length()) { i -> javaValue(arr.opt(i)) }
                }.getOrDefault(emptyArray())
                val result = runCatching {
                    when (fn) {
                        is com.whl.quickjs.wrapper.JSFunction -> fn.call(*args)
                        else -> {
                            // 任意 Java 对象：找同名 call(Object[]) 方法（duck typing）
                            fn.javaClass.methods
                                .firstOrNull {
                                    it.name == "call" && it.parameterTypes.size == 1 &&
                                        it.parameterTypes[0] == Array<Any>::class.java
                                }
                                ?.let { m -> m.isAccessible = true; m.invoke(fn, args as Any) }
                        }
                    }
                }.getOrElse {
                    Log.w(TAG, "Java 回调失败：${it.javaClass.simpleName} ${it.message}")
                    null
                }
                return JSONObject().put("value", jsonValue(result)).toString()
            }
        }
    }

    private fun javaValue(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is Double -> if (v == Math.floor(v) && !v.isInfinite()) v.toInt() else v
        else -> v
    }

    private fun jsonValue(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is JSHandle -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), jsonValue(x)) } }
        is Iterable<*> -> JSONArray().also { a -> v.forEach { a.put(jsonValue(it)) } }
        is JSONObject, is JSONArray, is String, is Number, is Boolean -> v
        else -> v.toString()
    }

    /** 页面引导：对象登记表 + 打包函数。所有引擎共用同一份预置代码。 */
    private val PRELUDE = """
<html><head><meta charset="utf-8"></head><body><script>
window.__qjsObjs = [];
window.__qjsSeq = 0;
window.__qjsReg = function(v) {
  var id = ++window.__qjsSeq;
  window.__qjsObjs[id] = v;
  return JSON.stringify({t: typeof v === 'function' ? 'function' : 'object', id: id});
};
window.__qjsPack = function(v) {
  var t = typeof v;
  if (v === undefined) return JSON.stringify({t:'undefined'});
  if (v === null) return JSON.stringify({t:'null'});
  if (t === 'number' || t === 'boolean' || t === 'string') {
    return JSON.stringify({t:t, v:v});
  }
  if (t === 'object' && Object.prototype.toString.call(v) === '[object Array]') t = 'array';
  var id = ++window.__qjsSeq;
  window.__qjsObjs[id] = v;
  return JSON.stringify({t:t, id:id, s:String(v)});
};
${SpiderHostApi.jsPrelude("__nexttvQuickJS")}
</script></body></html>
"""
}
