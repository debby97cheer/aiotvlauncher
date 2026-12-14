package com.aiotvlauncher.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardRevivalTest {

    @Test
    fun componentListHelpers_preserveOtherServicesAndNormalizeShortClassName() {
        val meFull = "com.aiotvlauncher/com.aiotvlauncher.service.HomeGuardService"
        val meShort = "com.aiotvlauncher/.service.HomeGuardService"
        val other = "com.example.tool/com.example.tool.HelperService"

        assertTrue(GuardRevival.containsComponent("$other:$meShort", meFull))
        assertFalse(GuardRevival.containsComponent(other, meFull))

        val appended = GuardRevival.appendComponent(other, meFull)
        assertEquals("$other:$meFull", appended)
        val deduped = GuardRevival.appendComponent("$other:$meShort", meFull)
        assertEquals("重复追加不应产生重复项", 2, deduped.split(':').size)
        assertTrue(GuardRevival.containsComponent(deduped, meFull))

        val removed = GuardRevival.removeComponent("$other:$meShort", meFull)
        assertEquals(other, removed)
    }

    @Test
    fun matchesVendorLauncher_recognizesXiaomiCoocaaHisenseAndNeverMatchesSelf() {
        val self = "com.aiotvlauncher"
        assertTrue(HomeGuardService.matchesVendorLauncher("com.mitv.tvhome", "com.mitv.tvhome.MainActivity", self, emptySet()))
        assertTrue(HomeGuardService.matchesVendorLauncher("com.mitv.tvhome", "com.mitv.tvhome.BootActivity", self, emptySet()))
        assertTrue(HomeGuardService.matchesVendorLauncher("com.jamdeo.tv.vod", "", self, emptySet()))
        assertTrue(HomeGuardService.matchesVendorLauncher("com.tianci.movieplatform", "", self, emptySet()))
        assertTrue(HomeGuardService.matchesVendorLauncher("com.custom.launcher", "", self, setOf("com.custom.launcher")))
        assertTrue(HomeGuardService.matchesVendorLauncher("com.jmgo.launcher", "", self, emptySet()))
        assertFalse(HomeGuardService.matchesVendorLauncher(self, "com.aiotvlauncher.MainActivity", self, setOf(self)))
        assertFalse(HomeGuardService.matchesVendorLauncher("com.bilibili.tv", "com.bilibili.tv.MainActivity", self, emptySet()))
    }

    @Test
    fun shouldPullAfterHomeRemoved_pullsOnXiaomiTaskClearAndSkipsWhenThirdPartyAppOpens() {
        val self = "com.aiotvlauncher"
        // 小米任务中心清空后无新窗口事件：窗口停留在任务中心或空白 → 必须拉回
        assertTrue(
            HomeGuardService.shouldPullAfterHomeRemoved(
                beforePkg = "com.xiaomi.mitv.systemui",
                nowPkg = "com.xiaomi.mitv.systemui",
                selfPkg = self,
                dynamicHomes = emptySet(),
            )
        )
        // 清空后系统发出 PatchWall 原厂桌面窗口事件 → 仍应拉回
        assertTrue(
            HomeGuardService.shouldPullAfterHomeRemoved(
                beforePkg = "com.xiaomi.mitv.systemui",
                nowPkg = "com.mitv.tvhome",
                selfPkg = self,
                dynamicHomes = emptySet(),
            )
        )
        // 用户从任务中心切去了其他真实第三方 App → 不拉回
        assertFalse(
            HomeGuardService.shouldPullAfterHomeRemoved(
                beforePkg = "com.xiaomi.mitv.systemui",
                nowPkg = "com.bilibili.tv",
                selfPkg = self,
                dynamicHomes = emptySet(),
            )
        )
        // 窗口切到系统 UI（任务中心浮层本身）→ 仍应拉回
        assertTrue(
            HomeGuardService.shouldPullAfterHomeRemoved(
                beforePkg = self,
                nowPkg = "com.xiaomi.mitv.systemui",
                selfPkg = self,
                dynamicHomes = emptySet(),
            )
        )
    }

    @Test
    fun isSetupHome_ignoresFirmwareUpgradeSetupAboveZeroPriority() {
        // 同步 Aerial v2.27 #1916/#1917：Sony 固件升级向导以 priority > 0 临时注册 HOME，不能当成厂商桌面拦截
        assertTrue(
            HomeGuardService.isSetupHome(
                priority = 6,
                packageName = "com.sony.dtv.osat.setting",
                activityName = "com.sony.dtv.osat.setting.UpgradeSetupActivity",
            )
        )
        assertTrue(
            HomeGuardService.isSetupHome(
                priority = 1,
                packageName = "com.android.provision",
                activityName = "com.android.provision.DefaultActivity",
            )
        )
        // priority == 0 的普通桌面不被排除
        assertFalse(
            HomeGuardService.isSetupHome(
                priority = 0,
                packageName = "com.android.provision",
                activityName = "com.android.provision.DefaultActivity",
            )
        )
        assertFalse(
            HomeGuardService.isSetupHome(
                priority = 6,
                packageName = "com.mitv.tvhome",
                activityName = "com.mitv.tvhome.MainActivity",
            )
        )
    }

    @Test
    fun allowStockLauncherTemporarily_setsFutureDeadline() {
        val before = System.currentTimeMillis()
        HomeGuardService.allowStockLauncherTemporarily(15_000L)
        assertTrue(HomeGuardService.stockLauncherAllowedUntil >= before + 14_000L)
        HomeGuardService.allowStockLauncherTemporarily(0L)
    }
}
