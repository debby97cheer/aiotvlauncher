package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播放头解析：header 各种写法、随行头、parse/proxy、fallback 与异常。 */
class PlayHeaderResolverTest {

    private val fallback = PlayFallback(
        url = "https://origin.example.com/play/1.mp4",
        flag = "qiyi",
        name = "原线路",
        headers = mapOf("X-Base" to "1"),
    )

    @Test
    fun `标准 playerContent 解析出 url 头与线路名`() {
        val raw = """{"url":"https://cdn.example.com/a.m3u8",
            "header":{"Referer":"https://m.example.com/","User-Agent":"UA"},
            "parse":0,"name":"线路A","flag":"youku"}"""
        val plan = PlayHeaderResolver.plan(raw, fallback)
        assertEquals("https://cdn.example.com/a.m3u8", plan.url)
        assertEquals("https://m.example.com/", plan.headers["Referer"])
        assertEquals("UA", plan.headers["User-Agent"])
        assertEquals("1", plan.headers["X-Base"])
        assertFalse(plan.needParse)
        assertEquals("线路A", plan.name)
        assertEquals("youku", plan.flag)
        assertFalse(plan.directFallback)
        assertTrue(plan.warnings.isEmpty())

        val res = PlayHeaderResolver.resolvePlayer(raw, fallback, sourceLabel = "Demo")
        assertEquals("HLS", res.tag)
        assertTrue(res.note.contains("playerContent"))
        assertFalse(res.resolvedByParse)
    }

    @Test
    fun `header 支持 JSON 字符串 查询串 平铺字段与 data 包一层`() {
        val jsonString = """{"url":"https://x/a.m3u8","header":"{\"Referer\":\"https://m.example.com/\"}"}"""
        assertEquals("https://m.example.com/", PlayHeaderResolver.plan(jsonString, fallback).headers["Referer"])

        val queryString = """{"url":"https://x/a.m3u8","headers":"Referer=https%3A%2F%2Fm.example.com%2F&User-Agent=Mozilla"}"""
        val q = PlayHeaderResolver.plan(queryString, fallback)
        assertEquals("https://m.example.com/", q.headers["Referer"])
        assertEquals("Mozilla", q.headers["User-Agent"])

        val flat = """{"url":"https://x/a.m3u8","Referer":"https://flat.example.com/","ua":"FlatUA"}"""
        val f = PlayHeaderResolver.plan(flat, fallback)
        assertEquals("https://flat.example.com/", f.headers["Referer"])
        assertEquals("FlatUA", f.headers["User-Agent"])

        val wrapped = """{"data":{"playUrl":"https://x/b.mp4","header":{"Cookie":"sid=1"}}}"""
        val w = PlayHeaderResolver.plan(wrapped, fallback)
        assertEquals("https://x/b.mp4", w.url)
        assertEquals("sid=1", w.headers["Cookie"])
    }

    @Test
    fun `地址里用竖线或井号拼接的随行请求头会被剥出`() {
        val piped = """{"url":"https://cdn.example.com/a.m3u8|Referer=https%3A%2F%2Fm.example.com%2F&User-Agent=Mozilla"}"""
        val p = PlayHeaderResolver.plan(piped, fallback)
        assertEquals("https://cdn.example.com/a.m3u8", p.url)
        assertEquals("https://m.example.com/", p.headers["Referer"])
        assertEquals("Mozilla", p.headers["User-Agent"])

        val hashed = """{"play_url":"https://cdn.example.com/b.m3u8#Referer=https://m.example.com/"}"""
        val h = PlayHeaderResolver.plan(hashed, fallback)
        assertEquals("https://cdn.example.com/b.m3u8", h.url)
        assertEquals("https://m.example.com/", h.headers["Referer"])

        // query 里的 | 不是随行头，不能被误切
        val normal = "https://cdn.example.com/a.m3u8?token=a|b"
        assertEquals(normal, PlayHeaderResolver.splitInline(normal).first)
        assertTrue(PlayHeaderResolver.splitInline(normal).second.isEmpty())
    }

    @Test
    fun `parse 等于 1 时解析服务成功与失败两条路径`() {
        val raw = """{"url":"https://page.example.com/play/1","parse":1,"header":{"Referer":"https://page.example.com/"}}"""
        val ok = PlayHeaderResolver.resolvePlayer(
            raw, fallback, sourceLabel = "Demo",
            resolver = { u, flag ->
                assertEquals("qiyi", flag)
                "https://cdn.example.com/final.m3u8"
            },
        )
        assertEquals("https://cdn.example.com/final.m3u8", ok.url)
        assertEquals("HLS", ok.tag)
        assertTrue(ok.note.contains("解析服务已解析"))
        assertTrue(ok.resolvedByParse)
        assertEquals("https://page.example.com/", ok.headers["Referer"])

        val failed = PlayHeaderResolver.resolvePlayer(
            raw, fallback, sourceLabel = "Demo",
            resolver = { _, _ -> null },
        )
        assertEquals("https://page.example.com/play/1", failed.url)
        assertEquals("网页", failed.tag)
        assertTrue(failed.note.contains("需要解析服务"))
        assertFalse(failed.resolvedByParse)
    }

    @Test
    fun `proxy 与 local 前缀交给本地代理包装`() {
        var target: String? = null
        var wrappedHeaders: Map<String, String> = emptyMap()
        val raw = """{"url":"proxy://https://cdn.example.com/a.m3u8","header":{"Cookie":"sid=1"}}"""
        val res = PlayHeaderResolver.resolvePlayer(
            raw, fallback, sourceLabel = "Demo",
            proxyWrapper = { u, h -> target = u; wrappedHeaders = h; "http://127.0.0.1:8899/wrap" },
        )
        assertEquals("https://cdn.example.com/a.m3u8", target)
        assertEquals("sid=1", wrappedHeaders["Cookie"])
        assertEquals("http://127.0.0.1:8899/wrap", res.url)
        assertEquals("HLS", res.tag)
        assertTrue(res.note.contains("本地代理缓存"))
        assertTrue(res.viaProxy)

        val local = PlayHeaderResolver.plan("""{"url":"local://https://cdn.example.com/b.mp4"}""", fallback)
        assertEquals("https://cdn.example.com/b.mp4", local.proxyTarget)
    }

    @Test
    fun `空 非法 缺 url 的 playerContent 回退成直连`() {
        val empty = PlayHeaderResolver.resolvePlayer(null, fallback, sourceLabel = "Demo")
        assertEquals(fallback.url, empty.url)
        assertEquals("直链", empty.tag)
        assertTrue(empty.note.contains("直连"))
        assertTrue(empty.directFallback)
        assertEquals("1", empty.headers["X-Base"])

        val broken = PlayHeaderResolver.resolvePlayer("这不是 JSON", fallback, sourceLabel = "Demo")
        assertTrue(broken.directFallback)
        assertTrue(broken.warnings.any { it.contains("不是有效 JSON") })

        val noUrl = PlayHeaderResolver.resolvePlayer("""{"name":"只有名字"}""", fallback)
        assertTrue(noUrl.directFallback)
        assertEquals(fallback.url, noUrl.url)
    }

    @Test
    fun `autoParseWebPage 打开后网页线路自动解析且带总超时预算`() {
        val raw = """{"url":"https://page.example.com/play/1"}"""
        val off = PlayHeaderResolver.plan(raw, fallback)
        assertFalse(off.needParse)
        assertFalse(off.autoParse)

        val on = PlayHeaderResolver.plan(raw, fallback, autoParseWebPage = true)
        assertTrue(on.needParse)
        assertTrue(on.autoParse)
        assertEquals(12_000L, PlayHeaderResolver.AUTO_PARSE_TIMEOUT_MS)

        // 媒体直链、显式 parse=0、proxy:// 都不进自动解析
        assertFalse(PlayHeaderResolver.plan("""{"url":"https://x/a.m3u8"}""", fallback, autoParseWebPage = true).needParse)
        val explicit = PlayHeaderResolver.plan("""{"url":"https://x/play/1","parse":0}""", fallback, autoParseWebPage = true)
        assertFalse(explicit.needParse)
        assertFalse(explicit.autoParse)
        assertFalse(PlayHeaderResolver.plan("""{"url":"proxy://https://x/play/1"}""", fallback, autoParseWebPage = true).needParse)
        // 显式 parse=1 不算 autoParse（保持原有的无总超时行为）
        val parseOne = PlayHeaderResolver.plan("""{"url":"https://x/play/1","parse":1}""", fallback, autoParseWebPage = true)
        assertTrue(parseOne.needParse)
        assertFalse(parseOne.autoParse)

        val res = PlayHeaderResolver.resolvePlayer(
            raw, fallback, autoParseWebPage = true, sourceLabel = "Demo",
            resolver = { _, _ -> "https://cdn.example.com/auto.m3u8" },
        )
        assertEquals("https://cdn.example.com/auto.m3u8", res.url)
        assertEquals("HLS", res.tag)
    }

    @Test
    fun `请求头归一合并与异常输入`() {
        val merged = PlayHeaderResolver.merge(
            mapOf("user-agent" to "First", "referer" to "https://a/"),
            mapOf("USER_AGENT" to "Second", "Bad" to "null", "Empty" to " "),
        )
        assertEquals("Second", merged["User-Agent"])
        assertEquals("https://a/", merged["Referer"])
        assertFalse(merged.containsKey("Bad"))
        assertFalse(merged.containsKey("Empty"))

        assertTrue(PlayHeaderResolver.parseHeader(null).isEmpty())
        assertTrue(PlayHeaderResolver.parseHeader(12345).isEmpty())
        assertTrue(PlayHeaderResolver.parseHeader("").isEmpty())
        assertTrue(PlayHeaderResolver.parseHeader("{坏 JSON").isEmpty())
        assertEquals("x", PlayHeaderResolver.parseHeader("""[ "Referer=x" ]""")["Referer"])
        val lines = PlayHeaderResolver.parseHeader("Referer: y\nCookie: sid=1")
        assertEquals("y", lines["Referer"])
        assertEquals("sid=1", lines["Cookie"])
    }

    @Test
    fun `剧集段与媒体地址判定的边界`() {
        val ep = PlayHeaderResolver.parseEpisode("第1集\$https://cdn.example.com/a.m3u8|Referer=https://m.example.com/")
        assertEquals("第1集", ep.name)
        assertEquals("https://cdn.example.com/a.m3u8", ep.url)
        assertEquals("https://m.example.com/", ep.headers["Referer"])
        assertEquals("正片", PlayHeaderResolver.parseEpisode("https://x/a.mp4").name)

        assertTrue(PlayHeaderResolver.isMedia("https://x/a.m3u8?token=1"))
        assertTrue(PlayHeaderResolver.isMedia("https://x/hls/index"))
        assertFalse(PlayHeaderResolver.isMedia("https://x/play/1"))
        assertFalse(PlayHeaderResolver.isMedia("magnet:?xt=1"))
        assertTrue(PlayHeaderResolver.looksLikeWebPage("https://x/play/1"))
        assertFalse(PlayHeaderResolver.looksLikeWebPage("https://x/a.mp4"))
        assertFalse(PlayHeaderResolver.looksLikeWebPage("http://127.0.0.1:8899/x"))
        assertFalse(PlayHeaderResolver.looksLikeWebPage("ftp://x/a"))
    }

    @Test
    fun `extras 保留弹幕字幕等扩展字段`() {
        val raw = """{"url":"https://x/a.m3u8","danmaku":"https://x/d.xml","format":"hls","jxFrom":"JX"}"""
        val plan = PlayHeaderResolver.plan(raw, fallback)
        assertNotNull(plan.extras["danmaku"])
        assertEquals("hls", plan.extras["format"])
        assertEquals("JX", plan.extras["jxFrom"])
    }
}
