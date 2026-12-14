package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 上下文加载、配置读取、多订阅合并、未加载/异常场景。 */
class RuntimeContextTest {

    @Before
    fun setUp() {
        TvBoxRuntimeContext.reset()
    }

    private val source = "https://sub.example.com/tvbox/config.json"

    private val rawConfig = """
\uFEFF这一段是仓库作者写在 JSON 外面的说明文字
{
  // 整行注释
  /* 块注释 */
  # 行首 # 注释
  "spider": "./jar/spider.jar;md5;abcdef",
  "js": "./js/drpy.js",
  "sites": [
    {"key":"a","name":"A采集","type":0,"api":"https://a.example.com/api.php/provide/vod","searchable":1,
     "header":{"user-agent":"MyUA","Referer":"https://a.example.com/"}},
    {"key":"b","name":"B站点","type":1,"api":"csp_BSpider","jar":"./jar/b.jar"},
  ],
  "parses": [
    {"name":"P1","type":1,"url":"https://p.example.com/?url=","ext":{"flag":["qiyi","youku"]}},
  ],
  "flags": ["4K","HD","4K"],
  "ads": ["ad.example.com"],
  "cookie": "sid=1",
}
"""

    @Test
    fun `loadText 清洗注释尾逗号并补全相对资源`() {
        val report = TvBoxRuntimeContext.loadText(rawConfig, source)
        assertTrue(report.issues.toString(), report.ok)
        assertEquals(2, report.siteCount)
        assertEquals(1, report.parseCount)

        val cfg = TvBoxRuntimeContext.current()
        assertEquals(source, cfg.source)
        assertEquals("https://sub.example.com/tvbox/jar/spider.jar", cfg.spider)
        assertEquals("https://sub.example.com/tvbox/js/drpy.js", cfg.js)
        assertEquals("https://sub.example.com/tvbox/jar/b.jar", cfg.sites[1].jar)
        // 类名不能被当相对路径改写
        assertEquals("csp_BSpider", cfg.sites[1].api)
        // 解析服务地址保持原样，不被相对路径补全破坏
        assertEquals("https://p.example.com/?url=", cfg.parses[0].url)

        assertEquals("MyUA", cfg.sites[0].header["User-Agent"])
        assertEquals("https://a.example.com/", cfg.sites[0].header["Referer"])
        assertEquals(listOf("4K", "HD"), cfg.flags)
        assertEquals(listOf("qiyi", "youku"), cfg.parses[0].flags)
        assertEquals("sid=1", cfg.cookie)
        assertTrue(cfg.directSites.size == 1 && cfg.runtimeSites.size == 1)
    }

    @Test
    fun `loadText 遇到非法配置返回失败而不是抛异常`() {
        val report = TvBoxRuntimeContext.loadText("这不是 JSON", source)
        assertFalse(report.ok)
        assertTrue(report.issues.any { it.contains("不是有效") || it.contains("解析失败") })
        assertEquals(0, TvBoxRuntimeContext.current().sites.size)
        assertFalse(TvBoxRuntimeContext.isLoaded())
        assertTrue(TvBoxRuntimeContext.describe().contains("未加载"))
    }

    @Test
    fun `loadText 空配置与只有注释时给出可诊断提示`() {
        val empty = TvBoxRuntimeContext.loadText("{ // 什么都没有\n }", source)
        assertFalse(empty.ok)
        assertTrue(empty.issues.any { it.contains("sites") || it.contains("没有可用") })

        val bad = TvBoxRuntimeContext.loadText("", source)
        assertFalse(bad.ok)
        assertTrue(bad.issues.isNotEmpty())
    }

    @Test
    fun `normalize 去重站点与解析并记录提示`() {
        val cfg = RuntimeConfig(
            source = source,
            sites = listOf(
                RuntimeSite("dup", "第一个", 0, "https://a.example.com/api"),
                RuntimeSite("dup", "第二个", 0, "https://b.example.com/api"),
            ),
            parses = listOf(
                RuntimeParse("P", 1, "https://p.example.com/"),
                RuntimeParse("P", 2, "https://q.example.com/"),
            ),
        )
        val report = TvBoxRuntimeContext.load(cfg)
        assertTrue(report.ok)
        assertEquals(1, report.siteCount)
        assertEquals("第一个", TvBoxRuntimeContext.current().site("dup")?.name)
        assertEquals(1, report.parseCount)
        assertTrue(report.issues.any { it.contains("站点 key 重复") })
        assertTrue(report.issues.any { it.contains("解析名重复") })
    }

    @Test
    fun `merge 多订阅按 key 去重且单值取第一个非空`() {
        val a = RuntimeConfig(
            source = "https://a.example.com/c.json",
            spider = "./a.jar",
            sites = listOf(RuntimeSite("k", "A", 0, "https://a.example.com/api")),
            flags = listOf("4K"),
        )
        val b = RuntimeConfig(
            source = "https://b.example.com/c.json",
            spider = "./b.jar",
            sites = listOf(
                RuntimeSite("k", "B", 0, "https://b.example.com/api"),
                RuntimeSite("k2", "B2", 0, "https://b.example.com/api"),
            ),
            flags = listOf("HD", "4K"),
        )
        val merged = RuntimeConfigLoader.merge(listOf(a, b))
        assertEquals(2, merged.sites.size)
        assertEquals("A", merged.site("k")?.name)
        assertEquals("./a.jar", merged.spider)
        assertEquals(listOf("4K", "HD"), merged.flags)
        assertEquals("https://a.example.com/c.json", merged.source)
    }

    @Test
    fun `未加载时 API 仍可用且返回空配置而不崩`() {
        val t = FakeTransport()
        val cfg = TvBoxRuntimeContext.invoke("getConfig", emptyList(), t)
        assertTrue(cfg.ok)
        assertTrue(cfg.value is Map<*, *>)
        assertEquals(0, (cfg.value as Map<*, *>)["sites"].let { (it as List<*>).size })

        val sites = TvBoxRuntimeContext.invoke("getSites", emptyList(), t)
        assertTrue(sites.ok)
        assertEquals(0, (sites.value as List<*>).size)

        val req = TvBoxRuntimeContext.invoke("req", listOf("https://x.example.com/"), t)
        assertTrue(req.ok)
        assertEquals("ok", req.value)
        assertEquals("text", t.last("text")?.name)
    }

    @Test
    fun `配置读取的异常路径全部收敛成 failure 或空值`() {
        val t = FakeTransport()
        TvBoxRuntimeContext.loadText(rawConfig, source)

        assertFalse(TvBoxRuntimeContext.invoke("getSite", emptyList(), t).ok)
        assertNull(TvBoxRuntimeContext.invoke("getSite", listOf("不存在"), t).value)
        assertFalse(TvBoxRuntimeContext.invoke("getParse", emptyList(), t).ok)
        assertNull(TvBoxRuntimeContext.invoke("getParse", listOf("不存在"), t).value)
        assertFalse(TvBoxRuntimeContext.invoke("no_such_api", emptyList(), t).ok)
        assertFalse(TvBoxRuntimeContext.invoke("req", emptyList(), t).ok)
        // set 允许省略 value（写成空串），属于刻意保留的宽松行为
        assertTrue(TvBoxRuntimeContext.invoke("set", listOf("k"), t).ok)
        assertEquals("", t.kv["k"])
    }

    @Test
    fun `selfTest 覆盖全链路且没有失败项`() {
        val result = TvBoxRuntimeContext.selfTest(FakeTransport())
        assertFalse("自检结果：$result", result.contains("✗"))
        assertTrue(result.contains("上下文加载"))
        assertTrue(result.contains("配置读取"))
        assertTrue(result.contains("播放头解析"))
        assertTrue(result.contains("反爬判定"))
        assertTrue(result.contains("JS 解密"))
        assertTrue(result.contains("XHR 拦截"))
        assertTrue(result.contains("异常收敛"))
    }

    @Test
    fun `snapshot 记录代数与最近一次拦截判定`() {
        TvBoxRuntimeContext.loadText(rawConfig, source)
        val gen = TvBoxRuntimeContext.snapshot().generation
        assertTrue(gen >= 1)
        val verdict = AntiBot.inspect(403, "text/html", "Just a moment...", emptyMap())
        TvBoxRuntimeContext.noteChallenge(verdict)
        assertNotNull(TvBoxRuntimeContext.snapshot().lastVerdict)
        assertEquals(ChallengeType.CLOUDFLARE, TvBoxRuntimeContext.snapshot().lastVerdict?.type)
        assertTrue(TvBoxRuntimeContext.describe().contains("CLOUDFLARE"))
        assertEquals(gen, TvBoxRuntimeContext.snapshot().generation)
    }

    @Test
    fun `toJson 与 site 查询保持字段完整`() {
        TvBoxRuntimeContext.loadText(rawConfig, source)
        val cfg = TvBoxRuntimeContext.current()
        val map = RuntimeJson.readMap(cfg.toJson())!!
        assertEquals("A采集", ((map["sites"] as List<*>)[0] as Map<*, *>)["name"])
        assertEquals("P1", ((map["parses"] as List<*>)[0] as Map<*, *>)["name"])
        assertEquals("sid=1", map["cookie"])
        // origin 只到 host[:port]，与播放 CDN 的 Referer 约定一致
        assertEquals("https://sub.example.com/", cfg.origin())
        assertEquals("https://c.example.com:8080/", cfg.origin("https://c.example.com:8080/x/y"))
        assertEquals("", cfg.origin("not a url"))
    }
}
