package com.aiotvlauncher.data.desktop

import com.aiotvlauncher.data.providers.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DesktopMusicPrefsTest {

    @Before
    fun setUp() {
        DesktopMusicPrefs.chooseVisible(true)
        DesktopMusicPrefs.choosePos(DesktopMusicPrefs.WidgetPos.BESIDE_CLOCK)
        DesktopMusicPrefs.chooseStep(16)
        DesktopMusicPrefs.resetOffset()
    }

    @Test
    fun clampOffset_clampsOutOfRangeAndNonFiniteValues() {
        assertEquals(0f to 0f, DesktopMusicPrefs.clampOffset(Float.NaN, Float.POSITIVE_INFINITY))
        assertEquals(
            DesktopMusicPrefs.OFFSET_MAX_X to -DesktopMusicPrefs.OFFSET_MAX_Y,
            DesktopMusicPrefs.clampOffset(9999f, -9999f),
        )
        assertEquals(120f to -48f, DesktopMusicPrefs.clampOffset(120f, -48f))
    }

    @Test
    fun activeLyricIndex_matchesCurrentPositionAccurately() {
        assertEquals(-1, DesktopMusicPrefs.activeLyricIndex(emptyList(), 5_000L))
        val lines = listOf(
            LyricLine(1_000L, "第一句歌词"),
            LyricLine(5_000L, "第二句歌词"),
            LyricLine(10_000L, "第三句歌词"),
        )
        assertEquals(0, DesktopMusicPrefs.activeLyricIndex(lines, 0L))
        assertEquals(0, DesktopMusicPrefs.activeLyricIndex(lines, 1_000L))
        assertEquals(0, DesktopMusicPrefs.activeLyricIndex(lines, 4_999L))
        assertEquals(1, DesktopMusicPrefs.activeLyricIndex(lines, 5_000L))
        assertEquals(1, DesktopMusicPrefs.activeLyricIndex(lines, 9_999L))
        assertEquals(2, DesktopMusicPrefs.activeLyricIndex(lines, 10_000L))
        assertEquals(2, DesktopMusicPrefs.activeLyricIndex(lines, 99_000L))
    }

    @Test
    fun formatTime_handlesZeroAndMultiMinuteDurations() {
        assertEquals("0:00", DesktopMusicPrefs.formatTime(-500L))
        assertEquals("0:00", DesktopMusicPrefs.formatTime(0L))
        assertEquals("0:09", DesktopMusicPrefs.formatTime(9_400L))
        assertEquals("3:45", DesktopMusicPrefs.formatTime(225_000L))
    }

    @Test
    fun widgetPosAndMovement_nudgeDragRestoreAndHide() {
        assertEquals(DesktopMusicPrefs.WidgetPos.BESIDE_CLOCK, DesktopMusicPrefs.WidgetPos.of(null))
        assertEquals(DesktopMusicPrefs.WidgetPos.BOTTOM_RIGHT, DesktopMusicPrefs.WidgetPos.of("bottom_right"))

        DesktopMusicPrefs.chooseStep(32)
        DesktopMusicPrefs.nudge(1, -2)
        assertEquals(32f, DesktopMusicPrefs.offsetX, 0.001f)
        assertEquals(-64f, DesktopMusicPrefs.offsetY, 0.001f)

        DesktopMusicPrefs.dragBy(10.5f, 14.5f)
        assertEquals(42.5f, DesktopMusicPrefs.offsetX, 0.001f)
        assertEquals(-49.5f, DesktopMusicPrefs.offsetY, 0.001f)

        // 切换基准位置自动清零偏移
        DesktopMusicPrefs.choosePos(DesktopMusicPrefs.WidgetPos.TOP_RIGHT)
        assertEquals(DesktopMusicPrefs.WidgetPos.TOP_RIGHT, DesktopMusicPrefs.pos)
        assertEquals(0f, DesktopMusicPrefs.offsetX, 0.001f)
        assertEquals(0f, DesktopMusicPrefs.offsetY, 0.001f)

        // 原地撤销恢复偏移
        DesktopMusicPrefs.restoreOffset(-24f, 40f)
        assertEquals(-24f, DesktopMusicPrefs.offsetX, 0.001f)
        assertEquals(40f, DesktopMusicPrefs.offsetY, 0.001f)

        // 显隐切换
        DesktopMusicPrefs.chooseVisible(false)
        assertFalse(DesktopMusicPrefs.visible)
        DesktopMusicPrefs.chooseVisible(true)
        assertTrue(DesktopMusicPrefs.visible)
    }
}
