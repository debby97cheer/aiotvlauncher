package com.aiotvlauncher.ui.shell

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.feature.live.LiveScreen
import com.aiotvlauncher.feature.media.MediaScreen
import com.aiotvlauncher.feature.media.SubscribeHub
import com.aiotvlauncher.feature.media.SubscribePanel
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.feature.player.PlayerScreen
import com.aiotvlauncher.feature.search.SearchHub
import com.aiotvlauncher.feature.search.SearchScreen
import com.aiotvlauncher.feature.settings.SettingsScreen
import kotlinx.coroutines.launch
import com.aiotvlauncher.feature.library.LibraryScreen
import com.aiotvlauncher.feature.drama.DramaScreen
import com.aiotvlauncher.feature.reader.ReaderScreen

/** 滚动联动（NavMode.SCROLL）累计多少像素才收起顶栏：太小会随微抖闪烁。 */
private const val NAV_SCROLL_STEP = 28f

/**
 * 顶部 Tab 定义。顺序即"这个 App 是什么"的答案：
 * 应用在最前 = 它首先是电视桌面，其次才是播放器。
 */
enum class HomeTab(val label: String) {
    // 顺序 = 顶栏顺序。最多显示 15 个，超出才折叠进「更多」。
    // 布局约定（按用户要求）：应用在最前，影视第二，直播与设置放最后。
    // 搜索不再是 Tab —— 它是左上角的放大镜图标，见 TopTabBar。
    APPS("应用"),
    MEDIA("影视"),
    ANIME("动漫"),
    MUSIC("音乐"),
    BILI("B站"),
    ACFUN("A站"),
    DOUYIN("抖音"),
    DRAMA("短剧"),
    HONGGUO("红果"),
    READER("阅读"),
    LIBRARY("我的"),
    STORE("商店"),
    LIVE("直播"),
    SETTINGS("设置"),
}

/** 跨 Tab 的轻量导航：直播页的「去设置」、源菜单的「片源接入」都走这里。 */
object AppNav {
    var pendingTab by mutableStateOf<HomeTab?>(null)
    var settingsPage by mutableStateOf<String?>(null)
    var homeTick by mutableIntStateOf(0)

    fun goSettings(page: String) {
        settingsPage = page
        pendingTab = HomeTab.SETTINGS
    }

    /** 遥控器主页键：收起所有顶层浮层/播放器/搜索，回到应用页。 */
    fun goHome() {
        homeTick++
    }
}

@Composable
fun NextTvApp() {
    var selected by remember { mutableStateOf(HomeTab.APPS) }
    /** 当前选中的外部第三方功能插件 ID（null 表示停留在内置 HomeTab）。 */
    var activeExternalPluginId by remember { mutableStateOf<String?>(null) }
    val externalPlugins = com.aiotvlauncher.data.plugin.FeaturePluginManager.externalPlugins
    val activeExternalTabs = remember(externalPlugins) {
        com.aiotvlauncher.data.plugin.FeaturePluginManager.activeExternalPlugins().map { it.id to it.tabLabel }
    }
    LaunchedEffect(activeExternalTabs) {
        val cur = activeExternalPluginId
        if (cur != null && activeExternalTabs.none { it.first == cur }) {
            activeExternalPluginId = null
        }
    }
    // 搜索不再是 Tab：它是左上角放大镜打开的一层。
    // 独立成布尔状态而不是塞进 HomeTab，是为了「从搜索点开影片后回到影视页」这条路径
    // 不用维护伪 Tab。
    var searchOpen by remember { mutableStateOf(false) }
    var pendingGlobalSearch by remember { mutableStateOf<String?>(null) }

    /** 详情页按返回时回到搜索结果页（结果快照由 SearchSession 保住）。 */
    com.aiotvlauncher.feature.search.SearchReturnHub.onReturnToSearch = { searchOpen = true }

    fun closeSearch() {
        searchOpen = false
        com.aiotvlauncher.feature.search.SearchReturnHub.clear()
        // 回到打开搜索前所在的 Tab，形成完整返回栈
        HomeTab.entries.firstOrNull {
            it.name == com.aiotvlauncher.feature.search.SearchReturnHub.originTab
        }?.let { selected = it }
    }

    fun openSearch() {
        com.aiotvlauncher.feature.search.SearchReturnHub.clear()
        com.aiotvlauncher.feature.search.SearchReturnHub.originTab = selected.name
        searchOpen = true
    }

    /** 从「我的 → 下载」跳到短剧详情时带过去的剧 id。 */
    var dramaOpenSeries by remember { mutableStateOf<String?>(null) }

    /** 外部指定要打开的书的 id（预留给「我的 → 阅读记录」）。 */
    var readerOpenBook by remember { mutableStateOf<String?>(null) }

    // 兜底：用户把当前所在的 Tab 隐藏掉（或把它挪出可见范围）时，
    // 自动切到第一个可见 Tab，避免"顶栏没有一项是选中态、内容却还在"的错乱。
    androidx.compose.runtime.LaunchedEffect(TopNavPrefs.visible) {
        val vis = TopNavPrefs.visible
        if (selected !in vis) {
            selected = vis.first()
            searchOpen = false
            com.aiotvlauncher.feature.search.SearchReturnHub.clear()
        }
    }
    val appContext = LocalContext.current
    /** 「我的」页直接起播短剧时解析分集用的协程作用域。 */
    val directPlayScope = rememberCoroutineScope()

    // 订阅配置在根上初始化：设置页也要读它，不能只靠影视页触发
    LaunchedEffect(Unit) {
        // ── 冷启动优化（5.7.13）──────────────────────────────────────────
        // 这一串初始化原来全在主线程同步跑：Room 开库、订阅 JSON 解析（260 站）、
        // 十几个 SharedPreferences 读盘、本地代理起 ServerSocket、扩展 dex 扫描……
        // 在 2GB 的 N1 上首帧要等 7 秒（logcat: Choreographer Skipped 100+ frames，
        // `TvBoxRuntime 上下文同步` 直到进程起来 6.3 秒后才打出来）。
        //
        // 现在分两步：
        //   withContext(IO) 一进来就让出主线程 → 首屏立刻画出来（桌面磁贴不等任何配置），
        //   所有 init 在 IO 线程按原顺序跑完，界面在之后的帧里自然拿到新 State。
        // 各 Store 的 init 都是幂等的 "读配置 + 发布 State"，写 State 本身线程安全，
        // 界面在下一帧自然拿到新值，不需要额外的同步。
        // withContext 一进来就让出主线程，首帧会立刻被 App 画出来
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        TvBoxStore.init(appContext)
        com.aiotvlauncher.data.providers.ProviderHub.init(appContext)
        // 本地数据库：收藏 / 历史 / 书架 / 阅读进度。先于各模块初始化
        com.aiotvlauncher.data.db.LibraryStore.init(appContext)
        // 短剧数据源：读「用哪个源 + 自定义配置」，不在这里触发网络
        com.aiotvlauncher.data.drama.DramaHub.init(appContext)
        // 离线下载：读回上次的队列，未完成的自动续下
        com.aiotvlauncher.data.drama.DramaDownloader.init(appContext)
        // 书源与书架（编码偏好要先于 ReaderHub：构造 TXT 源时读它）
        com.aiotvlauncher.data.reader.ReaderSettings.init(appContext)
        com.aiotvlauncher.data.reader.ReaderHub.init(appContext)
        com.aiotvlauncher.data.providers.BuiltinLiveSources.init(appContext)
        // 内置书源（韩漫 / 短剧）：首次启动导入一次，装完即用
        runCatching { com.aiotvlauncher.data.reader.BuiltinSources.ensureImported(appContext) }
        // B 站：设置 + 访客凭证（搜索接口必须带 buvid3）
        com.aiotvlauncher.data.bili.BiliApi.init(appContext)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { com.aiotvlauncher.data.bili.BiliApi.warmup() }
        }
        // A站：设置 + 访客凭证（互动接口需要 visitor token）
        com.aiotvlauncher.data.acfun.AcFunApi.init(appContext)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { com.aiotvlauncher.data.acfun.AcFunApi.ensureVisitor() }
        }
        // 抖音（myDV 架构）：加载本地会话与设置，后台预热免登录访客 Cookie
        com.aiotvlauncher.data.douyin.DouyinApi.init(appContext)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { com.aiotvlauncher.data.douyin.DouyinApi.ensureSession() }
        }
        // JS 引擎上下文登记（延迟到实际调用时才创建 WebView，零冷启动开销），供内置洛雪脚本源与阅读源共用
        com.aiotvlauncher.data.js.JsRuntime.init(appContext)
        // 音乐：内置洛雪脚本清单 + 源配置 + 本地库 + 播放器（ExoPlayer 实例延迟创建，这里只读音量/循环偏好）
        com.aiotvlauncher.data.music.LxScriptCatalog.init(appContext)
        com.aiotvlauncher.data.music.MusicSourceStore.init(appContext)
        com.aiotvlauncher.data.music.MusicLibrary.init(appContext)
        com.aiotvlauncher.data.music.MusicPlayer.init(appContext)
        com.aiotvlauncher.data.music.NeteaseStore.init(appContext)
        // 阅读章节缓存：跨会话保留最近读过的正文（只缓存正文，不碰进度/书签）
        com.aiotvlauncher.data.reader.ChapterCache.init(appContext)
        // 顶栏自定义（顺序/显隐）
        TopNavPrefs.init(appContext)
        // 应用商店国内镜像策略（仅读本地偏好，目录 JSON 在进入商店页时按需解析）
        com.aiotvlauncher.data.store.StoreMirrors.init(appContext)
        // AnimeFlow 与 Rad Music 本地偏好
        com.aiotvlauncher.data.anime.AnimeSettings.init(appContext)
        com.aiotvlauncher.data.music.RadMusicPrefs.init(appContext)
        // 账号：必须在 LibraryStore.init 之后——它会设置数据作用域
        com.aiotvlauncher.data.account.AccountStore.init(appContext)
        // 让应用页首屏宫格在冷启动前 350ms 优先拿到 CPU/IO，避免 Spider/扩展/Zangetsu 抢占导致磁贴晚出
        kotlinx.coroutines.delay(350)
        // 订阅里带了 spider.jar 就自动把运行时拉起来，装完即用
        com.aiotvlauncher.data.spider.SpiderLoader.init(appContext)

        // 运行时统一初始化：本地代理缓存、JS 引擎（小说阅读源）、扩展 ABI 加载器
        //
        // 5.7.9：影视站点源的 JS 装配层（JsHub）已删除，冷启动不再批量加载 JS 脚本。
        // JsRuntime 本身保留 —— 小说/漫画阅读源（lnInstall/lnCall）仍走同一套 WebView 桥。
        com.aiotvlauncher.data.parse.LocalProxy.start(appContext)
        com.aiotvlauncher.data.js.JsRuntime.init(appContext)
        // QuickJS 兼容层：部分 spider.jar 内部用 QuickJS 跑脚本，底层同样走 WebView
        com.aiotvlauncher.data.js.QuickJsBridge.init(appContext)
        com.aiotvlauncher.data.ext.ExtensionLoader.init(appContext)
        com.aiotvlauncher.data.ext.ExtensionHub.loadAll(appContext)
        // Zangetsu 自家 JS 源：冷启动仅扫描本地 JSON 元数据，不主动创建 WebView；
        // 真正打开该源浏览/搜索时再按需懒加载脚本，避免冷启动占用 100MB+ 内存及早启 WebView 崩溃。
        com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(appContext)

        // 调试构建下：书源导入后自动跑一遍真实链路自检，结果只进 logcat。
        // 电视上做端到端验证要遥控器点很多下，容易把"某一步失败"误判成"整体不行"。
        // 用 FLAG_DEBUGGABLE 判断而不是 BuildConfig：本项目没开 buildConfig 生成。
        val debuggable = (appContext.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching {
                    val src = com.aiotvlauncher.data.reader.ReaderHub.source()
                    if (src is com.aiotvlauncher.data.reader.legado.LegadoReaderSource) {
                        val report = com.aiotvlauncher.data.reader.legado.LegadoSelfCheck.run(src)
                        report.lineSequence().forEach {
                            com.aiotvlauncher.data.diag.LogFacade.i("LegadoSelfCheck", it)
                        }
                    } else {
                        com.aiotvlauncher.data.diag.LogFacade.i("LegadoSelfCheck", "当前书源不是 Legado 源（${src?.label ?: "null"}），跳过")
                    }
                }.onFailure {
                    com.aiotvlauncher.data.diag.LogFacade.w("LegadoSelfCheck", "自检失败：${it.message}")
                }
                // 采集源自检：5.7.9 停掉 JS/Python 后采集站是覆盖面最大的路径，
                // 但电视上没法靠点击验证「接口通不通、有没有条目、能不能取到流」。
                // 走和界面完全相同的代码路径，结论一行一条进 logcat。
                runCatching {
                    com.aiotvlauncher.data.tvbox.CmsSelfCheck.run().forEach {
                        com.aiotvlauncher.data.diag.LogFacade.i("CmsSelfCheck", it)
                    }
                }.onFailure {
                    com.aiotvlauncher.data.diag.LogFacade.w("CmsSelfCheck", "自检失败：${it.message}")
                }
                // jar 过滤自检：等运行时加载完，把「多少 jar 站点真的能对上类」打进日志。
                // 这句是判断「过滤是不是把该留的站点也挡掉了」的唯一客观依据 ——
                // 只看界面卡片数不清，而且电视上滚一遍几十屏。
                runCatching {
                    // 等「全部 jar 都跑完」，而不是「第一个 jar 有类了」：
                    // 后者会在合并中途取到 33 个类，得出 37/155 这种偏低的结论。
                    var waited = 0
                    while (waited < 120_000) {
                        val loaded = com.aiotvlauncher.data.spider.SpiderLoader.isLoaded
                        val running = com.aiotvlauncher.data.spider.SpiderAutoLoad.running
                        if (loaded && !running) break
                        Thread.sleep(1000); waited += 1000
                    }
                    // 再多等两秒让合并收尾（replaceHandles 与 running 之间有一小段间隙）
                    Thread.sleep(2_000)
                    com.aiotvlauncher.data.diag.LogFacade.i(
                        "JarSelfCheck",
                        com.aiotvlauncher.data.spider.SpiderHub.matchSummary(),
                    )
                }.onFailure {
                    com.aiotvlauncher.data.diag.LogFacade.w("JarSelfCheck", "自检失败：${it.message}")
                }
                // 阅读链路自检：TXT（编码/分章/正文/进度）+ 内置书源（发现/详情/目录/正文）
                // 每条结论一行 logcat，避免在电视上靠点击去猜哪一步坏了。
                runCatching {
                    // 没有任何 TXT 源时，自动扫描并导入一本 —— 电视上没法用遥控器点，
                    // 而"本地导入能不能用"正是要验证的东西。走的是和 UI 完全相同的代码路径。
                    val hasTxt = com.aiotvlauncher.data.reader.ReaderHub.sources
                        .any { it.origin == com.aiotvlauncher.data.reader.ReaderHub.Origin.TXT && it.location.isNotBlank() }
                    if (!hasTxt) {
                        val report = com.aiotvlauncher.data.reader.ReaderSelfCheck.runLocalImport(appContext)
                        report.lineSequence().forEach {
                            com.aiotvlauncher.data.diag.LogFacade.i("ReaderSelfCheck", it)
                        }
                    }
                    com.aiotvlauncher.data.reader.ReaderSelfCheck.runAll(appContext)
                }.onFailure {
                    com.aiotvlauncher.data.diag.LogFacade.w("ReaderSelfCheck", "阅读自检异常：${it.message}")
                }
            }
        }
        }
    }

    // jar 运行时：把「所有可能改变加载结果的状态」拼成签名，任一变化都重跑。
    //
    // 5.4.5 只监听 jarUrl() 且冷启动有守卫直接 return：config 还没从缓存读回时
    // 那一轮被跳过，之后地址值若没变化就再也没人触发；同地址失败也不会重试；
    // 多订阅刷新后配置内容变了但地址没变同样不触发。
    // 现在签名覆盖手填地址、订阅 spider、它的来源地址、站点 jar、订阅列表本身。
    val jarSignature by remember {
        androidx.compose.runtime.derivedStateOf {
            buildString {
                append(com.aiotvlauncher.data.providers.ProviderHub.spiderJar).append('|')
                append(com.aiotvlauncher.data.tvbox.TvBoxStore.config?.spider.orEmpty()).append('|')
                append(com.aiotvlauncher.data.tvbox.TvBoxStore.config?.spiderBaseUrl.orEmpty()).append('|')
                append(
                    com.aiotvlauncher.data.tvbox.TvBoxStore.config?.sites
                        ?.firstOrNull { !it.jar.isNullOrBlank() }?.jar.orEmpty(),
                ).append('|')
                append(com.aiotvlauncher.data.tvbox.TvBoxStore.subs.joinToString(",") { it.url }).append('|')
                append(com.aiotvlauncher.data.tvbox.TvBoxStore.subs.size)
            }
        }
    }
    LaunchedEffect(jarSignature) {
        // 只投递，不在这里等结果：本协程会被下一次签名变化取消，
        // 加载与结果写入交给 SpiderAutoLoad 自己的独立作用域完成。
        com.aiotvlauncher.data.spider.SpiderAutoLoad.enqueue(appContext, "运行期自动检测")
    }

    LaunchedEffect(AppNav.pendingTab) {
        AppNav.pendingTab?.let {
            selected = it
            AppNav.pendingTab = null
        }
    }

    // 遥控器主页键（CATEGORY_HOME / KEYCODE_HOME）：无论当前在哪个子页/播放器/浮层，
    // 都统一收起顶层模态并回到「应用」主页。
    LaunchedEffect(AppNav.homeTick) {
        if (AppNav.homeTick == 0) return@LaunchedEffect
        PlaybackHub.close()
        SubscribeHub.close()
        com.aiotvlauncher.feature.media.JarRuntimeHub.close()
        com.aiotvlauncher.data.music.MusicPlayerUi.fullscreen = false
        com.aiotvlauncher.feature.search.SearchReturnHub.clear()
        searchOpen = false
        dramaOpenSeries = null
        readerOpenBook = null
        com.aiotvlauncher.ui.shell.NavSignals.reset()
        selected = HomeTab.APPS
    }

    val focusManager = LocalFocusManager.current
    val uiScope = rememberCoroutineScope()

    /** 用户按确认切 Tab 的次数。0 = 还没切过（冷启动不抢焦点）。 */
    var tabSwitchTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tabSwitchTick) {
        if (tabSwitchTick == 0) return@LaunchedEffect
        // 无缝模式下焦点必须留在顶栏胶囊上，用户才能左右连续扫 Tab；
        // 手动确认模式则等新页组合完（约 200ms）再把焦点交给内容，
        // 避免 clearFocus 把焦点甩回左上角放大镜。
        if (TopNavPrefs.focusSwitch) return@LaunchedEffect
        delay(220)
        // 优先交给目标页登记的主内容焦点（如影视页 Hero 的「查看详情」），
        // 避免从右上顶栏按 Down 直接落进下方海报轨触发 LazyColumn 把 Hero 向上顶走。
        if (!NavSignals.requestContentFocus()) {
            val dir = if (TopNavPrefs.navPos.atBottom) FocusDirection.Up else FocusDirection.Down
            runCatching { focusManager.moveFocus(dir) }
        }
    }
    /**
     * 导航栏显示模式（设置 → 顶部导航）。
     *
     * ALWAYS：Tab 常驻（默认，和历史一致）。
     * AUTO：默认收起；遥控器任意键 / 触摸上滑 / 鼠标滚轮上滚 → 出现，
     *       焦点离开顶栏并闲置 [NAV_AUTO_HIDE_MS] 后自动收起。
     *
     * 为什么"任意键唤出"不抢焦点：[navFocusArmed] 只在 ↑ 唤出时为 true。
     * 按 ↓ 却把焦点弹到顶栏，等于把这次按键吃掉一半。
     */
    val navMode = TopNavPrefs.navMode
    // **本项目定制**：导航栏位置 / 微调。读 Compose 状态，设置里一改这里立刻重绘。
    val navPos = TopNavPrefs.navPos
    val contentFocusDir = if (navPos.atBottom) FocusDirection.Up else FocusDirection.Down
    val navCfg = androidx.compose.ui.platform.LocalConfiguration.current
    val navCompact = com.aiotvlauncher.ui.theme.Metrics.compact()
    val navPortrait = navCfg.screenHeightDp > navCfg.screenWidthDp
    val navUsePortrait = navCompact || navPortrait
    val maxVertShift = (navCfg.screenHeightDp - 48f).coerceAtLeast(0f)
    val maxHorizShift = (navCfg.screenWidthDp * 0.55f).coerceAtLeast(0f)
    // 横屏与竖屏/手机模式各自独立保存偏移，允许四向自由微调，同时保留底线安全边界防彻底失踪
    val rawOffsetX = TopNavPrefs.offsetX(navUsePortrait)
    val rawOffsetY = TopNavPrefs.offsetY(navUsePortrait)
    val navOffsetX = rawOffsetX.coerceIn(-maxHorizShift, maxHorizShift)
    val edgePadAllowance = if (navUsePortrait) 8f else 24f
    val navOffsetY = if (navPos.atBottom) {
        rawOffsetY.coerceIn(-maxVertShift, edgePadAllowance)
    } else {
        rawOffsetY.coerceIn(-edgePadAllowance, maxVertShift)
    }
    var navFocusArmed by remember(navMode) { mutableStateOf(navMode == TopNavPrefs.NavMode.ALWAYS) }
    var navBarFocused by remember { mutableStateOf(false) }

    /** 顶栏当前 Tab 胶囊的焦点请求器：返回键 / 唤出时把焦点送回顶栏。 */
    val topBarFocus = remember { FocusRequester() }
    /** 让「把焦点送回顶栏」这件事每次都重新触发（状态相等不会重跑 LaunchedEffect）。 */
    var backToBarTick by remember { mutableIntStateOf(0) }

    /**
     * 返回键：**先回到当前导航栏最上方**，再按一次才退出。
     *
     * 以前外壳根本没有返回处理，只有少数页面各自注册了 `BackHandler`：
     * 在没有处理器的页面（设置首页、B 站首页、我的、音乐列表…）按返回，
     * 事件直接落到 Activity 的默认行为 —— 整个 App 立刻退出，用户再进来要从头点。
     *
     * 现在的返回栈：页面内的浮层/子页（各自注册的 BackHandler，组合顺序更内层，优先）
     * → 顶栏当前 Tab 胶囊 → 退出。具体地：
     * - 顶栏被内容态藏起来了（海报墙下滚、手动收起）→ 先把它放出来；
     * - 顶栏可见但焦点在内容里 → 把焦点送回当前 Tab 胶囊；
     * - 焦点已经在顶栏 → 本处理器关闭，交给系统退出。
     *
     * 两个例外不消费事件，避免"按返回没反应"：
     * - 内容正在消费顶栏（`autoShowEnabled == false`，如播放器/阅读正文），且顶栏不可见：
     *   这时唤出导航本来就会被忽略，返回该由那个页面自己处理，或交给系统；
     * - 焦点已在顶栏：见上。
     */
    val backReachesTopBar = ShellChrome.topBarVisible || ShellChrome.autoShowEnabled
    val backAlreadyAtTopBar = ShellChrome.topBarVisible && navBarFocused
    BackHandler(enabled = backReachesTopBar && !backAlreadyAtTopBar) {
        // 让顶栏"重新出现时抢焦点"生效（AnimatedVisibility 重新组合时读这个标志）
        navFocusArmed = true
        if (!ShellChrome.topBarVisible) ShellChrome.show()
        backToBarTick++
    }
    LaunchedEffect(backToBarTick) {
        if (backToBarTick == 0) return@LaunchedEffect
        // 顶栏可能是刚要回来的：等它的进入动画把胶囊组合进焦点树（160ms）再请求
        delay(if (ShellChrome.topBarVisible) 60 else 240)
        // 再退一步的兜底：胶囊还在动画里时 requestFocus 会抛，忽略即可——
        // 顶栏自己的 autoFocus（navFocusArmed）会补一次。
        runCatching { topBarFocus.requestFocus() }
    }

    val navInputChannel = remember {
        kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    }

    /**
     * 唤出顶栏（↑ 主动唤出 / 切 Tab 后）：**要**把焦点交给当前胶囊，
     * 否则用户唤出来了还得再用方向键找过去。
     */
    fun showNav() {
        navFocusArmed = true
        ShellChrome.show()
    }

    /**
     * 强制把焦点送回顶栏当前胶囊（顶栏已常驻可见时也能立刻生效，
     * 解决内嵌 AndroidView 如「红果」Tab 按 ↑ 或返回键无法跳回顶栏的问题）。
     */
    fun focusTopNav() {
        navFocusArmed = true
        if (!ShellChrome.topBarVisible) ShellChrome.show()
        runCatching { topBarFocus.requestFocus() }
        backToBarTick++
    }

    /**
     * 「自动隐藏」**只在应用页（Aerial 桌面）生效**。
     *
     * 桌面是整屏壁纸作品，常驻一条导航会压在时钟/状态胶囊上，所以那一页需要"用时才出现"；
     * 其余 Tab（影视 / 音乐 / 阅读 / 设置…）都是有明确标题与列表的内容页，
     * 导航是它们唯一的返回/切换入口，藏起来只会让人找不到路。
     */
    // 应用页（上游 Aerial 桌面）的网格滚动不走 Compose 的 nestedScroll，所以 SCROLL
    // 模式下这一页仍沿用「闲置自动收起」；其余 Tab 的滚动联动在内容区的
    // NestedScrollConnection 里统一处理。
    val scrollMode = navMode == TopNavPrefs.NavMode.SCROLL
    val autoHideActive = (navMode == TopNavPrefs.NavMode.AUTO || scrollMode) &&
        selected == HomeTab.APPS && !searchOpen

    /**
     * 页面切换时的导航状态：
     * - 应用页 + 自动隐藏 → 收起；
     * - 其它任何页面（含自动隐藏模式下切走、搜索打开）→ 恢复常驻，
     *   否则从桌面切到影视会看到"导航凭空消失了"。
     */
    LaunchedEffect(selected, searchOpen, navMode) {
        if (searchOpen) return@LaunchedEffect
        if (selected == HomeTab.APPS && navMode == TopNavPrefs.NavMode.AUTO) {
            ShellChrome.hide()
        } else {
            ShellChrome.show()
        }
    }

    // 自动收起：仅应用页；焦点不在顶栏、且这么久没有按键 -> 收起。
    // 用 Channel 重置计时而不把按键计数放进 Compose State，避免每次遥控器按键都触发根树重组。
    LaunchedEffect(autoHideActive, ShellChrome.topBarVisible, navBarFocused) {
        if (!autoHideActive || !ShellChrome.topBarVisible || navBarFocused) return@LaunchedEffect
        while (navInputChannel.tryReceive().isSuccess) {
            // 清空进入监听前的陈旧信号
        }
        while (true) {
            val got = kotlinx.coroutines.withTimeoutOrNull(NAV_AUTO_HIDE_MS) {
                navInputChannel.receive()
            }
            if (got == null) {
                ShellChrome.hide()
                break
            }
        }
    }

    /**
     * 应用页的导航栏是否常驻。
     *
     * ALWAYS 下恒为 true（顶栏是唯一的全局导航，不因任何状态被隐藏/禁用）；
     * AUTO 下为 false，交给"任意输入唤出 + 闲置自动收起"。
     */
    val homePinned = navMode == TopNavPrefs.NavMode.ALWAYS


    /**
     * 沉浸式导航：内容区铺满整屏，顶栏默认不出现。
     *
     * 这里用「冒泡阶段」的 onKeyEvent 而不是 preview：
     * Compose 处理方向键时会先尝试把焦点移到该方向的下一个可聚焦元素，
     * 只有**移不动**时才把事件冒泡到这里。所以"按上"在列表中间仍然正常往上走，
     * 只有已经在最顶上（或该页压根没有上方元素）时才会叫出导航栏 —— 这正是要的。
     */
    Box(
        Modifier
            .fillMaxSize()
            // 4.1：屏保的"任意键只负责唤醒"，上游是在 Activity.dispatchKeyEvent 里做的。
            // 这里放在最外层预览阶段：屏保中按任意键 → consume（不移动焦点、不打开应用）；
            // 平时按任意键 → 把空闲计时往后推。
            //
            // 导航不再抢「菜单」键：上游的菜单键在磁贴上是"应用菜单"、在状态胶囊上是"控制中心"，
            // 抢走就把这两个都废了。桌面唤出导航改用连按两次 ↑（第一次到状态胶囊，第二次到这里）。
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown) {
                    if (com.aiotvlauncher.feature.desktop.AerialHomeBridge.wake()) {
                        return@onPreviewKeyEvent true
                    }
                    com.aiotvlauncher.feature.desktop.AerialHomeBridge.onUserInput()
                    // 自动隐藏模式：**任意**按键都把导航唤出来，但不抢焦点（见 navFocusArmed）。
                    // 不 consume（返回 false）：这颗键原本要干什么还干什么，
                    // 按 ↓ 依旧是往下走、按确认依旧是点当前项。
                    if (autoHideActive && ShellChrome.topBarVisible && !navBarFocused) {
                        navInputChannel.trySend(Unit)
                    }
                    if (autoHideActive &&
                        !ShellChrome.topBarVisible &&
                        ShellChrome.autoShowEnabled
                    ) {
                        navFocusArmed = false
                        ShellChrome.show()
                    }
                }
                false
            }
            // 触摸屏上滑 / 鼠标滚轮上滚：同样唤出导航。
            // 用原始 pointer 事件而不是 detectVerticalDragGestures —— 后者会 consume 掉
            // 拖拽，把列表的触摸滚动废掉；这里只"旁听"，不干扰任何现有手势。
            .pointerInput(autoHideActive) {
                if (!autoHideActive) return@pointerInput
                awaitPointerEventScope {
                    var pressY: Float? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            androidx.compose.ui.input.pointer.PointerEventType.Press ->
                                pressY = event.changes.firstOrNull()?.position?.y
                            androidx.compose.ui.input.pointer.PointerEventType.Release -> {
                                val up = event.changes.firstOrNull()?.position?.y
                                val down = pressY
                                pressY = null
                                // 手指向上滑（终点比起点高）超过 40px 才算"上滑"
                                if (down != null && up != null && down - up > 40f) {
                                    if (!ShellChrome.topBarVisible && ShellChrome.autoShowEnabled) {
                                        navFocusArmed = false
                                        ShellChrome.show()
                                    }
                                }
                            }
                            androidx.compose.ui.input.pointer.PointerEventType.Scroll -> {
                                // 滚轮向上 = scrollDelta.y 为负
                                val dy = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                if (dy < 0f && !ShellChrome.topBarVisible && ShellChrome.autoShowEnabled) {
                                    navFocusArmed = false
                                    ShellChrome.show()
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
            .onKeyEvent { e ->
                val summonKey = if (navPos.atBottom) Key.DirectionDown else Key.DirectionUp
                val hideKey = if (navPos.atBottom) Key.DirectionUp else Key.DirectionDown
                if (e.type == KeyEventType.KeyDown &&
                    e.key == summonKey &&
                    !ShellChrome.topBarVisible &&
                    ShellChrome.autoShowEnabled
                ) {
                    com.aiotvlauncher.data.diag.LogFacade.d("NextTVNav", "Summon nav at root")
                    showNav()
                    true
                } else if (e.type == KeyEventType.KeyDown &&
                    e.key == hideKey &&
                    navBarFocused &&
                    ShellChrome.topBarVisible &&
                    ShellChrome.autoShowEnabled &&
                    !homePinned
                ) {
                    // 仅当焦点确实在导航栏上时，按反方向键才把焦点送回内容并收起导航；
                    // 避免焦点在内容区底部（设置/商店/列表）按 ↓ 冒泡到这里误收顶栏或干扰移动。
                    val moved = runCatching { focusManager.moveFocus(contentFocusDir) }
                        .getOrDefault(false) || com.aiotvlauncher.ui.shell.NavSignals.requestContentFocus()
                    if (!moved) {
                        ShellChrome.hide()
                        true
                    } else true
                } else false
            }
    ) {
        val lowEnd = remember(appContext) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(appContext) }
        // 背景：应用页（非搜索）有全屏壁纸/航拍视频层铺满整屏，不需要再画外壳背景造成 1080p 过绘；
        // 低配机只画单层纯色底，高配机保留两层渐变（remember 固定实例，避免重组重建 ShaderBrush）。
        if (selected != HomeTab.APPS || searchOpen) {
            if (lowEnd) {
                Box(Modifier.fillMaxSize().background(Color(0xFF0A0A0D)))
            } else {
                val shellBgV = remember {
                    Brush.verticalGradient(listOf(Color(0xFF0D0D10), Color(0xFF08080A)))
                }
                val shellBgR = remember {
                    Brush.radialGradient(
                        colors = listOf(Color(0x0DFFFFFF), Color(0x00000000)),
                        center = Offset(260f, -120f),
                        radius = 1000f,
                    )
                }
                Box(Modifier.fillMaxSize().background(shellBgV))
                Box(Modifier.fillMaxSize().background(shellBgR))
            }
        }

        // 内容区在导航可见时整体下移一条导航的高度：
        // 按目标 Tab 独立施加在对应页面容器内（不再套在 Crossfade 外壳上做 74dp→0dp 动画），
        // 彻底消除从非沉浸 Tab 切到影视/动漫/音乐/B站时海报整体向上跳动 74dp 的现象。
        fun isImmersiveTab(tab: HomeTab, searching: Boolean): Boolean =
            searching ||
                tab == HomeTab.APPS ||
                tab == HomeTab.MEDIA ||
                tab == HomeTab.ANIME ||
                tab == HomeTab.MUSIC ||
                tab == HomeTab.BILI ||
                tab == HomeTab.HONGGUO

        val compact = com.aiotvlauncher.ui.theme.Metrics.compact()
        val navPushInset = if (navPos.atBottom) {
            (-navOffsetY).coerceAtLeast(0f).dp
        } else {
            navOffsetY.coerceAtLeast(0f).dp
        }
        val baseBarInset = if (compact) 60.dp else 76.dp
        val nonImmersiveInset by androidx.compose.animation.core.animateDpAsState(
            targetValue = if (ShellChrome.topBarVisible && !searchOpen) (baseBarInset + navPushInset) else 0.dp,
            animationSpec = if (lowEnd) androidx.compose.animation.core.snap() else tween(180),
            label = "navInset",
        )
        val nonImmersiveInsetTop = if (navPos.atBottom) 0.dp else nonImmersiveInset
        val nonImmersiveInsetBottom = if (navPos.atBottom) nonImmersiveInset else 0.dp
        // 滚动联动（NavMode.SCROLL）：向下滚动收起顶栏，向上滚动/回到顶部时显示。
        // 各 Tab 的 LazyColumn / LazyRow / verticalScroll 未消费的滚动都会冒泡到这里，
        // 一处接入即覆盖全部内容页，不必逐页改。
        val navScrollConnection = remember(navMode) {
            object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
                /** 向下滚动的累计量，攒够 NAV_SCROLL_STEP 才收起，避免微抖闪烁。 */
                private var scrolledDown = 0f

                override fun onPreScroll(
                    available: Offset,
                    source: androidx.compose.ui.input.nestedscroll.NestedScrollSource,
                ): Offset {
                    if (navMode != TopNavPrefs.NavMode.SCROLL) return Offset.Zero
                    val dy = available.y
                    if (dy < 0f) {
                        // 内容上移 = 用户往下浏览：收起
                        scrolledDown += -dy
                        if (scrolledDown >= NAV_SCROLL_STEP) {
                            scrolledDown = 0f
                            ShellChrome.hide()
                        }
                    } else if (dy > 0f) {
                        // 反向滚动（往上看 / 回到顶部）：立刻放出来
                        scrolledDown = 0f
                        ShellChrome.show()
                    }
                    return Offset.Zero
                }
            }
        }

        val renderTabContent: @Composable (HomeTab, Boolean) -> Unit = { tab, searching ->
            val extPlug = if (!searching) {
                activeExternalPluginId?.let { com.aiotvlauncher.data.plugin.FeaturePluginManager.externalPluginById(it) }
            } else null
            if (extPlug != null) {
                com.aiotvlauncher.feature.plugin.FeaturePluginHostView(
                    plugin = extPlug,
                    onReturnToNav = { focusTopNav() },
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (searching) {
                SearchScreen(
                    // 沉浸式：内容自己铺满，不再给顶栏留 74dp
                    modifier = Modifier.fillMaxSize(),
                    onOpenItem = { item ->
                        SearchHub.open(item)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "MEDIA")
                        searchOpen = false
                        selected = HomeTab.MEDIA
                    },
                    onOpenBook = { sourceKey, entry ->
                        // 书籍结果切到阅读 Tab：阅读页取走这条待处理项并直开详情
                        com.aiotvlauncher.data.reader.ReaderSearchHub.open(sourceKey, entry)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "READER")
                        searchOpen = false
                        selected = HomeTab.READER
                    },
                    onOpenProvider = { providerKey, query ->
                        // 扩展源结果：切到影视 Tab，MediaScreen 消费这条待办并进那个源的搜索页
                        SearchHub.openProvider(providerKey, query)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "MEDIA")
                        searchOpen = false
                        selected = HomeTab.MEDIA
                    },
                    onOpenProviderEntry = { providerKey, entry ->
                        // 扩展源的具体某一条：同样切影视 Tab，但直开这一条（剧集列选集 / 电影弹线路）
                        SearchHub.openProviderEntry(providerKey, entry)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "MEDIA")
                        searchOpen = false
                        selected = HomeTab.MEDIA
                    },
                    onOpenDrama = { seriesId ->
                        // 短剧结果：切到短剧 Tab，短剧页消费这条待处理项直开详情
                        SearchHub.openDrama(seriesId)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "DRAMA")
                        searchOpen = false
                        selected = HomeTab.DRAMA
                    },
                    onOpenBili = { video ->
                        // B 站结果：切到 B 站 Tab，B 站页消费这条待处理项直开稿件详情
                        com.aiotvlauncher.data.bili.BiliSearchHub.open(video)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "BILI")
                        searchOpen = false
                        selected = HomeTab.BILI
                    },
                    onOpenAcfun = { video ->
                        // A站结果：切到 A站 Tab，由 AcFunScreen 接住直开详情
                        com.aiotvlauncher.data.acfun.AcFunSearchHub.open(video)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "ACFUN")
                        searchOpen = false
                        selected = HomeTab.ACFUN
                    },
                    onOpenMusic = { tracks, index ->
                        // 音乐结果：切到音乐 Tab，起播并打开全屏播放页（顶栏随播放页一起收起）
                        com.aiotvlauncher.data.music.MusicSearchHub.open(tracks, index)
                        com.aiotvlauncher.feature.search.SearchReturnHub.arm(selected.name, "MUSIC")
                        searchOpen = false
                        selected = HomeTab.MUSIC
                    },
                    onClose = { closeSearch() },
                    initialQuery = pendingGlobalSearch,
                    onInitialQueryConsumed = { pendingGlobalSearch = null },
                )
            } else {
                when (tab) {
                    // 4.1：应用 Tab 直接渲染上游 Aerial 的 HomeScreen（不是仿写）。
                    // 旧的自绘桌面 AppsScreen 保留在代码里做回退，但不再挂在这里。
                    HomeTab.APPS -> com.aiotvlauncher.feature.desktop.AerialHomeHost(Modifier.fillMaxSize())
                    HomeTab.MEDIA -> MediaScreen(Modifier.fillMaxSize())
                    HomeTab.ANIME -> com.aiotvlauncher.feature.anime.AnimeScreen(Modifier.fillMaxSize())
                    HomeTab.LIVE -> LiveScreen(
                        // 沉浸式：内容自己铺满，不再给顶栏留 74dp
                        modifier = Modifier.fillMaxSize(),
                        onOpenSettings = { AppNav.goSettings("片源接入") },
                    )
                    HomeTab.MUSIC -> com.aiotvlauncher.feature.music.MusicScreen(
                        modifier = Modifier.fillMaxSize(),
                    )
                    HomeTab.BILI -> com.aiotvlauncher.feature.bili.BiliScreen(
                        modifier = Modifier.fillMaxSize(),
                    )
                    HomeTab.ACFUN -> com.aiotvlauncher.feature.acfun.AcFunScreen(
                        modifier = Modifier.fillMaxSize(),
                    )
                    HomeTab.DOUYIN -> com.aiotvlauncher.feature.douyin.DouyinScreen(
                        modifier = Modifier.fillMaxSize(),
                    )
                    HomeTab.DRAMA -> DramaScreen(
                        // 沉浸式：内容自己铺满，不再给顶栏留 74dp
                        modifier = Modifier.fillMaxSize(),
                        openSeriesId = dramaOpenSeries,
                        onOpenSeriesConsumed = { dramaOpenSeries = null },
                    )
                    HomeTab.HONGGUO -> com.aiotvlauncher.feature.hongguo.HongguoTabScreen(
                        modifier = Modifier.fillMaxSize(),
                        onReturnToNav = { focusTopNav() },
                    )
                    HomeTab.READER -> ReaderScreen(
                        // 不在这里留顶栏高度：阅读页会自己判断——
                        // 列表页留 74dp 给顶栏，阅读/详情沉浸时留 0，
                        // 否则收起顶栏后正文上方会空出一条死区（实测很明显）。
                        modifier = Modifier.fillMaxSize(),
                        openBookId = readerOpenBook,
                        // 「我的」页点小说/漫画：直接进阅读器正文，不停在书籍详情页
                        openBookDirect = true,
                        onOpenBookConsumed = { readerOpenBook = null },
                    )
                    HomeTab.LIBRARY -> LibraryScreen(
                        // 沉浸式：内容自己铺满，不再给顶栏留 74dp
                        modifier = Modifier.fillMaxSize(),
                        onOpenItem = { item ->
                            // 「我的」页的收藏 / 继续观看 / 最近播放：一律跳过详情页直接起播。
                            when {
                                // 短剧收藏存的是 drama:<series_id>，采集站里根本没有这些剧，
                                // 让它走影视页的「按标题搜片源」只会空转卡在加载层。
                                // 这里直接解析分集 + 取流，播放器自带连播队列。
                                item.id.startsWith("hongguo:") -> {
                                    val sid = item.id.removePrefix("hongguo:")
                                    directPlayScope.launch {
                                        val hist = runCatching {
                                            com.aiotvlauncher.data.db.LibraryStore.progress(item.id)
                                        }.getOrNull()
                                        val epIdx = (hist?.episodeIndex ?: 0).coerceAtLeast(0)
                                        val r = com.aiotvlauncher.feature.hongguo.HongguoEngine.playFromLibrary(
                                            context = appContext,
                                            seriesId = sid,
                                            title = item.name,
                                            cover = item.pic,
                                            episodeIndex = epIdx,
                                            resumeMs = hist?.positionMs ?: 0L,
                                        )
                                        r.exceptionOrNull()?.let { e ->
                                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                android.widget.Toast.makeText(
                                                    appContext,
                                                    "直接播放失败：${e.message ?: "未知原因"}",
                                                    android.widget.Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                }
                                item.id.startsWith("drama:") -> {
                                    val sid = item.id.removePrefix("drama:")
                                    directPlayScope.launch {
                                        val r = com.aiotvlauncher.feature.library.DirectPlay.playDrama(
                                            appContext, sid, item.name, item.pic, item.desc,
                                        )
                                        r.exceptionOrNull()?.let { e ->
                                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                android.widget.Toast.makeText(
                                                    appContext,
                                                    "直接播放失败：${e.message ?: "未知原因"}",
                                                    android.widget.Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                }
                                // 影视 / 电影：带上上次播成功的线路，DetailScreen 会直接起播；
                                // 线路缓存缺失时才回退搜片源（那一层现在有返回键和超时）。
                                else -> {
                                    SearchHub.open(item, playDirect = true)
                                    selected = HomeTab.MEDIA
                                }
                            }
                        },
                        onOpenSeries = { seriesId ->
                            // 下载页的「去详情」：切到短剧 Tab 并让它直开这部剧
                            dramaOpenSeries = seriesId
                            selected = HomeTab.DRAMA
                        },
                        onOpenBook = { bookId ->
                            // 漫画收藏点开：切到阅读 Tab 并直开详情（阅读页承载章节与进度）
                            readerOpenBook = bookId
                            selected = HomeTab.READER
                        },
                        onOpenProviderEntry = { providerKey, entry ->
                            // 扩展源 / 脚本源收藏点开：切到影视 Tab 直开对应扩展源条目
                            SearchHub.openProviderEntry(providerKey, entry)
                            selected = HomeTab.MEDIA
                        },
                    )
                    HomeTab.STORE -> com.aiotvlauncher.feature.store.StoreScreen(Modifier.fillMaxSize())
                    HomeTab.SETTINGS -> SettingsScreen(Modifier.fillMaxSize())
                }
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .nestedScroll(navScrollConnection)
        ) {
            if (lowEnd) {
                val padTop = if (isImmersiveTab(selected, searchOpen)) 0.dp else nonImmersiveInsetTop
                val padBottom = if (isImmersiveTab(selected, searchOpen)) 0.dp else nonImmersiveInsetBottom
                Box(Modifier.fillMaxSize().padding(top = padTop, bottom = padBottom)) {
                    renderTabContent(selected, searchOpen)
                }
            } else {
                Crossfade(
                    targetState = selected to searchOpen,
                    animationSpec = tween(durationMillis = 180),
                    label = "tabContent",
                ) { (tab, searching) ->
                    val padTop = if (isImmersiveTab(tab, searching)) 0.dp else nonImmersiveInsetTop
                    val padBottom = if (isImmersiveTab(tab, searching)) 0.dp else nonImmersiveInsetBottom
                    Box(Modifier.fillMaxSize().padding(top = padTop, bottom = padBottom)) {
                        renderTabContent(tab, searching)
                    }
                }
            }
        }

        // ── 导航栏显隐：按「内容消费状态」集中计算 ──
        //
        // 规则（和需求逐条对应）：
        // · 音乐：**真的在播**才隐藏；暂停、播完、切歌失败（playing=false）立刻恢复；
        //   正在放歌时仍允许按 ↑ 临时唤出，否则「听歌时切不了 Tab」；
        // · 阅读：正文/漫画页**加载成功**才隐藏；详情页、目录、加载失败都保持显示；
        // · 影视 / B站 / 短剧 / 直播：播放器浮层（PlaybackHub）打开才隐藏，
        //   回到详情页就恢复 —— 详情页不是「核心消费态」；
        // · 订阅、输入这类 App 级弹层：打开期间隐藏；
        // · 其余页面（应用、设置、我的）：常显。
        //
        // 每次状态变化都**整体重算** hold 集合（见 ShellChrome.apply），
        // 所以切 Tab / 返回都不会留下上一次的隐藏状态。
        val playerOpen = PlaybackHub.request != null
        val modalOpen = SubscribeHub.visible || com.aiotvlauncher.ui.components.InputPanelHub.visible
        // 页面内的全屏覆盖层（选线路/选集/评论/源设置…）：打开时收起 Tab 栏，
        // 否则浮在最上面的导航会压住覆盖层的标题（4.9 的截图就是这个重叠）。
        val overlayOpen = NavSignals.overlayOpen
        val musicTab = selected == HomeTab.MUSIC && !searchOpen
        var resumeTick by remember { mutableIntStateOf(0) }

        val chromeLifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(chromeLifecycle) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    // 切后台：先把 hold 清干净。否则回来时导航还藏着一半，
                    // 而音乐/阅读页可能已经因为系统回收没来得及释放。
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> ShellChrome.clear()
                    androidx.lifecycle.Lifecycle.Event.ON_RESUME -> resumeTick++
                    else -> Unit
                }
            }
            chromeLifecycle.lifecycle.addObserver(observer)
            onDispose { chromeLifecycle.lifecycle.removeObserver(observer) }
        }

        var wasPlayerOpen by remember { mutableStateOf(false) }

        LaunchedEffect(
            playerOpen,
            modalOpen,
            overlayOpen,
            musicTab,
            com.aiotvlauncher.data.music.MusicPlayer.playing,
            com.aiotvlauncher.data.music.MusicPlayerUi.fullscreen,
            com.aiotvlauncher.ui.shell.NavSignals.readerReading,
            // 海报墙的滚动标志也必须是 key：它变化时才能重算 holds 并把导航放出来
            com.aiotvlauncher.ui.shell.NavSignals.mediaScrolled,
            resumeTick,
            selected,
            searchOpen,
        ) {
            if (wasPlayerOpen && !playerOpen) {
                // 退出全屏播放器恢复顶栏时禁止顶栏自动抢焦点，
                // 让底层页面（如 B 站详情页/海报墙原卡片）自行保持或恢复焦点。
                navFocusArmed = false
            }
            wasPlayerOpen = playerOpen
            val holds = buildMap {
                if (playerOpen) put("player", false)
                if (modalOpen) put("modal", false)
                if (overlayOpen) put("overlay", false)
                // 进入音乐全屏播放页 / 歌词页时默认隐藏全局顶栏且不随方向键误召唤，避免与播放页顶栏重叠；
                // 列表/发现页播放时导航保持可见，便于切 Tab。
                if (musicTab && com.aiotvlauncher.data.music.MusicPlayerUi.fullscreen) {
                    put("music", false)
                }
                if (selected == HomeTab.READER && !searchOpen &&
                    com.aiotvlauncher.ui.shell.NavSignals.readerReading
                ) put("reader", false)
                // 影视首页海报墙：向下滚出一屏后收起导航（summon=false —— 想切 Tab 得先滚回顶部
                // 或按返回键，这正是这次要求的交互）
                if (selected == HomeTab.MEDIA && !searchOpen &&
                    com.aiotvlauncher.ui.shell.NavSignals.mediaScrolled
                ) put("media", false)
            }
            ShellChrome.apply(holds)
        }

        // 导航收起时，如果焦点还停在被收起的顶栏上，把它挪回内容区。
        // AnimatedVisibility 的退出动画有 160ms，期间胶囊仍在组合里；不主动移焦点的话
        // 遥控器确认键会打在一个已经看不见的控件上，表现为"按了没反应"。
        LaunchedEffect(ShellChrome.topBarVisible) {
            if (!ShellChrome.topBarVisible && navBarFocused) {
                delay(80)
                runCatching { focusManager.moveFocus(contentFocusDir) }
            }
        }

        // 离开阅读 Tab 时兜底复位（页面 onDispose 之外的第二个保险）
        LaunchedEffect(selected) {
            if (selected != HomeTab.READER) com.aiotvlauncher.ui.shell.NavSignals.reset()
        }

        // 平板横竖屏旋转或切换手机/电视界面模式时，非沉浸态强制确保导航栏可见
        LaunchedEffect(navCfg.orientation, navCompact) {
            if (!playerOpen && !modalOpen && !overlayOpen && !autoHideActive) {
                ShellChrome.show()
            }
        }

        // 顶栏用 AnimatedVisibility：隐藏时整条移出 Composition。
        //
        // 上一版是"常驻合成 + alpha=0"，隐藏后胶囊仍在布局里，
        // 鼠标点原位置仍会命中看不见的按钮（用户复现的点击穿透 bug）。
        // 移出 Composition 后命中区域一并消失，点击落到下面的内容上。
        AnimatedVisibility(
            visible = ShellChrome.topBarVisible,
            // 从内容态退出时「向上滑出 + 淡出」，恢复时「向下滑入 + 淡入」：
            // 和 iOS/Apple TV 的导航栏回弹方向一致，180ms 内完成，不打断播放。
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) {
                if (navPos.atBottom) it else -it
            },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(160)) {
                if (navPos.atBottom) it else -it
            },
            // 顶部不再铺任何底色（用户明确要求去掉那层"黑布"）：
            // 白字可读性改由每颗胶囊自己的文字阴影保证（见 TopTabBar.TabPill）。
            // 也不再把整条栏下移 —— 只有一行，与 Aerial 的时钟/状态胶囊同高。
            // **本项目定制**：四角预设决定贴哪一边，方向微调在其上叠加平移。
            modifier = Modifier
                .align(if (navPos.atBottom) Alignment.BottomCenter else Alignment.TopCenter)
                .let {
                    if (navCompact || navPortrait) {
                        if (navPos.atBottom) it.navigationBarsPadding() else it.statusBarsPadding()
                    } else it
                }
                .offset(y = navOffsetY.dp),
        ) {
            TopTabBar(
                modifier = Modifier,
                alignEnd = navPos.atEnd,
                atBottom = navPos.atBottom,
                offsetX = navOffsetX,
                externalTabs = activeExternalTabs,
                selectedExternalId = activeExternalPluginId,
                onSelectExternal = { extId ->
                    searchOpen = false
                    activeExternalPluginId = extId
                    tabSwitchTick++
                },
                endPad = if (compact) 12.dp else END_PAD,
                tabs = TopNavPrefs.visible,
                selected = selected,
                onHide = {
                    val moved = runCatching { focusManager.moveFocus(contentFocusDir) }.getOrDefault(false)
                    if (!moved) {
                        com.aiotvlauncher.ui.shell.NavSignals.requestContentFocus()
                    }
                    // 不再 clearFocus：清焦后系统会把初始焦点派给顶栏第一个可聚焦项
                    // （左上角放大镜），这就是「按个确定焦点就跳回搜索按钮」的来源。
                    if (!homePinned) ShellChrome.hide()
                },
                onSelect = {
                    val targetTab = it
                    runCatching {
                        searchOpen = false
                        activeExternalPluginId = null
                        dramaOpenSeries = null
                        readerOpenBook = null
                        com.aiotvlauncher.feature.search.SearchReturnHub.clear()
                        selected = targetTab
                        // 焦点移到内容由下面延迟任务完成：切页瞬间新页还没组合出来，
                        // 立刻 moveFocus 必然失败，旧代码接着 clearFocus 就把焦点甩给了放大镜。
                        tabSwitchTick++
                    }.onFailure {
                        com.aiotvlauncher.data.diag.LogFacade.w("NextTVNav", "切 Tab 失败（${it.javaClass.simpleName}）：${it.message}", it)
                        runCatching { selected = targetTab }
                    }
                },
                onSearch = {
                    if (searchOpen) closeSearch() else openSearch()
                    // 同样不 clearFocus，让焦点留在用户刚按下的按钮上
                },
                searchActive = searchOpen,
                primaryCount = 15,
                // 隐藏（含退出动画）期间胶囊不可聚焦：焦点不会被留在一个看不见的按钮上
                focusable = ShellChrome.topBarVisible,
                // 自动隐藏模式下"任意键唤出"不抢焦点；↑ 唤出/切 Tab 才抢
                autoFocus = navFocusArmed,
                onBarFocusChanged = { navBarFocused = it },
                // 返回键要把焦点送回当前 Tab：请求器由外壳持有（见上面的 BackHandler）
                barFocus = topBarFocus,
            )
        }

        // 播放是沉浸的：盖住顶栏，而不是塞在内容区里
        PlaybackHub.request?.let { req ->
            // 看完一部自动续播下一季/换剧时会替换整个 Request。不给 key 的话
            // PlayerScreen 的 remember 会沿用上一部剧的 lines / episodeIndex / player，
            // 表现为「标题换了但还在播旧画面」。同包内不调 PlaybackHub.open，重建是安全的。
            androidx.compose.runtime.key(req) {
                PlayerScreen(request = req, onClose = { PlaybackHub.close() })
            }
        }

        // 订阅面板做成 App 级浮层，影视页和设置页共用
        if (SubscribeHub.visible) {
            val ctx = LocalContext.current
            val scope = rememberCoroutineScope()
            SubscribePanel(
                current = TvBoxStore.sourceUrl,
                loading = TvBoxStore.loading,
                error = TvBoxStore.error,
                subs = TvBoxStore.subs,
                onDismiss = { SubscribeHub.close() },
                // 追加，不覆盖：多仓多源共存
                onSubmit = { url ->
                    scope.launch { TvBoxStore.addSubscription(ctx, url) }
                },
                onRemove = { url -> TvBoxStore.removeSubscription(ctx, url) },
                onRefreshAll = { scope.launch { TvBoxStore.refreshAll(ctx) } },
                onClear = { TvBoxStore.clear(ctx) },
            )
        }

        // jar 运行时面板同样是 App 级浮层：影视 → 源设置 / 站点列表 / 设置 → 影视源
        // 三个入口都能打开，且不受高级模式解锁状态影响。
        if (com.aiotvlauncher.feature.media.JarRuntimeHub.visible) {
            com.aiotvlauncher.feature.media.JarRuntimePanel(
                onDismiss = { com.aiotvlauncher.feature.media.JarRuntimeHub.close() },
            )
        }

        // 启动后延迟 2.5 秒后台静默检查在线更新；发现未忽略的新版直接弹窗提示升级
        LaunchedEffect(Unit) {
            delay(2_500L)
            com.aiotvlauncher.data.update.AppUpdater.checkForUpdate(appContext, manual = false)
        }
        if (com.aiotvlauncher.data.update.AppUpdater.dialogVisible && PlaybackHub.request == null) {
            com.aiotvlauncher.feature.settings.AppUpdateDialog()
        }
    }
}

/** 「自动隐藏」模式下，导航出现后多久没有输入就收起（焦点在导航上时不计时）。 */
private const val NAV_AUTO_HIDE_MS = 5_000L

/**
 * 顶栏右侧留白（所有页面统一）。
 *
 * 132dp 是 5.6.8 及更早版本的端距，也是 Aerial 顶部边距（40dp）的整数倍余量；
 * 任何按页面分支的取值都会让 Tab 整排横移，这里刻意保持单一常量。
 */
private val END_PAD = 132.dp
