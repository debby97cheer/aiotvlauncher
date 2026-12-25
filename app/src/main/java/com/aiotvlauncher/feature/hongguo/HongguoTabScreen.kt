package com.aiotvlauncher.feature.hongguo

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.aiotvlauncher.ui.theme.Metrics
import com.hongguotv.core.ContentType
import com.hongguotv.core.Detail
import com.hongguotv.core.DiscoveryCursor
import com.hongguotv.core.DiscoveryGroup
import com.hongguotv.core.DiscoverySelection
import com.hongguotv.core.RankBoard
import com.hongguotv.core.Series
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 参考红果TV视觉规范的高对比暗色配色。 */
private object HgColors {
    val BgTop = Color(0xFF0B0F17)
    val BgBottom = Color(0xFF070A10)
    val CardBg = Color(0xFF151B26)
    val PillIdle = Color(0xFF1A2230)
    val PillActiveBg = Color(0x38FF7A3D)
    val PillActiveText = Color(0xFFFF8F5A)
    val AccentOrange = Color(0xFFE07A47)
    val FocusBorder = Color(0xFFFF8F5A)
    val SearchBlue = Color(0xFF2B6CB0)
    val SearchBlueFocus = Color(0xFF3B82F6)
    val RankTopBg = Color(0xE8D87746)
    val RankOtherBg = Color(0xC4161B24)
    val DrawerBg = Color(0xF5111620)
    val TextPrimary = Color(0xFFF4F7FB)
    val TextSecondary = Color(0xFF9AA4B2)
    val TextMuted = Color(0xFF6B7280)
    val BorderSubtle = Color(0x1FFFFFFF)
}

private enum class HgChannel(val label: String, val ranked: Boolean = false) {
    RECOMMEND("推荐榜", ranked = true),
    HOT_REAL("热播榜", ranked = true),
    HOT_COMIC("漫剧榜", ranked = true),
    HOT_AI("AI剧榜", ranked = true),
    REAL_DRAMA("真人剧"),
    COMIC("漫剧"),
    AI_DRAMA("AI剧"),
    MINE("我的"),
}

private data class HgCardItem(
    val series: Series,
    val rank: Int? = null,
    val metricText: String = "",
)

/**
 * 全新 Compose 原生「红果」Tab：
 * - 顶部单行榜单/分类胶囊 + 筛选按钮 + 右侧醒目蓝色搜索按钮；
 * - 主体 5 列（手机 3 列）竖版海报瀑布流，无限向下翻页加载到底；
 * - 右侧滑出多维筛选抽屉（对接服务端 DiscoverySelection 全部维度）；
 * - 20 集分组剧集详情页，直接拉起 NextTV 全屏 Media3 播放器并同步桌面「继续观看」。
 */
@Composable
fun HongguoTabScreen(
    modifier: Modifier = Modifier,
    onReturnToNav: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val compact = Metrics.compact()
    val contentFocus = remember { FocusRequester() }
    val gridFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        HongguoEngine.ensureInit(context)
    }

    // 视图状态：null 表示在瀑布流列表页，非 null 表示打开了某部剧的详情页
    var activeSeries by remember { mutableStateOf<Series?>(null) }

    DisposableEffect(activeSeries, contentFocus) {
        if (activeSeries == null) {
            NavSignals.registerContentFocus(contentFocus)
        }
        onDispose {
            if (activeSeries == null) {
                NavSignals.unregisterContentFocus(contentFocus)
            }
        }
    }

    // 顶部频道 / 筛选 / 搜索状态
    var channel by remember { mutableStateOf(HgChannel.HOT_REAL) }
    var searchMode by remember { mutableStateOf(false) }
    var searchDialogOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchHistory by remember { mutableStateOf(HongguoEngine.loadSearchHistory(context)) }

    // 服务端筛选抽屉状态
    var filterDrawerOpen by remember { mutableStateOf(false) }
    var discoveryGroups by remember { mutableStateOf<List<DiscoveryGroup>>(emptyList()) }
    var appliedSelection by remember { mutableStateOf(DiscoverySelection()) }
    var draftSelection by remember { mutableStateOf(DiscoverySelection()) }
    var filterActive by remember { mutableStateOf(false) }

    // 瀑布流列表数据与分页状态
    var items by remember { mutableStateOf<List<HgCardItem>>(emptyList()) }
    var page by remember { mutableIntStateOf(1) }
    var discoveryCursor by remember { mutableStateOf<DiscoveryCursor?>(null) }
    var hasMore by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var refreshNonce by remember { mutableIntStateOf(0) }

    val gridState = rememberLazyGridState()

    // 离开详情/筛选/搜索时优先退回上一层，避免直接退出 Tab
    BackHandler(enabled = activeSeries != null || filterDrawerOpen || searchDialogOpen || searchMode) {
        when {
            searchDialogOpen -> searchDialogOpen = false
            filterDrawerOpen -> filterDrawerOpen = false
            activeSeries != null -> activeSeries = null
            searchMode -> {
                searchMode = false
                searchQuery = ""
                refreshNonce++
            }
        }
    }

    suspend fun loadLocalMine(): List<HgCardItem> = withContext(Dispatchers.IO) {
        val merged = LinkedHashMap<String, HgCardItem>()
        runCatching {
            LibraryStore.recentHistory(MediaKind.DRAMA, limit = 60).forEach { h ->
                if (!h.itemId.startsWith("hongguo:")) return@forEach
                val sid = h.itemId.removePrefix("hongguo:")
                val meta = LibraryStore.findItem(h.itemId)
                val title = meta?.title?.takeIf { it.isNotBlank() } ?: h.title.ifBlank { "红果短剧" }
                val epLabel = h.episodeName?.takeIf { it.isNotBlank() } ?: "看到第 ${h.episodeIndex + 1} 集"
                merged[sid] = HgCardItem(
                    series = Series(id = sid, title = title, cover = meta?.poster ?: h.poster.orEmpty()),
                    metricText = epLabel,
                )
            }
        }
        runCatching {
            LibraryStore.recent(MediaKind.DRAMA, limit = 60).forEach { item ->
                if (!item.id.startsWith("hongguo:")) return@forEach
                val sid = item.id.removePrefix("hongguo:")
                if (sid !in merged && LibraryStore.inShelf(item.id)) {
                    merged[sid] = HgCardItem(
                        series = Series(id = sid, title = item.title, cover = item.poster.orEmpty()),
                        metricText = "已收藏",
                    )
                }
            }
        }
        merged.values.toList()
    }

    suspend fun fetchPage(targetPage: Int, reset: Boolean) {
        if (reset) {
            loading = true
            errorMsg = null
        } else {
            if (loading || loadingMore || !hasMore) return
            loadingMore = true
        }
        try {
            if (channel == HgChannel.MINE && !searchMode && !filterActive) {
                items = loadLocalMine()
                hasMore = false
                errorMsg = null
                return
            }
            val result = withContext(Dispatchers.IO) {
                when {
                    searchMode && searchQuery.isNotBlank() -> {
                        val p = HongguoEngine.repo.search(searchQuery, page = targetPage, type = ContentType.SHORT)
                        val mapped = p.items.map { s ->
                            HgCardItem(series = s, metricText = s.badge.ifBlank { s.tags })
                        }
                        Triple(mapped, p.hasMore, null as DiscoveryCursor?)
                    }
                    filterActive -> {
                        val cur = if (reset) null else discoveryCursor
                        val fp = HongguoEngine.repo.filteredDiscovery(appliedSelection, cur)
                        if (fp.groups.isNotEmpty()) {
                            discoveryGroups = fp.groups
                        }
                        val mapped = fp.items.map { s ->
                            HgCardItem(series = s, metricText = s.badge.ifBlank { s.tags })
                        }
                        Triple(mapped, fp.next != null, fp.next)
                    }
                    else -> {
                        val p = when (channel) {
                            HgChannel.RECOMMEND -> HongguoEngine.repo.home(page = targetPage, type = ContentType.SHORT)
                            HgChannel.HOT_REAL -> runCatching {
                                HongguoEngine.repo.ranking(RankBoard.REAL, page = targetPage)
                            }.getOrNull()?.takeIf { it.items.isNotEmpty() }
                                ?: HongguoEngine.repo.home(page = targetPage, type = ContentType.SHORT)
                            HgChannel.HOT_COMIC -> runCatching {
                                HongguoEngine.repo.ranking(RankBoard.COMIC, page = targetPage)
                            }.getOrNull()?.takeIf { it.items.isNotEmpty() }
                                ?: HongguoEngine.repo.home(page = targetPage, type = ContentType.COMIC)
                            HgChannel.HOT_AI -> runCatching {
                                HongguoEngine.repo.ranking(RankBoard.AI, page = targetPage)
                            }.getOrNull()?.takeIf { it.items.isNotEmpty() }
                                ?: HongguoEngine.repo.home(page = targetPage, type = ContentType.AI)
                            HgChannel.REAL_DRAMA -> runCatching {
                                HongguoEngine.repo.realDrama(page = targetPage)
                            }.getOrNull()?.takeIf { it.items.isNotEmpty() }
                                ?: HongguoEngine.repo.home(page = targetPage, type = ContentType.SHORT)
                            HgChannel.COMIC -> HongguoEngine.repo.home(page = targetPage, type = ContentType.COMIC)
                            HgChannel.AI_DRAMA -> HongguoEngine.repo.home(page = targetPage, type = ContentType.AI)
                            HgChannel.MINE -> error("handled above")
                        }
                        val baseIdx = if (reset) 0 else items.size
                        val mapped = p.items.mapIndexed { idx, s ->
                            val rp = p.ranking?.positions?.get(s.id)
                            val rankNum = if (channel.ranked) (rp?.rank ?: (baseIdx + idx + 1)) else null
                            val metric = rp?.heat?.takeIf { it.isNotBlank() }
                                ?: s.badge.takeIf { it.isNotBlank() }
                                ?: s.tags
                            HgCardItem(series = s, rank = rankNum, metricText = metric)
                        }
                        Triple(mapped, p.hasMore, null as DiscoveryCursor?)
                    }
                }
            }
            val (newItems, more, nextCursor) = result
            items = if (reset) {
                newItems
            } else {
                val existingIds = items.asSequence().map { it.series.id }.toHashSet()
                items + newItems.filter { existingIds.add(it.series.id) }
            }
            page = targetPage
            hasMore = more
            discoveryCursor = nextCursor
            errorMsg = null
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            com.aiotvlauncher.data.diag.LogFacade.w("HongguoUI", "拉取红果片单失败：${e.message}", e)
            if (reset) {
                errorMsg = e.message?.takeIf { it.isNotBlank() } ?: "加载红果片单失败，请稍后重试"
            }
        } finally {
            loading = false
            loadingMore = false
        }
    }

    // 切换榜单 / 搜索词 / 筛选条件时重置并拉第 1 页：
    // 仅在已有列表（LazyVerticalGrid 已挂载）时才 scrollToItem(0)，避免空列表下永久挂起阻塞 fetchPage。
    LaunchedEffect(channel, searchMode, searchQuery, filterActive, appliedSelection, refreshNonce) {
        if (items.isNotEmpty()) {
            runCatching { gridState.scrollToItem(0) }
        }
        fetchPage(targetPage = 1, reset = true)
    }

    // 滚动到底部附近自动加载下一页（瀑布流无限翻到底）
    val shouldLoadMore by remember {
        derivedStateOf {
            val layout = gridState.layoutInfo
            val total = layout.totalItemsCount
            val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible >= total - 8
        }
    }
    LaunchedEffect(shouldLoadMore, hasMore, loading, loadingMore) {
        if (shouldLoadMore && hasMore && !loading && !loadingMore && items.isNotEmpty()) {
            fetchPage(targetPage = page + 1, reset = false)
        }
    }

    val topBarInset = if (ShellChrome.topBarVisible && !TopNavPrefs.navPos.atBottom) {
        if (compact) 58.dp else 72.dp
    } else 12.dp
    val bottomBarInset = if (ShellChrome.topBarVisible && TopNavPrefs.navPos.atBottom) 78.dp else 20.dp

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(HgColors.BgTop, HgColors.BgBottom))),
    ) {
        val currentSeries = activeSeries
        if (currentSeries != null) {
            HongguoDetailView(
                series = currentSeries,
                topInset = topBarInset,
                bottomInset = bottomBarInset,
                compact = compact,
                onBack = { activeSeries = null },
                onOpenRelated = { related -> activeSeries = related },
            )
        } else {
            val cols = if (compact) 3 else 5
            val hPad = if (compact) 14.dp else 28.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = topBarInset, start = hPad, end = hPad),
            ) {
                // ── 第 1 行：榜单/分类胶囊 + 右侧醒目蓝色搜索按钮 ──
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HgChannel.entries.forEachIndexed { idx, ch ->
                            val selected = !searchMode && !filterActive && channel == ch
                            HgPill(
                                label = ch.label,
                                selected = selected,
                                modifier = (if (idx == 0) Modifier.focusRequester(contentFocus) else Modifier)
                                    .focusProperties {
                                        if (items.isNotEmpty()) down = gridFocus
                                    },
                                onClick = {
                                    searchMode = false
                                    filterActive = false
                                    channel = ch
                                },
                            )
                        }
                    }

                    // 右侧醒目蓝色「搜索」按钮（对齐参考图 1 / 图 5）
                    FocusableTile(
                        corner = 10.dp,
                        focusedScale = 1.03f,
                        baseColor = if (searchMode) HgColors.SearchBlueFocus else HgColors.SearchBlue,
                        focusedColor = HgColors.SearchBlueFocus,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Color.White,
                        onClick = { searchDialogOpen = true },
                    ) {
                        Text(
                            text = if (searchMode && searchQuery.isNotBlank()) "搜：$searchQuery" else "搜索",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .widthIn(min = 72.dp, max = 148.dp)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                // ── 第 2 行：筛选入口 / 搜索历史条 / 刷新 ──
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HgPill(
                        label = if (filterActive) "筛选 · 已生效" else "筛选",
                        selected = filterActive,
                        onClick = {
                            draftSelection = appliedSelection
                            filterDrawerOpen = true
                            if (discoveryGroups.isEmpty()) {
                                scope.launch(Dispatchers.IO) {
                                    runCatching {
                                        val fp = HongguoEngine.repo.filteredDiscovery(appliedSelection, null)
                                        withContext(Dispatchers.Main) {
                                            if (fp.groups.isNotEmpty()) discoveryGroups = fp.groups
                                        }
                                    }
                                }
                            }
                        },
                    )

                    if (filterActive) {
                        val summary = appliedSelection.values.entries.mapNotNull { (k, v) ->
                            discoveryGroups.firstOrNull { it.type == k }
                                ?.options?.firstOrNull { it.id == v }?.label
                        }.joinToString(" · ").ifBlank { "全部 · 总榜" }
                        Text(
                            text = summary,
                            color = HgColors.TextSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                        HgSmallChip("清除筛选") {
                            appliedSelection = DiscoverySelection()
                            filterActive = false
                        }
                    } else if (searchMode) {
                        HgSmallChip("返回榜单") {
                            searchMode = false
                            searchQuery = ""
                        }
                        searchHistory.take(6).forEach { kw ->
                            HgSmallChip(kw, highlight = kw == searchQuery) {
                                searchQuery = kw
                                searchMode = true
                            }
                        }
                    } else {
                        Text(
                            text = when (channel) {
                                HgChannel.MINE -> "本机观看与收藏记录 · 共 ${items.size} 部"
                                else -> "${channel.label} · 下滑无限加载更多"
                            },
                            color = HgColors.TextSecondary,
                            fontSize = 12.sp,
                        )
                    }

                    Spacer(Modifier.width(4.dp))
                    HgSmallChip("刷新") { refreshNonce++ }
                }

                Spacer(Modifier.height(10.dp))

                // ── 主体海报瀑布流 ──
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        loading && items.isEmpty() -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    color = HgColors.AccentOrange,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(30.dp),
                                )
                                Text("正在加载红果短剧…", color = HgColors.TextSecondary, fontSize = 13.sp)
                            }
                        }
                        errorMsg != null && items.isEmpty() -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(errorMsg.orEmpty(), color = HgColors.TextSecondary, fontSize = 14.sp)
                                HgPill("重新加载", selected = true) { refreshNonce++ }
                            }
                        }
                        items.isEmpty() -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (channel == HgChannel.MINE) "还没有红果观看或收藏记录" else "暂无相关短剧",
                                    color = HgColors.TextSecondary,
                                    fontSize = 14.sp,
                                )
                            }
                        }
                        else -> {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(cols),
                                state = gridState,
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp),
                                verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
                                contentPadding = PaddingValues(bottom = bottomBarInset),
                            ) {
                                itemsIndexed(
                                    items = items,
                                    key = { idx, item -> "${item.series.id}_$idx" },
                                ) { idx, card ->
                                    HgPosterCard(
                                        item = card,
                                        modifier = if (idx == 0) Modifier.focusRequester(gridFocus) else Modifier,
                                        onClick = { activeSeries = card.series },
                                    )
                                }
                                item(span = { GridItemSpan(cols) }, key = "footer_loader") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 14.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        when {
                                            loadingMore -> Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                CircularProgressIndicator(
                                                    color = HgColors.AccentOrange,
                                                    strokeWidth = 2.dp,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Text("正在加载更多短剧…", color = HgColors.TextSecondary, fontSize = 12.sp)
                                            }
                                            hasMore -> HgSmallChip("加载更多") {
                                                scope.launch { fetchPage(page + 1, reset = false) }
                                            }
                                            else -> Text(
                                                "已全部加载（共 ${items.size} 部）",
                                                color = HgColors.TextMuted,
                                                fontSize = 12.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── 右侧多维筛选抽屉（对齐参考图 4） ──
        AnimatedVisibility(
            visible = filterDrawerOpen,
            enter = fadeIn() + slideInHorizontally(initialOffsetX = { it / 2 }),
            exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it / 2 }),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000)),
            ) {
                HongguoFilterDrawer(
                    groups = discoveryGroups,
                    selection = draftSelection,
                    onSelect = { type, id ->
                        val next = draftSelection.choose(type, id)
                        draftSelection = next
                        // 切换主类型（genre）时刷新服务端下发的下级维度选项
                        if (type == "genre") {
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    val fp = HongguoEngine.repo.filteredDiscovery(next, null)
                                    withContext(Dispatchers.Main) {
                                        if (fp.groups.isNotEmpty()) discoveryGroups = fp.groups
                                    }
                                }
                            }
                        }
                    },
                    onReset = {
                        draftSelection = DiscoverySelection()
                    },
                    onApply = {
                        appliedSelection = draftSelection
                        filterActive = true
                        searchMode = false
                        filterDrawerOpen = false
                    },
                    onClose = { filterDrawerOpen = false },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(if (compact) 320.dp else 440.dp),
                )
            }
        }

        // ── 搜索输入面板 ──
        if (searchDialogOpen) {
            TextInputPanel(
                title = "搜索红果短剧 / 漫剧",
                hint = "输入剧名或关键词（如：修仙、战神、甜宠）",
                label = "搜索",
                initial = searchQuery,
                onDismiss = { searchDialogOpen = false },
                onSubmit = { raw ->
                    searchDialogOpen = false
                    val kw = raw.trim()
                    if (kw.isNotEmpty()) {
                        searchQuery = kw
                        searchHistory = HongguoEngine.saveSearchKeyword(context, kw)
                        filterActive = false
                        searchMode = true
                        activeSeries = null
                    }
                },
            )
        }
    }
}

@Composable
private fun HgPosterCard(
    item: HgCardItem,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.04f,
        baseColor = HgColors.CardBg,
        focusedColor = Color(0xFF1E2636),
        borderColor = HgColors.BorderSubtle,
        focusedBorderColor = HgColors.FocusBorder,
        onClick = onClick,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.68f)
                    .background(Color(0xFF10151F)),
            ) {
                AsyncImage(
                    model = item.series.cover,
                    contentDescription = item.series.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 左上角排名徽章（第1–3名暖橙高亮，第4名起深灰半透明）
                item.rank?.let { r ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (r <= 3) HgColors.RankTopBg else HgColors.RankOtherBg)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "第${r}名",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 9.dp, vertical = 8.dp),
            ) {
                Text(
                    text = item.series.title,
                    color = HgColors.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = item.metricText.ifBlank { item.series.badge }.ifBlank { item.series.tags }
                if (sub.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = sub,
                        color = HgColors.TextSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HongguoFilterDrawer(
    groups: List<DiscoveryGroup>,
    selection: DiscoverySelection,
    onSelect: (type: String, id: String) -> Unit,
    onReset: () -> Unit,
    onApply: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(HgColors.DrawerBg)
            .border(1.dp, HgColors.BorderSubtle)
            .padding(horizontal = 20.dp, vertical = 18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "筛选 · 红果片库",
                color = HgColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            HgSmallChip("关闭", onClick = onClose)
        }
        Spacer(Modifier.height(14.dp))

        if (groups.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = HgColors.AccentOrange,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                    Text("正在拉取筛选条件…", color = HgColors.TextSecondary, fontSize = 13.sp)
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                groups.forEach { group ->
                    val currentVal = selection.values[group.type].orEmpty()
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = group.label,
                            color = HgColors.TextSecondary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HgSmallChip("不限", highlight = currentVal.isEmpty()) {
                                onSelect(group.type, "")
                            }
                            group.options.take(24).forEach { opt ->
                                HgSmallChip(opt.label, highlight = currentVal == opt.id) {
                                    onSelect(group.type, opt.id)
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FocusableTile(
                modifier = Modifier.weight(1f),
                corner = 10.dp,
                focusedScale = 1.02f,
                baseColor = HgColors.PillIdle,
                focusedColor = Color(0xFF283347),
                borderColor = HgColors.BorderSubtle,
                focusedBorderColor = HgColors.FocusBorder,
                onClick = onReset,
            ) {
                Text(
                    text = "重置",
                    color = HgColors.TextPrimary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
                )
            }
            FocusableTile(
                modifier = Modifier.weight(1.6f),
                corner = 10.dp,
                focusedScale = 1.02f,
                baseColor = HgColors.PillActiveBg,
                focusedColor = HgColors.AccentOrange,
                borderColor = HgColors.FocusBorder,
                focusedBorderColor = Color.White,
                onClick = onApply,
            ) {
                Text(
                    text = "应用筛选",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
                )
            }
        }
    }
}

/**
 * 剧集详情页（参考图 6：顶部返回 + 左海报右简介与开始观看/收藏 + 20 集分组网格选集 + 相关推荐）。
 */
@Composable
private fun HongguoDetailView(
    series: Series,
    topInset: androidx.compose.ui.unit.Dp,
    bottomInset: androidx.compose.ui.unit.Dp,
    compact: Boolean,
    onBack: () -> Unit,
    onOpenRelated: (Series) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playFocus = remember { FocusRequester() }
    var detail by remember { mutableStateOf<Detail?>(null) }

    DisposableEffect(playFocus) {
        NavSignals.registerContentFocus(playFocus)
        onDispose { NavSignals.unregisterContentFocus(playFocus) }
    }
    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var launchingEpisode by remember { mutableStateOf<Int?>(null) }
    var groupPage by remember { mutableIntStateOf(0) }
    var quality by remember { mutableIntStateOf(HongguoEngine.preferredQuality(context)) }

    val libId = remember(series.id) { HongguoEngine.libraryIdOf(series.id) }
    var isFavorite by remember(series.id) { mutableStateOf(false) }
    var hasHistory by remember(series.id) { mutableStateOf(false) }
    var resumeEpIdx by remember(series.id) { mutableIntStateOf(0) }
    var resumePosMs by remember(series.id) { mutableStateOf(0L) }

    LaunchedEffect(series.id) {
        loading = true
        errorMsg = null
        val savedHist = runCatching { LibraryStore.progress(libId) }.getOrNull()
        val savedFav = runCatching { LibraryStore.inShelf(libId) }.getOrDefault(false)
        isFavorite = savedFav
        if (savedHist != null) {
            hasHistory = true
            resumeEpIdx = savedHist.episodeIndex.coerceAtLeast(0)
            resumePosMs = savedHist.positionMs
        } else {
            hasHistory = false
            resumeEpIdx = 0
            resumePosMs = 0L
        }
        groupPage = (resumeEpIdx / 20).coerceAtLeast(0)
        kotlinx.coroutines.delay(60)
        runCatching { playFocus.requestFocus() }
        runCatching { HongguoEngine.loadDetail(series) }
            .onSuccess { d ->
                detail = d
                if (d.episodes.isEmpty()) errorMsg = "暂无可播放的分集"
            }
            .onFailure { e ->
                errorMsg = e.message?.takeIf { it.isNotBlank() } ?: "获取剧集详情失败"
            }
        loading = false
    }

    fun startPlay(epIndex: Int) {
        val d = detail ?: return
        if (launchingEpisode != null) return
        launchingEpisode = epIndex
        scope.launch {
            val resumeMs = if (hasHistory && resumeEpIdx == epIndex) resumePosMs else 0L
            val res = HongguoEngine.playEpisode(context, d, epIndex, maxQuality = quality, resumeMs = resumeMs)
            launchingEpisode = null
            if (res.isSuccess) {
                hasHistory = true
                resumeEpIdx = epIndex
            }
            res.onFailure { err ->
                Toast.makeText(
                    context,
                    "起播失败：${err.message ?: "请切换清晰度或稍后重试"}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    val hPad = if (compact) 14.dp else 32.dp
    val shownSeries = detail?.series ?: series
    val episodes = detail?.episodes.orEmpty()
    val pageSize = 20
    val totalGroups = ((episodes.size + pageSize - 1) / pageSize).coerceAtLeast(1)
    val safeGroup = groupPage.coerceIn(0, totalGroups - 1)
    val rangeStart = safeGroup * pageSize
    val rangeEnd = minOf(rangeStart + pageSize, episodes.size)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = topInset, start = hPad, end = hPad, bottom = bottomInset),
    ) {
        // 顶部返回栏
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HgPill("‹ 返回", onClick = onBack)
            Text(
                text = "剧集详情",
                color = HgColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            if (launchingEpisode != null) {
                Spacer(Modifier.width(8.dp))
                CircularProgressIndicator(
                    color = HgColors.AccentOrange,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "正在解析第 ${launchingEpisode!! + 1} 集…",
                    color = HgColors.PillActiveText,
                    fontSize = 12.5.sp,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // 顶部详情信息卡（左海报 + 右标题/标签/简介/操作按钮）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 14.dp else 22.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AsyncImage(
                model = shownSeries.cover,
                contentDescription = shownSeries.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(if (compact) 108.dp else 148.dp)
                    .aspectRatio(0.68f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(HgColors.CardBg),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = shownSeries.title,
                    color = HgColors.TextPrimary,
                    fontSize = if (compact) 18.sp else 23.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                val metaParts = buildList {
                    if (episodes.isNotEmpty()) add("共 ${episodes.size} 集")
                    else if (shownSeries.badge.isNotBlank()) add(shownSeries.badge)
                    if (shownSeries.tags.isNotBlank()) add(shownSeries.tags)
                    val social = detail?.social
                    if (social != null && social.heatText.isNotBlank()) add(social.heatText)
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        color = HgColors.TextSecondary,
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                if (shownSeries.description.isNotBlank()) {
                    Text(
                        text = shownSeries.description,
                        color = HgColors.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        maxLines = if (compact) 4 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(14.dp))
                } else {
                    Spacer(Modifier.height(10.dp))
                }

                // 主操作行：开始观看 / 收藏 / 清晰度
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    FocusableTile(
                        modifier = Modifier.focusRequester(playFocus),
                        corner = 10.dp,
                        focusedScale = 1.03f,
                        baseColor = HgColors.PillActiveBg,
                        focusedColor = HgColors.AccentOrange,
                        borderColor = HgColors.FocusBorder,
                        focusedBorderColor = Color.White,
                        onClick = { if (episodes.isNotEmpty()) startPlay(resumeEpIdx.coerceIn(0, episodes.lastIndex)) },
                    ) {
                        Text(
                            text = if (hasHistory) "继续第 ${resumeEpIdx + 1} 集" else "开始观看",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                        )
                    }
                    HgPill(
                        label = if (isFavorite) "★ 已收藏" else "☆ 收藏",
                        selected = isFavorite,
                        onClick = {
                            val targetFav = !isFavorite
                            isFavorite = targetFav
                            scope.launch(Dispatchers.IO) {
                                if (!targetFav) {
                                    LibraryStore.removeFromShelf(libId)
                                } else {
                                    LibraryStore.saveCms(
                                        CmsApi.Item(
                                            id = libId,
                                            name = shownSeries.title,
                                            pic = shownSeries.cover,
                                            remarks = shownSeries.badge,
                                            year = null,
                                            area = null,
                                            typeName = "红果短剧",
                                            desc = shownSeries.description,
                                            lines = emptyList(),
                                        ),
                                        kind = MediaKind.DRAMA,
                                    )
                                    LibraryStore.addToShelf(libId, MediaKind.DRAMA)
                                }
                            }
                        },
                    )
                    HgPill(
                        label = "清晰度 ${quality}P",
                        onClick = {
                            val next = when (quality) {
                                1080 -> 720
                                720 -> 480
                                else -> 1080
                            }
                            quality = next
                            HongguoEngine.setPreferredQuality(context, next)
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(22.dp))

        // ── 选集区（20 集分组网格，参考图 6） ──
        when {
            loading -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 20.dp),
                ) {
                    CircularProgressIndicator(
                        color = HgColors.AccentOrange,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                    Text("正在读取全部分集…", color = HgColors.TextSecondary, fontSize = 13.sp)
                }
            }
            errorMsg != null && episodes.isEmpty() -> {
                Text(errorMsg.orEmpty(), color = HgColors.TextSecondary, fontSize = 13.sp)
            }
            episodes.isNotEmpty() -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (totalGroups > 1) {
                        HgSmallChip("‹ 上一组") {
                            if (safeGroup > 0) groupPage = safeGroup - 1
                        }
                    }
                    Text(
                        text = "第 ${rangeStart + 1}–${rangeEnd} 集（共 ${episodes.size} 集）",
                        color = HgColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (totalGroups > 1) {
                        HgSmallChip("下一组 ›") {
                            if (safeGroup < totalGroups - 1) groupPage = safeGroup + 1
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                val epCols = if (compact) 5 else 10
                val groupIndices = (rangeStart until rangeEnd).toList()
                val chunkedRows = groupIndices.chunked(epCols)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    chunkedRows.forEach { rowIndices ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowIndices.forEach { epIdx ->
                                val isCurrent = epIdx == resumeEpIdx
                                val isLoadingThis = launchingEpisode == epIdx
                                FocusableTile(
                                    modifier = Modifier.weight(1f),
                                    corner = 10.dp,
                                    focusedScale = 1.04f,
                                    baseColor = if (isCurrent) HgColors.PillActiveBg else HgColors.PillIdle,
                                    focusedColor = HgColors.AccentOrange,
                                    borderColor = if (isCurrent) HgColors.FocusBorder else HgColors.BorderSubtle,
                                    focusedBorderColor = Color.White,
                                    onClick = { startPlay(epIdx) },
                                ) {
                                    Text(
                                        text = if (isLoadingThis) "…" else "${epIdx + 1}",
                                        color = if (isCurrent) HgColors.PillActiveText else HgColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                    )
                                }
                            }
                            repeat(epCols - rowIndices.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }

        // 相关推荐横排（有数据时展示）
        val related = detail?.related.orEmpty()
        if (related.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            Text(
                text = "相关推荐",
                color = HgColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(related.take(12), key = { it.id }) { rel ->
                    Box(Modifier.width(if (compact) 105.dp else 132.dp)) {
                        HgPosterCard(
                            item = HgCardItem(series = rel, metricText = rel.badge.ifBlank { rel.tags }),
                            onClick = { onOpenRelated(rel) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HgPill(
    label: String,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 10.dp,
        focusedScale = 1.03f,
        baseColor = if (selected) HgColors.PillActiveBg else HgColors.PillIdle,
        focusedColor = if (selected) HgColors.AccentOrange else Color(0xFF283347),
        borderColor = if (selected) HgColors.FocusBorder else Color.Transparent,
        focusedBorderColor = HgColors.FocusBorder,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = if (selected) HgColors.PillActiveText else HgColors.TextPrimary,
            fontSize = 13.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun HgSmallChip(
    label: String,
    highlight: Boolean = false,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 8.dp,
        focusedScale = 1.03f,
        baseColor = if (highlight) HgColors.PillActiveBg else HgColors.PillIdle,
        focusedColor = Color(0xFF283347),
        borderColor = if (highlight) HgColors.FocusBorder else HgColors.BorderSubtle,
        focusedBorderColor = HgColors.FocusBorder,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = if (highlight) HgColors.PillActiveText else HgColors.TextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
