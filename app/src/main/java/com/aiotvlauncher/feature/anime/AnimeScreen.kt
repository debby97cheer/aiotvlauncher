package com.aiotvlauncher.feature.anime

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.anime.AnimeSettings
import com.aiotvlauncher.data.anime.AnimeSettings.Accent
import com.aiotvlauncher.data.anime.AnimeSettings.StartupSection
import com.aiotvlauncher.data.anime.AnimeSourceEngine
import com.aiotvlauncher.data.anime.BangumiApi
import com.aiotvlauncher.data.anime.BangumiApi.AnimeDetail
import com.aiotvlauncher.data.anime.BangumiApi.AnimeSubject
import com.aiotvlauncher.data.anime.BangumiApi.CalendarDay
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar

private object AnimeColors {
    val Bg = Color(0xFF0A0F17)
    val Card = Color(0xFF131B26)
    val Capsule = Color(0xCC182230)
    val CapsuleBorder = Color(0x733B4E66)
    val Elevated = Color(0xFF1B2636)
    val TextPrimary = Color(0xFFEAF2FA)
    val TextSecondary = Color(0xFFA3B4C8)
    val TextMuted = Color(0xFF6B7E94)
}

private enum class AnimeTab(val label: String) {
    RECOMMEND("番剧推荐"),
    CALENDAR("新番时间表"),
    RANKING("排行榜"),
    MINE("我的追番"),
    SEARCH("搜索"),
    SETTINGS("动漫设置"),
}

private fun todayWeekday(): Int {
    val cal = Calendar.getInstance()
    return when (cal.get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY -> 1
        Calendar.TUESDAY -> 2
        Calendar.WEDNESDAY -> 3
        Calendar.THURSDAY -> 4
        Calendar.FRIDAY -> 5
        Calendar.SATURDAY -> 6
        else -> 7
    }
}

/**
 * AnimeFlow 动漫 Tab（参考 openAnimeFlow/AnimeFlow 实现）。
 *
 * 视觉采用深空曜石底 + AnimeFlow 标志性青蓝（#5CDCF6，10 色可在设置切换）玻璃胶囊导航，
 * 涵盖「今日放送」「继续观看」「热门番剧」「7 日新番表」「多维度排行榜」「Bangumi 评分分布详情」
 * 与基于 girigiri / 采集站的双源流式选集播放。
 */
@Composable
fun AnimeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagePad = Metrics.pagePad()
    val wide = LocalConfiguration.current.screenWidthDp >= 840
    val accent = Color(AnimeSettings.accent.argb)
    val accentSoft = accent.copy(alpha = 0.20f)

    LaunchedEffect(Unit) {
        AnimeSettings.init(context)
        com.aiotvlauncher.data.anime.BangumiMirrorRepo.init(context)
        launch { com.aiotvlauncher.data.anime.BangumiMirrorRepo.refreshIfStale(context) }
    }

    var activeTab by remember {
        mutableStateOf(
            when (AnimeSettings.startupSection) {
                StartupSection.RECOMMEND -> AnimeTab.RECOMMEND
                StartupSection.CALENDAR -> AnimeTab.CALENDAR
                StartupSection.RANKING -> AnimeTab.RANKING
            }
        )
    }
    var detailSubjectId by remember { mutableStateOf<Int?>(null) }
    var detailSeedSubject by remember { mutableStateOf<AnimeSubject?>(null) }

    // 推荐 / 时间表 / 排行 / 搜索数据状态
    var calendarDays by remember { mutableStateOf<List<CalendarDay>>(emptyList()) }
    var trending by remember { mutableStateOf<List<AnimeSubject>>(emptyList()) }
    var recLoading by remember { mutableStateOf(false) }
    var recError by remember { mutableStateOf<String?>(null) }
    var trendingOffset by remember { mutableIntStateOf(0) }

    var selectedWeekday by remember { mutableIntStateOf(todayWeekday()) }

    var rankSort by remember { mutableStateOf("rank") }
    var rankYear by remember { mutableStateOf<Int?>(null) }
    var rankItems by remember { mutableStateOf<List<AnimeSubject>>(emptyList()) }
    var rankLoading by remember { mutableStateOf(false) }
    var rankError by remember { mutableStateOf<String?>(null) }

    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<AnimeSubject>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchInputOpen by remember { mutableStateOf(false) }

    var customPluginInputOpen by remember { mutableStateOf(false) }
    var mirrorInputOpen by remember { mutableStateOf(false) }

    BackHandler(enabled = detailSubjectId != null) {
        detailSubjectId = null
    }

    suspend fun loadRecommend(reset: Boolean = false) {
        if (recLoading) return
        recLoading = true
        recError = null
        val calRes = BangumiApi.calendar(forceRefresh = reset)
        calRes.onSuccess { calendarDays = it }
        val off = if (reset) 0 else trendingOffset
        val trRes = BangumiApi.trending(limit = 25, offset = off)
        trRes.onSuccess { list ->
            trending = if (reset) list else (trending + list).distinctBy { it.id }
            trendingOffset = trending.size
        }.onFailure { err ->
            if (trending.isEmpty()) recError = err.message ?: "加载番剧推荐失败"
        }
        recLoading = false
    }

    suspend fun loadRanking(reset: Boolean = true) {
        if (rankLoading) return
        rankLoading = true
        rankError = null
        val off = if (reset) 0 else rankItems.size
        BangumiApi.ranking(sort = rankSort, year = rankYear, limit = 25, offset = off)
            .onSuccess { list ->
                rankItems = if (reset) list else (rankItems + list).distinctBy { it.id }
            }
            .onFailure { err ->
                if (rankItems.isEmpty()) rankError = err.message ?: "加载排行榜失败"
            }
        rankLoading = false
    }

    fun runSearch(kw: String) {
        val clean = kw.trim()
        searchQuery = clean
        activeTab = AnimeTab.SEARCH
        if (clean.isEmpty()) {
            searchResults = emptyList()
            return
        }
        scope.launch {
            searching = true
            BangumiApi.search(clean, limit = 25)
                .onSuccess { searchResults = it }
                .onFailure {
                    searchResults = emptyList()
                    Toast.makeText(context, "搜索失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
            searching = false
        }
    }

    LaunchedEffect(AnimeSettings.dataSourceMode, AnimeSettings.bangumiMirrorUrl) {
        loadRecommend(reset = true)
        if (activeTab == AnimeTab.RANKING) {
            loadRanking(reset = true)
        }
    }

    LaunchedEffect(activeTab, rankSort, rankYear) {
        if (activeTab == AnimeTab.RANKING) {
            loadRanking(reset = true)
        }
    }

    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val firstTabFocus = remember { FocusRequester() }
    val detailFirstFocus = remember { FocusRequester() }
    val contentFirstFocus = remember { FocusRequester() }
    DisposableEffect(detailSubjectId) {
        val target = if (detailSubjectId != null) detailFirstFocus else firstTabFocus
        NavSignals.registerContentFocus(target)
        onDispose { NavSignals.unregisterContentFocus(target) }
    }
    val navPos = TopNavPrefs.navPos
    val navTopInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && !navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "animeNavTopInset",
    )
    val navBottomInset by animateDpAsState(
        targetValue = if (ShellChrome.topBarVisible && navPos.atBottom) 68.dp else 0.dp,
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "animeNavBottomInset",
    )

    fun openAnimeSubject(id: Int) {
        val seed = trending.firstOrNull { it.id == id }
            ?: calendarDays.asSequence().flatMap { it.items.asSequence() }.firstOrNull { it.id == id }
            ?: rankItems.firstOrNull { it.id == id }
            ?: searchResults.firstOrNull { it.id == id }
        detailSeedSubject = seed
        detailSubjectId = id
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AnimeColors.Bg),
    ) {
        val showId = detailSubjectId
        if (showId != null) {
            AnimeDetailView(
                subjectId = showId,
                seedSubject = detailSeedSubject,
                accent = accent,
                accentSoft = accentSoft,
                topInset = navTopInset,
                bottomInset = navBottomInset,
                firstFocus = detailFirstFocus,
                onBack = { detailSubjectId = null; detailSeedSubject = null },
                onOpenSubject = { nextId -> openAnimeSubject(nextId) },
                onSearchTag = { tag ->
                    detailSubjectId = null
                    detailSeedSubject = null
                    runSearch(tag)
                },
            )
        } else {
            val paneContent: @Composable (Modifier) -> Unit = { contentMod ->
                Box(modifier = contentMod) {
                    when (activeTab) {
                        AnimeTab.RECOMMEND -> AnimeRecommendPane(
                            wide = wide,
                            accent = accent,
                            calendarDays = calendarDays,
                            trending = trending,
                            loading = recLoading,
                            error = recError,
                            firstContentFocus = contentFirstFocus,
                            topBarFocus = firstTabFocus,
                            onOpenCalendar = { activeTab = AnimeTab.CALENDAR },
                            onOpenSubject = { openAnimeSubject(it) },
                            onLoadMore = { scope.launch { loadRecommend(reset = false) } },
                            onRetry = { scope.launch { loadRecommend(reset = true) } },
                        )

                        AnimeTab.CALENDAR -> AnimeCalendarPane(
                            wide = wide,
                            accent = accent,
                            days = calendarDays,
                            selectedDay = selectedWeekday,
                            firstContentFocus = contentFirstFocus,
                            onSelectDay = { selectedWeekday = it },
                            onOpenSubject = { openAnimeSubject(it) },
                            onRefresh = { scope.launch { loadRecommend(reset = true) } },
                        )

                        AnimeTab.RANKING -> AnimeRankingPane(
                            wide = wide,
                            accent = accent,
                            accentSoft = accentSoft,
                            sort = rankSort,
                            year = rankYear,
                            items = rankItems,
                            loading = rankLoading,
                            error = rankError,
                            firstContentFocus = contentFirstFocus,
                            onSort = { rankSort = it },
                            onYear = { rankYear = it },
                            onOpenSubject = { openAnimeSubject(it) },
                            onLoadMore = { scope.launch { loadRanking(reset = false) } },
                        )

                        AnimeTab.MINE -> AnimeMinePane(
                            wide = wide,
                            accent = accent,
                            firstContentFocus = contentFirstFocus,
                            onOpenSubject = { openAnimeSubject(it) },
                        )

                        AnimeTab.SEARCH -> AnimeSearchPane(
                            wide = wide,
                            accent = accent,
                            query = searchQuery,
                            results = searchResults,
                            searching = searching,
                            onEditQuery = { searchInputOpen = true },
                            onQuickTag = { runSearch(it) },
                            onOpenSubject = { openAnimeSubject(it) },
                        )

                        AnimeTab.SETTINGS -> AnimeSettingsPane(
                            accent = accent,
                            accentSoft = accentSoft,
                            firstContentFocus = contentFirstFocus,
                            onEditMirror = { mirrorInputOpen = true },
                            onRefreshMirrors = {
                                scope.launch {
                                    val res = com.aiotvlauncher.data.anime.BangumiMirrorRepo.refreshIfStale(context, force = true)
                                    BangumiApi.clearCache()
                                    val msg = res.fold(
                                        onSuccess = { list -> "已同步社区镜像清单：${list.joinToString("、")}" },
                                        onFailure = { "同步镜像清单失败：${it.message}" },
                                    )
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onImportCustomPlugin = { customPluginInputOpen = true },
                        )
                    }
                }
            }

            if (wide) {
                val focusManager = LocalFocusManager.current
                val immersiveRecommend = activeTab == AnimeTab.RECOMMEND
                // Izuko TV 风格：去掉 AnimeFlow 胶囊，左侧紧凑竖向导航栏，右侧推荐页全幅沉浸式无框铺满顶边与右边
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = if (immersiveRecommend) 0.dp else navTopInset + 4.dp,
                            bottom = navBottomInset,
                        ),
                ) {
                    Column(
                        modifier = Modifier
                            .width(104.dp)
                            .fillMaxHeight()
                            .padding(
                                start = 12.dp,
                                end = 8.dp,
                                top = if (immersiveRecommend) navTopInset + 10.dp else 8.dp,
                                bottom = 12.dp,
                            )
                            .onPreviewKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight) {
                                    val jumped = runCatching { contentFirstFocus.requestFocus(); true }.getOrDefault(false)
                                    if (!jumped) {
                                        runCatching { focusManager.moveFocus(FocusDirection.Right) }.getOrDefault(false)
                                    } else true
                                } else false
                            },
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AnimeTab.entries.forEach { tab ->
                            val selected = activeTab == tab
                            FocusableTile(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusProperties { right = contentFirstFocus },
                                corner = 12.dp,
                                focusedScale = 1.03f,
                                baseColor = if (selected) accentSoft else Color.Transparent,
                                focusedColor = AnimeColors.Elevated,
                                borderColor = if (selected) accent.copy(alpha = 0.7f) else Color.Transparent,
                                focusedBorderColor = Color.White,
                                focusRequester = if (selected) firstTabFocus else null,
                                onClick = {
                                    if (tab == AnimeTab.SEARCH && searchQuery.isBlank()) {
                                        searchInputOpen = true
                                    }
                                    activeTab = tab
                                },
                            ) {
                                Text(
                                    tab.label,
                                    color = if (selected) accent else AnimeColors.TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        FocusableTile(
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusProperties { right = contentFirstFocus },
                            corner = 12.dp,
                            focusedScale = 1.03f,
                            baseColor = AnimeColors.Capsule,
                            focusedColor = AnimeColors.Elevated,
                            borderColor = AnimeColors.CapsuleBorder,
                            focusedBorderColor = accent,
                            onClick = { searchInputOpen = true },
                        ) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "搜：$searchQuery" else "搜索番剧",
                                color = if (searchQuery.isNotBlank()) accent else AnimeColors.TextSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                    paneContent(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(end = if (immersiveRecommend) 0.dp else 18.dp),
                    )
                }
            } else {
                // 手机竖屏：去掉 AnimeFlow 胶囊，保留顶部紧凑可横滑子导航
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = pagePad)
                        .padding(top = 8.dp + navTopInset, bottom = navBottomInset),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                                    runCatching { contentFirstFocus.requestFocus(); true }.getOrDefault(false)
                                } else false
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AnimeTab.entries.forEach { tab ->
                            val selected = activeTab == tab
                            FocusableTile(
                                corner = 18.dp,
                                focusedScale = 1.03f,
                                baseColor = if (selected) accentSoft else AnimeColors.Capsule,
                                focusedColor = AnimeColors.Elevated,
                                borderColor = if (selected) accent.copy(alpha = 0.7f) else Color.Transparent,
                                focusedBorderColor = Color.White,
                                focusRequester = if (selected) firstTabFocus else null,
                                onClick = {
                                    if (tab == AnimeTab.SEARCH && searchQuery.isBlank()) {
                                        searchInputOpen = true
                                    }
                                    activeTab = tab
                                },
                            ) {
                                Text(
                                    tab.label,
                                    color = if (selected) accent else AnimeColors.TextSecondary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }
                        FocusableTile(
                            corner = 18.dp,
                            focusedScale = 1.03f,
                            baseColor = AnimeColors.Capsule,
                            focusedColor = AnimeColors.Elevated,
                            borderColor = AnimeColors.CapsuleBorder,
                            focusedBorderColor = accent,
                            onClick = { searchInputOpen = true },
                        ) {
                            Text(
                                text = if (searchQuery.isNotBlank()) "搜：$searchQuery" else "搜索番剧",
                                color = if (searchQuery.isNotBlank()) accent else AnimeColors.TextSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    paneContent(Modifier.weight(1f).fillMaxWidth())
                }
            }
        }

        if (searchInputOpen) {
            TextInputPanel(
                title = "搜索动漫（Bangumi + 在线番剧源）",
                hint = "输入中文译名、日文原名或关键词",
                label = "搜索",
                initial = searchQuery,
                onDismiss = { searchInputOpen = false },
                onSubmit = { q ->
                    searchInputOpen = false
                    runSearch(q)
                },
            )
        }

        if (mirrorInputOpen) {
            TextInputPanel(
                title = "自定义 Bangumi 镜像域名或地址",
                hint = "留空使用默认（fxbgm.tv + izuko-tv 镜像清单），可填如 fxbgm.tv 或 https://your-mirror/p1",
                label = "保存镜像",
                initial = AnimeSettings.bangumiMirrorUrl,
                onDismiss = { mirrorInputOpen = false },
                onSubmit = { raw ->
                    AnimeSettings.setBangumiMirrorUrl(context, raw)
                    mirrorInputOpen = false
                    Toast.makeText(
                        context,
                        if (raw.isBlank()) "已恢复默认镜像策略" else "已保存自定义镜像：${raw.trim()}",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }

        if (customPluginInputOpen) {
            TextInputPanel(
                title = "导入 AnimeFlow API v2 插件 JSON",
                hint = "粘贴遵循 AnimeFlow 规则格式的 JSON 内容",
                label = "保存插件",
                initial = AnimeSettings.customPluginJson,
                multiLine = true,
                onDismiss = { customPluginInputOpen = false },
                onSubmit = { raw ->
                    AnimeSettings.setCustomPluginJson(context, raw)
                    customPluginInputOpen = false
                    Toast.makeText(
                        context,
                        if (raw.isBlank()) "已清空自定义插件" else "已保存自定义插件配置",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
    }
}

@Composable
private fun AnimeRecommendPane(
    wide: Boolean,
    accent: Color,
    calendarDays: List<CalendarDay>,
    trending: List<AnimeSubject>,
    loading: Boolean,
    error: String?,
    firstContentFocus: FocusRequester,
    topBarFocus: FocusRequester,
    onOpenCalendar: () -> Unit,
    onOpenSubject: (Int) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
) {
    val today = todayWeekday()
    val todayDay = calendarDays.firstOrNull { it.weekday == today } ?: calendarDays.firstOrNull()
    val history = AnimeSettings.history
    val cols = if (wide) AnimeSettings.gridColumns else 3
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()

    val hasToday = todayDay != null && todayDay.items.isNotEmpty()
    val hasHistory = history.isNotEmpty()
    // ZenkaiTV 风格顶部主推 Hero 轮播池：优先从热门番剧和今日放送挑选带封面的前 6 部
    val heroItems = remember(trending, todayDay) {
        (trending.take(6) + todayDay?.items.orEmpty().take(4))
            .distinctBy { it.id }
            .filter { !(it.coverLarge ?: it.cover).isNullOrBlank() }
            .take(6)
    }
    val hasHero = heroItems.isNotEmpty()
    // 防止 calendarDays 先于 heroItems 到达后，顶部动态插入 zenkai_hero 被 LazyVerticalGrid 顶到负坐标露半截压住顶栏
    LaunchedEffect(hasHero) {
        if (hasHero && gridState.firstVisibleItemIndex <= 1) {
            runCatching { gridState.scrollToItem(0, 0) }
        }
    }
    // Izuko TV 风格「因为你喜欢」：根据本地观看记录推荐高分相似番剧
    val becauseYouLike = remember(trending, history) {
        if (history.isEmpty() || trending.size < 6) emptyList()
        else {
            val watchedIds = history.map { it.subjectId }.toSet()
            trending.filter { it.id !in watchedIds && it.score >= 7.0 }.take(10)
        }
    }
    val hasBecauseLike = becauseYouLike.isNotEmpty()
    var heroIndex by remember(heroItems) { mutableIntStateOf(0) }
    LaunchedEffect(heroItems.size) {
        if (heroItems.size <= 1) return@LaunchedEffect
        while (true) {
            delay(8_000L)
            heroIndex = (heroIndex + 1) % heroItems.size
        }
    }

    val heroPlayFocus = if (hasHero) firstContentFocus else remember { FocusRequester() }
    val todayFirstFocus = if (!hasHero && hasToday) firstContentFocus else remember { FocusRequester() }
    val historyFirstFocus = if (!hasHero && !hasToday && hasHistory) firstContentFocus else remember { FocusRequester() }
    val trendingFirstFocus = if (!hasHero && !hasToday && !hasHistory) firstContentFocus else remember { FocusRequester() }

    // 计算每一段在 LazyVerticalGrid 中的真实起始下标，按 ↓/↑ 跨段时主动滚动并送焦，
    // 彻底解决电视 540dp 屏幕高度下 LazyVerticalGrid 嵌套 LazyRow 导致视口外下一行按 ↓ 无法聚焦的问题。
    val heroOffset = if (hasHero) 1 else 0
    val todayRowIdx = if (hasToday) heroOffset + 1 else -1
    val historyRowIdx = if (hasHistory) heroOffset + (if (hasToday) 3 else 1) else -1
    val trendingFirstItemIdx = heroOffset + (if (hasToday) 2 else 0) + (if (hasHistory) 2 else 0) + 1

    fun jumpToSection(gridIdx: Int, requester: FocusRequester) {
        scope.launch {
            runCatching { gridState.animateScrollToItem(gridIdx.coerceAtLeast(0)) }
            delay(55)
            runCatching { requester.requestFocus() }
        }
    }

    if (loading && trending.isEmpty() && calendarDays.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("正在加载 Bangumi 番剧目录…", color = AnimeColors.TextSecondary, fontSize = 15.sp)
        }
        return
    }
    if (error != null && trending.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error, color = Palette.Warn, fontSize = 14.sp)
                Spacer(Modifier.height(10.dp))
                AnimePillChip(
                    "重试加载",
                    selected = true,
                    accent = accent,
                    focusRequester = firstContentFocus,
                    onClick = onRetry,
                )
            }
        }
        return
    }

    @OptIn(ExperimentalFoundationApi::class)
    val noJumpSpec = remember {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                val end = offset + size
                return when {
                    offset >= 0f && end <= containerSize -> 0f
                    offset < 0f && end <= containerSize -> offset
                    size > containerSize -> offset
                    else -> end - containerSize
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    CompositionLocalProvider(LocalBringIntoViewSpec provides noJumpSpec) {
    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(cols),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        if (hasHero) {
            val activeHero = heroItems[heroIndex.coerceIn(0, heroItems.lastIndex)]
            item(span = { GridItemSpan(cols) }, key = "zenkai_hero") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (wide) 384.dp else 248.dp)
                        .background(AnimeColors.Bg)
                        .onKeyEvent { ev ->
                            if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (ev.key) {
                                Key.DirectionUp -> runCatching { topBarFocus.requestFocus(); true }.getOrDefault(false)
                                Key.DirectionLeft -> if (wide) {
                                    runCatching { topBarFocus.requestFocus(); true }.getOrDefault(false)
                                } else false
                                Key.DirectionDown -> {
                                    when {
                                        hasToday -> jumpToSection(todayRowIdx, todayFirstFocus)
                                        hasHistory -> jumpToSection(historyRowIdx, historyFirstFocus)
                                        trending.isNotEmpty() -> jumpToSection(trendingFirstItemIdx, trendingFirstFocus)
                                        else -> return@onKeyEvent false
                                    }
                                    true
                                }
                                else -> false
                            }
                        },
                ) {
                    val heroCover = activeHero.coverLarge ?: activeHero.cover
                    // 底层全幅沉浸式氛围背景（铺满顶边与右边，无外框）
                    AsyncImage(
                        model = heroCover,
                        contentDescription = activeHero.displayTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.horizontalGradient(
                                    0f to AnimeColors.Bg,
                                    0.42f to Color(0xD80A0F17),
                                    0.72f to Color(0x880A0F17),
                                    1f to Color(0x440A0F17),
                                ),
                            ),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0f to Color(0x660A0F17),
                                    0.55f to Color(0x220A0F17),
                                    1f to AnimeColors.Bg,
                                ),
                            ),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = if (wide) 24.dp else 14.dp,
                                end = if (wide) 32.dp else 14.dp,
                                top = if (wide) 76.dp else 16.dp,
                                bottom = 24.dp,
                            ),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeHero.displayTitle,
                                color = Color.White,
                                fontSize = if (wide) 28.sp else 20.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (activeHero.score > 0.0) {
                                    Text(
                                        text = "★ %.1f".format(activeHero.score),
                                        color = Color(0xFFFFD166),
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                if (activeHero.rank > 0) {
                                    Text(
                                        text = "排名 #${activeHero.rank}",
                                        color = Color(0xFFD0DAE8),
                                        fontSize = 12.sp,
                                    )
                                }
                                val subText = activeHero.metaTags.take(3).joinToString(" · ")
                                if (subText.isNotBlank()) {
                                    Text(
                                        text = subText,
                                        color = AnimeColors.TextSecondary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FocusableTile(
                                    corner = 22.dp,
                                    focusedScale = 1.05f,
                                    baseColor = Color.White,
                                    focusedColor = Color.White,
                                    borderColor = Color.Transparent,
                                    focusedBorderColor = accent,
                                    focusRequester = heroPlayFocus,
                                    onClick = { onOpenSubject(activeHero.id) },
                                ) {
                                    Text(
                                        text = "▶ 开始观看",
                                        color = Color(0xFF0A0F17),
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                                    )
                                }
                                AnimePillChip(
                                    text = "新番时间表",
                                    selected = false,
                                    accent = accent,
                                    onClick = onOpenCalendar,
                                )
                                if (heroItems.size > 1) {
                                    AnimePillChip(
                                        text = "换一部 ›",
                                        selected = false,
                                        accent = accent,
                                        onClick = { heroIndex = (heroIndex + 1) % heroItems.size },
                                    )
                                }
                            }
                        }
                        // 右侧完整原比例高清主视觉海报（Bangumi 封面标准 0.71 比例，严丝合缝贴合圆角边框、零透明空边）
                        if (wide) {
                            AsyncImage(
                                model = activeHero.coverLarge ?: activeHero.cover,
                                contentDescription = activeHero.displayTitle,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .height(276.dp)
                                    .aspectRatio(0.71f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp)),
                            )
                        }
                    }
                    if (heroItems.size > 1) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            heroItems.indices.forEach { i ->
                                Box(
                                    modifier = Modifier
                                        .size(width = if (i == heroIndex) 18.dp else 6.dp, height = 6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(if (i == heroIndex) Color.White else Color(0x55FFFFFF)),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (hasToday) {
            val todayItems = todayDay!!.items
            item(span = { GridItemSpan(cols) }, key = "today_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "今日放送 · ${todayDay.label}（${todayItems.size} 部）",
                        color = AnimeColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    AnimePillChip("7 日新番表 ›", selected = false, accent = accent, onClick = onOpenCalendar)
                }
            }
            item(span = { GridItemSpan(cols) }, key = "today_row") {
                LazyRow(
                    modifier = Modifier.onKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (ev.key) {
                            Key.DirectionDown -> {
                                when {
                                    hasHistory -> jumpToSection(historyRowIdx, historyFirstFocus)
                                    trending.isNotEmpty() -> jumpToSection(trendingFirstItemIdx, trendingFirstFocus)
                                    else -> return@onKeyEvent false
                                }
                                true
                            }
                            Key.DirectionUp -> {
                                if (hasHero) {
                                    jumpToSection(0, heroPlayFocus)
                                    true
                                } else {
                                    runCatching { topBarFocus.requestFocus(); true }.getOrDefault(false)
                                }
                            }
                            else -> false
                        }
                    },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    itemsIndexed(todayItems, key = { _, it -> "cal_${it.id}" }) { idx, sub ->
                        AnimePosterCard(
                            subject = sub,
                            accent = accent,
                            modifier = Modifier.width(148.dp),
                            focusRequester = if (idx == 0) todayFirstFocus else null,
                            onClick = { onOpenSubject(sub.id) },
                        )
                    }
                }
            }
        }

        if (hasHistory) {
            item(span = { GridItemSpan(cols) }, key = "history_header") {
                Text(
                    "继续观看 · 追番进度",
                    color = AnimeColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            item(span = { GridItemSpan(cols) }, key = "history_row") {
                LazyRow(
                    modifier = Modifier.onKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (ev.key) {
                            Key.DirectionDown -> {
                                if (trending.isNotEmpty()) {
                                    jumpToSection(trendingFirstItemIdx, trendingFirstFocus)
                                    true
                                } else false
                            }
                            Key.DirectionUp -> {
                                if (hasToday) {
                                    jumpToSection(todayRowIdx, todayFirstFocus)
                                    true
                                } else {
                                    runCatching { topBarFocus.requestFocus(); true }.getOrDefault(false)
                                }
                            }
                            else -> false
                        }
                    },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(history.take(8), key = { _, it -> "hist_${it.subjectId}" }) { idx, h ->
                        val frac = if (h.totalEpisodes > 0) {
                            ((h.episodeIndex + 1).toFloat() / h.totalEpisodes.toFloat()).coerceIn(0.05f, 1f)
                        } else 0.35f
                        FocusableTile(
                            modifier = Modifier.width(248.dp),
                            corner = 12.dp,
                            focusedScale = 1.03f,
                            baseColor = AnimeColors.Card,
                            focusedColor = AnimeColors.Elevated,
                            borderColor = AnimeColors.CapsuleBorder,
                            focusedBorderColor = accent,
                            focusRequester = if (idx == 0) historyFirstFocus else null,
                            onClick = { onOpenSubject(h.subjectId) },
                        ) {
                            Column {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(16f / 9f)
                                        .background(AnimeColors.Elevated),
                                ) {
                                    if (!h.cover.isNullOrBlank()) {
                                        AsyncImage(
                                            model = h.cover,
                                            contentDescription = h.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.verticalGradient(
                                                    listOf(Color.Transparent, Color(0xCC0A0F17))
                                                )
                                            ),
                                    )
                                    Text(
                                        text = h.episodeTitle,
                                        color = accent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .fillMaxWidth()
                                            .height(3.dp)
                                            .background(Color(0x44FFFFFF)),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(frac)
                                                .fillMaxHeight()
                                                .background(accent),
                                        )
                                    }
                                }
                                Text(
                                    text = h.title,
                                    color = AnimeColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        item(span = { GridItemSpan(cols) }, key = "trending_header") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (hasBecauseLike) {
                    Text(
                        "因为你喜欢 · 为你推荐（Izuko 精选）",
                        color = AnimeColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        itemsIndexed(becauseYouLike, key = { _, it -> "byl_${it.id}" }) { _, sub ->
                            AnimePosterCard(
                                subject = sub,
                                accent = accent,
                                modifier = Modifier.width(148.dp),
                                onClick = { onOpenSubject(sub.id) },
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    "热门动画 · 探索海报墙",
                    color = AnimeColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        itemsIndexed(trending, key = { _, it -> "tr_${it.id}" }) { idx, sub ->
            AnimePosterCard(
                subject = sub,
                accent = accent,
                modifier = if (idx < cols) {
                    Modifier.onKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionUp) {
                            when {
                                hasHistory -> { jumpToSection(historyRowIdx, historyFirstFocus); true }
                                hasToday -> { jumpToSection(todayRowIdx, todayFirstFocus); true }
                                else -> runCatching { topBarFocus.requestFocus(); true }.getOrDefault(false)
                            }
                        } else false
                    }
                } else Modifier,
                focusRequester = if (idx == 0) trendingFirstFocus else null,
                onClick = { onOpenSubject(sub.id) },
            )
        }

        if (trending.isNotEmpty()) {
            item(span = { GridItemSpan(cols) }, key = "load_more") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AnimePillChip(
                        text = if (loading) "正在加载更多…" else "加载更多番剧",
                        selected = false,
                        accent = accent,
                        onClick = onLoadMore,
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun AnimeCalendarPane(
    wide: Boolean,
    accent: Color,
    days: List<CalendarDay>,
    selectedDay: Int,
    firstContentFocus: FocusRequester,
    onSelectDay: (Int) -> Unit,
    onOpenSubject: (Int) -> Unit,
    onRefresh: () -> Unit,
) {
    val cols = if (wide) AnimeSettings.gridColumns else 3
    val currentDay = days.firstOrNull { it.weekday == selectedDay }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val labels = listOf(1 to "周一", 2 to "周二", 3 to "周三", 4 to "周四", 5 to "周五", 6 to "周六", 7 to "周日")
                items(labels, key = { it.first }) { (d, name) ->
                    val cnt = days.firstOrNull { it.weekday == d }?.items?.size ?: 0
                    val suffix = if (d == todayWeekday()) "$name（今天）" else name
                    AnimePillChip(
                        text = if (cnt > 0) "$suffix · $cnt" else suffix,
                        selected = selectedDay == d,
                        accent = accent,
                        focusRequester = if (selectedDay == d) firstContentFocus else null,
                        onClick = { onSelectDay(d) },
                    )
                }
            }
            AnimePillChip("刷新时间表", selected = false, accent = accent, onClick = onRefresh)
        }
        Spacer(Modifier.height(12.dp))
        val itemsList = currentDay?.items.orEmpty()
        if (itemsList.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("当日暂无新番更新记录", color = AnimeColors.TextSecondary, fontSize = 14.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(itemsList, key = { "day_${selectedDay}_${it.id}" }) { sub ->
                    AnimePosterCard(
                        subject = sub,
                        accent = accent,
                        onClick = { onOpenSubject(sub.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimeRankingPane(
    wide: Boolean,
    accent: Color,
    accentSoft: Color,
    sort: String,
    year: Int?,
    items: List<AnimeSubject>,
    loading: Boolean,
    error: String?,
    firstContentFocus: FocusRequester,
    onSort: (String) -> Unit,
    onYear: (Int?) -> Unit,
    onOpenSubject: (Int) -> Unit,
    onLoadMore: () -> Unit,
) {
    val cols = if (wide) AnimeSettings.gridColumns else 3
    val sorts = listOf("rank" to "综合排行", "trends" to "热度趋势", "collects" to "收藏最多", "date" to "开播日期")
    val years = listOf<Int?>(null, 2026, 2025, 2024, 2023, 2022, 2020, 2018)

    Column(Modifier.fillMaxSize()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sorts, key = { it.first }) { (key, label) ->
                AnimePillChip(
                    label,
                    selected = sort == key,
                    accent = accent,
                    focusRequester = if (sort == key) firstContentFocus else null,
                    onClick = { onSort(key) },
                )
            }
            item { Spacer(Modifier.width(10.dp)) }
            items(years, key = { it ?: 0 }) { y ->
                AnimePillChip(
                    text = y?.let { "${it}年" } ?: "全部年份",
                    selected = year == y,
                    accent = accent,
                    onClick = { onYear(y) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        when {
            loading && items.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在加载 Bangumi 排行榜…", color = AnimeColors.TextSecondary, fontSize = 15.sp)
                }
            }
            error != null && items.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(error, color = Palette.Warn, fontSize = 14.sp)
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(cols),
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(items, key = { idx, sub -> "rk_${idx}_${sub.id}" }) { idx, sub ->
                        val badge = when {
                            sub.rank > 0 -> "#${sub.rank}"
                            else -> "#${idx + 1}"
                        }
                        AnimePosterCard(
                            subject = sub,
                            accent = accent,
                            badgeText = badge,
                            onClick = { onOpenSubject(sub.id) },
                        )
                    }
                    if (items.isNotEmpty()) {
                        item(span = { GridItemSpan(cols) }, key = "rk_more") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                AnimePillChip(
                                    text = if (loading) "正在加载…" else "加载更多",
                                    selected = false,
                                    accent = accent,
                                    onClick = onLoadMore,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnimeMinePane(
    wide: Boolean,
    accent: Color,
    firstContentFocus: FocusRequester,
    onOpenSubject: (Int) -> Unit,
) {
    val context = LocalContext.current
    val follows = AnimeSettings.follows
    val history = AnimeSettings.history
    val cols = if (wide) AnimeSettings.gridColumns else 3

    LazyVerticalGrid(
        columns = GridCells.Fixed(cols),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(span = { GridItemSpan(cols) }, key = "mine_follow_hdr") {
            Text(
                "我的追番（${follows.size}）",
                color = AnimeColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        if (follows.isEmpty()) {
            item(span = { GridItemSpan(cols) }, key = "mine_follow_empty") {
                Text(
                    "还没有收藏番剧。打开任意番剧详情点击「追番」即可固定在这里。",
                    color = AnimeColors.TextMuted,
                    fontSize = 13.sp,
                )
            }
        } else {
            itemsIndexed(follows, key = { _, it -> "fl_${it.subjectId}" }) { idx, f ->
                val sub = AnimeSubject(
                    id = f.subjectId,
                    name = f.title,
                    nameCn = f.title,
                    cover = f.cover,
                    coverLarge = f.cover,
                    info = f.info,
                    score = f.score,
                    rank = 0,
                    totalRatings = 0,
                    ratingCounts = emptyList(),
                    metaTags = emptyList(),
                    eps = 0,
                )
                AnimePosterCard(
                    subject = sub,
                    accent = accent,
                    focusRequester = if (idx == 0) firstContentFocus else null,
                    onClick = { onOpenSubject(f.subjectId) },
                )
            }
        }

        item(span = { GridItemSpan(cols) }, key = "mine_hist_hdr") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "近期观看记录（${history.size}）",
                    color = AnimeColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (history.isNotEmpty()) {
                    AnimePillChip("清空记录", selected = false, accent = accent) {
                        AnimeSettings.clearHistory(context)
                    }
                }
            }
        }
        if (history.isEmpty()) {
            item(span = { GridItemSpan(cols) }, key = "mine_hist_empty") {
                Text("暂无看番历史", color = AnimeColors.TextMuted, fontSize = 13.sp)
            }
        } else {
            items(history, key = { "mh_${it.subjectId}" }) { h ->
                val sub = AnimeSubject(
                    id = h.subjectId,
                    name = h.title,
                    nameCn = h.title,
                    cover = h.cover,
                    coverLarge = h.cover,
                    info = "看到 ${h.episodeTitle}",
                    score = 0.0,
                    rank = 0,
                    totalRatings = 0,
                    ratingCounts = emptyList(),
                    metaTags = emptyList(),
                    eps = h.totalEpisodes,
                )
                AnimePosterCard(
                    subject = sub,
                    accent = accent,
                    badgeText = h.episodeTitle,
                    onClick = { onOpenSubject(h.subjectId) },
                )
            }
        }
    }
}

@Composable
private fun AnimeSearchPane(
    wide: Boolean,
    accent: Color,
    query: String,
    results: List<AnimeSubject>,
    searching: Boolean,
    onEditQuery: () -> Unit,
    onQuickTag: (String) -> Unit,
    onOpenSubject: (Int) -> Unit,
) {
    val cols = if (wide) AnimeSettings.gridColumns else 3
    val hotTags = listOf("进击的巨人", "葬送的芙莉莲", "鬼灭之刃", "攻壳机动队", "胆大党", "药屋少女", "京吹", "物语")
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = when {
                    searching -> "正在检索「$query」…"
                    query.isBlank() -> "输入番剧名称或点击热门词开始检索"
                    else -> "「$query」共 ${results.size} 部匹配番剧"
                },
                color = AnimeColors.TextSecondary,
                fontSize = 14.sp,
            )
            AnimePillChip(if (query.isBlank()) "输入关键词" else "更换关键词", selected = true, accent = accent, onClick = onEditQuery)
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(hotTags, key = { it }) { tag ->
                AnimePillChip(tag, selected = query == tag, accent = accent, onClick = { onQuickTag(tag) })
            }
        }
        Spacer(Modifier.height(12.dp))
        if (results.isEmpty() && !searching) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (query.isBlank()) "Bangumi + girigiri / 采集站同步检索" else "没有找到匹配「$query」的番剧",
                    color = AnimeColors.TextMuted,
                    fontSize = 14.sp,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(results, key = { "sr_${it.id}" }) { sub ->
                    AnimePosterCard(
                        subject = sub,
                        accent = accent,
                        onClick = { onOpenSubject(sub.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnimeDetailView(
    subjectId: Int,
    seedSubject: AnimeSubject? = null,
    accent: Color,
    accentSoft: Color,
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
    bottomInset: androidx.compose.ui.unit.Dp = 0.dp,
    firstFocus: FocusRequester = remember { FocusRequester() },
    onBack: () -> Unit,
    onOpenSubject: (Int) -> Unit,
    onSearchTag: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val firstLineFocus = remember { FocusRequester() }
    val firstEpisodeFocus = remember { FocusRequester() }
    val summaryFocus = remember { FocusRequester() }
    val firstTagFocus = remember { FocusRequester() }
    val firstBgmEpFocus = remember { FocusRequester() }
    val firstCharFocus = remember { FocusRequester() }
    val firstRelationFocus = remember { FocusRequester() }

    // 0ms 秒开详情页：有 seedSubject 时立刻渲染封面/标题/评分/标签，后台异步补全完整 Bangumi 资料与片源，告别黑屏等待
    var detail by remember(subjectId) {
        mutableStateOf(
            seedSubject?.let {
                AnimeDetail(
                    subject = it,
                    summary = "",
                    tags = it.metaTags.map { t -> t to 0 },
                    infobox = emptyList(),
                    episodes = emptyList(),
                    characters = emptyList(),
                    relations = emptyList(),
                )
            }
        )
    }
    var loading by remember(subjectId) { mutableStateOf(seedSubject == null) }
    var error by remember(subjectId) { mutableStateOf<String?>(null) }

    var playLines by remember(subjectId) { mutableStateOf<List<AnimeSourceEngine.AnimePlayLine>>(emptyList()) }
    var selectedLineIdx by remember(subjectId) { mutableIntStateOf(0) }
    var resolvingSource by remember(subjectId) { mutableStateOf(true) }
    var followed by remember(subjectId) { mutableStateOf(AnimeSettings.isFollowed(subjectId)) }

    LaunchedEffect(subjectId, detail != null) {
        if (detail != null) {
            runCatching { listState.scrollToItem(0, 0) }
            kotlinx.coroutines.delay(60)
            runCatching { firstFocus.requestFocus() }
            runCatching { listState.scrollToItem(0, 0) }
        }
    }

    LaunchedEffect(subjectId) {
        loading = detail == null
        error = null
        // 若已有 seedSubject，立即并行拉片源，不必干等 Bangumi 详情接口返回
        val earlySourceJob = seedSubject?.let { seed ->
            launch {
                resolvingSource = true
                playLines = emptyList()
                selectedLineIdx = 0
                val finalLines = AnimeSourceEngine.resolveLines(seed) { partial ->
                    if (partial.isNotEmpty()) {
                        playLines = partial
                        resolvingSource = false
                    }
                }
                if (finalLines.isNotEmpty() || playLines.isEmpty()) {
                    playLines = finalLines
                }
                resolvingSource = false
            }
        }
        val res = BangumiApi.detail(subjectId)
        res.onSuccess { d ->
            detail = d
            loading = false
            if (earlySourceJob == null) {
                resolvingSource = true
                playLines = emptyList()
                selectedLineIdx = 0
                val finalLines = AnimeSourceEngine.resolveLines(d.subject) { partial ->
                    if (partial.isNotEmpty()) {
                        playLines = partial
                        resolvingSource = false
                    }
                }
                if (finalLines.isNotEmpty() || playLines.isEmpty()) {
                    playLines = finalLines
                }
                resolvingSource = false
            }
        }.onFailure { err ->
            loading = false
            if (detail == null) {
                resolvingSource = false
                error = err.message ?: "番剧详情加载失败"
            }
        }
    }

    fun launchEpisode(epIndex: Int) {
        val d = detail ?: return
        val lines = playLines
        val line = lines.getOrNull(selectedLineIdx)
        if (line == null || line.episodes.isEmpty()) {
            Toast.makeText(context, "当前未找到可播放视频源，请尝试切换播放源或启用采集站兜底", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = epIndex.coerceIn(0, line.episodes.lastIndex)
        val ep = line.episodes[idx]
        AnimeSettings.recordHistory(
            context = context,
            subject = d.subject,
            episodeTitle = ep.name,
            episodeIndex = idx,
            totalEpisodes = line.episodes.size,
        )
        PlaybackHub.open(
            PlaybackHub.Request(
                title = d.subject.displayTitle,
                overview = d.summary,
                backdrop = d.subject.coverLarge ?: d.subject.cover,
                lines = lines.map { CmsApi.Line("${it.sourceName} · ${it.lineName}", it.episodes) },
                lineIndex = selectedLineIdx.coerceIn(0, lines.lastIndex),
                episodeIndex = idx,
                libraryId = "anime:${d.subject.id}",
                kind = MediaKind.VIDEO,
                headers = line.headers,
            )
        )
    }

    Box(Modifier.fillMaxSize().background(AnimeColors.Bg)) {
        val d = detail
        if (loading && d == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在获取 Bangumi 番剧资料与分集…", color = AnimeColors.TextSecondary, fontSize = 15.sp)
            }
            return
        }
        if (error != null && d == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error!!, color = Palette.Warn, fontSize = 15.sp)
                    Spacer(Modifier.height(12.dp))
                    AnimePillChip("返回", selected = true, accent = accent, onClick = onBack)
                }
            }
            return
        }
        if (d == null) return

        // 顶部虚化背景衬底
        val bgUrl = d.subject.coverLarge ?: d.subject.cover
        if (!bgUrl.isNullOrBlank()) {
            AsyncImage(
                model = bgUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().height(360.dp),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(362.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0x990A0F17), Color(0xCC0A0F17), AnimeColors.Bg)
                        )
                    ),
            )
        }

        // 预先计算各区块在 LazyColumn 中的索引与 FocusRequester，供遥控器 ↓ / ↑ 跨区顺滑滚动落焦
        val activeLineForIdx = playLines.getOrNull(selectedLineIdx)
        val hasPlayEpisodes = activeLineForIdx != null && activeLineForIdx.episodes.isNotEmpty()
        val hasSummary = d.summary.isNotBlank()
        val hasTags = d.tags.isNotEmpty()
        val hasBgmEps = d.episodes.isNotEmpty()
        val hasChars = d.characters.isNotEmpty()
        val hasRelations = d.relations.isNotEmpty()

        val sectionChain = buildList<Pair<Int, FocusRequester>> {
            var cursor = 1 // index 0 = hero
            if (hasPlayEpisodes) add(cursor++ to firstEpisodeFocus)
            if (hasSummary) add(cursor++ to summaryFocus)
            if (hasTags) add(cursor++ to firstTagFocus)
            if (hasBgmEps) add(cursor++ to firstBgmEpFocus)
            if (hasChars) add(cursor++ to firstCharFocus)
            if (hasRelations) add(cursor++ to firstRelationFocus)
        }

        fun jumpToSection(targetRequester: FocusRequester) {
            val pair = sectionChain.firstOrNull { it.second === targetRequester }
            scope.launch {
                if (pair != null) {
                    runCatching { listState.animateScrollToItem(pair.first) }
                    kotlinx.coroutines.delay(55)
                }
                runCatching { targetRequester.requestFocus() }
            }
        }

        fun jumpNextAfter(currentRequester: FocusRequester?): Boolean {
            val next = if (currentRequester == null) {
                sectionChain.firstOrNull()
            } else {
                val pos = sectionChain.indexOfFirst { it.second === currentRequester }
                if (pos >= 0 && pos + 1 < sectionChain.size) sectionChain[pos + 1] else null
            } ?: return false
            scope.launch {
                runCatching { listState.animateScrollToItem(next.first) }
                kotlinx.coroutines.delay(55)
                runCatching { next.second.requestFocus() }
            }
            return true
        }

        fun jumpPrevBefore(currentRequester: FocusRequester): Boolean {
            val pos = sectionChain.indexOfFirst { it.second === currentRequester }
            if (pos <= 0) {
                scope.launch {
                    runCatching { listState.animateScrollToItem(0) }
                    kotlinx.coroutines.delay(55)
                    val target = if (playLines.isNotEmpty()) firstLineFocus else firstFocus
                    runCatching { target.requestFocus() }
                }
                return true
            }
            val prev = sectionChain[pos - 1]
            scope.launch {
                runCatching { listState.animateScrollToItem(prev.first) }
                kotlinx.coroutines.delay(55)
                runCatching { prev.second.requestFocus() }
            }
            return true
        }

        val safeTopPad = if (!TopNavPrefs.navPos.atBottom) {
            maxOf(86.dp, 22.dp + topInset)
        } else {
            24.dp
        }
        @OptIn(ExperimentalFoundationApi::class)
        val detailNoJumpSpec = remember {
            object : BringIntoViewSpec {
                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                    val end = offset + size
                    return when {
                        offset >= 0f && end <= containerSize -> 0f
                        offset < 0f && end <= containerSize -> offset
                        size > containerSize -> offset
                        else -> end - containerSize
                    }
                }
            }
        }
        @OptIn(ExperimentalFoundationApi::class)
        CompositionLocalProvider(LocalBringIntoViewSpec provides detailNoJumpSpec) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 48.dp,
                end = 48.dp,
                top = safeTopPad,
                bottom = 22.dp + bottomInset,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "hero") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    // 左侧竖版封面
                    Box(
                        modifier = Modifier
                            .width(172.dp)
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(AnimeColors.Card)
                            .border(1.dp, AnimeColors.CapsuleBorder, RoundedCornerShape(12.dp)),
                    ) {
                        if (!bgUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = bgUrl,
                                contentDescription = d.subject.displayTitle,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    // 中间信息 + 操作栏
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            d.subject.displayTitle,
                            color = AnimeColors.TextPrimary,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (d.subject.name.isNotBlank() && d.subject.name != d.subject.displayTitle) {
                            Spacer(Modifier.height(2.dp))
                            Text(d.subject.name, color = AnimeColors.TextSecondary, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            buildString {
                                if (d.subject.score > 0) append("★ %.2f  ".format(d.subject.score))
                                if (d.subject.rank > 0) append("· Bangumi #${d.subject.rank}  ")
                                if (d.subject.totalRatings > 0) append("· ${d.subject.totalRatings} 人评分")
                            }.ifBlank { d.subject.info },
                            color = accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (d.subject.info.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(d.subject.info, color = AnimeColors.TextSecondary, fontSize = 12.sp)
                        }

                        Spacer(Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                                    if (playLines.isNotEmpty()) {
                                        runCatching { firstLineFocus.requestFocus(); true }.getOrDefault(false)
                                    } else {
                                        jumpNextAfter(null)
                                    }
                                } else false
                            },
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val activeLine = playLines.getOrNull(selectedLineIdx)
                            // Izuko TV 风格实心白底「▶ 开始观看」主按钮，聚焦时锚定列表顶部绝不上浮重叠顶栏
                            FocusableTile(
                                corner = 22.dp,
                                focusedScale = 1.05f,
                                baseColor = Color.White,
                                focusedColor = Color.White,
                                borderColor = Color.Transparent,
                                focusedBorderColor = accent,
                                focusRequester = firstFocus,
                                onFocused = { focused ->
                                    if (focused && (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0)) {
                                        scope.launch { runCatching { listState.animateScrollToItem(0, 0) } }
                                    }
                                },
                                onClick = { launchEpisode(0) },
                            ) {
                                Text(
                                    text = when {
                                        resolvingSource -> "解析播放源…"
                                        activeLine != null -> "▶\uFE0E 开始观看（${activeLine.episodes.size} 集）"
                                        else -> "暂无播放源"
                                    },
                                    color = Color(0xFF0A0F17),
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                                )
                            }
                            AnimePillChip(
                                text = if (followed) "★ 已追番" else "☆ 追番",
                                selected = followed,
                                accent = accent,
                                onClick = { followed = AnimeSettings.toggleFollow(context, d.subject) },
                            )
                            AnimePillChip(
                                text = "刷新片源",
                                selected = false,
                                accent = accent,
                                onClick = {
                                    scope.launch {
                                        resolvingSource = true
                                        playLines = emptyList()
                                        selectedLineIdx = 0
                                        val finalLines = AnimeSourceEngine.resolveLines(d.subject) { partial ->
                                            if (partial.isNotEmpty()) {
                                                playLines = partial
                                                resolvingSource = false
                                            }
                                        }
                                        if (finalLines.isNotEmpty() || playLines.isEmpty()) {
                                            playLines = finalLines
                                        }
                                        resolvingSource = false
                                    }
                                },
                            )
                            AnimePillChip("‹ 返回", selected = false, accent = accent, onClick = onBack)
                        }

                        if (playLines.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            LazyRow(
                                modifier = Modifier.onKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown) {
                                        when (ev.key) {
                                            Key.DirectionDown -> jumpNextAfter(null)
                                            Key.DirectionUp -> runCatching { firstFocus.requestFocus(); true }.getOrDefault(false)
                                            else -> false
                                        }
                                    } else false
                                },
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                itemsIndexed(playLines) { idx, line ->
                                    AnimePillChip(
                                        text = "${line.sourceName} · ${line.lineName} (${line.episodes.size})",
                                        selected = idx == selectedLineIdx,
                                        accent = accent,
                                        focusRequester = if (idx == 0) firstLineFocus else null,
                                        onClick = { selectedLineIdx = idx },
                                    )
                                }
                            }
                        }
                    }

                    // 右侧 1-10 分评分分布直方图（AnimeFlow 标志性控件）
                    if (d.subject.ratingCounts.size == 10) {
                        RatingHistogramCard(
                            counts = d.subject.ratingCounts,
                            accent = accent,
                            modifier = Modifier.width(196.dp),
                        )
                    }
                }
            }

            // 可播分集选集条
            val activeLine = playLines.getOrNull(selectedLineIdx)
            if (activeLine != null && activeLine.episodes.isNotEmpty()) {
                item(key = "play_episodes") {
                    Column {
                        Text(
                            "在线播放选集（${activeLine.sourceName} · ${activeLine.lineName}）",
                            color = AnimeColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val epList = activeLine.episodes
                        val pageSize = 20
                        val totalGroups = ((epList.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        var epGroup by remember(activeLine, epList.size) { mutableIntStateOf(0) }
                        val safeGroup = epGroup.coerceIn(0, totalGroups - 1)
                        val startIdx = safeGroup * pageSize
                        val endIdx = minOf(startIdx + pageSize, epList.size)
                        if (totalGroups > 1) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AnimePillChip(
                                    text = "‹ 上一组",
                                    selected = false,
                                    accent = accent,
                                    onClick = { if (safeGroup > 0) epGroup = safeGroup - 1 },
                                )
                                Text(
                                    text = "第 ${startIdx + 1}–$endIdx 集（共 ${epList.size} 集）",
                                    color = AnimeColors.TextSecondary,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                AnimePillChip(
                                    text = "下一组 ›",
                                    selected = false,
                                    accent = accent,
                                    onClick = { if (safeGroup < totalGroups - 1) epGroup = safeGroup + 1 },
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (idx in startIdx until endIdx) {
                                val ep = epList[idx]
                                AnimePillChip(
                                    text = ep.name,
                                    selected = false,
                                    accent = accent,
                                    focusRequester = if (idx == startIdx) firstEpisodeFocus else null,
                                    onClick = { launchEpisode(idx) },
                                )
                            }
                        }
                    }
                }
            }

            if (d.summary.isNotBlank()) {
                item(key = "summary") {
                    var summaryExpanded by remember(d.subject.id) { mutableStateOf(false) }
                    FocusableTile(
                        onClick = { summaryExpanded = !summaryExpanded },
                        corner = 10.dp,
                        baseColor = Color(0x22FFFFFF),
                        focusedColor = Color(0x38FFFFFF),
                        borderColor = Color(0x22FFFFFF),
                        focusedBorderColor = accent,
                        focusedScale = 1.01f,
                        focusRequester = summaryFocus,
                        modifier = Modifier
                            .fillMaxWidth()
                            .onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown) {
                                    when (ev.key) {
                                        Key.DirectionDown -> jumpNextAfter(summaryFocus)
                                        Key.DirectionUp -> jumpPrevBefore(summaryFocus)
                                        else -> false
                                    }
                                } else false
                            },
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("简介", color = AnimeColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (summaryExpanded) "收起" else "按确认展开/继续向下",
                                    color = AnimeColors.TextMuted,
                                    fontSize = 11.sp,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                d.summary,
                                color = AnimeColors.TextSecondary,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                maxLines = if (summaryExpanded) Int.MAX_VALUE else 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (d.tags.isNotEmpty()) {
                item(key = "tags") {
                    Column {
                        Text("标签", color = AnimeColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            d.tags.forEachIndexed { idx, (tagName, count) ->
                                AnimePillChip(
                                    text = if (count > 0) "$tagName ($count)" else tagName,
                                    selected = false,
                                    accent = accent,
                                    focusRequester = if (idx == 0) firstTagFocus else null,
                                    onClick = { onSearchTag(tagName) },
                                )
                            }
                        }
                    }
                }
            }

            if (d.episodes.isNotEmpty()) {
                item(key = "bgm_eps") {
                    Column {
                        Text(
                            "Bangumi 话数资料（${d.episodes.size} 话）",
                            color = AnimeColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(8.dp))
                        LazyRow(
                            modifier = Modifier.onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown) {
                                    when (ev.key) {
                                        Key.DirectionDown -> jumpNextAfter(firstBgmEpFocus)
                                        Key.DirectionUp -> jumpPrevBefore(firstBgmEpFocus)
                                        else -> false
                                    }
                                } else false
                            },
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(d.episodes) { idx, ep ->
                                FocusableTile(
                                    modifier = Modifier.width(190.dp),
                                    corner = 10.dp,
                                    focusedScale = 1.03f,
                                    baseColor = AnimeColors.Card,
                                    focusedColor = AnimeColors.Elevated,
                                    borderColor = AnimeColors.CapsuleBorder,
                                    focusedBorderColor = accent,
                                    focusRequester = if (idx == 0) firstBgmEpFocus else null,
                                    onClick = { launchEpisode(idx) },
                                ) {
                                    Column(Modifier.padding(10.dp)) {
                                        Text(
                                            ep.codeLabel,
                                            color = accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            ep.displayTitle,
                                            color = AnimeColors.TextPrimary,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val meta = listOf(ep.duration, ep.airdate).filter { it.isNotBlank() }.joinToString(" · ")
                                        if (meta.isNotBlank()) {
                                            Spacer(Modifier.height(2.dp))
                                            Text(meta, color = AnimeColors.TextMuted, fontSize = 11.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (d.characters.isNotEmpty()) {
                item(key = "chars") {
                    Column {
                        Text("角色介绍", color = AnimeColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        LazyRow(
                            modifier = Modifier.onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown) {
                                    when (ev.key) {
                                        Key.DirectionDown -> jumpNextAfter(firstCharFocus)
                                        Key.DirectionUp -> jumpPrevBefore(firstCharFocus)
                                        else -> false
                                    }
                                } else false
                            },
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            itemsIndexed(d.characters, key = { _, ch -> ch.id }) { idx, ch ->
                                FocusableTile(
                                    modifier = Modifier.width(92.dp),
                                    corner = 12.dp,
                                    focusedScale = 1.04f,
                                    baseColor = Color.Transparent,
                                    focusedColor = AnimeColors.Elevated,
                                    borderColor = Color.Transparent,
                                    focusedBorderColor = accent,
                                    focusRequester = if (idx == 0) firstCharFocus else null,
                                    onClick = { onSearchTag(ch.displayName) },
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(64.dp)
                                                .clip(CircleShape)
                                                .background(AnimeColors.Card),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            if (!ch.avatar.isNullOrBlank()) {
                                                AsyncImage(
                                                    model = ch.avatar,
                                                    contentDescription = ch.displayName,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize(),
                                                )
                                            } else {
                                                Text(
                                                    ch.displayName.take(1),
                                                    color = AnimeColors.TextMuted,
                                                    fontSize = 18.sp,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            ch.displayName,
                                            color = AnimeColors.TextPrimary,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            ch.roleName,
                                            color = AnimeColors.TextMuted,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (d.relations.isNotEmpty()) {
                item(key = "relations") {
                    Column {
                        Text("关联条目", color = AnimeColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        LazyRow(
                            modifier = Modifier.onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionUp) {
                                    jumpPrevBefore(firstRelationFocus)
                                } else false
                            },
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            itemsIndexed(d.relations, key = { _, rel -> "rel_${rel.id}" }) { idx, rel ->
                                AnimePosterCard(
                                    subject = rel,
                                    accent = accent,
                                    modifier = Modifier.width(132.dp),
                                    focusRequester = if (idx == 0) firstRelationFocus else null,
                                    onClick = { onOpenSubject(rel.id) },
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

@Composable
private fun RatingHistogramCard(
    counts: List<Int>,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val maxCount = (counts.maxOrNull() ?: 1).coerceAtLeast(1)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(AnimeColors.Card)
            .border(1.dp, AnimeColors.CapsuleBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
    ) {
        Text("Bangumi 评分分布", color = AnimeColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().height(72.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            counts.forEachIndexed { idx, cnt ->
                val frac = (cnt.toFloat() / maxCount.toFloat()).coerceIn(0.06f, 1f)
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillMaxHeight(frac)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(if (idx >= 7) accent else accent.copy(alpha = 0.52f)),
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text("${idx + 1}", color = AnimeColors.TextMuted, fontSize = 9.sp)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnimeSettingsPane(
    accent: Color,
    accentSoft: Color,
    firstContentFocus: FocusRequester,
    onEditMirror: () -> Unit,
    onRefreshMirrors: () -> Unit,
    onImportCustomPlugin: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("应用与外观（AnimeFlow 主题）", color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Accent.entries.forEachIndexed { idx, preset ->
                val active = AnimeSettings.accent == preset
                val swatchColor = Color(preset.argb)
                FocusableTile(
                    corner = 10.dp,
                    focusedScale = 1.03f,
                    baseColor = if (active) swatchColor.copy(alpha = 0.22f) else AnimeColors.Card,
                    focusedColor = AnimeColors.Elevated,
                    borderColor = if (active) swatchColor else AnimeColors.CapsuleBorder,
                    focusedBorderColor = Color.White,
                    focusRequester = if (idx == 0) firstContentFocus else null,
                    onClick = { AnimeSettings.setAccent(context, preset) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(swatchColor),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            preset.label,
                            color = if (active) swatchColor else AnimeColors.TextPrimary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }

        val proxyDetected = remember(BangumiApi.activeRouteLabel) {
            com.aiotvlauncher.data.net.NetProxy.hasDeviceProxyOrVpn()
        }
        AnimeSettingRow(
            title = "番剧数据源模式",
            value = AnimeSettings.dataSourceMode.label,
            hint = "当前通道：${BangumiApi.activeRouteLabel} · 本机代理/VPN：${if (proxyDetected) "已检测到（优先连官方 Bangumi）" else "未检测到（优先试镜像，失败保底 B站番剧）"}",
            accent = accent,
            onClick = { AnimeSettings.setDataSourceMode(context, AnimeSettings.dataSourceMode.next()) },
        )
        AnimeSettingRow(
            title = "自定义 Bangumi 镜像",
            value = AnimeSettings.bangumiMirrorUrl.ifBlank { "默认（fxbgm.tv + izuko-tv 清单）" },
            hint = "支持填根域名（如 fxbgm.tv）或完整反代地址；镜像封面自动改写至 lain.<域名> 免代理加载",
            accent = accent,
            onClick = onEditMirror,
        )
        AnimeSettingRow(
            title = "同步社区镜像清单（izuko-tv）",
            value = "共 ${com.aiotvlauncher.data.anime.BangumiMirrorRepo.communityRoots.size + 1} 个镜像 · 点此刷新",
            hint = "每日自动同步 GrahamZen/izuko-tv/bangumi-mirrors.json（内置 fxbgm.tv + ${com.aiotvlauncher.data.anime.BangumiMirrorRepo.communityRoots.joinToString("、")}）",
            accent = accent,
            onClick = onRefreshMirrors,
        )
        AnimeSettingRow(
            title = "默认启动子页",
            value = AnimeSettings.startupSection.label,
            hint = "进入「动漫」Tab 时默认打开推荐 / 时间表 / 排行",
            accent = accent,
            onClick = { AnimeSettings.setStartupSection(context, AnimeSettings.startupSection.next()) },
        )
        AnimeSettingRow(
            title = "每行海报列数",
            value = "${AnimeSettings.gridColumns} 列",
            hint = "在 4 / 5 / 6 列之间切换（TV 推荐 5 列）",
            accent = accent,
            onClick = {
                val next = when (AnimeSettings.gridColumns) {
                    4 -> 5
                    5 -> 6
                    else -> 4
                }
                AnimeSettings.setGridColumns(context, next)
            },
        )

        Spacer(Modifier.height(6.dp))
        Text("播放与进度", color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        AnimeSettingRow(
            title = "自动连播下一话",
            value = if (AnimeSettings.autoPlayNext) "开启" else "关闭",
            hint = "一集播完后自动进入同线路下一集",
            accent = accent,
            onClick = { AnimeSettings.setAutoPlayNext(context, !AnimeSettings.autoPlayNext) },
        )
        AnimeSettingRow(
            title = "跳过片头 / 片尾参考时长",
            value = if (AnimeSettings.skipIntroSec == 0) "关闭" else "${AnimeSettings.skipIntroSec} 秒",
            hint = "AnimeFlow 默认标准番剧 OP 时长 85 秒",
            accent = accent,
            onClick = {
                val opts = listOf(0, 60, 85, 90, 105)
                val next = opts[(opts.indexOf(AnimeSettings.skipIntroSec).coerceAtLeast(0) + 1) % opts.size]
                AnimeSettings.setSkipIntroSec(context, next)
            },
        )
        AnimeSettingRow(
            title = "保存追番观看记录",
            value = if (AnimeSettings.saveProgress) "开启" else "关闭",
            hint = "控制是否在推荐页展示「继续观看」横卡",
            accent = accent,
            onClick = { AnimeSettings.setSaveProgress(context, !AnimeSettings.saveProgress) },
        )
        AnimeSettingRow(
            title = "默认开启弹幕",
            value = if (AnimeSettings.danmakuEnabled) "开启" else "关闭",
            hint = "播放支持弹幕的视频源时默认开启弹幕层",
            accent = accent,
            onClick = { AnimeSettings.setDanmakuEnabled(context, !AnimeSettings.danmakuEnabled) },
        )

        Spacer(Modifier.height(6.dp))
        Text("数据源与插件（openAnimeFlow 兼容）", color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        AnimeSettingRow(
            title = "内置 girigiri愛動漫直连源",
            value = if (AnimeSettings.useGirigiri) "启用" else "停用",
            hint = "AnimeFlow 内置 API v2 源，直接返回 m3u8 直链免嗅探",
            accent = accent,
            onClick = { AnimeSettings.setUseGirigiri(context, !AnimeSettings.useGirigiri) },
        )
        AnimeSettingRow(
            title = "TVBox / 采集站兜底搜源",
            value = if (AnimeSettings.useCmsFallback) "启用" else "停用",
            hint = "girigiri 未命中时联动 NextTV 影视采集源补充播放线路",
            accent = accent,
            onClick = { AnimeSettings.setUseCmsFallback(context, !AnimeSettings.useCmsFallback) },
        )
        AnimeSettingRow(
            title = "插件仓库同步镜像",
            value = AnimeSettings.pluginMirror.label,
            hint = "对应 AnimeFlow 插件仓库国内加速代理",
            accent = accent,
            onClick = { AnimeSettings.setPluginMirror(context, AnimeSettings.pluginMirror.next()) },
        )
        AnimeSettingRow(
            title = "自定义 AnimeFlow v2 插件 JSON",
            value = if (AnimeSettings.customPluginJson.isBlank()) "未配置 · 点击导入" else "已配置（点击编辑）",
            hint = "支持粘贴遵循 AnimeFlow API v2 规范的站源配置",
            accent = accent,
            onClick = onImportCustomPlugin,
        )
    }
}

@Composable
private fun AnimeSettingRow(
    title: String,
    value: String,
    hint: String,
    accent: Color,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.01f,
        baseColor = AnimeColors.Card,
        focusedColor = AnimeColors.Elevated,
        borderColor = AnimeColors.CapsuleBorder,
        focusedBorderColor = accent,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = AnimeColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                Text(hint, color = AnimeColors.TextMuted, fontSize = 11.sp)
            }
            Spacer(Modifier.width(16.dp))
            Text(value, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun AnimePillChip(
    text: String,
    selected: Boolean,
    accent: Color,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 18.dp,
        focusedScale = 1.03f,
        baseColor = if (selected) accent.copy(alpha = 0.22f) else AnimeColors.Card,
        focusedColor = AnimeColors.Elevated,
        borderColor = if (selected) accent else AnimeColors.CapsuleBorder,
        focusedBorderColor = Color.White,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Text(
            text = text,
            color = if (selected) accent else AnimeColors.TextPrimary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun AnimePosterCard(
    subject: AnimeSubject,
    accent: Color,
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier.fillMaxWidth(),
        corner = 14.dp,
        focusedScale = 1.03f,
        baseColor = AnimeColors.Card,
        focusedColor = AnimeColors.Elevated,
        borderColor = AnimeColors.CapsuleBorder,
        focusedBorderColor = accent,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.7f),
        ) {
            val cover = subject.cover ?: subject.coverLarge
            if (!cover.isNullOrBlank()) {
                AsyncImage(
                    model = cover,
                    contentDescription = subject.displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    Modifier.fillMaxSize().background(AnimeColors.Elevated),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        subject.displayTitle.take(1),
                        color = AnimeColors.TextMuted,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1f to Color(0xE6080D14),
                        )
                    ),
            )

            val topBadge = badgeText ?: subject.score.takeIf { it > 0.0 }?.let { "★ %.1f".format(it) }
            if (topBadge != null) {
                Text(
                    text = topBadge,
                    color = accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xB3080D14))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    text = subject.displayTitle,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subject.metaTags.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subject.metaTags.take(3).joinToString(" · "),
                        color = Color(0xCCCFDCE8),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
