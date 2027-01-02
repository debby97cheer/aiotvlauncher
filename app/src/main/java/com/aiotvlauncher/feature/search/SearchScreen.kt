package com.aiotvlauncher.feature.search

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.acfun.AcFunApi
import com.aiotvlauncher.data.acfun.AcFunVideo
import com.aiotvlauncher.data.acfun.acCount
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.drama.DramaHub
import com.aiotvlauncher.data.drama.DramaSummary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.reader.ReaderSearch
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.CmsSearch
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.PinyinEngine
import com.aiotvlauncher.ui.components.PosterCard
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 「扩展源」这一块的第一波等待上限。
 *
 * 块里有 90+ 个源（采集站 + jar + 扩展 + Zangetsu），8 路并发、每源 7 秒，
 * 全等完最坏是 90/8×7 ≈ 80 秒；搜索页没有理由为用户从没见过的那几个慢源等这么久。
 * 6 秒先铺一批，剩下的源跑完由 onPartial 增量追加。
 */
private const val PROVIDER_FIRST_WAVE_MS = 6_000L

/** 书源第一波：书源更慢（Legado 规则要跑多次请求），但也不能让「书籍/漫画」拖住整页。 */
private const val BOOKS_FIRST_WAVE_MS = 7_000L

/** 单个短剧站源的硬超时：红果 SDK 内部重试 + 黄果线路探测以前最坏都是 60 秒。 */
private const val DRAMA_SOURCE_TIMEOUT_MS = 10_000L

/**
 * 整页「搜索中…」的最长停留时间。
 *
 * 这是兜底而不是主路径：每一路都有自己的预算（采集站 7s、扩展 6s、短剧 10s、
 * 书源 7s），正常 10 秒内全部返回。留 15 秒是为了兜住三方扩展/书源里
 * 那些我们控制不到的阻塞 HTTP——到点先把界面交还给用户，晚到的结果仍会追加。
 */
private const val SEARCH_UI_BUDGET_MS = 15_000L

/** 同一关键词的重复提交闸门：window 内的第二次提交直接忽略（遥控器连点、手抖）。 */
private class SubmitGate {
    private var key: String? = null
    private var at: Long = 0L

    fun allow(key: String, now: Long, windowMs: Long): Boolean {
        val last = this.key
        if (last == key && now - at in 0..windowMs) return false
        this.key = key
        this.at = now
        return true
    }
}

/**
 * 系统级搜索：一次输入，**六类内容并行查**。
 *
 * - 影片：TMDB 给海报/评分（点进详情页），采集站给能直接播的条目；
 * - 短剧：当前短剧源（红果/自定义/苹果CMS）的站内搜索；
 * - 小说 / 漫画：所有支持搜索的书源（[ReaderSearch]）；
 * - 音乐：当前音乐源（洛雪 API / 网易云直连）的搜歌。
 * - B站：B 站公开 Web API 的搜视频（可在「B站设置」里关掉这一路）。
 *
 * 全部并发、谁先回来谁先上图；结果按分区平铺在同一个网格里，
 * 顶部一排"分区胶囊"可以直接跳到对应分区——30 首歌排在 20 部影片后面时，
 * 让用户一路按方向键翻过去是不现实的。
 */
@Composable
fun SearchScreen(
    modifier: Modifier = Modifier,
    onOpenItem: (CmsApi.Item) -> Unit,
    onOpenBook: (sourceKey: String, entry: ProviderEntry) -> Unit = { _, _ -> },
    /** 扩展源结果：带着关键词切到影视 Tab，进那个源自己的搜索结果页。 */
    onOpenProvider: (providerKey: String, query: String) -> Unit = { _, _ -> },
    /** 点中扩展源的**某一条**结果：直开这一条，而不是进源里重搜。 */
    onOpenProviderEntry: (providerKey: String, entry: com.aiotvlauncher.data.providers.ProviderEntry) -> Unit = { _, _ -> },
    /** 短剧结果：带剧 id 切到短剧 Tab 直开详情。 */
    onOpenDrama: (String) -> Unit = {},
    /** 音乐结果：默认直接起播；外壳会覆盖成"切到音乐 Tab + 打开全屏播放页"。 */
    onOpenMusic: (List<MusicTrack>, Int) -> Unit = { list, i -> MusicPlayer.play(list, i) },
    /** B 站结果：切到 B 站 Tab 直开稿件详情。 */
    onOpenBili: (BiliVideo) -> Unit = {},
    onOpenAcfun: (AcFunVideo) -> Unit = {},
    /** 搜索页内按返回：回到进入搜索前的 Tab。 */
    onClose: () -> Unit = {},
    /** 外部入口（如资源库番号）带入的初始搜索词：非空时打开搜索页立刻执行搜索。 */
    initialQuery: String? = null,
    onInitialQueryConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var keyword by remember { mutableStateOf("") }
    var inputOpen by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(SearchHistory.load(context)) }
    var movies by remember { mutableStateOf<List<CmsApi.Item>>(emptyList()) }
    var hits by remember { mutableStateOf<List<CmsSearch.Hit>>(emptyList()) }
    /** 书籍搜索结果（来自所有支持搜索的书源）。 */
    var books by remember { mutableStateOf<List<ReaderSearch.Hit>>(emptyList()) }
    /** 本地书架里的小说/漫画：内置小说源没有站内搜索，这一路保证「小说」不是永远空的。 */
    var localBooks by remember { mutableStateOf<List<ReaderSearch.Hit>>(emptyList()) }
    var bookSources by remember { mutableIntStateOf(0) }
    var bookHint by remember { mutableStateOf<String?>(null) }
    /** 扩展源（CloudStream/Aniyomi/Stremio/spider/JS）的搜索结果。 */
    var providerHits by remember { mutableStateOf<List<com.aiotvlauncher.data.providers.ProviderSearch.Hit>>(emptyList()) }
    var providerHint by remember { mutableStateOf<String?>(null) }
    /** 短剧搜索结果。 */
    var dramas by remember { mutableStateOf<List<DramaSummary>>(emptyList()) }
    var dramaHint by remember { mutableStateOf<String?>(null) }
    /** 音乐搜索结果。 */
    var musicTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var musicHint by remember { mutableStateOf<String?>(null) }
    /** B 站视频结果。 */
    var biliVideos by remember { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var biliHint by remember { mutableStateOf<String?>(null) }
    var acfunVideos by remember { mutableStateOf<List<AcFunVideo>>(emptyList()) }
    var acfunHint by remember { mutableStateOf<String?>(null) }

    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 未输入搜索词时的「近期国内热门影视剧集」推荐海报（复用豆瓣热榜/TMDB 热门，10 分钟内存缓存）
    var hotRecs by remember { mutableStateOf<List<CmsApi.Item>>(SearchHotCache.items) }
    var hotLoading by remember { mutableStateOf(hotRecs.isEmpty()) }
    LaunchedEffect(Unit) {
        if (hotRecs.isNotEmpty() && !SearchHotCache.isExpired()) {
            hotLoading = false
            return@LaunchedEffect
        }
        hotLoading = true
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val douban = runCatching {
                val tv = com.aiotvlauncher.data.tmdb.Douban.chart(tag = "国产剧", tv = true, limit = 14)
                val mv = com.aiotvlauncher.data.tmdb.Douban.chart(tag = "热门", tv = false, limit = 14)
                (tv + mv).distinctBy { it.name }.filter { !it.pic.isNullOrBlank() }
            }.getOrDefault(emptyList())
            if (douban.isNotEmpty()) douban
            else runCatching {
                Tmdb.loadDailyPicks(limit = 21).filter { !it.pic.isNullOrBlank() }
            }.getOrDefault(emptyList())
        }
        if (loaded.isNotEmpty()) {
            SearchHotCache.put(loaded)
            hotRecs = loaded
        }
        hotLoading = false
    }

    // 首字母缩写：输入 lldq → 联想 流浪地球，并用联想词去 TMDB 搜一遍
    var abbrQuery by remember { mutableStateOf<String?>(null) }
    var abbrWord by remember { mutableStateOf<String?>(null) }
    var abbrSuggest by remember { mutableStateOf<List<String>>(emptyList()) }
    var abbrMatches by remember { mutableStateOf<List<CmsApi.Item>>(emptyList()) }

    val barFocus = remember { FocusRequester() }
    val gridState = rememberLazyGridState()

    /**
     * 历史搜索面板是否展开。
     *
     * 之前的实现只在「还没搜过」时把历史胶囊铺出来（`!searched`），
     * 一旦搜过一次，历史就再也够不到了——用户想重搜上周那个词，得自己重新打字。
     * 现在搜索框右边常驻一个「历史」按钮，任何时候都能把历史词条拉出来点。
     */
    var historyOpen by remember { mutableStateOf(false) }

    /**
     * 已收藏条目的 key 集合（形如 `cms:123`）。
     *
     * 直接订阅书架表而不是在内存里各存一份：详情页、搜索页、我的页任何一处
     * 收藏/取消收藏，这里都会跟着变，星标不会出现「已经取消但还亮着」的错觉。
     */
    var favKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

    /**
     * 顶部（标题 + 搜索框 + 历史/跳转胶囊）是否已收起。
     *
     * 收起不是「隐藏按钮」而是整块不占布局高度：海报墙往下翻的时候
     * 多出来的这一屏高度全部还给海报，1080p 上大约多出 150dp ≈ 一行。
     */
    var headerCollapsed by remember { mutableStateOf(false) }

    // 搜索页关闭后会被移出 Composition，但结果快照留在 [SearchSession]：
    // 从某个结果详情按返回再进来时，关键词、七路结果和滚动位置都还在，不重新发请求。
    fun applySnapshot(s: SearchSession.Snapshot) {
        keyword = s.keyword
        movies = s.movies
        hits = s.hits
        abbrMatches = s.abbrMatches
        abbrQuery = s.abbrQuery
        abbrWord = s.abbrWord
        abbrSuggest = s.abbrSuggest
        books = s.books
        localBooks = s.localBooks
        bookSources = s.bookSources
        bookHint = s.bookHint
        dramas = s.dramas
        dramaHint = s.dramaHint
        providerHits = s.providerHits
        providerHint = s.providerHint
        musicTracks = s.musicTracks
        musicHint = s.musicHint
        biliVideos = s.biliVideos
        biliHint = s.biliHint
        acfunVideos = s.acfunVideos
        acfunHint = s.acfunHint
        searched = true
        error = null
    }

    LaunchedEffect(Unit) {
        if (initialQuery.isNullOrBlank()) {
            SearchSession.snapshot?.let { s ->
                applySnapshot(s)
                gridState.scrollToItem(SearchSession.scrollIndex, SearchSession.scrollOffset)
            }
        }
    }

    // 记住滚到哪了；跳分区胶囊也会走到这里
    LaunchedEffect(Unit) {
        snapshotFlow {
            gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
        }.collect { (i, off) ->
            SearchSession.scrollIndex = i
            SearchSession.scrollOffset = off
        }
    }

    /**
     * 海报墙往下滚 → 收起顶部；回滚到顶部 → 恢复。
     *
     * 三个坑，缺一不可：
     * 1. 阈值要迟滞：收起后列表可用高度变大，同一批海报会重排，共用阈值会在临界点抖动。
     * 2. 只认「正在滚动」：搜索结果分批到达，新分区插在队列前面会把可见项的
     *    index 顶大，那只是列表在长个子，不是用户在往下翻 —— 5.8.3 第一版就是
     *    因此「一搜完顶部就没了」，用户连重新输入的框都找不到。
     * 3. 回顶判定同样要等滚动停下来，避免 fling 途中来回切。
     */
    LaunchedEffect(Unit) {
        snapshotFlow {
            Triple(
                gridState.isScrollInProgress,
                gridState.firstVisibleItemIndex,
                gridState.firstVisibleItemScrollOffset,
            )
        }.collect { (scrolling, index, offset) ->
            if (scrolling) {
                if (!headerCollapsed && (index > 0 || offset > 96)) headerCollapsed = true
            } else if (headerCollapsed && index == 0 && offset <= 24) {
                headerCollapsed = false
            }
        }
    }

    // 收藏状态跟随书架表；DB 没起来时就是个空集，星标一律空心，不影响搜索
    LaunchedEffect(Unit) {
        LibraryStore.observeShelf(null)?.collect { list ->
            favKeys = list.map { it.id }.toSet()
        }
    }

    // 搜索结束（或某一路迟到追加了结果）后存一份快照 + 进 60 秒缓存。
    // key 里带上各分区结果：慢源后到时会重新写一次，快照不会停在「只有前几路」的状态。
    LaunchedEffect(
        searching, searched, keyword, movies, hits, abbrMatches, books, localBooks, dramas,
        providerHits, musicTracks, biliVideos, acfunVideos, bookSources, bookHint, dramaHint, musicHint, biliHint, acfunHint, providerHint,
    ) {
        if (!searching && searched && keyword.isNotBlank()) {
            val snap = SearchSession.Snapshot(
                keyword = keyword,
                movies = movies,
                hits = hits,
                abbrMatches = abbrMatches,
                abbrQuery = abbrQuery,
                abbrWord = abbrWord,
                abbrSuggest = abbrSuggest,
                books = books,
                localBooks = localBooks,
                bookSources = bookSources,
                bookHint = bookHint,
                dramas = dramas,
                dramaHint = dramaHint,
                providerHits = providerHits,
                providerHint = providerHint,
                musicTracks = musicTracks,
                musicHint = musicHint,
                biliVideos = biliVideos,
                biliHint = biliHint,
                acfunVideos = acfunVideos,
                acfunHint = acfunHint,
            )
            SearchSession.snapshot = snap
            SearchResultCache.put(keyword, snap)
        }
    }

    // 输入面板打开时它自己消费返回；关闭时由搜索页处理
    BackHandler(enabled = !inputOpen) { onClose() }

    // 词库在后台线程加载，runSearch 时就能直接做首字母联想
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            PinyinEngine.load(context)
        }
    }

    /** 当前这一轮搜索的 job：新提交时取消上一轮，避免两轮请求叠在一起（更慢也更费流量）。 */
    val searchJobRef = remember { java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null) }

    /**
     * 提交闸门：同一关键词 350ms 内重复提交直接吞掉。
     *
     * 搜索页的输入是「软键盘 + 确认键 / 历史胶囊」这种**一次一条**的提交，
     * 不存在逐字触发；真正的浪费是遥控器连点两下确认、或手抖连点历史胶囊，
     * 那会把整条链路（几十个源）并发打两遍，看起来就是「搜了半天没反应」。
     * 真需要重查有「重新搜索」按钮（force = true），它不受这个闸门限制。
     */
    val submitGate = remember { SubmitGate() }

    /** 搜索轮次：慢源迟到的回调不能混进新关键词的结果里。 */
    val searchGen = remember { intArrayOf(0) }

    fun clearSearch() {
        searchJobRef.getAndSet(null)?.cancel()
        searchGen[0] = searchGen[0] + 1
        keyword = ""
        searched = false
        searching = false
        error = null
        headerCollapsed = false
        historyOpen = false
        movies = emptyList()
        hits = emptyList()
        books = emptyList()
        localBooks = emptyList()
        dramas = emptyList()
        providerHits = emptyList()
        musicTracks = emptyList()
        biliVideos = emptyList()
        acfunVideos = emptyList()
        bookSources = 0
        bookHint = null
        dramaHint = null
        musicHint = null
        biliHint = null
        acfunHint = null
        providerHint = null
        abbrQuery = null
        abbrWord = null
        abbrSuggest = emptyList()
        abbrMatches = emptyList()
        SearchSession.snapshot = null
        SearchSession.scrollIndex = 0
        SearchSession.scrollOffset = 0
        scope.launch { runCatching { gridState.scrollToItem(0) } }
    }

    fun runSearch(raw: String, force: Boolean = false) {
        val q = raw.trim()
        if (q.isBlank()) {
            clearSearch()
            return
        }
        if (!force && !submitGate.allow(q.lowercase(), System.currentTimeMillis(), 350L)) return

        // 上一轮还在跑就取消：结果已经没人要了，留着只会占住连接池
        searchJobRef.getAndSet(null)?.cancel()
        searchGen[0] = searchGen[0] + 1
        val gen = searchGen[0]

        // 60 秒内搜过的同一个词直接铺结果，不再打一遍网络（下拉/重新搜索走 force）
        if (!force) {
            val cached = SearchResultCache.get(q)
            if (cached != null) {
                keyword = q
                searching = false
                history = SearchHistory.add(context, q)
                headerCollapsed = false
                applySnapshot(cached)
                scope.launch { gridState.scrollToItem(0) }
                return
            }
        }

        keyword = q
        searched = true
        searching = true
        error = null
        // 新一轮搜索从顶部开始：把顶部（含搜索框）无条件放出来，
        // 否则上一轮滚到底留下的收起状态会带过来，用户搜完看不到输入框。
        headerCollapsed = false
        movies = emptyList()
        hits = emptyList()
        books = emptyList()
        localBooks = emptyList()
        dramas = emptyList()
        providerHits = emptyList()
        musicTracks = emptyList()
        biliVideos = emptyList()
        acfunVideos = emptyList()
        bookSources = 0
        bookHint = null
        dramaHint = null
        musicHint = null
        biliHint = null
        acfunHint = null
        providerHint = null
        history = SearchHistory.add(context, q)
        // scrollToItem 是 suspend，不能在普通函数里直接调
        scope.launch { gridState.scrollToItem(0) }

        // 纯字母关键词当作首字母缩写试一把：lldq ≈ 流浪地球
        val isAbbr = q.length in 2..12 && q.all { it in 'a'..'z' || it in 'A'..'Z' }
        val suggestions = if (isAbbr) PinyinEngine.suggestByInitials(q.lowercase(), 8) else emptyList()
        abbrQuery = if (suggestions.isNotEmpty()) q.lowercase() else null
        abbrWord = suggestions.firstOrNull()
        abbrSuggest = suggestions
        abbrMatches = emptyList()

        searchJobRef.set(scope.launch {
            val remote = launch {
                runCatching { Tmdb.searchItems(q) }
                    .onSuccess { if (searchGen[0] == gen) movies = it }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        if (searchGen[0] == gen && error == null) error = it.message ?: "TMDB 无响应"
                    }
            }
            val abbr = if (abbrWord != null) {
                launch {
                    runCatching { Tmdb.searchItems(abbrWord!!) }
                        .onSuccess { if (searchGen[0] == gen) abbrMatches = it.take(12) }
                }
            } else null
            val local = launch {
                runCatching {
                    // 每站 7 秒硬预算，谁先回来谁先上图（onPartial 逐站追加）
                    CmsSearch.search(q) { partial ->
                        if (searchGen[0] == gen) {
                            hits = (hits + partial).distinctBy { it.item.name + it.siteName }
                        }
                    }
                }.onSuccess { all -> if (searchGen[0] == gen) hits = all }
            }
            // 扩展源（内置采集站之外的那套生态）并行查一次：
            // 装了 CloudStream / Aniyomi / Stremio 之后，搜片不该只搜采集站。
            // firstWaveMs：只等第一波，慢源在后台跑完再追加，不让 90+ 个源里最慢的那个
            // 决定这一块的出结果时间。
            val providerJob = launch {
                runCatching {
                    // includeCms = false：采集站已由上面的 CmsSearch 独立并发查，
                    // 扩展源通道专心服务 Aniyomi / CloudStream / Zangetsu / WeBox / Stremio / 飞牛 / Spider
                    com.aiotvlauncher.data.providers.ProviderSearch.search(
                        q,
                        firstWaveMs = PROVIDER_FIRST_WAVE_MS,
                        includeCms = false,
                        context = context,
                    ) { partial ->
                        if (searchGen[0] == gen) {
                            providerHits = (providerHits + partial)
                                .distinctBy { it.providerKey + it.entry.id }
                        }
                    }
                }.onSuccess { all ->
                    if (searchGen[0] != gen) return@onSuccess
                    // 与已通过 onPartial 迟到的结果合并去重，不覆盖晚到的扩展源结果
                    providerHits = (all + providerHits).distinctBy { it.providerKey + it.entry.id }
                    if (providerHits.isEmpty() &&
                        com.aiotvlauncher.data.providers.ProviderSearch.providers(includeCms = false, context = context).isNotEmpty()
                    ) {
                        providerHint = "扩展源这次没有结果（可能都不支持搜索或网络慢）"
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (searchGen[0] == gen) providerHint = "扩展源搜索失败：${it.message}"
                }
            }
            // 书源搜索：所有支持搜索的源并行查，单个源超时不影响其它
            val booksJob = launch {
                runCatching {
                    ReaderSearch.search(q, firstWaveMs = BOOKS_FIRST_WAVE_MS) { partial ->
                        if (searchGen[0] == gen) {
                            books = (books + partial).distinctBy { it.sourceKey + it.entry.id }
                        }
                    }
                }.onSuccess { o ->
                    if (searchGen[0] != gen) return@onSuccess
                    // 第一波之后迟到的源已经通过 onPartial 追加过，这里按 id 合并
                    books = (o.hits + books).distinctBy { it.sourceKey + it.entry.id }
                    bookSources = o.searchedSources
                    bookHint = o.message
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (searchGen[0] == gen) bookHint = "书籍搜索失败：${it.message}"
                }
            }
            // 本地书架：内置小说源（速读谷/新笔趣阁）的站内搜索本来就是坏的，
            // 只靠远程书源「小说」这一栏会永远显示 0。把已在书架的书并进来，
            // 本地 TXT 和已收藏的漫画也能被一个关键词搜到。
            val localBooksJob = launch {
                val found = runCatching {
                    LibraryStore.search(q, limit = 60)
                        .filter { MediaKind.of(it.kind).let { k -> k == MediaKind.NOVEL || k == MediaKind.COMIC } }
                        .map { e ->
                            ReaderSearch.Hit(
                                sourceKey = e.sourceKey.orEmpty(),
                                sourceName = "本地书架",
                                entry = ProviderEntry(
                                    id = e.id,
                                    title = e.title,
                                    subtitle = e.subtitle,
                                    poster = e.poster,
                                    desc = e.description,
                                    author = e.author,
                                    chapterCount = e.chapterCount,
                                    kind = MediaKind.of(e.kind),
                                ),
                            )
                        }
                }.getOrDefault(emptyList())
                if (searchGen[0] == gen) localBooks = found
            }
            // 短剧：**全网搜索**（所有站源并行查），不再只查当前启用的那一个。
            // 用户配了红果 + 黄豆 + 自定义，只出红果的结果等于白配。
            // 每源 10 秒硬超时（红果 SDK 内建 2 次重试 + 外层退避，以前最坏 60 秒；
            // 黄果线路源以前逐条 15 秒试 4 条，最坏 60 秒）；先回来的源立刻追加到「短剧」分区。
            val dramaJob = launch {
                runCatching {
                    DramaHub.searchAll(
                        q,
                        perSourceTimeoutMs = DRAMA_SOURCE_TIMEOUT_MS,
                    ) { partial ->
                        if (searchGen[0] == gen) {
                            dramas = (dramas + partial)
                                .distinctBy { it.sourceKey + it.id }
                                .take(40)
                        }
                    }
                }.onSuccess { all ->
                    if (searchGen[0] != gen) return@onSuccess
                    dramas = all.take(40)
                    if (all.isEmpty()) {
                        val ready = DramaHub.visibleSources.count { e -> DramaHub.sourceFor(e) != null }
                        dramaHint = if (ready == 0) {
                            "没有可用的短剧站源（去 设置 → 短剧源 配一个）"
                        } else {
                            "$ready 个站源都搜不到「$q」"
                        }
                    }
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (searchGen[0] == gen) dramaHint = "短剧搜索失败：${it.message ?: "网络错误"}"
                }
            }
            // 音乐：当前音乐源（歌曲名/歌手/专辑）
            val musicJob = launch {
                runCatching { MusicSourceStore.source().search(q, 1) }
                    .onSuccess { if (searchGen[0] == gen) musicTracks = it.take(30) }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        if (searchGen[0] == gen) musicHint = "音乐搜索失败：${it.message ?: "网络错误"}"
                    }
            }
            // B 站：可以在「B站设置」里关掉，关掉后这一路完全不发请求
            val biliJob = if (BiliSettings.searchEnabled) {
                launch {
                    runCatching { BiliApi.search(q, 1) }
                        .onSuccess { if (searchGen[0] == gen) biliVideos = it.take(30) }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            if (searchGen[0] == gen) biliHint = "B站搜索失败：${it.message ?: "网络错误"}"
                        }
                }
            } else {
                biliHint = "B站搜索已在「B站设置」里关闭"
                null
            }

            // A站：搜索页内嵌稿件链接，解析出 aid + 标题
            val acfunJob = launch {
                runCatching { AcFunApi.search(q, 1) }
                    .onSuccess { if (searchGen[0] == gen) acfunVideos = it.take(30) }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        if (searchGen[0] == gen) acfunHint = "A站搜索失败：${it.message ?: "网络错误"}"
                    }
            }

            // 等各路。即便某一路的内部预算失效（第三方扩展、书源的阻塞 HTTP 等），
            // 也不会让「搜索中…」一直挂着：到点就收尾，晚到的结果照样通过上面的回调追加。
            // withTimeoutOrNull 只取消它自己这个 block，兄弟 job 不会被连带取消。
            kotlinx.coroutines.withTimeoutOrNull(SEARCH_UI_BUDGET_MS) {
                remote.join()
                abbr?.join()
                local.join()
                providerJob.join()
                booksJob.join()
                localBooksJob.join()
                dramaJob.join()
                musicJob.join()
                biliJob?.join()
                acfunJob.join()
            }
            if (searchGen[0] == gen) searching = false
        })
    }

    LaunchedEffect(initialQuery) {
        val q = initialQuery?.trim().orEmpty()
        if (q.isNotBlank()) {
            onInitialQueryConsumed()
            runSearch(q, force = false)
        }
    }

    // 进页面把焦点放到搜索框上，否则遥控器按什么都没反应
    LaunchedEffect(Unit) {
        delay(120)
        runCatching { barFocus.requestFocus() }
    }

    // 远程书源 + 本地书架，按「源 + 书 id」去重
    val allBooks = (books + localBooks).distinctBy { it.sourceKey + it.entry.id }

    // 分区表头下标：每个分区占 1 个整行表头 + N 张卡片。
    // 点顶部胶囊时 scrollToItem(headerIndex) 直接跳过去，不用按几十次方向键。
    val sections: List<SearchSection> = buildList {
        var cursor = 0
        fun put(title: String, subtitle: String, list: List<SearchResult>) {
            if (list.isEmpty()) return
            add(SearchSection(title, subtitle, list, cursor))
            cursor += 1 + list.size
        }

        val seen = movies.map { it.id }.toSet()
        put(
            "首字母 ${abbrQuery.orEmpty()}",
            "≈ ${abbrWord.orEmpty()} · 命中 ${abbrMatches.size} 条",
            abbrMatches.filter { it.id !in seen }.map { SearchResult.Movie(it, "首字母") },
        )
        put("影片", "来自 TMDB · ${movies.size} 条", movies.map { SearchResult.Movie(it, null) })
        put(
            "采集站直达",
            "已解析播放地址 · ${hits.size} 条 · 覆盖 ${com.aiotvlauncher.data.tvbox.TvBoxStore.config?.directSites?.size ?: 0} 个可直连站",
            hits.map { SearchResult.Cms(it) },
        )
        put(
            "扩展源",
            "来自 ${providerHits.map { it.providerLabel }.distinct().size} 个扩展 · ${providerHits.size} 条" +
                (providerHint?.let { "（$it）" } ?: ""),
            providerHits.map { SearchResult.ProviderHit(it) },
        )
        put(
            "短剧",
            "全网 ${dramas.map { it.sourceKey }.distinct().size} 个站源 · ${dramas.size} 部" +
                (dramaHint?.let { "（$it）" } ?: ""),
            dramas.map { SearchResult.Drama(it) },
        )
        put(
            "音乐",
            "来自 ${MusicSourceStore.active.name} · ${musicTracks.size} 首",
            musicTracks.mapIndexed { i, t -> SearchResult.Music(t, i) },
        )
        put(
            "B站",
            "来自哔哩哔哩 · ${biliVideos.size} 个视频",
            biliVideos.map { SearchResult.Bili(it) },
        )
        put(
            "A站",
            "来自 AcFun · ${acfunVideos.size} 个视频",
            acfunVideos.map { SearchResult.AcFun(it) },
        )
        // 漫画与书籍分开列：点进去一个是图片阅读器、一个是正文排版，混排会让人困惑
        val comics = allBooks.filter { it.entry.kind == MediaKind.COMIC }
        val novels = allBooks.filter { it.entry.kind != MediaKind.COMIC }
        put(
            "漫画",
            "来自 ${comics.map { it.sourceName }.distinct().size} 个漫画源 · ${comics.size} 部",
            comics.map { SearchResult.Book(it) },
        )
        put(
            "书籍",
            "来自 ${novels.map { it.sourceName }.distinct().size} 个书源 · ${novels.size} 条",
            novels.map { SearchResult.Book(it) },
        )
    }

    // 扩展源一个都没查到时，给一句可执行的提示（否则用户以为这个功能不存在）
    // 没结果时要区分「没装」和「装了但都没返回」，这两种的下一步动作完全不同。
    val providerEmptyHint: String? =
        if (providerHits.isEmpty()) providerHint ?: run {
            val n = runCatching { com.aiotvlauncher.data.providers.ProviderSearch.providers().size }.getOrDefault(0)
            when {
                n == 0 -> "扩展源：没装（影视 → 源设置 → 扩展插件/片源接入 里装一个）"
                else -> "扩展源：$n 个源这一轮都没有结果（不支持搜索、超时或网络不通）"
            }
        } else null

    /**
     * 采集站这一路为什么是 0。
     *
     * 5.6.1 之前这里完全沉默：订阅里 100 个站点全是 type 1/3/4（要 jar 运行时），
     * `CmsSearch` 只查 `directSites`，于是「采集站直达」永远是 0，用户只会觉得
     * 「搜索坏了」。实际原因必须写出来：站点在，但没有可直连的。
     */
    val cmsEmptyHint: String? = if (hits.isEmpty()) {
        val cfg = com.aiotvlauncher.data.tvbox.TvBoxStore.config
        // 实际查过的站点数（订阅优先 + 解锁后补内置源），与 CmsSearch 用同一份列表，
        // 免得文案说「3 个站都没搜到」而实际只查了 1 个
        val direct = com.aiotvlauncher.data.tvbox.TvBoxStore.playSites.size
        // 5.7.9：采集站按 api 形态判定（不再要求 type==0），所以「可直连」的数量
        // 会明显多于旧版。这里同时报出 jar / 脚本两类，用户才知道差在哪一类。
        val jar = cfg?.jarSites?.size ?: 0
        val script = cfg?.scriptSites?.size ?: 0
        when {
            cfg == null || cfg.sites.isEmpty() ->
                "采集站：还没有订阅源（影视 → 源设置 → 添加订阅 / 使用内置源）"
            direct == 0 ->
                "采集站：订阅里没有采集接口（${cfg.sites.size} 个站点：$jar 个 jar 站、" +
                    "$script 个脚本站）。搜索只能查采集接口，jar 站要走「源设置 → jar 运行时」"
            else -> "采集站：$direct 个可直连站点都没有搜到「$keyword」"
        }
    } else null

    val allEmpty = movies.isEmpty() && hits.isEmpty() && abbrMatches.isEmpty() &&
        allBooks.isEmpty() && dramas.isEmpty() && providerHits.isEmpty() &&
        musicTracks.isEmpty() && biliVideos.isEmpty() && acfunVideos.isEmpty()

    /**
     * 收藏 / 取消收藏一个影视条目。
     *
     * 写库后不手动翻转 [favKeys]：书架表是唯一真相，Flow 会带着最新集合回来。
     * 这样「搜索页收藏 → 我的收藏里出现 → 在详情页取消 → 星标立刻变空心」这条链
     * 不需要任何跨页通信。
     */
    fun toggleFavorite(item: CmsApi.Item) {
        val key = "cms:${item.id}"
        scope.launch {
            if (favKeys.contains(key)) {
                LibraryStore.removeFromShelf(key)
            } else {
                LibraryStore.saveCms(item)
                LibraryStore.addToShelf(key, MediaKind.VIDEO)
            }
        }
    }

    fun toggleProviderFavorite(
        providerKey: String,
        providerLabel: String,
        entry: com.aiotvlauncher.data.providers.ProviderEntry,
    ) {
        val key = LibraryStore.providerKey(providerKey, entry.id)
        scope.launch {
            if (favKeys.contains(key)) {
                LibraryStore.removeFromShelf(key)
            } else {
                LibraryStore.saveProviderEntry(providerKey, entry, providerLabel)
                LibraryStore.addToShelf(key, entry.kind)
            }
        }
    }

    // 搜索是覆盖在内容上的整页浮层，而导航条是画在它上面的：顶部必须留出导航高度，
    // 否则标题「搜索」和结果摘要行会被胶囊压住（1080p 下实测重叠）。
    // 用 dp 而不是固定 px，720p/4K 上比例一致。
    Column(
        modifier
            .fillMaxSize()
            .padding(top = 78.dp, start = Metrics.pagePad(), end = Metrics.pagePad())
    ) {
        // 顶部整块（标题 / 搜索框 / 历史与跳转胶囊）随海报墙滚动收起。
        // 用 AnimatedVisibility 而不是只改透明度：收起时它真的退出布局，
        // 让出来的高度直接还给下面的海报墙（1080p 上大约多出一行）。
        AnimatedVisibility(
            visible = !headerCollapsed,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("搜索", color = Palette.TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(16.dp))
                when {
                    searching -> Text("搜索中… 影片 / 短剧 / 小说 / 漫画 / 音乐 / B站 / A站 同时查", color = Palette.TextMuted, fontSize = 12.sp)
                    searched -> Text(
                        buildString {
                            append("影片 ${movies.size}")
                            append(" · 短剧 ${dramas.size}")
                            append(" · 小说 ${allBooks.count { it.entry.kind != MediaKind.COMIC }}")
                            append(" · 漫画 ${allBooks.count { it.entry.kind == MediaKind.COMIC }}")
                            append(" · 音乐 ${musicTracks.size}")
                            append(" · B站 ${biliVideos.size}")
                            append(" · A站 ${acfunVideos.size}")
                            append(" · 采集 ${hits.size}")
                            if (providerHits.isNotEmpty()) append(" · 扩展 ${providerHits.size}")
                        },
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (history.isNotEmpty()) {
                    SmallButton("清空历史") {
                        SearchHistory.clear(context)
                        history = emptyList()
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FocusableTile(
                    modifier = Modifier.weight(1f).focusRequester(barFocus),
                    corner = 14.dp,
                    focusedScale = 1.0f,
                    baseColor = Palette.Glass,
                    focusedColor = Palette.GlassStrong,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = { inputOpen = true },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (keyword.isBlank()) "搜索影片 / 短剧 / 小说 / 漫画 / 音乐 / B站 / A站" else keyword,
                            color = if (keyword.isBlank()) Palette.TextMuted else Palette.TextPrimary,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text("输入", color = Palette.TextMuted, fontSize = 12.sp)
                    }
                }
                if (keyword.isNotBlank()) {
                    Spacer(Modifier.width(10.dp))
                    SmallButton("清空") { clearSearch() }
                    Spacer(Modifier.width(10.dp))
                    SmallButton("重新搜索") { runSearch(keyword, force = true) }
                }
                // 历史搜索入口：常驻在搜索框右边。
                // 有历史词时才出现——没搜过任何东西时摆一个点不开的按钮只会让人困惑。
                if (history.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    SmallButton(if (historyOpen) "收起历史" else "历史 ${history.size}") {
                        historyOpen = !historyOpen
                    }
                }
            }

            // 历史词条：未搜索时自动铺开（进页面就能看到上次搜的），
            // 搜过之后收起来，由右边的「历史 N」按钮按需展开。
            if (history.isNotEmpty() && (!searched || historyOpen)) {
                Spacer(Modifier.height(18.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (searched) "历史搜索" else "最近搜索",
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(14.dp))
                    history.take(8).forEach { word ->
                        HistoryChip(word) {
                            historyOpen = false
                            runSearch(word)
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                }
            }

            // 首字母联想：lldq → 流浪地球，点胶囊直接用中文词搜
            if (abbrQuery != null && abbrSuggest.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("首字母", color = Palette.TextMuted, fontSize = 12.sp)
                    Spacer(Modifier.width(14.dp))
                    abbrSuggest.take(6).forEachIndexed { index, word ->
                        HistoryChip(word, highlight = index == 0) { runSearch(word) }
                        Spacer(Modifier.width(8.dp))
                    }
                }
            }

            // 分区快跳：有 2 个以上分区才显示，单个分区时纯属占地方
            if (searched && sections.size >= 2) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("跳转", color = Palette.TextMuted, fontSize = 11.sp)
                    Spacer(Modifier.width(10.dp))
                    sections.forEach { sec ->
                        HistoryChip("${sec.title} ${sec.results.size}") {
                            scope.launch { gridState.scrollToItem(sec.headerIndex) }
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                }
            }

            // 内置小说源的站内搜索是坏的（见 BuiltinSites 注释），
            // 小说一直是 0 时必须说清楚原因，否则用户以为搜索没做这一路。
            val novelHint = if (searched && !searching &&
                allBooks.none { it.entry.kind != MediaKind.COMIC }
            ) {
                "小说：内置书源不提供站内搜索，本地书架也没有匹配的书；导入 Legado 书源或把书加入书架后即可搜到"
            } else null

            // 某一路挂了要说明，而不是让用户以为"这个分类没内容"。
            // 采集站 / 扩展源这两路最容易「静默为空」，所以它们各自的空态说明也放在这排。
            val emptyHints = if (searched && !searching) listOfNotNull(cmsEmptyHint, providerEmptyHint) else emptyList()
            listOfNotNull(bookHint, dramaHint, musicHint, biliHint, acfunHint, novelHint).plus(emptyHints).forEach { hint ->
                Spacer(Modifier.height(6.dp))
                Text(hint, color = Palette.TextMuted, fontSize = 11.sp)
            }
            } // ── 顶部区域结束（Column 与上面的 listOfNotNull 各一层）
        }

        Spacer(Modifier.height(14.dp))

        when {
            !searched -> {
                if (hotRecs.isNotEmpty()) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 3 else 7),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 8.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "hot_rec_header") {
                            SectionTitle("近期国内热门影视剧集", "不知道看什么？点击任意海报直达详情与播放")
                        }
                        items(hotRecs, key = { "hot_${it.id}_${it.name}" }) { item ->
                            PosterCard(
                                item = item,
                                badge = item.rating?.let { "★ %.1f".format(it) } ?: if (item.isTv) "热剧" else "热门",
                                subtitle = item.year ?: item.remarks,
                                favorited = favKeys.contains("cms:${item.id}"),
                                onToggleFavorite = { toggleFavorite(item) },
                                onClick = { onOpenItem(item) },
                            )
                        }
                    }
                } else if (hotLoading) {
                    CenterHint("正在加载近期热门影视推荐…")
                } else {
                    EmptyHint()
                }
            }
            searching && allEmpty -> CenterHint("正在搜索…")
            allEmpty -> CenterHint(error ?: "没有找到「$keyword」相关的内容")
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 3 else 7),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                sections.forEach { sec ->
                    item(span = { GridItemSpan(maxLineSpan) }, key = "h${sec.title}") {
                        SectionTitle(sec.title, sec.subtitle)
                    }
                    items(sec.results.size, key = { idx -> "${sec.title}:$idx:${sec.results[idx].key}" }) { idx ->
                        val result = sec.results[idx]
                        when (result) {
                            is SearchResult.Movie -> PosterCard(
                                item = result.item,
                                badge = result.badge,
                                subtitle = listOfNotNull(result.item.year, result.item.typeName).joinToString(" · "),
                                // 长按 OK / 长按触屏 = 收藏，右上角星标反映「我的收藏」里的真实状态
                                favorited = favKeys.contains("cms:${result.item.id}"),
                                onToggleFavorite = { toggleFavorite(result.item) },
                                onClick = { onOpenItem(result.item) },
                            )
                            is SearchResult.ProviderHit -> {
                                val provFavKey = LibraryStore.providerKey(result.hit.providerKey, result.hit.entry.id)
                                PosterCard(
                                    title = result.hit.entry.title,
                                    cover = result.hit.entry.poster,
                                    badge = "${result.hit.sourceKind} · ${result.hit.providerLabel}",
                                    subtitle = result.hit.entry.subtitle ?: result.hit.entry.year,
                                    kind = result.hit.entry.kind,
                                    favorited = favKeys.contains(provFavKey),
                                    onToggleFavorite = {
                                        toggleProviderFavorite(
                                            result.hit.providerKey,
                                            result.hit.providerLabel,
                                            result.hit.entry,
                                        )
                                    },
                                    onClick = { onOpenProviderEntry(result.hit.providerKey, result.hit.entry) },
                                )
                            }
                            is SearchResult.Cms -> PosterCard(
                                item = result.hit.item,
                                badge = result.hit.siteName,
                                subtitle = result.hit.item.year ?: result.hit.item.remarks,
                                favorited = favKeys.contains("cms:${result.hit.item.id}"),
                                onToggleFavorite = { toggleFavorite(result.hit.item) },
                                onClick = { onOpenItem(result.hit.item) },
                            )
                            is SearchResult.Drama -> PosterCard(
                                title = result.summary.title,
                                cover = result.summary.cover,
                                badge = result.summary.episodeCount?.let { "$it 集" } ?: "短剧",
                                subtitle = result.summary.author ?: result.summary.category,
                                kind = MediaKind.DRAMA,
                                onClick = {
                                    // 结果可能来自任意一个站源：先切过去，再开详情
                                    result.summary.sourceKey
                                        .takeIf { it.isNotBlank() && it != DramaHub.activeId }
                                        ?.let { DramaHub.setActive(context, it) }
                                    onOpenDrama(result.summary.id)
                                },
                            )
                            is SearchResult.Music -> PosterCard(
                                title = result.track.title,
                                cover = result.track.cover,
                                badge = "♪",
                                subtitle = listOfNotNull(result.track.artist, result.track.album).joinToString(" · "),
                                kind = MediaKind.MUSIC,
                                onClick = { onOpenMusic(musicTracks, result.index) },
                            )
                            is SearchResult.Book -> PosterCard(
                                entry = result.hit.entry,
                                badge = result.hit.sourceName,
                                subtitle = result.hit.entry.author ?: result.hit.entry.subtitle,
                                onClick = { onOpenBook(result.hit.sourceKey, result.hit.entry) },
                            )
                            is SearchResult.Bili -> PosterCard(
                                title = result.video.title,
                                cover = result.video.cover,
                                badge = "B站",
                                subtitle = listOfNotNull(
                                    result.video.up,
                                    com.aiotvlauncher.data.bili.formatCount(result.video.views).let { "▶\uFE0E $it" },
                                ).joinToString(" · "),
                                kind = MediaKind.BILI,
                                onClick = { onOpenBili(result.video) },
                            )
                            is SearchResult.AcFun -> PosterCard(
                                title = result.video.title,
                                cover = result.video.cover,
                                badge = "A站",
                                subtitle = listOfNotNull(
                                    result.video.author.ifBlank { null },
                                    if (result.video.viewCount > 0) "▶\uFE0E ${acCount(result.video.viewCount)}" else null,
                                ).joinToString(" · "),
                                kind = MediaKind.ACFUN,
                                onClick = { onOpenAcfun(result.video) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (inputOpen) {
        TextInputPanel(
            title = "搜索",
            hint = "一个关键词同时查：TMDB 影片、采集站、短剧、小说、漫画、音乐、B站视频。" +
                "内置软键盘：遥控器方向键选键、确认键输入，也可直接用鼠标点击或接实体键盘。",
            label = "关键词",
            initial = keyword,
            selectAllOnOpen = true,
            onDismiss = { inputOpen = false },
            onSubmit = { value ->
                inputOpen = false
                if (value.isBlank()) {
                    clearSearch()
                } else {
                    runSearch(value)
                }
            },
        )
    }
}

/** 全局搜索页「近期国内热门影视」轻量内存缓存（10 分钟）。 */
private object SearchHotCache {
    @Volatile var items: List<CmsApi.Item> = emptyList()
    @Volatile private var savedAtMs: Long = 0L
    fun isExpired(): Boolean = System.currentTimeMillis() - savedAtMs > 10 * 60_000L
    fun put(list: List<CmsApi.Item>) {
        items = list
        savedAtMs = System.currentTimeMillis()
    }
}

/** 一个搜索结果，带上稳定 key 供 LazyGrid 复用。 */
private sealed interface SearchResult {
    val key: String

    data class Movie(val item: CmsApi.Item, val badge: String?) : SearchResult {
        override val key: String get() = "m${item.id}${badge.orEmpty()}"
    }

    data class ProviderHit(val hit: com.aiotvlauncher.data.providers.ProviderSearch.Hit) : SearchResult {
        override val key: String get() = "p${hit.providerKey}${hit.entry.id}"
    }

    data class Cms(val hit: CmsSearch.Hit) : SearchResult {
        override val key: String get() = "c${hit.siteName}${hit.item.id}"
    }

    data class Drama(val summary: DramaSummary) : SearchResult {
        override val key: String get() = "d${summary.sourceKey}${summary.id}"
    }

    data class Music(val track: MusicTrack, val index: Int) : SearchResult {
        override val key: String get() = "mu${track.sourceKey.orEmpty()}${track.id}"
    }

    data class Book(val hit: ReaderSearch.Hit) : SearchResult {
        override val key: String get() = "b${hit.sourceKey}${hit.entry.id}"
    }

    data class Bili(val video: BiliVideo) : SearchResult {
        override val key: String get() = "bi${video.bvid}"
    }

    data class AcFun(val video: AcFunVideo) : SearchResult {
        override val key: String get() = "ac${video.aid}"
    }
}

private data class SearchSection(
    val title: String,
    val subtitle: String,
    val results: List<SearchResult>,
    /** 表头在网格里的 item 下标。 */
    val headerIndex: Int,
)

@Composable
private fun SectionTitle(title: String, subtitle: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(title, color = Palette.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(12.dp))
        Text(subtitle, color = Palette.TextMuted, fontSize = 11.sp)
    }
}

@Composable
private fun HistoryChip(word: String, highlight: Boolean = false, onClick: () -> Unit) {
    FocusableTile(
        corner = 16.dp,
        focusedScale = 1.04f,
        baseColor = if (highlight) Color(0x33FFC46B) else Color(0x14FFFFFF),
        focusedColor = if (highlight) Color(0x4DFFC46B) else Color(0x2BFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            word,
            color = if (highlight) Color(0xFFFFC46B) else Palette.TextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun EmptyHint() {
    Column(
        Modifier.fillMaxSize().padding(top = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "输入一个关键词，同时搜七类内容",
            color = Palette.TextSecondary,
            fontSize = 16.sp,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "影片（TMDB + 采集站）· 短剧 · 小说 · 漫画 · 音乐 · B站 · A站，一次输入全部返回",
            color = Palette.TextMuted,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun CenterHint(text: String) {
    Box(Modifier.fillMaxSize().padding(top = 80.dp), contentAlignment = Alignment.TopCenter) {
        Text(
            text,
            color = Palette.TextMuted,
            fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.Glass)
                .padding(horizontal = 18.dp, vertical = 12.dp),
        )
    }
}
