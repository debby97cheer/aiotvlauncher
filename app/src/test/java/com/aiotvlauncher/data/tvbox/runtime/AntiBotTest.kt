package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 反爬：挑战识别、浏览器头生成、嗅探放宽、广告过滤与异常边界。 */
class AntiBotTest {

    private val cfg = RuntimeConfig(
        source = "https://m.example.com/tvbox/config.json",
        cookie = "sid=1",
        userAgent = "CustomUA",
        ads = listOf("myad.example.com"),
    )

    @Test
    fun `正常响应一律判为 NONE`() {
        listOf(
            AntiBot.inspect(200, "application/json", "{\"list\":[]}"),
            AntiBot.inspect(206, "application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-VERSION:3"),
            AntiBot.inspect(200, null, "https://cdn.example.com/a.m3u8"),
            AntiBot.inspect(200, "text/html", "<html><body>普通页面</body></html>"),
        ).forEach {
            assertEquals(ChallengeType.NONE, it.type)
            assertFalse(it.blocked)
            assertFalse(it.retryable)
        }
    }

    @Test
    fun `识别 Cloudflare Anubis Crypto gate 与验证码`() {
        assertEquals(ChallengeType.CLOUDFLARE, AntiBot.inspect(403, "text/html", "Just a moment... cf-chl").type)
        assertEquals(ChallengeType.CLOUDFLARE, AntiBot.inspect(503, "text/html", "<title>Attention Required | Cloudflare</title>").type)
        assertEquals(
            ChallengeType.CLOUDFLARE,
            AntiBot.inspect(403, "text/html", "blocked", mapOf("Server" to "cloudflare")).type,
        )
        assertEquals(
            ChallengeType.CLOUDFLARE,
            AntiBot.inspect(403, "text/html", "blocked", mapOf("cf-mitigated" to "challenge")).type,
        )
        assertEquals(ChallengeType.ANUBIS, AntiBot.inspect(200, "text/html", "Anubis · Proof of Work").type)
        assertEquals(ChallengeType.CRYPTO_GATE, AntiBot.inspect(200, "text/html", "<script src='aes.js'>CryptoJS</script>").type)
        assertEquals(ChallengeType.CAPTCHA, AntiBot.inspect(200, "text/html", "请完成滑动验证 captcha").type)
    }

    @Test
    fun `限流 拒绝与 JS 挑战给出可执行的重试建议`() {
        val limited = AntiBot.inspect(429, "text/plain", "Too Many Requests")
        assertEquals(ChallengeType.RATE_LIMIT, limited.type)
        assertTrue(limited.retryable)
        assertTrue(limited.waitMs >= 3000)
        assertTrue(limited.useProxy)

        val forbidden = AntiBot.inspect(403, "text/plain", "")
        assertEquals(ChallengeType.FORBIDDEN, forbidden.type)
        assertTrue(forbidden.retryable)
        assertTrue(forbidden.useProxy)

        val js = AntiBot.inspect(200, "text/html", "<html><script>document.cookie='a';location.reload()</script></html>")
        assertEquals(ChallengeType.JS_CHALLENGE, js.type)
        assertTrue(js.needBrowser)

        val botHtml = AntiBot.inspect(418, "text/html", "<html>Access Denied</html>")
        assertEquals(ChallengeType.FORBIDDEN, botHtml.type)
        assertTrue(AntiBot.inspect(500, "text/plain", "").blocked)
    }

    @Test
    fun `默认请求头保持既有 Referer 加 UA 的兼容行为`() {
        val headers = AntiBot.headersFor("https://cdn.example.com/hls/a.m3u8", emptyMap(), cfg)
        assertEquals(2, headers.size)
        assertEquals("https://cdn.example.com/", headers["Referer"])
        assertEquals("CustomUA", headers["User-Agent"])
        assertEquals(2, AntiBot.headersFor("https://cdn.example.com/a.m3u8").size)
    }

    @Test
    fun `显式声明的头优先 挑战时升级成完整浏览器头`() {
        val headers = AntiBot.headersFor(
            "https://cdn.example.com/a.m3u8",
            mapOf("user-agent" to "Mine", "X-Custom" to "v"),
            cfg,
        )
        assertEquals("Mine", headers["User-Agent"])
        assertEquals("v", headers["X-Custom"])
        assertEquals("https://cdn.example.com/", headers["Referer"])

        val verdict = AntiBot.inspect(403, "text/html", "Just a moment")
        val full = AntiBot.headersFor("https://cdn.example.com/a.m3u8", emptyMap(), cfg, verdict)
        assertTrue(full.containsKey("Sec-Fetch-Mode"))
        assertTrue(full.containsKey("X-Requested-With"))
        assertEquals("sid=1", full["Cookie"])
        assertEquals("https://cdn.example.com", full["Origin"])

        val explicit = AntiBot.headersFor("https://cdn.example.com/a.m3u8", emptyMap(), cfg, full = true)
        assertTrue(explicit.containsKey("Accept-Language"))
        assertTrue(explicit.containsKey("Upgrade-Insecure-Requests"))
    }

    @Test
    fun `originOf 处理端口与非法地址`() {
        assertEquals("https://a.example.com/", AntiBot.originOf("https://a.example.com/x/y?z=1"))
        assertEquals("http://a.example.com:8080/", AntiBot.originOf("http://a.example.com:8080/x"))
        assertEquals("", AntiBot.originOf("not a url"))
        assertEquals("", AntiBot.originOf("magnet:?xt=1"))
    }

    @Test
    fun `广告与统计域名被排除`() {
        assertTrue(AntiBot.isAd("https://google-analytics.com/collect", cfg))
        assertTrue(AntiBot.isAd("https://x.example.com/ads/banner.js", cfg))
        assertTrue(AntiBot.isAd("https://myad.example.com/v.m3u8", cfg))
        assertFalse(AntiBot.isAd("https://cdn.example.com/a.m3u8", cfg))
    }

    @Test
    fun `嗅探不再只认后缀 也认路径 Content-Type 与 XHR 头`() {
        assertNotNull(AntiBot.sniff("https://cdn.example.com/a.m3u8?token=1"))
        // 没有 .m3u8 后缀，但路径带 /hls/ 也应命中
        val noSuffix = AntiBot.sniff("https://cdn.example.com/hls/chunk?id=9")
        assertNotNull(noSuffix)
        assertEquals("hls", AntiBot.sniff("https://cdn.example.com/api/play?id=9", contentType = "application/vnd.apple.mpegurl")?.kind)
        assertEquals("dash", AntiBot.sniff("https://cdn.example.com/api/play?id=9", contentType = "application/dash+xml")?.kind)
        assertNotNull(AntiBot.sniff("https://cdn.example.com/hls/segment", requestHeaders = mapOf("Range" to "bytes=0-")))
        assertNotNull(AntiBot.sniff("https://cdn.example.com/getplay", requestHeaders = mapOf("Sec-Fetch-Dest" to "empty")))

        assertNull(AntiBot.sniff("https://cdn.example.com/main.js"))
        assertNull(AntiBot.sniff("https://cdn.example.com/logo.png"))
        assertNull(AntiBot.sniff("https://google-analytics.com/collect?id=1", config = cfg))
        assertNull(AntiBot.sniff("https://cdn.example.com/page", contentType = "text/html"))
        assertNull(AntiBot.sniff("magnet:?xt=1"))
        assertNull(AntiBot.sniff(""))
    }

    @Test
    fun `shouldRetry 受重试次数与验证码约束`() {
        val cf = AntiBot.inspect(403, "text/html", "Just a moment")
        assertTrue(AntiBot.shouldRetry(cf, 0))
        assertTrue(AntiBot.shouldRetry(cf, 1))
        assertFalse(AntiBot.shouldRetry(cf, 2))
        val captcha = AntiBot.inspect(200, "text/html", "请输入验证码 captcha")
        assertEquals(ChallengeType.CAPTCHA, captcha.type)
        assertFalse(AntiBot.shouldRetry(captcha, 0))
        assertFalse(AntiBot.shouldRetry(AntiBot.inspect(200, null, "{}"), 0))
    }

    @Test
    fun `异常输入不抛异常且 verdict 可序列化`() {
        val v = AntiBot.inspect(502, null, "", emptyMap())
        assertTrue(v.blocked)
        assertEquals(ChallengeType.UNKNOWN, v.type)
        assertTrue(v.toJson().contains("\"blocked\":true"))
        assertEquals("CustomUA", AntiBot.headersFor("", emptyMap(), cfg)["User-Agent"])
        assertNull(AntiBot.sniff("https://x.example.com/", method = "", contentType = "text/html"))
        assertFalse(AntiBot.isAd(""))
    }
}
