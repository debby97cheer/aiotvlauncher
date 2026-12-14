package com.aiotvlauncher.feature.music

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MUSIC_HOT_WORDS
import com.aiotvlauncher.data.music.MusicChart
import com.aiotvlauncher.data.music.MusicCharts
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicPlayerUi
import com.aiotvlauncher.data.music.MusicSearchHub
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.music.RadMusicPrefs.RadTheme
import com.aiotvlauncher.data.providers.MusicCollection
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

sealed interface MusicRoute {
    data object Discover : MusicRoute
    data object Search : MusicRoute
    data object Local : MusicRoute
    data object Favorites : MusicRoute
    data object Recent : MusicRoute
    data object Netease : MusicRoute
    data object Sources : MusicRoute
    data class Chart(val chart: MusicChart) : MusicRoute
}

private val RAD_MOODS = listOf(
    "放松" to "轻音乐",
    "专注" to "纯音乐",
    "燃向" to "摇滚",
    "怀旧" to "经典老歌",
    "清新" to "民谣",
    "开心" to "华语流行",
    "治愈" to "钢琴曲",
    "助眠" to "白噪音",
)

/**
 * 音乐 Tab（参考 `zbl201054/rad-music` Material Design 3 界面重塑）。
 *
 * - 左侧 `228dp` MD3 导航抽屉：品牌标识 + 胶囊选中态（Discover/Search/Library/Recent/Netease/Sources+Appearance）+ 底部状态指示；
 * - 主区：MD3 Tonal Surface 层次 + 心情电台/榜单网格 + `64dp` MD3 曲目行（带音质徽标）；
 * - 底部：悬浮圆角播放条（28dp 圆角、`50dp` 封面、音质胶囊、Squircle 播放主按钮与内嵌进度条）。
 */
@Composable
fun MusicScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var route by remember { mutableStateOf<MusicRoute>(MusicRoute.Discover) }
    var searchOpen by remember { mutableStateOf(false) }
    var playlistOpen by remember { mutableStateOf(false) }
    var neteaseLoginOpen by remember { mutableStateOf(false) }

    val playerOpen = MusicPlayerUi.fullscreen
    val theme = RadMusicPrefs.theme

    LaunchedEffect(Unit) {
        RadMusicPrefs.init(context)
        MusicLibrary.init(context)
        // 进入音乐页后在后台静默预热洛雪 JS 引擎，点击首首歌曲时免去 2~5s WebView 冷启动等待
        launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.aiotvlauncher.data.js.JsRuntime.lxEnsure() }
        }
    }

    fun openPlayer(withPlaylist: Boolean = false) {
        if (withPlaylist) playlistOpen = true
        MusicPlayerUi.fullscreen = true
    }

    fun closePlayer() {
        MusicPlayerUi.fullscreen = false
        playlistOpen = false
    }

    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf(1) }
    val scope = rememberCoroutineScope()

    fun runSearch(kw: String, nextPage: Int = 1) {
        if (kw.isBlank()) return
        searching = true
        searchError = null
        page = nextPage
        scope.launch {
            val src = MusicSourceStore.source()
            val primary = runCatching { src.search(kw, nextPage) }.getOrNull().orEmpty()
            if (primary.isNotEmpty()) {
                results = if (nextPage == 1) primary else (results + primary).distinctBy { it.id }
                searchError = null
            } else {
                // 主源（例如第三方 GD Studio 503 或无结果）时自动回退 B 站音频源搜歌
                val bili = MusicSourceStore.biliSource()
                val fallback = if (src.key != bili.key) {
                    runCatching { bili.search(kw, nextPage) }.getOrDefault(emptyList())
                } else emptyList()
                if (fallback.isNotEmpty()) {
                    results = if (nextPage == 1) fallback else (results + fallback).distinctBy { it.id }
                    searchError = "「${src.label}」暂无结果/不可用，已自动切换 B站音频 搜索"
                } else if (nextPage == 1) {
                    results = emptyList()
                    searchError = "「${src.label}」与 B站音频 均未搜到匹配曲目，请换个关键词"
                }
            }
            searching = false
        }
    }

    BackHandler(enabled = playerOpen || route != MusicRoute.Discover) {
        if (com.aiotvlauncher.feature.search.SearchReturnHub.consume()) return@BackHandler
        when {
            playerOpen -> closePlayer()
            else -> route = MusicRoute.Discover
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { MusicSearchHub.pending }
            .filterNotNull()
            .collect { p ->
                MusicSearchHub.consume()
                MusicPlayer.play(p.tracks, p.index)
                playlistOpen = false
                MusicPlayerUi.fullscreen = true
            }
    }

    DisposableEffect(Unit) {
        onDispose { MusicPlayerUi.fullscreen = false }
    }

    LaunchedEffect(MusicPlayer.message) {
        if (MusicPlayer.message != null) {
            delay(4500)
            MusicPlayer.clearMessage()
        }
    }

    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val navPos = TopNavPrefs.navPos
    val navTopInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && !navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "musicNavTopInset",
    )
    val navBottomInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "musicNavBottomInset",
    )

    Box(
        modifier
            .fillMaxSize()
            .background(theme.surface)
    ) {
        if (!playerOpen) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    RadMusicDrawer(
                        route = route,
                        topInset = navTopInset,
                        bottomInset = if (MusicPlayer.current == null) navBottomInset else 0.dp,
                        onSelect = { r ->
                            route = r
                            if (r == MusicRoute.Search && query.isBlank()) searchOpen = true
                        },
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(
                                start = 24.dp,
                                end = 24.dp,
                                top = 14.dp + navTopInset,
                                bottom = 12.dp + if (MusicPlayer.current == null) navBottomInset else 0.dp,
                            )
                    ) {
                        when (val r = route) {
                            MusicRoute.Discover -> RadDiscoverPage(
                                onOpenChart = { route = MusicRoute.Chart(it) },
                                onOpenSources = { route = MusicRoute.Sources },
                                onSearchWord = { kw ->
                                    query = kw
                                    route = MusicRoute.Search
                                    runSearch(kw)
                                },
                                onPlay = { list, i -> playFrom(list, i) },
                            )
                            MusicRoute.Search -> RadSearchPage(
                                query = query,
                                results = results,
                                searching = searching,
                                error = searchError,
                                onEditQuery = { searchOpen = true },
                                onRetryMore = { runSearch(query, page + 1) },
                                onPlay = { i -> playFrom(results, i) },
                                onPickWord = { kw ->
                                    query = kw
                                    runSearch(kw)
                                },
                            )
                            MusicRoute.Local -> RadTrackListPage(
                                title = "本地音乐",
                                emptyText = "暂无本地音乐。在「商店 → 扫码传文件」用手机上传 MP3 / FLAC / M4A / WAV（可附同名 LRC 歌词）即可自动导入。",
                                tracks = MusicLibrary.localTracks,
                                onPlay = { i -> playFrom(MusicLibrary.localTracks, i) },
                            )
                            MusicRoute.Favorites -> RadTrackListPage(
                                title = "曲库 · 我喜欢的音乐",
                                emptyText = "还没有收藏的歌。在播放页按 ★ 收藏。",
                                tracks = MusicLibrary.favorites,
                                onPlay = { i -> playFrom(MusicLibrary.favorites, i) },
                            )
                            MusicRoute.Recent -> RadTrackListPage(
                                title = "最近播放",
                                emptyText = "还没有播放记录。",
                                tracks = MusicLibrary.recent,
                                onPlay = { i -> playFrom(MusicLibrary.recent, i) },
                            )
                            MusicRoute.Netease -> NeteasePage(
                                onPlay = { list, i -> playFrom(list, i) },
                                onLogin = { neteaseLoginOpen = true },
                            )
                            MusicRoute.Sources -> RadSourcesAndSettingsPage()
                            is MusicRoute.Chart -> RadChartPage(
                                chart = r.chart,
                                onPlay = { list, i -> playFrom(list, i) },
                            )
                        }
                    }
                }
                val statusMsg = when {
                    MusicPlayer.loading -> "正在解析「${MusicPlayer.current?.title.orEmpty()}」音频流…"
                    MusicPlayer.message != null -> MusicPlayer.message
                    else -> null
                }
                if (statusMsg != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(theme.primaryContainer)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            statusMsg,
                            color = theme.onSecondaryContainer,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                RadFloatingPlayerBar(
                    bottomInset = navBottomInset,
                    onOpen = { openPlayer() },
                    onOpenPlaylist = { openPlayer(withPlaylist = true) },
                )
            }
        }

        if (neteaseLoginOpen) {
            NeteaseLoginPanel(onDismiss = { neteaseLoginOpen = false })
        }

        if (searchOpen) {
            TextInputPanel(
                title = "搜索音乐",
                hint = "输入歌名、歌手或专辑（当前源：${MusicSourceStore.active.name}）",
                label = "搜索",
                initial = query,
                onDismiss = { searchOpen = false },
                onSubmit = { kw ->
                    query = kw
                    searchOpen = false
                    route = MusicRoute.Search
                    runSearch(kw)
                },
            )
        }

        if (playerOpen) {
            MusicPlayerPage(
                showPlaylist = playlistOpen,
                onTogglePlaylist = { playlistOpen = !playlistOpen },
                onClose = { closePlayer() },
            )
        }
    }
}

private fun playFrom(list: List<MusicTrack>, index: Int) {
    if (list.isEmpty()) return
    MusicPlayer.play(list, index)
}

@Composable
private fun RadMusicDrawer(
    route: MusicRoute,
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
    bottomInset: androidx.compose.ui.unit.Dp = 0.dp,
    onSelect: (MusicRoute) -> Unit,
) {
    val theme = RadMusicPrefs.theme
    val localCount = MusicLibrary.localTracks.size
    val items = listOf(
        Triple("发现", "◎", MusicRoute.Discover),
        Triple("搜索", "⌕", MusicRoute.Search),
        Triple(if (localCount > 0) "本地音乐 ($localCount)" else "本地音乐", "♪", MusicRoute.Local),
        Triple("曲库收藏", "★", MusicRoute.Favorites),
        Triple("最近播放", "↻", MusicRoute.Recent),
        Triple("网易云", "云", MusicRoute.Netease),
        Triple("外观与音源", "≡", MusicRoute.Sources),
    )

    Column(
        Modifier
            .width(224.dp)
            .fillMaxHeight()
            .background(theme.surfaceLow)
            .border(1.dp, theme.outlineVariant.copy(alpha = 0.35f))
            .padding(
                start = 14.dp,
                end = 14.dp,
                top = 16.dp + topInset,
                bottom = 16.dp + bottomInset,
            ),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            // Rad Music 品牌头
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(theme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "Rad",
                        color = theme.onSecondaryContainer,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        "Rad Music",
                        color = RadColors.OnSurface,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "本地 + 在线音乐库",
                        color = RadColors.Outline,
                        fontSize = 10.sp,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            items.forEach { (label, glyph, target) ->
                val selected = when (target) {
                    is MusicRoute.Chart -> route is MusicRoute.Chart
                    else -> route == target
                }
                FocusableTile(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    corner = 999.dp,
                    focusedScale = 1.01f,
                    baseColor = if (selected) theme.secondaryContainer else Color.Transparent,
                    focusedColor = theme.surfaceHigh,
                    borderColor = Color.Transparent,
                    focusedBorderColor = theme.primary,
                    onClick = { onSelect(target) },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            glyph,
                            color = if (selected) theme.onSecondaryContainer else RadColors.Outline,
                            fontSize = 13.sp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            label,
                            color = if (selected) theme.onSecondaryContainer else RadColors.OnSurfaceVariant,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // 底部连接状态胶囊
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(theme.surfaceCard)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (MusicPlayer.playing) RadColors.Success else theme.primary)
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    if (MusicPlayer.playing) "正在播放" else "已就绪",
                    color = RadColors.OnSurface,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    MusicSourceStore.active.name,
                    color = RadColors.Outline,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RadDiscoverPage(
    onOpenChart: (MusicChart) -> Unit,
    onOpenSources: () -> Unit,
    onSearchWord: (String) -> Unit,
    onPlay: (List<MusicTrack>, Int) -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "发现 · 推荐电台",
                        color = RadColors.OnSurface,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    MusicCaption("Material You 多源曲库 · 按心情与官方榜即点即播")
                }
                com.aiotvlauncher.feature.media.SmallButton("外观与音源") { onOpenSources() }
            }
        }
        item { Spacer(Modifier.height(6.dp)) }
        item { SectionHeader("心情电台", "点击即搜即听") }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(RAD_MOODS, key = { it.first }) { (label, kw) ->
                    val theme = RadMusicPrefs.theme
                    FocusableTile(
                        corner = 999.dp,
                        focusedScale = 1.03f,
                        baseColor = theme.surfaceCard,
                        focusedColor = theme.surfaceHigh,
                        borderColor = theme.outlineVariant.copy(alpha = 0.6f),
                        focusedBorderColor = theme.primary,
                        onClick = { onSearchWord(kw) },
                    ) {
                        Text(
                            label,
                            color = RadColors.OnSurface,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }
        item { Spacer(Modifier.height(10.dp)) }
        item { SectionHeader("热门关键词", "快速探索") }
        item { ChipRow(MUSIC_HOT_WORDS.take(6), onPick = onSearchWord) }
        item { Spacer(Modifier.height(10.dp)) }
        item { SectionHeader("精选榜单", "点击整单播放") }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MusicCharts.all.forEach { c ->
                    Box(Modifier.weight(1f)) {
                        ChartCard(
                            title = c.title,
                            subtitle = c.subtitle,
                            cover = null,
                            tint = chartTint(c.id),
                            onClick = { onOpenChart(c) },
                        )
                    }
                }
            }
        }
        item { Spacer(Modifier.height(10.dp)) }
        if (MusicLibrary.recent.isNotEmpty()) {
            item { SectionHeader("最近播放", "${MusicLibrary.recent.size} 首") }
            itemsIndexed(MusicLibrary.recent.take(12)) { i, t ->
                TrackRow(
                    track = t,
                    position = i + 1,
                    isCurrent = MusicPlayer.current?.id == t.id,
                    isPlaying = MusicPlayer.playing,
                    isFavorite = MusicLibrary.isFavorite(t.id),
                    onClick = { onPlay(MusicLibrary.recent, i) },
                )
            }
        }
    }
}

private fun chartTint(id: String): Color = when (id) {
    "3778678" -> Color(0xFF403565)
    "3779629" -> Color(0xFF1A543E)
    "19723756" -> Color(0xFF68253F)
    "2884035" -> Color(0xFF17466B)
    else -> RadMusicPrefs.theme.primaryContainer
}

@Composable
private fun RadSearchPage(
    query: String,
    results: List<MusicTrack>,
    searching: Boolean,
    error: String?,
    onEditQuery: () -> Unit,
    onRetryMore: () -> Unit,
    onPlay: (Int) -> Unit,
    onPickWord: (String) -> Unit,
) {
    val theme = RadMusicPrefs.theme
    Column(Modifier.fillMaxSize()) {
        // Rad Music 标志性 52dp MD3 药丸搜索栏
        FocusableTile(
            modifier = Modifier.fillMaxWidth().height(52.dp),
            corner = 999.dp,
            focusedScale = 1.01f,
            baseColor = theme.surfaceHigh,
            focusedColor = theme.surfaceHigh,
            borderColor = theme.outlineVariant.copy(alpha = 0.7f),
            focusedBorderColor = theme.primary,
            onClick = onEditQuery,
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    if (query.isBlank()) "搜索歌名、歌手、专辑…（点击输入）" else query,
                    color = if (query.isBlank()) RadColors.Outline else RadColors.OnSurface,
                    fontSize = 15.sp,
                )
                Text(
                    if (searching) "搜索中…" else "播放源：${MusicSourceStore.active.name}",
                    color = theme.primary,
                    fontSize = 12.sp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        error?.let {
            MusicCaption(it, Modifier.padding(bottom = 6.dp))
        }

        if (results.isEmpty() && !searching) {
            SectionHeader("热门探索")
            ChipRow(MUSIC_HOT_WORDS.take(6), onPick = onPickWord)
            Spacer(Modifier.height(8.dp))
            EmptyHint(if (query.isBlank()) "点击上方搜索栏开始搜索" else "没有找到匹配曲目")
        } else {
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(results) { i, t ->
                    TrackRow(
                        track = t,
                        position = i + 1,
                        isCurrent = MusicPlayer.current?.id == t.id,
                        isPlaying = MusicPlayer.playing,
                        isFavorite = MusicLibrary.isFavorite(t.id),
                        onClick = { onPlay(i) },
                    )
                }
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        com.aiotvlauncher.feature.media.SmallButton("加载更多") { onRetryMore() }
                    }
                }
            }
        }
    }
}

@Composable
private fun RadChartPage(chart: MusicChart, onPlay: (List<MusicTrack>, Int) -> Unit) {
    var tracks by remember(chart.id) { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var loading by remember(chart.id) { mutableStateOf(true) }
    var error by remember(chart.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(chart.id) {
        loading = true
        error = null
        val col = MusicCollection(chart.id, chart.title, sourceKey = MusicSourceStore.active.key)
        val src = MusicSourceStore.source()
        val list = runCatching { src.tracks(col) }.getOrNull().orEmpty()
        if (list.isNotEmpty()) {
            tracks = list
        } else {
            val ne = MusicSourceStore.neteaseSource()
            val bili = MusicSourceStore.biliSource()
            val fallback = (if (src.key != ne.key) runCatching { ne.tracks(col) }.getOrNull().orEmpty() else emptyList())
                .ifEmpty { if (src.key != bili.key) runCatching { bili.tracks(col) }.getOrNull().orEmpty() else emptyList() }
            if (fallback.isNotEmpty()) {
                tracks = fallback
                error = "当前源未返回榜单，已自动加载备用榜单（点播支持自动跨源解析）"
            } else {
                tracks = emptyList()
                error = "榜单加载失败，请检查网络或切换音乐源"
            }
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(chart.title, color = RadColors.OnSurface, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                MusicCaption(
                    when {
                        loading -> "加载中…"
                        error != null -> error!!
                        else -> "${chart.subtitle} · ${tracks.size} 首"
                    }
                )
            }
            if (tracks.isNotEmpty()) {
                com.aiotvlauncher.feature.media.SmallButton("播放全部") { onPlay(tracks, 0) }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (tracks.isEmpty() && !loading) {
            EmptyHint(error ?: "榜单暂时为空，可切换音乐源")
        } else {
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(tracks) { i, t ->
                    TrackRow(
                        track = t,
                        position = i + 1,
                        isCurrent = MusicPlayer.current?.id == t.id,
                        isPlaying = MusicPlayer.playing,
                        isFavorite = MusicLibrary.isFavorite(t.id),
                        onClick = { onPlay(tracks, i) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RadTrackListPage(
    title: String,
    emptyText: String,
    tracks: List<MusicTrack>,
    onPlay: (Int) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Text(title, color = RadColors.OnSurface, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        MusicCaption(if (tracks.isEmpty()) emptyText else "共 ${tracks.size} 首")
        Spacer(Modifier.height(8.dp))
        if (tracks.isEmpty()) {
            EmptyHint(emptyText)
        } else {
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(tracks) { i, t ->
                    TrackRow(
                        track = t,
                        position = i + 1,
                        isCurrent = MusicPlayer.current?.id == t.id,
                        isPlaying = MusicPlayer.playing,
                        isFavorite = MusicLibrary.isFavorite(t.id),
                        onClick = { onPlay(i) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RadSourcesAndSettingsPage() {
    val context = LocalContext.current
    val theme = RadMusicPrefs.theme
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Text("Rad Music 外观与播放设置", color = RadColors.OnSurface, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        MusicCaption("6 套 Material You 种子主题即时切换，下方可管理自定义音乐源与 B 站音频")
        Spacer(Modifier.height(10.dp))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadTheme.entries.forEach { preset ->
                val active = theme == preset
                FocusableTile(
                    corner = 12.dp,
                    focusedScale = 1.03f,
                    baseColor = if (active) preset.secondaryContainer else theme.surfaceCard,
                    focusedColor = theme.surfaceHigh,
                    borderColor = if (active) preset.primary else theme.outlineVariant.copy(alpha = 0.6f),
                    focusedBorderColor = Color.White,
                    onClick = { RadMusicPrefs.setTheme(context, preset) },
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(Color(preset.seedHex))
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            preset.label,
                            color = if (active) preset.onSecondaryContainer else RadColors.OnSurface,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            com.aiotvlauncher.feature.media.SmallButton(
                "默认全屏样式：${RadMusicPrefs.playerMode.label}",
            ) {
                RadMusicPrefs.setPlayerMode(context, RadMusicPrefs.playerMode.toggle())
            }
            com.aiotvlauncher.feature.media.SmallButton(
                "底栏紧凑模式：${if (RadMusicPrefs.compactBar) "开启" else "标准"}",
            ) {
                RadMusicPrefs.setCompactBar(context, !RadMusicPrefs.compactBar)
            }
            com.aiotvlauncher.feature.media.SmallButton(
                "优先音质：${RadMusicPrefs.preferredQualityLabel}",
            ) {
                RadMusicPrefs.cycleQuality(context)
            }
        }

        Spacer(Modifier.height(18.dp))
        MusicSourcePage()
    }
}

/**
 * Rad Music 悬浮圆角播放条（28dp 圆角、`surfaceContainerHigh` 层次、Squircle 播放按钮）。
 */
@Composable
private fun RadFloatingPlayerBar(
    bottomInset: androidx.compose.ui.unit.Dp = 0.dp,
    onOpen: () -> Unit,
    onOpenPlaylist: () -> Unit,
) {
    val track = MusicPlayer.current ?: return
    val theme = RadMusicPrefs.theme
    val barHeight = if (RadMusicPrefs.compactBar) 70.dp else 86.dp

    Box(
        Modifier
            .fillMaxWidth()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = 10.dp + bottomInset,
            ),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(barHeight)
                .clip(RoundedCornerShape(28.dp))
                .background(theme.surfaceHigh)
                .border(1.dp, theme.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(28.dp))
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FocusableTile(
                corner = 14.dp,
                focusedScale = 1.02f,
                baseColor = Color.Transparent,
                focusedColor = theme.secondaryContainer,
                borderColor = Color.Transparent,
                focusedBorderColor = theme.primary,
                onClick = onOpen,
            ) {
                Row(
                    Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MusicCover(
                        url = MusicPlayer.coverUrl ?: track.cover,
                        modifier = Modifier.size(50.dp),
                        corner = 12.dp,
                        fallbackText = track.title,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.width(200.dp)) {
                        Text(
                            track.title,
                            color = RadColors.OnSurface,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                listOfNotNull(track.artist, track.album).joinToString(" · ").ifBlank { "未知歌手" },
                                color = RadColors.OnSurfaceVariant,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(Modifier.width(6.dp))
                            TinyTag(
                                MusicPlayer.activeStreamLabel ?: RadMusicPrefs.preferredQualityLabel,
                                RadColors.BadgeLossless,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.width(14.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircleButton("|‹", onClick = { MusicPlayer.prev() }, size = 38.dp, fontSize = 14)
                CircleButton(
                    glyph = if (MusicPlayer.playing) "❚❚" else "▶\uFE0E",
                    onClick = { MusicPlayer.toggle() },
                    size = 46.dp,
                    primary = true,
                    fontSize = 16,
                    corner = 16.dp,
                )
                CircleButton("›|", onClick = { MusicPlayer.next() }, size = 38.dp, fontSize = 14)
            }

            Spacer(Modifier.width(18.dp))

            if (!RadMusicPrefs.compactBar) {
                Column(Modifier.weight(1f)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color(0x28FFFFFF))
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(progressOf(MusicPlayer.positionMs, MusicPlayer.durationMs))
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(theme.primary)
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatDuration(MusicPlayer.positionMs), color = RadColors.Outline, fontSize = 10.sp)
                        Text(formatDuration(MusicPlayer.durationMs), color = RadColors.Outline, fontSize = 10.sp)
                    }
                }
                Spacer(Modifier.width(14.dp))
            } else {
                Spacer(Modifier.weight(1f))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.aiotvlauncher.feature.media.SmallButton("歌词 / 全屏", onClick = onOpen)
                com.aiotvlauncher.feature.media.SmallButton("队列 ${MusicPlayer.queue.size}", onClick = onOpenPlaylist)
            }
        }
    }
}
