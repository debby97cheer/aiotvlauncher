package com.aiotvlauncher.feature.bili

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliDanmakuApi
import com.aiotvlauncher.data.bili.BiliDashResult
import com.aiotvlauncher.data.bili.BiliDetail
import com.aiotvlauncher.data.bili.BiliPage
import com.aiotvlauncher.data.bili.BiliReply
import com.aiotvlauncher.data.bili.BiliSearchHub
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliSocial
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.bili.formatBiliDuration
import com.aiotvlauncher.data.bili.formatCount
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.player.DanmakuConfig
import com.aiotvlauncher.feature.player.DanmakuItem
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface BiliRoute {
    data object Home : BiliRoute
    data object Dynamic : BiliRoute
    data object Live : BiliRoute
    data object Mine : BiliRoute
    data object Search : BiliRoute
    data object Settings : BiliRoute
    data object Profile : BiliRoute
    data class Favorites(val folderId: Long = 0, val title: String = "我的收藏") : BiliRoute
    data class Detail(val video: BiliVideo) : BiliRoute
    data class Comments(
        val video: BiliVideo,
        val aid: Long,
        val title: String,
    ) : BiliRoute
}

private enum class BiliChannel(val label: String) {
    RECOMMEND("推荐"),
    POPULAR("热门"),
    BANGUMI("番剧"),
    GUOCHUANG("国创"),
    CINEMA("放映厅"),
    CATEGORY("分区"),
}

private enum class BiliPopularSub(val label: String) {
    HOT("综合热门"),
    WEEKLY("每周必看"),
    PRECIOUS("入站必刷"),
    RANK("全站排行"),
}

private enum class BiliMineSub(val label: String) {
    HISTORY("历史记录"),
    WATCH_LATER("稍后再看"),
    FAVORITES("我的收藏"),
}

private data class BiliEditRequest(
    val title: String,
    val hint: String,
    val initial: String,
    val onSave: (String) -> Unit,
)

/**
 * 哔哩哔哩（BiliSail 晴湾架构）Tab：
 * - 左侧固定深岩蓝导航栏（首页 / 动态 / 直播 / 我的 / 搜索 / 设置 + 底部账号状态）；
 * - 首页频道条（推荐 / 热门[综合/每周必看/入站必刷/排行] / 番剧 / 国创 / 放映厅 / 分区）；
 * - 搜索发现（热搜 Top10 + 搜索历史 + 排序与时长筛选）；
 * - 视频详情（宽屏双栏：左侧播放/简介/分 P，右侧相关推荐与实时评论区可一键切换）。
 */
@Composable
fun BiliScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wide = LocalConfiguration.current.screenWidthDp >= 840

    var route by remember { mutableStateOf<BiliRoute>(BiliRoute.Home) }
    var channel by remember { mutableStateOf(BiliChannel.RECOMMEND) }
    var popularSub by remember { mutableStateOf(BiliPopularSub.HOT) }
    var selectedRegionKey by remember {
        mutableStateOf(BiliSettings.visibleRegions.firstOrNull()?.key ?: "region:1")
    }
    var cinemaType by remember { mutableIntStateOf(2) } // 2 电影 / 5 电视剧 / 3 纪录片
    var weeklyIssue by remember { mutableIntStateOf(0) }
    var weeklyIssues by remember { mutableStateOf<List<Triple<Int, String, String>>>(emptyList()) }

    var videos by remember { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableIntStateOf(1) }

    var liveRooms by remember { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var liveLoading by remember { mutableStateOf(false) }

    var mineSub by remember { mutableStateOf(BiliMineSub.HISTORY) }
    var loadedMineSub by remember { mutableStateOf<BiliMineSub?>(null) }
    var mineList by remember { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var mineLoading by remember { mutableStateOf(false) }
    var mineError by remember { mutableStateOf<String?>(null) }

    val navStack = remember { BiliReturnStack() }
    var restoreTargetRoute by remember { mutableStateOf<BiliRoute?>(null) }
    var restoreFocusTick by remember { mutableIntStateOf(0) }
    var playerClosedTick by remember { mutableIntStateOf(0) }

    // 提升所有海报墙与列表的滚动状态到 BiliScreen 顶层，进出详情页或播放器后绝不重置回顶部
    val homeGridState = rememberLazyGridState()
    val liveGridState = rememberLazyGridState()
    val mineGridState = rememberLazyGridState()
    val searchGridState = rememberLazyGridState()
    val dynamicListState = rememberLazyListState()
    val dynamicStateHolder = remember { BiliDynamicStateHolder() }
    val favoritesGridState = rememberLazyGridState()
    val favoritesStateHolder = remember { BiliFavoritesStateHolder() }

    var keyword by remember { mutableStateOf("") }
    var searchOrder by remember { mutableStateOf("totalrank") }
    var searchDuration by remember { mutableIntStateOf(0) }
    var searchResults by remember { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var hotWords by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchOpen by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }

    var notice by remember { mutableStateOf<String?>(null) }
    var playError by remember { mutableStateOf<String?>(null) }
    var lastPlay by remember { mutableStateOf<Triple<BiliVideo, Long, String?>?>(null) }
    var resolving by remember { mutableStateOf(false) }
    var editRequest by remember { mutableStateOf<BiliEditRequest?>(null) }
    var loginOpen by remember { mutableStateOf(false) }

    fun loadHomeFeed(targetPage: Int, append: Boolean = false) {
        loading = true
        error = null
        scope.launch {
            val r = runCatching {
                when (channel) {
                    BiliChannel.RECOMMEND -> BiliApi.recommendFeed(targetPage)
                    BiliChannel.POPULAR -> when (popularSub) {
                        BiliPopularSub.HOT -> BiliApi.popular(targetPage)
                        BiliPopularSub.WEEKLY -> {
                            if (weeklyIssues.isEmpty()) weeklyIssues = BiliApi.weeklySeriesList()
                            val num = if (weeklyIssue > 0) weeklyIssue
                            else weeklyIssues.firstOrNull()?.first ?: 0
                            if (num > 0) {
                                weeklyIssue = num
                                BiliApi.weeklySeriesOne(num)
                            } else BiliApi.popular(1)
                        }
                        BiliPopularSub.PRECIOUS -> if (targetPage == 1) BiliApi.precious() else emptyList()
                        BiliPopularSub.RANK -> if (targetPage == 1) BiliApi.ranking(0) else emptyList()
                    }
                    BiliChannel.BANGUMI -> BiliApi.pgcIndex(1, targetPage)
                    BiliChannel.GUOCHUANG -> BiliApi.pgcIndex(4, targetPage)
                    BiliChannel.CINEMA -> BiliApi.pgcIndex(cinemaType, targetPage)
                    BiliChannel.CATEGORY -> {
                        val rid = selectedRegionKey.removePrefix("region:").removePrefix("rank:").toIntOrNull() ?: 1
                        if (selectedRegionKey.startsWith("rank:")) {
                            if (targetPage == 1) BiliApi.ranking(rid) else emptyList()
                        } else {
                            BiliApi.region(rid, targetPage)
                        }
                    }
                }
            }
            r.onSuccess { rawList ->
                val filtered = if (channel == BiliChannel.RECOMMEND) BiliSettings.filterVideos(rawList) else rawList
                videos = if (append) (videos + filtered).distinctBy { it.bvid } else filtered
                if (filtered.isEmpty() && !append) error = "当前频道暂无可用内容"
            }.onFailure { err ->
                error = "加载失败：${err.message ?: "网络异常"}"
            }
            loading = false
        }
    }

    fun loadLive() {
        liveLoading = true
        scope.launch {
            runCatching { BiliApi.liveRecommend(1) }
                .onSuccess { liveRooms = it }
                .onFailure { notice = "直播列表加载失败：${it.message}" }
            liveLoading = false
        }
    }

    fun loadMine() {
        if (!BiliSettings.isLoggedIn) {
            mineList = emptyList()
            mineError = "扫码登录 B 站后可同步历史记录与稍后再看"
            return
        }
        mineLoading = true
        mineError = null
        scope.launch {
            val res = runCatching {
                when (mineSub) {
                    BiliMineSub.HISTORY -> BiliApi.watchHistory()
                    BiliMineSub.WATCH_LATER -> BiliApi.watchLater()
                    BiliMineSub.FAVORITES -> emptyList()
                }
            }
            res.onSuccess {
                mineList = it
                if (it.isEmpty() && mineSub != BiliMineSub.FAVORITES) mineError = "暂无记录"
            }.onFailure { mineError = "读取失败：${it.message}" }
            mineLoading = false
        }
    }

    fun runSearch(q: String, targetPage: Int = 1) {
        val clean = q.trim()
        if (clean.isEmpty()) return
        keyword = clean
        BiliSettings.recordSearch(clean)
        if (targetPage == 1) {
            navStack.clearAnchor(BiliRoute.Search)
            if (restoreTargetRoute == BiliRoute.Search) restoreTargetRoute = null
            scope.launch { runCatching { searchGridState.scrollToItem(0) } }
        }
        route = BiliRoute.Search
        searching = true
        error = null
        scope.launch {
            runCatching {
                BiliApi.searchAdvanced(clean, targetPage, order = searchOrder, duration = searchDuration)
            }
                .onSuccess { list ->
                    searchResults = if (targetPage == 1) list else (searchResults + list).distinctBy { it.bvid }
                    if (list.isEmpty() && targetPage == 1) error = "没有搜到「$clean」相关视频"
                }
                .onFailure { error = "搜索失败：${it.message ?: "网络异常"}" }
            searching = false
        }
    }

    fun playVideo(video: BiliVideo, cid: Long, partTitle: String? = null, partDurationSec: Long = 0L) {
        if (resolving) return
        lastPlay = Triple(video, cid, partTitle)
        resolving = true
        playError = null
        notice = null
        scope.launch {
            try {
            // 直播间 / PGC 番剧分支
            if (video.liveRoomId > 0L) {
                val stream = runCatching { BiliApi.resolveLiveStream(video.liveRoomId) }.getOrElse {
                    playError = "直播取流失败：${it.message}"
                    notice = playError
                    return@launch
                }
                PlaybackHub.open(
                    PlaybackHub.Request(
                        title = "${video.title} · 直播",
                        overview = video.up,
                        backdrop = video.cover,
                        lines = listOf(CmsApi.Line("B站直播", listOf(CmsApi.Episode("直播流", stream.url)))),
                        lineIndex = 0,
                        episodeIndex = 0,
                        headers = stream.headers,
                        libraryId = "bili_live:${video.liveRoomId}",
                        kind = MediaKind.BILI,
                    )
                )
                return@launch
            }
            if (video.seasonId > 0L) {
                val pgc = runCatching { BiliApi.resolvePgcStream(video.seasonId) }.getOrElse {
                    playError = "番剧/影视取流失败：${it.message}"
                    notice = playError
                    return@launch
                }
                val (epTitle, _, stream) = pgc
                PlaybackHub.open(
                    PlaybackHub.Request(
                        title = "${video.title} · $epTitle",
                        overview = video.desc,
                        backdrop = video.cover,
                        lines = listOf(CmsApi.Line("B站番剧", listOf(CmsApi.Episode(epTitle, stream.url)))),
                        lineIndex = 0,
                        episodeIndex = 0,
                        headers = stream.headers,
                        libraryId = "bili_ss:${video.seasonId}",
                        kind = MediaKind.BILI,
                    )
                )
                return@launch
            }

            val qn = BiliSettings.quality.qn
            val durSec = partDurationSec.takeIf { it > 0L } ?: video.durationSec
            var dash: BiliDashResult? = null
            var streamUrl = ""
            var streamHeaders: Map<String, String> = emptyMap()
            var viaGuest = false
            var usedDash = false

            if (qn > 80) {
                dash = runCatching {
                    BiliApi.resolveDash(video.bvid, cid, qn, durSec * 1000L)
                }.getOrNull()
                if (dash != null) {
                    usedDash = true
                    streamHeaders = dash.headers
                    viaGuest = dash.viaGuest
                }
            }
            if (!usedDash) {
                val stream = runCatching { BiliApi.resolveStream(video.bvid, cid) }
                    .getOrElse {
                        playError = "取流失败：${it.message ?: "网络异常"}"
                        notice = playError
                        return@launch
                    }
                streamUrl = stream.url
                streamHeaders = stream.headers
                viaGuest = stream.viaGuest
            }

            val danmaku = if (BiliSettings.danmakuEnabled) {
                withTimeoutOrNull(2500L) {
                    runCatching { BiliDanmakuApi.load(cid) }.getOrDefault(emptyList())
                }.orEmpty()
            } else emptyList()

            val dashFallback: (suspend () -> Pair<String, Map<String, String>>?)? = if (usedDash) {
                {
                    runCatching {
                        val s = BiliApi.resolveStream(video.bvid, cid, qn = 64)
                        s.url to s.headers
                    }.getOrNull()
                }
            } else null

            PlaybackHub.open(
                PlaybackHub.Request(
                    title = partTitle?.takeIf { it.isNotBlank() }?.let { "${video.title} · $it" } ?: video.title,
                    overview = video.desc,
                    backdrop = video.cover,
                    lines = listOf(
                        CmsApi.Line("B 站", listOf(CmsApi.Episode(partTitle ?: video.title, streamUrl)))
                    ),
                    lineIndex = 0,
                    episodeIndex = 0,
                    headers = streamHeaders,
                    libraryId = "bili:${video.bvid}:$cid",
                    kind = MediaKind.BILI,
                    dashMpdPath = dash?.mpdPath,
                    dashFallbackResolver = dashFallback,
                    danmaku = danmaku.map {
                        DanmakuItem(it.timeMs, it.text, it.color, it.fontSize, it.mode)
                    },
                    danmakuConfig = DanmakuConfig(
                        lanes = BiliSettings.danmakuLanes,
                        maxOnScreen = BiliSettings.danmakuLanes * 5,
                        durationMs = BiliSettings.danmakuSpeedMs.toFloat(),
                        laneGapMs = (BiliSettings.danmakuSpeedMs / 3).toLong().coerceAtLeast(1200L),
                        fontScale = BiliSettings.danmakuFontScale,
                        opacity = BiliSettings.danmakuOpacity,
                        area = BiliSettings.danmakuArea,
                        showTop = BiliSettings.danmakuTopEnabled,
                        showBottom = BiliSettings.danmakuBottomEnabled,
                        blockColorful = BiliSettings.danmakuBlockColorful,
                    ),
                    danmakuEnabled = BiliSettings.danmakuEnabled,
                )
            )
            notice = when {
                usedDash && dash != null -> "已使用 DASH ${BiliSettings.quality.label}（${dash.videoHeight}p · ${BiliSettings.cdnMode.label}）"
                viaGuest -> "已切换访客通道取流（${BiliSettings.cdnMode.label}）"
                else -> "正在播放 · ${BiliSettings.cdnMode.label}"
            }
            } finally {
                resolving = false
            }
        }
    }

    LaunchedEffect(channel, popularSub, selectedRegionKey, cinemaType, weeklyIssue, page) {
        loadHomeFeed(page, append = page > 1)
    }

    LaunchedEffect(route) {
        when (route) {
            BiliRoute.Live -> if (liveRooms.isEmpty()) loadLive()
            BiliRoute.Search -> if (hotWords.isEmpty()) hotWords = BiliApi.searchTrending()
            else -> Unit
        }
    }

    LaunchedEffect(route, mineSub, BiliSettings.isLoggedIn) {
        if (!BiliSettings.isLoggedIn) {
            loadedMineSub = null
        }
        if (route == BiliRoute.Mine && mineSub != BiliMineSub.FAVORITES) {
            if (loadedMineSub != mineSub || (mineList.isEmpty() && mineError == null)) {
                loadedMineSub = mineSub
                loadMine()
            }
        }
    }

    val playerOpen = PlaybackHub.request != null
    var wasPlayerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(playerOpen) {
        if (wasPlayerOpen && !playerOpen) {
            playerClosedTick++
            if (route !is BiliRoute.Detail && navStack.anchorFor(route) != null) {
                restoreTargetRoute = route
                restoreFocusTick++
            }
        }
        wasPlayerOpen = playerOpen
    }

    LaunchedEffect(Unit) {
        snapshotFlow { BiliSearchHub.pending }
            .filterNotNull()
            .collect { video ->
                BiliSearchHub.consume()
                navStack.push(route, video.bvid)
                restoreTargetRoute = null
                route = BiliRoute.Detail(video)
            }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(4000)
            notice = null
        }
    }

    fun navigatePrimary(target: BiliRoute) {
        navStack.clearStack()
        restoreTargetRoute = null
        if (target == BiliRoute.Search && keyword.isBlank()) searchOpen = true
        route = target
    }

    fun openDetail(source: BiliRoute, video: BiliVideo, anchorKey: String = video.bvid) {
        navStack.push(source, anchorKey)
        restoreTargetRoute = null
        route = BiliRoute.Detail(video)
    }

    fun openDirectPlay(source: BiliRoute, video: BiliVideo, cid: Long) {
        navStack.recordAnchor(source, video.bvid)
        playVideo(video, cid)
    }

    fun resetHomeScroll() {
        navStack.clearAnchor(BiliRoute.Home)
        if (restoreTargetRoute == BiliRoute.Home) restoreTargetRoute = null
        scope.launch { runCatching { homeGridState.scrollToItem(0) } }
    }

    fun backToPrevious() {
        if (route is BiliRoute.Detail && com.aiotvlauncher.feature.search.SearchReturnHub.consume()) return
        val target = navStack.popOrHome()
        route = target
        if (navStack.anchorFor(target) != null) {
            restoreTargetRoute = target
            restoreFocusTick++
        } else {
            restoreTargetRoute = null
        }
    }

    BackHandler(enabled = route != BiliRoute.Home) {
        when (val current = route) {
            is BiliRoute.Comments -> route = BiliRoute.Detail(current.video)
            is BiliRoute.Detail, is BiliRoute.Favorites -> backToPrevious()
            else -> navigatePrimary(BiliRoute.Home)
        }
    }

    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val navPos = TopNavPrefs.navPos
    val navTopInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && !navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "biliNavTopInset",
    )
    val navBottomInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "biliNavBottomInset",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BiliColors.Canvas),
    ) {
        Row(Modifier.fillMaxSize()) {
            // ── BiliSail 晴湾左侧侧边栏（宽屏，底色直抵顶边无缝沉浸） ────────────────
            if (wide) {
                BiliSailSidebar(
                    current = route,
                    topInset = navTopInset,
                    bottomInset = navBottomInset,
                    onNavigate = { target -> navigatePrimary(target) },
                    onAccount = {
                        if (BiliSettings.isLoggedIn) {
                            navStack.clearStack()
                            restoreTargetRoute = null
                            route = BiliRoute.Profile
                        } else {
                            loginOpen = true
                        }
                    },
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        top = 14.dp + navTopInset,
                        bottom = 14.dp + navBottomInset,
                    ),
            ) {
                if (!wide) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 10.dp),
                    ) {
                        val navs = listOf(
                            BiliRoute.Home to "首页",
                            BiliRoute.Dynamic to "动态",
                            BiliRoute.Live to "直播",
                            BiliRoute.Mine to "我的",
                            BiliRoute.Search to "搜索",
                            BiliRoute.Settings to "设置",
                        )
                        items(navs, key = { it.second }) { (dest, label) ->
                            BiliChip(label, selected = route == dest) {
                                navigatePrimary(dest)
                            }
                        }
                    }
                }

                if (notice != null) {
                    Text(
                        notice!!,
                        color = BiliColors.Pink,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(BiliColors.PinkSoft)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                }

                Box(Modifier.weight(1f)) {
                    when (val r = route) {
                        BiliRoute.Home -> BiliSailHomePane(
                            channel = channel,
                            popularSub = popularSub,
                            selectedRegionKey = selectedRegionKey,
                            cinemaType = cinemaType,
                            weeklyIssue = weeklyIssue,
                            weeklyIssues = weeklyIssues,
                            videos = videos,
                            loading = loading,
                            error = error,
                            gridState = homeGridState,
                            restoreFocusKey = navStack.anchorFor(BiliRoute.Home),
                            restoreFocusTick = if (restoreTargetRoute == BiliRoute.Home) restoreFocusTick else 0,
                            onSelectChannel = { ch ->
                                channel = ch
                                page = 1
                                videos = emptyList()
                                resetHomeScroll()
                            },
                            onSelectPopularSub = { sub ->
                                popularSub = sub
                                page = 1
                                videos = emptyList()
                                resetHomeScroll()
                            },
                            onSelectRegion = { key ->
                                selectedRegionKey = key
                                page = 1
                                videos = emptyList()
                                resetHomeScroll()
                            },
                            onSelectCinema = { t ->
                                cinemaType = t
                                page = 1
                                videos = emptyList()
                                resetHomeScroll()
                            },
                            onSelectWeekly = { num ->
                                weeklyIssue = num
                                page = 1
                                videos = emptyList()
                                resetHomeScroll()
                            },
                            onRefresh = {
                                resetHomeScroll()
                                if (page != 1) page = 1 else loadHomeFeed(1, append = false)
                            },
                            onLoadMore = { page += 1 },
                            onOpenVideo = { v ->
                                if (v.liveRoomId > 0L || v.seasonId > 0L) {
                                    openDirectPlay(BiliRoute.Home, v, v.cid)
                                } else {
                                    openDetail(BiliRoute.Home, v)
                                }
                            },
                            onOpenSearch = { searchOpen = true },
                        )

                        BiliRoute.Dynamic -> BiliDynamicPage(
                            onBack = { navigatePrimary(BiliRoute.Home) },
                            onOpenVideo = { video, dynamicId ->
                                openDetail(BiliRoute.Dynamic, video, anchorKey = dynamicId)
                            },
                            onLogin = { loginOpen = true },
                            listState = dynamicListState,
                            stateHolder = dynamicStateHolder,
                            restoreFocusKey = navStack.anchorFor(BiliRoute.Dynamic),
                            restoreFocusTick = if (restoreTargetRoute == BiliRoute.Dynamic) restoreFocusTick else 0,
                        )

                        BiliRoute.Live -> BiliSailLivePane(
                            rooms = liveRooms,
                            loading = liveLoading,
                            gridState = liveGridState,
                            restoreFocusKey = navStack.anchorFor(BiliRoute.Live),
                            restoreFocusTick = if (restoreTargetRoute == BiliRoute.Live) restoreFocusTick else 0,
                            onRefresh = {
                                navStack.clearAnchor(BiliRoute.Live)
                                if (restoreTargetRoute == BiliRoute.Live) restoreTargetRoute = null
                                scope.launch { runCatching { liveGridState.scrollToItem(0) } }
                                loadLive()
                            },
                            onOpenRoom = { openDirectPlay(BiliRoute.Live, it, 0L) },
                        )

                        BiliRoute.Mine -> BiliSailMinePane(
                            sub = mineSub,
                            items = mineList,
                            loading = mineLoading,
                            error = mineError,
                            gridState = mineGridState,
                            restoreFocusKey = navStack.anchorFor(BiliRoute.Mine),
                            restoreFocusTick = if (restoreTargetRoute == BiliRoute.Mine) restoreFocusTick else 0,
                            onSelectSub = {
                                if (mineSub != it) {
                                    mineSub = it
                                    loadedMineSub = null
                                    mineList = emptyList()
                                    mineError = null
                                    navStack.clearAnchor(BiliRoute.Mine)
                                    if (restoreTargetRoute == BiliRoute.Mine) restoreTargetRoute = null
                                    scope.launch { runCatching { mineGridState.scrollToItem(0) } }
                                }
                            },
                            onOpenVideo = { openDetail(BiliRoute.Mine, it) },
                            onOpenFavorites = { fid, title ->
                                navStack.push(BiliRoute.Mine)
                                restoreTargetRoute = null
                                route = BiliRoute.Favorites(fid, title)
                            },
                            onLogin = { loginOpen = true },
                            onRefresh = {
                                navStack.clearAnchor(BiliRoute.Mine)
                                if (restoreTargetRoute == BiliRoute.Mine) restoreTargetRoute = null
                                scope.launch { runCatching { mineGridState.scrollToItem(0) } }
                                loadedMineSub = mineSub
                                loadMine()
                            },
                        )

                        BiliRoute.Search -> BiliSailSearchPane(
                            query = keyword,
                            order = searchOrder,
                            duration = searchDuration,
                            hotWords = hotWords,
                            results = searchResults,
                            searching = searching,
                            error = error,
                            gridState = searchGridState,
                            restoreFocusKey = navStack.anchorFor(BiliRoute.Search),
                            restoreFocusTick = if (restoreTargetRoute == BiliRoute.Search) restoreFocusTick else 0,
                            onEditQuery = { searchOpen = true },
                            onSelectOrder = {
                                searchOrder = it
                                if (keyword.isNotBlank()) runSearch(keyword, 1)
                            },
                            onSelectDuration = {
                                searchDuration = it
                                if (keyword.isNotBlank()) runSearch(keyword, 1)
                            },
                            onPickKeyword = { runSearch(it, 1) },
                            onClearHistory = { BiliSettings.clearSearchHistory() },
                            onOpenVideo = { openDetail(BiliRoute.Search, it) },
                        )

                        BiliRoute.Profile -> BiliProfilePage(
                            onBack = { navigatePrimary(BiliRoute.Home) },
                            onFavorites = { id, title ->
                                navStack.push(BiliRoute.Profile)
                                restoreTargetRoute = null
                                route = BiliRoute.Favorites(id, title)
                            },
                            onDynamic = { navigatePrimary(BiliRoute.Dynamic) },
                            onSwitchAccount = { BiliSettings.logout(); loginOpen = true },
                        )

                        is BiliRoute.Favorites -> BiliFavoritesPage(
                            folderId = r.folderId,
                            title = r.title,
                            onBack = { backToPrevious() },
                            onOpenVideo = { openDetail(r, it) },
                            onLogin = { loginOpen = true },
                            gridState = favoritesGridState,
                            stateHolder = favoritesStateHolder,
                            restoreFocusKey = navStack.anchorFor(r),
                            restoreFocusTick = if (restoreTargetRoute == r) restoreFocusTick else 0,
                        )

                        BiliRoute.Settings -> BiliSettingsPage(
                            onBack = { navigatePrimary(BiliRoute.Home) },
                            onSettingsChanged = {
                                resetHomeScroll()
                                if (page != 1) page = 1 else loadHomeFeed(1, append = false)
                            },
                            editText = { title, hint, initial, onSave ->
                                editRequest = BiliEditRequest(title, hint, initial, onSave)
                            },
                            onLogin = { loginOpen = true },
                            onSwitchAccount = { loginOpen = true },
                            onProfile = { route = BiliRoute.Profile },
                        )

                        is BiliRoute.Detail -> BiliSailDetailPane(
                            video = r.video,
                            wide = wide,
                            resolving = resolving,
                            playError = playError,
                            playerClosedTick = playerClosedTick,
                            onRetryPlay = {
                                lastPlay?.let { (v, c, p) -> playVideo(v, c, p) }
                            },
                            onBack = { backToPrevious() },
                            onPlay = { v, cid, part, durSec -> playVideo(v, cid, part, durSec) },
                            onOpenRelated = { rel -> openDetail(r, rel) },
                            onFullComments = { aid, t -> route = BiliRoute.Comments(r.video, aid, t) },
                            onLogin = { loginOpen = true },
                        )

                        is BiliRoute.Comments -> BiliCommentsPanel(
                            aid = r.aid,
                            title = r.title,
                            onDismiss = { route = BiliRoute.Detail(r.video) },
                        )
                    }
                }
            }
        }

        if (searchOpen) {
            TextInputPanel(
                title = "搜索 B 站视频",
                hint = "支持 BV 号、UP 主、番剧及关键词",
                label = "搜索",
                initial = keyword,
                onDismiss = { searchOpen = false },
                onSubmit = { q ->
                    searchOpen = false
                    runSearch(q, 1)
                },
            )
        }

        editRequest?.let { req ->
            TextInputPanel(
                title = req.title,
                hint = req.hint,
                label = "保存",
                initial = req.initial,
                onDismiss = { editRequest = null },
                onSubmit = { v ->
                    editRequest = null
                    req.onSave(v)
                },
            )
        }

        if (loginOpen) {
            BiliLoginPanel(
                onDismiss = { loginOpen = false },
            )
        }
    }
}

@Composable
private fun BiliSailSidebar(
    current: BiliRoute,
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
    bottomInset: androidx.compose.ui.unit.Dp = 0.dp,
    onNavigate: (BiliRoute) -> Unit,
    onAccount: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(136.dp)
            .fillMaxHeight()
            .background(BiliColors.Surface)
            .border(1.dp, BiliColors.Border)
            .padding(
                start = 12.dp,
                end = 12.dp,
                top = 16.dp + topInset,
                bottom = 16.dp + bottomInset,
            ),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(BiliColors.Pink)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "BiliSail",
                    color = BiliColors.Pink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(6.dp))

            val primary = listOf(
                BiliRoute.Home to "首页",
                BiliRoute.Dynamic to "动态",
                BiliRoute.Live to "直播",
                BiliRoute.Mine to "我的",
                BiliRoute.Search to "搜索",
                BiliRoute.Settings to "设置",
            )
            primary.forEach { (dest, label) ->
                val selected = current == dest ||
                    (dest == BiliRoute.Home && (current is BiliRoute.Detail || current is BiliRoute.Comments))
                FocusableTile(
                    modifier = Modifier.fillMaxWidth(),
                    corner = 10.dp,
                    focusedScale = 1.02f,
                    baseColor = if (selected) BiliColors.PinkSoft else Color.Transparent,
                    focusedColor = BiliColors.Elevated,
                    borderColor = if (selected) BiliColors.Pink.copy(alpha = 0.6f) else Color.Transparent,
                    focusedBorderColor = Color.White,
                    onClick = { onNavigate(dest) },
                ) {
                    Text(
                        label,
                        color = if (selected) BiliColors.Pink else Color(0xFFA2A7AE),
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // 底部账号状态
        FocusableTile(
            modifier = Modifier.fillMaxWidth(),
            corner = 10.dp,
            focusedScale = 1.02f,
            baseColor = BiliColors.Panel,
            focusedColor = BiliColors.Elevated,
            borderColor = BiliColors.Border,
            focusedBorderColor = BiliColors.Pink,
            onClick = onAccount,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(BiliColors.PinkSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    if (BiliSettings.face.isNotBlank()) {
                        AsyncImage(
                            model = BiliSettings.face,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            if (BiliSettings.isLoggedIn) BiliSettings.uname.take(1).ifBlank { "B" } else "登",
                            color = BiliColors.Pink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (BiliSettings.isLoggedIn) BiliSettings.uname.ifBlank { "已登录" } else "登录账号",
                    color = Color(0xFFE7E9EB),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BiliSailHomePane(
    channel: BiliChannel,
    popularSub: BiliPopularSub,
    selectedRegionKey: String,
    cinemaType: Int,
    weeklyIssue: Int,
    weeklyIssues: List<Triple<Int, String, String>>,
    videos: List<BiliVideo>,
    loading: Boolean,
    error: String?,
    gridState: LazyGridState,
    restoreFocusKey: String?,
    restoreFocusTick: Int,
    onSelectChannel: (BiliChannel) -> Unit,
    onSelectPopularSub: (BiliPopularSub) -> Unit,
    onSelectRegion: (String) -> Unit,
    onSelectCinema: (Int) -> Unit,
    onSelectWeekly: (Int) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenVideo: (BiliVideo) -> Unit,
    onOpenSearch: () -> Unit,
) {
    val cols = BiliSettings.gridColumns
    val anchorFocus = remember { FocusRequester() }
    RestoreGridItemFocus(
        gridState = gridState,
        keys = videos.map { it.bvid },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(BiliChannel.entries, key = { it.name }) { ch ->
                    BiliChip(ch.label, selected = channel == ch) { onSelectChannel(ch) }
                }
            }
            Spacer(Modifier.width(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BiliChip("刷新", selected = false, onClick = onRefresh)
                BiliChip("搜索", selected = false, onClick = onOpenSearch)
            }
        }

        // 二级频道胶囊条（热门子页 / 放映厅 / 分区列表）
        when (channel) {
            BiliChannel.POPULAR -> {
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(BiliPopularSub.entries, key = { it.name }) { sub ->
                        BiliChip(sub.label, selected = popularSub == sub) { onSelectPopularSub(sub) }
                    }
                    if (popularSub == BiliPopularSub.WEEKLY && weeklyIssues.isNotEmpty()) {
                        items(weeklyIssues.take(8), key = { it.first }) { (num, name, _) ->
                            BiliChip(name.ifBlank { "第${num}期" }, selected = weeklyIssue == num) {
                                onSelectWeekly(num)
                            }
                        }
                    }
                }
            }
            BiliChannel.CINEMA -> {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2 to "电影", 5 to "电视剧", 3 to "纪录片").forEach { (id, label) ->
                        BiliChip(label, selected = cinemaType == id) { onSelectCinema(id) }
                    }
                }
            }
            BiliChannel.CATEGORY -> {
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(BiliSettings.visibleRegions, key = { it.key }) { reg ->
                        BiliChip(reg.name, selected = selectedRegionKey == reg.key) { onSelectRegion(reg.key) }
                    }
                }
            }
            else -> Unit
        }

        Spacer(Modifier.height(10.dp))

        when {
            loading && videos.isEmpty() -> BiliHint("正在加载 ${channel.label}…", Modifier.weight(1f))
            error != null && videos.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error, color = Color(0xFFFFB454), fontSize = 14.sp)
                    Spacer(Modifier.height(10.dp))
                    SmallButton("重试", onClick = onRefresh)
                }
            }
            else -> {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(cols),
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 20.dp),
                ) {
                    items(videos, key = { it.bvid }) { video ->
                        BiliVideoCard(
                            video = video,
                            showStats = BiliSettings.showStats,
                            focusRequester = if (video.bvid == restoreFocusKey) anchorFocus else null,
                            onClick = { onOpenVideo(video) },
                        )
                    }
                    if (videos.isNotEmpty() &&
                        !(channel == BiliChannel.POPULAR && popularSub != BiliPopularSub.HOT)
                    ) {
                        item(span = { GridItemSpan(cols) }, key = "__load_more") {
                            Box(
                                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                SmallButton(if (loading) "正在加载…" else "加载下一页", onClick = onLoadMore)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BiliSailLivePane(
    rooms: List<BiliVideo>,
    loading: Boolean,
    gridState: LazyGridState,
    restoreFocusKey: String?,
    restoreFocusTick: Int,
    onRefresh: () -> Unit,
    onOpenRoom: (BiliVideo) -> Unit,
) {
    val anchorFocus = remember { FocusRequester() }
    RestoreGridItemFocus(
        gridState = gridState,
        keys = rooms.map { it.bvid },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BiliSectionTitle("推荐直播", "${rooms.size} 个正在直播")
            SmallButton(if (loading) "刷新中…" else "刷新直播", onClick = onRefresh)
        }
        Spacer(Modifier.height(10.dp))
        if (loading && rooms.isEmpty()) {
            BiliHint("正在获取推荐直播间…", Modifier.weight(1f))
        } else if (rooms.isEmpty()) {
            BiliHint("暂未加载到推荐直播间", Modifier.weight(1f))
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(BiliSettings.gridColumns),
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                items(rooms, key = { it.bvid }) { room ->
                    BiliVideoCard(
                        video = room,
                        showStats = true,
                        focusRequester = if (room.bvid == restoreFocusKey) anchorFocus else null,
                        onClick = { onOpenRoom(room) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BiliSailMinePane(
    sub: BiliMineSub,
    items: List<BiliVideo>,
    loading: Boolean,
    error: String?,
    gridState: LazyGridState,
    restoreFocusKey: String?,
    restoreFocusTick: Int,
    onSelectSub: (BiliMineSub) -> Unit,
    onOpenVideo: (BiliVideo) -> Unit,
    onOpenFavorites: (Long, String) -> Unit,
    onLogin: () -> Unit,
    onRefresh: () -> Unit,
) {
    val anchorFocus = remember { FocusRequester() }
    RestoreGridItemFocus(
        gridState = gridState,
        keys = items.map { it.bvid },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BiliMineSub.entries.forEach { s ->
                    BiliChip(s.label, selected = sub == s) { onSelectSub(s) }
                }
            }
            if (!BiliSettings.isLoggedIn) {
                SmallButton("扫码登录", onClick = onLogin)
            } else {
                SmallButton("刷新", onClick = onRefresh)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (sub == BiliMineSub.FAVORITES) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                if (!BiliSettings.isLoggedIn) {
                    SmallButton("扫码登录查看收藏夹", onClick = onLogin)
                } else {
                    SmallButton("打开默认收藏夹") { onOpenFavorites(0L, "我的收藏夹") }
                }
            }
            return
        }
        when {
            loading && items.isEmpty() -> BiliHint("正在读取…", Modifier.weight(1f))
            error != null && items.isEmpty() -> BiliHint(error, Modifier.weight(1f))
            else -> LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(BiliSettings.gridColumns),
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                items(items, key = { it.bvid }) { v ->
                    BiliVideoCard(
                        video = v,
                        showStats = BiliSettings.showStats,
                        focusRequester = if (v.bvid == restoreFocusKey) anchorFocus else null,
                        onClick = { onOpenVideo(v) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BiliSailSearchPane(
    query: String,
    order: String,
    duration: Int,
    hotWords: List<String>,
    results: List<BiliVideo>,
    searching: Boolean,
    error: String?,
    gridState: LazyGridState,
    restoreFocusKey: String?,
    restoreFocusTick: Int,
    onEditQuery: () -> Unit,
    onSelectOrder: (String) -> Unit,
    onSelectDuration: (Int) -> Unit,
    onPickKeyword: (String) -> Unit,
    onClearHistory: () -> Unit,
    onOpenVideo: (BiliVideo) -> Unit,
) {
    val anchorFocus = remember { FocusRequester() }
    RestoreGridItemFocus(
        gridState = gridState,
        keys = results.map { it.bvid },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (query.isBlank()) "B 站搜索发现（热搜与历史）" else "搜索：$query（${results.size} 条）",
                color = Color(0xFFE7E9EB),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            SmallButton(if (query.isBlank()) "输入关键词" else "更换关键词", onClick = onEditQuery)
        }
        Spacer(Modifier.height(10.dp))

        if (query.isNotBlank()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val orders = listOf("totalrank" to "综合排序", "click" to "最多点击", "pubdate" to "最新发布", "dm" to "最多弹幕")
                items(orders, key = { it.first }) { (key, label) ->
                    BiliChip(label, selected = order == key) { onSelectOrder(key) }
                }
                item { Spacer(Modifier.width(8.dp)) }
                val durs = listOf(0 to "全部时长", 1 to "10分以下", 2 to "10-30分", 3 to "30-60分", 4 to "60分以上")
                items(durs, key = { it.first }) { (d, label) ->
                    BiliChip(label, selected = duration == d) { onSelectDuration(d) }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        if (query.isBlank()) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (BiliSettings.searchHistory.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BiliSectionTitle("搜索历史")
                        SmallButton("清空", onClick = onClearHistory)
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(BiliSettings.searchHistory, key = { it }) { word ->
                            BiliChip(word, selected = false) { onPickKeyword(word) }
                        }
                    }
                }
                if (hotWords.isNotEmpty()) {
                    BiliSectionTitle("B 站热搜榜")
                    hotWords.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEach { w ->
                                Box(Modifier.weight(1f)) {
                                    BiliChip(w, selected = false) { onPickKeyword(w) }
                                }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            when {
                searching && results.isEmpty() -> BiliHint("正在搜索「$query」…", Modifier.weight(1f))
                error != null && results.isEmpty() -> BiliHint(error, Modifier.weight(1f))
                else -> LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(BiliSettings.gridColumns),
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 20.dp),
                ) {
                    items(results, key = { it.bvid }) { v ->
                        BiliVideoCard(
                            video = v,
                            showStats = BiliSettings.showStats,
                            focusRequester = if (v.bvid == restoreFocusKey) anchorFocus else null,
                            onClick = { onOpenVideo(v) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BiliSailDetailPane(
    video: BiliVideo,
    wide: Boolean,
    resolving: Boolean,
    playError: String?,
    playerClosedTick: Int,
    onRetryPlay: () -> Unit,
    onBack: () -> Unit,
    onPlay: (BiliVideo, Long, String?, Long) -> Unit,
    onOpenRelated: (BiliVideo) -> Unit,
    onFullComments: (Long, String) -> Unit,
    onLogin: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember(video.bvid) { mutableStateOf<BiliDetail?>(null) }
    var related by remember(video.bvid) { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var replies by remember(video.bvid) { mutableStateOf<List<BiliReply>>(emptyList()) }
    var loading by remember(video.bvid) { mutableStateOf(true) }
    var rightTab by remember(video.bvid) { mutableIntStateOf(if (BiliSettings.defaultShowComments) 1 else 0) }
    var error by remember(video.bvid) { mutableStateOf<String?>(null) }
    val playFocus = remember { FocusRequester() }

    LaunchedEffect(video.bvid) {
        loading = true
        error = null
        runCatching { BiliApi.detail(video.bvid) }
            .onSuccess { d ->
                detail = d
                loading = false
                launch { related = runCatching { BiliApi.relatedVideos(video.bvid) }.getOrDefault(emptyList()) }
                val aid = d.video.aid.takeIf { it > 0 } ?: video.aid
                if (aid > 0) {
                    launch {
                        replies = runCatching { BiliSocial.replies(aid, 1, 2).first }.getOrDefault(emptyList())
                    }
                }
            }
            .onFailure {
                error = "读取详情失败：${it.message}"
                loading = false
            }
    }

    LaunchedEffect(loading) { if (!loading) runCatching { playFocus.requestFocus() } }
    LaunchedEffect(playerClosedTick) {
        if (playerClosedTick > 0) {
            delay(80)
            runCatching { playFocus.requestFocus() }
        }
    }

    fun startPlay(page: BiliPage?) {
        val cid = page?.cid?.takeIf { it > 0 } ?: detail?.cid?.takeIf { it > 0 } ?: video.cid.takeIf { it > 0 }
        if (cid == null) {
            error = "暂无可播放 cid"
            return
        }
        val targetVideo = detail?.video ?: video
        val durSec = page?.durationSec?.takeIf { it > 0L } ?: targetVideo.durationSec
        onPlay(targetVideo, cid, page?.title, durSec)
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") { onBack() }
            Spacer(Modifier.width(12.dp))
            Text(
                detail?.video?.title ?: video.title,
                color = Color(0xFFE7E9EB),
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val aid = detail?.video?.aid ?: video.aid
            if (aid > 0L) {
                SmallButton("稍后再看") {
                    scope.launch {
                        val msg = runCatching { BiliApi.toggleWatchLater(aid, true) }
                            .getOrElse { it.message ?: "操作失败" }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (playError != null) {
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(BiliColors.PinkSoft)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(playError, color = BiliColors.Pink, fontSize = 12.sp, modifier = Modifier.weight(1f))
                SmallButton("重试", onClick = onRetryPlay)
            }
        } else if (error != null) {
            Spacer(Modifier.height(6.dp))
            Text(error!!, color = Color(0xFFFFB454), fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))

        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // ── 左侧：封面播放 + 简介/三连 + 分 P ─────────────────────────
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(BiliColors.CoverShade),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!video.cover.isNullOrBlank()) {
                        AsyncImage(
                            model = video.cover,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    FocusableTile(
                        corner = 12.dp,
                        focusedScale = 1.05f,
                        focusRequester = playFocus,
                        baseColor = BiliColors.Pink.copy(alpha = 0.92f),
                        focusedColor = BiliColors.Pink,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Color.White,
                        onClick = { startPlay(detail?.pages?.firstOrNull()) },
                    ) {
                        Text(
                            if (resolving) "正在解析…" else "▶\uFE0E 立即播放",
                            color = Color(0xFF35131C),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BiliStat("UP: ${video.up ?: "哔哩哔哩"}")
                    Spacer(Modifier.width(8.dp))
                    BiliStat("▶\uFE0E ${formatCount(video.views)}")
                    Spacer(Modifier.width(8.dp))
                    BiliStat("弹 ${formatCount(video.danmaku)}")
                }
                Spacer(Modifier.height(10.dp))
                val resolvedAid = detail?.video?.aid ?: video.aid
                BiliActionRow(
                    video = video,
                    aid = resolvedAid,
                    onComments = { onFullComments(resolvedAid, video.title) },
                    onLogin = onLogin,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    detail?.desc ?: video.desc ?: "暂无简介",
                    color = Color(0xFFA2A7AE),
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
                val pages = detail?.pages.orEmpty()
                if (pages.size > 1) {
                    Spacer(Modifier.height(12.dp))
                    BiliSectionTitle("选集 / 分 P", "${pages.size} 个")
                    Spacer(Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(pages, key = { it.cid }) { p ->
                            BiliChip("P${p.number} ${p.title}", selected = false) { startPlay(p) }
                        }
                    }
                }
            }

            // ── 右侧 BiliSail 分栏面板：相关推荐 / 评论 ───────────────────
            if (wide) {
                Column(
                    modifier = Modifier
                        .width(340.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .background(BiliColors.Surface)
                        .border(1.dp, BiliColors.Border, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BiliChip("相关推荐", selected = rightTab == 0) { rightTab = 0 }
                        BiliChip("评论 (${replies.size})", selected = rightTab == 1) { rightTab = 1 }
                    }
                    Spacer(Modifier.height(10.dp))
                    if (rightTab == 0) {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(related.take(15), key = { it.bvid }) { rel ->
                                BiliVideoCard(rel, showStats = true, onClick = { onOpenRelated(rel) })
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(replies.take(20), key = { it.id }) { r ->
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(BiliColors.Panel)
                                        .padding(10.dp)
                                ) {
                                    Text(r.uname, color = BiliColors.Pink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(3.dp))
                                    Text(r.content, color = Color(0xFFE7E9EB), fontSize = 12.sp, lineHeight = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
