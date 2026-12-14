package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 宿主 API 注册表、调用分发、配置/播放头/反爬 API 与异常收敛。 */
class SpiderHostApiTest {

    private lateinit var transport: FakeTransport

    @Before
    fun setUp() {
        TvBoxRuntimeContext.reset()
        transport = FakeTransport()
        TvBoxRuntimeContext.loadText(
            """
{
  "spider": "./spider.jar",
  "sites": [
    {"key":"main","name":"主站","type":0,"api":"https://m.example.com/api.php/provide/vod"},
    {"key":"sub","name":"副站","type":1,"api":"csp_Sub"}
  ],
  "parses": [{"name":"JX","type":1,"url":"https://jx.example.com/?url="}],
  "flags": ["4K"], "ads": ["ad.example.com"],
  "cookie": "sid=abc", "ext": "site-ext"
}
""",
            "https://m.example.com/tvbox/config.json",
        )
    }

    @Test
    fun `注册表覆盖 TVBox 常见全局函数名`() {
        val names = SpiderHostApi.names()
        assertTrue("API 数量 ${names.size}", names.size >= 80)
        listOf(
            "req", "request", "fetchText", "reqStatus", "http", "post", "proxy", "resolve",
            "get", "set", "getCache", "print", "log", "base64Encode", "btoa", "md5",
            "jsonParse", "getConfig", "getSite", "getSites", "getParses", "getFlags",
            "getSpider", "getBaseUrl", "getCookie", "getExt", "getPlayHeader",
            "mergeHeaders", "antiBot", "browserHeaders", "sniff", "apiList",
        ).forEach { assertTrue("缺少 $it", names.contains(it)) }
    }

    @Test
    fun `别名按大小写下划线点号归一到同一个规范 API`() {
        assertEquals("req", SpiderHostApi.find("REQUEST")?.canonical)
        assertEquals("req", SpiderHostApi.find("get_text")?.canonical)
        assertEquals("get", SpiderHostApi.find("get_value")?.canonical)
        assertEquals("base64Encode", SpiderHostApi.find("base64_encode")?.canonical)
        assertEquals("getPlayHeader", SpiderHostApi.find("parse-play-header")?.canonical)
        assertNull(SpiderHostApi.find("definitely_not_an_api"))
    }

    @Test
    fun `网络类 API 把参数原样透传给 transport`() {
        val r = SpiderHostApi.invoke("req", listOf("https://x.example.com/a", "{\"Referer\":\"https://x.example.com/\"}"), transport)
        assertTrue(r.ok)
        assertEquals("ok", r.value)
        assertEquals("https://x.example.com/a", transport.last("text")?.args?.get(0))
        assertEquals("{\"Referer\":\"https://x.example.com/\"}", transport.last("text")?.args?.get(1))

        assertTrue(SpiderHostApi.invoke("reqStatus", listOf("https://x/", null), transport).ok)
        assertNotNull(transport.last("status"))

        assertTrue(SpiderHostApi.invoke("proxy", listOf("https://x/a.m3u8", mapOf("Cookie" to "a=1")), transport).ok)
        assertTrue((transport.last("proxy")?.args?.get(1) as String).contains("Cookie"))

        assertTrue(SpiderHostApi.invoke("resolve", listOf("https://x/play/1", "qiyi"), transport).ok)
        assertEquals("qiyi", transport.last("resolve")?.args?.get(1))
    }

    @Test
    fun `http 同时支持位置参数与 init 对象两种调用形态`() {
        SpiderHostApi.invoke(
            "http",
            listOf("https://x/api", "POST", mapOf("X-Token" to "t"), "{\"a\":1}"),
            transport,
        )
        val positional = transport.last("http")!!
        assertEquals("POST", positional.args[1])
        assertTrue((positional.args[2] as String).contains("X-Token"))
        assertEquals("{\"a\":1}", positional.args[3])

        SpiderHostApi.invoke(
            "http",
            listOf("https://x/api", mapOf("method" to "PUT", "headers" to mapOf("X-Token" to "t2"), "body" to "b=2")),
            transport,
        )
        val init = transport.last("http")!!
        assertEquals("PUT", init.args[1])
        assertTrue((init.args[2] as String).contains("t2"))
        assertEquals("b=2", init.args[3])
    }

    @Test
    fun `KV 与日志 API 读写可查`() {
        assertTrue(SpiderHostApi.invoke("set", listOf("k", "v"), transport).ok)
        assertEquals("v", SpiderHostApi.invoke("get", listOf("k"), transport).value)
        assertTrue(SpiderHostApi.invoke("deleteCache", listOf("k"), transport).ok)
        assertEquals("", SpiderHostApi.invoke("get", listOf("k"), transport).value)
        SpiderHostApi.invoke("print", listOf("标签", "消息"), transport)
        assertTrue(transport.logs.contains("标签:消息"))
    }

    @Test
    fun `编码与 JSON 工具纯 JVM 实现正确`() {
        val raw = "片源/NextTV"
        val encoded = SpiderHostApi.invoke("btoa", listOf(raw), transport).value as String
        assertEquals(raw, SpiderHostApi.invoke("atob", listOf(encoded), transport).value)
        assertEquals(SpiderHostApi.base64Encode("abc".toByteArray()), "YWJj")
        assertEquals("abc", String(SpiderHostApi.base64Decode("YWJj")))

        val md5 = SpiderHostApi.invoke("md5", listOf("nexttv"), transport).value as String
        assertTrue(md5, Regex("[0-9a-f]{32}").matches(md5))
        val sha = SpiderHostApi.invoke("sha256", listOf("nexttv"), transport).value as String
        assertTrue(Regex("[0-9a-f]{64}").matches(sha))

        assertEquals("a%2Fb", SpiderHostApi.invoke("urlEncode", listOf("a/b"), transport).value)
        assertEquals("a/b", SpiderHostApi.invoke("urlDecode", listOf("a%2Fb"), transport).value)
        assertEquals("a+b", SpiderHostApi.invoke("urlEncode", listOf("a b"), transport).value)
        assertTrue(SpiderHostApi.invoke("parseJSON", listOf("{\"a\":1}"), transport).value is Map<*, *>)
        assertTrue((SpiderHostApi.invoke("stringify", listOf(mapOf("a" to 1)), transport).value as String).contains("\"a\":1"))
    }

    @Test
    fun `配置类 API 从上下文读取而不是各自解析`() {
        val cfg = SpiderHostApi.invoke("getConfig", emptyList(), transport).value as Map<*, *>
        assertEquals(2, (cfg["sites"] as List<*>).size)
        assertEquals("https://m.example.com/tvbox/spider.jar", cfg["spider"])

        val site = SpiderHostApi.invoke("getSite", listOf("main"), transport).value as Map<*, *>
        assertEquals("主站", site["name"])
        assertEquals("副站", (SpiderHostApi.invoke("getSite", listOf("副站"), transport).value as Map<*, *>)["name"])
        assertNull(SpiderHostApi.invoke("getSite", listOf("不存在"), transport).value)

        assertEquals(2, (SpiderHostApi.invoke("sites", emptyList(), transport).value as List<*>).size)
        assertEquals(1, (SpiderHostApi.invoke("parses", emptyList(), transport).value as List<*>).size)
        assertEquals("JX", (SpiderHostApi.invoke("getParse", listOf("JX"), transport).value as Map<*, *>)["name"])
        assertEquals(listOf("4K"), SpiderHostApi.invoke("flags", emptyList(), transport).value)
        assertEquals(listOf("ad.example.com"), SpiderHostApi.invoke("ads", emptyList(), transport).value)
        assertEquals("site-ext", SpiderHostApi.invoke("getExt", emptyList(), transport).value)
        assertEquals("https://m.example.com/tvbox/config.json", SpiderHostApi.invoke("getBaseUrl", emptyList(), transport).value)
        assertEquals("sid=abc", SpiderHostApi.invoke("getCookie", emptyList(), transport).value)
        assertTrue((SpiderHostApi.invoke("getRawConfig", emptyList(), transport).value as String).contains("sites"))
        assertTrue(SpiderHostApi.invoke("getHeaders", emptyList(), transport).value is Map<*, *>)
    }

    @Test
    fun `播放头与反爬 API 返回结构化结果`() {
        val play = SpiderHostApi.invoke(
            "getPlayHeader",
            listOf("{\"url\":\"https://cdn.example.com/a.m3u8\",\"header\":{\"Referer\":\"https://m.example.com/\"},\"parse\":0}"),
            transport,
        ).value as Map<*, *>
        assertEquals("https://cdn.example.com/a.m3u8", play["url"])
        assertTrue((play["headers"] as Map<*, *>).containsKey("Referer"))
        assertEquals(false, play["needParse"])

        val challenge = SpiderHostApi.invoke("antiBot", listOf(403, "Just a moment... cf-chl"), transport).value as Map<*, *>
        assertEquals(true, challenge["blocked"])
        assertEquals("CLOUDFLARE", challenge["type"])
        assertEquals(true, challenge["needBrowser"])

        val headers = SpiderHostApi.invoke("browserHeaders", listOf("https://cdn.example.com/a.m3u8"), transport).value as Map<*, *>
        assertTrue(headers.containsKey("Cookie"))
        assertTrue(headers.containsKey("Sec-Fetch-Mode"))

        val sniff = SpiderHostApi.invoke("sniff", listOf("https://cdn.example.com/api/play?id=1", "application/vnd.apple.mpegurl"), transport).value as Map<*, *>
        assertTrue((sniff["score"] as Number).toInt() >= 50)
        assertNull(SpiderHostApi.invoke("sniff", listOf("https://cdn.example.com/main.js"), transport).value)

        assertTrue(SpiderHostApi.invoke("isMedia", listOf("https://x/a.m3u8?token=1"), transport).value as Boolean)
        assertTrue(SpiderHostApi.invoke("isWebPage", listOf("https://x/play/1"), transport).value as Boolean)
        assertTrue((SpiderHostApi.invoke("apiList", emptyList(), transport).value as List<*>).size >= 80)
    }

    @Test
    fun `异常路径全部返回 failure 而不是抛到 JS 线程`() {
        assertFalse(SpiderHostApi.invoke("unknown_api", emptyList(), transport).ok)
        assertFalse(SpiderHostApi.invoke("req", emptyList(), transport).ok)
        assertFalse(SpiderHostApi.invoke("getSite", emptyList(), transport).ok)
        assertFalse(SpiderHostApi.invoke("sniff", emptyList(), transport).ok)
        assertFalse(SpiderHostApi.invoke("browserHeaders", emptyList(), transport).ok)
        assertFalse(SpiderHostApi.invoke("http", emptyList(), transport).ok)

        transport.throwOnText = true
        val netFail = SpiderHostApi.invoke("req", listOf("https://x/"), transport)
        assertFalse(netFail.ok)
        assertTrue(netFail.error.orEmpty().contains("执行失败"))

        transport.throwOnKv = true
        assertFalse(SpiderHostApi.invoke("get", listOf("k"), transport).ok)
        assertFalse(SpiderHostApi.invoke("set", listOf("k", "v"), transport).ok)

        val badJson = SpiderHostApi.invokeJson("req", "不是 JSON 数组", transport)
        assertTrue(badJson.contains("\"ok\":false"))
        val nullArgs = SpiderHostApi.invokeJson("apiList", null, transport)
        assertTrue(nullArgs.contains("\"ok\":true"))
    }

    @Test
    fun `jsPrelude 把桥对象名与全部 API 写进 JS 垫片`() {
        val js = SpiderHostApi.jsPrelude("__nexttvQuickJS")
        assertTrue(js.contains("window.__nexttvQuickJS"))
        assertTrue(js.contains("BRIDGE.api(name"))
        assertTrue(js.contains("getConfig"))
        assertTrue(js.contains("antiBot"))
        assertTrue(js.contains("__nexttvHostApi"))
        assertTrue(js.contains("window.local"))
        assertTrue(SpiderHostApi.jsPrelude("__nexttv").contains("window.__nexttv"))
    }
}
