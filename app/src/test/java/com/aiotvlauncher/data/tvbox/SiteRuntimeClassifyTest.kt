package com.aiotvlauncher.data.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 站点运行时分类的行为锁定测试。
 *
 * 分类是 5.7.9 之后整个「哪些站能用」的唯一口径：站点列表的标签、点击行为、
 * 全局搜索是否收录、以及 jar 匹配的范围，全都读它。判错一个分支就会出现
 * 「采集站显示缺类名」或者「脚本站被当成 jar 站反复重试」这类假故障，
 * 所以这里用**真实订阅**做回归，而不是只测几个手写的样例。
 *
 * 样本 `tvbox_sites_sample.tsv` 来自一份 171 个站点的流行订阅，
 * 每行 `key \t name \t type \t api`。它同时覆盖了四种容易判错的形态：
 *
 *  - `type=3` 但 api 是 `api.php`（采集站被写成 jar 站）；
 *  - `type=4` 但 api 是 `api.php`（同理，旧判定会整条丢掉）；
 *  - `api` 是 `?.py` 的 drpy 源；
 *  - `api` 以 `/api.php` 结尾的采集站（天真地按 `.php` 后缀判会误判成 PHP 脚本源）。
 */
class SiteRuntimeClassifyTest {

    private fun samples(): List<Triple<String, Int, String>> {
        val text = javaClass.classLoader!!.getResourceAsStream("tvbox_sites_sample.tsv")!!
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        return text.lineSequence()
            .filter { it.isNotBlank() }
            .map { line ->
                val p = line.split('\t')
                Triple(p[1], p[2].toInt(), p.getOrElse(3) { "" })
            }
            .toList()
    }

    @Test
    fun `采集接口优先于 php 后缀`() {
        // 采集站地址本身就以 api.php 结尾，先判后缀会把它错判成「PHP 脚本源」
        assertEquals(SiteRuntimeKind.CMS, classifySite(1, "https://so.yinpai.xyz/api.php"))
        assertEquals(SiteRuntimeKind.CMS, classifySite(1, "https://x.com/api.php/provide/vod/"))
        assertEquals(SiteRuntimeKind.CMS, classifySite(3, "https://x.com/api.php/provide/vod/?ac=list"))
        // 真正的 php 脚本源仍然要判成 PHP
        assertEquals(SiteRuntimeKind.PHP, classifySite(4, "https://x.com/jubaba.php"))
        assertEquals(SiteRuntimeKind.PHP, classifySite(4, "https://818.serv00.net/cj/cjjh.php"))
    }

    @Test
    fun `spider 前缀与脚本后缀`() {
        assertEquals(SiteRuntimeKind.JAR, classifySite(3, "csp_XBPQ"))
        assertEquals(SiteRuntimeKind.JAR, classifySite(1, "class:com.github.catvod.spider.XBPQ"))
        assertEquals(SiteRuntimeKind.JAR, classifySite(3, "com.github.catvod.spider.Wogg"))
        assertEquals(SiteRuntimeKind.JAR, classifySite(3, "Wogg"))
        assertEquals(SiteRuntimeKind.PY, classifySite(3, "https://x.com/a/b.py"))
        assertEquals(SiteRuntimeKind.JS, classifySite(4, "https://x.com/a/b.js"))
        // 带 query 的脚本地址也要认
        assertEquals(SiteRuntimeKind.JS, classifySite(3, "https://x.com/a.js?t=1"))
    }

    @Test
    fun `type 与 api 冲突时以 api 为准`() {
        // 订阅里最常见的错配：写着 type 3/4，实际给的是采集接口
        assertEquals(SiteRuntimeKind.CMS, classifySite(3, "https://a.com/api.php/provide/vod/"))
        assertEquals(SiteRuntimeKind.CMS, classifySite(4, "https://a.com/api.php"))
        // 普通 http 且没有脚本特征：type 4 按脚本语义处理，其余按采集尽力尝试
        assertEquals(SiteRuntimeKind.JS, classifySite(4, "https://newtv.ggff.net/jubaba"))
        assertEquals(SiteRuntimeKind.CMS, classifySite(1, "https://newtv.ggff.net/api"))
    }

    @Test
    fun `空值与垃圾值不抛异常`() {
        assertEquals(SiteRuntimeKind.UNKNOWN, classifySite(0, ""))
        assertEquals(SiteRuntimeKind.UNKNOWN, classifySite(3, "   "))
        assertEquals(SiteRuntimeKind.UNKNOWN, classifySite(9, "ftp://x/y"))
    }

    @Test
    fun `真实订阅里没有站点被判成未知`() {
        val unknown = samples().filter { classifySite(it.second, it.third) == SiteRuntimeKind.UNKNOWN }
        assertTrue("不该有未知分类：$unknown", unknown.isEmpty())
    }

    @Test
    fun `真实订阅的分布符合预期`() {
        val rows = samples()
        val byKind = rows.groupingBy { classifySite(it.second, it.third) }.eachCount()
        println("分类分布：$byKind（共 ${rows.size} 个站点）")

        // 关键回归：采集站必须被认出来。旧判定（type==0）在这份订阅里是 0 个，
        // 而真实数量是 25 个——这正是「采集源一直显示缺类名」的根因。
        val cms = byKind[SiteRuntimeKind.CMS] ?: 0
        assertTrue("采集站至少 25 个，实际 $cms", cms >= 25)

        // jar 站：csp_ 前缀的 64 个全部要认到
        val jar = byKind[SiteRuntimeKind.JAR] ?: 0
        assertTrue("jar 站至少 64 个，实际 $jar", jar >= 64)

        // 脚本站：.py 44 + .js 27 + .php 若干，合计不少于 71
        val script = (byKind[SiteRuntimeKind.PY] ?: 0) +
            (byKind[SiteRuntimeKind.JS] ?: 0) +
            (byKind[SiteRuntimeKind.PHP] ?: 0)
        assertTrue("脚本站至少 71 个，实际 $script", script >= 71)

        assertEquals("四类相加必须等于站点总数", rows.size, cms + jar + script)
    }

    @Test
    fun `具名站点分类正确`() {
        val rows = samples()
        fun kindOf(name: String): SiteRuntimeKind? =
            rows.firstOrNull { it.first == name }?.let { classifySite(it.second, it.third) }

        // 站点 jar 里的 csp_ 类
        assertEquals(SiteRuntimeKind.JAR, kindOf("枫叶电影"))
        // drpy 的 py 源：api 是 `.../红果.py`
        assertEquals(SiteRuntimeKind.PY, kindOf("红果"))
    }

    @Test
    fun `所有采集接口形态的站点都不会被误判`() {
        val rows = samples().filter {
            val a = it.third.lowercase()
            a.startsWith("http") && (a.contains("api.php") || a.contains("provide/vod"))
        }
        assertTrue("样本里应当有采集站，否则这条测试没有意义", rows.size >= 20)
        val wrong = rows.filter { classifySite(it.second, it.third) != SiteRuntimeKind.CMS }
            .map { "${it.first} → ${classifySite(it.second, it.third)}" }
        assertTrue("采集接口被误判：$wrong", wrong.isEmpty())
    }

    @Test
    fun `脚本站与采集站互斥且不可当作 jar 站`() {
        val site = TvBoxSite(
            key = "t", name = "测试", type = 3,
            api = "https://x.com/a.py", searchable = true, quickSearch = false,
            filterable = false, ext = null, jar = null,
        )
        assertTrue(site.isScript)
        assertFalse(site.isJar)
        assertFalse(site.isDirect)
        assertEquals("py", site.kindLabel)

        val cms = site.copy(api = "https://x.com/api.php/provide/vod/")
        assertTrue(cms.isDirect)
        assertFalse(cms.isScript)
        assertFalse(cms.isJar)
        assertEquals("采集", cms.kindLabel)
    }
}
