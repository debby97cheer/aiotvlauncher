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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.KuwoMusicEngine
import com.aiotvlauncher.data.music.MUSIC_HOT_WORDS
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicPlayerUi
import com.aiotvlauncher.data.music.MusicSearchHub
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

sealed interface MusicRoute {
    data object Home : MusicRoute
    data object Boards : MusicRoute
    data object Playlists : MusicRoute
    data object Search : MusicRoute
    data object Library : MusicRoute
    data object Netease : MusicRoute
    data object Sources : MusicRoute
    data class BoardDetail(val board: KuwoMusicEngine.BoardItem) : MusicRoute
    data class PlaylistDetail(val playlist: KuwoMusicEngine.PlaylistItem) : MusicRoute
}

private enum class LibrarySubTab(val label: String) {
    FAVORITES("收藏"),
    RECENT("最近播放"),
    LOCAL("本地音乐"),
}

private enum class SearchMode(val label: String) {
    SONGS("单曲"),
    PLAYLISTS("歌单"),
}

/**
 * 音乐 Tab（Olbyine Music TV / 宽屏体验，100% 净室原创实现）：
 * - 顶部横排导航胶囊（正在播放 / 首页 / 榜单 / 歌单 / 搜索 / 曲库 / 网易云 / 音源 + 活跃音源徽标），支持电视遥控器方向键与竖屏手机横滑；
 * - 首页：最近常听 + 精选推荐歌单 + 官方排行榜 + 今日热歌直播；
 * - 榜单 / 歌单：酷我 30+ 官方榜、热门/最新歌单与歌单搜索，进入详情一键播放全部；
 * - 搜索：单曲/歌单双模式、实时热搜词、搜索历史；
 * - 音源直通：默认走酷我 `kw:` 主键配合洛雪脚本高速解析 320K/FLAC，绝不私自回跳 B 站源。
 */
@Composable
fun MusicScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wide = LocalConfiguration.current.screenWidthDp >= 780

    var route by remember { mutableStateOf<MusicRoute>(MusicRoute.Home) }
    var lastTopRoute by remember { mutableStateOf<MusicRoute>(MusicRoute.Home) }
    var searchDialogOpen by remember { mutableStateOf(false) }
    var queueOverlayOpen by remember { mutableStateOf(false) }
    var neteaseLoginOpen by remember { mutableStateOf(false) }
    var libraryTab by remember { mutableStateOf(LibrarySubTab.FAVORITES) }

    val playerOpen = MusicPlayerUi.fullscreen
    val topNavFocus = remember { FocusRequester() }
    val contentFirstFocus = remember { FocusRequester() }

    // ── 酷我首页 / 榜单 / 歌单 / 热搜词共享状态（切换子页不重复请求） ────────
    var boards by remember { mutableStateOf<List<KuwoMusicEngine.BoardItem>>(emptyList()) }
    var hotPlaylists by remember { mutableStateOf<List<KuwoMusicEngine.PlaylistItem>>(emptyList()) }
    var newPlaylists by remember { mutableStateOf<List<KuwoMusicEngine.PlaylistItem>>(emptyList()) }
    var homeHotTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var hotWords by remember { mutableStateOf<List<String>>(MUSIC_HOT_WORDS) }
    var homeLoading by remember { mutableStateOf(false) }
    var playlistOrder by remember { mutableStateOf("hot") } // "hot" or "new"

    // ── 搜索状态 ─────────────────────────────────────────────────────────────
    var searchMode by remember { mutableStateOf(SearchMode.SONGS) }
    var query by remember { mutableStateOf("") }
    var searchHistory by remember { mutableStateOf<List<String>>(emptyList()) }
    var songResults by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var playlistResults by remember { mutableStateOf<List<KuwoMusicEngine.PlaylistItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchPage by remember { mutableIntStateOf(0) }

    // 初始化 + 后台静默预热洛雪 JS 引擎 + 并行加载 Olbyine 首页内容
    LaunchedEffect(Unit) {
        RadMusicPrefs.init(context)
        MusicLibrary.init(context)
        MusicSourceStore.init(context)
        launch(Dispatchers.IO) {
            runCatching { com.aiotvlauncher.data.js.JsRuntime.lxEnsure() }
        }
        if (boards.isEmpty() || hotPlaylists.isEmpty()) {
            homeLoading = true
            val boardsJob = async { runCatching { KuwoMusicEngine.leaderboards() }.getOrDefault(KuwoMusicEngine.FALLBACK_BOARDS) }
            val plJob = async { runCatching { KuwoMusicEngine.recommendPlaylists(order = "hot", page = 1, limit = 24) }.getOrDefault(emptyList()) }
            val hotJob = async { runCatching { KuwoMusicEngine.boardSongs("16", page = 0, limit = 25).songs }.getOrDefault(emptyList()) }
            val wordsJob = async { runCatching { KuwoMusicEngine.hotWords() }.getOrDefault(MUSIC_HOT_WORDS) }
            boards = boardsJob.await()
            hotPlaylists = plJob.await()
            homeHotTracks = hotJob.await()
            hotWords = wordsJob.await()
            homeLoading = false
        }
    }

    // 切到“最新歌单”时按需加载
    LaunchedEffect(route, playlistOrder) {
        if (route == MusicRoute.Playlists && playlistOrder == "new" && newPlaylists.isEmpty()) {
            newPlaylists = runCatching {
                KuwoMusicEngine.recommendPlaylists(order = "new", page = 1, limit = 24)
            }.getOrDefault(emptyList())
        }
    }

    fun navigateTop(target: MusicRoute) {
        route = target
        lastTopRoute = target
        if (target == MusicRoute.Search && query.isBlank()) {
            searchDialogOpen = true
        }
    }

    fun runSearch(kw: String, mode: SearchMode = searchMode, nextPage: Int = 0) {
        val clean = kw.trim()
        if (clean.isEmpty()) return
        query = clean
        searchMode = mode
        searchPage = nextPage
        searching = true
        searchError = null
        searchHistory = (listOf(clean) + searchHistory.filterNot { it == clean }).take(10)
        scope.launch {
            if (mode == SearchMode.SONGS) {
                val activeDef = MusicSourceStore.active
                val list = when (activeDef.kind) {
                    MusicSourceKind.BILI, MusicSourceKind.NETEASE -> {
                        runCatching { MusicSourceStore.source().search(clean, nextPage + 1) }
                            .getOrDefault(emptyList())
                    }
                    else -> {
                        // 洛雪脚本 / 酷我统一用酷我全曲库搜出 `kw:` ID，保证脚本满血解析 320K/FLAC
                        runCatching {
                            KuwoMusicEngine.searchSongs(clean, page = nextPage, limit = 30, sourceKey = activeDef.key)
                        }.getOrDefault(emptyList())
                    }
                }
                if (list.isNotEmpty()) {
                    songResults = if (nextPage == 0) list else (songResults + list).distinctBy { it.id }
                    searchError = null
                } else if (nextPage == 0) {
                    songResults = emptyList()
                    searchError = "未搜到「$clean」相关曲目，可尝试换个关键词或切换音源"
                }
            } else {
                val list = runCatching {
                    KuwoMusicEngine.searchPlaylists(clean, page = nextPage, limit = 24)
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) {
                    playlistResults = if (nextPage == 0) list else (playlistResults + list).distinctBy { it.id }
                    searchError = null
                } else if (nextPage == 0) {
                    playlistResults = emptyList()
                    searchError = "未搜到「$clean」相关歌单"
                }
            }
            searching = false
        }
    }

    fun playTracks(list: List<MusicTrack>, index: Int, openFullscreen: Boolean = false) {
        if (list.isEmpty()) return
        MusicPlayer.play(list, index.coerceIn(0, list.lastIndex))
        if (openFullscreen) {
            queueOverlayOpen = false
            MusicPlayerUi.fullscreen = true
        }
    }

    // 注册主内容焦点入口，让全局顶部导航栏按 ↓ 键丝滑落进 Olbyine 顶栏
    DisposableEffect(topNavFocus) {
        NavSignals.registerContentFocus(topNavFocus)
        onDispose { NavSignals.unregisterContentFocus(topNavFocus) }
    }

    DisposableEffect(Unit) {
        onDispose { MusicPlayerUi.fullscreen = false }
    }

    // 消费全局搜索页发来的音乐直播请求
    LaunchedEffect(Unit) {
        snapshotFlow { MusicSearchHub.pending }
            .filterNotNull()
            .collect { p ->
                MusicSearchHub.consume()
                MusicPlayer.play(p.tracks, p.index)
                queueOverlayOpen = false
                MusicPlayerUi.fullscreen = true
            }
    }

    // 播放状态提示自动消失
    LaunchedEffect(MusicPlayer.message) {
        if (MusicPlayer.message != null) {
            delay(4500)
            MusicPlayer.clearMessage()
        }
    }

    BackHandler(enabled = queueOverlayOpen || playerOpen || route != MusicRoute.Home) {
        if (com.aiotvlauncher.feature.search.SearchReturnHub.consume()) return@BackHandler
        when {
            queueOverlayOpen -> queueOverlayOpen = false
            playerOpen -> MusicPlayerUi.fullscreen = false
            route is MusicRoute.BoardDetail || route is MusicRoute.PlaylistDetail -> route = lastTopRoute
            else -> navigateTop(MusicRoute.Home)
        }
    }

    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val navPos = TopNavPrefs.navPos
    val navTopInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && !navPos.atBottom) 64.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "olbyineNavTopInset",
    )
    val navBottomInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && navPos.atBottom) 64.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "olbyineNavBottomInset",
    )

    Box(
        modifier
            .fillMaxSize()
            .background(OlbyinePalette.Bg)
    ) {
        if (!playerOpen) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = if (wide) 28.dp else 14.dp,
                        end = if (wide) 28.dp else 14.dp,
                        top = 10.dp + navTopInset,
                        bottom = 10.dp + navBottomInset,
                    ),
            ) {
                // ── Olbyine 顶排胶囊导航条 ─────────────────────────────────
                OlbyineTopNavBar(
                    route = route,
                    activeSourceName = MusicSourceStore.active.name,
                    hasPlayingTrack = MusicPlayer.current != null,
                    wide = wide,
                    firstNavFocus = topNavFocus,
                    onMoveDownToContent = { runCatching { contentFirstFocus.requestFocus() } },
                    onOpenNowPlaying = { MusicPlayerUi.fullscreen = true },
                    onSelectRoute = { navigateTop(it) },
                )

                // ── 轻提示条（切源成功 / 解析回退等状态） ───────────────────
                MusicPlayer.message?.let { msg ->
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(OlbyinePalette.PinkSoft)
                            .border(1.dp, OlbyinePalette.Pink.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = msg,
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── 主内容区 ───────────────────────────────────────────────
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (val r = route) {
                        MusicRoute.Home -> OlbyineHomePane(
                            recent = MusicLibrary.recent,
                            playlists = hotPlaylists,
                            boards = boards,
                            hotTracks = homeHotTracks,
                            loading = homeLoading,
                            firstContentFocus = contentFirstFocus,
                            onPlay = { list, idx -> playTracks(list, idx) },
                            onOpenPlaylist = { route = MusicRoute.PlaylistDetail(it) },
                            onOpenBoard = { route = MusicRoute.BoardDetail(it) },
                            onMorePlaylists = { navigateTop(MusicRoute.Playlists) },
                            onMoreBoards = { navigateTop(MusicRoute.Boards) },
                        )

                        MusicRoute.Boards -> OlbyineBoardsPane(
                            boards = boards,
                            wide = wide,
                            firstContentFocus = contentFirstFocus,
                            onOpenBoard = { route = MusicRoute.BoardDetail(it) },
                        )

                        MusicRoute.Playlists -> OlbyinePlaylistsPane(
                            order = playlistOrder,
                            playlists = if (playlistOrder == "new") newPlaylists else hotPlaylists,
                            wide = wide,
                            firstContentFocus = contentFirstFocus,
                            onChangeOrder = { playlistOrder = it },
                            onSearchPlaylist = {
                                searchMode = SearchMode.PLAYLISTS
                                navigateTop(MusicRoute.Search)
                                searchDialogOpen = true
                            },
                            onOpenPlaylist = { route = MusicRoute.PlaylistDetail(it) },
                        )

                        MusicRoute.Search -> OlbyineSearchPane(
                            query = query,
                            mode = searchMode,
                            hotWords = hotWords,
                            history = searchHistory,
                            songResults = songResults,
                            playlistResults = playlistResults,
                            searching = searching,
                            error = searchError,
                            wide = wide,
                            firstContentFocus = contentFirstFocus,
                            onEditQuery = { searchDialogOpen = true },
                            onChangeMode = { newMode ->
                                searchMode = newMode
                                if (query.isNotBlank()) runSearch(query, newMode, 0)
                            },
                            onPickWord = { kw -> runSearch(kw, searchMode, 0) },
                            onLoadMore = { runSearch(query, searchMode, searchPage + 1) },
                            onPlaySong = { idx -> playTracks(songResults, idx) },
                            onOpenPlaylist = { route = MusicRoute.PlaylistDetail(it) },
                        )

                        MusicRoute.Library -> OlbyineLibraryPane(
                            subTab = libraryTab,
                            firstContentFocus = contentFirstFocus,
                            onChangeTab = { libraryTab = it },
                            onPlay = { list, idx -> playTracks(list, idx) },
                        )

                        MusicRoute.Netease -> NeteasePage(
                            onPlay = { list, idx -> playTracks(list, idx) },
                            onLogin = { neteaseLoginOpen = true },
                        )

                        MusicRoute.Sources -> MusicSourcePage(
                            firstContentFocus = contentFirstFocus,
                            onSourceSwitched = {
                                if (query.isNotBlank()) {
                                    // 切源后清旧结果缓存提示，方便立即重新搜索
                                    searchError = null
                                }
                            },
                        )

                        is MusicRoute.BoardDetail -> OlbyineCollectionDetailPane(
                            title = r.board.name,
                            subtitle = r.board.info.ifBlank { "酷我官方排行榜" },
                            coverUrl = r.board.cover,
                            loadKey = "board:${r.board.id}",
                            firstContentFocus = contentFirstFocus,
                            loader = {
                                KuwoMusicEngine.boardSongs(
                                    boardId = r.board.id,
                                    page = 0,
                                    limit = 60,
                                    sourceKey = MusicSourceStore.activeKey,
                                )
                            },
                            onBack = { route = lastTopRoute },
                            onPlay = { list, idx -> playTracks(list, idx) },
                        )

                        is MusicRoute.PlaylistDetail -> OlbyineCollectionDetailPane(
                            title = r.playlist.name,
                            subtitle = listOfNotNull(
                                r.playlist.creator.takeIf { it.isNotBlank() }?.let { "创建者：$it" },
                                r.playlist.playCount.takeIf { it > 0L }?.let { "${formatPlayCount(it)} 播放" },
                            ).joinToString(" · ").ifBlank { "精选歌单" },
                            coverUrl = r.playlist.cover,
                            loadKey = "playlist:${r.playlist.id}",
                            firstContentFocus = contentFirstFocus,
                            loader = {
                                KuwoMusicEngine.playlistSongs(
                                    playlistId = r.playlist.id,
                                    page = 0,
                                    limit = 100,
                                    sourceKey = MusicSourceStore.activeKey,
                                )
                            },
                            onBack = { route = lastTopRoute },
                            onPlay = { list, idx -> playTracks(list, idx) },
                        )
                    }
                }

                // ── 底部悬浮 MiniPlayer ────────────────────────────────────
                if (MusicPlayer.current != null) {
                    Spacer(Modifier.height(10.dp))
                    OlbyineMiniPlayerBar(
                        onOpenFullscreen = { MusicPlayerUi.fullscreen = true },
                        onOpenQueue = { queueOverlayOpen = true },
                    )
                }
            }
        } else {
            MusicPlayerPage(
                onClose = { MusicPlayerUi.fullscreen = false },
                onOpenSources = {
                    MusicPlayerUi.fullscreen = false
                    navigateTop(MusicRoute.Sources)
                },
            )
        }

        // ── 右侧待播队列悬浮抽屉（非全屏态点击 MiniPlayer「队列」） ─────────
        if (queueOverlayOpen && !playerOpen) {
            OlbyineQueueOverlay(
                onDismiss = { queueOverlayOpen = false },
                onPick = { idx ->
                    MusicPlayer.playAt(idx)
                    queueOverlayOpen = false
                },
            )
        }

        // ── 搜索输入弹窗 ───────────────────────────────────────────────────
        if (searchDialogOpen) {
            TextInputPanel(
                title = if (searchMode == SearchMode.SONGS) "搜索歌曲 / 歌手 / 专辑" else "搜索歌单",
                hint = if (searchMode == SearchMode.SONGS) "例如：周杰伦 / 晴天 / 陈奕迅" else "例如：华语经典 / 深夜助眠 / 车载 DJ",
                label = "搜索",
                initial = query,
                onSubmit = { text ->
                    searchDialogOpen = false
                    runSearch(text, searchMode, 0)
                },
                onDismiss = { searchDialogOpen = false },
            )
        }

        // ── 网易云扫码登录弹窗 ─────────────────────────────────────────────
        if (neteaseLoginOpen) {
            NeteaseLoginPanel(
                onDismiss = { neteaseLoginOpen = false },
            )
        }
    }
}

// ────────────────────────── 顶部导航条 ──────────────────────────

@Composable
private fun OlbyineTopNavBar(
    route: MusicRoute,
    activeSourceName: String,
    hasPlayingTrack: Boolean,
    wide: Boolean,
    firstNavFocus: FocusRequester,
    onMoveDownToContent: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onSelectRoute: (MusicRoute) -> Unit,
) {
    val navItems: List<Pair<MusicRoute, String>> = remember {
        listOf(
            MusicRoute.Home to "首页",
            MusicRoute.Boards to "榜单",
            MusicRoute.Playlists to "歌单",
            MusicRoute.Search to "搜索",
            MusicRoute.Library to "曲库",
            MusicRoute.Netease to "网易云",
            MusicRoute.Sources to "音源",
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                    onMoveDownToContent()
                    true
                } else {
                    false
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (wide) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = 4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(listOf(OlbyinePalette.Pink, OlbyinePalette.Purple))
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("♪", color = OlbyinePalette.FocusInk, fontSize = 14.sp, fontWeight = FontWeight.Black)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Olbyine",
                    color = OlbyinePalette.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasPlayingTrack) {
                item(key = "nav_playing") {
                    OlbyinePill(
                        label = "▶ 正在播放",
                        accent = true,
                        onClick = onOpenNowPlaying,
                    )
                }
            }
            itemsIndexed(navItems, key = { _, pair -> pair.second }) { idx, (target, label) ->
                val selected = route == target ||
                    (target == MusicRoute.Boards && route is MusicRoute.BoardDetail) ||
                    (target == MusicRoute.Playlists && route is MusicRoute.PlaylistDetail)
                OlbyinePill(
                    label = label,
                    selected = selected,
                    focusRequester = if (idx == 0) firstNavFocus else null,
                    onClick = { onSelectRoute(target) },
                )
            }
        }

        if (wide) {
            OlbyinePill(
                label = "源 · ${activeSourceName.take(8)}",
                selected = route == MusicRoute.Sources,
                onClick = { onSelectRoute(MusicRoute.Sources) },
            )
        }
    }
}

// ────────────────────────── 首页 Pane ──────────────────────────

@Composable
private fun OlbyineHomePane(
    recent: List<MusicTrack>,
    playlists: List<KuwoMusicEngine.PlaylistItem>,
    boards: List<KuwoMusicEngine.BoardItem>,
    hotTracks: List<MusicTrack>,
    loading: Boolean,
    firstContentFocus: FocusRequester,
    onPlay: (List<MusicTrack>, Int) -> Unit,
    onOpenPlaylist: (KuwoMusicEngine.PlaylistItem) -> Unit,
    onOpenBoard: (KuwoMusicEngine.BoardItem) -> Unit,
    onMorePlaylists: () -> Unit,
    onMoreBoards: () -> Unit,
) {
    val activeTrackId = MusicPlayer.current?.id
    var focusAssigned = false
    fun nextFirstFocus(): FocusRequester? {
        if (focusAssigned) return null
        focusAssigned = true
        return firstContentFocus
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        // 1. 最近常听（若有历史）
        if (recent.isNotEmpty()) {
            val recentFocus = nextFirstFocus()
            item(key = "home_recent") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OlbyineShelfHeader(title = "继续聆听", subtitle = "最近播放 ${recent.size} 首")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(recent.take(12), key = { idx, t -> "rc_${idx}_${t.id}" }) { idx, track ->
                            OlbyineSquareCard(
                                title = track.title,
                                subtitle = track.artist ?: "点击继续播放",
                                coverUrl = track.cover,
                                width = 148.dp,
                                focusRequester = if (idx == 0) recentFocus else null,
                                onClick = { onPlay(recent, idx) },
                            )
                        }
                    }
                }
            }
        }

        // 2. 精选推荐歌单
        if (playlists.isNotEmpty()) {
            val plFocus = nextFirstFocus()
            item(key = "home_playlists") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OlbyineShelfHeader(
                        title = "推荐歌单",
                        subtitle = "全网热门歌单直通播放",
                        actionLabel = "全部歌单 ›",
                        onAction = onMorePlaylists,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        itemsIndexed(playlists.take(12), key = { _, p -> "pl_${p.id}" }) { idx, pl ->
                            OlbyineSquareCard(
                                title = pl.name,
                                subtitle = pl.creator.ifBlank { if (pl.songCount > 0) "${pl.songCount} 首" else "推荐歌单" },
                                coverUrl = pl.cover,
                                badge = formatPlayCount(pl.playCount).takeIf { it.isNotEmpty() },
                                width = 166.dp,
                                focusRequester = if (idx == 0) plFocus else null,
                                onClick = { onOpenPlaylist(pl) },
                            )
                        }
                    }
                }
            }
        }

        // 3. 官方排行榜
        if (boards.isNotEmpty()) {
            val boardFocus = nextFirstFocus()
            item(key = "home_boards") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OlbyineShelfHeader(
                        title = "官方排行榜",
                        subtitle = "${boards.size} 个实时榜单",
                        actionLabel = "全部榜单 ›",
                        onAction = onMoreBoards,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        itemsIndexed(boards.take(10), key = { _, b -> "bd_${b.id}" }) { idx, board ->
                            OlbyineSquareCard(
                                title = board.name,
                                subtitle = board.info.ifBlank { "每日更新" },
                                coverUrl = board.cover,
                                width = 156.dp,
                                focusRequester = if (idx == 0) boardFocus else null,
                                onClick = { onOpenBoard(board) },
                            )
                        }
                    }
                }
            }
        }

        // 4. 今日热歌直播
        if (hotTracks.isNotEmpty()) {
            val hotFocus = nextFirstFocus()
            item(key = "home_hot_header") {
                OlbyineShelfHeader(
                    title = "全网热歌",
                    subtitle = "点选即播 · 自动优先 320K / FLAC",
                    actionLabel = "播放全部",
                    onAction = { onPlay(hotTracks, 0) },
                )
            }
            itemsIndexed(hotTracks, key = { idx, t -> "hot_${idx}_${t.id}" }) { idx, track ->
                OlbyineTrackRow(
                    track = track,
                    index = idx,
                    active = activeTrackId == track.id,
                    focusRequester = if (idx == 0) hotFocus else null,
                    onClick = { onPlay(hotTracks, idx) },
                    onLongClick = { MusicLibrary.toggleFavorite(track) },
                )
            }
        } else if (loading) {
            item(key = "home_loading") {
                OlbyineEmptyState(title = "正在加载 Olbyine 音乐首页…", subtitle = "同步精选歌单、官方排行榜与今日热歌")
            }
        } else {
            item(key = "home_empty") {
                OlbyineEmptyState(title = "暂未拉取到在线曲库", subtitle = "请检查网络连接，或切换至「音源」/「搜索」页")
            }
        }
    }
}

// ────────────────────────── 榜单网格 Pane ──────────────────────────

@Composable
private fun OlbyineBoardsPane(
    boards: List<KuwoMusicEngine.BoardItem>,
    wide: Boolean,
    firstContentFocus: FocusRequester,
    onOpenBoard: (KuwoMusicEngine.BoardItem) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        OlbyineShelfHeader(
            title = "官方排行榜",
            subtitle = "共 ${boards.size} 个音乐榜单 · 点击进入完整曲目列表",
        )
        Spacer(Modifier.height(12.dp))
        if (boards.isEmpty()) {
            OlbyineEmptyState(title = "正在加载排行榜…", subtitle = "稍候片刻")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (wide) 168.dp else 142.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(boards, key = { _, b -> b.id }) { idx, board ->
                    OlbyineSquareCard(
                        title = board.name,
                        subtitle = board.info.ifBlank { "官方榜单" },
                        coverUrl = board.cover,
                        width = null,
                        focusRequester = if (idx == 0) firstContentFocus else null,
                        onClick = { onOpenBoard(board) },
                    )
                }
            }
        }
    }
}

// ────────────────────────── 歌单广场 Pane ──────────────────────────

@Composable
private fun OlbyinePlaylistsPane(
    order: String,
    playlists: List<KuwoMusicEngine.PlaylistItem>,
    wide: Boolean,
    firstContentFocus: FocusRequester,
    onChangeOrder: (String) -> Unit,
    onSearchPlaylist: () -> Unit,
    onOpenPlaylist: (KuwoMusicEngine.PlaylistItem) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OlbyinePill(
                    label = "最热歌单",
                    selected = order == "hot",
                    focusRequester = firstContentFocus,
                    onClick = { onChangeOrder("hot") },
                )
                OlbyinePill(
                    label = "最新歌单",
                    selected = order == "new",
                    onClick = { onChangeOrder("new") },
                )
            }
            OlbyinePill(label = "搜索歌单", accent = false, onClick = onSearchPlaylist)
        }
        Spacer(Modifier.height(12.dp))
        if (playlists.isEmpty()) {
            OlbyineEmptyState(title = "正在加载歌单…", subtitle = "稍候片刻")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (wide) 172.dp else 144.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(playlists, key = { _, p -> p.id }) { _, pl ->
                    OlbyineSquareCard(
                        title = pl.name,
                        subtitle = pl.creator.ifBlank { if (pl.songCount > 0) "${pl.songCount} 首" else "精选歌单" },
                        coverUrl = pl.cover,
                        badge = formatPlayCount(pl.playCount).takeIf { it.isNotEmpty() },
                        width = null,
                        onClick = { onOpenPlaylist(pl) },
                    )
                }
            }
        }
    }
}

// ────────────────────────── 搜索 Pane ──────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OlbyineSearchPane(
    query: String,
    mode: SearchMode,
    hotWords: List<String>,
    history: List<String>,
    songResults: List<MusicTrack>,
    playlistResults: List<KuwoMusicEngine.PlaylistItem>,
    searching: Boolean,
    error: String?,
    wide: Boolean,
    firstContentFocus: FocusRequester,
    onEditQuery: () -> Unit,
    onChangeMode: (SearchMode) -> Unit,
    onPickWord: (String) -> Unit,
    onLoadMore: () -> Unit,
    onPlaySong: (Int) -> Unit,
    onOpenPlaylist: (KuwoMusicEngine.PlaylistItem) -> Unit,
) {
    val activeTrackId = MusicPlayer.current?.id

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FocusableTile(
                modifier = Modifier.weight(1f),
                corner = 18.dp,
                focusedScale = 1.015f,
                baseColor = OlbyinePalette.Card,
                focusedColor = OlbyinePalette.CardHover,
                borderColor = OlbyinePalette.Border,
                focusedBorderColor = OlbyinePalette.FocusBg,
                focusRequester = firstContentFocus,
                onClick = onEditQuery,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (query.isBlank()) "点击输入歌名 / 歌手 / 歌单关键词…" else "搜索：$query",
                        color = if (query.isBlank()) OlbyinePalette.TextSecondary else OlbyinePalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = if (query.isBlank()) FontWeight.Normal else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SearchMode.entries.forEach { m ->
                OlbyinePill(label = m.label, selected = mode == m, onClick = { onChangeMode(m) })
            }
        }

        Spacer(Modifier.height(12.dp))

        if (query.isBlank() || (songResults.isEmpty() && playlistResults.isEmpty() && !searching)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (error != null) {
                    item(key = "search_err") {
                        Text(error, color = OlbyinePalette.Pink, fontSize = 13.sp)
                    }
                }
                if (history.isNotEmpty()) {
                    item(key = "search_hist") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("最近搜索", color = OlbyinePalette.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                history.forEach { word ->
                                    OlbyinePill(label = word, onClick = { onPickWord(word) })
                                }
                            }
                        }
                    }
                }
                item(key = "search_hot") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("全网热搜", color = OlbyinePalette.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            hotWords.forEach { word ->
                                OlbyinePill(label = word, onClick = { onPickWord(word) })
                            }
                        }
                    }
                }
            }
        } else if (searching && songResults.isEmpty() && playlistResults.isEmpty()) {
            OlbyineEmptyState(title = "正在搜索「$query」…", subtitle = "马上呈现曲目与封面")
        } else if (mode == SearchMode.SONGS) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                itemsIndexed(songResults, key = { idx, t -> "sr_${idx}_${t.id}" }) { idx, track ->
                    OlbyineTrackRow(
                        track = track,
                        index = idx,
                        active = activeTrackId == track.id,
                        onClick = { onPlaySong(idx) },
                        onLongClick = { MusicLibrary.toggleFavorite(track) },
                    )
                }
                item(key = "load_more") {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                        OlbyinePill(
                            label = if (searching) "正在加载更多…" else "加载下一页",
                            onClick = { if (!searching) onLoadMore() },
                        )
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (wide) 172.dp else 144.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(playlistResults, key = { _, p -> p.id }) { _, pl ->
                    OlbyineSquareCard(
                        title = pl.name,
                        subtitle = pl.creator.ifBlank { if (pl.songCount > 0) "${pl.songCount} 首" else "歌单" },
                        coverUrl = pl.cover,
                        badge = formatPlayCount(pl.playCount).takeIf { it.isNotEmpty() },
                        width = null,
                        onClick = { onOpenPlaylist(pl) },
                    )
                }
            }
        }
    }
}

// ────────────────────────── 曲库 Pane（收藏 / 最近 / 本地） ──────────────────────────

@Composable
private fun OlbyineLibraryPane(
    subTab: LibrarySubTab,
    firstContentFocus: FocusRequester,
    onChangeTab: (LibrarySubTab) -> Unit,
    onPlay: (List<MusicTrack>, Int) -> Unit,
) {
    val activeTrackId = MusicPlayer.current?.id
    val tracks = when (subTab) {
        LibrarySubTab.FAVORITES -> MusicLibrary.favorites
        LibrarySubTab.RECENT -> MusicLibrary.recent
        LibrarySubTab.LOCAL -> MusicLibrary.localTracks
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibrarySubTab.entries.forEachIndexed { idx, tab ->
                    val count = when (tab) {
                        LibrarySubTab.FAVORITES -> MusicLibrary.favorites.size
                        LibrarySubTab.RECENT -> MusicLibrary.recent.size
                        LibrarySubTab.LOCAL -> MusicLibrary.localTracks.size
                    }
                    OlbyinePill(
                        label = "${tab.label} ($count)",
                        selected = subTab == tab,
                        focusRequester = if (idx == 0) firstContentFocus else null,
                        onClick = { onChangeTab(tab) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (tracks.isNotEmpty()) {
                    OlbyinePill(label = "播放全部", accent = true) { onPlay(tracks, 0) }
                }
                if (subTab == LibrarySubTab.RECENT && tracks.isNotEmpty()) {
                    OlbyinePill(label = "清空记录") { MusicLibrary.clearRecent() }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        if (tracks.isEmpty()) {
            val (emptyTitle, emptySub) = when (subTab) {
                LibrarySubTab.FAVORITES -> "还没有收藏的歌曲" to "在任意歌曲上长按确认键或在全屏播放页点击红心即可收藏"
                LibrarySubTab.RECENT -> "最近播放记录为空" to "播放任意歌曲后会自动记录在这里"
                LibrarySubTab.LOCAL -> "暂无本地音乐" to "可通过「商店 → 扫码传文件」将手机上的 MP3 / FLAC 传到电视离线播放"
            }
            OlbyineEmptyState(title = emptyTitle, subtitle = emptySub)
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                itemsIndexed(tracks, key = { idx, t -> "lib_${subTab.name}_${idx}_${t.id}" }) { idx, track ->
                    OlbyineTrackRow(
                        track = track,
                        index = idx,
                        active = activeTrackId == track.id,
                        onClick = { onPlay(tracks, idx) },
                        onLongClick = {
                            if (subTab == LibrarySubTab.LOCAL) {
                                MusicLibrary.removeLocalTrack(track)
                            } else {
                                MusicLibrary.toggleFavorite(track)
                            }
                        },
                    )
                }
            }
        }
    }
}

// ────────────────────────── 榜单 / 歌单详情 Pane ──────────────────────────

@Composable
private fun OlbyineCollectionDetailPane(
    title: String,
    subtitle: String,
    coverUrl: String?,
    loadKey: String,
    firstContentFocus: FocusRequester,
    loader: suspend () -> KuwoMusicEngine.CollectionDetail,
    onBack: () -> Unit,
    onPlay: (List<MusicTrack>, Int) -> Unit,
) {
    var detail by remember(loadKey) { mutableStateOf<KuwoMusicEngine.CollectionDetail?>(null) }
    var loading by remember(loadKey) { mutableStateOf(true) }
    var error by remember(loadKey) { mutableStateOf<String?>(null) }

    LaunchedEffect(loadKey) {
        loading = true
        error = null
        runCatching { loader() }
            .onSuccess {
                detail = it
                if (it.songs.isEmpty()) error = "当前列表暂无可播曲目"
            }
            .onFailure { error = "加载失败：${it.message ?: "网络异常"}" }
        loading = false
    }

    val songs = detail?.songs.orEmpty()
    val displayTitle = detail?.title?.ifBlank { title } ?: title
    val displayCover = detail?.cover ?: coverUrl
    val displayDesc = detail?.desc?.ifBlank { subtitle } ?: subtitle
    val activeTrackId = MusicPlayer.current?.id

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(OlbyinePalette.Card)
                .border(1.dp, OlbyinePalette.Border, RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MusicCover(
                url = displayCover,
                modifier = Modifier.size(86.dp),
                corner = 12.dp,
                fallbackText = displayTitle.ifBlank { "♪" },
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    color = OlbyinePalette.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = displayDesc,
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OlbyinePill("‹ 返回", onClick = onBack)
                    if (songs.isNotEmpty()) {
                        OlbyinePill(
                            label = "▶ 播放全部 (${songs.size})",
                            accent = true,
                            focusRequester = firstContentFocus,
                            onClick = { onPlay(songs, 0) },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        when {
            loading -> OlbyineEmptyState(title = "正在加载曲目列表…", subtitle = displayTitle)
            error != null -> OlbyineEmptyState(title = error!!, subtitle = "可返回查看其它榜单或歌单")
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(songs, key = { idx, t -> "dt_${idx}_${t.id}" }) { idx, track ->
                        OlbyineTrackRow(
                            track = track,
                            index = idx,
                            active = activeTrackId == track.id,
                            onClick = { onPlay(songs, idx) },
                            onLongClick = { MusicLibrary.toggleFavorite(track) },
                        )
                    }
                }
            }
        }
    }
}

// ────────────────────────── 公共小组件 ──────────────────────────

@Composable
private fun OlbyineShelfHeader(
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = title,
                color = OlbyinePalette.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            OlbyinePill(label = actionLabel, onClick = onAction)
        }
    }
}

@Composable
private fun OlbyineEmptyState(title: String, subtitle: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = title,
                color = OlbyinePalette.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                color = OlbyinePalette.TextSecondary,
                fontSize = 12.5.sp,
            )
        }
    }
}

@Composable
private fun OlbyineQueueOverlay(
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    val queue = MusicPlayer.queue
    val curIdx = MusicPlayer.index
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000)),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .width(380.dp)
                .background(OlbyinePalette.PanelDark)
                .border(1.dp, OlbyinePalette.Border)
                .padding(18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "待播队列 (${queue.size})",
                    color = OlbyinePalette.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                OlbyinePill("关闭", onClick = onDismiss)
            }
            Spacer(Modifier.height(12.dp))
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(queue, key = { idx, t -> "qo_${idx}_${t.id}" }) { idx, track ->
                    OlbyineTrackRow(
                        track = track,
                        index = idx,
                        active = idx == curIdx,
                        onClick = { onPick(idx) },
                    )
                }
            }
        }
    }
}
