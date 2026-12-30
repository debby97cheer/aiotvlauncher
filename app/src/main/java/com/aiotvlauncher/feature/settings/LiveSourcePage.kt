package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette

/**
 * 设置 → 内容源 → 直播源。
 *
 * 内置的公开直播源全部列出来，逐条开关。默认只开少数几条：全开会让首次进直播页
 * 并发拉几十个 m3u，等待时间从 2 秒涨到 20 秒以上。
 *
 * 这一页原先和「源搜寻」挤在同一个文件里；「全网搜源」整体移除后单独成页，
 * 功能一行没少（恢复推荐 / 全部启用 / 全部关闭 / 逐条开关）。
 */
@Composable
internal fun LiveSourcePage() {
    var notice by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Text(
            text = "提示：导入直播源后，需前往「设置 → 界面与桌面 → 功能插件」安装官方「直播」或「电视」扩展插件，顶栏才会出现对应页面并可播放。",
            color = Palette.Warn,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            modifier = Modifier
                .fillMaxWidth()
                .background(Palette.Warn.copy(alpha = 0.12f), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        Spacer(Modifier.height(10.dp))
        SectionLabel("自定义 M3U / M3U8 直播源（支持 User-Agent）")
        CustomLiveSourcesSection(onNotice = { notice = it })
        notice?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, color = Palette.Accent, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

private enum class LiveInputField { MAIN_URL, MAIN_UA, ITEM_NAME, ITEM_URL, ITEM_UA }

/**
 * 复用于「设置 → 直播源」与「设置 → 片源接入 → 直播源」的自定义 M3U/M3U8 源配置区。
 *
 * - 支持主自定义 M3U/M3U8 地址 + 自定义 User-Agent（含常用 IPTV UA 一键预设）；
 * - 支持添加多条自定义 M3U/M3U8 源，每条独立配置名称、地址与 User-Agent；
 * - 同时兼容单条 `.m3u8` 直链、M3U 内 `#EXTVLCOPT:http-user-agent=` 及 `URL|User-Agent=...`。
 */
@Composable
internal fun CustomLiveSourcesSection(
    onNotice: (String) -> Unit = {},
) {
    val context = LocalContext.current
    var inputField by remember { mutableStateOf<LiveInputField?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var editingOriginalUrl by remember { mutableStateOf<String?>(null) }
    var draftName by remember { mutableStateOf("") }
    var draftUrl by remember { mutableStateOf("") }
    var draftUa by remember { mutableStateOf("") }

    Caption(
        "支持 M3U / M3U8 频道表、TVBox「分组,#genre#」文本以及单条 .m3u8 直播流；" +
            "填好 User-Agent 后，拉取订阅、测速选线与播放器播放都会自动携带该请求头。" +
            "也兼容 M3U 内的 #EXTVLCOPT:http-user-agent= 与 URL|User-Agent=... 写法。"
    )
    SettingRow(
        "自定义 M3U / M3U8 地址",
        ProviderHub.liveUrl.ifBlank { "未设置（点此填写）" },
    ) { inputField = LiveInputField.MAIN_URL }
    SettingRow(
        "自定义直播 User-Agent",
        ProviderHub.liveUa.ifBlank { "默认（点此设置，部分 m3u8 源必需）" },
    ) { inputField = LiveInputField.MAIN_UA }

    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("常用 UA：", color = Palette.TextMuted, fontSize = 11.sp)
        SmallButton(if (ProviderHub.liveUa.isBlank()) "✓ 默认" else "默认") {
            ProviderHub.saveLiveUa(context, "")
            onNotice("已恢复默认 User-Agent")
        }
        ProviderHub.LIVE_UA_PRESETS.forEach { (label, uaVal) ->
            val active = ProviderHub.liveUa == uaVal
            SmallButton(if (active) "✓ $label" else label) {
                ProviderHub.saveLiveUa(context, uaVal)
                onNotice("自定义直播 User-Agent 已设为：$uaVal")
            }
        }
    }

    val customList = ProviderHub.customLiveSources
    if (customList.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Text(
            "已添加 ${customList.size} 条独立 M3U / M3U8 源（各带独立 User-Agent）：",
            color = Palette.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(6.dp))
        ThreeColGrid(customList) { item ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    item.name,
                    color = Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    item.url,
                    color = Palette.TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "UA：${item.userAgent.ifBlank { "默认" }}",
                    color = if (item.userAgent.isNotBlank()) Palette.Accent else Palette.TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SmallButton("编辑") {
                        editingOriginalUrl = item.url
                        draftName = item.name
                        draftUrl = item.url
                        draftUa = item.userAgent
                        editorOpen = true
                    }
                    SmallButton("删除") {
                        ProviderHub.removeCustomLive(context, item.url)
                        onNotice("已删除自定义源「${item.name}」")
                    }
                }
            }
        }
    }

    val subLiveCount = com.aiotvlauncher.data.tvbox.TvBoxStore.config?.lives?.size ?: 0
    Spacer(Modifier.height(6.dp))
    SettingRow(
        "加载影视订阅自带直播源（lives[]）",
        if (ProviderHub.includeSubLives) {
            if (subLiveCount > 0) "已开启（订阅含 $subLiveCount 个源，可能带入数千频道 · 点此关闭）"
            else "已开启（点此关闭）"
        } else {
            "已关闭（仅显示自定义直播源 · 点此开启）"
        },
    ) {
        val next = !ProviderHub.includeSubLives
        ProviderHub.setIncludeSubLives(context, next)
        onNotice(
            if (next) "已开启加载影视订阅自带直播源（lives[]）"
            else "已关闭影视订阅自带直播源（lives[]），直播页不再混入订阅里的数千频道"
        )
    }

    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SmallButton("添加 M3U8 源（含 UA）") {
            editingOriginalUrl = null
            draftName = ""
            draftUrl = ""
            draftUa = ProviderHub.liveUa
            editorOpen = true
        }
        if (ProviderHub.liveUrl.isNotBlank() || ProviderHub.liveUa.isNotBlank()) {
            SmallButton("清空主地址与 UA") {
                ProviderHub.saveLive(context, "", "")
                onNotice("已清空主自定义直播源与 User-Agent")
            }
        }
    }

    if (editorOpen && inputField == null) {
        Dialog(
            onDismissRequest = { editorOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                Modifier.fillMaxSize().background(Color(0xAA000000)),
                contentAlignment = Alignment.Center,
            ) {
                GlassPanel(
                    modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 680.dp),
                    corner = 20.dp,
                    color = Color(0xFF15161B),
                    borderColor = Palette.Hairline,
                ) {
                    Column(Modifier.fillMaxWidth().padding(22.dp)) {
                        Text(
                            if (editingOriginalUrl == null) "添加 M3U / M3U8 直播源" else "编辑 M3U / M3U8 直播源",
                            color = Palette.TextPrimary,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "支持填 M3U/M3U8 列表或单条 .m3u8 地址，并为该源单独指定 User-Agent。",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        SettingRow(
                            "源名称（可选）",
                            draftName.ifBlank { "留空自动按域名命名" },
                        ) { inputField = LiveInputField.ITEM_NAME }
                        SettingRow(
                            "M3U / M3U8 地址 *",
                            draftUrl.ifBlank { "必填，点此输入或粘贴地址" },
                        ) { inputField = LiveInputField.ITEM_URL }
                        SettingRow(
                            "User-Agent（可选）",
                            draftUa.ifBlank { "默认（点此自定义，或点下方快捷预设）" },
                        ) { inputField = LiveInputField.ITEM_UA }

                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("预设：", color = Palette.TextMuted, fontSize = 11.sp)
                            SmallButton(if (draftUa.isBlank()) "✓ 默认" else "默认") { draftUa = "" }
                            ProviderHub.LIVE_UA_PRESETS.forEach { (label, uaVal) ->
                                SmallButton(if (draftUa == uaVal) "✓ $label" else label) { draftUa = uaVal }
                            }
                        }

                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SmallButton("保存") {
                                val cleanUrl = draftUrl.trim()
                                if (cleanUrl.isBlank()) {
                                    onNotice("请先填写 M3U / M3U8 地址")
                                } else {
                                    val prevUrl = editingOriginalUrl
                                    if (prevUrl != null && prevUrl != cleanUrl) {
                                        ProviderHub.removeCustomLive(context, prevUrl)
                                    }
                                    ProviderHub.upsertCustomLive(context, draftName, cleanUrl, draftUa)
                                    editorOpen = false
                                    onNotice("已保存自定义直播源，回到「直播」Tab 自动刷新")
                                }
                            }
                            SmallButton("取消") { editorOpen = false }
                        }
                    }
                }
            }
        }
    }

    when (inputField) {
        LiveInputField.MAIN_URL -> TextInputPanel(
            title = "自定义直播源地址",
            hint = "支持 M3U / M3U8 列表、单条 .m3u8 直播流或 TVBox「分组,#genre#」文本地址（也可直接带 |User-Agent=...）。留空保存即清除。",
            label = "M3U / M3U8 地址",
            initial = ProviderHub.liveUrl,
            onDismiss = { inputField = null },
            onSubmit = { value ->
                ProviderHub.saveLiveUrl(context, value)
                inputField = null
                onNotice("自定义直播源地址已保存，回到「直播」Tab 自动刷新")
            },
        )
        LiveInputField.MAIN_UA -> TextInputPanel(
            title = "自定义直播 User-Agent",
            hint = "例如 okhttp/3.15、okHttp/Mod-1.0.1、AptvPlayer/1.4.1、VLC/3.0.20 或源站指定的任意 UA 字符串。留空保存恢复默认。",
            label = "User-Agent",
            initial = ProviderHub.liveUa,
            onDismiss = { inputField = null },
            onSubmit = { value ->
                ProviderHub.saveLiveUa(context, value)
                inputField = null
                onNotice(if (value.isBlank()) "已恢复默认 User-Agent" else "自定义直播 User-Agent 已保存")
            },
        )
        LiveInputField.ITEM_NAME -> TextInputPanel(
            title = "自定义直播源名称",
            hint = "用于区分来源或单条 .m3u8 的频道名，例如「央视组播源」「CCTV-1」；留空自动按域名命名。",
            label = "名称",
            initial = draftName,
            onDismiss = { inputField = null },
            onSubmit = { value ->
                draftName = value.trim()
                inputField = null
            },
        )
        LiveInputField.ITEM_URL -> TextInputPanel(
            title = "M3U / M3U8 地址",
            hint = "填写以 http:// 或 https:// 开头的 M3U / M3U8 / TXT 地址（单条 .m3u8 流同样支持）。",
            label = "M3U / M3U8 地址",
            initial = draftUrl,
            onDismiss = { inputField = null },
            onSubmit = { value ->
                draftUrl = value.trim()
                inputField = null
            },
        )
        LiveInputField.ITEM_UA -> TextInputPanel(
            title = "该源的 User-Agent",
            hint = "例如 okhttp/3.15、okHttp/Mod-1.0.1、AptvPlayer/1.4.1 或该 m3u8 源要求填写的任意 User-Agent。留空使用默认。",
            label = "User-Agent",
            initial = draftUa,
            onDismiss = { inputField = null },
            onSubmit = { value ->
                draftUa = value.trim()
                inputField = null
            },
        )
        null -> Unit
    }
}
