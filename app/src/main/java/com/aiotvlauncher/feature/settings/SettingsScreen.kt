package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.feature.media.MediaHomeCache
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette

/**
 * 精简整合后的设置导航（由原 19 个零散侧栏收敛为 8 个清晰大类，一屏尽览无需滚动）。
 * 合并后的大类通过右侧顶部胶囊子页签快速切换，同时保持对全部旧深链标签的无缝兼容。
 */
internal enum class SettingsPage(val label: String, val group: String) {
    MEDIA_SOURCES("影视与片源", "内容"),
    READER_MUSIC("阅读与音乐", "内容"),
    PLAYBACK("播放与翻译", "体验"),
    APPEARANCE("界面与桌面", "体验"),
    NETWORK_META("网络与刮削", "系统"),
    ACCOUNT("账号", "系统"),
    STORAGE_DIAG("存储与诊断", "系统"),
    ABOUT("关于与更新", "系统"),
}

internal data class SettingsSubTab(
    val id: String,
    val label: String,
    val advanced: Boolean = false,
)

/** 纯函数路由表（供外部页面跳转兼容与单元测试）。 */
internal object SettingsRouting {

    fun subTabsFor(page: SettingsPage, unlocked: Boolean): List<SettingsSubTab> {
        val all = when (page) {
            SettingsPage.MEDIA_SOURCES -> listOf(
                SettingsSubTab("sources", "影视源"),
                SettingsSubTab("live", "直播源", advanced = true),
                SettingsSubTab("drama", "短剧源", advanced = true),
                SettingsSubTab("providers", "片源接入", advanced = true),
                SettingsSubTab("extensions", "片源扩展", advanced = true),
            )
            SettingsPage.READER_MUSIC -> listOf(
                SettingsSubTab("reader", "书源"),
                SettingsSubTab("music", "音乐源", advanced = true),
                SettingsSubTab("lnreader", "轻小说", advanced = true),
            )
            SettingsPage.PLAYBACK -> listOf(
                SettingsSubTab("playback", "播放"),
                SettingsSubTab("translate", "实时翻译"),
            )
            SettingsPage.APPEARANCE -> listOf(
                SettingsSubTab("plugins", "功能插件"),
                SettingsSubTab("interface", "界面模式"),
                SettingsSubTab("topnav", "导航与组件"),
                SettingsSubTab("guard", "桌面守护"),
            )
            SettingsPage.NETWORK_META -> listOf(
                SettingsSubTab("network", "网络代理"),
                SettingsSubTab("metadata", "元数据"),
            )
            SettingsPage.STORAGE_DIAG -> listOf(
                SettingsSubTab("cache", "存储与缓存"),
                SettingsSubTab("diag", "诊断日志"),
            )
            SettingsPage.ACCOUNT, SettingsPage.ABOUT -> emptyList()
        }
        return all.filter { unlocked || !it.advanced }
    }

    /** 将历史/跨 Tab 传入的设置页名称解析为 `(大类, 子页签索引)`。 */
    fun resolveTarget(target: String, unlocked: Boolean): Pair<SettingsPage, Int>? {
        val mapped: Pair<SettingsPage, String?> = when (target.trim()) {
            "影视源", "数据源", "源搜寻", "全网搜寻", "接口搜寻", "全网搜源", "影视与片源" ->
                SettingsPage.MEDIA_SOURCES to "sources"
            "直播源" -> SettingsPage.MEDIA_SOURCES to "live"
            "短剧源" -> SettingsPage.MEDIA_SOURCES to "drama"
            "片源接入" -> SettingsPage.MEDIA_SOURCES to "providers"
            "扩展插件", "片源扩展" -> SettingsPage.MEDIA_SOURCES to "extensions"
            "书源", "阅读与音乐" -> SettingsPage.READER_MUSIC to "reader"
            "音乐源" -> SettingsPage.READER_MUSIC to "music"
            "轻小说扩展", "轻小说" -> SettingsPage.READER_MUSIC to "lnreader"
            "播放", "播放与翻译" -> SettingsPage.PLAYBACK to "playback"
            "实时翻译" -> SettingsPage.PLAYBACK to "translate"
            "功能插件", "插件中心" -> SettingsPage.APPEARANCE to "plugins"
            "界面模式", "界面与桌面" -> SettingsPage.APPEARANCE to "interface"
            "顶部导航", "导航与组件" -> SettingsPage.APPEARANCE to "topnav"
            "桌面守护" -> SettingsPage.APPEARANCE to "guard"
            "网络代理", "网络与刮削" -> SettingsPage.NETWORK_META to "network"
            "元数据" -> SettingsPage.NETWORK_META to "metadata"
            "账号", "账号与用户" -> SettingsPage.ACCOUNT to null
            "存储与缓存", "缓存管理", "缓存与诊断", "存储与诊断" -> SettingsPage.STORAGE_DIAG to "cache"
            "诊断日志" -> SettingsPage.STORAGE_DIAG to "diag"
            "关于", "关于与赞助", "关于与更新" -> SettingsPage.ABOUT to null
            else -> return null
        }
        val (page, subId) = mapped
        if (subId == null) return page to 0
        val tabs = subTabsFor(page, unlocked)
        val idx = tabs.indexOfFirst { it.id == subId }
        return if (idx >= 0) page to idx else SettingsPage.MEDIA_SOURCES to 0
    }
}

private enum class MetadataDialog { PROXY, RELAY, DOUBAN, API_KEY }

@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    var page by remember { mutableStateOf(SettingsPage.MEDIA_SOURCES) }
    var subIndex by remember { mutableIntStateOf(0) }
    var metadataDialog by remember { mutableStateOf<MetadataDialog?>(null) }
    val context = LocalContext.current

    val unlocked = com.aiotvlauncher.data.gate.HiddenGate.unlocked
    val subTabs = remember(page, unlocked) { SettingsRouting.subTabsFor(page, unlocked) }

    LaunchedEffect(subTabs) {
        if (subTabs.isEmpty() || subIndex !in subTabs.indices) subIndex = 0
    }

    LaunchedEffect(AppNav.settingsPage, unlocked) {
        val target = AppNav.settingsPage ?: return@LaunchedEffect
        val resolved = SettingsRouting.resolveTarget(target, unlocked)
        AppNav.settingsPage = null
        if (resolved != null) {
            page = resolved.first
            subIndex = resolved.second
        }
    }

    Box(modifier.fillMaxSize()) {
        val compact = Metrics.compact()
        Column(Modifier.fillMaxSize().padding(start = Metrics.pagePad(), end = Metrics.pagePad())) {
            if (compact) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsPage.entries.forEach { item ->
                        val selected = item == page
                        FocusableTile(
                            modifier = Modifier.widthIn(min = 84.dp),
                            corner = 999.dp,
                            focusedScale = 1.0f,
                            baseColor = if (selected) Palette.Accent.copy(alpha = 0.22f) else Palette.Glass,
                            focusedColor = Palette.GlassStrong,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusGreen,
                            onClick = {
                                if (page != item) {
                                    page = item
                                    subIndex = 0
                                }
                            },
                        ) {
                            Text(
                                item.label,
                                color = if (selected) Palette.TextPrimary else Palette.TextSecondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            val leftNavFocus = remember { FocusRequester() }
            val rightPaneFocus = remember { FocusRequester() }
            val focusManager = LocalFocusManager.current

            Row(Modifier.weight(1f)) {
                if (!compact) {
                    Column(
                        Modifier
                            .width(168.dp)
                            .focusRequester(leftNavFocus)
                            .focusGroup()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            "设置",
                            color = Palette.TextPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
                        )
                        var lastGroup = ""
                        SettingsPage.entries.forEach { item ->
                            if (item.group != lastGroup) {
                                lastGroup = item.group
                                Text(
                                    item.group,
                                    color = Palette.TextMuted,
                                    fontSize = 11.sp,
                                    letterSpacing = 1.sp,
                                    modifier = Modifier.padding(start = 12.dp, top = 10.dp, bottom = 4.dp),
                                )
                            }
                            val selected = item == page
                            FocusableTile(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 1.dp)
                                    .focusProperties { right = rightPaneFocus },
                                corner = 12.dp,
                                focusedScale = 1.0f,
                                baseColor = if (selected) Color(0x1FFFFFFF) else Color.Transparent,
                                focusedColor = Color(0x2BFFFFFF),
                                borderColor = Color.Transparent,
                                focusedBorderColor = Palette.FocusGreen,
                                onClick = {
                                    if (page != item) {
                                        page = item
                                        subIndex = 0
                                    }
                                },
                            ) {
                                Text(
                                    item.label,
                                    color = if (selected) Palette.TextPrimary else Palette.TextSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(30.dp))
                }

                val contentScroll = rememberScrollState()
                val uiMode = com.aiotvlauncher.ui.theme.UiModePrefs.mode
                LaunchedEffect(page, subIndex, compact, uiMode) {
                    kotlinx.coroutines.delay(80)
                    contentScroll.scrollTo(0)
                }

                Column(
                    Modifier
                        .weight(1f)
                        .focusRequester(rightPaneFocus)
                        .focusGroup()
                        .onKeyEvent { e ->
                            if (!compact && e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft) {
                                if (focusManager.moveFocus(FocusDirection.Left)) {
                                    true
                                } else {
                                    runCatching { leftNavFocus.requestFocus() }.isSuccess
                                }
                            } else false
                        }
                        .verticalScroll(contentScroll),
                ) {
                    Text(
                        page.label,
                        color = Palette.TextPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 8.dp, bottom = if (subTabs.size > 1) 12.dp else 16.dp),
                    )

                    if (subTabs.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            subTabs.forEachIndexed { idx, tab ->
                                val active = idx == subIndex
                                FocusableTile(
                                    corner = 999.dp,
                                    focusedScale = 1.0f,
                                    baseColor = if (active) Color(0x29FFFFFF) else Palette.Glass,
                                    focusedColor = Palette.FocusGreenSoft,
                                    borderColor = Color.Transparent,
                                    focusedBorderColor = Palette.FocusGreen,
                                    onClick = { subIndex = idx },
                                ) {
                                    Text(
                                        text = tab.label,
                                        color = if (active) Palette.TextPrimary else Palette.TextSecondary,
                                        fontSize = 13.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }

                    val activeSubId = subTabs.getOrNull(subIndex)?.id
                    when (page) {
                        SettingsPage.MEDIA_SOURCES -> when (activeSubId) {
                            "live" -> LiveSourcePage()
                            "drama" -> DramaSourcePage()
                            "providers" -> ProvidersPage()
                            "extensions" -> ExtensionStorePage()
                            else -> SourcesPage()
                        }
                        SettingsPage.READER_MUSIC -> when (activeSubId) {
                            "music" -> {
                                Text(
                                    text = "音乐模块已独立为官方在线扩展插件。请前往「界面与桌面 → 功能插件」在线安装「音乐」插件后使用。",
                                    color = Palette.TextSecondary,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                            "lnreader" -> LnRepoPage()
                            else -> ReaderSourcePage()
                        }
                        SettingsPage.PLAYBACK -> when (activeSubId) {
                            "translate" -> TranslateSettingsPage()
                            else -> PlaybackPage()
                        }
                        SettingsPage.APPEARANCE -> when (activeSubId) {
                            "plugins" -> FeaturePluginPage()
                            "topnav" -> TopNavPage()
                            "guard" -> DesktopGuardPage()
                            else -> InterfaceModePage()
                        }
                        SettingsPage.NETWORK_META -> when (activeSubId) {
                            "metadata" -> MetadataPage(
                                onEditProxy = { metadataDialog = MetadataDialog.PROXY },
                                onEditRelay = { metadataDialog = MetadataDialog.RELAY },
                                onEditDouban = { metadataDialog = MetadataDialog.DOUBAN },
                                onEditApiKey = { metadataDialog = MetadataDialog.API_KEY },
                            )
                            else -> NetworkProxyPage()
                        }
                        SettingsPage.ACCOUNT -> AccountPage()
                        SettingsPage.STORAGE_DIAG -> when (activeSubId) {
                            "diag" -> DiagLogPage()
                            else -> CacheScreen()
                        }
                        SettingsPage.ABOUT -> AboutPage()
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }

        when (metadataDialog) {
            MetadataDialog.API_KEY -> TextInputPanel(
                title = "TMDB API Key",
                hint = "填写 TMDB v3 32 位 API Key，留空清除。",
                label = "API Key (v3)",
                initial = Tmdb.apiKey,
                onDismiss = { metadataDialog = null },
                onSubmit = { value ->
                    Tmdb.saveApiKey(context, value)
                    MediaHomeCache.invalidate()
                    metadataDialog = null
                },
            )
            MetadataDialog.RELAY -> TextInputPanel(
                title = "TMDB 中转地址",
                hint = "自建反代根地址（如 https://tmdb.example.com），留空清除。",
                label = "中转地址",
                initial = Tmdb.relayBase,
                onDismiss = { metadataDialog = null },
                onSubmit = { value ->
                    Tmdb.saveRelay(context, value, value.isNotBlank())
                    metadataDialog = null
                },
            )
            MetadataDialog.PROXY -> TextInputPanel(
                title = "TMDB 代理地址",
                hint = "格式 host:port（如 192.168.1.10:7890），留空直连。",
                label = "代理地址",
                initial = Tmdb.proxy,
                onDismiss = { metadataDialog = null },
                onSubmit = { value ->
                    Tmdb.saveProxy(context, value)
                    metadataDialog = null
                },
            )
            MetadataDialog.DOUBAN -> TextInputPanel(
                title = "豆瓣元数据地址",
                hint = "支持 {q} 或自动追加 ?q=关键词，留空使用默认源。",
                label = "源地址",
                initial = ProviderHub.doubanUrl,
                onDismiss = { metadataDialog = null },
                onSubmit = { value ->
                    ProviderHub.saveDoubanUrl(context, value)
                    Douban.clear()
                    metadataDialog = null
                },
            )
            null -> Unit
        }
    }
}
