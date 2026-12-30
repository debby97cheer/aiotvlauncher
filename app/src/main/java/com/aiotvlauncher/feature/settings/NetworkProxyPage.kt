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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.net.NetProxy
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * 设置 → 系统 → 网络代理。
 *
 * 5.7.18 起应用**默认直连**。以前「系统没配代理、用户也没填」时会自动去探
 * `127.0.0.1:7890` 并挂到全局，初衷是方便模拟器调试，代价是真机上
 * 「代理软件没开 / 节点失效」时所有请求一起走黑洞，界面却一个字都不提示。
 *
 * 现在三档显式选择，默认 [NetProxy.Mode.DIRECT]，切换立即生效、不用重启：
 * - 直连：国内源、采集站、直播都正常；墙外源会超时。
 * - 自动：系统代理 → 手填地址 → 探测本机常见端口。
 * - 手动：只用下面填的地址（本机代理软件一般监听 127.0.0.1:7890）。
 */
@Composable
internal fun NetworkProxyPage() {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(NetProxy.mode) }
    var routeMode by remember { mutableStateOf(com.aiotvlauncher.data.net.PlaybackHttp.routeMode) }
    var manual by remember { mutableStateOf(NetProxy.manualAddress()) }
    var editing by remember { mutableStateOf(false) }

    // 只有模式变了才重新解析一次生效代理，避免每帧都去读设置/探端口。
    // 「自动」档的探测在后台线程跑，第一次读到的还是 null，所以过一拍再读一次，
    // 否则状态行永远显示"无（直连）"，用户会以为切换没生效。
    var settle by remember { mutableStateOf(0) }
    LaunchedEffect(mode, manual) {
        settle++
        delay(1_500)
        settle++
    }
    val active = remember(mode, manual, settle) { NetProxy.current() }
    val activeText = active?.let { p ->
        (p.address() as? java.net.InetSocketAddress)?.let { "${it.hostString}:${it.port}" }
    } ?: "无（直连）"

    Column(Modifier.fillMaxWidth()) {
        SectionLabel("本机代理自动识别")
        SettingRow(
            label = "当前识别状态",
            value = NetProxy.detectedSummary,
            onClick = {
                NetProxy.recheckNow()
                settle++
            },
        )
        Text(
            "点击上方可立即重新探测；开启或关闭第三方代理 App（Clash / Mihomo / v2rayNG 等）时桌面也会自动实时感知。",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            lineHeight = 16.sp,
        )
        Spacer(Modifier.height(14.dp))

        SectionLabel("代理模式")
        Text(
            "默认「自动识别」：检测到系统代理、VPN 透明代理或本机常见代理端口时自动生效，关闭代理软件后自动恢复直连。",
            color = Palette.TextMuted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
        Spacer(Modifier.height(14.dp))

        NetProxy.Mode.entries.forEach { item ->
            val isSelected = item == mode
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                corner = 14.dp,
                focusedScale = 1.0f,
                baseColor = if (isSelected) Palette.Accent.copy(alpha = 0.16f) else Palette.Glass,
                focusedColor = Palette.GlassStrong,
                borderColor = if (isSelected) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = {
                    NetProxy.setMode(context, item)
                    mode = NetProxy.mode
                },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.label,
                            color = if (isSelected) Palette.Accent else Palette.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            item.hint,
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

        Spacer(Modifier.height(6.dp))
        SettingRow(
            label = "代理地址",
            value = manual.ifBlank { "未设置" },
            onClick = { editing = true },
        )

        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            StatusItem("当前模式", mode.label)
            StatusItem("生效代理", activeText)
            StatusItem("播放分流", routeMode.label)
        }

        Spacer(Modifier.height(22.dp))
        SectionLabel("播放网络分流规则（代理与国内源共存）")
        Text(
            "开启 Clash/Mihomo 等代理（含 TUN fake-IP 模式）时，自动让国内视频 CDN 走真实国内 IP 直连、境外片源走代理；若某通道报 2001/2004 错误会自动切另一通道重试。",
            color = Palette.TextMuted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
        Spacer(Modifier.height(12.dp))
        com.aiotvlauncher.data.net.PlaybackHttp.RouteMode.entries.forEach { rm ->
            val isSelected = rm == routeMode
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                corner = 14.dp,
                focusedScale = 1.0f,
                baseColor = if (isSelected) Palette.Accent.copy(alpha = 0.16f) else Palette.Glass,
                focusedColor = Palette.GlassStrong,
                borderColor = if (isSelected) Palette.Accent.copy(alpha = 0.55f) else Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = {
                    com.aiotvlauncher.data.net.PlaybackHttp.setRouteMode(context, rm)
                    routeMode = com.aiotvlauncher.data.net.PlaybackHttp.routeMode
                },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            rm.label,
                            color = if (isSelected) Palette.Accent else Palette.TextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            rm.hint,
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
        Text(
            "怎么切：\n" +
                "· 平时保持「直连」，国内源/采集站/直播都走这一档。\n" +
                "· 要看墙外的源（MissAV、Jav Guru、JavGG、Jable 等）时，先在盒子上打开代理软件，" +
                "再到这里点「手动指定」并把地址填成 host:port。多数盒子上的代理软件监听 127.0.0.1:7890，" +
                "所以填 127.0.0.1:7890 即可；代理跑在电脑上则填电脑的局域网地址（例如 192.168.1.5:7890）。\n" +
                "· 不想每次手动填就选「自动」：它会先看系统代理，再看这里填的地址，最后探测本机 7890/7891/1080 等端口。\n" +
                "· 切换后立即生效，不用重启；正在播放的视频需要重新点一次播放才会用上新设置。\n" +
                "· 代理软件关掉后记得切回「直连」，否则国内源也会被送进一个不存在的代理。\n" +
                "· 排障命令：adb logcat -s NetProxy（会打印当前模式与真正生效的代理地址）。",
            color = Palette.TextMuted,
            fontSize = 12.sp,
            lineHeight = 20.sp,
        )
    }

    if (editing) {
        TextInputPanel(
            title = "代理地址",
            hint = "格式 host:port，例如 127.0.0.1:7890（代理软件装在本机）或 192.168.1.5:7890" +
                "（代理跑在电脑上）。留空保存表示不使用代理。",
            label = "代理地址",
            initial = manual,
            onDismiss = { editing = false },
            onSubmit = { value ->
                NetProxy.setManualAddress(context, value)
                manual = NetProxy.manualAddress()
                // 填了地址就顺手切到「手动指定」，省得用户填完发现没生效
                if (manual.isNotBlank()) {
                    NetProxy.setMode(context, NetProxy.Mode.MANUAL)
                    mode = NetProxy.mode
                }
                editing = false
            },
        )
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
