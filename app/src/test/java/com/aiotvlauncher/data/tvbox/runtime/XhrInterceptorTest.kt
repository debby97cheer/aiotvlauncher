package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** XHR 拦截：候选判定、响应解密、请求头透传、误判防护与异常。 */
class XhrInterceptorTest {

    @Before
    fun setUp() {
        XhrInterceptor.reset()
        TvBoxRuntimeContext.reset()
    }

    private fun response(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        status: Int = 200,
    ): String = RuntimeJson.stringify(
        mapOf(
            "url" to url, "method" to "GET", "status" to status,
            "headers" to headers, "body" to body,
        ),
    )

    @Test
    fun `明文 XHR 响应解出播放地址并带回请求头`() {
        val body = "{\"code\":0,\"data\":{\"playUrl\":\"https://cdn.example.com/hls/a.m3u8?token=1\"}}"
        val hit = XhrInterceptor.onResponse(
            response(
                "https://page.example.com/api/play?id=1",
                body,
                mapOf("Referer" to "https://page.example.com/", "X-Token" to "abc"),
            ),
        )
        assertNotNull(hit)
        assertEquals("https://cdn.example.com/hls/a.m3u8?token=1", hit?.url)
        assertEquals("https://page.example.com/api/play?id=1", hit?.source)
        assertEquals("https://page.example.com/", hit?.headers?.get("Referer"))
        assertEquals("abc", hit?.headers?.get("X-Token"))
    }

    @Test
    fun `Base64 与转义过的响应体也能解`() {
        val plain = "{\"playUrl\":\"https:\\/\\/cdn.example.com\\/b.m3u8\"}"
        val b64 = SpiderHostApi.base64Encode(plain.toByteArray(Charsets.UTF_8))
        val hit = XhrInterceptor.onResponse(response("https://page.example.com/getplay", b64))
        assertNotNull(hit)
        assertEquals("https://cdn.example.com/b.m3u8", hit?.url)
        assertTrue(hit?.confidence ?: 0 >= 70)
    }

    @Test
    fun `CryptoJS 加密的 XHR 响应可解密`() {
        val key = "0123456789abcdef0123456789abcdef"
        val iv = "abcdef0123456789"
        val plain = "{\"url\":\"https://cdn.example.com/enc.m3u8\"}"
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"), IvParameterSpec(iv.toByteArray()))
        val cipher = SpiderHostApi.base64Encode(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
        val body = RuntimeJson.stringify(mapOf("encrypted" to cipher, "key" to key, "iv" to iv))
        val hit = XhrInterceptor.onResponse(response("https://page.example.com/api/video?id=9", body))
        assertNotNull(hit)
        assertEquals("https://cdn.example.com/enc.m3u8", hit?.url)
    }

    @Test
    fun `请求 URL 本身就是媒体流时直接采信`() {
        val hit = XhrInterceptor.onResponse(
            response("https://cdn.example.com/seg/a.m3u8", "", emptyMap()),
        )
        assertNotNull(hit)
        assertEquals("direct", hit?.method)
        assertEquals(100, hit?.confidence)
    }

    @Test
    fun `非候选与广告响应不会被误判`() {
        assertNull(
            XhrInterceptor.onResponse(
                response("https://page.example.com/home", "{\"user\":{\"name\":\"abc\"}}"),
            ),
        )
        assertNull(
            XhrInterceptor.onResponse(
                response("https://google-analytics.com/collect", "{\"url\":\"https://cdn.example.com/a.m3u8\"}"),
            ),
        )
        // 普通网页链接不能被当成片源
        assertNull(
            XhrInterceptor.onResponse(
                response("https://page.example.com/api/play", "{\"url\":\"https://example.com/about\"}"),
            ),
        )
    }

    @Test
    fun `异常响应收敛成 null`() {
        assertNull(XhrInterceptor.onResponse("不是 JSON"))
        assertNull(XhrInterceptor.onResponse(""))
        assertNull(XhrInterceptor.onResponse("{}")) 
        assertNull(
            XhrInterceptor.onResponse(
                response("https://page.example.com/api/play", "{\"url\":\"https://cdn.example.com/a.m3u8\"}", status = 403),
            ),
        )
        assertTrue(XhrInterceptor.recent().isNotEmpty())
    }

    @Test
    fun `isCandidate 按 URL 与正文迹象打分`() {
        assertTrue(
            XhrInterceptor.isCandidate(
                XhrRecord("https://x.example.com/getplay?id=1", body = "{\"a\":1}"),
            ),
        )
        assertTrue(
            XhrInterceptor.isCandidate(
                XhrRecord("https://x.example.com/data", body = "{\"encrypted\":\"abc\"}"),
            ),
        )
        assertFalse(
            XhrInterceptor.isCandidate(
                XhrRecord("https://x.example.com/other", body = "just text"),
            ),
        )
    }

    @Test
    fun `诊断记录可查且可清空`() {
        XhrInterceptor.onResponse(response("https://x.example.com/api/play", "{\"a\":1}"))
        assertEquals(1, XhrInterceptor.recent().size)
        assertTrue(XhrInterceptor.describe().contains("1 条"))
        XhrInterceptor.reset()
        assertTrue(XhrInterceptor.recent().isEmpty())
    }

    @Test
    fun `注入垫片覆盖 XHR fetch 与桥对象`() {
        val js = XhrInterceptor.prelude("__nexttvXhrBridge")
        assertTrue(js.contains("window.__nexttvXhrBridge"))
        assertTrue(js.contains("B.onResponse"))
        assertTrue(js.contains("window.XMLHttpRequest"))
        assertTrue(js.contains("NativeXHR.prototype.open"))
        assertTrue(js.contains("NativeXHR.prototype.send"))
        assertTrue(js.contains("setRequestHeader"))
        assertTrue(js.contains("window.fetch"))
        assertTrue(js.contains("__nexttvXhrInstalled"))
    }

    @Test
    fun `宿主 API 暴露解密与 XHR 能力`() {
        val t = FakeTransport()
        val dec = SpiderHostApi.invoke(
            "jsDecrypt",
            listOf(SpiderHostApi.base64Encode("{\"playUrl\":\"https://cdn.example.com/a.m3u8\"}".toByteArray())),
            t,
        )
        assertEquals("https://cdn.example.com/a.m3u8", (dec.value as? Map<*, *>)?.get("url"))

        val xhr = SpiderHostApi.invoke(
            "xhrSniff",
            listOf(response("https://page.example.com/api/play", "{\"playUrl\":\"https://cdn.example.com/b.m3u8\"}")),
            t,
        )
        assertEquals("https://cdn.example.com/b.m3u8", (xhr.value as? Map<*, *>)?.get("url"))
        assertTrue((SpiderHostApi.invoke("xhrPrelude", emptyList(), t).value as String).contains("XMLHttpRequest"))
        assertTrue(SpiderHostApi.invoke("xhrDiagnostics", emptyList(), t).ok)
        assertTrue(SpiderHostApi.names().size >= 140)
    }
}
