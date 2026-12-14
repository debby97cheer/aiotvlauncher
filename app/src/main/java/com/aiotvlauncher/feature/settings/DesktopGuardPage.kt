package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aiotvlauncher.data.desktop.DesktopTakeover
import com.aiotvlauncher.data.desktop.LauncherSetup
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette

/**
 * 桌面守护（A 路线）：把本应用变成电视的默认桌面，并在被厂商桌面抢走时切回来。
 *
 * 三件事都在这一页说清楚：
 * 1. **设为默认桌面** —— HOME 声明已在清单里，这里走 RoleManager（Android 10+ 一键授权）/
 *    系统「主屏幕」设置两层降级；
 * 2. **桌面守护（无障碍）** —— 前台窗口变成别的桌面就切回本应用。服务在
 *    `service/HomeGuardService.kt`，`canRetrieveWindowContent=false`，不读屏、不监听通知；
 * 3. **开机自启** —— 作为 HOME，系统开机会自己拉起；`BootReceiver` 只负责落「开机打开某个应用」的标记。
 *
 * 状态每次回到前台都重读（onResume），因为用户是去系统设置里改完再回来的。
 */
@Composable
fun DesktopGuardPage(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isHome = remember(tick) { LauncherSetup.isDefaultHome(context) }
    val currentHome = remember(tick) {
        LauncherSetup.currentHomePackage(context)?.let { pkg ->
            runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(pkg, 0)
                ).toString()
            }.getOrDefault(pkg)
        }
    }
    val guard = remember(tick) { LauncherSetup.isGuardEnabled(context) }
    val guardBound = remember(tick) { com.aiotvlauncher.service.HomeGuardService.isRunning }
    val usageOk = remember(tick) { com.aiotvlauncher.service.GuardRevival.hasUsageStats(context) }
    val notifRevivalOk = remember(tick) { com.aiotvlauncher.service.GuardRevival.isNotificationListenerEnabled(context) }
    val syncRevivalOk = remember(tick) { com.aiotvlauncher.service.GuardRevival.isSyncAccountReady(context) }
    val secureOk = remember(tick) { com.aiotvlauncher.service.GuardRevival.hasSecureSettings(context) }
    val candidates = remember(tick) { LauncherSetup.homeCandidates(context) }
    // 谁在抢桌面。只显示「本应用守护开没开」是不够的：
    // 用户明明已经开了守护，却还是被弹回旧桌面，真正的原因是**对方**的守护在跑。
    val rivals = remember(tick) { DesktopTakeover.rivals(context) }
    val blockers = rivals.filter { it.guardOn }
    val aerialInstalled = remember(tick) {
        DesktopTakeover.isInstalled(context, DesktopTakeover.AERIAL_PKG)
    }

    // 注意：外层（SettingsScreen）已经套了 verticalScroll，这里**不能再套一层**，
    // 嵌套滚动会让高度无界、整页崩掉（3.0 的音乐源页踩过）。
    Column(modifier.fillMaxWidth().padding(end = 16.dp, bottom = 24.dp)) {
        SectionLabel("设为电视桌面")
        SettingRow(
            label = "当前默认桌面",
            value = if (isHome) "aiotv 桌面（本应用）"
            else (currentHome ?: "系统自带桌面 / 未设置"),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GuardButton(if (isHome) "已是默认桌面" else "设为默认桌面") {
                if (isHome) {
                    notice = "已经是默认桌面"
                } else {
                    notice = when (LauncherSetup.requestDefaultHome(context)) {
                        "role" -> "已弹出系统授权框，请选择「aiotv 桌面」"
                        "home-settings" -> "已打开系统的「主屏幕」设置"
                        "settings" -> "已打开系统设置，请到「默认应用」里选择"
                        else -> "请按主页键，在弹框里选择 aiotv 桌面并选「始终」"
                    }
                }
                tick++
            }
            GuardButton("刷新状态") { tick++ }
        }

        // ───── 接管状态：默认桌面 + 己方守护 + 对方守护，三者一起看才算数 ─────
        Spacer(Modifier.height(16.dp))
        SectionLabel("接管状态")
        SettingRow(
            label = "下一步",
            value = DesktopTakeover.summary(context, isHome, guard),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GuardButton(if (isHome && guard && blockers.isEmpty()) "重新检查" else "一键接管") {
                // 顺序不能反：对方守护还在时，先设默认桌面也会立刻被它夺回。
                when {
                    blockers.isNotEmpty() -> {
                        LauncherSetup.openAccessibilitySettings(context)
                        notice = "先关掉「${blockers.first().label}」的无障碍服务，回来后点「刷新状态」"
                    }
                    !isHome -> {
                        notice = when (LauncherSetup.requestDefaultHome(context)) {
                            "role" -> "已弹出系统授权框，请选择「aiotv 桌面」"
                            "home-settings" -> "已打开系统的「主屏幕」设置"
                            "settings" -> "已打开系统设置，请到「默认应用」里选择"
                            else -> "请按主页键，在弹框里选择 aiotv 桌面并选「始终」"
                        }
                        tick++
                    }
                    !guard -> {
                        LauncherSetup.openAccessibilitySettings(context)
                        notice = "在无障碍列表里打开「aiotv 桌面守护」"
                    }
                    else -> {
                        tick++
                        notice = "已接管：默认桌面与守护都就绪"
                    }
                }
            }
            GuardButton("刷新状态") { tick++ }
        }
        if (blockers.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            SettingRow(
                label = "正在抢占的守护",
                value = blockers.joinToString("、") { "${it.label}（${it.guards.joinToString("/")}）" },
            )
            Caption("请先在系统无障碍中关闭对方守护。")
        }

        Spacer(Modifier.height(16.dp))
        SectionLabel("无障碍守护")
        SettingRow(
            label = "桌面守护（无障碍 + 拦 Home 键）",
            value = when {
                guardBound -> "运行中（flagDefault · 按键过滤 capabilities=8 · 0ms）"
                guard -> "已开启但未绑定（可点下方重绑或重启一次）"
                else -> "未开启"
            },
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GuardButton(if (guard) "去无障碍设置" else "去开启守护") {
                if (!guard && secureOk && com.aiotvlauncher.service.GuardRevival.ensureAccessibilityEnabled(context)) {
                    notice = "已通过 WRITE_SECURE_SETTINGS 自动写回开启「aiotv 桌面守护」"
                    tick++
                } else {
                    LauncherSetup.openAccessibilitySettings(context)
                    notice = "在列表里找到「aiotv 桌面守护」并打开"
                }
            }
            if (secureOk && guard && !guardBound) {
                GuardButton("尝试重绑") {
                    com.aiotvlauncher.service.GuardRevival.rebindIfStalled(context)
                    notice = "已触发无障碍服务重绑，1 秒后点「刷新状态」查看"
                }
            }
            GuardButton("刷新状态") { tick++ }
        }

        Spacer(Modifier.height(12.dp))
        SettingRow(
            label = "用量统计兜底（老小米/海信）",
            value = if (usageOk) "已授权（可识别隐藏式 PatchWall/聚好看）" else "未授权（Android 6 老小米建议开启）",
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GuardButton(if (usageOk) "用量统计已就绪" else "去开启用量统计") {
                if (usageOk) {
                    notice = "已具备 PACKAGE_USAGE_STATS 权限"
                } else {
                    com.aiotvlauncher.service.GuardRevival.openUsageAccessSettings(context)
                    notice = "请在「使用情况访问权限」里允许 NextTV，或通过 ADB 执行 appops 授权"
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        SettingRow(
            label = "待机防杀复活三件套",
            value = "通知监听：${if (notifRevivalOk) "已开" else "未开"} · 同步复活：${if (syncRevivalOk) "已注册" else "未注册"}",
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GuardButton(if (notifRevivalOk && syncRevivalOk) "复活三件套已就绪" else "开启防杀复活") {
                val syncOk = com.aiotvlauncher.service.GuardRevival.ensureSyncRevival(context)
                val notifOk = if (secureOk) {
                    com.aiotvlauncher.service.GuardRevival.ensureNotificationListenerEnabled(context)
                } else notifRevivalOk
                if (notifOk) {
                    notice = "后台防杀复活已就绪（通知监听=已开，同步复活=${if (syncOk) "已注册" else "待解锁"}）"
                } else {
                    com.aiotvlauncher.service.GuardRevival.openNotificationListenerSettings(context)
                    notice = "同步复活已注册；若需通知监听复活，请在系统页允许「aiotv 桌面守护」（绝不读通知内容）"
                }
                tick++
            }
        }
        Caption(
            "ADB 一步授权（小米/国产电视推荐）：\n" +
                "adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS\n" +
                "adb shell appops set ${context.packageName} GET_USAGE_STATS allow"
        )
        if (candidates.size > 1) {
            Spacer(Modifier.height(10.dp))
            SettingRow(
                label = "设备上的桌面应用",
                value = candidates.joinToString("、") { it.first },
            )
        }

        Spacer(Modifier.height(16.dp))
        SectionLabel("开机与 ADB")
        SettingRow(
            label = "开机自启",
            value = if (isHome) "作为默认桌面，系统开机即拉起" else "成为默认桌面后生效",
        )
        val adbWritable = com.aiotvlauncher.service.AdbGuard.hasWritePermission(context)
        SettingRow(
            label = "ADB 调试通道",
            value = com.aiotvlauncher.service.AdbGuard.status
                ?: run {
                    val (a, w) = com.aiotvlauncher.service.AdbGuard.snapshot(context)
                    "adb=${if (a) "开" else "关"} · adb_wifi=${if (w) "开" else "关"}" + if (adbWritable) "（自动保活）" else ""
                },
        )

        if (aerialInstalled) {
            Spacer(Modifier.height(14.dp))
            GuardButton("回退到 Aerial 桌面") {
                notice = if (DesktopTakeover.launch(context, DesktopTakeover.AERIAL_PKG)) {
                    "已切到 Aerial"
                } else {
                    "打开 Aerial 失败"
                }
            }
        }

        notice?.let {
            Spacer(Modifier.height(14.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .padding(horizontal = 18.dp, vertical = 14.dp)
            ) {
                BasicText(
                    it,
                    style = androidx.compose.ui.text.TextStyle(
                        color = Palette.Accent,
                        fontSize = 13.sp,
                    ),
                )
            }
        }
    }
}

@Composable
private fun GuardButton(label: String, onClick: () -> Unit) {
    FocusableTile(
        corner = 12.dp,
        focusedScale = 1.02f,
        baseColor = Palette.Glass,
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Box(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
            BasicText(
                label,
                style = androidx.compose.ui.text.TextStyle(
                    color = Palette.TextPrimary,
                    fontSize = 14.sp,
                ),
            )
        }
    }
}
