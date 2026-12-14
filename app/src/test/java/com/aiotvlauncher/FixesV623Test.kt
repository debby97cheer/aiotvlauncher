package com.aiotvlauncher

import com.aiotvlauncher.data.anime.AnimeSettings
import com.aiotvlauncher.data.anime.BangumiApi
import com.aiotvlauncher.data.anime.BangumiMirrorRepo
import com.aiotvlauncher.data.providers.LiveChannel
import com.aiotvlauncher.data.providers.WeboxLiveRef
import com.aiotvlauncher.data.webox.WeboxScript
import com.lagradost.cloudstream3.utils.JsUnpacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FixesV623Test {

    @Test
    fun `JsUnpacker extracts payload and words from correct regex groups`() {
        val packed = "eval(function(p,a,c,k,e,d){return p}('0 1=\"2://3.4/5.6\";',7,7,'var|url|https|demo|tv|play|m3u8'.split('|'),0,{}))"
        val unpacked = JsUnpacker(packed).unpack()
        assertNotNull(unpacked)
        assertEquals("var url=\"https://demo.tv/play.m3u8\";", unpacked)
    }

    @Test
    fun `WeboxScript detects WBXJS1 encrypted enc container cleanly`() {
        val f = File("央视频原生-0.2.4.webox.enc")
        val s = WeboxScript.parse(f, "WBXJS1.AS4KKBSBx_tmAr-QNV8Peyks6cauKqmtPl07")
        assertFalse(s.ok)
        assertEquals("央视频原生-0.2.4", s.name)
        assertEquals("WBXJS1", s.version)
        assertTrue(s.error.orEmpty().contains("WBXJS1"))
    }

    @Test
    fun `WeboxScript classifies live script for Live tab integration`() {
        val f = File("央视频原生.webox.js")
        val src = """
            WeBox.define({
              id: "dev.webox.yangshipin",
              name: "央视频原生",
              version: "0.2.4",
              api: "1.3",
              category: "live",
              list(ctx, req) { return { items: [{ id: "cctv1", title: "CCTV-1", kind: "live" }] }; },
              play(ctx, req) { return { url: "https://example.com/live.m3u8" }; }
            });
        """.trimIndent()
        val s = WeboxScript.parse(f, src)
        assertTrue(s.ok)
        assertTrue(s.isLive)
        assertEquals("dev.webox.yangshipin", s.id)
    }

    @Test
    fun `LiveChannel with WeboxLiveRef reports hasPlayableSource`() {
        val ch = LiveChannel(
            name = "CCTV-1 综合",
            group = "央视频原生",
            logo = null,
            urls = emptyList(),
            source = "WeBox · 央视频原生",
            weboxRef = WeboxLiveRef("dev.webox.yangshipin", "cctv1"),
        )
        assertTrue(ch.hasPlayableSource)
    }

    @Test
    fun `BangumiApi parses direct Bilibili PGC timeline, rank, index, and detail`() {
        val tlJson = """{"code":0,"result":[{"day_of_week":5,"episodes":[{"season_id":324706,"title":"测试新番","pub_index":"第12话","pub_time":"20:00","cover":"http://i0.hdslb.com/a.jpg"}]}]}"""
        val days = BangumiApi.parseBiliTimelineJson(tlJson)
        assertEquals(7, days.size)
        val fri = days.first { it.weekday == 5 }
        assertEquals(1, fri.items.size)
        assertEquals(-324706, fri.items.first().id)
        assertEquals("https://i0.hdslb.com/a.jpg", fri.items.first().cover)

        val rankJson = """{"code":0,"result":{"list":[{"season_id":33415,"title":"名侦探柯南","rating":"8.8分","rank":1,"cover":"http://i0.hdslb.com/b.png","new_ep":{"index_show":"更新至第1281话"}}]}}"""
        val rank = BangumiApi.parseBiliRankJson(rankJson)
        assertEquals(1, rank.size)
        assertEquals(8.8, rank.first().score, 0.01)
        assertEquals(-33415, rank.first().id)

        val indexJson = """{"code":0,"data":{"list":[{"season_id":38157,"title":"银魂","index_show":"全200话","score":"9.9","cover":"http://i0.hdslb.com/c.png"}]}}"""
        val idx = BangumiApi.parseBiliIndexJson(indexJson)
        assertEquals(1, idx.size)
        assertEquals(9.9, idx.first().score, 0.01)

        val detailJson = """{"code":0,"result":{"season_id":45861,"title":"测试番剧","cover":"http://i0.hdslb.com/d.jpg","evaluate":"简介正文","rating":{"score":9.6,"count":1200},"styles":["奇幻","治愈"],"episodes":[{"id":101,"title":"1","show_title":"第1话","long_title":"启程","duration":1440000}],"seasons":[{"season_id":45861,"season_title":"第一季"},{"season_id":45862,"season_title":"第二季","cover":"http://i0.hdslb.com/e.jpg"}]}}"""
        val detail = BangumiApi.parseBiliDetailJson(detailJson)
        assertEquals(-45861, detail.subject.id)
        assertEquals(9.6, detail.subject.score, 0.01)
        assertEquals(1, detail.episodes.size)
        assertEquals(1, detail.relations.size)
        assertEquals(-45862, detail.relations.first().id)
    }

    @Test
    fun `BangumiMirrorRepo parses izuko-tv mirrors json and rewrites cover urls`() {
        val raw = """{"_comment":"test","mirrors":["bangumi.lat","https://bangumi.vip/","bad host"]}"""
        val roots = BangumiMirrorRepo.parseMirrorsJson(raw)
        assertEquals(listOf("bangumi.lat", "bangumi.vip"), roots)

        val fx = BangumiMirrorRepo.buildEndpoint("fxbgm.tv")!!
        assertEquals("https://fxbgm.tv/p1", fx.p1Base)
        assertEquals("https://fxbgm.tv", fx.v0Base)
        assertEquals("lain.fxbgm.tv", fx.imageHost)
        assertFalse(fx.useProxy)

        val lat = BangumiMirrorRepo.buildEndpoint("bangumi.lat")!!
        assertEquals("https://next.bangumi.lat/p1", lat.p1Base)
        assertEquals("https://api.bangumi.lat", lat.v0Base)
        assertEquals("lain.bangumi.lat", lat.imageHost)

        val rewritten = BangumiMirrorRepo.rewriteImageUrl(
            "http://lain.bgm.tv/pic/cover/c/1c/b4/390200_Z9jPp.jpg",
            "lain.fxbgm.tv",
        )
        assertEquals("https://lain.fxbgm.tv/pic/cover/c/1c/b4/390200_Z9jPp.jpg", rewritten)
    }

    @Test
    fun `BangumiApi routes official first with proxy and mirrors first without proxy`() {
        val withProxy = BangumiApi.candidateEndpoints(
            mode = AnimeSettings.DataSourceMode.AUTO,
            hasProxyOrVpn = true,
            customMirror = "",
        )
        assertTrue(withProxy.isNotEmpty())
        assertEquals("official", withProxy.first().id)
        assertTrue(withProxy.any { it.id == "fxbgm.tv" })

        val noProxy = BangumiApi.candidateEndpoints(
            mode = AnimeSettings.DataSourceMode.AUTO,
            hasProxyOrVpn = false,
            customMirror = "",
        )
        assertTrue(noProxy.isNotEmpty())
        assertEquals("fxbgm.tv", noProxy.first().id)
        assertFalse(noProxy.any { it.id == "official" })
        assertTrue(BangumiApi.allowBiliFallback(AnimeSettings.DataSourceMode.AUTO))

        assertTrue(
            BangumiApi.candidateEndpoints(
                mode = AnimeSettings.DataSourceMode.DIRECT_CN,
                hasProxyOrVpn = true,
            ).isEmpty(),
        )
        assertFalse(BangumiApi.allowBiliFallback(AnimeSettings.DataSourceMode.BANGUMI))
    }

    @Test
    fun `BangumiApi parses v0 calendar array with mirror cover rewrite and v0 rating object`() {
        val v0Cal = """[{"weekday":{"id":1},"items":[{"id":390200,"name":"TestJP","name_cn":"测试番","air_date":"2026-10-05","rank":123,"rating":{"score":7.5,"total":20,"count":{"10":2,"9":1,"8":3,"7":4,"6":5,"5":2,"4":1,"3":1,"2":0,"1":1}},"images":{"common":"http://lain.bgm.tv/pic/cover/c/a.jpg","large":"http://lain.bgm.tv/pic/cover/l/a.jpg"}}]}]"""
        val days = BangumiApi.parseCalendarJson(v0Cal, imageHost = "lain.fxbgm.tv")
        assertEquals(1, days.size)
        val subj = days.first().items.first()
        assertEquals(390200, subj.id)
        assertEquals("测试番", subj.displayTitle)
        assertEquals(123, subj.rank)
        assertEquals(10, subj.ratingCounts.size)
        assertEquals(2, subj.ratingCounts[9])
        assertEquals("https://lain.fxbgm.tv/pic/cover/c/a.jpg", subj.cover)
        assertEquals("https://lain.fxbgm.tv/pic/cover/l/a.jpg", subj.coverLarge)
    }
}
