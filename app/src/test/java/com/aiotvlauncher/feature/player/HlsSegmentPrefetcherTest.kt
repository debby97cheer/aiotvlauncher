package com.aiotvlauncher.feature.player

import com.aiotvlauncher.data.net.PlaybackHttp
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class HlsSegmentPrefetcherTest {

    @Test
    fun parseVodMediaPlaylist_resolvesRelativeRootAndAbsoluteUrls() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            seg_000.ts
            #EXTINF:6.0,
            /cdn/seg_001.ts?token=abc
            #EXTINF:5.5,
            https://edge2.example.com/seg_002.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val segs = HlsSegmentPrefetcher.parseVodMediaPlaylist(
            "https://cdn1.example.com/movie/2026/index.m3u8?k=1",
            m3u8,
        )
        assertNotNull(segs)
        assertEquals(
            listOf(
                "https://cdn1.example.com/movie/2026/seg_000.ts",
                "https://cdn1.example.com/cdn/seg_001.ts?token=abc",
                "https://edge2.example.com/seg_002.ts",
            ),
            segs,
        )
    }

    @Test
    fun parseVodMediaPlaylist_ignoresMasterLiveAndByteRangePlaylists() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080
            1080p/index.m3u8
        """.trimIndent()
        assertNull(HlsSegmentPrefetcher.parseVodMediaPlaylist("https://a.com/master.m3u8", master))

        val liveShort = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            live1.ts
            #EXTINF:4.0,
            live2.ts
            #EXTINF:4.0,
            live3.ts
        """.trimIndent()
        assertNull(HlsSegmentPrefetcher.parseVodMediaPlaylist("https://a.com/live.m3u8", liveShort))

        val byteRange = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100000@0
            init.mp4
            #EXT-X-ENDLIST
        """.trimIndent()
        assertNull(HlsSegmentPrefetcher.parseVodMediaPlaylist("https://a.com/br.m3u8", byteRange))
    }

    @Test
    fun concurrentPrefetch_cachesAheadAndTransfersBytesWithoutDuplicateFetches() {
        val hitsByUrl = ConcurrentHashMap<String, AtomicInteger>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                hitsByUrl.computeIfAbsent(url) { AtomicInteger(0) }.incrementAndGet()
                val bodyBytes = "SEG:$url".repeat(32).toByteArray()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyBytes.toResponseBody())
                    .build()
            }
            .build()

        val meter = PlayerTransferMeter()
        val prefetcher = HlsSegmentPrefetcher(
            clientProvider = { client },
            headersProvider = { mapOf("Referer" to "https://player.example.com/") },
            transferMeter = meter,
            maxCacheBytes = 4L * 1024 * 1024,
            prefetchAhead = 3,
            enabledProvider = { true },
        )
        try {
            val playlist = buildString {
                appendLine("#EXTM3U")
                for (i in 0..5) {
                    appendLine("#EXTINF:5.0,")
                    appendLine("seg_$i.ts")
                }
                appendLine("#EXT-X-ENDLIST")
            }
            prefetcher.onPlaylistLoaded("https://vod.example.com/hls/index.m3u8", playlist)
            assertEquals(3, prefetcher.activeWindowSize())

            // 第 0 片触发后台预读 1/2/3
            val seg0Url = "https://vod.example.com/hls/seg_0.ts"
            assertEquals(0, prefetcher.indexOfSegment(seg0Url))
            assertNull(prefetcher.acquireOrSchedule(seg0Url, 0))

            // 稍等预读落盘，第 1/2/3 片应直接命中内存（或复用在途）且网络层只请求一次
            val seg1Url = "https://vod.example.com/hls/seg_1.ts"
            val seg2Url = "https://vod.example.com/hls/seg_2.ts"
            val seg1 = prefetcher.acquireOrSchedule(seg1Url, 1)
            val seg2 = prefetcher.acquireOrSchedule(seg2Url, 2)
            assertNotNull(seg1)
            assertNotNull(seg2)
            assertTrue(String(seg1!!.bytes).startsWith("SEG:$seg1Url"))
            assertTrue(String(seg2!!.bytes).startsWith("SEG:$seg2Url"))
            assertEquals(1, hitsByUrl[seg1Url]?.get())
            assertEquals(1, hitsByUrl[seg2Url]?.get())
            assertTrue(meter.totalBytes() > 0L)
            assertFalse(prefetcher.isCircuitOpen())
        } finally {
            prefetcher.release()
        }
    }

    @Test
    fun rateLimitCircuitBreaker_opensAfterConsecutive429() {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .body("rate limited".toByteArray().toResponseBody())
                    .build()
            }
            .build()

        val prefetcher = HlsSegmentPrefetcher(
            clientProvider = { client },
            headersProvider = { emptyMap() },
            transferMeter = PlayerTransferMeter(),
            maxCacheBytes = 2L * 1024 * 1024,
            prefetchAhead = 3,
            enabledProvider = { true },
        )
        try {
            val playlist = buildString {
                appendLine("#EXTM3U")
                for (i in 0..4) {
                    appendLine("#EXTINF:5.0,")
                    appendLine("seg_$i.ts")
                }
                appendLine("#EXT-X-ENDLIST")
            }
            prefetcher.onPlaylistLoaded("https://strict.example.com/index.m3u8", playlist)
            prefetcher.acquireOrSchedule("https://strict.example.com/seg_0.ts", 0)
            val deadline = System.currentTimeMillis() + 3_000L
            while (!prefetcher.isCircuitOpen() && System.currentTimeMillis() < deadline) {
                Thread.sleep(30)
            }
            assertTrue("连续 429 应自动触发熔断关闭预读", prefetcher.isCircuitOpen())
            assertEquals(0, prefetcher.activeWindowSize())
        } finally {
            prefetcher.release()
        }
    }

    @Test
    fun domesticCdnHints_classifyCommonCmsVideoHostsAsDomestic() {
        assertEquals(
            PlaybackHttp.StreamRegion.DOMESTIC,
            PlaybackHttp.classifyStream("https://v.cdnlz19.com/20260101/abc/index.m3u8"),
        )
        assertEquals(
            PlaybackHttp.StreamRegion.DOMESTIC,
            PlaybackHttp.classifyStream("https://hd.ijycnd.com/play/123/index.m3u8"),
        )
        assertEquals(
            PlaybackHttp.StreamRegion.DOMESTIC,
            PlaybackHttp.classifyStream("https://vip.ffzy-online6.com/2026/index.m3u8"),
        )
        assertEquals(
            PlaybackHttp.StreamRegion.OVERSEAS,
            PlaybackHttp.classifyStream("https://s5.maxstream.org/hls/index.m3u8"),
        )
    }

    @Test
    fun resolvePrefetchConfig_respectsUserBufferPolicyEvenOnLowEndTv() {
        val speedLow = HlsSegmentPrefetcher.resolvePrefetchConfig(
            com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.SPEED,
            lowEndDevice = true,
        )
        val balancedLow = HlsSegmentPrefetcher.resolvePrefetchConfig(
            com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.BALANCED,
            lowEndDevice = true,
        )
        val qualityLow = HlsSegmentPrefetcher.resolvePrefetchConfig(
            com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.QUALITY,
            lowEndDevice = true,
        )
        assertEquals(2, speedLow.first)
        assertEquals(3, balancedLow.first)
        assertEquals(4, qualityLow.first)
        assertTrue(speedLow.second < balancedLow.second && balancedLow.second < qualityLow.second)

        val qualityHigh = HlsSegmentPrefetcher.resolvePrefetchConfig(
            com.aiotvlauncher.data.prefs.PlayerPrefs.BufferPolicy.QUALITY,
            lowEndDevice = false,
        )
        assertEquals(4, qualityHigh.first)
        assertTrue(qualityLow.second < qualityHigh.second)
    }
}
