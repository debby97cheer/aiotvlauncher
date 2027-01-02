package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.desktop.DesktopContinuePrefs
import com.aiotvlauncher.data.desktop.DesktopMusicPrefs
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.shell.HomeTab
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.aiotvlauncher.ui.theme.Palette

/**
 * 设置 → 顶部导航。
 *
 * ## 交互设计
 * 每一行是一个 Tab，行内有三个独立焦点目标：
 * ```
 * [✓ 应用]  [↑]  [↓]
 * ```
 * 为什么不把整行做成一个焦点、用左右键翻选项：TV 上「一行一个焦点 + 左右改值」只在
 * 选项少时好用（如开关）。这里每行有「显隐」和「位置」两个正交操作，
 * 拆成独立按钮后遥控器每次移动的目标明确，不会出现「想上移却把 Tab 关掉了」。
 *
 * ## 实时预览
 * `TopNavPrefs` 是 Compose 状态，这里的每次改动都会立刻让上方的顶栏重绘——
 * 用户在设置页就能直接看到效果，不需要退出再进。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TopNavPage() {
    // 读状态：TopNavPrefs 的字段是 mutableStateOf，读取即订阅
    val order = TopNavPrefs.order
    val hidden = TopNavPrefs.hidden
    // 被拒绝的操作提示（例如试图隐藏最后一个）
    var hint by remember { mutableStateOf<String?>(null) }

    SectionLabel("导航栏")
    Spacer(Modifier.height(6.dp))

    // 显示模式：始终显示 / 自动隐藏。
    // 以前这一行是"应用页导航栏 · 始终显示（按确认查看说明）"的死条目 —— 有焦点但
    // 按了只弹一句"不能关闭"，用户以为坏了。现在改成真正可切换的开关。
    val mode = TopNavPrefs.navMode
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = { TopNavPrefs.toggleNavMode() },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("导航栏显示模式", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    when (mode) {
                        TopNavPrefs.NavMode.ALWAYS ->
                            "始终显示 · 所有页面都常驻一排 Tab，随时可切"
                        TopNavPrefs.NavMode.AUTO ->
                            "自动隐藏 · 按任意键 / 屏幕向上滑 / 滚轮向上时出现，闲置 5 秒收起"
                        TopNavPrefs.NavMode.SCROLL ->
                            "滚动联动 · 向下浏览时自动收起，向上滚回顶部时再出现"
                    },
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                when (mode) {
                    TopNavPrefs.NavMode.ALWAYS -> "始终显示"
                    TopNavPrefs.NavMode.AUTO -> "自动隐藏"
                    TopNavPrefs.NavMode.SCROLL -> "滚动联动"
                },
                color = Palette.Accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(18.dp))

    // ── 启动默认页面：可指定打开 App 直接进入应用桌面、任意核心 Tab 或任意已安装的扩展插件 ──
    val startTarget = TopNavPrefs.startTarget
    val startupExtTabs = com.aiotvlauncher.data.plugin.FeaturePluginManager.activeExternalTabPairs()
    val startupCoreTabs = TopNavPrefs.visible
    val currentStartLabel = remember(startTarget, startupExtTabs, startupCoreTabs) {
        when {
            startTarget.isBlank() || startTarget == "tab:APPS" -> "应用（默认）"
            startTarget.startsWith("tab:") -> {
                val t = HomeTab.entries.firstOrNull { it.name == startTarget.removePrefix("tab:") }
                t?.label ?: "应用（默认）"
            }
            startTarget.startsWith("ext:") -> {
                val id = startTarget.removePrefix("ext:")
                startupExtTabs.firstOrNull { it.first == id }?.second?.let { "$it（扩展插件）" }
                    ?: "应用（目标插件未启用，已自动回落）"
            }
            else -> "应用（默认）"
        }
    }
    SectionLabel("启动默认页面（当前：$currentStartLabel）")
    Spacer(Modifier.height(4.dp))
    Text(
        "设置打开 App 时默认显示的首页，可直接指定任意已启用的扩展插件（如电视直播、B站、KTV 等）；进入后按遥控器主页键仍可回到应用桌面。",
        color = Palette.TextMuted,
        fontSize = 11.sp,
    )
    Spacer(Modifier.height(8.dp))
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        startupCoreTabs.forEach { tab ->
            val key = if (tab == HomeTab.APPS) "" else "tab:${tab.name}"
            val selected = if (tab == HomeTab.APPS) {
                startTarget.isBlank() || startTarget == "tab:APPS"
            } else {
                startTarget == key
            }
            FocusableTile(
                corner = 999.dp,
                focusedScale = 1.04f,
                baseColor = if (selected) Color(0x3322C55E) else Color(0x14FFFFFF),
                focusedColor = Palette.FocusGreenSoft,
                borderColor = if (selected) Palette.FocusGreen else Color.Transparent,
                focusedBorderColor = Palette.FocusGreen,
                onClick = {
                    TopNavPrefs.chooseStartTarget(key)
                    hint = "已将启动默认页面设为「${tab.label}」（下次打开 App 生效）"
                },
            ) {
                Text(
                    if (selected) "✓ ${tab.label}" else tab.label,
                    color = if (selected) Palette.FocusGreen else Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
        startupExtTabs.forEach { (extId, extLabel) ->
            val key = "ext:$extId"
            val selected = startTarget == key
            FocusableTile(
                corner = 999.dp,
                focusedScale = 1.04f,
                baseColor = if (selected) Color(0x3322C55E) else Color(0x14FFFFFF),
                focusedColor = Palette.FocusGreenSoft,
                borderColor = if (selected) Palette.FocusGreen else Color.Transparent,
                focusedBorderColor = Palette.FocusGreen,
                onClick = {
                    TopNavPrefs.chooseStartTarget(key)
                    hint = "已将启动默认页面设为扩展插件「$extLabel」（下次打开 App 自动进入）"
                },
            ) {
                Text(
                    if (selected) "✓ $extLabel" else extLabel,
                    color = if (selected) Palette.FocusGreen else Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
    Spacer(Modifier.height(18.dp))

    // ── **本项目定制**：导航栏位置，四角预设 + 步长 + 四方向微调 + 复位 ──
    SectionLabel("导航栏位置")
    Spacer(Modifier.height(6.dp))

    val pos = TopNavPrefs.navPos
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = TopNavPrefs.NavPos.entries
            TopNavPrefs.chooseNavPos(all[(all.indexOf(pos) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("基准位置", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    "切换基准角会清空微调；步长不受影响。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                when (pos) {
                    TopNavPrefs.NavPos.TOP_RIGHT -> "右上"
                    TopNavPrefs.NavPos.TOP_LEFT -> "左上"
                    TopNavPrefs.NavPos.BOTTOM_RIGHT -> "右下"
                    TopNavPrefs.NavPos.BOTTOM_LEFT -> "左下"
                },
                color = Palette.Accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(10.dp))

    val step = TopNavPrefs.navStep
    val stepTileFocus = remember { FocusRequester() }
    val nudgeLeftFocus = remember { FocusRequester() }
    val nudgeRightFocus = remember { FocusRequester() }
    val nudgeUpFocus = remember { FocusRequester() }
    val nudgeDownFocus = remember { FocusRequester() }
    val nudgeResetFocus = remember { FocusRequester() }
    val musicVisibleFocus = remember { FocusRequester() }
    val musicStepFocus = remember { FocusRequester() }
    val musicLeftFocus = remember { FocusRequester() }
    val musicRightFocus = remember { FocusRequester() }
    val musicUpFocus = remember { FocusRequester() }
    val musicDownFocus = remember { FocusRequester() }
    val musicResetFocus = remember { FocusRequester() }
    val continueVisibleFocus = remember { FocusRequester() }
    val continueStepFocus = remember { FocusRequester() }
    val continueLeftFocus = remember { FocusRequester() }
    val continueRightFocus = remember { FocusRequester() }
    val continueUpFocus = remember { FocusRequester() }
    val continueDownFocus = remember { FocusRequester() }
    val continueResetFocus = remember { FocusRequester() }
    val switchModeFocus = remember { FocusRequester() }
    var lastNudgeFocus by remember { mutableStateOf(nudgeLeftFocus) }
    var lastMusicNudgeFocus by remember { mutableStateOf(musicLeftFocus) }
    var lastContinueNudgeFocus by remember { mutableStateOf(continueLeftFocus) }

    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { down = lastNudgeFocus },
        focusRequester = stepTileFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = TopNavPrefs.NAV_STEPS
            TopNavPrefs.chooseNavStep(all[(all.indexOf(step) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("移动步长", color = Palette.TextPrimary, fontSize = 14.sp)
                Text("每按一次方向按钮，导航栏挪动的距离。", color = Palette.TextMuted, fontSize = 11.sp)
            }
            Text("$step 像素", color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
    Spacer(Modifier.height(10.dp))

    val cfgNow = androidx.compose.ui.platform.LocalConfiguration.current
    val navUsePortrait = com.aiotvlauncher.ui.theme.Metrics.compact() || (cfgNow.screenHeightDp > cfgNow.screenWidthDp)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArrowButton(
            label = "←",
            enabled = true,
            modifier = Modifier.focusProperties {
                right = nudgeRightFocus
                up = stepTileFocus
                down = musicVisibleFocus
            },
            focusRequester = nudgeLeftFocus,
            onFocused = { if (it) lastNudgeFocus = nudgeLeftFocus },
        ) { TopNavPrefs.nudgeNav(-1, 0, portrait = navUsePortrait) }
        ArrowButton(
            label = "→",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = nudgeLeftFocus
                right = nudgeUpFocus
                up = stepTileFocus
                down = musicVisibleFocus
            },
            focusRequester = nudgeRightFocus,
            onFocused = { if (it) lastNudgeFocus = nudgeRightFocus },
        ) { TopNavPrefs.nudgeNav(1, 0, portrait = navUsePortrait) }
        ArrowButton(
            label = "↑",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = nudgeRightFocus
                right = nudgeDownFocus
                up = stepTileFocus
                down = musicVisibleFocus
            },
            focusRequester = nudgeUpFocus,
            onFocused = { if (it) lastNudgeFocus = nudgeUpFocus },
        ) { TopNavPrefs.nudgeNav(0, -1, portrait = navUsePortrait) }
        ArrowButton(
            label = "↓",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = nudgeUpFocus
                right = nudgeResetFocus
                up = stepTileFocus
                down = musicVisibleFocus
            },
            focusRequester = nudgeDownFocus,
            onFocused = { if (it) lastNudgeFocus = nudgeDownFocus },
        ) { TopNavPrefs.nudgeNav(0, 1, portrait = navUsePortrait) }
        Spacer(Modifier.weight(1f))
        SmallButton(
            label = "复位",
            modifier = Modifier
                .focusRequester(nudgeResetFocus)
                .focusProperties {
                    left = nudgeDownFocus
                    up = stepTileFocus
                    down = musicVisibleFocus
                },
        ) {
            TopNavPrefs.resetNavOffset(portrait = navUsePortrait)
            hint = if (navUsePortrait) "竖屏/手机导航栏微调已复位" else "横屏导航栏微调已复位"
        }
    }
    Caption(
        (if (navUsePortrait) "当前竖屏/手机微调：" else "当前横屏微调：") +
            "X ${TopNavPrefs.offsetX(navUsePortrait).toInt()} · Y ${TopNavPrefs.offsetY(navUsePortrait).toInt()} 像素（横竖屏各自独立保存）"
    )

    Spacer(Modifier.height(18.dp))

    // ── 桌面音乐模块（应用页时钟旁：显隐 + 基准位置 + 步长 + 四向微调 + 复位）──
    SectionLabel("桌面音乐模块")
    Spacer(Modifier.height(6.dp))

    val musicVisible = DesktopMusicPrefs.visible
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { up = lastNudgeFocus },
        focusRequester = musicVisibleFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            DesktopMusicPrefs.chooseVisible(!musicVisible)
            hint = if (!musicVisible) "已开启桌面音乐模块" else "已隐藏桌面音乐模块"
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("显示桌面音乐模块", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    if (musicVisible) "已显示 · 应用页时钟旁常驻，屏保/控制中心弹出时自动避让"
                    else "已隐藏 · 应用页不展示音乐模块，随时可在此重新开启",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                if (musicVisible) "显示" else "隐藏",
                color = if (musicVisible) Palette.Accent else Palette.TextMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(10.dp))

    val musicPos = DesktopMusicPrefs.pos
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = DesktopMusicPrefs.WidgetPos.entries
            DesktopMusicPrefs.choosePos(all[(all.indexOf(musicPos) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("音乐模块基准位置", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    "默认停靠在时钟旁；切换基准位置会清空微调。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                musicPos.label,
                color = Palette.Accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(10.dp))

    val musicStep = DesktopMusicPrefs.step
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { down = lastMusicNudgeFocus },
        focusRequester = musicStepFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = DesktopMusicPrefs.STEPS
            DesktopMusicPrefs.chooseStep(all[(all.indexOf(musicStep) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("音乐模块移动步长", color = Palette.TextPrimary, fontSize = 14.sp)
                Text("每按一次方向按钮或原地方向键移动的距离。", color = Palette.TextMuted, fontSize = 11.sp)
            }
            Text("$musicStep 像素", color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
    Spacer(Modifier.height(10.dp))

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArrowButton(
            label = "←",
            enabled = true,
            modifier = Modifier.focusProperties {
                right = musicRightFocus
                up = musicStepFocus
                down = continueVisibleFocus
            },
            focusRequester = musicLeftFocus,
            onFocused = { if (it) lastMusicNudgeFocus = musicLeftFocus },
        ) { DesktopMusicPrefs.nudge(-1, 0) }
        ArrowButton(
            label = "→",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = musicLeftFocus
                right = musicUpFocus
                up = musicStepFocus
                down = continueVisibleFocus
            },
            focusRequester = musicRightFocus,
            onFocused = { if (it) lastMusicNudgeFocus = musicRightFocus },
        ) { DesktopMusicPrefs.nudge(1, 0) }
        ArrowButton(
            label = "↑",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = musicRightFocus
                right = musicDownFocus
                up = musicStepFocus
                down = continueVisibleFocus
            },
            focusRequester = musicUpFocus,
            onFocused = { if (it) lastMusicNudgeFocus = musicUpFocus },
        ) { DesktopMusicPrefs.nudge(0, -1) }
        ArrowButton(
            label = "↓",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = musicUpFocus
                right = musicResetFocus
                up = musicStepFocus
                down = continueVisibleFocus
            },
            focusRequester = musicDownFocus,
            onFocused = { if (it) lastMusicNudgeFocus = musicDownFocus },
        ) { DesktopMusicPrefs.nudge(0, 1) }
        Spacer(Modifier.weight(1f))
        SmallButton(
            label = "复位",
            modifier = Modifier
                .focusRequester(musicResetFocus)
                .focusProperties {
                    left = musicDownFocus
                    up = musicStepFocus
                    down = continueVisibleFocus
                },
        ) {
            DesktopMusicPrefs.resetOffset()
            hint = "桌面音乐位置微调已复位"
        }
    }
    Caption(
        "当前音乐模块微调：X ${DesktopMusicPrefs.offsetX.toInt()} · Y ${DesktopMusicPrefs.offsetY.toInt()} 像素"
    )

    Spacer(Modifier.height(18.dp))

    // ── 桌面继续观看模块（影视 / 动漫 / 短剧 / 红果：点击直接续播）──
    SectionLabel("桌面继续观看模块")
    Spacer(Modifier.height(6.dp))

    val continueVisible = DesktopContinuePrefs.visible
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { up = lastMusicNudgeFocus },
        focusRequester = continueVisibleFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            DesktopContinuePrefs.chooseVisible(!continueVisible)
            hint = if (!continueVisible) "已开启桌面继续观看模块" else "已隐藏桌面继续观看模块"
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("显示桌面继续观看模块", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    if (continueVisible) "已显示 · 聚合影视/动漫/短剧/红果观看进度，点击直接起播"
                    else "已隐藏 · 应用页不展示继续观看模块，随时可在此重新开启",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                if (continueVisible) "显示" else "隐藏",
                color = if (continueVisible) Palette.Accent else Palette.TextMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(10.dp))

    val continuePos = DesktopContinuePrefs.pos
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = DesktopContinuePrefs.WidgetPos.entries
            DesktopContinuePrefs.choosePos(all[(all.indexOf(continuePos) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("继续观看基准位置", color = Palette.TextPrimary, fontSize = 14.sp)
                Text("默认停靠在头部右侧；切换基准位置会清空微调。", color = Palette.TextMuted, fontSize = 11.sp)
            }
            Text(continuePos.label, color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
    Spacer(Modifier.height(10.dp))

    val continueStep = DesktopContinuePrefs.step
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { down = lastContinueNudgeFocus },
        focusRequester = continueStepFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = {
            val all = DesktopContinuePrefs.STEPS
            DesktopContinuePrefs.chooseStep(all[(all.indexOf(continueStep) + 1) % all.size])
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("继续观看移动步长", color = Palette.TextPrimary, fontSize = 14.sp)
                Text("每按一次方向按钮或原地方向键移动的距离。", color = Palette.TextMuted, fontSize = 11.sp)
            }
            Text("$continueStep 像素", color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
    Spacer(Modifier.height(10.dp))

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArrowButton(
            label = "←",
            enabled = true,
            modifier = Modifier.focusProperties {
                right = continueRightFocus
                up = continueStepFocus
                down = switchModeFocus
            },
            focusRequester = continueLeftFocus,
            onFocused = { if (it) lastContinueNudgeFocus = continueLeftFocus },
        ) { DesktopContinuePrefs.nudge(-1, 0) }
        ArrowButton(
            label = "→",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = continueLeftFocus
                right = continueUpFocus
                up = continueStepFocus
                down = switchModeFocus
            },
            focusRequester = continueRightFocus,
            onFocused = { if (it) lastContinueNudgeFocus = continueRightFocus },
        ) { DesktopContinuePrefs.nudge(1, 0) }
        ArrowButton(
            label = "↑",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = continueRightFocus
                right = continueDownFocus
                up = continueStepFocus
                down = switchModeFocus
            },
            focusRequester = continueUpFocus,
            onFocused = { if (it) lastContinueNudgeFocus = continueUpFocus },
        ) { DesktopContinuePrefs.nudge(0, -1) }
        ArrowButton(
            label = "↓",
            enabled = true,
            modifier = Modifier.focusProperties {
                left = continueUpFocus
                right = continueResetFocus
                up = continueStepFocus
                down = switchModeFocus
            },
            focusRequester = continueDownFocus,
            onFocused = { if (it) lastContinueNudgeFocus = continueDownFocus },
        ) { DesktopContinuePrefs.nudge(0, 1) }
        Spacer(Modifier.weight(1f))
        SmallButton(
            label = "复位",
            modifier = Modifier
                .focusRequester(continueResetFocus)
                .focusProperties {
                    left = continueDownFocus
                    up = continueStepFocus
                    down = switchModeFocus
                },
        ) {
            DesktopContinuePrefs.resetOffset()
            hint = "桌面继续观看位置微调已复位"
        }
    }
    Caption(
        "当前继续观看微调：X ${DesktopContinuePrefs.offsetX.toInt()} · Y ${DesktopContinuePrefs.offsetY.toInt()} 像素"
    )

    Spacer(Modifier.height(18.dp))

    SectionLabel("顶部导航 Tab")
    Spacer(Modifier.height(8.dp))

    // 系统级：Tab 两种切换模式，遥控器可直接选中切换
    val seamless = TopNavPrefs.focusSwitch
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties { up = lastContinueNudgeFocus },
        focusRequester = switchModeFocus,
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = { TopNavPrefs.chooseFocusSwitch(!seamless) },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Tab 切换方式", color = Palette.TextPrimary, fontSize = 14.sp)
                Text(
                    if (seamless) "无缝切换 · 焦点移到哪个 Tab 就立刻切过去"
                    else "手动切换 · 焦点移过去后按确认键才切页",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            Text(
                if (seamless) "无缝" else "确认",
                color = Palette.Accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    Spacer(Modifier.height(12.dp))

    val ctx = androidx.compose.ui.platform.LocalContext.current
    val extPlugins = com.aiotvlauncher.data.plugin.FeaturePluginManager.externalPlugins
    val activeExtCount = extPlugins.count { it.enabled && it.loadError == null }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SmallButton("恢复默认") {
            TopNavPrefs.reset()
            com.aiotvlauncher.data.plugin.FeaturePluginManager.resetExternalOrder(ctx)
            hint = "已恢复默认配置"
        }
        Spacer(Modifier.width(6.dp))
        Text(
            "当前显示 ${TopNavPrefs.visible.size + activeExtCount} 个（核心 ${TopNavPrefs.visible.size} + 插件 $activeExtCount）",
            color = Palette.TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 10.dp),
        )
    }

    Spacer(Modifier.height(14.dp))

    // 统一自由混排列表：核心 Tab 与全部已安装扩展插件任意调整顺序，不限制前几项或先后分组
    val displayOrder = order.filter { com.aiotvlauncher.data.plugin.FeaturePluginManager.isTabInstalled(it) }
    val unifiedOrder = TopNavPrefs.unifiedOrder
    val fullKeys = remember(displayOrder, extPlugins, unifiedOrder) {
        TopNavPrefs.resolvedUnifiedKeys(displayOrder, extPlugins.map { it.manifest.id })
    }
    val coreByKey = remember(displayOrder) { displayOrder.associateBy { TopNavPrefs.coreKey(it) } }
    val extByKey = remember(extPlugins) { extPlugins.associateBy { TopNavPrefs.extKey(it.manifest.id) } }

    SectionLabel("导航栏顺序（核心与扩展插件自由混排，↑↓ 任意调整位置）")
    Spacer(Modifier.height(4.dp))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        fullKeys.forEachIndexed { index, key ->
            val coreTab = coreByKey[key]
            val ext = extByKey[key]
            if (coreTab != null) {
                val isVisible = coreTab !in hidden
                NavRow(
                    tab = coreTab,
                    index = index,
                    total = fullKeys.size,
                    checked = isVisible || coreTab in TopNavPrefs.pinned,
                    pinned = coreTab in TopNavPrefs.pinned,
                    onToggle = {
                        if (coreTab in TopNavPrefs.pinned) {
                            hint = "「${coreTab.label}」为必显项，不可隐藏"
                            return@NavRow
                        }
                        val ok = TopNavPrefs.setVisible(coreTab, !isVisible)
                        hint = if (ok) {
                            if (isVisible) "已隐藏「${coreTab.label}」" else "已显示「${coreTab.label}」"
                        } else {
                            "至少要保留一个 Tab，无法继续隐藏"
                        }
                    },
                    onUp = {
                        TopNavPrefs.moveUnified(key, -1, fullKeys)
                        hint = "已上移「${coreTab.label}」"
                    },
                    onDown = {
                        TopNavPrefs.moveUnified(key, +1, fullKeys)
                        hint = "已下移「${coreTab.label}」"
                    },
                    canUp = index > 0,
                    canDown = index < fullKeys.lastIndex,
                )
            } else if (ext != null) {
                val checked = ext.enabled
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FocusableTile(
                        modifier = Modifier.weight(1f),
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        baseColor = Color(0x0AFFFFFF),
                        focusedColor = Palette.FocusGreenSoft,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusGreen,
                        onClick = {
                            com.aiotvlauncher.data.plugin.FeaturePluginManager.setExternalEnabled(
                                ctx, ext.manifest.id, !checked,
                            )
                            hint = if (checked) "已隐藏扩展插件「${ext.manifest.tabLabel}」" else "已显示扩展插件「${ext.manifest.tabLabel}」"
                        },
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(18.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(if (checked) Palette.TextPrimary else Color(0x1FFFFFFF)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (checked) {
                                    Text("✓", color = Palette.Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                "${index + 1}. ${ext.manifest.tabLabel}（扩展插件）",
                                color = if (checked) Palette.TextPrimary else Palette.TextMuted,
                                fontSize = 13.sp,
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                when {
                                    ext.loadError != null -> "加载异常"
                                    checked -> "显示"
                                    else -> "已隐藏"
                                },
                                color = if (ext.loadError != null) Palette.Warn else if (checked) Palette.TextSecondary else Palette.TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }

                    Spacer(Modifier.width(6.dp))

                    ArrowButton(
                        label = "↑",
                        enabled = index > 0,
                        onClick = {
                            TopNavPrefs.moveUnified(key, -1, fullKeys)
                            hint = "已上移「${ext.manifest.tabLabel}」"
                        },
                    )
                    Spacer(Modifier.width(4.dp))
                    ArrowButton(
                        label = "↓",
                        enabled = index < fullKeys.lastIndex,
                        onClick = {
                            TopNavPrefs.moveUnified(key, +1, fullKeys)
                            hint = "已下移「${ext.manifest.tabLabel}」"
                        },
                    )
                }
            }
        }
    }

    hint?.let {
        Spacer(Modifier.height(12.dp))
        Text(it, color = Palette.Warm, fontSize = 12.sp)
    }
}

/** 一行：[勾选+名称] [↑] [↓]。 */
@Composable
private fun NavRow(
    tab: HomeTab,
    index: Int,
    total: Int,
    checked: Boolean,
    pinned: Boolean,
    onToggle: () -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit,
    canUp: Boolean,
    canDown: Boolean,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 勾选 + 名称：点一下切换显隐
        FocusableTile(
            modifier = Modifier.weight(1f),
            corner = 10.dp,
            focusedScale = 1.0f,
            baseColor = Color(0x0AFFFFFF),
            focusedColor = Palette.FocusGreenSoft,
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusGreen,
            onClick = onToggle,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 手画的勾选框：不引图标库
                Box(
                    Modifier
                        .size(18.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(if (checked) Palette.TextPrimary else Color(0x1FFFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (checked) {
                        Text(
                            "✓",
                            color = Palette.Ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    "${index + 1}. ${tab.label}",
                    color = if (checked) Palette.TextPrimary else Palette.TextMuted,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        pinned -> "必显"
                        checked -> "显示"
                        else -> "已隐藏"
                    },
                    color = if (checked) Palette.TextSecondary else Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
        }

        Spacer(Modifier.width(6.dp))

        ArrowButton("↑", enabled = canUp, onClick = onUp)
        Spacer(Modifier.width(4.dp))
        ArrowButton("↓", enabled = canDown, onClick = onDown)
    }
}

@Composable
private fun ArrowButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onFocused: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 10.dp,
        focusedScale = 1.06f,
        baseColor = if (enabled) Color(0x14FFFFFF) else Color(0x08FFFFFF),
        focusedColor = Color(0x2EFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onFocused = onFocused,
        focusRequester = focusRequester,
        // 到头了就不响应，避免点了没反馈又不知道为什么
        onClick = { if (enabled) onClick() },
    ) {
        Text(
            label,
            color = if (enabled) Palette.TextPrimary else Color(0x33FFFFFF),
            fontSize = 14.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
        )
    }
}
