package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 端到端：把四块能力串成一条真实的播放链路，并验证异常链路不把异常抛回调用方。
 */
class RuntimeIntegrationTest {

    private lateinit var transport: FakeTransport

    @Before
    fun setUp() {
        TvBoxRuntimeContext.reset()
        transport = FakeTransport()
    }

    private val config = """
{
  "spider": "./spider.jar;md5;deadbeef",
  "sites": [
    {"key":"main","name":"主采集","type":0,"api":"https://m.example.com/api.php/provide/vod"}
  ],
  "parses": [{"name":"JX","type":1,"url":"https://jx.example.com/?url=","ext":{"flag":["qiyi"]}}],
  "cookie": "sid=1",
  "flags": ["qiyi","youku"],
}
"""

    private fun strings(map: Any?): Map<String, String> =
        (map as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value.toString() }

    @Test
    fun `配置到起播的完整链路`() {
        val load = TvBoxRuntimeContext.loadText(config, "https://m.example.com/tvbox/config.json")
        assertTrue(load.ok)

        // 1) 配置读取：宿主 API 拿到站点，派生出播放用的 Referer
        val site = TvBoxRuntimeContext.invoke("getSite", listOf("main"), transport).value as Map<*, *>
        val api = site["api"] as String
        val referer = AntiBot.originOf(api)
        assertEquals("https://m.example.com/", referer)

        // 2) 播放头：playerContent 用 | 拼了随行头，parse=1 需要走解析服务
        val playerJson = """{"url":"https://page.example.com/play/1|Referer=$referer","parse":1,"flag":"qiyi"}"""
        val play = TvBoxRuntimeContext.invoke("getPlayHeader", listOf(playerJson), transport).value as Map<*, *>
        assertEquals("https://page.example.com/play/1", play["url"])
        assertEquals(referer, strings(play["headers"])["Referer"])
        assertEquals(true, play["needParse"])

        // 3) 反爬：解析服务返回 Cloudflare 挑战页时升级成完整浏览器头
        val verdict = TvBoxRuntimeContext.invoke("antiBot", listOf(403, "Just a moment... cf-chl"), transport).value as Map<*, *>
        assertTrue(verdict["blocked"] as Boolean)
        // 已有随行头作为 extra 传进去，浏览器头只补齐、不覆盖用户显式的 Referer
        val browser = strings(
            TvBoxRuntimeContext.invoke(
                "browserHeaders",
                listOf(play["url"].toString(), strings(play["headers"])),
                transport,
            ).value,
        )
        assertTrue(browser.containsKey("Sec-Fetch-Mode"))
        assertEquals("sid=1", browser["Cookie"])
        val finalHeaders = PlayHeaderResolver.merge(strings(play["headers"]), browser)

        // 4) 解析服务拿到直链，收口成可直接交给播放器的结果
        val resolution = PlayHeaderResolver.resolvePlayer(
            rawJson = playerJson,
            fallback = PlayFallback("https://page.example.com/play/1", "qiyi", "演示"),
            config = TvBoxRuntimeContext.current(),
            sourceLabel = "主采集",
            resolver = { u, flag ->
                assertEquals("https://page.example.com/play/1", u)
                assertEquals("qiyi", flag)
                "https://cdn.example.com/final.m3u8"
            },
        )
        assertEquals("https://cdn.example.com/final.m3u8", resolution.url)
        assertEquals("HLS", resolution.tag)
        assertTrue(resolution.resolvedByParse)
        assertEquals(referer, finalHeaders["Referer"])
        assertTrue(finalHeaders.containsKey("X-Requested-With"))

        // 5) 嗅探放宽：无后缀的 HLS 请求也能被 WvParse 抓到
        val hit = TvBoxRuntimeContext.invoke(
            "sniff",
            listOf("https://cdn.example.com/api/play?id=1", "application/vnd.apple.mpegurl"),
            transport,
        ).value as Map<*, *>
        assertTrue((hit["score"] as Number).toInt() >= 50)
    }

    @Test
    fun `异常链路上的每一步都收敛而不是崩溃`() {
        val broken = TvBoxRuntimeContext.loadText("不是配置", "https://m.example.com/c.json")
        assertFalse(broken.ok)

        transport.throwOnText = true
        transport.throwOnKv = true
        val failures = listOf(
            TvBoxRuntimeContext.invoke("unknown", emptyList(), transport),
            TvBoxRuntimeContext.invoke("req", emptyList(), transport),
            TvBoxRuntimeContext.invoke("req", listOf("https://x/"), transport),
            TvBoxRuntimeContext.invoke("get", listOf("k"), transport),
            TvBoxRuntimeContext.invoke("getSite", emptyList(), transport),
        )
        assertTrue(failures.all { !it.ok })
        assertTrue(failures.all { !it.error.isNullOrBlank() })

        // 配置没加载成功，播放头仍能按 fallback 出一条可播线路
        val res = PlayHeaderResolver.resolvePlayer(
            "{坏 JSON",
            PlayFallback("https://cdn.example.com/a.m3u8", "qiyi", "兜底"),
            config = TvBoxRuntimeContext.current(),
            sourceLabel = "Demo",
        )
        assertEquals("https://cdn.example.com/a.m3u8", res.url)
        assertEquals("HLS", res.tag)
        assertTrue(res.directFallback)
        assertTrue(TvBoxRuntimeContext.describe().contains("未加载"))
    }

    @Test
    fun `加密播放页经过 XHR 拦截解密并接入自动解析网页线路`() {
        TvBoxRuntimeContext.loadText(config, "https://m.example.com/tvbox/config.json")
        XhrInterceptor.reset()

        val key = "0123456789abcdef0123456789abcdef"
        val iv = "abcdef0123456789"
        val plain = "{\"playUrl\":\"https://cdn.example.com/crypto/playlist.m3u8\"}"
        val c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key.toByteArray(), "AES"),
            javax.crypto.spec.IvParameterSpec(iv.toByteArray()),
        )
        val cipher = SpiderHostApi.base64Encode(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
        val body = RuntimeJson.stringify(mapOf("encrypted" to cipher, "key" to key, "iv" to iv))
        val xhrJson = RuntimeJson.stringify(
            mapOf(
                "url" to "https://page.example.com/api/play?id=1",
                "method" to "GET", "status" to 200,
                "headers" to mapOf("Referer" to "https://page.example.com/"),
                "body" to body,
            ),
        )
        val hit = TvBoxRuntimeContext.invoke("xhrSniff", listOf(xhrJson), transport).value as Map<*, *>
        val direct = hit["url"] as String
        assertEquals("https://cdn.example.com/crypto/playlist.m3u8", direct)

        // 网页线路打开自动解析后，用解密结果收口成可播线路
        val webPage = """{"url":"https://page.example.com/play/1"}"""
        val plan = PlayHeaderResolver.plan(
            webPage,
            PlayFallback("https://page.example.com/play/1", "qiyi", "演示"),
            config = TvBoxRuntimeContext.current(),
            autoParseWebPage = true,
        )
        assertTrue(plan.needParse)
        assertTrue(plan.autoParse)
        val res = PlayHeaderResolver.resolvePlayer(
            webPage,
            PlayFallback("https://page.example.com/play/1", "qiyi", "演示"),
            config = TvBoxRuntimeContext.current(),
            autoParseWebPage = true,
            sourceLabel = "主采集",
            resolver = { _, _ -> direct },
        )
        assertEquals(direct, res.url)
        assertEquals("HLS", res.tag)
        assertTrue(res.resolvedByParse)
        assertTrue(XhrInterceptor.recent().isNotEmpty())
    }

    @Test
    fun `JS 垫片覆盖注册表里的全部规范 API 名`() {
        val js = SpiderHostApi.jsPrelude("__nexttv")
        SpiderHostApi.specs().forEach { spec ->
            assertTrue("垫片缺少 ${spec.canonical}", js.contains(spec.canonical))
        }
        assertTrue(js.contains("__nexttvApiCount"))
        assertTrue(TvBoxRuntimeContext.describe().contains("宿主 API"))
    }
}
