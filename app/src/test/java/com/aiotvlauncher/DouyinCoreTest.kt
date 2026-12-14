package com.aiotvlauncher

import com.aiotvlauncher.data.douyin.DouyinApi
import com.aiotvlauncher.data.douyin.DouyinBitRate
import com.aiotvlauncher.data.douyin.DouyinCookie
import com.aiotvlauncher.data.douyin.DouyinDecoderStrategy
import com.aiotvlauncher.data.douyin.DouyinLiveRoom
import com.aiotvlauncher.data.douyin.DouyinMediaCache
import com.aiotvlauncher.data.douyin.DouyinSigner
import com.aiotvlauncher.data.douyin.DouyinVideo
import com.aiotvlauncher.data.douyin.DouyinVideoQuality
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinCoreTest {

    @Test
    fun signerProducesDeterministicValidABogus() {
        val signer = DouyinSigner(
            currentTimeMillis = { 1_700_000_000_000L },
            randomPrefix = { 1234 },
            randomDelay = { 5 },
        )
        val sig1 = signer.sign("GET", linkedMapOf("aid" to "6383", "count" to "20"))
        val sig2 = signer.sign("GET", linkedMapOf("aid" to "6383", "count" to "20"))
        assertEquals(sig1, sig2)
        assertTrue("a_bogus should be non-empty", sig1.length >= 60)
        assertEquals(0, sig1.length % 4)
    }

    @Test
    fun cookieParseRedactsToStringAndDetectsAuth() {
        val guest = DouyinCookie.parse("ttwid=abc123; msToken=xyz789")
        assertFalse(guest.isEmpty)
        assertFalse(guest.isAuthenticated)
        assertEquals("DouyinCookie([REDACTED])", guest.toString())

        val authed = DouyinCookie.parse("Cookie: \"ttwid=abc; sessionid=deadbeef123456\"")
        assertTrue(authed.isAuthenticated)
        assertEquals("deadbeef123456", authed.getValue("sessionid"))
    }

    @Test
    fun playbackSelectorsPreferH264AndHttpsHlsLive() {
        val video = DouyinVideo(
            videoId = "7300001",
            description = "测试视频",
            coverUrl = "https://p3.douyinpic.com/a.jpg",
            width = 1920,
            height = 1080,
            bitRates = listOf(
                DouyinBitRate(
                    gearName = "normal_1080_0",
                    height = 1080,
                    h264Urls = listOf("https://v26-web.douyinvod.com/h264_1080.mp4"),
                    hevcUrls = listOf("https://v26-web.douyinvod.com/hevc_1080.mp4"),
                ),
                DouyinBitRate(
                    gearName = "normal_720_0",
                    height = 720,
                    h264Urls = listOf("https://v26-web.douyinvod.com/h264_720.mp4"),
                ),
            ),
        )
        assertTrue(video.isLandscape)
        val urls1080 = DouyinApi.selectVideoUrls(video, DouyinVideoQuality.P1080, DouyinDecoderStrategy.H264_FIRST)
        assertEquals("https://v26-web.douyinvod.com/h264_1080.mp4", urls1080.first())
        val urls720 = DouyinApi.selectVideoUrls(video, DouyinVideoQuality.P720, DouyinDecoderStrategy.FORCE_H264)
        assertEquals("https://v26-web.douyinvod.com/h264_720.mp4", urls720.first())
        assertFalse(urls720.any { it.contains("hevc") })

        val room = DouyinLiveRoom(
            roomId = "9001",
            title = "直播测试",
            hlsStreams = mapOf("FULL_HD1" to "http://pull-hls-l1.douyincdn.com/live/stream.m3u8"),
            flvStreams = mapOf("FULL_HD1" to "http://pull-flv-l1.douyincdn.com/live/stream.flv"),
        )
        val liveUrls = DouyinApi.selectLiveUrls(room, DouyinVideoQuality.P1080)
        assertEquals("https://pull-hls-l1.douyincdn.com/live/stream.m3u8", liveUrls.first())
        assertTrue(liveUrls.any { it.endsWith(".flv") })
    }

    @Test
    fun streamDataSourceTrustedDomainAndDirectCdnOrdering() {
        assertTrue(com.aiotvlauncher.data.douyin.DouyinStreamDataSource.isTrustedDouyinHost("v26-web.douyinvod.com"))
        assertTrue(com.aiotvlauncher.data.douyin.DouyinStreamDataSource.isTrustedDouyinHost("www.douyin.com"))
        assertFalse(com.aiotvlauncher.data.douyin.DouyinStreamDataSource.isTrustedDouyinHost("edge.thirdparty-cdn.net"))
        assertEquals(1048576L, com.aiotvlauncher.data.douyin.DouyinStreamDataSource.parseContentRangeSize("bytes */1048576"))

        val video = DouyinVideo(
            videoId = "7300002",
            description = "CDN 优选测试",
            coverUrl = "",
            defaultUrls = listOf(
                "http://v26-web.douyinvod.com/direct.mp4",
                "https://www.douyin.com/aweme/v1/play/?video_id=abc",
                "https://cdn.example.com/music.mp3",
            ),
        )
        val urls = DouyinApi.selectVideoUrls(video, DouyinVideoQuality.AUTO, DouyinDecoderStrategy.H264_FIRST)
        assertEquals("https://www.douyin.com/aweme/v1/play/?video_id=abc", urls.first())
        assertFalse(urls.any { it.endsWith(".mp3") })
        assertTrue(urls.any { it == "https://v26-web.douyinvod.com/direct.mp4" })
    }

    @Test
    fun decodeRecommendationsAndSearchResponses() {
        val raw = JSONObject(
            """
            {
              "has_more": 1,
              "aweme_list": [
                {
                  "aweme_id": "1001",
                  "desc": "测试推荐",
                  "aweme_type": 0,
                  "video": {
                    "width": 1280,
                    "height": 720,
                    "duration": 15000,
                    "play_addr_h264": {"url_list": ["https://v26-web.douyinvod.com/1001.mp4"]},
                    "cover": {"url_list": ["https://p3.douyinpic.com/1001.jpg"]}
                  },
                  "author": {"uid": "u1", "sec_uid": "sec1", "nickname": "作者A"},
                  "statistics": {"digg_count": 12345}
                }
              ]
            }
            """.trimIndent()
        )
        val page = DouyinApi.decodeRecommendations(raw, 1L)
        assertEquals(1, page.items.size)
        assertEquals("1001", page.items.first().videoId)
        assertEquals("作者A", page.items.first().author?.nickname)
        assertEquals(2L, page.nextCursor)
        assertTrue(page.hasMore)
    }

    @Test
    fun parsePublicLiveRoomsFromRscHtmlAndNormalizeCacheKey() {
        val innerPayload = """{"data":[{"room":{"id_str":"7714945377085999926","title":"免登热门测试房","user_count_str":"1.2万","cover":{"url_list":["https://p3.douyinpic.com/live.jpg"]},"owner":{"id_str":"u9","nickname":"主播甲"},"stream_url":{"hls_pull_url_map":{"FULL_HD1":"http://pull-hls-e1.douyincdn.com/stage/s1/playlist.m3u8?wsSecret=aaa"},"flv_pull_url":{"FULL_HD1":"http://pull-flv-e1.douyincdn.com/stage/s1.flv?wsSecret=bbb"}}}}]}"""
        // 模拟 live.douyin.com 真实 350KB+ 超大 RSC 数据块，确保线性扫描绝不触发正则栈溢出
        val pad = "x".repeat(350_000)
        val escaped = JSONObject.quote("""{"pad":"$pad","body":$innerPayload}""")
        val fakeHtml = """<html><script>self.__pace_f.push([1,$escaped])</script></html>"""
        val rooms = DouyinApi.parsePublicLiveRoomsFromHtml(fakeHtml)
        assertEquals(1, rooms.size)
        assertEquals("7714945377085999926", rooms.first().roomId)
        assertEquals("免登热门测试房", rooms.first().title)
        assertEquals("主播甲", rooms.first().owner?.nickname)
        val urls = DouyinApi.selectLiveUrls(rooms.first(), DouyinVideoQuality.P1080)
        assertTrue(urls.first().startsWith("https://pull-hls-e1.douyincdn.com/"))

        val k1 = DouyinMediaCache.normalizeCacheKey(
            "https://v26-web.douyinvod.com/0123456789abcdef0123456789abcdef/66aa1122/video/tos/a.mp4?x-expires=111&x-signature=sig1&br=1080",
        )
        val k2 = DouyinMediaCache.normalizeCacheKey(
            "https://v26-web.douyinvod.com/fedcba9876543210fedcba9876543210/77bb2233/video/tos/a.mp4?x-expires=999&x-signature=sig2&br=1080",
        )
        assertEquals(k1, k2)
    }
}
