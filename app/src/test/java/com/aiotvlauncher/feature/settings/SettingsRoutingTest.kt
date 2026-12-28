package com.aiotvlauncher.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsRoutingTest {

    @Test
    fun sidebarConsolidatedToEightCleanPages() {
        assertEquals(8, SettingsPage.entries.size)
    }

    @Test
    fun subTabsRespectHiddenGateLockState() {
        val lockedMedia = SettingsRouting.subTabsFor(SettingsPage.MEDIA_SOURCES, unlocked = false)
        assertEquals(listOf("sources"), lockedMedia.map { it.id })

        val unlockedMedia = SettingsRouting.subTabsFor(SettingsPage.MEDIA_SOURCES, unlocked = true)
        assertEquals(listOf("sources", "live", "drama", "providers", "extensions"), unlockedMedia.map { it.id })

        val lockedReader = SettingsRouting.subTabsFor(SettingsPage.READER_MUSIC, unlocked = false)
        assertEquals(listOf("reader"), lockedReader.map { it.id })

        val unlockedReader = SettingsRouting.subTabsFor(SettingsPage.READER_MUSIC, unlocked = true)
        assertEquals(listOf("reader", "music", "lnreader"), unlockedReader.map { it.id })
    }

    @Test
    fun resolveTarget_preservesAllLegacyDeepLinks() {
        // 已解锁时历史标签精准定位到对应大类与子页签
        assertEquals(SettingsPage.MEDIA_SOURCES to 1, SettingsRouting.resolveTarget("直播源", unlocked = true))
        assertEquals(SettingsPage.MEDIA_SOURCES to 3, SettingsRouting.resolveTarget("片源接入", unlocked = true))
        assertEquals(SettingsPage.READER_MUSIC to 1, SettingsRouting.resolveTarget("音乐源", unlocked = true))
        assertEquals(SettingsPage.PLAYBACK to 1, SettingsRouting.resolveTarget("实时翻译", unlocked = true))
        assertEquals(SettingsPage.APPEARANCE to 0, SettingsRouting.resolveTarget("功能插件", unlocked = true))
        assertEquals(SettingsPage.APPEARANCE to 2, SettingsRouting.resolveTarget("顶部导航", unlocked = true))
        assertEquals(SettingsPage.APPEARANCE to 3, SettingsRouting.resolveTarget("桌面守护", unlocked = true))
        assertEquals(SettingsPage.NETWORK_META to 1, SettingsRouting.resolveTarget("元数据", unlocked = true))
        assertEquals(SettingsPage.STORAGE_DIAG to 1, SettingsRouting.resolveTarget("诊断日志", unlocked = true))
        assertEquals(SettingsPage.ABOUT to 0, SettingsRouting.resolveTarget("关于与赞助", unlocked = true))

        // 未解锁时请求高级子页安全回落到基础影视源
        assertEquals(SettingsPage.MEDIA_SOURCES to 0, SettingsRouting.resolveTarget("直播源", unlocked = false))
        assertNull(SettingsRouting.resolveTarget("不存在的页面", unlocked = true))
    }
}
