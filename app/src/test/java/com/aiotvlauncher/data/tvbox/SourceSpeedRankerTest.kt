package com.aiotvlauncher.data.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSpeedRankerTest {

    @Test
    fun parseBestMasterVariant_picksHighestResolutionThenBandwidth() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160
            /hls/4k/index.m3u8
        """.trimIndent()

        val best = SourceSpeedRanker.parseBestMasterVariant(
            "https://cdn.example.com/movie/master.m3u8",
            master,
        )
        assertNotNull(best)
        assertEquals(2160, best!!.first)
        assertEquals(12_000_000L, best.second)
        assertEquals("https://cdn.example.com/hls/4k/index.m3u8", best.third)
    }

    @Test
    fun computeScore_prefersFast4kOverFast1080p_butFast1080pOverStuttering4k() {
        val fast4k = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "4K原画",
            metrics = SourceSpeedRanker.ProbeMetrics(
                reachable = true,
                heightPx = 2160,
                throughputKBps = 3_600,
                ttfbMs = 120,
            ),
            wasProbed = true,
        )
        val fast1080 = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "1080P蓝光",
            metrics = SourceSpeedRanker.ProbeMetrics(
                reachable = true,
                heightPx = 1080,
                throughputKBps = 4_000,
                ttfbMs = 100,
            ),
            wasProbed = true,
        )
        val slow4k = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "4K原画",
            metrics = SourceSpeedRanker.ProbeMetrics(
                reachable = true,
                heightPx = 2160,
                throughputKBps = 220,
                ttfbMs = 1_100,
            ),
            wasProbed = true,
        )
        assertTrue("流畅 4K 应高于流畅 1080P ($fast4k vs $fast1080)", fast4k > fast1080)
        assertTrue("流畅 1080P 应高于卡顿 4K ($fast1080 vs $slow4k)", fast1080 > slow4k)
    }

    @Test
    fun computeScore_penalizesCamripAndDeadStreams() {
        val fastCam = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "TC抢先版",
            metrics = SourceSpeedRanker.ProbeMetrics(
                reachable = true,
                throughputKBps = 5_000,
                ttfbMs = 80,
            ),
            wasProbed = true,
        )
        val normalHd = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "HD中字",
            metrics = SourceSpeedRanker.ProbeMetrics(
                reachable = true,
                throughputKBps = 2_000,
                ttfbMs = 180,
            ),
            wasProbed = true,
        )
        val deadStream = SourceSpeedRanker.computeScore(
            isStream = true,
            labelHint = "4K蓝光",
            metrics = SourceSpeedRanker.ProbeMetrics(reachable = false),
            wasProbed = true,
        )
        val webPage = SourceSpeedRanker.computeScore(
            isStream = false,
            labelHint = "1080P",
            metrics = SourceSpeedRanker.ProbeMetrics(reachable = false),
            wasProbed = false,
        )
        assertTrue("高清正片应高于枪版 TC ($normalHd vs $fastCam)", normalHd > fastCam)
        assertTrue("实测可播源应高于失效源 ($fastCam vs $deadStream)", fastCam > deadStream)
        assertTrue("失效流仍高于非直链网页 ($deadStream vs $webPage)", deadStream > webPage)
    }

    @Test
    fun probeMetrics_formatsCompactQualityAndSpeedBadge() {
        val m1 = SourceSpeedRanker.ProbeMetrics(
            reachable = true,
            heightPx = 2160,
            throughputKBps = 4_608,
            ttfbMs = 110,
        )
        assertEquals("4K · 4.5MB/s", m1.badge())

        val m2 = SourceSpeedRanker.ProbeMetrics(
            reachable = true,
            throughputKBps = 780,
            ttfbMs = 200,
            qualityLabel = "1080P",
        )
        assertEquals("1080P · 780KB/s", m2.badge())
    }
}
