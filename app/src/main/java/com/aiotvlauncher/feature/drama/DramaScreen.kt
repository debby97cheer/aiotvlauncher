package com.aiotvlauncher.feature.drama

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.drama.DramaEpisode
import com.aiotvlauncher.data.drama.DramaException
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.search.SearchHub
import com.aiotvlauncher.data.drama.DramaEpisodeQueue
import com.aiotvlauncher.data.drama.DramaHub
import com.aiotvlauncher.data.drama.DramaLocalDecoder
import com.aiotvlauncher.data.drama.DramaSeries
import com.aiotvlauncher.data.drama.DramaSource
import com.aiotvlauncher.data.drama.DramaSourceKind
import com.aiotvlauncher.data.drama.DramaStream
import com.aiotvlauncher.data.drama.DramaSummary
import com.aiotvlauncher.data.drama.hongguo.HgAccountHub
import com.aiotvlauncher.data.drama.hongguo.HgWebCatalog
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.PosterCard
import com.aiotvlauncher.ui.components.gridColumns
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import com.aiotvlauncher.data.tvbox.CmsApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * 短剧页。
 *
 * 为什么不直接用 `ProviderBrowseScreen`：
 * 那个页面是给「通用外部片源」的（目录胶囊 + 网格 + 选集浮层），信息密度低。
 * 短剧有自己的产品形态：竖版封面墙、详情页要显集数/演员、选集要能一次看到 80 集。
 * 所以这里写一个专用页面，但**播放链路完全复用** `PlaybackHub` + `PlayerScreen`，
 * 数据也走 `DramaProvider` 那套 `DramaSource` 抽象——不重复造轮子。
 */
@Composable
fun DramaScreen(
    modifier: Modifier = Modifier,
    /**
     * 要直接打开的剧 id。从「我的 → 下载」跳过来时用：
     * 那边点「去详情」需要回到详情页去补下缺失的集，因为只有详情页有完整分集列表。
     */
    openSeriesId: String? = null,
    onOpenSeriesConsumed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val appContext = context.applicationContext
    val source = remember(DramaHub.activeId, DramaHub.revision) { DramaHub.source() }
    val reason = DramaHub.unavailableReason()

    var channels by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var channelIndex by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<DramaSummary>>(emptyList()) }
    var page by remember { mutableIntStateOf(1) }
    var hasMore by remember { mutableStateOf(false) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryable by remember { mutableStateOf(false) }

    var detail by remember { mutableStateOf<DramaSeries?>(null) }
    var episodes by remember { mutableStateOf<List<DramaEpisode>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    /** 播放失败类错误：停留更久并常驻在详情页，用户来得及看清。 */
    var playError by remember { mutableStateOf<String?>(null) }
    /** 解密进度（0f–1f）；非 null 表示正在解密，界面盖一层进度。 */
    var decodeProgress by remember { mutableStateOf<Pair<Float, String>?>(null) }

    /**
     * 只有"这一次点播正在准备"时才接受解密进度。
     *
     * 为什么需要这个守卫：`onDecodeProgress` 传给了 `DramaEpisodeQueue`，
     * 而队列在**播放器内部**还会被调用于预加载 / 切集 / 切清晰度。
     * 那些调用会往这里的 decodeProgress 写「就绪」——
     * 播放器盖在上面时看不见，但用户一退出播放器，短剧页就挂着一条
     * 100% 的「就绪」进度条（用户截图里那个"就绪页面"就是这个）。
     */
    var preparing by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }

    /**
     * 当前站源是不是内置红果。
     *
     * 只有红果源展示官网分类与账号云端功能；切到「黄果短剧」「黄果（HGhub 线路）」
     * 时这两块整体隐藏，其它源的频道与列表逻辑保持原样，不受本次改造影响。
     */
    val isHongguo = DramaHub.active.id == DramaHub.BUILTIN_OHG

    // ── 红果官网分类 / 榜单浏览（红果源的唯一分类来源）──
    // boardIndex == -1 表示「分类浏览」，0..6 对应 HgWebCatalog.boards。
    var boardIndex by remember { mutableIntStateOf(-1) }
    var typeIndex by remember { mutableIntStateOf(0) }
    var topicIndex by remember { mutableIntStateOf(0) }
    var webItems by remember { mutableStateOf<List<DramaSummary>>(emptyList()) }
    var webPage by remember { mutableIntStateOf(1) }
    var webHasMore by remember { mutableStateOf(false) }
    var webLoading by remember { mutableStateOf(false) }
    var webError by remember { mutableStateOf<String?>(null) }
    var webReloadKey by remember { mutableIntStateOf(0) }

    // 账号云端视图：-1 = 官网目录（默认），0 = 最近观看，1 = 我的收藏。
    // 再点一次已选中的 tab 回到官网目录，保证官网分类始终是海报内容的默认组织方式。
    var accountTab by remember { mutableIntStateOf(-1) }

    /** 当前详情是否来自官网 series_id（决定详情/分集/取流必须走内置红果源）。 */
    var detailUsesHongguo by remember { mutableStateOf(false) }

    /** 分类栏滚动收起状态；downAccum 是防误触的向下累计位移。 */
    var filterCollapsed by remember { mutableStateOf(false) }
    var downAccum by remember { mutableIntStateOf(0) }

    /** 本机收藏（详情页「☆ 收藏」写入），与云端收藏合并展示在短剧 Tab。 */
    val localShelfFlow = remember { LibraryStore.observeShelf(MediaKind.DRAMA) }
    val localDramaFavs = localShelfFlow?.collectAsState(initial = emptyList())?.value.orEmpty()

    fun localFavoriteRows(): List<DramaSummary> {
        val cloudIds = HgAccountHub.snapshot.favorites.map { it.seriesId }.toHashSet()
        return localDramaFavs.mapNotNull { e ->
            val id = e.payload?.takeIf { it.isNotBlank() } ?: e.id.removePrefix("drama:")
            if (id.isBlank() || cloudIds.contains(id)) {
                null
            } else {
                DramaSummary(
                    id = id,
                    title = e.title,
                    cover = e.poster,
                    category = "本机收藏",
                    sourceKey = "drama:hgcloud",
                )
            }
        }
    }

    // 播放器关闭后兜底清一次：进度条不该跨播放会话存活
    androidx.compose.runtime.LaunchedEffect(com.aiotvlauncher.feature.player.PlaybackHub.request) {
        if (com.aiotvlauncher.feature.player.PlaybackHub.request == null) {
            decodeProgress = null
            preparing = false
            // 退出播放器时刚在云端更新过观看进度，强制重新拉一次，保证与其它设备一致
            if (isHongguo) HgAccountHub.refresh(appContext, force = true)
        }
    }

    val gridState = rememberLazyGridState()
    val cacheKey = com.aiotvlauncher.data.drama.DramaCache.key(DramaHub.activeId, DramaHub.revision)

    /** 把当前列表状态写回缓存，供切 Tab 回来秒显。 */
    fun saveCache() {
        if (channels.isEmpty()) return
        com.aiotvlauncher.data.drama.DramaCache.put(
            cacheKey,
            com.aiotvlauncher.data.drama.DramaCache.Snapshot(
                channels = channels,
                channelIndex = channelIndex,
                items = items,
                page = page,
                hasMore = hasMore,
                cursor = cursor,
            ),
        )
    }

    /**
     * 当前该用哪个源补详情 / 分集 / 取流。
     *
     * 官网分类与账号云端卡片给出的是官网 series_id，必须固定走内置红果源；
     * 普通列表仍跟随用户选的站源。这样新增内容完全不改动已验证的播放链路。
     */
    fun currentSource(): DramaSource? =
        if (isHongguo || detailUsesHongguo) {
            DramaHub.hongguo() ?: DramaHub.source()
        } else {
            DramaHub.source()
        }

    /** 当前官网筛选组合。切到不支持题材的类型时自动把题材清空，避免拼出 404 路径。 */
    fun webSelection(): HgWebCatalog.Selection {
        val board = HgWebCatalog.boards.getOrNull(boardIndex)?.id.orEmpty()
        val opts = HgWebCatalog.typeOptions(board)
        val type = opts.getOrNull(typeIndex)?.id ?: "real-drama"
        val topic = if (board.isEmpty() && type == "real-drama") {
            HgWebCatalog.topics.getOrNull(topicIndex)?.id.orEmpty()
        } else ""
        return HgWebCatalog.Selection(board = board, type = type, topic = topic)
    }

    /**
     * 拉取官网目录的一页。写成 suspend 局部函数而不是 scope.launch：
     * 筛选快速连点时旧请求能被 LaunchedEffect 直接取消，不会把过期结果写回界面。
     */
    suspend fun fetchWeb(reset: Boolean) {
        val selection = webSelection()
        val targetPage = if (reset) 1 else webPage + 1
        if (reset) {
            webItems = emptyList()
            webPage = 1
            webHasMore = false
            webError = null
        }
        webLoading = true
        try {
            val p = HgWebCatalog.browse(selection, targetPage)
            if (reset) {
                webItems = p.items
                webPage = 1
            } else {
                val seen = webItems.map { it.id }.toHashSet()
                webItems = webItems + p.items.filter { seen.add(it.id) }
                webPage = targetPage
            }
            webHasMore = p.hasMore
            webError = null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            webError = (e as? DramaException)?.message ?: e.message ?: "读取红果官网失败"
        } finally {
            webLoading = false
        }
    }

    // 切站源时回到官网目录视图并展开分类栏：否则「切到黄果再切回红果」会停在最近观看，
    // 筛选行却还高亮着官网分类，出现分类名称与海报内容不对应。
    LaunchedEffect(DramaHub.activeId) {
        accountTab = -1
        filterCollapsed = false
        downAccum = 0
    }

    // 切到账号云端视图时展开分类栏；进「我的收藏」按 series_id 补齐剧名与封面。
    LaunchedEffect(accountTab, HgAccountHub.lastSyncMs) {
        if (accountTab != -1) {
            filterCollapsed = false
            downAccum = 0
        }
        if (accountTab == 1) HgAccountHub.ensureFavoriteDetails()
    }

    // 红果源：官网分类是唯一分类来源，筛选变化或手动刷新时重新拉第一页。
    LaunchedEffect(isHongguo, boardIndex, typeIndex, topicIndex, webReloadKey) {
        if (isHongguo) fetchWeb(reset = true)
    }

    // 账号云端数据**只在红果源**同步。进页面强制同步、登录态变化清空重拉、
    // 驻留期间每 60 秒同步一次。云端是唯一数据源，不落本机磁盘，
    // 所以其它设备的更新在这里一定能读到。
    LaunchedEffect(isHongguo) {
        if (isHongguo) HgAccountHub.refresh(appContext, force = true)
    }
    LaunchedEffect(DramaHub.revision) {
        if (isHongguo) {
            HgAccountHub.reset()
            HgAccountHub.refresh(appContext, force = true)
        }
    }
    LaunchedEffect(isHongguo) {
        if (!isHongguo) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            HgAccountHub.refresh(appContext, force = true)
        }
    }

    // 站源切换 / 配置改动 / 手动刷新，都要重建列表
    LaunchedEffect(DramaHub.activeId, DramaHub.revision, reloadKey) {
        detail = null
        error = null
        // 红果源不再走「channels + browse」这条旧片源链路：官网三行筛选是唯一分类来源，
        // 海报由 HgWebCatalog 驱动，旧的「推荐 / 上新 / 热门」频道按钮也不再渲染。
        // 其它站源（黄果 / 黄果 HGhub / 自定义）保持原逻辑，不受影响。
        if (isHongguo) {
            channels = emptyList()
            items = emptyList()
            loading = false
            retryable = false
            return@LaunchedEffect
        }
        // 切 Tab 回来先吃缓存：不发请求、不转圈，直接秒显上次的列表
        val cached = com.aiotvlauncher.data.drama.DramaCache.get(cacheKey)
        if (cached != null && cached.channels.isNotEmpty()) {
            channels = cached.channels
            channelIndex = cached.channelIndex
            items = cached.items
            page = cached.page
            hasMore = cached.hasMore
            cursor = cached.cursor
            loading = false
            retryable = false
            return@LaunchedEffect
        }
        channels = emptyList()
        items = emptyList()
        page = 1
        cursor = null
        val s = DramaHub.source() ?: run {
            error = DramaHub.unavailableReason() ?: "短剧源不可用"
            return@LaunchedEffect
        }
        loading = true
        runCatching { s.channels() }
            .onSuccess { ch ->
                channels = ch.map { it.id to it.name }
                if (channels.isNotEmpty()) {
                    val ch0 = ch.first()
                    runCatching { s.browse(ch0, 1, null) }
                        .onSuccess { p ->
                            items = p.items
                            hasMore = p.hasMore
                            cursor = p.cursor
                            saveCache()
                        }
                        .onFailure { e ->
                            error = (e as? DramaException)?.message ?: e.message
                            retryable = (e as? DramaException)?.retryable == true
                        }
                }
            }
            .onFailure { e ->
                error = (e as? DramaException)?.message ?: e.message ?: "读取频道失败"
                retryable = (e as? DramaException)?.retryable == true
            }
        loading = false
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            // 实测教训：原来统一 2.8 秒，像「这一集没有返回播放地址」这种
            // 需要用户理解并采取动作的提示，还没读完就消失了。
            // 现在按内容判时长：错误类 9 秒，普通提示 3 秒。
            val long = notice!!.let {
                it.contains("失败") || it.contains("没有返回") || it.contains("不可") ||
                    it.contains("限制") || it.contains("超时") || it.contains("下架")
            }
            kotlinx.coroutines.delay(if (long) 9000 else 3000)
            notice = null
        }
    }

    fun loadChannel(index: Int) {
        val s = DramaHub.source() ?: return
        channelIndex = index
        page = 1
        cursor = null
        loading = true
        error = null
        scope.launch {
            val ch = channels.getOrNull(index) ?: return@launch
            runCatching { s.browse(com.aiotvlauncher.data.drama.DramaChannel(ch.first, ch.second, ch.first), 1, null) }
                .onSuccess {
                    items = it.items
                    hasMore = it.hasMore
                    cursor = it.cursor
                    saveCache()
                }
                .onFailure {
                    error = (it as? DramaException)?.message ?: it.message
                    retryable = (it as? DramaException)?.retryable == true
                }
            loading = false
        }
    }

    fun loadMore() {
        val s = DramaHub.source() ?: return
        if (loading || !hasMore) return
        com.aiotvlauncher.data.diag.LogFacade.i("DramaScreen", "loadMore 请求第 ${page + 1} 页（已有 ${items.size} 条）")
        loading = true
        scope.launch {
            val ch = channels.getOrNull(channelIndex) ?: return@launch
            runCatching {
                s.browse(com.aiotvlauncher.data.drama.DramaChannel(ch.first, ch.second, ch.first), page + 1, cursor)
            }.onSuccess {
                // 服务端可能在不同页返回同一部剧，按 id 去重（openhongguo 也有这个问题）
                val seen = items.map { it.id }.toHashSet()
                items = items + it.items.filter { d -> seen.add(d.id) }
                page += 1
                hasMore = it.hasMore
                cursor = it.cursor
                com.aiotvlauncher.data.diag.LogFacade.i("DramaScreen", "loadMore 完成：page=$page items=${items.size} hasMore=$hasMore")
                saveCache()
            }.onFailure {
                notice = (it as? DramaException)?.message ?: "加载更多失败"
            }
            loading = false
        }
    }

    // 分类栏滚动收起：只观察网格滚动位置，**不拦截任何手势**，
    // 所以海报滚动、点击、下滑加载更多、遥控器翻页、分类切换都不受影响。
    // 向下累计 240px 才收起（过滤轻微滑动），向上 60px 或滚回顶部立即恢复。
    LaunchedEffect(gridState, isHongguo, accountTab) {
        if (!isHongguo || accountTab != -1) {
            filterCollapsed = false
            downAccum = 0
            return@LaunchedEffect
        }
        var prevIndex = gridState.firstVisibleItemIndex
        var prevOffset = gridState.firstVisibleItemScrollOffset
        snapshotFlow {
            gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
        }.distinctUntilChanged().collect { (index, offset) ->
            val delta = (index - prevIndex) * 10_000 + (offset - prevOffset)
            prevIndex = index
            prevOffset = offset
            when {
                delta > 0 -> {
                    downAccum = (downAccum + delta).coerceAtMost(2_000)
                    if (downAccum >= 90) filterCollapsed = true
                }
                delta < 0 -> {
                    downAccum = (downAccum + delta).coerceAtLeast(0)
                    if (downAccum <= 36 || (index == 0 && offset < 24)) {
                        filterCollapsed = false
                        downAccum = 0
                    }
                }
            }
        }
    }

    // 滚到接近底部就自动加载下一页：替代原来必须手动点的「加载更多」按钮。
    // 遥控器往下翻两屏即触发，不用把焦点一路挪到网格末尾。
    LaunchedEffect(gridState, hasMore, items.size, isHongguo, accountTab, webHasMore, webItems.size) {
        if (isHongguo && accountTab == -1) {
            if (!webHasMore) return@LaunchedEffect
            snapshotFlow {
                gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            }.collect { last ->
                if (webItems.isNotEmpty() && !webLoading && last >= webItems.size - 6) {
                    fetchWeb(reset = false)
                }
            }
        } else if (!isHongguo) {
            if (!hasMore) return@LaunchedEffect
            snapshotFlow {
                gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            }.collect { last ->
                if (items.isNotEmpty() && last >= items.size - 6) loadMore()
            }
        }
    }

    fun openDetail(summary: DramaSummary) {
        // 官网目录与账号云端卡片都是官网 series_id：详情、分集、取流固定走内置红果源，
        // 不受用户当前选中的站源影响（片源模式下点账号卡片同样如此）。
        val useHongguo = isHongguo || summary.sourceKey == "drama:hgcloud"
        detailUsesHongguo = useHongguo
        val s = if (useHongguo) {
            DramaHub.hongguo() ?: DramaHub.source()
        } else {
            DramaHub.source()
        } ?: return
        loading = true
        scope.launch {
            runCatching {
                val d = s.detail(summary.id)
                val eps = s.episodes(summary.id)
                d to eps
            }.onSuccess { (d, eps) ->
                detail = d
                episodes = eps
                // 落库：进详情就算「看过」，书架和进度都靠它
                runCatching {
                    LibraryStore.saveEntry(
                        com.aiotvlauncher.data.providers.ProviderEntry(
                            id = d.id,
                            title = d.title,
                            poster = d.cover,
                            desc = d.description,
                            kind = MediaKind.DRAMA,
                            author = d.author,
                            chapterCount = eps.size,
                            extra = d.id,
                        ),
                        MediaKind.DRAMA,
                        "drama",
                    )
                }
            }.onFailure {
                notice = (it as? DramaException)?.message ?: "读取详情失败"
            }
            loading = false
        }
    }

    // 外部指定了要打开的剧：直接进详情。只在参数变化时触发一次，
    // 否则用户返回列表后会被反复弹回详情。
    LaunchedEffect(openSeriesId, source) {
        val id = openSeriesId ?: return@LaunchedEffect
        if (detail?.id == id) {
            onOpenSeriesConsumed()
            return@LaunchedEffect
        }
        val src = source ?: return@LaunchedEffect
        loading = true
        runCatching { src.detail(id) to src.episodes(id) }
            .onSuccess { (series, eps) ->
                detail = series
                episodes = eps
                playError = null
            }
            .onFailure {
                playError = (it as? DramaException)?.message ?: "读取详情失败"
            }
        loading = false
        onOpenSeriesConsumed()
    }

    // 系统级搜索点中短剧：跨 Tab 直达详情。
    //
    // 不能写成 LaunchedEffect(SearchHub.pendingDrama) 再在内部 consumeDrama()：
    // consume 会把 key 置 null，Compose 立刻取消这个协程，正在跑的 detail() 被掐断，
    // 表现就是"切到了短剧 Tab 但仍停在列表页"（装机实测踩过）。
    // 用 snapshotFlow + 固定 key，消费状态不会反过来取消自己。
    LaunchedEffect(Unit) {
        snapshotFlow { SearchHub.pendingDrama }
            .filterNotNull()
            .collect { id ->
                SearchHub.consumeDrama()
                val src = DramaHub.source() ?: return@collect
                loading = true
                runCatching { src.detail(id) to src.episodes(id) }
                    .onSuccess { (series, eps) ->
                        detail = series
                        episodes = eps
                        playError = null
                    }
                    .onFailure {
                        playError = (it as? DramaException)?.message ?: "读取详情失败"
                    }
                loading = false
            }
    }

    /**
     * 开始播放某一集。
     *
     * 改造过：原来这里分「加密走解密、明文直接播」两条路，而且只把**这一集**交给播放器，
     * 所以播放器里的"下一集"永远是空的——这就是连播做不起来的原因。
     *
     * 现在统一走 [DramaEpisodeQueue]：
     * - 整部剧的集列表交给队列
     * - 当前这一集的线路先加载出来（加密的在这一步解密）
     * - 播放器拿到队列后，自己负责预加载和接下一集
     */
    fun startPlaying(ep: DramaEpisode, streams: List<DramaStream>, startIndex: Int) {
        val playable = streams.filter { it.playable }
        if (playable.isEmpty()) {
            playError = "「${ep.title}」返回的地址都不可用（不是 http 地址）"
            notice = playError
            return
        }
        val series = detail ?: return
        val src = currentSource() ?: run {
            playError = "站源不可用，请到设置里检查"
            notice = playError
            return
        }

        // 用户在选择器里点的那一档，会被队列记住，之后每集都优先这一档
        val chosen = playable.getOrNull(startIndex)?.takeIf { startIndex < playable.size }
            ?: playable.first()

        // 当前集在整部剧里的序号。用 id 反查最可靠（分集不一定连续编号）
        val list = episodes.ifEmpty { listOf(ep) }
        val startEp = list.indexOfFirst { it.id == ep.id }
            .takeIf { it >= 0 }
            ?: (ep.number - 1).coerceIn(0, (list.size - 1).coerceAtLeast(0))

        val q = DramaEpisodeQueue(
            context = appContext,
            source = src,
            episodes = list,
            seriesTitle = series.title,
            preferredQuality = chosen.quality,
            onDecodeProgress = { p, msg ->
                // 只认首次准备阶段；播放器内部的预加载/切集不再回写本页
                if (preparing) decodeProgress = p to msg
            },
        )

        decodeProgress = 0f to "正在准备「${ep.title}」…"
        preparing = true
        scope.launch {
            val r = runCatching { q.load(startEp) }
            preparing = false
            decodeProgress = null
            r.onSuccess { firstLines ->
                PlaybackHub.open(
                    PlaybackHub.Request(
                        title = series.title,
                        overview = series.description,
                        backdrop = series.cover,
                        lines = firstLines,
                        lineIndex = 0,
                        episodeIndex = 0,
                        libraryId = "drama:${series.id}",
                        kind = MediaKind.DRAMA,
                        // 连播：把整部剧交给播放器，它自己预加载和接下一集
                        queue = q,
                        startEpisodeIndex = startEp,
                        // 签名 Cookie / 防盗链头：从队列最近一次取流结果带进播放器
                        headers = q.lastHeaders,
                        danmakuEnabled = if (q.supportsDanmaku) {
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.enabled(appContext)
                        } else {
                            false
                        },
                        danmakuConfig = if (q.supportsDanmaku) {
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.config(appContext)
                        } else {
                            com.aiotvlauncher.feature.player.DanmakuConfig()
                        },
                    )
                )
            }.onFailure { e ->
                playError = (e as? DramaException)?.message
                    ?: "准备播放失败：${e.message ?: e.javaClass.simpleName}"
                notice = playError
            }
        }
    }

    /**
     * 播放某一集。
     *
     * 用户要求：点选集**不要再弹清晰度框**，直接按最高画质播。
     * 理由很实际——看短剧时人只想"下一集"，多一次点选就是多一次打断；
     * 而清晰度这个选择在播放器里随时能改，没必要卡在起播前。
     *
     * 所以这里 resolve 完直接挑最高档起播，清晰度浮层移到播放器里（「清晰度」按钮）。
     */
    fun playEpisode(ep: DramaEpisode) {
        if (!ep.playable) {
            notice = "「${ep.title}」不可播放（可能需付费或已下架）"
            return
        }
        val s = currentSource() ?: return
        loading = true
        scope.launch {
            // 播放取流会被服务端按设备会话质量间歇性拒绝（空 200）。实测「重新选集一次
            // 就能播」，说明绝大多数是瞬时拒绝：这里自动再取一次，两次都失败才把
            // 错误提示露出来，避免把一次抖动变成一屏红字。选集流程完全不变。
            var streams: List<DramaStream>? = null
            var last: Throwable? = null
            for (attempt in 0 until 2) {
                runCatching { s.resolve(ep.id) }
                    .onSuccess { streams = it }
                    .onFailure { last = it }
                if (streams != null) break
                if (attempt == 0) kotlinx.coroutines.delay(600)
            }
            loading = false
            val got = streams
            if (got == null) {
                playError = (last as? DramaException)?.message ?: "取播放地址失败"
                notice = playError
                return@launch
            }
            val playable = got.filter { it.playable }
            if (playable.isEmpty()) {
                playError = "「${ep.title}」没有返回播放地址。" +
                    "请到「设置 → 片源接入 → 红果账号」确认已登录或凭证仍有效；" +
                    "也可以改用短剧页顶部的其他源。"
                notice = playError
            } else {
                // 最高画质 = 分辨率优先，分辨率相同比码率
                val best = playable.maxByOrNull { it.height * 1000L + it.bitrate / 1000 }!!
                val idx = playable.indexOf(best)
                startPlaying(ep, playable, idx)
            }
        }
    }

    // ───────────────────── 渲染 ─────────────────────

    // v3.0：详情页保持导航常显，只有真正开始播放（PlaybackHub 浮层）才隐藏，
    // 由外壳按内容消费状态统一计算。

    // 返回键：退详情。清晰度选择已经移到播放器里，短剧页不再有浮层。
    androidx.activity.compose.BackHandler(enabled = detail != null) {
        if (com.aiotvlauncher.feature.search.SearchReturnHub.consume()) return@BackHandler
        detail = null
        episodes = emptyList()
        playError = null
        decodeProgress = null
        detailUsesHongguo = false
    }

    /**
     * 浮层（清晰度选择 / 提示条）。
     *
     * 抽成 lambda 是因为它必须同时能画在「详情页」和「列表页」之上。
     * 修 bug 前这里是三段平铺代码，且详情页分支 `return` 在渲染它们之前，
     * 所以详情页里点集数根本不弹选择器，返回后才在列表页上冒出来。
     */
    val overlays: @Composable () -> Unit = {
        // 解密进度：盖一层，明确告诉用户在做什么（下载 + 解密可能要几秒）
        decodeProgress?.let { (p, msg) ->
            Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(msg, color = Palette.TextPrimary, fontSize = 15.sp)
                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier.width(360.dp).height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x33FFFFFF))
                    ) {
                        Box(
                            Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Palette.Warm)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("已下载并解密后本地播放，仅用于本机缓存", color = Palette.TextMuted, fontSize = 11.sp)
                }
            }
        }
        notice?.let { NoticeBar(it) }
    }

    if (detail != null) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            DramaDetailView(
                series = detail!!,
                episodes = episodes,
                playError = playError,
                onBack = {
                    detail = null
                    episodes = emptyList()
                    playError = null
                    decodeProgress = null
                    detailUsesHongguo = false
                },
                onPlay = { ep ->
                    playError = null
                    playEpisode(ep)
                },
            )
            overlays()
        }
        return
    }

    Column(modifier.fillMaxSize().padding(start = Metrics.pagePad(), end = Metrics.pagePad())) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.height(38.dp),
        ) {
            Text(
                "短剧",
                color = Palette.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(12.dp))
            // 站源就地切换：weight(1f) 保证 23+ 个源胶囊在中间横向滚动，绝不挤飞右侧按钮。
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items(DramaHub.visibleSources, key = { it.id }) { entry ->
                    val selected = entry.id == DramaHub.active.id
                    FocusableTile(
                        corner = 11.dp,
                        focusedScale = 1.04f,
                        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
                        focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = { DramaHub.setActive(context, entry.id) },
                    ) {
                        Text(
                            entry.name,
                            color = if (selected) Palette.Ink else Palette.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            FocusableTile(
                corner = 11.dp,
                focusedScale = 1.04f,
                baseColor = Color(0x14FFFFFF),
                focusedColor = Color(0x26FFFFFF),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = {
                    if (isHongguo) {
                        HgWebCatalog.clearCache()
                        webReloadKey++
                        notice = "正在刷新红果官网目录…"
                        HgAccountHub.refresh(appContext, force = true)
                    } else {
                        com.aiotvlauncher.data.drama.DramaCache.clear(cacheKey)
                        retryable = false
                        reloadKey++
                        notice = "正在刷新短剧列表…"
                    }
                    scope.launch { runCatching { gridState.scrollToItem(0) } }
                },
            ) {
                Text(
                    if (loading || webLoading) "刷新中…" else "刷新",
                    color = Palette.TextSecondary,
                    fontSize = 11.5.sp,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                )
            }
            Spacer(Modifier.width(6.dp))
            FocusableTile(
                corner = 11.dp,
                focusedScale = 1.04f,
                baseColor = Color(0x14FFFFFF),
                focusedColor = Color(0x26FFFFFF),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = { AppNav.goSettings("片源接入") },
            ) {
                Text(
                    "数据源设置",
                    color = Palette.TextSecondary,
                    fontSize = 11.5.sp,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                )
            }
        }

        val accountStatus = buildString {
            if (HgAccountHub.loading) append("同步中…") else append(HgAccountHub.status)
            val t = HgAccountHub.syncedText()
            if (t.isNotEmpty()) append(" · $t")
        }

        Spacer(Modifier.height(3.dp))

        var moreFiltersOpen by remember { mutableStateOf(false) }

        if (isHongguo) {
            val board = HgWebCatalog.boards.getOrNull(boardIndex)?.id.orEmpty()
            val typeOpts = HgWebCatalog.typeOptions(board)
            val supportsTopic = webSelection().supportsTopic
            val hasMoreFilters = typeOpts.isNotEmpty() || supportsTopic
            val filterSummary = buildString {
                val tLabel = typeOpts.getOrNull(typeIndex)?.label
                val topLabel = if (supportsTopic) HgWebCatalog.topics.getOrNull(topicIndex)?.label else null
                val parts = listOfNotNull(tLabel, topLabel).filter { it.isNotBlank() && it != "全部" }
                if (parts.isEmpty()) append("类型/题材") else append(parts.joinToString("·"))
                append(if (moreFiltersOpen) " ▴" else " ▾")
            }

            AccountToolbar(
                tab = accountTab,
                onTab = { accountTab = it },
                status = accountStatus,
                syncing = HgAccountHub.loading,
                loggedIn = HgAccountHub.loggedIn,
                onSync = { HgAccountHub.refresh(appContext, force = true) },
                onLogin = { AppNav.goSettings("片源接入") },
                filterToggleLabel = if (hasMoreFilters) filterSummary else null,
                filterToggleActive = moreFiltersOpen,
                onToggleMoreFilters = {
                    moreFiltersOpen = !moreFiltersOpen
                    if (moreFiltersOpen) {
                        filterCollapsed = false
                        downAccum = 0
                    }
                },
            )
            Spacer(Modifier.height(2.dp))

            val boardLabels = listOf("分类浏览") + HgWebCatalog.boards.map { it.label }
            val filterSelected = accountTab == -1
            val showTypeRow = moreFiltersOpen && typeOpts.isNotEmpty()
            val showTopicRow = moreFiltersOpen && supportsTopic
            val rowCount = 1 + (if (showTypeRow) 1 else 0) + (if (showTopicRow) 1 else 0)

            fun restoreFilters() {
                filterCollapsed = false
                downAccum = 0
                accountTab = -1
            }

            CollapsibleFilterArea(collapsed = filterCollapsed, rowCount = rowCount) {
                FilterRow("榜单", boardLabels, if (filterSelected) boardIndex + 1 else -1) { idx ->
                    boardIndex = idx - 1
                    typeIndex = 0
                    topicIndex = 0
                    restoreFilters()
                }
                if (showTypeRow) {
                    FilterRow("类型", typeOpts.map { it.label }, if (filterSelected) typeIndex else -1) { idx ->
                        typeIndex = idx
                        topicIndex = 0
                        restoreFilters()
                    }
                }
                if (showTopicRow) {
                    FilterRow("题材", HgWebCatalog.topics.map { it.label }, if (filterSelected) topicIndex else -1) { idx ->
                        topicIndex = idx
                        restoreFilters()
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        } else if (channels.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(channels.withIndex().toList()) { (idx, ch) ->
                    CompactChip(ch.second, idx == channelIndex) { loadChannel(idx) }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        // 红果源的海报内容：默认由官网分类驱动；点「最近观看 / 我的收藏」临时切到账号云端视图。
        // 其它站源仍用原来的 items，黄果的频道分类与内容完全不变。
        val displayItems: List<DramaSummary> = when {
            isHongguo && accountTab == 0 -> HgAccountHub.watchRows()
            isHongguo && accountTab == 1 -> HgAccountHub.favoriteRows() + localFavoriteRows()
            isHongguo -> webItems
            else -> items
        }
        val displayHasMore = when {
            !isHongguo -> hasMore
            accountTab == -1 -> webHasMore
            else -> false
        }
        val displayLoading = when {
            !isHongguo -> loading
            accountTab == -1 -> webLoading
            else -> false
        }
        val displayError = when {
            !isHongguo -> error
            accountTab == -1 -> webError
            else -> null
        }

        when {
            reason != null && !isHongguo -> CenterHint(
                reason,
                action = "去配置",
                onAction = { AppNav.goSettings("片源接入") },
            )

            displayLoading && displayItems.isEmpty() ->
                CenterHint(if (isHongguo) "正在读取红果官网目录…" else "正在读取短剧…")

            displayError != null && displayItems.isEmpty() -> CenterHint(
                displayError!!,
                action = if (isHongguo || retryable) "重试" else "去配置",
                onAction = {
                    when {
                        isHongguo -> {
                            HgWebCatalog.clearCache()
                            webReloadKey++
                        }
                        retryable -> {
                            // SDK 0.2.0 已在播放接口内部自动换设备（带并发去重），这里不能再
                            // 按提示文案补一刀重置：多层重置会互相覆盖设备档案，而且「按文字猜
                            // 错误类型」本来就会把 429 / 403 / 空列表误判成「匿名设备被限制」。
                            // 重试就是干净地重发一次请求，真实错误由数据层透出。
                            scope.launch { reloadKey++ }
                        }
                        else -> AppNav.goSettings("片源接入")
                    }
                },
            )

            displayItems.isEmpty() -> CenterHint(
                when {
                    isHongguo && accountTab == 0 -> "暂无最近观看记录，可点「同步」重新拉取"
                    isHongguo && accountTab == 1 -> "暂无收藏记录，可点「同步」重新拉取"
                    isHongguo -> "这个筛选条件下还没有内容"
                    else -> "这个频道还没有内容"
                }
            )

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(MediaKind.DRAMA.gridColumns()),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
            ) {
                items(displayItems, key = { it.id }) { d ->
                    PosterCard(
                        title = d.title,
                        cover = d.cover,
                        ratingText = null,
                        badge = d.episodeCount?.let { "$it 集" },
                        subtitle = d.author ?: d.category,
                        kind = MediaKind.DRAMA,
                        width = 160,
                        onClick = { openDetail(d) },
                    )
                }
                if (displayHasMore) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().height(56.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (displayLoading) "正在加载更多…" else "继续下滑自动加载",
                                color = Palette.TextMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }
    }

    overlays()
}

@Composable
private fun ChannelChip(label: String, selected: Boolean, onClick: () -> Unit) =
    CompactChip(label, selected, onClick)

@Composable
private fun CompactChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 11.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
        focusedColor = if (selected) Palette.FocusGreen else Color(0x26FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun CollapsibleFilterArea(
    collapsed: Boolean,
    rowCount: Int,
    content: @Composable () -> Unit,
) {
    val progress by animateFloatAsState(
        targetValue = if (collapsed) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "filterCollapse",
    )
    val expandedHeight = 30.dp * rowCount + 4.dp
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(expandedHeight * (1f - progress))
            .clipToBounds()
            .graphicsLayer { alpha = 1f - progress },
    ) {
        if (progress < 0.995f) {
            Column(Modifier.fillMaxWidth()) { content() }
        }
    }
}

/** 官网目录的一行紧凑筛选胶囊（30dp 锁高，把更多屏幕留给海报行）。 */
@Composable
private fun FilterRow(
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().height(30.dp),
    ) {
        Text(
            label,
            color = Palette.TextMuted,
            fontSize = 11.sp,
            modifier = Modifier.width(34.dp),
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f),
        ) {
            items(options.withIndex().toList()) { (idx, text) ->
                CompactChip(text, idx == selected) { onSelect(idx) }
            }
        }
    }
}

/** 红果紧凑账号 + 筛选折叠工具行（30dp 锁高）。 */
@Composable
private fun AccountToolbar(
    tab: Int,
    onTab: (Int) -> Unit,
    status: String,
    syncing: Boolean,
    loggedIn: Boolean,
    onSync: () -> Unit,
    onLogin: () -> Unit,
    filterToggleLabel: String? = null,
    filterToggleActive: Boolean = false,
    onToggleMoreFilters: () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().height(30.dp),
    ) {
        Text(
            "账号",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            modifier = Modifier.width(34.dp),
        )
        CompactChip("最近观看", tab == 0) { onTab(if (tab == 0) -1 else 0) }
        Spacer(Modifier.width(5.dp))
        CompactChip("我的收藏", tab == 1) { onTab(if (tab == 1) -1 else 1) }
        if (filterToggleLabel != null) {
            Spacer(Modifier.width(5.dp))
            CompactChip(filterToggleLabel, filterToggleActive) { onToggleMoreFilters() }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            status,
            color = Palette.TextMuted,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(6.dp))
        CompactChip(if (syncing) "同步中…" else "同步", false) { onSync() }
        if (!loggedIn) {
            Spacer(Modifier.width(5.dp))
            CompactChip("去登录", false) { onLogin() }
        }
    }
}

@Composable
private fun CenterHint(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = Palette.TextMuted, fontSize = 13.sp)
            if (action != null) {
                Spacer(Modifier.height(12.dp))
                ChannelChip(action, false, onAction)
            }
        }
    }
}

/** 详情页：竖版大图 + 简介 + 详情 + 选集网格。 */
@Composable
private fun DramaDetailView(
    series: DramaSeries,
    episodes: List<DramaEpisode>,
    playError: String?,
    onBack: () -> Unit,
    onPlay: (DramaEpisode) -> Unit,
) {
    Row(Modifier.fillMaxSize()) {
        // 窄屏（手机，含横屏）不能再用 420dp 大封面：640dp 宽的横屏手机上，
        // 420 + 左右留白后右侧只剩百来 dp，标题/简介被裁、选集网格被压成一列。
        val compact = Metrics.compact()
        // 窄屏干脆不占位：手机竖屏 360dp 里再切出 180dp 给封面，
        // 右侧只剩一百多 dp —— 标题被截、按钮文字被挤成竖排（"缓/存/全/部"）、
        // 选集网格退化成两三列且滑不动。宁可不要这张大图，也不能让内容不可用。
        val coverWidth = if (compact) 0.dp else 420.dp
        // 左侧竖版封面 + 大图渐变
        Box(
            Modifier
                .width(coverWidth)
                .fillMaxSize()
        ) {
            if (series.cover != null) {
                AsyncImage(
                    model = series.cover,
                    contentDescription = series.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color(0x00000000), Color(0xCC0D0D10))
                        )
                    )
            )
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxSize()
                .padding(start = if (compact) 14.dp else 28.dp, end = if (compact) 14.dp else 52.dp, top = 20.dp)
        ) {
            // 返回与收藏放在标题上方同一行：顶栏收起后这里是页面最顶部，
            // 不会和标题抢空间。收藏写入本地书架，「我的」Tab 的收藏页与
            // 短剧 Tab 的「我的收藏」都会同步出现。
            val detailScope = androidx.compose.runtime.rememberCoroutineScope()
            val shelfKey = "drama:${series.id}"
            var favored by remember(series.id) { mutableStateOf(false) }
            LaunchedEffect(series.id) { favored = LibraryStore.inShelf(shelfKey) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FocusableTile(
                    corner = 16.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x26FFFFFF),
                    focusedColor = Color(0x3DFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = onBack,
                ) {
                    Text(
                        "‹ 返回",
                        color = Palette.TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                FocusableTile(
                    corner = 16.dp,
                    focusedScale = 1.04f,
                    baseColor = if (favored) Palette.TextPrimary else Color(0x26FFFFFF),
                    focusedColor = if (favored) Palette.TextPrimary else Color(0x3DFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = {
                        detailScope.launch {
                            if (favored) {
                                LibraryStore.removeFromShelf(shelfKey)
                            } else {
                                // 进详情时 openDetail() 已 saveEntry 过，这里补一次确保书架
                                // join 得到媒体条目（从书架/搜索直达详情时同样有效）。
                                LibraryStore.saveEntry(
                                    com.aiotvlauncher.data.providers.ProviderEntry(
                                        id = series.id,
                                        title = series.title,
                                        poster = series.cover,
                                        desc = series.description,
                                        kind = MediaKind.DRAMA,
                                        chapterCount = episodes.size,
                                        extra = series.id,
                                    ),
                                    MediaKind.DRAMA,
                                    "drama",
                                )
                                LibraryStore.addToShelf(shelfKey, MediaKind.DRAMA)
                            }
                            favored = !favored
                        }
                    },
                ) {
                    Text(
                        if (favored) "★ 已收藏" else "☆ 收藏",
                        color = if (favored) Palette.Ink else Palette.TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                series.title,
                color = Palette.TextPrimary,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(Modifier.height(10.dp))
            Text(
                buildList {
                    add("${episodes.size} 集")
                    series.category?.takeIf { it.isNotBlank() }?.let { add(it) }
                    series.author?.takeIf { it.isNotBlank() }?.let { add("主演 $it") }
                }.joinToString("  ·  "),
                color = Palette.TextSecondary,
                fontSize = 12.sp,
            )

            series.description?.takeIf { it.length > 6 }?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    it,
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 19.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 离线缓存入口已移除：逐集取流会被服务端间歇性拒绝、且红果多为 HLS/加密集，
            // 无法稳定产出可播放文件；保留一个点了会假成功/报错的入口比没有更糟。
            // 已下载好的文件仍可在「我的 → 下载」里直接播放。

            // 播放错误常驻展示：不靠一闪而过的 toast，用户能看清原因再决定怎么办
            playError?.let { err ->
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x33FF6B6B))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(err, color = Color(0xFFFFD7D7), fontSize = 12.sp, lineHeight = 18.sp)
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("选集", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))

            LazyVerticalGrid(
                // 8 列是电视档；手机上挤成 5 列才点得到。
                // 高度用 weight(1f) 吃掉"加完标题/简介/缓存条之后"的剩余空间：
                // 之前写 fillMaxSize，网格高度按整列算，底部会顶到屏幕外，
                // 看起来就是「选集滑不动」。
                columns = GridCells.Fixed(if (compact) 5 else 8),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                items(episodes, key = { it.id }) { ep ->
                    FocusableTile(
                        corner = 10.dp,
                        focusedScale = 1.06f,
                        baseColor = if (ep.playable) Color(0x1AFFFFFF) else Color(0x0DFFFFFF),
                        focusedColor = Color(0x3DFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = { onPlay(ep) },
                    ) {
                        Text(
                            "${ep.number}",
                            color = if (ep.playable) Palette.TextPrimary else Palette.TextMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 11.dp).fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

/** 清晰度/线路选择。 */
@Composable
private fun NoticeBar(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .padding(bottom = 40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xF22A2A30))
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text(text, color = Palette.TextPrimary, fontSize = 13.sp)
        }
    }
}
