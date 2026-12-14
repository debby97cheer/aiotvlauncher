package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 真机诊断报告与自检的状态安全性。 */
class RuntimeDiagnosticsTest {

    @Before
    fun setUp() {
        TvBoxRuntimeContext.reset()
        XhrInterceptor.reset()
    }

    private val userConfig = """
{
  "spider": "./spider.jar",
  "sites": [{"key":"mine","name":"我的采集","type":0,"api":"https://mine.example.com/api.php/provide/vod"}],
  "parses": [{"name":"我的解析","type":3,"url":""}],
  "flags": ["qiyi"],
}
"""

    @Test
    fun `selfTest 跑完把用户配置原样恢复`() {
        TvBoxRuntimeContext.loadText(userConfig, "https://mine.example.com/tvbox/c.json")
        val before = TvBoxRuntimeContext.snapshot()
        val result = TvBoxRuntimeContext.selfTest(FakeTransport())
        assertFalse(result.contains("✗"))

        val after = TvBoxRuntimeContext.snapshot()
        assertEquals(before.generation, after.generation)
        assertEquals("我的采集", after.config.site("mine")?.name)
        assertEquals("https://mine.example.com/tvbox/spider.jar", after.config.spider)
        assertEquals(before.config.raw, after.config.raw)
        assertTrue(before.report.ok && after.report.ok)
    }

    @Test
    fun `诊断报告包含七个段落且不联网`() {
        TvBoxRuntimeContext.loadText(userConfig, "https://mine.example.com/tvbox/c.json")
        val report = TvBoxRuntimeContext.diagnostics(
            transport = TvBoxRuntimeDiagnostics.NoopHostTransport,
            appVersion = "5.7.5",
            device = "TV Box / Android 11",
            autoParseWebPage = true,
            parseAvailable = true,
            parseCount = 1,
        )
        listOf(
            "NextTV TVBox 运行时诊断", "5.7.5", "TV Box / Android 11",
            "[1] 上下文", "[2] 宿主 API", "[3] 配置", "[4] 播放头 / 自动解析网页线路",
            "[5] 反爬 / XHR 拦截 / JS 解密", "[6] 全链路自检", "[7] 真机建议核对",
            "已开启", "解析服务: 1 个", "12000ms", "关键 API 齐全", "我的采集",
        ).forEach { assertTrue("缺少 $it", report.contains(it)) }
        assertFalse("诊断自检有失败项", report.contains("✗"))
        assertTrue(report.lines().size > 25)
    }

    @Test
    fun `未加载上下文时诊断也能生成且如实标注`() {
        val report = TvBoxRuntimeDiagnostics.report()
        assertTrue(report.contains("未加载"))
        assertTrue(report.contains("[7] 真机建议核对"))
        assertFalse(report.contains("✗"))
        assertTrue(TvBoxRuntimeContext.current().sites.isEmpty())
    }

    @Test
    fun `NoopHostTransport 不发任何网络请求`() {
        val t = TvBoxRuntimeDiagnostics.NoopHostTransport
        assertEquals("", t.text("https://x.example.com/", null))
        assertEquals("", t.proxy("https://x.example.com/a.m3u8", null))
        assertEquals("", t.resolve("https://x.example.com/play", "qiyi"))
        assertTrue(t.kvSet("k", "v"))
        assertEquals("", t.kvGet("k"))
    }
}
