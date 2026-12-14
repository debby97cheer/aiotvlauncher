package com.aiotvlauncher.data.providers

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LiveSpeedTesterTest {

    @After
    fun tearDown() {
        LiveSpeedTester.results.clear()
    }

    private fun ch(name: String, group: String = "央视", url: String = "https://cdn.example.com/$name.m3u8") =
        LiveChannel(name = name, group = group, logo = null, urls = listOf(url), source = "test")

    @Test
    fun selectTargets_skipsPreviouslyPlayableUnlessForced() {
        val c1 = ch("CCTV-1")
        val c2 = ch("CCTV-2")
        val c3 = ch("CCTV-3")

        LiveSpeedTester.results[LiveSpeedTester.probeKey(c1)] = LiveSpeedTester.ChannelResult(
            status = LiveSpeedTester.Status.PLAYABLE,
            bestLatencyMs = 120L,
            okCount = 1,
            totalCount = 1,
            sortedUrls = c1.urls,
            testedAtMs = 0L,
        )
        LiveSpeedTester.results[LiveSpeedTester.probeKey(c2)] = LiveSpeedTester.ChannelResult(
            status = LiveSpeedTester.Status.UNPLAYABLE,
            totalCount = 1,
            testedAtMs = 0L,
        )

        // 1) 默认增量测速：跳过 PLAYABLE(c1)，优先测完全未测的 c3
        val (incList, skipped1) = LiveSpeedTester.selectTargets(listOf(c1, c2, c3), forceRetest = false)
        assertEquals(1, skipped1)
        assertEquals(listOf("CCTV-3"), incList.map { it.name })

        // 2) 未测为 0 时（仅剩 c1=PLAYABLE, c2=UNPLAYABLE）：默认复测 UNPLAYABLE(c2)，仍跳过 PLAYABLE(c1)
        val (retryBad, skipped2) = LiveSpeedTester.selectTargets(listOf(c1, c2), forceRetest = false)
        assertEquals(1, skipped2)
        assertEquals(listOf("CCTV-2"), retryBad.map { it.name })

        // 3) onlyUntested（后台空闲自动测速）：已测过 c1/c2 时返回空，不白耗流量
        val (idleEmpty, _) = LiveSpeedTester.selectTargets(listOf(c1, c2), forceRetest = false, onlyUntested = true)
        assertTrue(idleEmpty.isEmpty())

        // 4) 手动「重测全部」：forceRetest=true 包含全部频道（含已测 PLAYABLE）
        val (forced, skippedForced) = LiveSpeedTester.selectTargets(listOf(c1, c2, c3), forceRetest = true)
        assertEquals(0, skippedForced)
        assertEquals(3, forced.size)
    }

    @Test
    fun diskCache_roundTripsPlayableAndUnplayableEntries() {
        val dir = Files.createTempDirectory("live_speed_cache_test").toFile()
        try {
            val file = File(dir, "live_speed_cache.json")
            val c1 = ch("CCTV-5", "体育", "https://fast.example.com/5.m3u8")
            val c2 = ch("CCTV-9", "纪录", "https://dead.example.com/9.m3u8")
            val snapshot = mapOf(
                LiveSpeedTester.probeKey(c1) to LiveSpeedTester.ChannelResult(
                    status = LiveSpeedTester.Status.PLAYABLE,
                    bestLatencyMs = 240L,
                    okCount = 1,
                    totalCount = 2,
                    sortedUrls = c1.urls,
                    testedAtMs = 0L,
                ),
                LiveSpeedTester.probeKey(c2) to LiveSpeedTester.ChannelResult(
                    status = LiveSpeedTester.Status.UNPLAYABLE,
                    okCount = 0,
                    totalCount = 1,
                    testedAtMs = 0L,
                ),
            )
            LiveSpeedTester.saveSnapshotToFile(file, snapshot)
            assertTrue(file.isFile)

            LiveSpeedTester.results.clear()
            LiveSpeedTester.loadFromDisk(file)
            val r1 = LiveSpeedTester.resultOf(c1)
            val r2 = LiveSpeedTester.resultOf(c2)
            assertEquals(LiveSpeedTester.Status.PLAYABLE, r1?.status)
            assertEquals(240L, r1?.bestLatencyMs)
            assertEquals(c1.urls, r1?.sortedUrls)
            assertEquals(LiveSpeedTester.Status.UNPLAYABLE, r2?.status)
        } finally {
            dir.deleteRecursively()
        }
    }
}
