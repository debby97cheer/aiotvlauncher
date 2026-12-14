package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.tvbox.TvBoxConfigParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUserAgentTest {

    @Test
    fun parseM3u_inheritsSourceUserAgentAndHonorsPerChannelDirectives() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="央视",CCTV-1
            http://example.com/cctv1.m3u8
            #EXTINF:-1 group-title="卫视",湖南卫视
            #EXTVLCOPT:http-user-agent=VLC/3.0.20
            #EXTVLCOPT:http-referrer=https://ref.tv/
            http://example.com/hunan.m3u8
            #EXTINF:-1 group-title="测试" user-agent="AttrUA/2.0",浙江卫视
            http://example.com/zhejiang.m3u8
            #EXTINF:-1 group-title="测试",江苏卫视
            #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=KodiUA%2F1.0&Referer=https%3A%2F%2Fkodi.tv
            http://example.com/jiangsu.m3u8
            #EXTINF:-1 group-title="测试",东方卫视
            http://example.com/dongfang.m3u8|User-Agent=PipeUA/9.9&Referer=https://pipe.tv
        """.trimIndent()

        val channels = LiveRepository.parse(
            text = m3u,
            sourceName = "自定义直播源",
            defaultHeaders = mapOf("User-Agent" to "AptvPlayer/1.4.1"),
        )
        assertEquals(5, channels.size)

        // 1. 继承源级默认 User-Agent
        assertEquals("AptvPlayer/1.4.1", channels[0].headers["User-Agent"])
        assertEquals(listOf("http://example.com/cctv1.m3u8"), channels[0].urls)

        // 2. #EXTVLCOPT 覆盖源级 UA 且带 Referer
        assertEquals("VLC/3.0.20", channels[1].headers["User-Agent"])
        assertEquals("https://ref.tv/", channels[1].headers["Referer"])

        // 3. #EXTINF 内 user-agent 属性
        assertEquals("AttrUA/2.0", channels[2].headers["User-Agent"])

        // 4. #KODIPROP stream_headers（含 URL 编码解码）
        assertEquals("KodiUA/1.0", channels[3].headers["User-Agent"])
        assertEquals("https://kodi.tv", channels[3].headers["Referer"])

        // 5. URL 管道后缀 |User-Agent=... 自动剥离并写入 headers
        assertEquals(listOf("http://example.com/dongfang.m3u8"), channels[4].urls)
        assertEquals("PipeUA/9.9", channels[4].headers["User-Agent"])
        assertEquals("https://pipe.tv", channels[4].headers["Referer"])
    }

    @Test
    fun isDirectHlsMediaPlaylist_distinguishesSingleStreamFromIptvList() {
        val hlsMedia = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            seg_001.ts
        """.trimIndent()
        val hlsMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080
            index_1080p.m3u8
        """.trimIndent()
        val iptvM3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV-1
            http://example.com/cctv1.m3u8
        """.trimIndent()

        assertTrue(LiveRepository.isDirectHlsMediaPlaylist(hlsMedia))
        assertTrue(LiveRepository.isDirectHlsMediaPlaylist(hlsMaster))
        assertFalse(LiveRepository.isDirectHlsMediaPlaylist(iptvM3u))
    }

    @Test
    fun customLiveSources_serializeAndDeserializeRoundTrip() {
        val list = listOf(
            ProviderHub.CustomLiveSource("组播源", "http://192.168.1.2/live.m3u8", "okHttp/Mod-1.0.1"),
            ProviderHub.CustomLiveSource("默认UA源", "https://demo.tv/list.m3u", ""),
        )
        val json = ProviderHub.serializeCustomLives(list)
        val restored = ProviderHub.deserializeCustomLives(json)
        assertEquals(list, restored)
    }

    @Test
    fun tvBoxConfigParser_readsLiveUaField() {
        val cfg = TvBoxConfigParser.parse(
            """
            {
              "lives": [
                { "name": "央视", "url": "https://example.com/live.m3u", "ua": "okhttp/3.15" },
                { "name": "卫视", "url": "https://example.com/live2.m3u", "userAgent": "AptvPlayer/1.4.1" }
              ]
            }
            """.trimIndent()
        )
        assertEquals(2, cfg.lives.size)
        assertEquals("okhttp/3.15", cfg.lives[0].ua)
        assertEquals("AptvPlayer/1.4.1", cfg.lives[1].ua)
    }

    @Test
    fun customChannels_stayIsolatedInMergeAndGetDedicatedSidebarGroups() {
        val subCctv1 = LiveChannel(
            name = "CCTV-1",
            group = "央视",
            logo = null,
            urls = listOf("http://sub.example/broken.m3u8"),
            source = "影视订阅lives",
            isCustom = false,
        )
        val myA = LiveChannel(
            name = "CCTV-1",
            group = "央视",
            logo = null,
            urls = listOf("http://my-a.example/cctv1.m3u8"),
            source = "我家组播",
            headers = mapOf("User-Agent" to "AptvPlayer/1.4.1"),
            isCustom = true,
        )
        val myB = LiveChannel(
            name = "凤凰卫视",
            group = "港澳",
            logo = null,
            urls = listOf("http://my-b.example/phoenix.m3u8"),
            source = "备用M3U8",
            headers = mapOf("User-Agent" to "okhttp/3.15"),
            isCustom = true,
        )

        val merged = LiveRepository.merge(listOf(myA, myB, subCctv1))
        assertEquals("同名自定义频道与订阅频道必须隔离不混拼线路", 3, merged.size)
        val mergedCustomCctv1 = merged.first { it.isCustom && it.name == "CCTV-1" }
        assertEquals(listOf("http://my-a.example/cctv1.m3u8"), mergedCustomCctv1.urls)
        assertEquals("AptvPlayer/1.4.1", mergedCustomCctv1.headers["User-Agent"])
        assertTrue(LiveSpeedTester.probeKey(myA) != LiveSpeedTester.probeKey(subCctv1))

        val groups = LiveRepository.buildSidebarGroups(merged)
        assertEquals("全部", groups[0])
        assertEquals(LiveRepository.GROUP_CUSTOM_ALL, groups[1])
        assertTrue(groups.contains("${LiveRepository.CUSTOM_GROUP_PREFIX}我家组播"))
        assertTrue(groups.contains("${LiveRepository.CUSTOM_GROUP_PREFIX}备用M3U8"))

        val allCustom = LiveRepository.filterByGroup(merged, LiveRepository.GROUP_CUSTOM_ALL, emptyList())
        assertEquals(2, allCustom.size)
        assertTrue(allCustom.all { it.isCustom })

        val onlyA = LiveRepository.filterByGroup(merged, "${LiveRepository.CUSTOM_GROUP_PREFIX}我家组播", emptyList())
        assertEquals(1, onlyA.size)
        assertEquals("CCTV-1", onlyA.first().name)
        assertEquals("我家组播", onlyA.first().source)
    }
}
