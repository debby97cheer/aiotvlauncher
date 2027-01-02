package com.aiotvlauncher.feature.media

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.providers.FnOsProvider
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.providers.SourceProvider
import com.aiotvlauncher.data.spider.SiteIssues
import com.aiotvlauncher.data.spider.SpiderCrashGuard
import com.aiotvlauncher.data.spider.SpiderHub
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tvbox.BuiltinSources
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.TvBoxConfig
import com.aiotvlauncher.data.tvbox.SiteRuntimeKind
import com.aiotvlauncher.data.tvbox.TvBoxSite
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.feature.providers.ProviderBrowseScreen
import com.aiotvlauncher.feature.search.SearchHub
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopBarInset
import com.aiotvlauncher.ui.shell.TopBarPillInset
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed interface MediaRoute {
    data object Home : MediaRoute
    data object Categories : MediaRoute
    data object SiteList : MediaRoute
    data class Browse(val site: TvBoxSite) : MediaRoute
    data class ProviderBrowse(
        val provider: SourceProvider,
        /** 从全局搜索跳进来时要带关键词，进页面直接是这个源的搜索结果。 */
        val initialQuery: String? = null,
        /** 从全局搜索点中的具体条目：进页面直接展开它（剧集列选集 / 电影弹线路）。 */
        val initialEntry: com.aiotvlauncher.data.providers.ProviderEntry? = null,
    ) : MediaRoute
    data class Detail(
        val item: CmsApi.Item,
        val from: MediaRoute,
        /** 「我的」页点条目：搜到片源直接起播，不展示详情界面。 */
        val autoPlay: Boolean = false,
    ) : MediaRoute
    data class PersonWorks(
        val person: CmsApi.Person,
        val from: MediaRoute,
    ) : MediaRoute
}

/**
 * 影视 Tab 的路由栈顶：挂在 App 级对象上，而不是 `remember` 在页面里。
 *
 * 外壳用的是 `Crossfade(selected to searchOpen)`：切 Tab、或者打开全局搜索，
 * 旧的 Tab 内容在淡出结束后就被销毁。如果路由是页面内的 `remember`，回来时
 * 一律回到 Home —— 用户在详情页/站点页按遥控器切了个 Tab，再切回来就被弹回
 * 首页，然后首页又重取一次数据。这就是「每次返回都重新加载」的另一半原因。
 *
 * 放在对象里之后：切 Tab 回来还是原来那一页；返回键照旧逐级出栈回到首页。
 */
object MediaNav {
    internal val holder = mutableStateOf<MediaRoute>(MediaRoute.Home)

    /** 回到首页（换订阅、当前站点消失时用）。 */
    fun reset() {
        holder.value = MediaRoute.Home
    }
}

@Composable
fun MediaScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var route by MediaNav.holder
    var notice by remember { mutableStateOf<String?>(null) }

    /**
     * 当前浏览/详情是不是「从搜索结果点进来的」。
     *
     * 用途：返回时先回搜索结果页，而不是影视首页。之前只有硬件返回键做了这件事，
     * 屏幕左上角的「‹ 返回」按钮直接 `route = Home`，用户点按钮就落到影视页
     * （真机反馈「点开详情返回还是回到影视页」就是这个）。
     */
    var fromSearchFlow by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    // ── 首页焦点链 ────────────────────────────────────────────────
    //
    // 期望层级：顶栏 Tab → 右上「分类 / 源设置」→ hero「查看详情」→ 海报墙。
    //
    // 之前完全交给焦点系统的「几何就近」搜索，于是出现两次串层：
    //  · 焦点在「分类」按 ↓，正下方没有可聚焦元素（hero 文案区底部才有按钮），
    //    系统在整屏里找最近的一个，结果选中了顶栏的「设置」Tab；
    //  · 焦点在 hero 按钮按 ↑，上方最近的是顶栏的搜索放大镜。
    // 用显式 FocusRequester 把这三层串起来，方向键就不再依赖布局猜测。
    val categoriesPillFocus = remember { FocusRequester() }
    val heroDetailFocus = remember { FocusRequester() }

    val config = TvBoxStore.config
    // 路由现在会跨 Tab 存活，因此要自己处理「它指向的站点已经不存在」这种情况：
    // 刷新订阅 / 切内置源后站点表换了，停在旧站点浏览页就是一个必然报错的空壳。
    // 只在配置真的换了（且已经加载出来）时校验，冷启动时 config 还是 null 不动它。
    LaunchedEffect(config) {
        val current = route
        if (config != null && current is MediaRoute.Browse) {
            if (config.sites.none { it.key == current.site.key }) route = MediaRoute.Home
        }
    }
    // 首页海报墙用的站点：走 playSites（订阅直连站限量在前，内置采集站始终兜底）
    val homeSite = remember(config) { TvBoxStore.playSites.firstOrNull() }
    val fnosProvider = remember(ProviderHub.fnosHost, ProviderHub.fnosUser) { FnOsProvider(context) }
    val externalProviders: List<Pair<String, SourceProvider>> = buildList {
        ProviderHub.stremioProviders().forEach { add("Stremio · ${it.label}" to it) }
        if (ProviderHub.hasFnos) add("飞牛影视" to fnosProvider)
        // 采集站与 jar 站并列：两者都是核心路径，没有主备之分。
        com.aiotvlauncher.data.tvbox.CmsSiteHub.providers().forEach {
            add("采集 · ${it.label}" to it)
        }
        SpiderHub.providers().forEach { add("Spider · ${it.label}" to it) }
        com.aiotvlauncher.data.ext.ExtensionHub.providers().forEach {
            add("扩展 · ${it.label}" to it)
        }
        com.aiotvlauncher.data.zangetsu.ZangetsuStore.providers().forEach {
            add("Zangetsu · ${it.label}" to it)
        }
        // WeBox 脚本源：以磁盘为准，设置页里启用的脚本在这里变成可浏览的片源。
        // 与工程其它「内置源」一致，默认空壳不露出，解锁高级模式后才可见
        // （HiddenGate.unlocked 是 Compose state，解锁后本列表自动重组）。
        if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
            com.aiotvlauncher.data.webox.WeboxStore.scripts
                .filter { com.aiotvlauncher.data.webox.WeboxStore.enabled(it) }
                .forEach { add("脚本 · ${it.name}" to com.aiotvlauncher.data.webox.WeboxProvider(it)) }
        }
    }

    // v3.0：导航显隐由外壳按内容消费状态统一计算（详情页常显，播放器打开时才隐藏）

    // 搜索页点结果后跳过来：直接把路由切到详情页
    LaunchedEffect(SearchHub.pending) {
        val direct = SearchHub.autoPlay
        SearchHub.consume()?.let { item ->
            fromSearchFlow = true
            route = MediaRoute.Detail(item, MediaRoute.Home, autoPlay = direct)
        }
    }

    // 全局搜索或「我的 → 收藏」里点「扩展源 / 脚本源」的某一条结果：直开这一条（剧集列选集 / 电影弹线路）
    LaunchedEffect(SearchHub.pendingProviderEntry) {
        val pending = SearchHub.consumeProviderEntry() ?: return@LaunchedEffect
        val (key, entry) = pending
        fun findProvider(k: String): SourceProvider? {
            externalProviders.firstOrNull { (_, p) -> p.key == k }?.second?.let { return it }
            com.aiotvlauncher.data.ext.ExtensionHub.providers().firstOrNull { it.key == k }?.let { return it }
            com.aiotvlauncher.data.zangetsu.ZangetsuStore.providers().firstOrNull { it.key == k }?.let { return it }
            if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
                com.aiotvlauncher.data.webox.WeboxStore.scripts
                    .firstOrNull { com.aiotvlauncher.data.webox.WeboxProvider(it).key == k }
                    ?.let { return com.aiotvlauncher.data.webox.WeboxProvider(it) }
            }
            return null
        }
        var target = findProvider(key)
        if (target == null) {
            // 冷启动刚打开收藏时扩展 dex / Zangetsu / WeBox 可能还在初始化，稍等一次再找
            com.aiotvlauncher.data.ext.ExtensionLoader.init(context)
            com.aiotvlauncher.data.ext.ExtensionLoader.awaitReady(5_000)
            com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(context)
            if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
                com.aiotvlauncher.data.webox.WeboxStore.init(context)
            }
            target = findProvider(key)
        }
        if (target != null) {
            fromSearchFlow = true
            route = MediaRoute.ProviderBrowse(target, initialEntry = entry)
        } else {
            val isScript = key.startsWith("webox:")
            notice = if (isScript && !com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
                "该收藏来自脚本源，请先解锁高级模式后再打开"
            } else {
                "这个扩展源当前不可用（可能已被移除或未启用），去 源设置 / 设置 → 扩展插件 检查"
            }
        }
    }

    // 全局搜索里点「扩展源」结果：带着关键词进那个源的浏览页（它自己会再查一次并列出条目）
    LaunchedEffect(SearchHub.pendingProvider) {
        val pending = SearchHub.consumeProvider() ?: return@LaunchedEffect
        val (key, q) = pending
        val target = externalProviders.firstOrNull { (_, p) -> p.key == key }?.second
        if (target != null) {
            fromSearchFlow = true
            route = MediaRoute.ProviderBrowse(target, initialQuery = q)
        } else {
            notice = "这个扩展源已经不可用了（可能被卸载），去 源设置 → 片源接入 看看"
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2800)
            notice = null
        }
    }

    /**
     * 统一的「后退一步」。硬件返回键和屏幕上那个「‹ 返回」按钮都走这里，
     * 保证两条路径行为一致（以前按钮绕过了搜索返回逻辑）。
     *
     * @param fallback 不是搜索流时退到哪一级
     */
    fun goBack(fallback: MediaRoute) {
        val cur = route
        // 只认「搜索直接打开的那一层」：ProviderBrowse，或 from=Home 的 Detail。
        // 从扩展源再往里点开的详情，先回它自己的上一级，再退才回搜索。
        val searchRoot = cur is MediaRoute.ProviderBrowse ||
            (cur is MediaRoute.Detail && cur.from == MediaRoute.Home)
        if (fromSearchFlow && searchRoot &&
            com.aiotvlauncher.feature.search.SearchReturnHub.consume()
        ) {
            fromSearchFlow = false
            // 搜索页是盖在最上层的独立视图，这里把底下这层收回首页即可；
            // 用户关掉搜索（或再选一条别的结果）时不会看到残留的详情页。
            route = MediaRoute.Home
            return
        }
        if (fallback == MediaRoute.Home) fromSearchFlow = false
        route = fallback
    }

    // 播放器盖在上面时让出返回键
    BackHandler(enabled = route !is MediaRoute.Home && PlaybackHub.request == null) {
        val next = when (val current = route) {
            is MediaRoute.Detail -> current.from
            is MediaRoute.PersonWorks -> current.from
            is MediaRoute.Browse -> {
                SiteBrowseMemory.remove(current.site.key)
                MediaRoute.Home
            }
            is MediaRoute.ProviderBrowse -> {
                com.aiotvlauncher.feature.providers.ProviderBrowseMemory.remove(current.provider.key)
                MediaRoute.Home
            }
            MediaRoute.Categories -> {
                CategoryBrowseMemory.clear()
                MediaRoute.Home
            }
            MediaRoute.SiteList -> MediaRoute.Home
            MediaRoute.Home -> MediaRoute.Home
        }
        goBack(next)
    }

    // 影视 Tab 的首页是「海报铺满」的沉浸布局，外壳刻意不对 MEDIA 做导航让位，
    // 所以带自己标题行的二级页（分类 / 站点 / 站点浏览）必须自己让出顶栏浮层的高度。
    //
    // 5.4.5 这里用的是 animateDpAsState(topBarVisible ? 84dp : 18dp, tween(180))：
    // 顶栏 AnimatedVisibility 的淡入是即时的，padding 却要 180ms 才涨上来，
    // 于是「播放器返回 / 关掉弹层 / 切 Tab」后那 180ms 里标题行与 Tab 胶囊重叠。
    // 现在恒让位，隐藏时只多留空白，不再有追赶窗口。
    val navExtraTop = if (com.aiotvlauncher.ui.shell.TopNavPrefs.navPos.atBottom) {
        0.dp
    } else {
        com.aiotvlauncher.ui.shell.TopNavPrefs.navOffsetY.coerceAtLeast(0f).dp
    }
    val mediaTopPad = TopBarInset + navExtraTop

    Box(modifier.fillMaxSize()) {
        when (val current = route) {
            MediaRoute.Home -> Box(Modifier.fillMaxSize()) {
                HomeScreen(
                    config = config,
                    site = homeSite,
                    onOpenItem = { item -> route = MediaRoute.Detail(item, MediaRoute.Home) },
                    onOpenSites = { route = MediaRoute.SiteList },
                    onSubscribe = { SubscribeHub.open() },
                    heroDetailFocus = heroDetailFocus,
                    // 顶栏隐藏时「分类」按钮不在组合里，此时不要把它设成 ↑ 的目标，
                    // 否则 FocusRequester 指向一个已脱离的节点，按键会像没反应。
                    categoriesFocus = categoriesPillFocus.takeIf { ShellChrome.topBarVisible },
                )
                AnimatedVisibility(
                    visible = ShellChrome.topBarVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = TopBarPillInset + navExtraTop, end = com.aiotvlauncher.ui.theme.Metrics.pagePad()),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        // 分类页里的豆瓣榜单不需要订阅，所以「分类」入口一直给：
                        // 没订阅时也能进去看豆瓣海报（5.7.2）。
                        EntryPill(
                            label = "分类",
                            requester = categoriesPillFocus,
                            downTarget = heroDetailFocus,
                        ) { route = MediaRoute.Categories }
                        EntryPill(
                            label = "源设置",
                            showDot = true,
                            downTarget = heroDetailFocus,
                        ) { menuOpen = true }
                    }
                }
            }

            MediaRoute.Categories -> Box(Modifier.fillMaxSize().padding(top = mediaTopPad)) {
                CategoryPage(
                    enabled = TvBoxStore.hasSources,
                    site = homeSite,
                    onBack = { goBack(MediaRoute.Home) },
                    onOpenItem = { item -> route = MediaRoute.Detail(item, MediaRoute.Categories) },
                )
            }

            MediaRoute.SiteList -> Box(Modifier.fillMaxSize().padding(top = mediaTopPad)) {
                SiteListPage(
                config = config,
                onBack = { goBack(MediaRoute.Home) },
                onOpenSite = { site ->
                    if (site.isDirect) {
                        route = MediaRoute.Browse(site)
                    } else {
                        // 卡片标签、点击结果、报错文案共用 describeRuntime 一个函数，
                        // 所以「看到什么」和「点下去发生什么」永远不会互相矛盾。
                        when (val rt = describeRuntime(site)) {
                            is SiteRuntime.Ready -> route = MediaRoute.ProviderBrowse(rt.provider)
                            is SiteRuntime.Missing ->
                                notice = "「${site.name}」${rt.reason} → ${rt.actionable}"
                            SiteRuntime.Direct -> route = MediaRoute.Browse(site)
                        }
                    }
                },
                )
            }

            is MediaRoute.Browse -> Box(Modifier.fillMaxSize().padding(top = mediaTopPad)) {
                SiteBrowseScreen(
                    site = current.site,
                    onBack = { goBack(MediaRoute.Home) },
                    onOpenItem = { item -> route = MediaRoute.Detail(item, MediaRoute.Browse(current.site)) },
                )
            }

            // ProviderBrowseScreen 自己按 TopBarInset 让位，外层不再叠加 18dp
            // （以前两层加起来 102dp，且各自读 topBarVisible 动画，时序不一致）。
            is MediaRoute.ProviderBrowse -> Box(Modifier.fillMaxSize()) {
                ProviderBrowseScreen(
                    provider = current.provider,
                    initialQuery = current.initialQuery,
                    initialEntry = current.initialEntry,
                    onBack = { goBack(MediaRoute.Home) },
                )
            }

            // 详情页是全屏剧照，不吃顶栏的 padding——顶栏浮在画面上
            is MediaRoute.Detail -> DetailScreen(
                seed = current.item,
                autoPlay = current.autoPlay,
                onBack = { goBack(current.from) },
                onOpenPerson = { person -> route = MediaRoute.PersonWorks(person, current) },
            )

            is MediaRoute.PersonWorks -> Box(Modifier.fillMaxSize().padding(top = mediaTopPad)) {
                PersonWorksScreen(
                    person = current.person,
                    onBack = { goBack(current.from) },
                    onOpenItem = { item -> route = MediaRoute.Detail(item, current) },
                )
            }
        }

        if (menuOpen) {
            SourceMenu(
                config = config,
                providers = externalProviders,
                onOpenProvider = { provider ->
                    menuOpen = false
                    route = MediaRoute.ProviderBrowse(provider)
                },
                onProviderSettings = {
                    menuOpen = false
                    com.aiotvlauncher.ui.shell.AppNav.goSettings("片源接入")
                },
                onDismiss = { menuOpen = false },
                onSites = {
                    menuOpen = false
                    route = MediaRoute.SiteList
                },
                onJarRuntime = {
                    menuOpen = false
                    JarRuntimeHub.open()
                },
                onSubscribe = {
                    menuOpen = false
                    SubscribeHub.open()
                },
                onRefresh = {
                    menuOpen = false
                    if (TvBoxStore.subs.isEmpty()) {
                        notice = "还没有添加订阅源，请先添加订阅地址"
                    } else {
                        scope.launch {
                            // 订阅换了，首页快照就作废：否则用户点了「刷新订阅」，
                            // 回到首页还是上一份海报（缓存导致的假刷新）。
                            val ok = TvBoxStore.refresh(context)
                            if (ok && !com.aiotvlauncher.data.tmdb.Tmdb.hasKey()) MediaHomeCache.invalidate()
                            notice = if (ok) "订阅已刷新" else (TvBoxStore.error ?: "刷新失败")
                        }
                    }
                },
                onBuiltin = {
                    menuOpen = false
                    SubscribeHub.open(add = true)
                },
            )
        }

        notice?.let { NoticeBanner(it) }
    }
}

/** 影视页右上角的悬浮入口：分类、源设置。原来那排按钮都收进了源设置里。 */
@Composable
private fun EntryPill(
    label: String,
    showDot: Boolean = false,
    modifier: Modifier = Modifier,
    /** 外壳持有的焦点入口：按 ↑ 从内容区回来时直接落到这里。 */
    requester: FocusRequester? = null,
    /**
     * 按 ↓ 的去处。固定指向 hero 的「查看详情」，让「分类 → 详情 → 海报墙」
     * 这条链逐层下移，而不是被几何搜索带去顶栏的「设置」Tab。
     */
    downTarget: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier
            .let { if (requester != null) it.focusRequester(requester) else it }
            .focusProperties { if (downTarget != null) down = downTarget },
        corner = 20.dp,
        focusedScale = 1.05f,
        baseColor = Color(0x73000000),
        focusedColor = Color(0xCC141417),
        borderColor = Color(0x1FFFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showDot) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(3.dp))
                        .background(Palette.TextSecondary)
                        .padding(3.dp)
                ) {}
                Spacer(Modifier.width(9.dp))
            }
            Text(label, color = Palette.TextPrimary, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SourceMenu(
    config: TvBoxConfig?,
    providers: List<Pair<String, SourceProvider>>,
    onOpenProvider: (SourceProvider) -> Unit,
    onProviderSettings: () -> Unit,
    onDismiss: () -> Unit,
    onSites: () -> Unit,
    onJarRuntime: () -> Unit,
    onSubscribe: () -> Unit,
    onRefresh: () -> Unit,
    onBuiltin: () -> Unit,
) {
    BackHandler { onDismiss() }
    com.aiotvlauncher.ui.shell.OverlaySignal("media-source-menu")
    val firstFocus = remember { FocusRequester() }
    // 窄屏面板是可滚动的：请求首个 chip 焦点会触发 bringIntoView，把标题顶出视口。
    // 手机本来就是触摸操作，不需要抢焦点；电视（面板不滚）保持原来的遥控器落点。
    val touchLayout = com.aiotvlauncher.ui.theme.Metrics.compact()
    LaunchedEffect(Unit) {
        if (touchLayout) return@LaunchedEffect
        delay(60)
        runCatching { firstFocus.requestFocus() }
    }

    // ── 外部片源分类 ────────────────────────────────────────────────────
    //
    // 以前这里是一个平铺的长列表：装十几个扩展之后「源设置」变成一屏要滑很久的
    // 名单，而用户只是想找某个扩展。现在按**来源**分桶（采集站 / jar 站点 /
    // Aniyomi 扩展 / CloudStream 扩展 / …），先用一个分类胶囊把范围缩到 3-5 条，
    // 再用三列网格一次看全，不需要滚动。
    val buckets = remember(providers) {
        providers.groupBy { groupOfSource(it.second.key) }
    }
    val groupOrder = remember(buckets) {
        SOURCE_GROUP_ORDER.filter { buckets.containsKey(it) } +
            buckets.keys.filter { it !in SOURCE_GROUP_ORDER }.sorted()
    }
    // 默认落在第一个分类上（不是"全部"）：源多的机器上，"全部"仍然是长列表
    var picked by remember(buckets) { mutableStateOf(groupOrder.firstOrNull()) }
    val shown = buckets[picked].orEmpty()

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // 遮罩是面板的**兄弟节点**（不能当父节点）：点击空白关闭，但不会拦到
        // 面板内部的滚动 / 点击。以前把 detectTapGestures 挂在最外层 Box 上，
        // 又在面板上再挂一层"吞点击"，结果窄屏里 verticalScroll 完全收不到拖动。
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        )
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            // 走全 App 统一分档（5.7.16）：以前这里自己判 maxWidth < 600.dp，
            // 用户在设置里强制「手机/电视界面」时弹窗不会跟着变。
            // 真手机（≤420dp）仍是整宽；电视上强制手机模式则收成 420dp 居中窄面板，
            // 避免 960dp 宽上拉出一个"巨型手机弹窗"。
            val compact = com.aiotvlauncher.ui.theme.Metrics.compact()
            val panelWidth = if (compact) maxWidth.coerceAtMost(420.dp)
            else maxWidth.coerceAtMost(900.dp)
            val columns = if (compact) 2 else 3
                GlassPanel(
                    Modifier
                        .width(panelWidth)
                        .heightIn(max = maxHeight),
                    corner = 20.dp,
                color = Color(0xFF141417),
                borderColor = Color(0x1FFFFFFF),
            ) {
                // 窄屏（手机横屏 / 分屏，高度常常只有 200–400dp）：
                // 上面标题、两行操作、分类胶囊加起来就快占满，片源网格会被直接裁掉。
                // 所以窄屏让整块面板可纵向滚动，网格改固定高度（仍可独立滚动）；
                // 电视保持原样 —— 外层不滚，只有网格 weight(1f) 滚动。
                Column(
                    Modifier
                        .then(
                            if (compact) Modifier.fillMaxWidth().heightIn(max = this@BoxWithConstraints.maxHeight - 32.dp)
                            else Modifier.fillMaxSize()
                        )
                        .padding(if (compact) 16.dp else 22.dp)
                        .then(if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "源设置",
                                color = Palette.TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                config?.let { "${it.sites.size} 个站点 · ${it.directSites.size} 个可直连" }
                                    ?: "还没有订阅源",
                                color = Palette.TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                        SmallButton("关闭") { onDismiss() }
                    }

                    Spacer(Modifier.height(14.dp))

                    // ── 订阅与运行时 ──
                    // 两行三列：比竖排列表短一半，遥控器横着扫两下就到手
                    val actions = buildList {
                        add("站点列表" to onSites)
                        add("刷新订阅" to onRefresh)
                        add("订阅地址" to onSubscribe)
                        add("jar 运行时" to onJarRuntime)
                        add("片源接入" to onProviderSettings)
                    }
                    // 手机竖屏列数降一档：360dp 下三列每格只剩 ~100dp，
                    // 「使用内置源」这种 5 字标签会挤到边上。
                    val actionCols = if (compact) 2 else 3
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        actions.chunked(actionCols).forEachIndexed { rowIndex, row ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                row.forEachIndexed { i, (label, action) ->
                                    ActionChip(
                                        label = label,
                                        requester = if (rowIndex == 0 && i == 0) firstFocus else null,
                                        modifier = Modifier.weight(1f),
                                    ) { action() }
                                }
                                // 补齐最后一行的空位，避免 chip 被拉宽
                                repeat(actionCols - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    Text(
                        "外部片源（${providers.size}）" +
                            if (SpiderLoader.isLoaded) " · Spider 运行时已加载" else "",
                        color = Palette.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))

                    if (providers.isEmpty()) {
                        MenuRow("（还没有外部片源）") { onProviderSettings() }
                    } else {
                        // ── 分类胶囊 ──
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            groupOrder.forEach { group ->
                                GroupChip(
                                    label = "$group ${buckets[group].orEmpty().size}",
                                    selected = group == picked,
                                ) { picked = group }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        // ── 三列网格：一屏内看完一个分类 ──
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columns),
                            modifier = if (compact) Modifier.fillMaxWidth().height(240.dp)
                            else Modifier.weight(1f).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(shown, key = { it.second.key + it.first }) { (label, provider) ->
                                FocusableTile(
                                    modifier = Modifier.fillMaxWidth(),
                                    corner = 10.dp,
                                    focusedScale = 1.02f,
                                    baseColor = Palette.Glass,
                                    focusedColor = Palette.GlassStrong,
                                    borderColor = Color.Transparent,
                                    focusedBorderColor = Palette.FocusRing,
                                    onClick = { onOpenProvider(provider) },
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(11.dp)) {
                                        Text(
                                            label.substringAfter(" · "),
                                            color = Palette.TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            groupTag(provider.key),
                                            color = Palette.TextMuted,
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
        }
    }
}

/** 外部片源的一级分类顺序（订阅类在前，扩展类按生态排）。 */
private val SOURCE_GROUP_ORDER = listOf(
    "101Movies",
    "采集站",
    "jar 站点",
    "Aniyomi 扩展",
    "CloudStream 扩展",
    "其它扩展",
    "Stremio",
    "飞牛影视",
    "Zangetsu",
    "脚本源",
)

/**
 * 按 provider.key 归类。
 *
 * 用 key 前缀而不是 label：label 是给人看的（"Spider · 某某"），可能被改文案，
 * 而 key 是各处 provider 自己声明的稳定标识（见各实现里的 `override val key`）。
 */
private fun groupOfSource(key: String): String = when {
    key.startsWith("aniyomi:") -> "Aniyomi 扩展"
    key.startsWith("cloudstream:") -> "CloudStream 扩展"
    key.startsWith("ext:") -> "其它扩展"
    key.startsWith("spider:") -> "jar 站点"
    key.startsWith("stremio:") -> "Stremio"
    key.startsWith("zg:") -> "Zangetsu"
    key.startsWith("webox:") -> "脚本源"
    key == "fnos" -> "飞牛影视"
    else -> "采集站"
}

/** 片源卡片上的小标签：说明它来自哪个生态。 */
private fun groupTag(key: String): String = when {
    key.startsWith("aniyomi:") -> "Aniyomi · APK 扩展"
    key.startsWith("cloudstream:") -> "CloudStream · APK 扩展"
    key.startsWith("ext:") -> "扩展（其它 ABI）"
    key.startsWith("spider:") -> "jar 运行时 · Spider"
    key.startsWith("stremio:") -> "Stremio 插件"
    key.startsWith("zg:") -> "Zangetsu JS 源"
    key.startsWith("webox:") -> "WeBox · JS 脚本源"
    key == "fnos" -> "局域网 NAS"
    else -> "采集接口 · 直接 HTTP"
}

/** 动作芯片：源设置顶部那排入口。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ActionChip(
    label: String,
    requester: FocusRequester? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier
            .let { if (requester != null) it.focusRequester(requester) else it },
        corner = 10.dp,
        focusedScale = 1.0f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Palette.TextPrimary,
            fontSize = 13.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
        )
    }
}

/** 分类胶囊：选中态用强调色描边，触摸和遥控器都能用。 */
@Composable
private fun GroupChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 999.dp,
        focusedScale = 1.0f,
        baseColor = if (selected) Palette.AccentSoft else Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Accent else Palette.TextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MenuRow(
    label: String,
    requester: FocusRequester? = null,
    isFirst: Boolean = false,
    isLast: Boolean = false,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .let { if (requester != null) it.focusRequester(requester) else it }
            // 浮层里不让焦点跑出去
            .focusProperties {
                left = FocusRequester.Cancel
                right = FocusRequester.Cancel
                if (isFirst) up = FocusRequester.Cancel
                if (isLast) down = FocusRequester.Cancel
            },
        corner = 10.dp,
        focusedScale = 1.0f,
        baseColor = Color.Transparent,
        focusedColor = Color(0x26FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Palette.TextPrimary,
            fontSize = 14.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

// ═══════════════ 运行时站点状态：卡片标签与点击共用同一套匹配 ═══════════════

/**
 * 一个站点当前的运行时状态。
 *
 * 为什么是**三态**而不是「能用 / 不能用」：把「还没加载运行时」和
 * 「运行时已加载但这站的实现不在包里」混成一句「未加载」，会把人引向错误的处置 ——
 * 前者点一下加载就好，后者再怎么点也不会出现这个类，只能换 jar。
 */
private sealed class SiteRuntime {
    /** 采集站：纯 HTTP 接口，直接浏览。 */
    object Direct : SiteRuntime()

    data class Ready(val provider: SourceProvider, val note: String, val issue: String? = null) : SiteRuntime()

    data class Missing(
        val reason: String,
        val actionable: String,
        val short: String = reason,
    ) : SiteRuntime()
}

/** 卡片标签、点击行为、报错文案的唯一真源。 */
private fun describeRuntime(site: TvBoxSite): SiteRuntime = when (site.runtime) {
    SiteRuntimeKind.CMS -> SiteRuntime.Direct

    SiteRuntimeKind.JAR -> when (val r = SpiderHub.resolve(site)) {
        // issue：这个站上次真实调用失败的原因（见 SiteIssues）。类对上了不等于能用，
        // 卡片上先把它标出来，用户不用点进去才发现「接口返回 0 字节」。
        is SpiderHub.Resolution.Ready ->
            SiteRuntime.Ready(r.provider, r.className, SiteIssues.shortOf(site.key))
        is SpiderHub.Resolution.Missing -> SiteRuntime.Missing(r.reason, r.actionable, r.short)
    }

    // 脚本源：本版本不执行。这里必须给一句「能照做」的话，否则用户会以为
    // 是订阅坏了，反复去改配置——其实订阅是对的，只是本机不跑脚本。
    SiteRuntimeKind.JS, SiteRuntimeKind.PY, SiteRuntimeKind.PHP -> SiteRuntime.Missing(
        reason = "${site.runtime.label} 脚本源在本版本不执行（api=${site.api.take(48)}）。" +
            "与影视页切换数据源无关：这是本机没有 drpy2/QuickJS 规则运行时的能力边界。" +
            "参考 aimimang 的实现，type:3 的 JS 规则需要 QuickJS + drpy2 + cheerio 运行时，" +
            "加密 JAR 源还需要 Android ART + ARM 指令，本端不具备。",
        actionable = "可操作的做法：若该站同时提供苹果CMS 采集接口（api.php/provide/vod），" +
            "把采集地址作为一条新站点填进订阅即可直接使用；" +
            "或改用 jar 站/采集站。脚本源不会被静默跳过，也不会影响其它源。",
        short = "不支持脚本源",
    )

    SiteRuntimeKind.UNKNOWN -> SiteRuntime.Missing(
        reason = "这个站点的 api 形态认不出来（api=${site.api.take(40)}），既不是采集接口也不是类名。",
        actionable = "检查订阅里这条站点是否写完整；或换一个声明规范的订阅。",
        short = "源类型未知",
    )
}

/**
 * 站点列表的展示顺序：能用的（采集站 + jar 已就绪）在前，其余在后。
 *
 * 返回的 `Pair.first` 是**订阅里的原始下标**，只用于 LazyGrid 的 key —— 重排之后
 * 位置会变，但每一张卡片的身份不变，焦点和图片缓存都还能复用。
 *
 * 为什么用 `forEachIndexed` + 两个 ArrayList 而不是 `sortedBy { 0/1 }`：
 * `sortedBy` 虽然也是稳定排序，但会给每个元素算一次键，等于把 describeRuntime
 * 调两遍（Ready 分支还会构造 SpiderProvider）。分组只算一遍。
 */
private fun sortSitesByRuntime(sites: List<TvBoxSite>): List<Pair<Int, TvBoxSite>> {
    val usable = ArrayList<Pair<Int, TvBoxSite>>(sites.size)
    val unusable = ArrayList<Pair<Int, TvBoxSite>>()
    sites.forEachIndexed { origin, site ->
        // Missing 就是「点不进去 / 点进去也没用」的那一类，统一沉底
        if (describeRuntime(site) is SiteRuntime.Missing) {
            unusable += origin to site
        } else {
            usable += origin to site
        }
    }
    return usable + unusable
}

@Composable
private fun SiteListPage(
    config: TvBoxConfig?,
    onBack: () -> Unit,
    onOpenSite: (TvBoxSite) -> Unit,
) {
    // describeRuntime 内部读运行时 state：jar/js/扩展加载完成后本页会重组，标签随之刷新
    Column(Modifier.fillMaxSize().padding(horizontal = com.aiotvlauncher.ui.theme.Metrics.pagePad())) {        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SmallButton("‹ 返回") { onBack() }
            Spacer(Modifier.width(16.dp))
            Text("站点", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(16.dp))
            if (config != null) {
                InfoChip("${config.sites.size} 个")
                Spacer(Modifier.width(8.dp))
                // 采集与 jar 并列展示：这是「两类源同等核心」在界面上最直接的证据。
                InfoChip("${config.directSites.size} 采集", strong = true)
                Spacer(Modifier.width(8.dp))
                InfoChip("${config.jarSites.size} jar")
                if (config.scriptSites.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    InfoChip("${config.scriptSites.size} 脚本·不执行")
                }
                Spacer(Modifier.width(8.dp))
                // 只统计 jar 站点：这几个数字直接回答「到底哪些站真的能用」。
                // matchSummary 要把所有 jar 站点逐个 resolve 一遍，不能每帧算：
                // 只在运行时类集合或配置变化时重算。
                val summary = androidx.compose.runtime.remember(
                    SpiderLoader.handles,
                    config,
                ) { SpiderHub.matchSummary() }
                InfoChip(summary)
            }
            Spacer(Modifier.weight(1f))
            SmallButton("订阅管理") { SubscribeHub.open() }
        }

        // 卡片第二行是**状态**，不是类型说明：type 1/3/4 站点要先加载 dex 化的
        // spider.jar（或 JS / 扩展）才有对应片源。标签读的是当前 provider 列表，
        // 加载成功会变成「运行时已就绪」，不再是永远写着「需 jar 运行时」。
        if (config != null) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "采集站直接走 HTTP 接口，点进去就能看；jar 站靠 spider.jar 里的类取数据，" +
                        "「已就绪」才点得动；api 指向 .js/.py/.php 的站点不执行（本版本已停用脚本运行时）。" +
                        "「上次打不开：…」= 这个站的类对上了，但上次真实请求失败过" +
                        "（多为订阅缺 ext、域名失效、站点开了浏览器验证），换站或补配置才有用。" +
                        "「站点缺类名」= 订阅没写明该用哪个 spider 类（配置缺字段，不是 App 故障）；" +
                        "「jar 无某类」= 当前包里没有该站的实现，换 jar 才有用，点「加载」多少次都一样。" +
                        "jar 地址在「源设置 → jar 运行时」配置，会自动加载并合并多个仓的类。" +
                        "列表按状态排序：能用（采集 / 已就绪）的排前面，其余排在后面，同类里保持订阅原顺序。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                SmallButton("jar 运行时") { JarRuntimeHub.open() }
            }
        }

        if (config == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                FocusableTile(
                    corner = 20.dp,
                    focusedScale = 1.04f,
                    baseColor = Palette.TextPrimary,
                    focusedColor = Palette.TextPrimary,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = { SubscribeHub.open() },
                ) {
                    Text(
                        "添加订阅地址",
                        color = Palette.Ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                    )
                }
            }
            return
        }

        // ── 排序：能用的在前 ────────────────────────────────────────────
        //
        // 原来按订阅原顺序平铺，260 个站点里「已就绪」和「不支持脚本源」交错排，
        // 想找一个能点的站得在成片的灰卡片里翻。现在分两组：
        //   A 组：采集站（可直接浏览）+ jar 站（已就绪）
        //   B 组：其余（未加载 / 缺类名 / jar 无此类 / 脚本源 / 已禁用 / 未知）
        // 组内**保持订阅原顺序**（稳定排序，不按字母也不按数量重排），
        // 这样「已就绪」之间的相对位置和用户上次记住的一致。
        //
        // describeRuntime 要把每个 jar 站 resolve 一遍（类表查名字），不能每帧算：
        // 只在配置换了、jar 类表变了、崩溃守卫的禁用名单变了时重排。
        val orderedSites = androidx.compose.runtime.remember(
            config,
            SpiderLoader.handles,
            SpiderCrashGuard.revision,
            // 站点失败记忆变了（第一次打开某个站失败 / 之后成功）要重排并刷新标签
            SiteIssues.revision,
        ) { sortSitesByRuntime(config.sites) }

        LazyVerticalGrid(
            // 手机竖屏放 5 列只剩 50dp/张，触摸热区太小；降成 3 列
            columns = GridCells.Fixed(com.aiotvlauncher.ui.theme.Metrics.columns(tv = 5, phone = 3)),
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 订阅里的 site key 重复是常态（很多源同一份配置抄来抄去），
            // 裸用 site.key 当 key 会直接抛 "Key … was already used" 把页面崩掉。
            // key 里带的是**订阅里的原始下标**而不是排序后的位置：
            // jar 加载完成后整表会重排，用排位当 key 会让所有卡片重建、焦点丢失。
            items(orderedSites, key = { (origin, site) -> "$origin:${site.key}" }) { (_, site) ->
                // 三态：可直接浏览 / 运行时已就绪 / 配不上运行时（未加载 or 包里没这个类）。
                // 5.5.0 之前按顺序把站点铺到已加载的类上，289 个站点配 2 个类也全显示
                // 「已就绪」，点进去全是空列表 —— 那是在骗自己。
                val runtime = describeRuntime(site)
                val ready = runtime is SiteRuntime.Ready
                // 「类对上了但上次打不开」用暖色，和真正干净的「已就绪」区分开：
                // 这两件事的处置完全不同（前者换站或补配置，后者直接点）。
                val troubled = (runtime as? SiteRuntime.Ready)?.issue != null
                val accent = when (runtime) {
                    SiteRuntime.Direct -> Palette.TextPrimary
                    is SiteRuntime.Ready -> if (troubled) Palette.Warm else Palette.Accent
                    is SiteRuntime.Missing -> Palette.TextMuted
                }
                val status = when (runtime) {
                    SiteRuntime.Direct -> "可直接浏览"
                    is SiteRuntime.Ready -> runtime.issue?.let { "上次打不开：$it" }
                        ?: "${site.kindLabel} 已就绪 · ${runtime.note}"
                    // 完整原因太长，卡片只放短版；点进去的提示里才是全文 + 怎么处理
                    is SiteRuntime.Missing -> runtime.short
                }
                FocusableTile(
                    modifier = Modifier.fillMaxWidth(),
                    corner = 14.dp,
                    focusedScale = 1.05f,
                    baseColor = Palette.Glass,
                    focusedColor = Palette.GlassStrong,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = { onOpenSite(site) },
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(accent.copy(alpha = 0.14f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(site.kindLabel, color = accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.weight(1f))
                            if (site.searchable) {
                                Text("可搜", color = Palette.TextMuted, fontSize = 10.sp)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            site.name,
                            color = Palette.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            status,
                            color = if (ready) accent else Palette.TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun InfoChip(text: String, strong: Boolean = false) {
    val color = if (strong) Palette.TextPrimary else Palette.TextSecondary
    Box(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0x14FFFFFF))
            .padding(horizontal = 12.dp, vertical = 5.dp)
    ) {
        Text(text, color = color, fontSize = 12.sp)
    }
}

@Composable
internal fun SmallButton(
    label: String,
    /**
     * false = 灰掉但**仍然可聚焦**。
     *
     * 为什么不做成"移出焦点树"：扩展列表里「安装」按下后按钮文案会变成「安装中…」，
     * 如果这时把按钮换成一段 Text，焦点目标就从组合里消失，系统会把焦点甩给
     * 别的地方（用户实测：有时跳到「关于与赞助」，有时跳到搜索放大镜）。
     * 保持同一个可聚焦节点、只改文案与颜色，焦点就稳稳留在原地。
     */
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 10.dp,
        focusedScale = 1.04f,
        baseColor = if (enabled) Palette.Glass else Color(0x0DFFFFFF),
        focusedColor = if (enabled) Palette.GlassStrong else Color(0x1AFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = { if (enabled) onClick() },
    ) {
        Text(
            label,
            color = if (enabled) Palette.TextPrimary else Palette.TextMuted,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun NoticeBanner(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .padding(bottom = 34.dp)
                // 窄屏 + 长文案（比如「当前 jar 里没有 Xxx（已加载：…）→ 换一个 …」）
                // 会把 banner 撑到屏幕外：给个上限让它换行，而不是横向溢出。
                .widthIn(max = 1400.dp)
                .padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xF2141417))
                .padding(horizontal = 18.dp, vertical = 10.dp)
        ) {
            Text(
                text,
                color = Palette.TextPrimary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ═════════════════════ jar 运行时（不受高级模式解锁状态影响） ═════════════════════

/**
 * jar 运行时配置浮层的开合状态（和 SubscribeHub 一样是 App 级）。
 *
 * 之所以不塞进「设置 → 片源接入」：那一整页是 advanced，未解锁会被导航过滤掉，
 * 于是订阅里 type 1/3/4 的站点明明标着「需 jar 运行时」，用户却连 jar 地址都填不了。
 * 运行时本身（下载 dex → DexClassLoader → 反射调用）从来不看解锁状态，
 * 这里补的就是一个**任何时候都能打开**的配置入口。
 */
object JarRuntimeHub {
    var visible by mutableStateOf(false)
        private set

    fun open() { visible = true }
    fun close() { visible = false }
}

@Composable
private fun JarInfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Palette.TextPrimary, fontSize = 14.sp, modifier = Modifier.width(112.dp))
        Text(value, color = Palette.TextMuted, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
    }
}

/**
 * 独立的 jar 运行时面板：填地址 / 加载 / 看状态 / 清除。
 * 控件与「设置 → 片源接入 → Spider 运行时」一致，只是入口不要求解锁。
 */
@Composable
fun JarRuntimePanel(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inputOpen by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val config = TvBoxStore.config
    val firstFocus = remember { FocusRequester() }

    if (inputOpen) {
        TextInputPanel(
            title = "spider.jar 地址",
            hint = "留空保存则改用订阅配置里的 spider 字段。必须是 dex 化的 jar（内含 classes.dex），" +
                "普通 class jar 加载不了。",
            label = "jar 地址",
            initial = ProviderHub.spiderJar,
            onDismiss = { inputOpen = false },
            onSubmit = { value ->
                ProviderHub.saveSpiderJar(context, value)
                SpiderLoader.clear()
                inputOpen = false
                result = "jar 地址已保存，点「加载 / 重新加载」生效"
            },
        )
        return
    }

    BackHandler { onDismiss() }
    com.aiotvlauncher.ui.shell.OverlaySignal("media-jar-runtime")
    LaunchedEffect(Unit) {
        delay(60)
        runCatching { firstFocus.requestFocus() }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0xCC000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            Modifier.fillMaxWidth(0.72f).widthIn(max = 780.dp).heightIn(max = 620.dp),
            corner = 20.dp,
            color = Color(0xF21A1A1E),
            borderColor = Color(0x1FFFFFFF),
        ) {
            Column(Modifier.padding(26.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "jar 运行时（Spider）",
                    color = Palette.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "TVBox 的 type 1/3/4 站点没有纯 HTTP 采集接口，要靠 spider.jar 里的类取数据。" +
                        "App 下载 dex 化的 jar 后用 DexClassLoader 加载，按 CatVod 的方法名反射调用。" +
                        "填好地址并加载，站点列表里状态变成「已就绪」的站点就能点进去浏览。" +
                        "手填、订阅 spider、站点 jar 会依次尝试，坏地址会自动回退；" +
                        "这个面板随时可用。",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
                Spacer(Modifier.height(18.dp))
                // 候选来源全部列出来，手填坏地址残留时一眼能看出还有订阅地址在兜底
                val candidates = SpiderHub.jarCandidates()
                JarInfoRow(
                    "jar 地址",
                    candidates.firstOrNull()?.let { "${it.source}：${it.url.take(58)}" } ?: "未设置",
                )
                JarInfoRow(
                    "候选来源",
                    if (candidates.isEmpty()) "无" else "${candidates.size} 个 · " +
                        candidates.joinToString(" → ") { it.source },
                )
                JarInfoRow("运行状态", SpiderLoader.status)
                JarInfoRow("已加载类", SpiderLoader.handles.joinToString { it.simpleName }.ifBlank { "无" })
                // 严格匹配之后，「加载了 N 个类」不等于「N 个站能用」：
                // 这一行直接回答后者（jar 里必须有站点声明的那个类）。
                JarInfoRow("站点匹配", SpiderHub.matchSummary())
                // 部分 jar 内部用 QuickJS 跑脚本；没有这层会 NoClassDefFoundError
                JarInfoRow("QuickJS 兼容层", com.aiotvlauncher.data.js.QuickJsBridge.describe())
                SpiderLoader.error?.let { JarInfoRow("最近错误", it) }
                // 自动加载的结果直接摊开给用户看，不用连电脑抓 logcat。
                JarInfoRow("自动加载", com.aiotvlauncher.data.spider.SpiderAutoLoad.lastResult)
                JarInfoRow(
                    "自动识别地址",
                    com.aiotvlauncher.data.spider.SpiderAutoLoad.lastUrl.ifBlank { "—" },
                )
                result?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, color = Palette.Accent, fontSize = 12.sp)
                }

                Spacer(Modifier.height(16.dp))
                // FlowRow 而不是 Row：按钮已有 6 个，窄屏/大字号下 Row 会把最后一个挤成竖排字
                // （实测「关闭」被压成两行）。换成能换行的布局后，多宽都不会压字。
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FocusableTile(
                        modifier = Modifier.focusRequester(firstFocus),
                        corner = 14.dp,
                        baseColor = Palette.TextPrimary,
                        focusedColor = Palette.TextPrimary,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = { inputOpen = true },
                    ) {
                        Text(
                            "设置 jar 地址",
                            color = Palette.Ink,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            if (!testing) {
                                testing = true
                                scope.launch {
                                    // 走和自动加载同一个入口：结果会落到 SpiderAutoLoad.lastResult
                                    // 和 logcat，面板上「自动加载」那一行能直接核对。
                                    val r = com.aiotvlauncher.data.spider.SpiderAutoLoad
                                        .run(context, "面板手动", force = true)
                                    result = r.fold(
                                        { "手动加载成功：$it 个类，去「站点列表」里点带运行时的站点" },
                                        { "加载失败：${it.message}" },
                                    )
                                    testing = false
                                }
                            }
                        },
                    ) {
                        Text(
                            if (testing) "加载中…" else "加载 / 重新加载",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            // 重新识别一次地址（刚加的订阅 / 刚改的配置），结果可核对
                            testing = true
                            scope.launch {
                                val r = com.aiotvlauncher.data.spider.SpiderAutoLoad
                                    .run(context, "面板自动检测")
                                result = r.fold(
                                    { "自动检测成功：$it 个类" },
                                    { "自动检测失败：${it.message}" },
                                )
                                testing = false
                            }
                        },
                    ) {
                        Text(
                            "自动检测并加载",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            // 光看「没报错」证明不了这层被用上了，必须实际跑一遍：
                            // 求值 / 对象属性 / Java 回调 / 数组，四项都过才算通了。
                            testing = true
                            scope.launch {
                                val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.aiotvlauncher.data.js.QuickJsBridge.selfTest()
                                }
                                result = "QuickJS 兼容层自检：$report"
                                testing = false
                            }
                        },
                    ) {
                        Text(
                            "QuickJS 自检",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            SpiderLoader.clear()
                            result = "已清除 Spider 运行时"
                        },
                    ) {
                        Text(
                            "清除运行时",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = onDismiss,
                    ) {
                        Text(
                            "关闭",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}
