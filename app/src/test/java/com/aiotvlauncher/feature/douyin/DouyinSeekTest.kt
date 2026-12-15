package com.aiotvlauncher.feature.douyin

import org.junit.Assert.assertEquals
import org.junit.Test

class DouyinSeekTest {

    @Test
    fun singleRightAndLeftSeek_movesByTenSecondsWithinDuration() {
        assertEquals(
            25_000L,
            computeDouyinKeySeekTarget(
                currentPosMs = 15_000L,
                durationMs = 60_000L,
                deltaMs = +10_000L,
                lastTargetMs = 0L,
                elapsedSinceLastMs = Long.MAX_VALUE,
            ),
        )
        assertEquals(
            5_000L,
            computeDouyinKeySeekTarget(
                currentPosMs = 15_000L,
                durationMs = 60_000L,
                deltaMs = -10_000L,
                lastTargetMs = 0L,
                elapsedSinceLastMs = Long.MAX_VALUE,
            ),
        )
    }

    @Test
    fun rapidRightPresses_accumulateFromPreviousTargetAndClampToDuration() {
        val first = computeDouyinKeySeekTarget(10_000L, 35_000L, +10_000L, 0L, Long.MAX_VALUE)
        val second = computeDouyinKeySeekTarget(10_000L, 35_000L, +10_000L, first, 180L)
        val third = computeDouyinKeySeekTarget(10_000L, 35_000L, +10_000L, second, 200L)

        assertEquals(20_000L, first)
        assertEquals(30_000L, second)
        assertEquals(35_000L, third)
    }

    @Test
    fun expiredWindow_resetsBaseToCurrentPositionAndClampsAtZero() {
        assertEquals(
            0L,
            computeDouyinKeySeekTarget(
                currentPosMs = 4_000L,
                durationMs = 60_000L,
                deltaMs = -10_000L,
                lastTargetMs = 50_000L,
                elapsedSinceLastMs = 1_200L,
            ),
        )
    }
}
