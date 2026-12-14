package com.aiotvlauncher.data.tvbox.runtime

/** 测试用的宿主能力替身：记录调用、可注入返回值与异常。 */
class FakeTransport(
    var textResult: String = "ok",
    var statusResult: String = "{\"code\":200,\"body\":\"ok\"}",
    var httpResult: String = "{\"code\":200,\"body\":\"{}\"}",
    var proxyResult: String = "http://127.0.0.1:8899/proxy",
    var resolveResult: String = "https://cdn.example.com/final.m3u8",
    var throwOnText: Boolean = false,
    var throwOnHttp: Boolean = false,
    var throwOnKv: Boolean = false,
) : HostTransport {

    data class Call(val name: String, val args: List<Any?>)

    val calls = mutableListOf<Call>()
    val kv = mutableMapOf<String, String>()
    val logs = mutableListOf<String>()

    override fun text(url: String, headersJson: String?): String {
        calls += Call("text", listOf(url, headersJson))
        if (throwOnText) throw IllegalStateException("network down")
        return textResult
    }

    override fun status(url: String, headersJson: String?): String {
        calls += Call("status", listOf(url, headersJson))
        return statusResult
    }

    override fun http(url: String, method: String, headersJson: String?, body: String?): String {
        calls += Call("http", listOf(url, method, headersJson, body))
        if (throwOnHttp) throw IllegalArgumentException("bad method")
        return httpResult
    }

    override fun proxy(url: String, headersJson: String?): String {
        calls += Call("proxy", listOf(url, headersJson))
        return proxyResult
    }

    override fun resolve(url: String, flag: String?): String {
        calls += Call("resolve", listOf(url, flag))
        return resolveResult
    }

    override fun kvGet(key: String): String {
        calls += Call("kvGet", listOf(key))
        if (throwOnKv) throw IllegalStateException("prefs gone")
        return kv[key].orEmpty()
    }

    override fun kvSet(key: String, value: String): Boolean {
        calls += Call("kvSet", listOf(key, value))
        if (throwOnKv) throw IllegalStateException("prefs gone")
        kv[key] = value
        return true
    }

    override fun log(tag: String, message: String) {
        calls += Call("log", listOf(tag, message))
        logs += "$tag:$message"
    }

    fun last(name: String): Call? = calls.lastOrNull { it.name == name }
}
