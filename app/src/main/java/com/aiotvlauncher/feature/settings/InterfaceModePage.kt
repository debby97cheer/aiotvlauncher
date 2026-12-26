package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.prefs.SystemBarPrefs
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import com.aiotvlauncher.ui.theme.UiMode
import com.aiotvlauncher.ui.theme.UiModePrefs

/**
 * 设置 → 播放与界面 → 界面模式。
 *
 * 5.7.16：把原先「只能按屏宽自动分档」改成可手动覆盖。
 * 三档都走同一个 [UiModePrefs.mode]，[Metrics.compact] 是唯一读取点，
 * 所以点一下整 App（含本设置页自己）立即重组，不需要重启、不需要清数据。
 *
 * 设计上刻意不做成「手机/电视两套皮肤」：只是留白、列数、导航形态、弹窗密度
 * 的分档开关，内容源与功能权限完全不变 —— 用户在电视上选「手机界面」
 * 也能看到全部片源，不会出现"切个界面把订阅切没了"。
 */
@Composable
internal fun InterfaceModePage() {
    val context = LocalContext.current
    val selected = UiModePrefs.mode
    val compact = Metrics.compact()
    val widthDp = LocalConfiguration.current.screenWidthDp

    Column(Modifier.fillMaxWidth()) {
        // 手机 / 平板上系统状态栏会一直挂在顶部，画面被挤在中间。
        // 这一项按「本应用窗口」控制，随时能切回显示，不需要重启、不改动系统设置。
        SectionLabel("系统状态栏与壁纸透底")
        SettingRow(
            label = "系统状态栏 / 全屏显示",
            value = SystemBarPrefs.mode.label,
            onClick = { SystemBarPrefs.set(context, SystemBarPrefs.mode.next()) },
        )
        SettingRow(
            label = "使用系统壁纸透底（切壁纸若变黑请关闭）",
            value = if (SystemBarPrefs.wallpaperPassthrough) "已开启" else "已关闭（推荐）",
            onClick = {
                SystemBarPrefs.setWallpaperPassthrough(context, !SystemBarPrefs.wallpaperPassthrough)
            },
        )
        SettingRow(
            label = "右上角显示电量",
            value = if (SystemBarPrefs.showBattery) "已开启" else "已关闭",
            onClick = {
                SystemBarPrefs.setShowBattery(context, !SystemBarPrefs.showBattery)
            },
        )
        Spacer(Modifier.height(16.dp))

        SectionLabel("界面模式")
        Spacer(Modifier.height(4.dp))

        UiMode.entries.forEach { mode ->
            val isSelected = mode == selected
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                corner = 14.dp,
                focusedScale = 1.0f,
                baseColor = if (isSelected) Palette.Accent.copy(alpha = 0.16f) else Palette.Glass,
                focusedColor = Palette.GlassStrong,
                borderColor = if (isSelected) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = { UiModePrefs.set(context, mode) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            mode.label,
                            color = if (isSelected) Palette.Accent else Palette.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            mode.hint,
                            color = Palette.TextMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (isSelected) "● 已启用" else "○",
                        color = if (isSelected) Palette.Accent else Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        val perfSelected = com.aiotvlauncher.data.prefs.DevicePerf.mode
        val perfEffective = com.aiotvlauncher.data.prefs.DevicePerf.effectiveTier(context)
        val hwSummary = com.aiotvlauncher.data.prefs.DevicePerf.hardwareSummary(context)
        SectionLabel("性能与画质优化（按硬件自动分级）")
        Spacer(Modifier.height(4.dp))
        com.aiotvlauncher.data.prefs.PerfMode.entries.forEach { pm ->
            val isSel = pm == perfSelected
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                corner = 14.dp,
                focusedScale = 1.0f,
                baseColor = if (isSel) Palette.Accent.copy(alpha = 0.16f) else Palette.Glass,
                focusedColor = Palette.GlassStrong,
                borderColor = if (isSel) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = { com.aiotvlauncher.data.prefs.DevicePerf.set(context, pm) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            pm.label,
                            color = if (isSel) Palette.Accent else Palette.TextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            pm.hint,
                            color = Palette.TextMuted,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        if (isSel) "● 已启用" else "○",
                        color = if (isSel) Palette.Accent else Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            StatusItem("屏幕宽度", "${widthDp}dp")
            StatusItem("实际布局", if (compact) "手机布局" else "电视布局")
            StatusItem("设备硬件", hwSummary)
            StatusItem("性能档位", perfEffective.label)
        }
    }
}

@Composable
private fun StatusItem(label: String, value: String) {
    Column {
        Text(label, color = Palette.TextMuted, fontSize = 11.sp)
        Spacer(Modifier.height(3.dp))
        Text(value, color = Palette.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}
