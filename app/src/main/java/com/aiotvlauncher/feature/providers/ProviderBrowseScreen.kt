package com.aiotvlauncher.feature.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderPlayback
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.InfoChip
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.PosterCard
import com.aiotvlauncher.ui.components.gridColumns
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

internal data class ProviderBrowseSnapshot(
    val catalogs: List<ProviderCatalog>,
    val catalog: ProviderCatalog?,
    val page: Int,
    val query: String?,
    val entries: List<ProviderEntry>,
    val scrollIndex: Int,
    val scrollOffset: Int,
    val focusedIndex: Int,
)

internal object ProviderBrowseMemory {
    private val map = LinkedHashMap<String, ProviderBrowseSnapshot>()
    fun get(key: String): ProviderBrowseSnapshot? = map[key]
    fun put(key: String, snap: ProviderBrowseSnapshot) {
        if (map.size > 24) map.remove(map.keys.first())
        map[key] = snap
    }
    fun remove(key: String) { map.remove(key) }
}

/**
 * Stremio / 飞牛 / WeBox 脚本源 / Aniyomi / CloudStream / Zangetsu / Spider 共用的片库浏览页。
 * 支持跨页面与进出选集/播放器时记忆原分类、原页码、原列表、原滚动位置与原海报焦点。
 */
@Composable
fun ProviderBrowseScreen(
    provider: SourceProvider,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** 从全局搜索跳进来：直接以这个关键词查一次。 */
    initialQuery: String? = null,
    /**
     * 从全局搜索点中某一条结果：进页面就展开这条，不再让用户在大列表里自己找。
     * 剧集会列选集，电影会直接弹线路选择。
     */
    initialEntry: ProviderEntry? = null,
) {
    val scope = rememberCoroutineScope()
    val saved = remember(provider.key, initialQuery) {
        if (initialQuery != null) null else ProviderBrowseMemory.get(provider.key)
    }
    val restored = saved != null && saved.entries.isNotEmpty()
    var catalogs by remember(provider.key) { mutableStateOf(saved?.catalogs ?: emptyList()) }
    var catalog by remember(provider.key) { mutableStateOf(saved?.catalog) }
    var page by remember(provider.key) { mutableIntStateOf(saved?.page ?: 1) }
    var query by remember(provider.key, initialQuery) { mutableStateOf(initialQuery ?: saved?.query) }
    var entries by remember(provider.key) { mutableStateOf(saved?.entries ?: emptyList()) }
    var loading by remember(provider.key) { mutableStateOf(!restored) }
    var error by remember(provider.key) { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var skipInitialFetch by remember(provider.key, initialQuery) { mutableStateOf(restored) }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (restored) saved!!.scrollIndex else 0,
        initialFirstVisibleItemScrollOffset = if (restored) saved!!.scrollOffset else 0,
    )
    var restoreFocusIndex by remember(provider.key) { mutableIntStateOf(if (restored) saved!!.focusedIndex else -1) }
    var restoreFocusTick by remember { mutableIntStateOf(if (restored && saved!!.focusedIndex >= 0) 1 else 0) }
    val restoreFocusRequester = remember { FocusRequester() }
    /** 空列表时才去探的「为什么空」，null 表示没探到（回落通用文案）。 */
    var diagnosis by remember { mutableStateOf<String?>(null) }

    fun syncMemory(focusIdx: Int = restoreFocusIndex) {
        ProviderBrowseMemory.put(
            provider.key,
            ProviderBrowseSnapshot(
                catalogs = catalogs,
                catalog = catalog,
                page = page,
                query = query,
                entries = entries,
                scrollIndex = gridState.firstVisibleItemIndex,
                scrollOffset = gridState.firstVisibleItemScrollOffset,
                focusedIndex = focusIdx,
            )
        )
    }

    var episodesOf by remember { mutableStateOf<String?>(null) }
    var subEntries by remember { mutableStateOf<List<ProviderEntry>?>(null) }
    var picker by remember { mutableStateOf<Pair<ProviderEntry, List<ProviderStream>>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var searchPanel by remember { mutableStateOf(false) }

    // 订阅收藏表：Aniyomi / CloudStream / Zangetsu / WeBox 脚本源 / Spider / Stremio / 飞牛
    // 所有扩展源海报都支持长按确认键（或长按触屏）收藏/取消收藏，星标实时联动「我的 → 收藏」。
    val shelfFlow = remember { com.aiotvlauncher.data.db.LibraryStore.observeShelf(null) }
    val shelfList = shelfFlow?.collectAsState(initial = emptyList())?.value.orEmpty()
    val favKeys = remember(shelfList) { shelfList.mapTo(HashSet(shelfList.size)) { it.id } }

    fun toggleFavorite(entry: ProviderEntry) {
        if (!com.aiotvlauncher.data.db.LibraryStore.ready()) {
            notice = "本地收藏库未就绪"
            return
        }
        val key = com.aiotvlauncher.data.db.LibraryStore.providerKey(provider.key, entry.id)
        scope.launch {
            if (favKeys.contains(key)) {
                com.aiotvlauncher.data.db.LibraryStore.removeFromShelf(key)
                notice = "已取消收藏：${entry.title}"
            } else {
                com.aiotvlauncher.data.db.LibraryStore.saveProviderEntry(provider.key, entry, provider.label)
                com.aiotvlauncher.data.db.LibraryStore.addToShelf(key, entry.kind)
                notice = "已收藏：${entry.title}"
            }
        }
    }

    LaunchedEffect(provider.key) {
        if (restored && catalogs.isNotEmpty() && catalog != null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        runCatching { provider.catalogs() }
            .onSuccess {
                catalogs = it
                // 默认不要落在「搜索」约定目录上：那一屏没有内容，只有一句
                // 「点上面的搜索输入片名」。优先选第一个真实目录。
                catalog = it.firstOrNull { c -> c.type != "search" } ?: it.firstOrNull()
            }
            .onFailure { e ->
                // 切页/切源会取消旧协程，CancellationException 不是错误。
                // 吞掉它会显示成「加载失败：The coroutine scope left the composition」。
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: "读取目录失败"
            }
        loading = false
    }

    LaunchedEffect(provider.key, catalog?.key, page, query, reloadKey) {
        val cat = catalog ?: return@LaunchedEffect
        if (skipInitialFetch) {
            skipInitialFetch = false
            return@LaunchedEffect
        }
        loading = true
        error = null
        diagnosis = null
        var fetched: List<ProviderEntry>? = null
        runCatching { provider.entries(cat, page, query) }
            .onSuccess {
                fetched = it
                entries = it
                runCatching { gridState.scrollToItem(0) }
                syncMemory(focusIdx = -1)
            }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: "加载失败"
                // 搜索型推送源（网盘推送 / 盘搜）没有「最新」列表，站点不带 wd 就回
                // 「参数错误」。与其让用户对着红字发呆，不如直接把搜索面板拉起来 ——
                // 这才是这类源唯一能用的入口。原因外面还包了一层源名前缀，用 contains。
                if (error!!.contains("搜索型推送源")) {
                    searchPanel = true
                    notice = "该源只支持搜索：请输入关键词"
                }
            }
        loading = false
        // 空列表且不是翻页/搜索：探一次站点的分类接口，把「为什么空」说清楚。
        // 只在第 1 页探，翻到后面空是正常的，没必要多打一次网络。
        if (fetched != null && fetched!!.isEmpty() && query == null && page == 1) {
            diagnosis = runCatching { provider.diagnose() }.getOrNull()
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            kotlinx.coroutines.delay(2600)
            notice = null
        }
    }

    LaunchedEffect(provider.key, catalogs.size) {
        // 连目录都没读出来（homeContent 空/抛异常）时，同样探一次站点分类接口：
        // 「虎斑*4K」就是这种 —— 它的 site 已经跳转到一个空白占位页，什么都没返回。
        if (catalogs.isEmpty()) {
            diagnosis = runCatching { provider.diagnose() }.getOrNull()
        }
    }

    suspend fun fetchStreams(entry: ProviderEntry) {
        loading = true
        val result = runCatching { provider.streams(entry) }
        loading = false
        val streams = result.getOrDefault(emptyList())
        if (streams.isEmpty()) {
            // 别把原因吞掉：扩展没给 url、getVideoList 返回空、宿主 ABI 不匹配
            // 都会走到这里，用户需要看到是哪一种（以前只有一句"没有返回播放地址"）。
            val reason = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
            notice = "「${entry.title}」没有播放地址" + (reason?.let { "：$it" } ?: "")
        } else {
            picker = entry to streams
        }
    }

    fun openEntry(entry: ProviderEntry) {
        scope.launch {
            // 配置中心（网盘扫码登录 / 设置 Cookie / 清除 Cookie）不是影片。
            // spider 的 action(id) 会自己弹原生扫码框并返回空串；以前把它送进
            // streams() 取流，结果永远是「没有播放地址」，账号自然加不上。
            if (provider.isActionPanel) {
                loading = true
                val r = runCatching { provider.performAction(entry) }
                    .fold({ it }, { Result.failure(it) })
                loading = false
                notice = r.getOrNull()
                    ?: "配置动作失败：${r.exceptionOrNull()?.message.orEmpty()}"
                // 扫码需要时间：立刻刷一次，再隔几秒各刷一次，把「未登录」更新成账号名
                reloadKey++
                kotlinx.coroutines.delay(4_000); reloadKey++
                kotlinx.coroutines.delay(12_000); reloadKey++
                return@launch
            }
            if (subEntries != null) {
                fetchStreams(entry)
                return@launch
            }
            loading = true
            val expanded = runCatching { provider.expand(entry) }.getOrDefault(emptyList())
            loading = false
            if (expanded.isNotEmpty()) {
                episodesOf = entry.title
                subEntries = expanded
            } else {
                fetchStreams(entry)
            }
        }
    }

    // 搜索页点中的那一条：进页面直接展开，省掉"再搜一次再翻列表"这一步。
    LaunchedEffect(provider.key, initialEntry) {
        if (initialEntry != null) {
            // 等首屏搜索跑完再展开，否则 loading 会被两边互相覆盖
            kotlinx.coroutines.delay(120)
            openEntry(initialEntry)
        }
    }

    BackHandler(enabled = picker != null || subEntries != null || searchPanel) {
        when {
            picker != null -> picker = null
            searchPanel -> searchPanel = false
            subEntries != null -> {
                subEntries = null
                episodesOf = null
            }
        }
    }

    // 覆盖层（选集/搜索/线路面板）打开时通知外壳收起 Tab 栏；
    // 离开本页时兜底清掉，避免残留导致导航一直藏着。
    val hasOverlay = picker != null || searchPanel || subEntries != null
    androidx.compose.runtime.LaunchedEffect(hasOverlay) {
        com.aiotvlauncher.ui.shell.NavSignals.setOverlay("browse", hasOverlay)
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { com.aiotvlauncher.ui.shell.NavSignals.setOverlay("browse", false) }
    }

    // 影视 Tab 的外壳不给导航留位（海报要铺满），但这一页是列表页，
    // 头部（返回/搜索/刷新）会被浮在最上面的 Tab 栏压住 → 这里自己让位。
    // 恒让位、不做动画追赶：顶栏淡入是即时的，padding 若还要 180ms 才涨上来，
    // 这 180ms 里标题就会压在 Tab 上（关弹层 / 播放器返回时最容易看到）。
    val topPad = com.aiotvlauncher.ui.shell.TopBarInset

    Column(
        modifier
            .fillMaxSize()
            .padding(start = Metrics.pagePad(), end = Metrics.pagePad(), top = topPad, bottom = 20.dp)
    ) {
        // 顶部：返回 + 标题 + 状态
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") {
                ProviderBrowseMemory.remove(provider.key)
                onBack()
            }
            Spacer(Modifier.width(16.dp))
            Text(
                episodesOf ?: provider.label,
                color = Palette.TextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(14.dp))
            if (episodesOf != null) InfoChip("选集", strong = true)
            if (query != null) InfoChip("搜索：$query", strong = true)
            Spacer(Modifier.weight(1f))
            // 搜索入口只保留分页行那一个：头部这个在遥控器焦点顺序里够不到，
            // 两个同名按钮反而让人不知道该点哪个。
            SmallButton("刷新") { reloadKey++ }
        }

        Spacer(Modifier.height(14.dp))

        // 目录胶囊
        if (catalogs.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                catalogs.forEach { cat ->
                    val selected = cat.key == catalog?.key
                    FocusableTile(
                        corner = 20.dp,
                        focusedScale = 1.04f,
                        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
                        focusedColor = if (selected) Palette.TextPrimary else Color(0x33FFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            if (catalog?.key != cat.key) {
                                catalog = cat
                                page = 1
                                subEntries = null
                                episodesOf = null
                            }
                        },
                    ) {
                        Text(
                            cat.name,
                            color = if (selected) Palette.Ink else Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // 翻页条
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    loading -> "加载中…"
                    error != null -> "加载失败：$error"
                    else -> "${entries.size} 个条目 · 第 $page 页"
                },
                color = if (error != null) Palette.Warm else Palette.TextSecondary,
                fontSize = 13.sp,
            )
            Spacer(Modifier.weight(1f))
            // 头部那个「搜索」在遥控器焦点顺序里够不到（按↑会直接跳到顶栏），
            // 这里再放一个——分页这一行是验证过可达的。
            SmallButton(if (query == null) "搜索" else "改搜索") { searchPanel = true }
            Spacer(Modifier.width(8.dp))
            SmallButton("‹ 上一页") {
                if (page > 1) {
                    page--
                    subEntries = null
                }
            }
            Spacer(Modifier.width(8.dp))
            SmallButton("下一页 ›") { page++ }
            if (query != null) {
                Spacer(Modifier.width(8.dp))
                SmallButton("清除搜索") { query = null; page = 1 }
            }
            if (episodesOf != null) {
                Spacer(Modifier.width(8.dp))
                SmallButton("返回片库") {
                    subEntries = null
                    episodesOf = null
                    if (restoreFocusIndex in entries.indices) restoreFocusTick++
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Box(Modifier.fillMaxSize()) {
            val list = subEntries ?: entries
            // 网格列数按内容种类走：影视 7 列、短剧 5 列、B站 4 列（横版封面）、阅读类 6 列。
            // 取目录里第一个条目的 kind；空列表时回落到 catalog.kind。
            val kind = list.firstOrNull()?.kind ?: catalog?.kind ?: MediaKind.VIDEO
            when {
                loading && list.isEmpty() -> Hint("正在读取片库…")
                error != null && list.isEmpty() -> Hint("读取失败：$error")
                list.isEmpty() -> Hint(
                    // 诊断结论优先：它区分了「WAF 拦截 / 域名挂了 / 站点改版 / 真的没内容」，
                    // 比下面这些通用文案有用得多（也是用户唯一能据此决定换站的依据）。
                    diagnosis ?: when {
                        query != null -> "没有匹配「$query」的内容，换个关键词试试"
                        // 5.7.2：区分「真的只有搜索能力」和「没拿到目录信息」。
                        // spider 站本来就能出首页推荐 + 分类海报（homeContent/categoryContent），
                        // 把 catalog == null 一律说成「只能关键词找内容」是误导。
                        catalog == null ->
                            "这个源没有返回首页 / 分类目录。可以点上面的「搜索」按片名找；" +
                                "如果是 spider / jar 站，也可能是运行时没加载它对应的类，" +
                                "去「源设置 → jar 运行时」看加载结果"
                        catalog?.type == "search" ->
                            "这个源是搜索型，只按片名返回内容 —— 点上面的「搜索」输入片名"
                        // spider 站点空列表有两种常见原因：jar 里的类名与站点的 api(csp_Xxx)
                        // 对不上（多仓合并后很常见），或站点本身挂了。原文案只说「刷新」，
                        // 用户会一直点刷新，所以这里把两种可能都说清楚。
                        provider.label.startsWith("Spider") ->
                            "这个采集站没有返回数据：可能是 jar 里没有对应它的 spider 类，" +
                                "或站点本身已失效。换一个站点，或去「源设置 → jar 运行时」看加载结果"
                        else -> "这个目录暂时没有内容，点「刷新」再试一次"
                    }
                )
                else -> {
                    LaunchedEffect(restoreFocusTick, subEntries) {
                        if (subEntries == null && restoreFocusTick > 0 && restoreFocusIndex in entries.indices) {
                            kotlinx.coroutines.delay(90)
                            runCatching { restoreFocusRequester.requestFocus() }
                        }
                    }
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(kind.gridColumns()),
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        itemsIndexed(list, key = { idx, it -> "$idx|" + it.id + "|" + it.title + "|" + (it.extra ?: "") }) { idx, entry ->
                            val canFav = com.aiotvlauncher.data.db.LibraryStore.ready() &&
                                !provider.isActionPanel &&
                                !entry.isEpisode &&
                                subEntries == null &&
                                !entry.id.startsWith("action:")
                            val favKey = com.aiotvlauncher.data.db.LibraryStore.providerKey(provider.key, entry.id)
                            val cardModifier = if (subEntries == null && idx == restoreFocusIndex) {
                                Modifier.focusRequester(restoreFocusRequester)
                            } else {
                                Modifier
                            }
                            Box(cardModifier) {
                                PosterCard(
                                    entry = entry,
                                    width = 150,
                                    subtitle = entry.subtitle,
                                    badge = entry.rating?.let { "★%.1f".format(it) },
                                    favorited = canFav && favKeys.contains(favKey),
                                    onToggleFavorite = if (canFav) { { toggleFavorite(entry) } } else null,
                                    onClick = {
                                        if (subEntries == null) {
                                            restoreFocusIndex = idx
                                            syncMemory(focusIdx = idx)
                                        }
                                        openEntry(entry)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (searchPanel) {
        TextInputPanel(
            title = "在「${provider.label}」里搜索",
            hint = "留空并保存可清除搜索。只有支持 search 参数的目录才会返回结果。",
            label = "关键词",
            initial = query.orEmpty(),
            selectAllOnOpen = true,
            onDismiss = { searchPanel = false },
            onSubmit = { value ->
                query = value.trim().ifBlank { null }
                page = 1
                subEntries = null
                episodesOf = null
                searchPanel = false
            },
        )
    }

    picker?.let { (entry, streams) ->
        StreamPicker(
            title = entry.title,
            streams = streams.sortedByDescending { it.playable },
            onDismiss = { picker = null },
            onPick = { stream ->
                picker = null
                val count = ProviderPlayback.open(
                    entry.title + (entry.subtitle?.let { " · $it" } ?: ""),
                    entry.backdrop,
                    listOf(stream) + streams.filter { it != stream },
                )
                if (count == 0) notice = "这条线路没有可直接播放的地址"
            },
        )
    }

    notice?.let { text ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier
                    .padding(bottom = 28.dp)
                    .background(Color(0xF2141417), androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(text, color = Palette.TextPrimary, fontSize = 13.sp)
            }
        }
    }
}

private fun ProviderEntry.toItem() = CmsApi.Item(
    id = "provider:$id",
    name = title,
    pic = poster,
    remarks = subtitle,
    year = year,
    area = group,
    typeName = null,
    desc = desc,
    lines = emptyList(),
    rating = rating,
    backdrop = backdrop,
)

@Composable
private fun StreamPicker(
    title: String,
    streams: List<ProviderStream>,
    onDismiss: () -> Unit,
    onPick: (ProviderStream) -> Unit,
) {
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(title, streams.size) {
        repeat(4) { attempt ->
            kotlinx.coroutines.delay(if (attempt == 0) 60L else 90L)
            if (runCatching { firstFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
        }
    }

    // 用 Dialog（独立窗口）而不是内容层里的 Box：
    // 内容是画在外壳 Tab 栏下面的，Box 一放大就会被 Tab 栏压住标题和第一行
    // （4.9 截图里"选择播放线路"和"应用/影视/音乐"叠在一起就是这个）。
    // Dialog 自带窗口，天然在所有内容之上，焦点也自动被限制在面板内。
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)), contentAlignment = Alignment.Center) {
        GlassPanel(Modifier.fillMaxWidth(0.94f).widthIn(max = 640.dp), color = Color(0xFF141417)) {
            Column(Modifier.padding(24.dp)) {
                Text("选择播放线路", color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(title, color = Palette.TextSecondary, fontSize = 13.sp, maxLines = 1)
                Spacer(Modifier.height(14.dp))
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(streams.size) { idx ->
                        val stream = streams[idx]
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 10.dp,
                            focusedScale = 1.0f,
                            baseColor = if (stream.playable) Palette.Glass else Color(0x0AFFFFFF),
                            focusedColor = Palette.GlassStrong,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            focusRequester = if (idx == 0) firstFocus else null,
                            onClick = { if (stream.playable) onPick(stream) },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        stream.name,
                                        color = if (stream.playable) Palette.TextPrimary else Palette.TextMuted,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        stream.note ?: stream.url?.substringAfter("://")?.substringBefore('/').orEmpty(),
                                        color = Palette.TextMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                InfoChip(if (stream.playable) stream.tag else "${stream.tag} · 不可直播")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                FocusableTile(
                    corner = 18.dp,
                    focusedScale = 1.04f,
                    baseColor = Palette.Glass,
                    focusedColor = Palette.GlassStrong,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    focusRequester = if (streams.isEmpty()) firstFocus else null,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun Hint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.TextSecondary, fontSize = 14.sp)
    }
}
