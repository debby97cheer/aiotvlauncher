package com.aiotvlauncher.feature.media

import android.view.LayoutInflater
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.aiotvlauncher.R
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.tmdb.MetadataHub
import com.aiotvlauncher.data.tmdb.TmdbDetail
import com.aiotvlauncher.data.tmdb.TrailerFinder
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.SourceFinder
import com.aiotvlauncher.data.tvbox.SourceSpeedRanker
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 沉浸式影片详情页。
 *
 * - 背景支持自动播放内嵌预告片（直接在背景剧照层播放，不弹独立播放器，不抢遥控器焦点，退出/返回即自动停止释放）；
 * - 剧集条目自动展示分季切换（「第1季 / 第2季…」）与横版单集剧照卡（集号 / 片名 / 时长 / 播出日期），点单集即可选源直达播放；
 * - 底部「演员与主创」支持点击查看全部参演/执导作品，下方「预告片」可随时切换背景正在播放的预告。
 */
@Composable
fun DetailScreen(
    seed: CmsApi.Item,
    onBack: () -> Unit,
    /** 「我的」页点条目时跳过详情界面，片源就绪直接进播放器。 */
    autoPlay: Boolean = false,
    onOpenPerson: (CmsApi.Person) -> Unit = {},
) {
    val seedKey = "${seed.id}:${seed.isTv}"
    var item by remember(seedKey) { mutableStateOf(seed) }
    var groups by remember(seedKey) { mutableStateOf<List<SourceFinder.Group>>(emptyList()) }
    var searching by remember(seedKey) { mutableStateOf(true) }
    var rankedRows by remember(seedKey) { mutableStateOf<List<SourceSpeedRanker.RankedRow>>(emptyList()) }
    var ranking by remember(seedKey) { mutableStateOf(false) }
    var directPlayBusy by remember(seedKey) { mutableStateOf(false) }
    var pickerOpen by remember(seedKey) { mutableStateOf(false) }
    var searchTick by remember(seedKey) { mutableIntStateOf(0) }
    val playFocus = remember(seedKey) { FocusRequester() }

    // 剧集分季与分集状态
    var selectedSeason by remember(seedKey) { mutableStateOf<Int?>(null) }
    var seasonEpisodes by remember(seedKey) { mutableStateOf<List<CmsApi.TvEpisode>>(emptyList()) }
    var episodesLoading by remember(seedKey) { mutableStateOf(false) }
    var pendingEpisode by remember(seedKey) { mutableStateOf<CmsApi.TvEpisode?>(null) }
    var baseGroups by remember(seedKey) { mutableStateOf<List<SourceFinder.Group>>(emptyList()) }
    val seasonGroupsCache = remember(seedKey) { HashMap<Int, List<SourceFinder.Group>>() }

    // 详情页背景内嵌预告片状态
    var trailers by remember(seedKey) { mutableStateOf<List<TrailerFinder.Trailer>>(emptyList()) }
    var activeTrailer by remember(seedKey) { mutableStateOf<TrailerFinder.Trailer?>(null) }
    var playableTrailer by remember(seedKey) { mutableStateOf<TrailerFinder.PlayableTrailer?>(null) }
    var trailerRendered by remember(seedKey) { mutableStateOf(false) }
    var trailerPaused by remember(seedKey) { mutableStateOf(false) }
    var trailerMuted by remember(seedKey) { mutableStateOf(false) }
    var trailerFailed by remember(seedKey) { mutableStateOf(false) }

    // 收藏与续播状态。
    // 条目 id 与 LibraryStore.saveCms 里的 `cms:<id>` 必须一致，否则「收藏了但书架里找不到」。
    val itemKey = "cms:${seed.id}"
    var favored by remember(seedKey) { mutableStateOf(false) }
    /** 上次看到的位置（毫秒）；0 表示没记录或已看完。 */
    var resumeMs by remember(seedKey) { mutableStateOf(0L) }
    /** 上次看到的是第几集。续播必须分集对上，否则会拿第 3 集的进度去跳第 1 集。 */
    var resumeEp by remember(seedKey) { mutableStateOf(-1) }
    val scope = rememberCoroutineScope()

    // 关键：`PlaybackHub.request` 也作为 key。
    // 从播放器返回时详情页不会重建（route 仍是 Detail），只在 itemKey 上挂 LaunchedEffect
    // 会导致「播完回来按钮还是『播放』」——实测踩过。监听请求从有到无，
    // 关闭播放器后立刻重读一次进度。
    LaunchedEffect(itemKey, PlaybackHub.request) {
        favored = LibraryStore.inShelf(itemKey)
        val h = LibraryStore.progress(itemKey)
        if (h != null && !h.finished) {
            resumeMs = h.positionMs
            resumeEp = h.episodeIndex
        } else {
            resumeMs = 0L
            resumeEp = -1
        }
    }

    // 详情页没有可聚焦元素时整个界面"按什么都没反应"，进页面先把焦点放到播放上
    LaunchedEffect(seedKey) {
        kotlinx.coroutines.delay(120)
        runCatching { playFocus.requestFocus() }
    }

    // 「我的」页直达：条目已经带着上次真正播成功的线路，不需要再全网搜片源。
    // 搜片源对短剧 / 冷门片经常空转，之前就卡在这个没有返回键的加载层。
    val directLines = remember(seedKey) {
        seed.lines
            .map { l -> l.copy(episodes = l.episodes.filter { it.url.startsWith("http") }) }
            .filter { it.episodes.isNotEmpty() }
    }
    val useDirect = autoPlay && directLines.isNotEmpty()

    val context = LocalContext.current
    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }

    LaunchedEffect(seedKey, searchTick) {
        if (useDirect) {
            searching = false
            return@LaunchedEffect
        }
        if (searchTick > 0) {
            groups = emptyList()
            baseGroups = emptyList()
            rankedRows = emptyList()
            seasonGroupsCache.clear()
            searching = true
        }
        // 元数据（片长 / 类型 / 导演 / 演职员 / 分季）优先拉取，不挡住首屏渲染
        val metaJob = launch {
            item = runCatching { MetadataHub.detail(seed) }
                .getOrElse {
                    com.aiotvlauncher.data.diag.LogFacade.w("Detail", "元数据获取失败：${it.message}", it)
                    seed
                }
        }

        // 低配盒子（如 N1 4核 A53）：错峰 450ms 启动重型全站搜源，先把 CPU 与网络让给海报/演员表/预告片，
        // 同时将搜源并发上限收敛到 4 路并 350ms 批量合并刷新 UI，消除主线程连环重组掉帧。
        if (lowEnd && searchTick == 0) {
            kotlinx.coroutines.delay(450)
        }
        val pendingGroups = ArrayList<SourceFinder.Group>()
        var lastEmitAt = 0L
        val found = runCatching {
            SourceFinder.find(
                title = seed.name,
                year = seed.year,
                maxConcurrency = if (lowEnd) 4 else 10,
            ) { group ->
                if (!lowEnd) {
                    groups = groups + group
                } else {
                    pendingGroups += group
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (groups.isEmpty() || now - lastEmitAt >= 350L) {
                        groups = groups + pendingGroups
                        pendingGroups.clear()
                        lastEmitAt = now
                    }
                }
            }
        }.getOrElse {
            com.aiotvlauncher.data.diag.LogFacade.w("Detail", "片源搜索失败：${it.message}", it)
            emptyList()
        }
        baseGroups = found
        groups = found
        searching = false
        metaJob.join()
    }

    // 初始化默认季（优先匹配片名里的第N季，其次第1季）
    val defaultSeason = remember(item.seasons, seed.name) {
        if (item.seasons.isEmpty()) null
        else {
            val fromName = extractSeasonNumber(seed.name)
            item.seasons.firstOrNull { it.seasonNumber == fromName }?.seasonNumber
                ?: item.seasons.firstOrNull { it.seasonNumber >= 1 }?.seasonNumber
                ?: item.seasons.first().seasonNumber
        }
    }
    LaunchedEffect(defaultSeason) {
        if (selectedSeason == null && defaultSeason != null) {
            selectedSeason = defaultSeason
        }
    }

    // 加载当前选中季的分集列表
    LaunchedEffect(item.parsedTmdbId, item.isTv, selectedSeason) {
        if (!item.isTv) return@LaunchedEffect
        val tmdbId = item.parsedTmdbId ?: return@LaunchedEffect
        val seasonNum = selectedSeason ?: return@LaunchedEffect
        val cached = TmdbDetail.cachedSeason(tmdbId, seasonNum)
        if (cached != null) {
            seasonEpisodes = cached
            episodesLoading = false
            return@LaunchedEffect
        }
        episodesLoading = true
        seasonEpisodes = emptyList()
        val loaded = runCatching { TmdbDetail.loadSeason(tmdbId, seasonNum) }.getOrDefault(emptyList())
        seasonEpisodes = loaded
        episodesLoading = false
    }

    // 切季时在后台补搜「片名 第N季」片源，搜不到则保持通用片源不变
    LaunchedEffect(selectedSeason, baseGroups) {
        val seasonNum = selectedSeason ?: return@LaunchedEffect
        if (useDirect || !item.isTv || baseGroups.isEmpty()) return@LaunchedEffect
        val baseDef = defaultSeason ?: 1
        if (!seasonGroupsCache.containsKey(baseDef)) {
            seasonGroupsCache[baseDef] = baseGroups
        }
        seasonGroupsCache[seasonNum]?.let { cachedGroups ->
            groups = cachedGroups
            return@LaunchedEffect
        }
        if (seasonNum == baseDef || extractSeasonNumber(seed.name) != null || seasonNum <= 0) {
            groups = baseGroups
            return@LaunchedEffect
        }
        val seasonObj = item.seasons.firstOrNull { it.seasonNumber == seasonNum }
        val seasonYear = seasonObj?.airDate?.take(4)?.ifBlank { null } ?: seed.year
        val cleanBaseName = seed.name.replace(Regex("第[一二三四五六七八九十0-9]+季"), "").trim()
        val seasonQuery = "$cleanBaseName 第${seasonNum}季"
        val seasonFound = runCatching { SourceFinder.find(seasonQuery, seasonYear) {} }
            .getOrDefault(emptyList())
        if (seasonFound.isNotEmpty()) {
            seasonGroupsCache[seasonNum] = seasonFound
            if (selectedSeason == seasonNum) groups = seasonFound
        } else {
            groups = baseGroups
        }
    }

    // 搜完片源后后台静默并发测速与画质（低配盒子跳过自动全量测速，避免抢占 CPU 与带宽；点击播放时再优选起播）
    LaunchedEffect(seedKey, searching, groups, item.lines, lowEnd) {
        if (useDirect || searching || lowEnd) return@LaunchedEffect
        if (groups.isEmpty() && item.lines.isEmpty()) {
            rankedRows = emptyList()
            ranking = false
            return@LaunchedEffect
        }
        ranking = true
        val res = runCatching {
            SourceSpeedRanker.rank(groups, extraDirectLines = item.lines)
        }.getOrDefault(emptyList())
        rankedRows = res
        ranking = false
    }

    val speedBadges = remember(rankedRows) {
        rankedRows.associate { it.row.url to it.metrics.badge() }.filterValues { it.isNotBlank() }
    }

    fun openRankedPlay(ranked: List<SourceSpeedRanker.RankedRow>, preferredEpNumber: Int?) {
        if (ranked.isEmpty()) return
        val lines = ranked.map { it.toCmsLine() }
        val best = ranked.first()
        val epIdx = when {
            preferredEpNumber != null -> best.episodeIndex.coerceIn(0, (best.row.episodes.size - 1).coerceAtLeast(0))
            resumeEp >= 0 -> resumeEp.coerceIn(0, (best.row.episodes.size - 1).coerceAtLeast(0))
            else -> 0
        }
        val resume = if (preferredEpNumber == null && resumeEp == epIdx) resumeMs else 0L
        PlaybackHub.open(
            PlaybackHub.Request(
                title = item.name,
                overview = item.desc,
                backdrop = item.backdrop ?: item.pic,
                lines = lines,
                lineIndex = 0,
                episodeIndex = epIdx,
                libraryId = itemKey,
                kind = MediaKind.VIDEO,
                resumeFromMs = resume,
                headers = best.row.headers,
            )
        )
    }

    fun launchDirectPlay(preferredEp: CmsApi.TvEpisode?) {
        if (!PlayerPrefs.directBestSource) {
            pendingEpisode = preferredEp
            pickerOpen = true
            return
        }
        if (directPlayBusy) return

        // 后台优选已完成且无需指定集号重排：0ms 直接起播
        if (!searching && preferredEp == null && rankedRows.isNotEmpty()) {
            openRankedPlay(rankedRows, preferredEpNumber = null)
            return
        }

        directPlayBusy = true
        scope.launch {
            try {
                // 若刚进详情页还在搜片源且一条都没回来，最多等 6 秒直到有首批可用源（首批到达后再等 500ms 汇合快站）
                if (searching && groups.isEmpty() && item.lines.isEmpty()) {
                    val waitDeadline = android.os.SystemClock.elapsedRealtime() + 6_000L
                    while (searching && groups.isEmpty() && item.lines.isEmpty() &&
                        android.os.SystemClock.elapsedRealtime() < waitDeadline
                    ) {
                        kotlinx.coroutines.delay(150)
                    }
                    if (searching && groups.isNotEmpty()) {
                        kotlinx.coroutines.delay(500)
                    }
                }

                val snapGroups = groups
                val snapLines = item.lines
                if (snapGroups.isEmpty() && snapLines.isEmpty()) {
                    pendingEpisode = preferredEp
                    pickerOpen = true
                    return@launch
                }

                val ranked = if (preferredEp == null && !searching && rankedRows.isNotEmpty()) {
                    rankedRows
                } else {
                    runCatching {
                        SourceSpeedRanker.rank(
                            groups = snapGroups,
                            preferredEpisodeNumber = preferredEp?.episodeNumber,
                            extraDirectLines = snapLines,
                        )
                    }.getOrDefault(emptyList())
                }

                if (ranked.isNotEmpty()) {
                    if (preferredEp == null && !searching) rankedRows = ranked
                    openRankedPlay(ranked, preferredEp?.episodeNumber)
                } else {
                    pendingEpisode = preferredEp
                    pickerOpen = true
                }
            } finally {
                directPlayBusy = false
            }
        }
    }

    // 进详情按设置策略决定是否自动搜索并播放背景预告片
    LaunchedEffect(Unit) { PlayerPrefs.load(context) }
    val trailerMode = PlayerPrefs.detailTrailerMode
    val trailerSource = PlayerPrefs.trailerSource
    val trailerAllowed = remember(context, autoPlay, trailerMode) {
        !autoPlay && TrailerFinder.shouldAutoPlayTrailer(context, trailerMode)
    }

    LaunchedEffect(seedKey, trailerAllowed, trailerSource) {
        if (!trailerAllowed) {
            trailers = emptyList()
            activeTrailer = null
            playableTrailer = null
            trailerRendered = false
            trailerFailed = false
            return@LaunchedEffect
        }
        val found = runCatching {
            TrailerFinder.find(seed.name, seed.year, seed.isTv, source = trailerSource)
        }.getOrDefault(emptyList())
        trailers = found
        activeTrailer = found.firstOrNull()
    }

    // 解析当前预告片播放直链（豆瓣/猫眼直接直链起播，B站取 720P MP4）准备背景自动播放
    LaunchedEffect(activeTrailer?.id, trailerAllowed) {
        if (!trailerAllowed) return@LaunchedEffect
        val target = activeTrailer ?: return@LaunchedEffect
        trailerRendered = false
        trailerFailed = false
        playableTrailer = null
        val resolved = runCatching { TrailerFinder.resolvePlayable(target) }.getOrNull()
        if (resolved != null) {
            playableTrailer = resolved
        } else {
            trailerFailed = true
        }
    }

    // ── 「我的」页直达播放 ──
    // 详情页仍是「按标题找片源」的执行场所，但 autoPlay 时不把详情界面露出来：
    // 搜到任意可用线路就立刻 PlaybackHub.open，用户看到的是加载层 → 播放器。
    var autoFired by remember(seedKey) { mutableStateOf(false) }
    var autoFailed by remember(seedKey) { mutableStateOf(false) }
    var autoTimedOut by remember(seedKey) { mutableStateOf(false) }

    // 直链直达：不搜片源、不等元数据，读一次本地进度就进播放器。
    // 进度在这里主动读一次，而不是依赖上面异步回填的 resumeEp（起播时它常常还是 -1）。
    LaunchedEffect(autoPlay, seedKey, useDirect) {
        if (!useDirect || autoFired || autoFailed) return@LaunchedEffect
        autoFired = true
        val h = LibraryStore.progress(itemKey)
        val first = directLines.first()
        val wantEp = (h?.episodeIndex ?: 0)
            .coerceIn(0, (first.episodes.size - 1).coerceAtLeast(0))
        val resume = if (h != null && !h.finished && h.episodeIndex == wantEp) h.positionMs else 0L
        val link = com.aiotvlauncher.data.db.PlayLinkCache.entryFor(seed.id)
        PlaybackHub.open(
            PlaybackHub.Request(
                title = seed.name,
                overview = seed.desc,
                backdrop = seed.backdrop ?: seed.pic,
                lines = directLines,
                lineIndex = (link?.lineIndex ?: 0).coerceIn(0, directLines.lastIndex),
                episodeIndex = wantEp,
                libraryId = itemKey,
                kind = MediaKind.VIDEO,
                resumeFromMs = resume,
                headers = link?.headers ?: emptyMap(),
            )
        )
    }

    // 没有直链时才回退搜片源，但绝不能把用户困在没有返回键的加载层：15 秒还没
    // 找到线路就撤掉覆盖层，露出带返回按钮的详情页，由用户手动选或重试。
    LaunchedEffect(autoPlay, seedKey, useDirect) {
        if (!autoPlay || useDirect) return@LaunchedEffect
        kotlinx.coroutines.delay(15_000)
        if (!autoFired && !autoFailed) {
            autoTimedOut = true
            autoFailed = true
        }
    }

    LaunchedEffect(autoPlay, searching, groups.size, seedKey) {
        if (useDirect || !autoPlay || autoFired || autoFailed || searching) return@LaunchedEffect
        val ranked = runCatching {
            SourceSpeedRanker.rank(groups, extraDirectLines = item.lines)
        }.getOrDefault(emptyList())
        if (ranked.isEmpty()) {
            // 搜索已结束仍一条线路都没有 → 回到详情界面手动选，别把用户困在加载层
            autoFailed = true
            return@LaunchedEffect
        }
        autoFired = true
        openRankedPlay(ranked, preferredEpNumber = null)
    }

    // 播放器关闭后回到进入前的页面。必须先见过「播放器已打开」，否则
    // autoFired 置位那一刻 request 可能还没写进去，会被误判成播放结束直接返回。
    var hadPlayer by remember(seedKey) { mutableStateOf(false) }
    LaunchedEffect(autoFired, PlaybackHub.request) {
        if (!autoPlay || !autoFired) return@LaunchedEffect
        if (PlaybackHub.request != null) {
            hadPlayer = true
        } else if (hadPlayer) {
            onBack()
        }
    }

    val backdrop = item.backdrop ?: item.pic
    val hasSeasons = item.isTv && item.seasons.isNotEmpty()
    val trailerShouldPlay = trailerAllowed && playableTrailer != null && !trailerPaused &&
        !trailerFailed && !pickerOpen && PlaybackHub.request == null

    val listState = rememberLazyListState()
    val firstBelowFocus = remember { FocusRequester() }
    val hasBelowSections = hasSeasons || item.cast.isNotEmpty() || (trailers.isNotEmpty() && !autoPlay)
    var trailerUiExpanded by remember(seedKey) { mutableStateOf(false) }
    val trailerLowerActive = PlayerPrefs.detailTrailerLowerUi &&
        trailerShouldPlay && trailerRendered && !trailerUiExpanded &&
        !pickerOpen && PlaybackHub.request == null

    // 把详情页主按钮注册给外壳：当焦点在顶部导航栏按 ↓ 时，即便预告下移模式把「播放」推到
    // 屏幕下方靠左导致 Compose 2D 寻焦失败，也能直接把焦点送回「播放」按钮，不会卡死顶栏。
    DisposableEffect(playFocus, autoPlay, autoFailed) {
        if (!autoPlay || autoFailed) {
            com.aiotvlauncher.ui.shell.NavSignals.registerContentFocus(playFocus)
        }
        onDispose {
            com.aiotvlauncher.ui.shell.NavSignals.unregisterContentFocus(playFocus)
        }
    }

    LaunchedEffect(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, trailerLowerActive) {
        if (trailerLowerActive && (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 24)) {
            trailerUiExpanded = true
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    val headerTopPad by animateDpAsState(
        targetValue = when {
            trailerLowerActive -> (screenHeightDp * 0.60f).coerceIn(280.dp, 520.dp)
            hasSeasons -> 86.dp
            else -> 170.dp
        },
        animationSpec = if (lowEnd) snap() else tween(260),
        label = "detailHeaderTopPad",
    )

    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.Ink)
            .onPreviewKeyEvent { e ->
                if (trailerLowerActive && e.type == KeyEventType.KeyDown) {
                    when (e.key) {
                        Key.DirectionUp -> {
                            trailerUiExpanded = true
                            true
                        }
                        Key.DirectionDown -> {
                            // 下移模式下 headerTopPad 把下方分集/演员/预告挤出首屏视口，
                            // LazyColumn 尚未组合下方项，直接按 ↓ 会找不到焦点目标。
                            // 这里展开布局并滚动到下方首个区块，把焦点顺畅交给下方卡片。
                            trailerUiExpanded = true
                            if (hasBelowSections) {
                                scope.launch {
                                    kotlinx.coroutines.delay(if (lowEnd) 40L else 120L)
                                    runCatching { listState.animateScrollToItem(1) }
                                    repeat(4) { attempt ->
                                        kotlinx.coroutines.delay(if (attempt == 0) 60L else 80L)
                                        if (runCatching { firstBelowFocus.requestFocus(); true }.getOrDefault(false)) {
                                            return@launch
                                        }
                                    }
                                }
                            }
                            true
                        }
                        else -> false
                    }
                } else false
            }
            .pointerInput(trailerLowerActive) {
                if (!trailerLowerActive) return@pointerInput
                awaitPointerEventScope {
                    var pressY: Float? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            PointerEventType.Press -> pressY = event.changes.firstOrNull()?.position?.y
                            PointerEventType.Move, PointerEventType.Release -> {
                                val curY = event.changes.firstOrNull()?.position?.y
                                val startY = pressY
                                if (startY != null && curY != null && startY - curY > 36f) {
                                    trailerUiExpanded = true
                                    pressY = null
                                } else if (event.type == PointerEventType.Release) {
                                    pressY = null
                                }
                            }
                            PointerEventType.Scroll -> {
                                val dy = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                if (dy < 0f) trailerUiExpanded = true
                            }
                            else -> Unit
                        }
                    }
                }
            }
    ) {
        if (backdrop != null) {
            AsyncImage(
                model = backdrop,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 背景预告片播放层：直接在背景剧照上起播，首帧未渲染前透明隐藏不黑屏，出错自动回退剧照
        val currentPlayable = playableTrailer
        if (trailerAllowed && currentPlayable != null && !trailerFailed) {
            DetailTrailerBackdrop(
                playable = currentPlayable,
                muted = trailerMuted,
                active = trailerShouldPlay,
                rendered = trailerRendered,
                onFirstFrame = { trailerRendered = true },
                onError = { trailerFailed = true },
            )
        }

        // 下方压暗，标题和演职员才压得住画面
        // 两张全屏遮罩都是常量渐变：详情页在「搜片源 → 拿线路 → 换分组」过程中会反复重组，
        // 不固定实例的话每次重组都让两层全屏背景重绘一遍（Mali-450 上就是两次全屏混合）。
        val dimBottomNormal = remember {
            Brush.verticalGradient(
                0f to Color(0x1A000000),
                0.35f to Color(0x66000000),
                0.68f to Color(0xBF000000),
                1f to Color(0xEC000000),
            )
        }
        val dimBottomLowered = remember {
            Brush.verticalGradient(
                0f to Color(0x00000000),
                0.55f to Color(0x14000000),
                0.76f to Color(0xB8000000),
                1f to Color(0xF0000000),
            )
        }
        val dimLeftNormal = remember {
            Brush.horizontalGradient(
                0f to Color(0x96000000),
                0.48f to Color(0x33000000),
                1f to Color(0x00000000),
            )
        }
        val dimLeftLowered = remember {
            Brush.horizontalGradient(
                0f to Color(0x28000000),
                0.35f to Color(0x08000000),
                1f to Color(0x00000000),
            )
        }
        Box(Modifier.fillMaxSize().background(if (trailerLowerActive) dimBottomLowered else dimBottomNormal))
        // 左侧压暗，给文字区一个稳定的底
        Box(Modifier.fillMaxSize().background(if (trailerLowerActive) dimLeftLowered else dimLeftNormal))

        // 右上角轻量提示条：正在播放哪个预告（不抢焦点、不遮挡顶栏）
        val playingNow = activeTrailer
        if (trailerShouldPlay && trailerRendered && playingNow != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 84.dp, end = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x88000000))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Palette.Accent)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    "正在播放${playingNow.sourceLabel}预告 · ${playingNow.title}",
                    color = Palette.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 340.dp),
                )
            }
        }

        val compact = com.aiotvlauncher.ui.theme.Metrics.compact()
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = if (compact) 16.dp else 64.dp,
                end = if (compact) 16.dp else 64.dp,
                top = headerTopPad,
                bottom = 36.dp,
            ),
        ) {
            item(key = "header") {
                if (trailerLowerActive) {
                    Text(
                        "按遥控器「上/下」键或向上滑动，展开全部详情与选集",
                        color = Palette.Accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x88000000))
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    item.name,
                    color = Palette.TextPrimary,
                    fontSize = if (compact) 26.sp else 40.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = if (compact) 32.sp else 46.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(Modifier.height(14.dp))

                val topRanked = rankedRows.firstOrNull()
                val topBadge = topRanked?.metrics?.badge().orEmpty()
                val sourceStatusText = when {
                    directPlayBusy -> "正在并发测画质与网速，即将自动起播…"
                    autoTimedOut && groups.isEmpty() -> "片源搜索超时，可点「刷新片源」重试或直接返回"
                    searching -> "正在搜索片源…"
                    groups.isEmpty() && item.lines.isEmpty() -> SourceFinder.emptyReason()
                    ranking -> "已找到 ${groups.sumOf { it.rows.size }} 条片源 · 正在测速优选…"
                    topRanked != null && topBadge.isNotBlank() ->
                        "已找到 ${groups.sumOf { it.rows.size }} 条片源 · 首选 ${topRanked.group.siteName} ($topBadge)"
                    else -> "已找到 ${groups.sumOf { it.rows.size }} 条片源"
                }
                val sourceStatusColor = if (groups.isEmpty() && item.lines.isEmpty() && !searching) Palette.TextMuted else Palette.TextSecondary

                Row(
                    modifier = if (compact) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val primaryLabel = when {
                        directPlayBusy -> "正在优选最快高清源…"
                        resumeMs > 5_000 -> "▶\uFE0E  继续观看 ${fmtClock(resumeMs)}"
                        item.isTv && seasonEpisodes.isNotEmpty() -> "▶\uFE0E  开始观看 ${seasonEpisodes.first().code}"
                        else -> "▶\uFE0E  播放"
                    }
                    PrimaryButton(
                        primaryLabel,
                        focusRequester = playFocus,
                    ) {
                        launchDirectPlay(preferredEp = null)
                    }
                    if (item.lines.isNotEmpty() || groups.isNotEmpty() || searching) {
                        Spacer(Modifier.width(10.dp))
                        GhostButton(if (item.isTv) "选集 / 换源" else "选源") {
                            pendingEpisode = null
                            pickerOpen = true
                        }
                    }
                    if (LibraryStore.ready()) {
                        Spacer(Modifier.width(10.dp))
                        GhostButton(if (favored) "★ 已收藏" else "☆ 收藏") {
                            scope.launch {
                                if (favored) {
                                    LibraryStore.removeFromShelf(itemKey)
                                } else {
                                    LibraryStore.saveCms(item)
                                    LibraryStore.addToShelf(itemKey, MediaKind.VIDEO)
                                    val cached = groups.flatMap { g ->
                                        g.rows.map { r ->
                                            CmsApi.Line("${g.siteName} · ${r.lineName}", r.episodes)
                                        }
                                    }
                                    com.aiotvlauncher.data.db.PlayLinkCache.saveLines(
                                        itemKey,
                                        cached,
                                        headers = groups.firstOrNull()?.rows?.firstOrNull()?.headers
                                            ?: emptyMap(),
                                    )
                                }
                                favored = !favored
                            }
                        }
                    }
                    if (!autoPlay && playableTrailer != null && !trailerFailed) {
                        Spacer(Modifier.width(10.dp))
                        GhostButton(if (trailerMuted) "预告开声" else "预告静音") {
                            trailerMuted = !trailerMuted
                        }
                        Spacer(Modifier.width(10.dp))
                        GhostButton(if (trailerPaused) "继续预告" else "暂停预告") {
                            trailerPaused = !trailerPaused
                        }
                        if (PlayerPrefs.detailTrailerLowerUi && trailerUiExpanded && !trailerPaused) {
                            Spacer(Modifier.width(10.dp))
                            GhostButton("下移看预告") {
                                trailerUiExpanded = false
                                scope.launch { runCatching { listState.scrollToItem(0) } }
                            }
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    GhostButton("返回") { onBack() }
                    if (!compact) {
                        Spacer(Modifier.width(16.dp))
                        Text(
                            sourceStatusText,
                            color = sourceStatusColor,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (compact) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        sourceStatusText,
                        color = sourceStatusColor,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(16.dp))

                item.director?.let {
                    Text(
                        if (item.isTv) "创作者：$it" else "导演：$it",
                        color = Palette.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                }

                item.desc?.takeIf { it.length > 8 }?.let {
                    Text(
                        it,
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                }

                Row(
                    modifier = if (compact) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        buildList {
                            item.year?.let { add(it) }
                            if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(" / "))
                            else item.typeName?.let { add(it) }
                            item.durationText?.let { add(it) }
                            if (item.isTv) add("剧集")
                            item.remarks?.let { add(it) }
                        }.joinToString("  ·  "),
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                    )
                    val tmdbRating = item.tmdbRating ?: item.rating?.takeIf { item.ratingSource != "豆瓣" }
                    val doubanRating = item.doubanRating ?: item.rating?.takeIf { item.ratingSource == "豆瓣" }
                    if (tmdbRating != null) {
                        Spacer(Modifier.width(12.dp))
                        RatingBadge("TMDB %.1f".format(tmdbRating))
                    }
                    if (doubanRating != null) {
                        Spacer(Modifier.width(if (tmdbRating != null) 8.dp else 12.dp))
                        RatingBadge("豆瓣 %.1f".format(doubanRating))
                    }
                }
            }

            if (hasSeasons) {
                item(key = "seasons") {
                    Spacer(Modifier.height(22.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "剧集",
                            color = Palette.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(16.dp))
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 2.dp),
                        ) {
                            itemsIndexed(
                                item.seasons,
                                key = { _, season -> "season:${season.seasonNumber}" },
                            ) { idx, season ->
                                SeasonTab(
                                    label = season.label,
                                    selected = selectedSeason == season.seasonNumber,
                                    focusRequester = if (idx == 0) firstBelowFocus else null,
                                    onClick = { selectedSeason = season.seasonNumber },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    when {
                        episodesLoading && seasonEpisodes.isEmpty() -> Box(
                            Modifier.height(142.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                "正在加载第 ${selectedSeason ?: 1} 季分集…",
                                color = Palette.TextMuted,
                                fontSize = 13.sp,
                            )
                        }

                        seasonEpisodes.isEmpty() -> Box(
                            Modifier.height(92.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                "当前季暂无分集明细，可直接点上方「播放 / 选集」观看",
                                color = Palette.TextMuted,
                                fontSize = 12.sp,
                            )
                        }

                        else -> LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                            modifier = Modifier.height(144.dp),
                        ) {
                            itemsIndexed(
                                seasonEpisodes,
                                key = { _, ep -> "${ep.seasonNumber}:${ep.episodeNumber}" },
                            ) { _, ep ->
                                TvEpisodeCard(ep = ep, fallbackBackdrop = backdrop) {
                                    launchDirectPlay(preferredEp = ep)
                                }
                            }
                        }
                    }
                }
            }

            if (item.cast.isNotEmpty()) {
                item(key = "cast") {
                    Spacer(Modifier.height(20.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "演员与主创",
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "点击查看全部作品",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        modifier = Modifier.height(126.dp),
                    ) {
                        itemsIndexed(item.cast, key = { index, person -> "$index:${person.name}" }) { idx, person ->
                            CastCard(
                                person = person,
                                focusRequester = if (!hasSeasons && idx == 0) firstBelowFocus else null,
                            ) { onOpenPerson(person) }
                        }
                    }
                }
            }

            if (trailers.isNotEmpty() && !autoPlay) {
                item(key = "trailers") {
                    Spacer(Modifier.height(20.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "预告片",
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "点击切换背景预告播放",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        modifier = Modifier.height(126.dp),
                    ) {
                        itemsIndexed(trailers, key = { index, t -> "$index:${t.id}" }) { idx, trailer ->
                            TrailerCard(
                                trailer = trailer,
                                isActive = trailer.id == activeTrailer?.id && !trailerFailed,
                                focusRequester = if (!hasSeasons && item.cast.isEmpty() && idx == 0) firstBelowFocus else null,
                            ) {
                                trailerPaused = false
                                trailerFailed = false
                                activeTrailer = trailer
                            }
                        }
                    }
                }
            }
        }

        // 全屏盖住详情界面：autoPlay 时用户不需要也不应该看到详情页。
        // 搜不到片源（autoFailed）时撤掉遮罩，退回可手动选集的详情界面。
        if (autoPlay && !autoFailed) {
            val autoBackFocus = remember { FocusRequester() }
            DisposableEffect(autoBackFocus) {
                com.aiotvlauncher.ui.shell.NavSignals.registerContentFocus(autoBackFocus)
                onDispose { com.aiotvlauncher.ui.shell.NavSignals.unregisterContentFocus(autoBackFocus) }
            }
            LaunchedEffect(Unit) {
                repeat(4) { attempt ->
                    kotlinx.coroutines.delay(if (attempt == 0) 60L else 80L)
                    if (runCatching { autoBackFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
                }
            }
            Box(
                Modifier.fillMaxSize().background(Palette.Ink),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        when {
                            useDirect -> "正在用上次播放线路起播…"
                            searching -> "正在搜索片源并准备播放…"
                            else -> "正在准备播放…"
                        },
                        color = Palette.TextSecondary,
                        fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (useDirect) "线路失效会自动返回详情页" else "长时间无响应会自动返回，也可点下方立即返回",
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(20.dp))
                    GhostButton("返回", focusRequester = autoBackFocus) { onBack() }
                }
            }
        }

        if (pickerOpen) {
            val directFirstUrl = item.lines.firstOrNull()?.episodes?.firstOrNull()?.url.orEmpty()
            val hasDirectInGroups = directFirstUrl.isNotBlank() && groups.any { g ->
                g.rows.any { r -> r.episodes.any { it.url == directFirstUrl } }
            }
            val pickerGroups = if (item.lines.isNotEmpty() && !hasDirectInGroups) {
                val directGroup = SourceFinder.Group(
                    siteName = "当前站点",
                    rows = item.lines.mapIndexed { idx, line ->
                        SourceFinder.Row(
                            id = "${item.id}_direct_$idx",
                            siteName = "当前站点",
                            siteKey = "direct",
                            lineName = line.name,
                            episodes = line.episodes,
                            headers = line.headers,
                        )
                    },
                )
                listOf(directGroup) + groups
            } else {
                groups
            }
            SourcePickerPanel(
                title = item.name,
                groups = pickerGroups,
                searching = searching,
                preferredEpisodeNumber = pendingEpisode?.episodeNumber,
                preferredEpisodeLabel = pendingEpisode?.let { "${it.code} ${it.name}" },
                speedBadges = speedBadges,
                onDismiss = {
                    pickerOpen = false
                    pendingEpisode = null
                },
                onRefresh = { searchTick++ },
                onPick = { group, row, episodeIndex ->
                    pickerOpen = false
                    pendingEpisode = null
                    // 始终把用户亲手点选的播放源放在第 0 位，杜绝 rankedRows 漏掉该源导致索引回落 0 播成别的源！
                    val pickedLine = CmsApi.Line("${group.siteName} · ${row.lineName}", row.episodes, headers = row.headers)
                    val pickedUrl = row.episodes.getOrNull(episodeIndex)?.url.orEmpty()
                    val allOtherLines = buildList {
                        groups.forEach { g ->
                            g.rows.forEach { r ->
                                val sameRow = g.siteName == group.siteName && r.lineName == row.lineName &&
                                    (pickedUrl.isBlank() || r.episodes.any { it.url == pickedUrl })
                                if (!sameRow) {
                                    add(CmsApi.Line("${g.siteName} · ${r.lineName}", r.episodes, headers = r.headers))
                                }
                            }
                        }
                    }
                    val lines = listOf(pickedLine) + allOtherLines

                    PlaybackHub.open(
                        PlaybackHub.Request(
                            title = item.name,
                            overview = item.desc,
                            backdrop = item.backdrop ?: item.pic,
                            lines = lines,
                            lineIndex = 0,
                            episodeIndex = episodeIndex.coerceIn(0, (row.episodes.size - 1).coerceAtLeast(0)),
                            libraryId = itemKey,
                            kind = MediaKind.VIDEO,
                            resumeFromMs = if (resumeEp == episodeIndex) resumeMs else 0,
                            headers = row.headers,
                        )
                    )
                },
            )
        }
    }
}

/**
 * 详情页内嵌背景预告播放器：直接在剧照层上无感自动循环播放，
 * 不可聚焦不拦截按键，退出/返回或切到其他页面时随组合离开自动 stop + release。
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun DetailTrailerBackdrop(
    playable: TrailerFinder.PlayableTrailer,
    muted: Boolean,
    active: Boolean,
    rendered: Boolean,
    onFirstFrame: () -> Unit,
    onError: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val firstFrameCb by rememberUpdatedState(onFirstFrame)
    val errorCb by rememberUpdatedState(onError)

    val player = remember(playable.url) {
        val dataFactory = OkHttpDataSource.Factory(TrailerFinder.httpClient)
            .setDefaultRequestProperties(playable.headers)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataFactory))
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                setMediaItem(MediaItem.fromUri(playable.url))
                prepare()
            }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameCb()
            }

            override fun onPlayerError(error: PlaybackException) {
                com.aiotvlauncher.data.diag.LogFacade.w("DetailTrailer", "背景预告播放失败：${error.message}")
                errorCb()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            runCatching {
                player.stop()
                player.release()
            }
        }
    }

    LaunchedEffect(player, muted, active) {
        player.volume = if (muted) 0f else 1f
        player.playWhenReady = active
    }

    DisposableEffect(player, lifecycleOwner, active) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> player.playWhenReady = false
                Lifecycle.Event.ON_RESUME -> player.playWhenReady = active
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AndroidView(
        factory = { ctx ->
            (LayoutInflater.from(ctx).inflate(R.layout.view_player, null) as PlayerView).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
                this.player = player
            }
        },
        update = { view ->
            if (view.player !== player) view.player = player
        },
        modifier = Modifier
            .fillMaxSize()
            .focusProperties { canFocus = false }
            .alpha(if (rendered) 1f else 0f),
    )
}

@Composable
private fun SeasonTab(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 14.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Color(0x38FFFFFF) else Color.Transparent,
        focusedColor = Color(0x4DFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.TextPrimary else Palette.TextMuted,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun TvEpisodeCard(
    ep: CmsApi.TvEpisode,
    fallbackBackdrop: String?,
    onClick: () -> Unit,
) {
    val cardScrim = remember {
        Brush.verticalGradient(
            0f to Color(0x00000000),
            0.45f to Color(0x33000000),
            1f to Color(0xDC000000),
        )
    }
    FocusableTile(
        modifier = Modifier
            .width(240.dp)
            .height(136.dp),
        corner = 12.dp,
        focusedScale = 1.04f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color(0x1FFFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Box(Modifier.fillMaxSize()) {
            val cover = ep.still ?: fallbackBackdrop
            if (cover != null) {
                AsyncImage(
                    model = cover,
                    contentDescription = ep.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(Modifier.fillMaxSize().background(cardScrim))
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xA6000000))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    ep.code,
                    color = Palette.TextPrimary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    ep.name,
                    color = Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (ep.metaText.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        ep.metaText,
                        color = Palette.TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrailerCard(
    trailer: TrailerFinder.Trailer,
    isActive: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    val cardScrim = remember {
        Brush.verticalGradient(
            0f to Color(0x00000000),
            0.50f to Color(0x33000000),
            1f to Color(0xDC000000),
        )
    }
    FocusableTile(
        modifier = Modifier
            .width(210.dp)
            .height(118.dp),
        corner = 10.dp,
        focusedScale = 1.04f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = if (isActive) Palette.Accent else Color(0x1FFFFFFF),
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Box(Modifier.fillMaxSize()) {
            if (trailer.cover != null) {
                AsyncImage(
                    model = trailer.cover,
                    contentDescription = trailer.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(Modifier.fillMaxSize().background(cardScrim))
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(7.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (isActive) Palette.Accent else Color(0xA6000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    if (isActive) "正在播放" else "${trailer.sourceLabel}预告",
                    color = if (isActive) Color(0xFF0A0A0C) else Palette.TextPrimary,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (trailer.durationSec > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(7.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xB3000000))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    Text(
                        fmtClock(trailer.durationSec * 1000L),
                        color = Palette.TextSecondary,
                        fontSize = 9.sp,
                    )
                }
            }
            Text(
                trailer.title,
                color = Palette.TextPrimary,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 8.dp, end = 48.dp, bottom = 7.dp),
            )
        }
    }
}

/** 半透明胶囊评分角标（TMDB / 豆瓣双评分共用）。 */
@Composable
private fun RatingBadge(text: String) {
    Box(
        Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(Color(0x1FFFFFFF))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text,
            color = Palette.TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun CastCard(
    person: CmsApi.Person,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    Column(
        Modifier.width(92.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FocusableTile(
            modifier = Modifier.size(80.dp),
            corner = 40.dp,
            focusedScale = 1.06f,
            baseColor = Palette.GlassStrong,
            focusedColor = Palette.GlassStrong,
            borderColor = Color(0x26FFFFFF),
            focusedBorderColor = Palette.FocusRing,
            focusRequester = focusRequester,
            onClick = onClick,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (person.avatar != null) {
                    AsyncImage(
                        model = person.avatar,
                        contentDescription = person.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        person.name.take(1),
                        color = Palette.TextMuted,
                        fontSize = 22.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            person.name,
            color = Palette.TextPrimary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        if (person.role.isNotBlank()) {
            Text(
                person.role,
                color = Palette.TextMuted,
                fontSize = 9.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 白底黑字的主操作按钮。 */
@Composable
internal fun PrimaryButton(
    label: String,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 22.dp,
        focusRequester = focusRequester,
        focusedScale = 1.06f,
        baseColor = Color(0xE6FFFFFF),
        focusedColor = Color(0xFFFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Color(0xFF0A0A0C),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 11.dp),
        )
    }
}

/** 玻璃质感次操作按钮。 */
@Composable
internal fun GhostButton(
    label: String,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 22.dp,
        focusedScale = 1.06f,
        baseColor = Color(0x33FFFFFF),
        focusedColor = Color(0x59FFFFFF),
        borderColor = Color(0x1FFFFFFF),
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Palette.TextPrimary,
            fontSize = 14.sp,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 11.dp),
        )
    }
}

/** 毫秒 → "12:34" / "1:02:03"，续播与预告时长上用。 */
private fun fmtClock(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 从「黑镜 第二季 / 黑镜 第2季」这类片名里识别默认季号。 */
private fun extractSeasonNumber(title: String): Int? {
    val arabic = Regex("""第\s*(\d+)\s*季""").find(title)?.groupValues?.get(1)?.toIntOrNull()
    if (arabic != null && arabic > 0) return arabic
    val map = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    val cn = Regex("""第([一二三四五六七八九十])季""").find(title)?.groupValues?.get(1) ?: return null
    return if (cn == "十") 10 else map[cn.firstOrNull()]
}
