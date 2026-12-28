package com.aiotvlauncher.feature.media

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.TvBoxConfig
import com.aiotvlauncher.data.tvbox.TvBoxSite
import com.aiotvlauncher.data.tvbox.SubscribeGuidePrefs
import com.aiotvlauncher.ui.components.FocusableTile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import com.aiotvlauncher.ui.shell.NavSignals
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette

private const val POSTER_WIDTH = 128
private const val RAIL_LIMIT = 14

/** 回到顶部判定容差：第 0 项且位移不超过这么多 dp。 */
private const val TOP_SLOP_DP = 8f

/** 处在"第 2 项"时，还要在这屏里再滚这么多 dp 才算"进入浏览态"。 */
private const val DEEP_SCROLL_DP = 120f

/** 首页取多少个分类做海报轨。以前只取 4 个，恰好是最"空"的那几个。 */
private const val HOME_CATEGORY_LIMIT = 8

/** 一轨少于这么多条时补拉第 2 页（采集站的稀疏分类很常见）。 */
private const val RAIL_MIN = 6

/** 首页总量少于这么多条时，追加豆瓣榜单，避免"零星几部"。 */
private const val HOME_MIN_TOTAL = 18

/** 首页取数总上限：超过就用手上已有的数据（或豆瓣兜底）出图，不再无限等坏站点。 */
private const val HOME_LOAD_TIMEOUT_MS = 18_000L

/** 首屏保底：主取数再慢，这么久之后也必须出图或收起加载文案。 */
private const val HOME_FIRST_PAINT_MS = 5_000L

// HomeRail 定义在 MediaHomeCache.kt（同样的 internal 可见性），因为首页快照要跨组合保存它。

/**
 * 首页：一张大图 hero + 若干横滑海报轨。
 *
 * 结构和 NextTGTV 的首页一致——上面讲故事（今天推什么），下面才是可浏览的货架。
 * 数据来自当前默认采集站的"分类 × 首页列表"，没有 TMDB 也能跑；
 * 接上 TMDB 之后 hero 的 backdrop 和评分会换成真实元数据。
 */
@Composable
fun HomeScreen(
    config: TvBoxConfig?,
    site: TvBoxSite?,
    onOpenItem: (CmsApi.Item) -> Unit,
    onOpenSites: () -> Unit,
    onSubscribe: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * hero 上「查看详情」按钮的焦点入口。
     *
     * 由 MediaScreen 持有：右上「分类」pill 的 ↓ 直接指向它，这样
     * 「分类 → 查看详情 → 海报墙」是一条写死的链，不靠几何就近搜索。
     */
    heroDetailFocus: FocusRequester? = null,
    /** 按 ↑ 从 hero 回到右上「分类」pill；顶栏隐藏时为 null（退回系统默认）。 */
    categoriesFocus: FocusRequester? = null,
) {
    // 5.7.2：没有订阅源时**不再整屏空白**。分类页的豆瓣榜单本来就不需要订阅，
    // 首页以前却在这里提前 return 成 EmptyHome，才出现「分类里满满海报、首页空空」。
    // 现在照常走取数（无站点 → 豆瓣兜底出海报），只在海报墙最上方加一条可操作的提示。
    //
    // 5.7.7：判据从「有没有添加过订阅」改成「有没有可用来源」。
    // 以前只看 `subs.isEmpty()`，于是**解锁高级模式、内置 5 个采集站已经可用**之后，
    // 影视页顶上仍然挂着「还没有订阅源」（用户实测）。订阅是可选行为，不是使用前提：
    // 只要有订阅、或已解锁（内置源可用）、或配置里已有站点，就不再打扰。
    val showSubscribeHint = com.aiotvlauncher.data.tvbox.TvBoxStore.subs.isEmpty() &&
        !com.aiotvlauncher.data.tvbox.TvBoxStore.hasSources
    val context = LocalContext.current
    LaunchedEffect(Unit) { SubscribeGuidePrefs.init(context) }
    val guideMode = SubscribeGuidePrefs.mode
    var guideDialogDismissed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(guideMode) { if (guideMode == SubscribeGuidePrefs.Mode.DIALOG) guideDialogDismissed = false }
    // 滚动位置也一起保留：从详情页返回时停在原来那一排，而不是被弹回顶部。
    // 只取回「上次离开时的位置」作为初始值，而不是共享同一个 LazyListState
    // （切 Tab 的 Crossfade 期间新旧两屏会同时存在，共用一个 state 会互相打架）。
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = MediaHomeUi.scrollIndex,
        initialFirstVisibleItemScrollOffset = MediaHomeUi.scrollOffset,
    )

    // ───────────────── 滚动驱动的导航栏显隐 ─────────────────
    //
    // 判定用"滚到第几屏"而不是"每帧位移累加"：
    // 累加式在"切进页面时焦点自动下移"这种非用户滚动里会误判，一进影视页导航就没了。
    //
    // 规则：
    // - **在顶部**：第 0 项且位移 ≤ [TOP_SLOP_DP] → 放出导航；
    // - **收起**：滚过首屏（hero 已划走，且进到第二屏：index ≥ 2，
    //   或 index == 1 且该屏内已滚 ≥ [DEEP_SCROLL_DP]）→ 收起；
    //   快速滑动/惯性滚动直接落在更靠后的项上，同样命中；
    // - **反向滑动**：位置一旦回到首屏就不再满足收起条件，但**只有回到顶部**才放出导航，
    //   所以"往回滑一点"不会让导航闪烁；
    // - 内容不足一屏：`canScrollBackward` 为 false，永远停在顶部判定里，不会收起。
    val density = LocalDensity.current
    val topSlopPx = with(density) { TOP_SLOP_DP.dp.toPx() }
    val deepScrollPx = with(density) { DEEP_SCROLL_DP.dp.toPx() }
    val scope = rememberCoroutineScope()

    val atTop by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 &&
                listState.firstVisibleItemScrollOffset <= topSlopPx
        }
    }

    LaunchedEffect(listState, topSlopPx, deepScrollPx) {
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.canScrollBackward,
            )
        }.collect { (index, offset, canBack) ->
            val top = index == 0 && offset <= topSlopPx
            if (top) {
                NavSignals.updateMediaScrolled(false)
                return@collect
            }
            // 只有真的能往上滚（说明下面还有内容）才谈"收起"
            val deep = canBack && (index >= 2 || (index == 1 && offset >= deepScrollPx))
            if (deep) NavSignals.updateMediaScrolled(true)
        }
    }

    // 离开页面（切 Tab / 进详情）时一定要复位，否则回到首页会发现导航还藏着；
    // 同时把滚动位置记下来，回来时从这里继续。
    DisposableEffect(Unit) {
        onDispose {
            MediaHomeUi.rememberPosition(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
            )
            NavSignals.updateMediaScrolled(false)
        }
    }

    // 返回键：不在顶部 → 先滚回顶部并放出导航（不退出页面）；
    // 已在顶部 → 这个 handler 不启用，事件交给系统（返回上一级 / 退出）。
    BackHandler(enabled = !atTop) {
        NavSignals.updateMediaScrolled(false)
        scope.launch { listState.animateScrollToItem(0) }
    }

    // 海报墙焦点入口：首帧是「正在加载」纯文本，没有任何可聚焦节点，
    // 外壳此时若清焦，系统会把焦点派给左上角放大镜；数据到达后这里主动把
    // 焦点交给 Hero 的「查看详情」，用户按 ↓ 就能自然走进海报墙。
    val heroFocusLocal = remember { FocusRequester() }
    val detailFocus = heroDetailFocus ?: heroFocusLocal
    DisposableEffect(detailFocus) {
        NavSignals.registerContentFocus(detailFocus)
        onDispose { NavSignals.unregisterContentFocus(detailFocus) }
    }
    // 第一排第一张海报：hero 按 ↓ 落在这里，它按 ↑ 回到 hero。
    // 有这两个锚点，海报墙最上面一排的上下移动就不会再串到顶栏。
    val firstPosterFocus = remember { FocusRequester() }
    // v3.0：滚动不再联动导航显隐（只有播放/阅读这类内容消费态才隐藏）

    // ───────────────── 数据：复用上次的快照 ─────────────────
    //
    // 首页在「进详情 / 切 Tab」时一定会离开组合，回来时如果重新取数，用户看到的就是
    // 一次多余的「正在加载首页…」。站点没变、内容没作废时直接用快照出图。
    // revision 是 MediaHomeCache 的失效计数（刷新订阅 / 换内置源时 +1），
    // 把它放进 key，就能让「首页还开着的时候刷新订阅」也重新取数。
    val cacheRevision = MediaHomeCache.revision
    // 启用 TMDB API Key 时，首页分类海报墙不依赖采集站点，使用固定缓存键，
    // 避免点击「使用内置源」或切站点导致整个 TMDB 首页被重置重拉。
    val useTmdbNow = Tmdb.hasKey()
    val cacheKey = if (useTmdbNow) MediaHomeCache.TMDB_CACHE_KEY else site?.key
    val restored = remember(cacheKey, Tmdb.apiKey, cacheRevision) { MediaHomeCache.take(cacheKey) }
    var hero by remember(cacheKey, Tmdb.apiKey, cacheRevision) { mutableStateOf(restored?.hero) }
    var dailyPicks by remember(cacheKey, Tmdb.apiKey, cacheRevision) {
        mutableStateOf(restored?.dailyPicks.orEmpty())
    }
    var dailyIndex by remember(cacheKey, Tmdb.apiKey, cacheRevision) {
        val idx = restored?.let { s ->
            s.dailyPicks.indexOfFirst { it.id == s.hero.id }.takeIf { it >= 0 }
        } ?: 0
        androidx.compose.runtime.mutableIntStateOf(idx)
    }
    var rails by remember(cacheKey, Tmdb.apiKey, cacheRevision) {
        mutableStateOf(restored?.rails.orEmpty())
    }
    var fetchComplete by remember(cacheKey, Tmdb.apiKey, cacheRevision) {
        mutableStateOf(restored?.complete == true)
    }
    // 有快照 = 内容已就绪，首帧不该再显示加载态
    var loading by remember(cacheKey, Tmdb.apiKey, cacheRevision) { mutableStateOf(restored == null) }
    var error by remember(cacheKey, Tmdb.apiKey, cacheRevision) { mutableStateOf<String?>(null) }

    // 数据一落定就写回快照：hero 被豆瓣/TMDB 补过元数据后也会再写一次，
    // 下次回来连「补评分」的网络请求都不用发。
    LaunchedEffect(rails, hero, dailyPicks, fetchComplete, cacheKey) {
        MediaHomeCache.put(cacheKey, hero, rails, dailyPicks, complete = fetchComplete)
    }

    // 恢复出来的滚动位置可能越界：快照里的轨数变了（比如刷新后某个分类空了），
    // 原来的第 6 项就不存在了，LazyColumn 会停在一片空白上。拉回最后一项兜住。
    LaunchedEffect(rails.size) {
        val lastIndex = rails.size + 1 // hero + 引导卡
        if (listState.firstVisibleItemIndex > lastIndex) listState.scrollToItem(lastIndex)
    }

    LaunchedEffect(hero?.id) {
        if (hero != null && !com.aiotvlauncher.ui.shell.TopNavPrefs.focusSwitch) {
            delay(260)
            runCatching { detailFocus.requestFocus() }
        }
    }

    // 首屏硬保底（与下面的主取数**并行**，不 await、不取消）：
    // OkHttp 的同步请求不响应协程取消，站点一多，withTimeout 到点也拉不停被阻塞的子协程，
    // 「正在加载首页…」就会一直挂着。这里用完全独立的一支协程，到点必须收尾；
    // 若此时还没有海报，就单独补一次豆瓣榜单（不需要订阅、不需要 API Key）。
    LaunchedEffect(cacheKey, Tmdb.apiKey, cacheRevision) {
        // 已有快照：这一支唯一的职责（到点必须收尾 loading）已经不需要了。
        if (restored != null) return@LaunchedEffect
        delay(HOME_FIRST_PAINT_MS)
        if (rails.isEmpty()) {
            // 注意：runCatching 的 lambda 不是 suspend，不能在这里包 withContext。
            val fallback: List<HomeRail> = try {
                kotlinx.coroutines.withContext(Dispatchers.IO) { doubanRails() }
            } catch (e: Throwable) {
                emptyList()
            }
            if (rails.isEmpty() && fallback.isNotEmpty()) {
                rails = fallback
                hero = fallback.firstOrNull()?.items?.firstOrNull()
                error = null
            }
        }
        loading = false
    }

    // Tmdb.apiKey 作为 key：用户填/清 key 时首页立刻按新通路重取。
    //
    // 5.7.2：整段加总超时 + finally 收尾。以前站点多 / 站点返回非 JSON（XML 错误页）时，
    // 每个请求各自耗满 12s 再走代理重试，8 个分类并行也能把首屏拖到几十秒，
    // 「正在加载首页…」一直不消失；而任一异常写进 error 后，when 分支又会把已经
    // 到手的豆瓣海报整屏盖成一行「首页加载失败：Value <?xml ...」。
    // 现在最坏 HOME_LOAD_TIMEOUT_MS 一定落地，且**有海报就优先出海报**。
    LaunchedEffect(cacheKey, Tmdb.apiKey, cacheRevision) {
        // ★ 这里是「每次返回都重新加载首页」的唯一闸门。
        // 完整快照命中就整段跳过；若上次中途离开只缓存了部分轨（!complete），
        // 则保留已展示的轨并在后台继续补齐剩余分类，避免永远卡在只有 1 条「本周热门」。
        if (restored != null && restored.complete) {
            com.aiotvlauncher.data.diag.LogFacade.i(
                "MediaHome",
                "reuse cached home key=$cacheKey rails=${rails.size} hero=${hero?.name}",
            )
            return@LaunchedEffect
        }
        com.aiotvlauncher.data.diag.LogFacade.i(
            "MediaHome",
            "fetch home key=$cacheKey site=${site?.key} useTmdb=${Tmdb.hasKey()} partial=${restored != null}",
        )
        val resumingPartial = restored != null && !restored.complete
        if (!resumingPartial) {
            loading = true
            error = null
            rails = emptyList()
            hero = null
            dailyPicks = emptyList()
            dailyIndex = 0
        }
        fetchComplete = false
        val useTmdb = Tmdb.hasKey()
        try {
            var showedFirst = rails.isNotEmpty()
            if (useTmdb) {
                val existingTitles = rails.map { it.title }.toMutableSet()
                // 首屏阶段（今日推荐 + 第一个分类「本周热门」）受首屏预算保护，秒出图
                kotlinx.coroutines.withTimeoutOrNull(HOME_LOAD_TIMEOUT_MS) {
                    val needFirst = Tmdb.categories.firstOrNull()?.title?.let { it !in existingTitles } == true
                    val needPicks = dailyPicks.isEmpty()
                    if (needFirst || needPicks) {
                        val (picks, firstCategoryResult) = coroutineScope {
                            val picksJob = if (needPicks) {
                                async(Dispatchers.IO) { ignoreErrors { Tmdb.loadDailyPicks() }.orEmpty() }
                            } else null
                            val firstCatJob = if (needFirst) {
                                async(Dispatchers.IO) {
                                    Tmdb.categories.firstOrNull()?.let { cat ->
                                        cat to ignoreErrors { Tmdb.loadRail(cat) }.orEmpty()
                                    }
                                }
                            } else null
                            (picksJob?.await().orEmpty()) to firstCatJob?.await()
                        }
                        if (picks.isNotEmpty()) {
                            dailyPicks = picks
                            dailyIndex = 0
                            hero = picks.first()
                        }
                        if (firstCategoryResult != null && firstCategoryResult.second.isNotEmpty()) {
                            if (existingTitles.add(firstCategoryResult.first.title)) {
                                rails = rails + HomeRail(firstCategoryResult.first.title, firstCategoryResult.second)
                            }
                            if (hero == null) hero = firstCategoryResult.second.first()
                            showedFirst = true
                            loading = false
                        }
                    }
                }
                // 其余 23 个分类脱离 18s 首屏超时窗，按 5 路并行分批拉取，
                // 既避免串行超时把后面分类全裁掉，又保持原本分类顺序逐步铺开。
                val remaining = Tmdb.categories.drop(1).filter { it.title !in existingTitles }
                for (batch in remaining.chunked(5)) {
                    val fetched = coroutineScope {
                        batch.map { category ->
                            async(Dispatchers.IO) {
                                val items = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                                    ignoreErrors { Tmdb.loadRail(category) }.orEmpty()
                                }.orEmpty()
                                if (items.isEmpty()) null else HomeRail(category.title, items)
                            }
                        }.awaitAll().filterNotNull()
                    }
                    if (fetched.isNotEmpty()) {
                        val added = fetched.filter { existingTitles.add(it.title) }
                        if (added.isNotEmpty()) {
                            rails = rails + added
                            if (!showedFirst) {
                                if (hero == null) hero = added.first().items.firstOrNull()
                                showedFirst = true
                                loading = false
                            }
                        }
                    }
                }
            }

            kotlinx.coroutines.withTimeoutOrNull(HOME_LOAD_TIMEOUT_MS) {
                // 一级兜底：订阅里 type 0 的可直连采集站，保留它自带的海报。
                if (rails.isEmpty() && site != null && !showSubscribeHint) {
                    val built = ignoreErrors {
                        val categories = CmsApi.categories(site).take(HOME_CATEGORY_LIMIT)
                        if (categories.isEmpty()) {
                            listOf(HomeRail("最新更新", CmsApi.list(site, null, 1).items))
                        } else {
                            // 8 个分类并行；单轨不足 6 条时补第 2 页（采集站的稀疏分类很常见）。
                            coroutineScope {
                                categories.map { category ->
                                    async(Dispatchers.IO) {
                                        val first = ignoreErrors { CmsApi.list(site, category.id, 1) }
                                        var items = first?.items.orEmpty().take(RAIL_LIMIT)
                                        if (items.size < RAIL_MIN && (first?.pageCount ?: 0) > 1) {
                                            val second = ignoreErrors { CmsApi.list(site, category.id, 2) }
                                            items = (items + second?.items.orEmpty())
                                                .distinctBy { it.id }
                                                .take(RAIL_LIMIT)
                                        }
                                        if (items.isEmpty()) null else HomeRail(category.name, items)
                                    }
                                }.awaitAll().filterNotNull()
                            }
                        }
                    }
                    val got = built.orEmpty()
                    if (got.isEmpty()) {
                        error = "订阅站点没有返回可用数据（接口可能已失效，已改用豆瓣内容）"
                    }
                    if (got.isNotEmpty()) {
                        // 剔掉只有 1~2 张的稀疏轨，再按条数从多到少排，首屏先看到满的。
                        var filled = got
                            .filter { it.items.size >= 3 }
                            .sortedByDescending { it.items.size }
                            .map { rail -> HomeRail(rail.title, Douban.enrichMissing(rail.items, max = 6)) }
                        if (filled.size < 3 || filled.sumOf { it.items.size } < HOME_MIN_TOTAL) {
                            val (movie, tv) = doubanCharts()
                            filled = filled + listOfNotNull(
                                movie.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门电影", it) },
                                tv.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门剧集", it) },
                            )
                        }
                        rails = filled
                        hero = filled.maxByOrNull { it.items.size }?.items?.firstOrNull()
                            ?: filled.firstOrNull()?.items?.firstOrNull()
                    }
                }

                // 二级兜底：**没有订阅源**、订阅全是 jar/js 站点、或采集站取数失败时，
                // 用豆瓣榜单造轨（自带封面与评分，不需要任何 API Key，也不需要订阅）。
                // 配了 TMDB 但所有分类都失败时同样要能落到这里，别让首页停在空白或误导性错误上。
                if (rails.isEmpty()) {
                    val (movie, tv) = doubanCharts()
                    val doubanRails = listOfNotNull(
                        movie.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门电影", it) },
                        tv.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门剧集", it) },
                    )
                    rails = doubanRails
                    val picks = doubanRails.firstOrNull()?.items.orEmpty().take(8)
                    if (picks.isNotEmpty()) {
                        dailyPicks = picks
                        dailyIndex = 0
                        hero = picks.first()
                    } else {
                        hero = doubanRails.firstOrNull()?.items?.firstOrNull()
                    }
                }
                // 海报到手就先出图，不必等超时窗口里剩下的请求。
                if (rails.isNotEmpty()) loading = false
            }
            // 有海报就清掉失败提示：别让一个坏站点盖住整屏豆瓣海报。
            if (rails.isNotEmpty()) {
                error = null
                // TMDB 模式下至少拿到多条分类轨才标记为 complete，防止偶发断网只剩 1 条「本周热门」被长久缓存
                fetchComplete = !useTmdb || rails.size >= 2
            }
            if (rails.isEmpty() && error == null) {
                // 「没有站点」和「站点全失败」是两件事，提示要分开：
                // 以前统一说成"订阅里没有可直连的采集站"，但内置采集站其实在列表里，
                // 只是这一次请求全部超时/被拦 —— 用户看到的就是"所有资源都不可用"这种含糊结论。
                error = when {
                    site != null ->
                        "「${site.name}」等采集站这次没有返回数据（超时或被拦截），也没有取到豆瓣内容。" +
                            "可在 设置 → 影视源 换一条订阅，或稍后重试"
                    !useTmdb ->
                        "还没有可用的采集站：未解锁高级模式且没有订阅源，填 TMDB API Key 也能看海报墙"
                    else -> "首页没有拿到内容"
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 切 Tab / 离开页面导致的取消：必须原样抛出，否则协程结构会被破坏
            throw e
        } catch (e: Throwable) {
            // 这一层以前只有 try/finally。任何漏网异常（某个分类的解析越界、
            // NPE、IllegalState）都会从 LaunchedEffect 冒到主线程 —— 表现就是
            // 「一进影视页 App 直接闪退」，而且 CrashGuard 里只有一行没有上下文的堆栈。
            // 现在就地兜住并写日志：宁可首页少一轨内容，也不能整个 App 挂掉。
            com.aiotvlauncher.data.diag.LogFacade.w("MediaHome", "首页取数异常 site=${site?.key}", e)
            if (rails.isEmpty()) {
                error = "首页加载异常：${e.message ?: e.javaClass.simpleName}"
            }
        } finally {
            loading = false
        }
    }

    // hero 单独补一次元数据与高清剧照：
    // - 有 TMDB key：走 TMDB 补 backdrop + 评分；
    // - 无 TMDB key：先补豆瓣元数据，再抓取官方横版高清剧照（豆瓣缩略图作兜底冗余）。
    LaunchedEffect(hero?.id, Tmdb.apiKey, cacheRevision) {
        val current = hero ?: return@LaunchedEffect
        val needMeta = restored == null && (current.rating == null || current.pic.isNullOrBlank())
        val needBackdrop = !Tmdb.hasKey() && current.backdrop.isNullOrBlank()
        if (!needMeta && !needBackdrop) return@LaunchedEffect
        var updated = current
        if (needMeta) {
            val enriched = runCatching {
                if (Tmdb.hasKey()) Tmdb.enrich(updated) else Douban.enrich(updated)
            }.getOrNull()
            if (enriched != null) updated = enriched
        }
        if (!Tmdb.hasKey() && updated.backdrop.isNullOrBlank()) {
            val withStill = runCatching { Douban.fetchHeroBackdrop(updated) }.getOrNull()
            if (withStill != null) updated = withStill
        }
        if (updated !== current && updated != current) hero = updated
    }

    when {
        loading -> CenterHint("正在加载首页…", modifier)
        error != null -> CenterHint("首页加载失败：$error", modifier)
        hero == null -> CenterHint("这个站点暂时没有内容", modifier)
        else -> Box(modifier.fillMaxSize().background(Palette.Ink)) {
            // 全屏海报背景：hero 的剧照铺满整个首屏，往下渐隐成纯色，
            // 海报轨直接压在画面上滚动（Netflix TV 风格的沉浸首页）
            //
            // 取成本地非空值再用：`hero` 是 Compose 状态，`when` 判空之后到真正使用之间
            // 只要有一次重组把 hero 置空，`hero!!` 就是一次 NPE 崩溃。
            val heroNow = hero ?: return@Box
            val heroBackdrop = heroNow.backdrop ?: heroNow.pic
            // 两张全屏遮罩的 Brush 用 remember 固定：以前每次重组都新建两个
            // ShaderBrush，焦点一动就等于往 GC 里丢两个对象，还让 background
            // 这一层的 equals 判定失效、强制重绘（2GB 机器上很贵）。
            val scrimV = remember {
                Brush.verticalGradient(
                    0f to Color(0x5408080A),
                    0.32f to Color(0x9908080A),
                    0.55f to Color(0xE608080A),
                    0.78f to Color(0xFF08080A),
                )
            }
            val scrimH = remember {
                Brush.horizontalGradient(
                    0f to Color(0x8C08080A),
                    0.45f to Color(0x0008080A),
                )
            }
            if (heroBackdrop != null) {
                // 不分设备性能一律按屏幕原生全分辨率解码，保证影视首页全屏背景剧照与海报最清晰。
                val heroRequest = remember(heroBackdrop) {
                    coil.request.ImageRequest.Builder(context)
                        .data(heroBackdrop)
                        .precision(coil.size.Precision.EXACT)
                        .build()
                }
                AsyncImage(
                    model = heroRequest,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(Modifier.fillMaxSize().background(scrimV))
                // 左侧再压一层，hero 的标题和简介压得住亮色海报
                Box(Modifier.fillMaxSize().background(scrimH))
            }
            // 禁用默认 BringIntoView 居中滚动：当 Hero 按钮已在视口内时返回 0f，彻底根治切入影视页自动上浮与顶栏重叠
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
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                item(key = "hero") {
                    val heroBadge = if (dailyPicks.isNotEmpty() || heroNow.parsedTmdbId != null) {
                        "TMDB 今日推荐"
                    } else {
                        "今日推荐"
                    }
                    Hero(
                        item = heroNow,
                        badgeLabel = heroBadge,
                        onOpen = { onOpenItem(heroNow) },
                        onNextPick = if (dailyPicks.size > 1) {
                            {
                                val next = (dailyIndex + 1) % dailyPicks.size
                                dailyIndex = next
                                hero = dailyPicks[next]
                            }
                        } else null,
                        focusRequester = detailFocus,
                        upRequester = categoriesFocus,
                        downRequester = firstPosterFocus,
                        onFocusedHero = {
                            // 锚定 LazyColumn 在 (0, 0) 防止 BringIntoView 将 Hero 顶到导航栏下重叠，
                            // 并确保从下方海报按 ↑ 回到 Hero 时立刻恢复顶部导航栏。
                            NavSignals.updateMediaScrolled(false)
                            ShellChrome.show()
                            if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
                                scope.launch { runCatching { listState.animateScrollToItem(0, 0) } }
                            }
                        },
                    )
                }
                // 引导卡占文档流：在 hero 与「豆瓣热门电影」之间居中，不压标题、不压右上角胶囊。
                // 用**始终注册**的 item 包条件，而不是条件 item —— 首屏数据到手后的重组里
                // 条件 item 不会被重新注册（实测出现过「有海报没提示」）。
                item(key = "subscribe-guide") {
                    if (showSubscribeHint && guideMode == SubscribeGuidePrefs.Mode.INLINE) {
                        SubscribeGuideCard(
                            onSubscribe = onSubscribe,
                            onSwitch = { SubscribeGuidePrefs.choose(SubscribeGuidePrefs.Mode.DIALOG) },
                        )
                    }
                }
                itemsIndexed(rails) { railIndex, rail ->
                    Column {
                        // 轨标题加一条重音竖线，和纯白大字拉开层次
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = Metrics.pagePad(), top = 22.dp, bottom = 12.dp),
                        ) {
                            Box(
                                Modifier
                                    .width(3.dp)
                                    .height(17.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(Palette.Accent),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                rail.title,
                                color = Palette.TextPrimary,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        LazyRow(
                            // 第一排海报按 ↑ 时：若 Hero 已被滚出回收，主动滚回 (0, 0) + 唤出顶栏 + 聚焦「查看详情」
                            modifier = if (railIndex == 0) {
                                Modifier.onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionUp) {
                                        NavSignals.updateMediaScrolled(false)
                                        ShellChrome.show()
                                        scope.launch {
                                            runCatching { listState.animateScrollToItem(0, 0) }
                                            kotlinx.coroutines.delay(60)
                                            runCatching { detailFocus.requestFocus() }
                                        }
                                        true
                                    } else false
                                }
                            } else Modifier,
                            // 让每行的 LazyRow 成为独立的焦点进入点
                            contentPadding = PaddingValues(horizontal = Metrics.pagePad()),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(
                                rail.items,
                                // key 必须**全局唯一**：以前是 `item.id + item.name`，
                                // 而采集站/豆瓣返回的条目里 id 重复、或 id 同时为空字符串
                                // 的情况很常见（同一部片在两个分类、5 个内置站同 id）。
                                // LazyRow 遇到重复 key 会直接抛
                                // `IllegalArgumentException: Key "…" was already used`
                                // —— 这是「切到影视页就闪退」最典型的崩溃。
                                // 加上轨序号 + 下标后永远唯一；下标只作为后缀，
                                // 条目顺序不变时 key 也不变，不会引入额外的重组。
                                key = { index, item -> "$railIndex:$index:${item.id}" },
                            ) { index, item ->
                                val firstOfAll = railIndex == 0 && index == 0
                                PosterCard(
                                    item = item,
                                    onOpen = onOpenItem,
                                    focusRequester = if (firstOfAll) firstPosterFocus else null,
                                    // 第一排往上就是 hero，别让焦点跑回顶栏
                                    upRequester = if (railIndex == 0) detailFocus else null,
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(40.dp)) }
            }
            }
            // 第二种呈现方式：独立弹窗。关掉后本次不再打扰，海报墙保持干净。
            if (showSubscribeHint && guideMode == SubscribeGuidePrefs.Mode.DIALOG && !guideDialogDismissed) {
                SubscribeGuideDialog(
                    onSubscribe = onSubscribe,
                    onSwitchToInline = { SubscribeGuidePrefs.choose(SubscribeGuidePrefs.Mode.INLINE) },
                    onDismiss = { guideDialogDismissed = true },
                )
            }
        }
    }
}

/**
 * hero 只负责文案层（标题 / 评分 / 简介 / 入口按钮）；背景图由外层的全屏
 * 海报统一绘制，这里不再自己画图，避免盖住沉浸背景。
 */
@Composable
private fun Hero(
    item: CmsApi.Item,
    onOpen: () -> Unit,
    badgeLabel: String = "今日推荐",
    onNextPick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    /** 按 ↑ 的目标（右上「分类」pill）。 */
    upRequester: FocusRequester? = null,
    /** 按 ↓ 的目标（第一排第一张海报）。 */
    downRequester: FocusRequester? = null,
    /** Hero 主按钮获得焦点时回调：锚定列表在 (0, 0) 防止上浮重叠并唤出顶栏。 */
    onFocusedHero: () -> Unit = {},
) {
    // 适配用户在电视上通过「设置 → 顶部导航 → 导航栏位置」向下微调顶栏（如小米电视避开过扫描）：
    // Hero 顶部留白必须同步叠加正向 navOffsetY，避免「TMDB 今日推荐 / 片名」与下移后的顶栏重叠。
    val compact = Metrics.compact()
    val navAtBottom = com.aiotvlauncher.ui.shell.TopNavPrefs.navPos.atBottom
    val navExtraTop = if (navAtBottom) 0.dp else com.aiotvlauncher.ui.shell.TopNavPrefs.navOffsetY.coerceAtLeast(0f).dp
    val heroTopPad = if (navAtBottom) (if (compact) 16.dp else 36.dp) else ((if (compact) 68.dp else 112.dp) + navExtraTop)

    Box(Modifier.fillMaxWidth().heightIn(min = (if (compact) 256.dp else 336.dp) + navExtraTop)) {
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(
                    start = Metrics.pagePad(),
                    end = Metrics.pagePad(),
                    top = heroTopPad,
                    bottom = if (compact) 16.dp else 24.dp,
                ),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box(
                Modifier
                    .width(if (compact) 82.dp else 104.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Glass)
            ) {
                AsyncImage(
                    model = item.pic,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Spacer(Modifier.width(if (compact) 12.dp else 22.dp))
            Column(Modifier.weight(1f, fill = false)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x66000000))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(6.dp))
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Palette.Accent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        badgeLabel,
                        color = Palette.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    item.name,
                    color = Palette.TextPrimary,
                    fontSize = if (compact) 22.sp else 34.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = if (compact) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item.rating?.let { rating ->
                        Text(
                            "★ %.1f".format(rating),
                            color = Palette.Warm,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text("  ·  ", color = Palette.TextMuted, fontSize = 12.sp)
                    }
                    listOfNotNull(item.year, item.typeName, item.remarks).forEachIndexed { index, text ->
                        if (index > 0) {
                            Text("  ·  ", color = Palette.TextMuted, fontSize = 12.sp)
                        }
                        Text(text, color = Palette.TextSecondary, fontSize = 12.sp, maxLines = 1)
                    }
                }
                item.desc?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        it,
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 660.dp).fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(if (compact) 10.dp else 14.dp))
                Row(
                    modifier = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FocusableTile(
                        // 显式方向：↑ 回「分类」pill、↓ 直接进第一排海报。
                        // 只靠几何搜索时，↑ 会落到顶栏的搜索放大镜上（用户实测）。
                        modifier = Modifier.focusProperties {
                            if (upRequester != null) up = upRequester
                            if (downRequester != null) down = downRequester
                        },
                        focusRequester = focusRequester,
                        corner = 20.dp,
                        focusedScale = 1.05f,
                        baseColor = Palette.TextPrimary,
                        focusedColor = Palette.TextPrimary,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onFocused = { if (it) onFocusedHero() },
                        onClick = onOpen,
                    ) {
                        Text(
                            "查看详情",
                            color = Palette.Ink,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                        )
                    }
                    if (onNextPick != null) {
                        Spacer(Modifier.width(12.dp))
                        FocusableTile(
                            modifier = Modifier.focusProperties {
                                if (upRequester != null) up = upRequester
                                if (downRequester != null) down = downRequester
                            },
                            corner = 20.dp,
                            focusedScale = 1.05f,
                            baseColor = Color(0x33FFFFFF),
                            focusedColor = Color(0x59FFFFFF),
                            borderColor = Color(0x26FFFFFF),
                            focusedBorderColor = Palette.FocusRing,
                            onFocused = { if (it) onFocusedHero() },
                            onClick = onNextPick,
                        ) {
                            Text(
                                "换一部",
                                color = Palette.TextPrimary,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PosterCard(
    item: CmsApi.Item,
    onOpen: (CmsApi.Item) -> Unit,
    focusRequester: FocusRequester? = null,
    /** 第一排往上回到 hero 的「查看详情」。 */
    upRequester: FocusRequester? = null,
) {
    Column(Modifier.width(POSTER_WIDTH.dp)) {
        FocusableTile(
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties { if (upRequester != null) up = upRequester },
            focusRequester = focusRequester,
            corner = 10.dp,
            focusedScale = 1.07f,
            baseColor = Color.Transparent,
            focusedColor = Color.Transparent,
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusRing,
            onClick = { onOpen(item) },
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .background(Palette.Glass)
            ) {
                AsyncImage(
                    model = item.pic,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                // 海报墙评分角标：配 TMDB 时 rail 来自 Tmdb.loadRail，rating 即 vote_average；
                // 放左上角，避开右下角已有的 remarks（更新至…）角标。
                item.rating?.let { rating ->
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            "★ %.1f".format(rating),
                            color = Palette.Warm,
                            fontSize = 10.sp,
                            maxLines = 1,
                        )
                    }
                }
                item.remarks?.let { remark ->
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(remark, color = Palette.TextPrimary, fontSize = 10.sp, maxLines = 1)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            item.name,
            color = Palette.TextPrimary,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            item.year ?: item.typeName.orEmpty(),
            color = Palette.TextMuted,
            fontSize = 11.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun CenterHint(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.TextSecondary, fontSize = 14.sp)
    }
}

@Composable
private fun SubscribeGuideCard(
    onSubscribe: () -> Unit,
    onSwitch: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Metrics.pagePad(), vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier
                .widthIn(max = 880.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xEE14141A))
                .border(1.dp, Color(0x2AFFFFFF), RoundedCornerShape(18.dp))
                .padding(horizontal = 22.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GuideBadge()
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "还没有订阅源",
                    color = Palette.TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "当前仅展示海报墙。添加 TVBox / FongMi 订阅源后，才能搜索并播放影片。",
                    color = Palette.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
            Spacer(Modifier.width(18.dp))
            GuideButton("添加订阅地址", primary = true, onClick = onSubscribe)
            Spacer(Modifier.width(8.dp))
            GuideButton("改为弹窗", primary = false, onClick = onSwitch)
        }
    }
}

@Composable
private fun SubscribeGuideDialog(
    onSubscribe: () -> Unit,
    onSwitchToInline: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color(0xA6000000)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth(0.68f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xF516161B))
                    .border(1.dp, Color(0x2AFFFFFF), RoundedCornerShape(22.dp))
                    .padding(30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                GuideBadge()
                Spacer(Modifier.height(16.dp))
                Text(
                    "还没有订阅源",
                    color = Palette.TextPrimary,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "当前仅展示海报墙。添加 TVBox / FongMi 订阅源后，才能搜索并播放影片。\n" +
                        "不改也可以继续浏览下面的豆瓣热门内容。",
                    color = Palette.TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuideButton("添加订阅地址", primary = true, onClick = onSubscribe)
                    GuideButton("改为内嵌", primary = false, onClick = onSwitchToInline)
                    GuideButton("我知道了", primary = false, onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun GuideBadge() {
    Box(
        Modifier
            .size(46.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x1A4ADE80)),
        contentAlignment = Alignment.Center,
    ) {
        Text("＋", color = Palette.FocusGreen, fontSize = 24.sp, fontWeight = FontWeight.Light)
    }
}

@Composable
private fun GuideButton(label: String, primary: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 14.dp,
        focusedScale = 1.04f,
        baseColor = if (primary) Palette.TextPrimary else Color(0x1AFFFFFF),
        focusedColor = if (primary) Palette.TextPrimary else Color(0x2E4ADE80),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (primary) Palette.Ink else Palette.TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** 豆瓣两榜造轨：无订阅 / 站点全挂 / 首屏超时都靠它兜底。 */
private suspend fun doubanRails(): List<HomeRail> {
    val (movie, tv) = doubanCharts()
    return listOfNotNull(
        movie.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门电影", it) },
        tv.takeIf { it.isNotEmpty() }?.let { HomeRail("豆瓣热门剧集", it) },
    )
}

/** 电影 / 剧集两榜并行：串行时各约 10s，首屏要白等一倍。 */
private suspend fun doubanCharts(): Pair<List<CmsApi.Item>, List<CmsApi.Item>> = coroutineScope {
    val movie = async(Dispatchers.IO) {
        ignoreErrors { Douban.chart("热门", tv = false, limit = 20) }.orEmpty()
    }
    val tv = async(Dispatchers.IO) {
        ignoreErrors { Douban.chart("热门", tv = true, limit = 20) }.orEmpty()
    }
    movie.await() to tv.await()
}

/**
 * 吞掉网络/解析异常，但**绝不吞 CancellationException**：
 * 否则 [kotlinx.coroutines.withTimeoutOrNull] 到点也拉不停首页协程，
 * 「正在加载首页…」还是会一直挂着。
 */
private suspend fun <T> ignoreErrors(block: suspend () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Throwable) {
    null
}
