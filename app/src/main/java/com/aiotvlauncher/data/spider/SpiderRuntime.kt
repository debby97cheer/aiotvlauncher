package com.aiotvlauncher.data.spider

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeBindings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Spider 私有扩展点的宿主侧入口。
 *
 * 真实 spider.jar 里有不少站点会回调宿主的能力：`req()` 自定义请求头、
 * 本地代理缓存、WvParse 解析、本地 KV 存储、读取配置、反爬头。它们不会 implements
 * 我们的接口，而是按类名反射找宿主（TVBox 生态里常见的约定）。这里把一组静态方法挂到
 * com.aiotvlauncher.data.spider.SpiderRuntime，jar 里可以：
 *
 *   Class.forName("com.aiotvlauncher.data.spider.SpiderRuntime")
 *       .getMethod("req", String.class, String.class).invoke(null, url, headersJson);
 *
 * 5.7.4 起这些方法不再各写一份实现，而是统一转发到运行时上下文的宿主 API 表
 * （[TvBoxRuntimeBindings]）。签名、返回类型、失败时返回空串的行为都保持不变，
 * 不认识这些方法的 spider 完全不受影响 —— 它们照旧只走 CatVod 标准方法。
 */
object SpiderRuntime {

    private const val TAG = "SpiderRuntime"

    @JvmStatic
    @JvmOverloads
    fun req(url: String, headersJson: String? = null): String = call("req", url, headersJson)

    /** 同步版请求，返回状态码 + 响应体，给需要判断成败的 spider 用。 */
    @JvmStatic
    fun reqStatus(url: String, headersJson: String? = null): String = call("reqStatus", url, headersJson)

    /** 把需要带请求头 / 走缓存的地址包成本地代理 URL，可以直接塞进播放地址。 */
    @JvmStatic
    @JvmOverloads
    fun proxy(url: String, headersJson: String? = null): String = call("proxy", url, headersJson)

    /** WvParse / parses[] 解析服务：返回解析出的直链，失败返回空串。 */
    @JvmStatic
    @JvmOverloads
    fun resolve(url: String, flag: String? = null): String = call("resolve", url, flag)

    @JvmStatic
    fun log(tag: String, message: String) {
        call("log", tag, message)
    }

    @JvmStatic
    fun get(key: String): String = call("get", key)

    @JvmStatic
    fun set(key: String, value: String) {
        call("set", key, value)
    }

    // ─────────────────── 新增：完整运行时上下文的反射入口 ───────────────────

    /** 按名字调用任意宿主 API，参数是 JSON 数组文本，返回 {"ok","value","error"}。 */
    @JvmStatic
    @JvmOverloads
    fun api(name: String, argsJson: String? = null): String =
        TvBoxRuntimeBindings.invokeApi(name, argsJson)

    /** 当前配置（纯 JSON），spider 可以读到 sites / parses / flags / 私有字段。 */
    @JvmStatic
    fun getConfig(): String = valueJson("getConfig")

    @JvmStatic
    fun getSite(key: String): String = valueJson("getSite", key)

    /** 解一次 playerContent，得到 {url, headers, needParse, proxyTarget, ...}。 */
    @JvmStatic
    fun getPlayHeader(jsonOrUrl: String): String = valueJson("getPlayHeader", jsonOrUrl)

    /** 完整浏览器头（反爬用），返回 JSON 对象文本。 */
    @JvmStatic
    fun browserHeaders(url: String): String = valueJson("browserHeaders", url)

    /** 判断一次响应是不是拦截页，返回挑战判定 JSON。 */
    @JvmStatic
    @JvmOverloads
    fun isChallenge(code: Int, body: String, contentType: String? = null): String =
        valueJson("antiBot", code, body, contentType)

    /** 配置变化后重新装载上下文（订阅刷新时由 App 自动调，这里给 jar 一个显式入口）。 */
    @JvmStatic
    fun sync(): String {
        TvBoxRuntimeBindings.syncFromStore()
        return TvBoxRuntimeBindings.describe()
    }

    @JvmStatic
    fun describe(): String = TvBoxRuntimeBindings.describe()

    // ───────────────────────── 内部 ─────────────────────────

    /** 调宿主 API 并取出 value；任何失败都返回空串，不让异常冒到 jar 线程。 */
    private fun call(name: String, vararg args: Any?): String = runCatching {
        val payload = JSONArray().apply { args.forEach { put(it ?: JSONObject.NULL) } }.toString()
        val raw = TvBoxRuntimeBindings.invokeApi(name, payload)
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) return ""
        when (val v = o.opt("value")) {
            null, JSONObject.NULL -> ""
            is String -> v
            else -> v.toString()
        }
    }.getOrElse {
        Log.w(TAG, "$name 调用失败：${it.message}")
        ""
    }

    /** 同上，但 value 是对象/数组时原样保留成 JSON 文本。 */
    private fun valueJson(name: String, vararg args: Any?): String = runCatching {
        val payload = JSONArray().apply { args.forEach { put(it ?: JSONObject.NULL) } }.toString()
        val raw = TvBoxRuntimeBindings.invokeApi(name, payload)
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) return "{}"
        when (val v = o.opt("value")) {
            null, JSONObject.NULL -> "{}"
            is String -> v
            else -> v.toString()
        }
    }.getOrElse {
        Log.w(TAG, "$name 调用失败：${it.message}")
        "{}"
    }
}
