package com.aiotvlauncher.feature.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
import com.aiotvlauncher.data.providers.ReaderSource
import com.aiotvlauncher.data.reader.ReaderException
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.data.reader.ReaderSearchHub
import com.aiotvlauncher.data.reader.ReaderSettings
import com.aiotvlauncher.data.reader.TextCodec
import com.aiotvlauncher.data.reader.TxtReaderSource
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.PosterCard
import com.aiotvlauncher.ui.components.gridColumns
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 打开一章时后台预取的后续章数（预取太多会拖慢弱网站点，3 章够覆盖两次翻页）。 */
private const val PREFETCH_CHAPTERS = 3

/**
 * 阅读 Tab（小说 / 漫画）。
 *
 * ## 三层结构
 * ```
 * 书架（ReaderHub.shelf）              ← 本机收藏，不依赖网络
 *   ↓ 点一本书
 * 详情（目录 + 简介 + 继续读 + 换封面）
 *   ↓ 点一章
 * 阅读器（连续滚动 / 双栏分页 / 漫画翻页）
 * ```
 *
 * ## 沉浸式页面的顶栏留白
 * 顶栏在阅读/详情时会收起（[com.aiotvlauncher.ui.shell.ShellChrome]），
 * 但上层之前仍然给整页留了 `TopBarHeight` 的 padding ——
 * 结果就是正文上方空出一条 74dp 的死区。现在改成：
 * **非沉浸页自己留出顶栏高度，沉浸页不再留**。
 */
@Composable
fun ReaderScreen(
    modifier: Modifier = Modifier,
    /** 外部指定要直接打开的书（从书架跳进来）。 */
    openBookId: String? = null,
    /** 「我的」页点小说/漫画：目录加载完直接进阅读器正文，不停在书籍详情。 */
    openBookDirect: Boolean = false,
    onOpenBookConsumed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    /** 「我的」页直达阅读：记住要自动打开正文的书，等目录加载完再消费。 */
    var directReadId by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(0) } // 0=书架 1=发现
    var detail by remember { mutableStateOf<ReaderBook?>(null) }
    var chapters by remember { mutableStateOf<List<ReaderChapter>>(emptyList()) }
    /** 用户打开的章节（锚点）：换章、切编码都从它出发。 */
    var reading by remember { mutableStateOf<ReaderChapter?>(null) }
    /** 当前实际可见的章节：连续阅读时会随着滚动变化，进度按它落库。 */
    var visibleChapter by remember { mutableStateOf<ReaderChapter?>(null) }
    /** 每次"打开某一章"自增，阅读器据此重置滚动位置（而不是每次进度变化都跳回顶部）。 */
    var openToken by remember { mutableIntStateOf(0) }
    var content by remember { mutableStateOf<ReaderContent?>(null) }
    var comic by remember { mutableStateOf<ComicPages?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var resumeChapter by remember { mutableIntStateOf(-1) }
    /** 漫画当前页（第几张），小说恒为 0。 */
    var visiblePage by remember { mutableIntStateOf(0) }
    /** 打开某一话时要定位到的页（续读用）。 */
    var pageSeed by remember { mutableIntStateOf(0) }
    /** 下一章要停在最后一页（双栏从「上一章」回翻时用）。 */
    var startAtLastPage by remember { mutableStateOf(false) }
    /** 续读时记录的页。 */
    var resumePage by remember { mutableIntStateOf(0) }

    /** 正在阅读的源（TXT 的编码状态要从它读）。 */
    /** TXT 实际生效的编码，null = 非 TXT 源。 */
    var txtCharset by remember { mutableStateOf<String?>(null) }
    var txtCharsetAuto by remember { mutableStateOf(true) }

    /** 章节预加载任务；换章时取消上一个，避免请求堆积。 */
    var prefetchJob by remember { mutableStateOf<Job?>(null) }

    // 发现页
    var catalogs by remember { mutableStateOf<List<ProviderCatalog>>(emptyList()) }
    var catalogIndex by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf<List<ProviderEntry>>(emptyList()) }
    /**
     * `catalogs`/`entries` 当前属于哪个源。
     *
     * 换源时是它决定"要不要重拉"：只比较列表是否为空是不够的 ——
     * 上一个源的内容还留在 state 里，会被误认为新源已经有数据了。
     */
    var entriesOwner by remember { mutableStateOf<String?>(null) }

    val source = remember(ReaderHub.activeKey, ReaderHub.revision) { ReaderHub.source() }

    // 当前源用不了（TXT 没填地址 / Legado 规则丢了）时给出明确提示，
    // 否则「发现」页会是一片空白，用户以为是源站没内容。
    LaunchedEffect(ReaderHub.activeKey, ReaderHub.revision) {
        error = if (source == null) ReaderHub.unavailableReason() else null
        // 换源：看过的源直接用缓存目录，没看过的清空等加载，避免显示上一个源的内容
        val cached = com.aiotvlauncher.data.reader.ReaderBrowseCache.get(ReaderHub.activeKey)
        catalogs = cached?.first ?: emptyList()
        entries = cached?.second ?: emptyList()
        entriesOwner = if (cached != null) ReaderHub.activeKey else null
        catalogIndex = 0
    }

    /**
     * 「发现」的数据：进发现页、换源时各拉一次。
     *
     * 放在 effect 里而不是某个按钮的 onClick —— 这样"点书源胶囊换源"也能立刻看到
     * 这个源的内容，而不是先停在书架、还要再点一次「发现」。
     * 命中 [com.aiotvlauncher.data.reader.ReaderBrowseCache] 就直接用，不打网络。
     */
    LaunchedEffect(tab, ReaderHub.activeKey, ReaderHub.revision) {
        if (tab != 1) return@LaunchedEffect
        val src = source ?: return@LaunchedEffect
        val key = ReaderHub.activeKey
        if (entriesOwner == key && entries.isNotEmpty()) return@LaunchedEffect
        loading = true
        error = null
        runCatching { src.catalogs() }
            .onSuccess {
                catalogs = it
                error = null
            }
            .onFailure { error = (it as? ReaderException)?.message ?: it.message ?: "读取目录失败" }
        catalogIndex = 0
        val first = catalogs.firstOrNull()
        if (first != null) {
            runCatching { src.entries(first, 1, null) }
                .onSuccess {
                    entries = it
                    entriesOwner = key
                    // 同一次加载里 catalogs() 可能先失败过一次（站点偶发 500），
                    // 但列表已经拿到了。不清掉旧错误就会出现「HTTP 500（可重试）」
                    // 和一排正常卡片并存的假故障界面。
                    error = null
                }
                .onFailure { error = (it as? ReaderException)?.message ?: it.message ?: "读取内容失败" }
            com.aiotvlauncher.data.reader.ReaderBrowseCache.put(key, catalogs, entries)
        }
        loading = false
    }

    /**
     * 详情页补封面。
     *
     * 本地 TXT 的 `detail()` 只返回书名/章数，不带封面；
     * 而封面是刮削后写进书架条目的。不补这一步的话，
     * 书架上有封面、点进详情页却是黑的（实测就是这样）。
     */
    fun withShelfPoster(rb: ReaderBook): ReaderBook {
        if (!rb.poster.isNullOrBlank()) return rb
        val p = ReaderHub.shelf.firstOrNull {
            it.bookId == rb.id && it.sourceKey == (rb.sourceKey ?: ReaderHub.activeKey)
        }?.poster
        return if (p != null) rb.copy(poster = p) else rb
    }

    /** 详情加载的公共逻辑（书架、发现、全局搜索三条入口共用）。 */
    suspend fun loadDetail(src: ReaderSource, entry: ProviderEntry) {
        loading = true
        error = null
        runCatching {
            val rb = src.detail(entry) ?: throw ReaderException("没找到这本书")
            withShelfPoster(rb) to src.chapters(rb)
        }.onSuccess { (rb, chs) ->
            detail = rb
            chapters = chs
            val shelfBook = ReaderHub.shelf.firstOrNull {
                it.bookId == rb.id && it.sourceKey == (rb.sourceKey ?: src.key)
            }
            // 进度里同时存着"第几章"和"第几页"（漫画用 offset 存页码）
            val progress = shelfBook?.let { LibraryStore.reading(it.id) }
                ?: LibraryStore.reading("${rb.sourceKey}#${rb.id}")
            resumeChapter = progress?.chapterIndex ?: -1
            resumePage = progress?.offset ?: 0
        }.onFailure {
            error = (it as? ReaderException)?.message ?: "打开失败：${it.message}"
        }
        loading = false
    }

    // 打开指定的书（书架里点进来）
    LaunchedEffect(openBookId, ReaderHub.revision) {
        val id = openBookId ?: return@LaunchedEffect
        val book = ReaderHub.shelf.firstOrNull { it.id == id } ?: run {
            onOpenBookConsumed()
            return@LaunchedEffect
        }
        if (detail?.id == book.bookId) {
            onOpenBookConsumed()
            return@LaunchedEffect
        }
        val src = ReaderHub.source(book.sourceKey) ?: run {
            error = "这本书的源已被删除"
            onOpenBookConsumed()
            return@LaunchedEffect
        }
        if (openBookDirect) directReadId = id
        loadDetail(src, ProviderEntry(id = book.bookId, title = book.title, kind = book.kind))
        onOpenBookConsumed()
    }

    // 全局搜索点了一本书 → 切到对应源并直开详情
    LaunchedEffect(Unit) {
        val pending = ReaderSearchHub.consume() ?: return@LaunchedEffect
        ReaderHub.setActive(context, pending.sourceKey)
        val src = ReaderHub.source(pending.sourceKey) ?: run {
            error = "这本书的书源已不可用"
            return@LaunchedEffect
        }
        loadDetail(src, pending.entry)
    }

    /**
     * 后台预取当前章之后 [PREFETCH_CHAPTERS] 章正文。
     *
     * - 触发时机：每打开一章（缓存命中或网络拉取成功）后；
     * - 失败策略：每章最多试 2 次（间隔 800ms），仍失败就停 —— 站点挂了时不要连续打十几个请求；
     * - 换章时取消上一个预取任务，避免用户快速翻页导致请求堆积。
     */
    fun prefetchAfter(index: Int, sourceKey: String) {
        val d = detail ?: return
        if (d.kind == MediaKind.COMIC) return
        val src = ReaderHub.source(sourceKey) ?: return
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            for (step in 1..PREFETCH_CHAPTERS) {
                val ch = chapters.getOrNull(index + step) ?: break
                if (com.aiotvlauncher.data.reader.ChapterCache.contains(sourceKey, ch.id)) continue
                var ok = false
                for (attempt in 1..2) {
                    val c = runCatching { src.content(ch, d) }.getOrNull()
                    if (c != null) {
                        com.aiotvlauncher.data.reader.ChapterCache.put(sourceKey, c)
                        ok = true
                        break
                    }
                    if (attempt == 1) kotlinx.coroutines.delay(800)
                }
                if (!ok) break
            }
        }
    }

    /** 打开目录里的第 N 章。 */
    fun openChapter(index: Int, lastPage: Boolean = false) {
        val d = detail ?: return
        val ch = chapters.getOrNull(index) ?: return
        val src = ReaderHub.source(d.sourceKey ?: ReaderHub.activeKey) ?: return
        reading = ch
        visibleChapter = ch
        // 续读那一话要从上次的页开始；翻到别的话则从第一页
        val seedPage = if (index == resumeChapter) resumePage else 0
        visiblePage = seedPage
        pageSeed = seedPage
        // 「上一章」翻回来时落在末页：双栏才用得到，漫画/单栏忽略
        startAtLastPage = lastPage
        openToken++
        comic = null
        error = null
        val sourceKey = d.sourceKey ?: ReaderHub.activeKey

        // 预加载命中：正文已经在缓存里，直接出，不转圈
        if (d.kind != MediaKind.COMIC) {
            val cached = com.aiotvlauncher.data.reader.ChapterCache.get(sourceKey, ch.id)
            if (cached != null) {
                content = cached
                loading = false
                prefetchAfter(index, sourceKey)
                return
            }
        }

        content = null
        loading = true
        scope.launch {
            runCatching {
                if (d.kind == MediaKind.COMIC) {
                    comic = src.images(ch, d) ?: throw ReaderException("这一话取不到图片")
                    content = null
                } else {
                    val c = src.content(ch, d) ?: throw ReaderException("这一章取不到正文")
                    com.aiotvlauncher.data.reader.ChapterCache.put(sourceKey, c)
                    content = c
                    (src as? TxtReaderSource)?.let { t ->
                        txtCharset = t.effectiveCharset
                        txtCharsetAuto = t.charsetAuto
                    }
                    comic = null
                }
            }.onFailure {
                error = (it as? ReaderException)?.message ?: "加载失败：${it.message}"
            }
            loading = false
            prefetchAfter(index, sourceKey)
        }
    }

    // 「我的」页点小说/漫画：目录一就绪就自动打开上次读到的章节（没有记录则第 1 章），
    // 用户看到的是阅读器正文而不是书籍详情页。放在 openChapter 定义之后才能调用它。
    LaunchedEffect(directReadId, detail?.id, chapters.size) {
        if (directReadId == null || detail == null || chapters.isEmpty()) return@LaunchedEffect
        directReadId = null
        val index = resumeChapter.takeIf { it in chapters.indices } ?: 0
        openChapter(index)
    }

    /** 翻到上一章/下一章。以"当前可见章"为基准：连续阅读时更符合用户直觉。 */
    fun flip(delta: Int, lastPage: Boolean = false) {
        val cur = visibleChapter ?: reading ?: return
        val idx = chapters.indexOfFirst { it.id == cur.id }
        if (idx < 0) return
        val next = idx + delta
        if (next in chapters.indices) openChapter(next, lastPage)
    }

    /** 手动切换 TXT 编码：重建源实例并按当前章重新解析。 */
    fun changeCharset(choice: String) {
        val d = detail ?: return
        val key = d.sourceKey ?: ReaderHub.activeKey
        val location = ReaderHub.sources.firstOrNull { it.key == key }?.location ?: return
        ReaderSettings.setTxtCharset(location, choice)
        ReaderHub.reloadSource(key)
        txtCharset = null
        val idx = chapters.indexOfFirst { it.id == (visibleChapter ?: reading)?.id }
        if (idx >= 0) {
            openChapter(idx)
            notice = "已切换到 ${if (choice == TextCodec.AUTO) "自动识别" else choice}"
        }
    }

    // 阅读中保存进度（每换一章 / 连续滚动到新章 / 退出时）
    var lastSaved by remember { mutableStateOf("") }
    LaunchedEffect(visibleChapter, visiblePage, detail) {
        val d = detail ?: return@LaunchedEffect
        val ch = visibleChapter ?: return@LaunchedEffect
        // 必须同时匹配 sourceKey：所有本地 TXT 书的 bookId 都是 "book"，
        // 只按 bookId 找会把进度写到另一本 TXT 上（实测：读完 219 章，
        // 详情页仍显示旧的 698 章，因为进度写进了同书架的《Z世代艺术家》）。
        val sourceKey = d.sourceKey ?: ReaderHub.activeKey
        val shelfBook = ReaderHub.shelf.firstOrNull {
            it.bookId == d.id && it.sourceKey == sourceKey
        }
        val bookId = shelfBook?.id ?: "$sourceKey#${d.id}"
        // 去重键要带上章节：只比 bookId 的话，一本书只在第一次打开时落库，
        // 后续换章/连续滚动都不会更新（续读会永远停在第 1 章）
        // 去重键要带页码：漫画同一话内翻页也要更新"第几页"，否则续读永远回到第一页
        val stamp = "$bookId|${ch.id}|$visiblePage"
        if (stamp == lastSaved) return@LaunchedEffect
        lastSaved = stamp
        LibraryStore.saveReading(
            bookId = bookId,
            kind = d.kind,
            title = d.title,
            chapterId = ch.id,
            chapterIndex = ch.index,
            chapterTitle = ch.title,
            // 小说没有页码概念，恒 0；漫画存当前页（第几张）
            offset = visiblePage,
            totalChapters = chapters.size,
        )
    }

    // 返回层级：阅读器 → 详情 → 列表
    BackHandler(enabled = reading != null || detail != null) {
        // 正在看书时先退回详情；等从详情再按返回才回搜索结果
        if (reading == null && detail != null && com.aiotvlauncher.feature.search.SearchReturnHub.consume()) return@BackHandler
        when {
            reading != null -> {
                reading = null
                visibleChapter = null
                content = null
                comic = null
            }
            detail != null -> {
                detail = null
                chapters = emptyList()
                error = null
            }
        }
    }

    // 导航栏是否隐藏只看「是否真的在读正文」：
    // · 打开章节且正文/漫画页**加载成功** → 隐藏（方向键归翻页用，禁止 ↑ 唤出）；
    // · 详情页 / 目录 / 加载中 / 加载失败 → 保持显示，否则用户会被困在没有导航的错误页；
    // · 退出阅读（返回列表或详情）→ 立即恢复。
    val immersive = reading != null || detail != null
    val readingNow = reading != null && (content != null || comic != null)
    androidx.compose.runtime.LaunchedEffect(readingNow) {
        com.aiotvlauncher.ui.shell.NavSignals.updateReaderReading(readingNow)
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { com.aiotvlauncher.ui.shell.NavSignals.updateReaderReading(false) }
    }

    // 顶栏让位由外壳统一处理（导航可见时内容整体下移 74dp，正文时导航隐藏、下移归零），
    // 阅读页自己不再叠一层 padding，否则会出现 142dp 的双重留白。
    //
    // 阅读时方向键全部归翻页，控制条（分栏/字体/目录…）默认收起：
    // 按下遥控器「菜单键」才呼出，并把焦点直接落到功能按钮上（见 ReaderView）。
    // 放在最外层 preview 阶段统一拦截，焦点在正文区还是按钮上都能收到。
    var readerControls by remember { mutableStateOf(false) }
    Box(
        modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                if (reading != null && ev.type == KeyEventType.KeyDown && ev.key == Key.Menu) {
                    readerControls = !readerControls
                    true
                } else false
            },
    ) {
        when {
            reading != null -> {
                val ch = reading!!
                val idx = chapters.indexOfFirst { it.id == (visibleChapter ?: ch).id }
                val isComic = (detail?.kind ?: MediaKind.NOVEL) == MediaKind.COMIC
                if (isComic) {
                    // 漫画：图片阅读器（连续滚动 / 整页翻页 + 缩放 + 预加载）。
                    // 与小说阅读器共用进度、章节切换和沉浸逻辑，只是渲染换了。
                    ComicReaderView(
                        chapter = ch,
                        pages = comic,
                        loading = loading,
                        error = error,
                        chapters = chapters,
                        openToken = openToken,
                        hasPrev = idx > 0,
                        hasNext = idx >= 0 && idx < chapters.lastIndex,
                        initialPage = pageSeed,
                        onPrev = { flip(-1) },
                        onNext = { flip(1) },
                        onCatalog = {
                            reading = null
                            visibleChapter = null
                            content = null
                            comic = null
                        },
                        onBack = {
                            reading = null
                            visibleChapter = null
                            content = null
                            comic = null
                        },
                        onActiveChapter = { active ->
                            if (visibleChapter?.id != active.id) visibleChapter = active
                        },
                        onPageChanged = { p -> if (visiblePage != p) visiblePage = p },
                        controlsVisible = readerControls,
                        onControlsDismiss = { readerControls = false },
                        onToggleControls = { readerControls = !readerControls },
                        loadPages = { target ->
                            val d = detail ?: return@ComicReaderView null
                            val src = ReaderHub.source(d.sourceKey ?: ReaderHub.activeKey)
                                ?: return@ComicReaderView null
                            runCatching { src.images(target, d) }.getOrNull()
                        },
                    )
                } else ReaderView(
                    chapter = ch,
                    content = content,
                    comic = comic,
                    loading = loading,
                    error = error,
                    kind = detail?.kind ?: MediaKind.NOVEL,
                    chapters = chapters,
                    openToken = openToken,
                    hasPrev = idx > 0,
                    hasNext = idx >= 0 && idx < chapters.lastIndex,
                    txtCharset = txtCharset,
                    txtCharsetAuto = txtCharsetAuto,
                    onPrev = { flip(-1) },
                    onNext = { flip(1) },
                    onPrevAtLast = { flip(-1, lastPage = true) },
                    initialPage = pageSeed,
                    startAtLastPage = startAtLastPage,
                    onConsumedStartAtLast = { startAtLastPage = false },
                    onPageChanged = { p, _ -> if (visiblePage != p) visiblePage = p },
                    onCatalog = {
                        reading = null
                        visibleChapter = null
                        content = null
                        comic = null
                    },
                    onBack = {
                        reading = null
                        visibleChapter = null
                        content = null
                        comic = null
                    },
                    onCharsetChange = { changeCharset(it) },
                    loadContent = { target ->
                        val d = detail ?: return@ReaderView null
                        val key = d.sourceKey ?: ReaderHub.activeKey
                        // 连续滚动续章也先看预加载缓存
                        com.aiotvlauncher.data.reader.ChapterCache.get(key, target.id)
                            ?: run {
                                val src = ReaderHub.source(key) ?: return@ReaderView null
                                runCatching { src.content(target, d) }.getOrNull()
                                    ?.also { com.aiotvlauncher.data.reader.ChapterCache.put(key, it) }
                            }
                    },
                    onActiveChapter = { active ->
                        if (visibleChapter?.id != active.id) visibleChapter = active
                    },
                    controlsVisible = readerControls,
                    onControlsDismiss = { readerControls = false },
                    onToggleControls = { readerControls = !readerControls },
                )
            }

            detail != null -> ReaderDetailView(
                book = detail!!,
                chapters = chapters,
                resumeChapter = resumeChapter,
                chapterCount = chapters.size,
                onBack = { detail = null; chapters = emptyList() },
                onOpen = { openChapter(it) },
                onShelfToggle = {
                    val d = detail!!
                    val id = "${d.sourceKey}#${d.id}"
                    if (ReaderHub.onShelf(id)) {
                        ReaderHub.removeFromShelf(id)
                        notice = "已从书架移除"
                    } else {
                        ReaderHub.addToShelf(
                            ReaderHub.ShelfBook(
                                id = id,
                                title = d.title,
                                author = d.author,
                                poster = d.poster,
                                kind = d.kind,
                                sourceKey = d.sourceKey ?: ReaderHub.activeKey,
                                bookId = d.id,
                                chapterCount = chapters.size,
                            )
                        )
                        notice = "已加入书架"
                    }
                },
                onRescrape = {
                    val d = detail!!
                    val shelfId = "${d.sourceKey}#${d.id}"
                    scope.launch {
                        notice = "正在查找封面…"
                        val poster = ReaderHub.scrapeCover(shelfId, d.title, d.author)
                        if (poster != null) {
                            detail = d.copy(poster = poster)
                            notice = "封面已更新"
                        } else {
                            notice = "没找到匹配「${d.title}」的封面"
                        }
                    }
                },
            )

            else -> Column(Modifier.fillMaxSize().padding(start = Metrics.pagePad(), end = Metrics.pagePad())) {
                // 第一行：一级入口。
                //
                // 书架与「发现」是**平级**的两件事：书架是本机收藏（跨源、不随源变化），
                // 「发现」才是"某个书源里有什么"。之前把书源胶囊放在这一行、
                // 书架/发现放在下一行，看起来就像"书架属于当前源"——
                // 换源后仍然停在书架，还得再点一次「发现」才看得到内容。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "阅读",
                        color = Palette.TextPrimary,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.width(18.dp))
                    ReaderTabChip("书架 ${ReaderHub.shelf.size}", tab == 0) { tab = 0 }
                    ReaderTabChip("发现", tab == 1) { tab = 1 }
                    Spacer(Modifier.weight(1f))
                    FocusableTile(
                        corner = 16.dp,
                        focusedScale = 1.04f,
                        baseColor = Color(0x14FFFFFF),
                        focusedColor = Color(0x26FFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        // 之前这里跳到「片源接入」（视频源），不是书源页 —— 实测点进去找不到书源设置
                        onClick = { com.aiotvlauncher.ui.shell.AppNav.goSettings("书源") },
                    ) {
                        Text(
                            "书源设置",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                // 第二行：书源胶囊。**只在「发现」里出现** ——
                // 书源回答的是"去哪儿找书"，书架回答的是"我已经有哪些书"，
                // 两者不是一个维度，混在一行只会让人以为书架跟着源走。
                //
                // 点胶囊 = 换源 + 立刻看这个源的内容（不等用户再点一次「发现」）。
                if (tab == 1) {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 只列 [ReaderHub.sourceBar]：可用的**站点源**。
                        // 本地导入的 TXT 不在这里 —— 它是一本书（在书架里），
                        // 不是"能用来找书的源"。之前直接列 `sources.filter { ready }`，
                        // 每导入一本 txt 就多一个胶囊，用户看到"诡秘之主"混在速读谷、
                        // 新笔趣阁中间，误以为是书源。
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            // 源胶囊属于高级模式：未解锁时两个源（含用户导入的站点源）
                            // 都不出现，只保留书架/发现一级入口和右侧的刷新。
                            items(
                                if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) ReaderHub.sourceBar()
                                else emptyList()
                            ) { e ->
                                val selected = e.key == ReaderHub.activeKey
                                FocusableTile(
                                    corner = 14.dp,
                                    focusedScale = 1.04f,
                                    baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
                                    focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
                                    borderColor = Color.Transparent,
                                    focusedBorderColor = Palette.FocusRing,
                                    onClick = {
                                        ReaderHub.setActive(context, e.key)
                                        // 换源即看内容：停在书架上看不到这个源有什么
                                        tab = 1
                                    },
                                ) {
                                    Text(
                                        e.name,
                                        color = if (selected) Palette.Ink else Palette.TextSecondary,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            if (source?.canSearch == true) "找书用顶部放大镜" else "当前源不支持搜索",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.width(10.dp))
                        // 手动刷新：清正文缓存 + 重建源实例 + 重拉当前章。
                        // 换源后如果目录/正文没跟上，或章节抓取卡住，点这里强制来一遍。
                        FocusableTile(
                            corner = 16.dp,
                            focusedScale = 1.04f,
                            baseColor = Color(0x14FFFFFF),
                            focusedColor = Color(0x26FFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = {
                                val d = detail
                                if (d != null) {
                                    val key = d.sourceKey ?: ReaderHub.activeKey
                                    val idx = chapters.indexOfFirst {
                                        it.id == (visibleChapter ?: reading)?.id
                                    }
                                    notice = "正在刷新…"
                                    com.aiotvlauncher.data.reader.ChapterCache.clear()
                                    com.aiotvlauncher.data.reader.ReaderBrowseCache.clear()
                                    scope.launch {
                                        runCatching { ReaderHub.source(key)?.chapters(d) }
                                            .onSuccess { if (!it.isNullOrEmpty()) chapters = it }
                                        ReaderHub.reloadSource(key)
                                        if (idx >= 0) openChapter(idx)
                                        notice = "已刷新"
                                    }
                                } else {
                                    // 没有打开的书时，「刷新」就是重拉当前源的目录
                                    notice = "正在刷新…"
                                    com.aiotvlauncher.data.reader.ReaderBrowseCache.clear()
                                    entriesOwner = null
                                    entries = emptyList()
                                    catalogs = emptyList()
                                    notice = null
                                }
                            },
                        ) {
                            Text(
                                "刷新",
                                color = Palette.TextSecondary,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                error?.let {
                    Text(it, color = Palette.Warm, fontSize = 12.sp, modifier = Modifier.padding(bottom = 10.dp))
                }
                notice?.let {
                    Text(it, color = Palette.TextMuted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 10.dp))
                }

                if (tab == 0) {
                    if (ReaderHub.shelf.isEmpty()) {
                        ReaderEmpty("书架是空的。到「发现」里找书，或在书源设置里导入一个 TXT。")
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(MediaKind.NOVEL.gridColumns()),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(ReaderHub.shelf, key = { it.id }) { b ->
                                PosterCard(
                                    title = b.title,
                                    cover = b.poster,
                                    width = 150,
                                    subtitle = b.author,
                                    badge = b.chapterCount.takeIf { it > 0 }
                                        ?.let { "$it ${if (b.kind == MediaKind.COMIC) "话" else "章"}" },
                                    kind = b.kind,
                                    onClick = {
                                        scope.launch {
                                            val src = ReaderHub.source(b.sourceKey)
                                            if (src == null) {
                                                error = "这本书的源已删除"
                                                return@launch
                                            }
                                            loadDetail(
                                                src,
                                                ProviderEntry(id = b.bookId, title = b.title, kind = b.kind),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                } else if (!com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
                    // 胶囊藏起来了，就别让「发现」继续从那个隐藏的源拉内容、
                    // 卡在「正在读取…」上：给一个明确的中性空态。
                    ReaderEmpty("书源未启用：去「设置 → 书源」启用一个源。")
                } else {
                    DiscoverPane(
                        sourceKey = ReaderHub.activeKey,
                        catalogs = catalogs,
                        catalogIndex = catalogIndex,
                        entries = entries,
                        loading = loading,
                        videoSource = source is com.aiotvlauncher.data.reader.legado.LegadoReaderSource &&
                            source.isVideo,
                        onCatalog = { idx ->
                            catalogIndex = idx
                            val s = ReaderHub.source() ?: return@DiscoverPane
                            scope.launch {
                                loading = true
                                runCatching { entries = s.entries(catalogs[idx], 1, null) }
                                    .onSuccess {
                                        entriesOwner = ReaderHub.activeKey
                                        error = null
                                    }
                                    .onFailure { error = (it as? ReaderException)?.message }
                                loading = false
                            }
                        },
                        onOpen = { entry ->
                            scope.launch {
                                val s = ReaderHub.source() ?: return@launch
                                // 视频书源（荔枝短剧等）：章节其实是分集、正文其实是播放地址。
                                // 不能再走「详情 → 目录 → 文本排版」，直接起播。
                                if (s is com.aiotvlauncher.data.reader.legado.LegadoReaderSource &&
                                    s.isVideo
                                ) {
                                    loading = true
                                    com.aiotvlauncher.data.reader.VideoBookPlayer
                                        .play(context, s, entry)
                                        .onFailure {
                                            error = (it as? ReaderException)?.message
                                                ?: it.message ?: "起播失败"
                                        }
                                    loading = false
                                    return@launch
                                }
                                runCatching {
                                    val rb = s.detail(entry) ?: throw ReaderException("取不到详情")
                                    withShelfPoster(rb) to s.chapters(rb)
                                }.onSuccess { (rb, chs) ->
                                    detail = rb
                                    chapters = chs
                                    resumeChapter = -1
                                    loading = false
                                }.onFailure {
                                    error = (it as? ReaderException)?.message ?: "打开失败"
                                    loading = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

// ═════════════════════ 发现页 ═════════════════════

@Composable
private fun DiscoverPane(
    sourceKey: String,
    catalogs: List<ProviderCatalog>,
    catalogIndex: Int,
    entries: List<ProviderEntry>,
    loading: Boolean,
    videoSource: Boolean = false,
    onCatalog: (Int) -> Unit,
    onOpen: (ProviderEntry) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        if (catalogs.isEmpty()) {
            ReaderEmpty("当前书源没有可用分类。到书源设置里换一个源，或导入 TXT。")
            return@Column
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(catalogs) { idx, c ->
                ReaderTabChip(c.name, idx == catalogIndex) { onCatalog(idx) }
            }
        }
        Spacer(Modifier.height(14.dp))
        if (loading && entries.isEmpty()) {
            ReaderEmpty("正在读取…")
        } else if (entries.isEmpty()) {
            ReaderEmpty("这个分类下没有内容。")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(MediaKind.NOVEL.gridColumns()),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(entries, key = { it.id }) { e ->
                    PosterCard(
                        title = e.title,
                        cover = e.poster,
                        width = 150,
                        subtitle = e.author,
                        badge = if (videoSource) "▶\uFE0E 短剧" else e.chapterCount?.takeIf { it > 0 }
                            ?.let { "$it ${if (e.kind == MediaKind.COMIC) "话" else "章"}" },
                        kind = e.kind,
                        onClick = { onOpen(e) },
                    )
                }
            }
        }
    }
}

// ═════════════════════ 详情 ═════════════════════

@Composable
private fun ReaderDetailView(
    book: ReaderBook,
    chapters: List<ReaderChapter>,
    resumeChapter: Int,
    chapterCount: Int,
    onBack: () -> Unit,
    onOpen: (Int) -> Unit,
    onShelfToggle: () -> Unit,
    onRescrape: () -> Unit,
) {
    val onShelf = ReaderHub.onShelf("${book.sourceKey}#${book.id}")
    // 返回按钮要浮在整个页面的左上角（压在封面上），所以外层必须是 Box：
    // 放进右侧内容列的话，它会被 360dp 的封面推到屏幕中间，
    // 看起来像"详情页的次级按钮"，而不是"退出这一页"。
    Box(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxSize()) {
        Box(Modifier.width(360.dp).fillMaxHeight()) {
            if (book.poster != null) {
                AsyncImage(
                    model = book.poster,
                    contentDescription = book.title,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                Modifier.fillMaxSize().background(
                    androidx.compose.ui.graphics.Brush.horizontalGradient(
                        listOf(Color(0x00000000), Color(0xE60D0D10))
                    )
                )
            )
        }
        Column(
            // 返回按钮挪走后，这里不再需要"让出按钮高度"的内边距。
            // 顶部 20dp + 按钮 + 12dp 空档一共占掉约 72dp，现在收到 6dp：
            // 书名、作者、按钮整列上移，一屏能多看到一行目录。
            Modifier.weight(1f).fillMaxSize().padding(start = 26.dp, end = 48.dp, top = 6.dp)
        ) {
            Text(
                book.title,
                color = Palette.TextPrimary,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                buildList {
                    book.author?.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (chapterCount > 0) {
                        add("$chapterCount ${if (book.kind == MediaKind.COMIC) "话" else "章"}")
                    }
                    book.status?.takeIf { it.isNotBlank() }?.let { add(it) }
                }.joinToString("  ·  "),
                color = Palette.TextSecondary,
                fontSize = 12.sp,
            )
            book.desc?.takeIf { it.length > 6 }?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    it,
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 19.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val resumeIdx = resumeChapter.takeIf { it in chapters.indices }
                // 进详情页就把焦点放到「继续读」上。
                // 不给初始焦点的话焦点会落在「返回」上，用户按一下 OK 直接退回书架，
                // 看起来像"这本书打不开"（遥控器实测踩到）。
                val resumeFocus = remember { FocusRequester() }
                LaunchedEffect(book.id, chapters.size) {
                    if (chapters.isNotEmpty()) {
                        runCatching { resumeFocus.requestFocus() }
                    }
                }
                val unit = if (book.kind == MediaKind.COMIC) "话" else "章"
                ReaderButton(
                    if (resumeIdx != null) "▶\uFE0E 继续读 第 ${resumeIdx + 1} $unit" else "▶\uFE0E 从头开始",
                    modifier = Modifier.focusRequester(resumeFocus),
                ) {
                    onOpen(resumeIdx ?: 0)
                }
                Spacer(Modifier.width(10.dp))
                ReaderButton(if (onShelf) "★ 已在书架" else "☆ 加入书架") { onShelfToggle() }
                // 封面刮削对手动放了文件的用户尤其有用：书名和网上条目差一个字时重刮一次
                if (book.kind == MediaKind.NOVEL) {
                    Spacer(Modifier.width(10.dp))
                    ReaderButton("↻ 换封面") { onRescrape() }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("目录", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            if (chapters.isEmpty()) {
                Text("没有拿到章节列表", color = Palette.TextMuted, fontSize = 12.sp)
            } else {
                LazyVerticalGrid(
                    // 6 列时每格只有 ~250px（1080p），"第19話-組長的私人請求"这种标题必然被省略号切掉。
                    // 降到 4 列 + 允许换行，标题才能完整读出来；目录本身可以滚动，不缺这点纵向空间。
                    columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 2 else 4),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(chapters) { index, c ->
                        FocusableTile(
                            corner = 10.dp,
                            focusedScale = 1.06f,
                            baseColor = if (index == resumeChapter) Color(0xFFFFFFFF) else Color(0x1AFFFFFF),
                            focusedColor = if (index == resumeChapter) Color(0xFFFFFFFF) else Color(0x3DFFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { onOpen(index) },
                        ) {
                            // 标题里已经写了「第N話 / 第N章」时不再补序号，避免"1 第1話"这种重复；
                            // 标题没有编号的源（如「序章」「番外」）才在左侧给出目录序号，
                            // 保证"编号 ↔ 标题"始终对得上。
                            val hasOwnNumber = Regex("""^\s*(第\s*[0-9一二三四五六七八九十百零〇]+\s*[話话章节回集]|[\d]+\s*[.、])""")
                                .containsMatchIn(c.title)
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                if (!hasOwnNumber) {
                                    Text(
                                        "${index + 1}",
                                        color = if (index == resumeChapter) Palette.Ink.copy(alpha = 0.55f)
                                        else Palette.TextMuted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(26.dp),
                                    )
                                }
                                Text(
                                    c.title,
                                    color = if (index == resumeChapter) Palette.Ink else Palette.TextPrimary,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    // 不设 maxLines + 不用省略号：目录里必须能读到完整标题
                                    softWrap = true,
                                    overflow = TextOverflow.Visible,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

        // 左上角悬浮返回：半透明胶囊压在封面上，任何封面（亮色/暗色）都能看清
        FocusableTile(
            modifier = Modifier.align(Alignment.TopStart).padding(start = 20.dp, top = 14.dp),
            corner = 16.dp,
            focusedScale = 1.04f,
            baseColor = Color(0x88000000),
            focusedColor = Color(0xCC000000),
            borderColor = Color(0x33FFFFFF),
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
    }
}

// ═════════════════════ 阅读器 ═════════════════════

/** 连续阅读模式下已加载的一章。 */
private data class StreamChapter(
    val chapter: ReaderChapter,
    val paragraphs: List<String>,
)

/** 连续列表里的一行：章首标题或一个段落。 */
private data class StreamLine(
    val chapter: ReaderChapter,
    val text: String?,
    /** true = 章节标题行。 */
    val isHead: Boolean,
    val key: String,
)

@Composable
private fun ReaderView(
    chapter: ReaderChapter,
    content: ReaderContent?,
    comic: ComicPages?,
    loading: Boolean,
    error: String?,
    kind: MediaKind,
    chapters: List<ReaderChapter>,
    openToken: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    /** TXT 生效编码；非 TXT 源为 null。 */
    txtCharset: String?,
    txtCharsetAuto: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    /** 双栏首页按「上」：回上一章并停在末页。 */
    onPrevAtLast: () -> Unit = onPrev,
    /** 双栏续读的起始页。 */
    initialPage: Int = 0,
    startAtLastPage: Boolean = false,
    onConsumedStartAtLast: () -> Unit = {},
    onPageChanged: (Int, Int) -> Unit = { _, _ -> },
    onCatalog: () -> Unit,
    onBack: () -> Unit,
    onCharsetChange: (String) -> Unit,
    loadContent: suspend (ReaderChapter) -> ReaderContent?,
    onActiveChapter: (ReaderChapter) -> Unit,
    /** 菜单键唤出的控制条是否显示。隐藏时方向键全部归翻页。 */
    controlsVisible: Boolean = false,
    onControlsDismiss: () -> Unit = {},
    onToggleControls: () -> Unit = {},
) {
    val bg = when (ReaderSettings.theme) {
        1 -> Color(0xFFF2EBDD)   // 米色纸感
        2 -> Color(0xFF000000)
        else -> Color(0xFF141416)
    }
    val fg = when (ReaderSettings.theme) {
        1 -> Color(0xFF2B2620)
        2 -> Color(0xFFB9B9B9)
        else -> Color(0xFFD6D6DA)
    }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    // 正文区自己拿焦点，才能用方向键滚动。
    // 不给它焦点的话按「下」会直接跳到「上一章」按钮，
    // 一屏之后的内容根本翻不到（遥控器实测：长章节只能看第一屏）。
    val bodyFocus = remember { FocusRequester() }
    /** 菜单键唤出控制条时，焦点直接落在这个功能按钮上（第一个设置项）。 */
    val controlsFocus = remember { FocusRequester() }
    /** 编码选择面板是否展开（只对 TXT 源出现）。 */
    var charsetPanel by remember { mutableStateOf(false) }

    // 控制条显隐 = 焦点归属切换：显示时焦点进功能按钮，收起时还给正文继续翻页。
    // 返回键优先收起控制条（enabled 时才注册），不会直接退出阅读器。
    LaunchedEffect(controlsVisible) {
        if (controlsVisible) {
            delay(80)
            runCatching { controlsFocus.requestFocus() }
        } else {
            runCatching { bodyFocus.requestFocus() }
        }
    }
    BackHandler(enabled = controlsVisible) { onControlsDismiss() }

    // 双栏 / 连续 互斥（不变量由 ReaderSettings 维护，见其 init/apply*）
    val continuous = ReaderSettings.continuous && kind == MediaKind.NOVEL
    val twoColumn = !continuous && ReaderSettings.columns == 2

    // ───── 连续阅读：已装进来的章节 ─────
    var stream by remember { mutableStateOf<List<StreamChapter>>(emptyList()) }
    var loadingMore by remember { mutableStateOf(false) }
    var moreExhausted by remember { mutableStateOf(false) }

    // 换章（含切编码重开）时重置滚动位置和已加载内容
    LaunchedEffect(openToken) {
        stream = emptyList()
        moreExhausted = false
        runCatching { listState.scrollToItem(0) }
        runCatching { bodyFocus.requestFocus() }
    }

    // 正文到达后再抢一次焦点。
    // 打开章节时先渲染的是「正在加载…」，正文区的可聚焦节点还不存在，
    // 上面那次 requestFocus 会落空，焦点停在「返回」上 ——
    // 结果按上下键不翻页（实测：双栏模式按「下」毫无反应）。
    LaunchedEffect(openToken, content?.chapterId) {
        if (content != null) runCatching { bodyFocus.requestFocus() }
    }

    // 切换单栏/双栏、连续/分页后把焦点还给正文。
    // 点完胶囊焦点留在胶囊上，方向键会先去「下一章」按钮而不是翻页，
    // 用户会觉得"刚切完就不动了"（实测）。
    LaunchedEffect(continuous, twoColumn) {
        runCatching { bodyFocus.requestFocus() }
    }

    // 父层把当前章的正文加载好之后喂进来，作为连续流的起点
    LaunchedEffect(openToken, content) {
        val c = content ?: return@LaunchedEffect
        if (stream.none { it.chapter.id == chapter.id }) {
            stream = listOf(StreamChapter(chapter, c.paragraphs))
        }
    }

    fun loadMore() {
        if (!continuous || loadingMore) return
        val lastIdx = chapters.indexOfFirst { it.id == stream.lastOrNull()?.chapter?.id }
        if (lastIdx < 0 || lastIdx >= chapters.lastIndex) {
            moreExhausted = true
            return
        }
        val next = chapters[lastIdx + 1]
        if (stream.any { it.chapter.id == next.id }) return
        loadingMore = true
        scope.launch {
            val c = runCatching { loadContent(next) }.getOrNull()
            if (c != null) {
                stream = stream + StreamChapter(next, c.paragraphs)
            } else {
                moreExhausted = true
            }
            loadingMore = false
        }
    }

    // 滚到底部附近就预取下一章：用户滑到章末时下文已经在了
    LaunchedEffect(continuous, openToken, stream.size) {
        if (!continuous) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.collect { (last, total) ->
            if (total > 0 && last >= total - 3) loadMore()
        }
    }

    val lines: List<StreamLine> = remember(stream) {
        stream.flatMap { sc ->
            val head = StreamLine(sc.chapter, null, isHead = true, key = "${sc.chapter.id}#head")
            val body = sc.paragraphs.mapIndexed { i, p ->
                StreamLine(sc.chapter, p, isHead = false, key = "${sc.chapter.id}#p$i")
            }
            listOf(head) + body
        }
    }

    // 可见章 → 进度。用首行所属章判断，滚到下一章就落库
    // 同时驱动顶部章名：连续阅读时章名必须跟着内容走，
    // 否则跨到下一章后标题还停在"打开时那一章"，用户会以为滚错了（实测踩到）
    var activeChapter by remember(openToken) { mutableStateOf(chapter) }
    LaunchedEffect(lines) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .collect { i ->
                lines.getOrNull(i)?.let { line ->
                    if (activeChapter.id != line.chapter.id) activeChapter = line.chapter
                    onActiveChapter(line.chapter)
                }
            }
    }

    /** 一屏的可视高度（像素）；拿不到时给个保守值。 */
    fun pageStep(): Float =
        (listState.layoutInfo.viewportSize.height.takeIf { it > 0 } ?: 900) *
            if (continuous) 0.35f else 0.88f

    /** 还能不能往下滚。 */
    fun atBottom(): Boolean {
        val info = listState.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull() ?: return true
        return last.index >= info.totalItemsCount - 1 &&
            last.offset + last.size <= info.viewportEndOffset + 2
    }

    fun atTop(): Boolean =
        listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= 2

    Box(Modifier.fillMaxSize().background(bg)) {
        when {
            loading -> ReaderCenterHint("正在加载「${chapter.title}」…", fg)
            error != null -> ReaderCenterHint(error, Palette.Warm)
            kind == MediaKind.COMIC -> {
                val pages = comic?.images.orEmpty()
                if (pages.isEmpty()) {
                    ReaderCenterHint("这一话没有图片", fg)
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 120.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        item { ReaderChapterHead(chapter.title, fg, compact = true) }
                        itemsIndexed(pages) { i, url ->
                            AsyncImage(
                                model = url,
                                contentDescription = "第 ${i + 1} 页",
                                contentScale = androidx.compose.ui.layout.ContentScale.FillWidth,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        item { ReaderFoot(chapter.title, fg) }
                    }
                }
            }
            continuous -> {
                if (lines.isEmpty()) {
                    ReaderCenterHint("这一章没有正文", fg)
                } else {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .focusRequester(bodyFocus)
                            .focusable()
                            .onPreviewKeyEvent { ev ->
                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionDown -> {
                                        if (atBottom()) {
                                            // 章末：还有下一章就继续接，没有才把焦点让出去
                                            if (moreExhausted) false
                                            else {
                                                loadMore()
                                                true
                                            }
                                        } else {
                                            scope.launch { listState.animateScrollBy(pageStep()) }
                                            true
                                        }
                                    }
                                    Key.DirectionUp -> {
                                        if (atTop()) false
                                        else {
                                            scope.launch { listState.animateScrollBy(-pageStep()) }
                                            true
                                        }
                                    }
                                    Key.DirectionLeft -> if (hasPrev) { onPrev(); true } else false
                                    Key.DirectionRight -> if (hasNext) { onNext(); true } else false
                                    else -> false
                                }
                            },
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(hasPrev, hasNext) {
                                    detectTapGestures(onTap = { pos ->
                                        val w = size.width.toFloat().coerceAtLeast(1f)
                                        when {
                                            pos.x < w * 0.22f -> scope.launch { listState.animateScrollBy(-pageStep()) }
                                            pos.x > w * 0.78f -> scope.launch { listState.animateScrollBy(pageStep()) }
                                            else -> onToggleControls()
                                        }
                                    })
                                }
                                .padding(horizontal = if (com.aiotvlauncher.ui.theme.Metrics.compact()) 20.dp else 120.dp)
                                .padding(top = 56.dp, bottom = 56.dp),
                        ) {
                            items(lines, key = { it.key }) { line ->
                                if (line.isHead) {
                                    ReaderChapterHead(line.chapter.title, fg, compact = true)
                                } else {
                                    ReaderParagraph(line.text.orEmpty(), fg)
                                }
                            }
                            if (loadingMore) {
                                item(key = "loadingMore") {
                                    Text(
                                        "正在准备下一章…",
                                        color = fg.copy(alpha = 0.45f),
                                        fontSize = 11.sp,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                            if (moreExhausted) {
                                item(key = "end") {
                                    Text(
                                        "— 全书完 —",
                                        color = fg.copy(alpha = 0.45f),
                                        fontSize = 12.sp,
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            twoColumn -> {
                val paras = content?.paragraphs.orEmpty()
                if (paras.isEmpty()) {
                    ReaderCenterHint("这一章没有正文", fg)
                } else {
                    TwoColumnReader(
                        title = chapter.title,
                        paragraphs = paras,
                        fg = fg,
                        chapterKey = chapter.id,
                        openToken = openToken,
                        hasPrev = hasPrev,
                        hasNext = hasNext,
                        bodyFocus = bodyFocus,
                        onPrev = onPrev,
                        onNext = onNext,
                        onPrevAtLast = onPrevAtLast,
                        initialPage = initialPage,
                        startAtLastPage = startAtLastPage,
                        onConsumedStartAtLast = onConsumedStartAtLast,
                        onPageChanged = onPageChanged,
                        onToggleControls = onToggleControls,
                    )
                }
            }
            else -> {
                val paras = content?.paragraphs.orEmpty()
                if (paras.isEmpty()) {
                    ReaderCenterHint("这一章没有正文", fg)
                } else {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .focusRequester(bodyFocus)
                            .focusable()
                            .onPreviewKeyEvent { ev ->
                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionDown -> {
                                        if (atBottom()) {
                                            // 到底了不消费：让焦点自然落到「下一章」
                                            false
                                        } else {
                                            scope.launch { listState.animateScrollBy(pageStep()) }
                                            true
                                        }
                                    }
                                    Key.DirectionUp -> {
                                        if (atTop()) false
                                        else {
                                            scope.launch { listState.animateScrollBy(-pageStep()) }
                                            true
                                        }
                                    }
                                    // 左右留给上/下一章，让用户能用四向键读完一本
                                    Key.DirectionLeft -> if (hasPrev) { onPrev(); true } else false
                                    Key.DirectionRight -> if (hasNext) { onNext(); true } else false
                                    else -> false
                                }
                            },
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(hasPrev, hasNext) {
                                    detectTapGestures(onTap = { pos ->
                                        val w = size.width.toFloat().coerceAtLeast(1f)
                                        when {
                                            pos.x < w * 0.22f -> scope.launch { listState.animateScrollBy(-pageStep()) }
                                            pos.x > w * 0.78f -> scope.launch { listState.animateScrollBy(pageStep()) }
                                            else -> onToggleControls()
                                        }
                                    })
                                }
                                .padding(horizontal = if (com.aiotvlauncher.ui.theme.Metrics.compact()) 20.dp else 120.dp)
                                .padding(top = 56.dp, bottom = 56.dp),
                        ) {
                            item { ReaderChapterHead(chapter.title, fg) }
                            items(paras) { p -> ReaderParagraph(p, fg) }
                            item { ReaderFoot(chapter.title, fg) }
                        }
                    }
                }
            }
        }

        // 顶部信息条：章名 + 退出。菜单键唤出，隐藏时方向键全归翻页。
        if (controlsVisible) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FocusableTile(
                corner = 14.dp,
                focusedScale = 1.04f,
                baseColor = Color(0x33000000),
                focusedColor = Color(0x55000000),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = onBack,
            ) {
                Text(
                    "‹ 返回",
                    color = fg,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                // 连续阅读跨章后显示当前这一章；双栏/分页模式等于打开的那一章
                activeChapter.title,
                color = fg.copy(alpha = 0.72f),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            // TXT 源才需要编码开关：网页源的编码由响应头决定，用户改了也没意义
            if (txtCharset != null) {
                ReaderSmallChip(
                    "编码 ${if (txtCharsetAuto) "自动·" else ""}$txtCharset",
                    fg,
                ) { charsetPanel = !charsetPanel }
                Spacer(Modifier.width(6.dp))
            }
            FirstReaderChip(
                if (ReaderSettings.columns == 2) "双栏" else "单栏",
                fg,
                controlsFocus,
            ) {
                // 互斥关系由 ReaderSettings 统一处理：切双栏会自动关连续，反之亦然
                ReaderSettings.applyColumns(if (ReaderSettings.columns == 2) 1 else 2)
            }
            Spacer(Modifier.width(6.dp))
            ReaderSmallChip(if (ReaderSettings.continuous) "连续" else "分页", fg) {
                ReaderSettings.applyContinuous(!ReaderSettings.continuous)
            }
            Spacer(Modifier.width(6.dp))
            ReaderSmallChip("A-", fg) {
                ReaderSettings.applyFontSize(ReaderSettings.fontSize - 1)
            }
            Spacer(Modifier.width(6.dp))
            ReaderSmallChip("A+", fg) {
                ReaderSettings.applyFontSize(ReaderSettings.fontSize + 1)
            }
            Spacer(Modifier.width(6.dp))
            ReaderSmallChip(
                when (ReaderSettings.theme) { 1 -> "米色"; 2 -> "纯黑"; else -> "深色" },
                fg,
            ) { ReaderSettings.applyTheme((ReaderSettings.theme + 1) % 3) }
            Spacer(Modifier.width(6.dp))
            ReaderSmallChip("目录", fg, onCatalog)
        }
        } // if (controlsVisible)

        // 底部翻章（双栏由 TwoColumnReader 自己画页级按钮，这里不再重复画一套）
        if (controlsVisible && !twoColumn) {
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 26.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                if (hasPrev) ReaderSmallChip("‹ 上一章", fg, onPrev)
                Spacer(Modifier.width(10.dp))
                if (hasNext) ReaderSmallChip("下一章 ›", fg, onNext)
                else Text("已是最后一章", color = fg.copy(alpha = 0.5f), fontSize = 11.sp)
                Spacer(Modifier.weight(1f))
            }
        }

        // 编码选择面板
        if (charsetPanel) {
            CharsetPanel(
                current = if (txtCharsetAuto) TextCodec.AUTO else txtCharset.orEmpty(),
                fg = fg,
                onPick = {
                    charsetPanel = false
                    onCharsetChange(it)
                },
                onDismiss = { charsetPanel = false },
            )
        }
    }
}

// ───────────────────── 双栏 ─────────────────────

/**
 * 双栏阅读：一屏两栏，先左后右，上下键翻页。
 *
 * 分页由 [ReaderPager] 按段落估算，不做精确文本测量 ——
 * 电视盒子上给每段做一次布局会明显掉帧，而中文正文用"栏宽/字号"估算误差很小。
 */
@Composable
private fun TwoColumnReader(
    title: String,
    paragraphs: List<String>,
    fg: Color,
    chapterKey: String,
    openToken: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    bodyFocus: FocusRequester,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    /** 翻到上一章时直接停在其最后一页（首屏按「上」时用）。 */
    onPrevAtLast: () -> Unit = onPrev,
    /** 进章时停在第几页（续读用）。 */
    initialPage: Int = 0,
    /** 从「上一章的上一页」翻回来：直接落在本章最后一页。 */
    startAtLastPage: Boolean = false,
    onConsumedStartAtLast: () -> Unit = {},
    /** 触屏单击中间区域唤出/收起工具条。 */
    onToggleControls: () -> Unit = {},
    /** 页码变化回传，父层用来存进度（不然退出再进永远回到第 1 页）。 */
    onPageChanged: (page: Int, total: Int) -> Unit = { _, _ -> },
) {
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // TV 上 960dp 宽（1080p@2x）时：左右各 60、栏间距 60 → 每栏约 390dp。
        // 再窄就变成手机宽度了，两栏的意义（一屏看到更多字）就没了。
        val side = 60.dp
        val gutter = 56.dp
        val headHeight = 70.dp
        val topInset = 54.dp
        val bottomInset = 50.dp

        val colWidth = ((maxWidth - side * 2 - gutter) / 2).coerceAtLeast(120.dp)
        val bodyHeight = (maxHeight - topInset - bottomInset - headHeight).coerceAtLeast(80.dp)

        // 每行字数：中文近似"一个字 = 一个字号宽"。
        // 系数取 1.10 是**故意低估**每行字数（=高估行数）：
        // 估算偏小只会让页面底部留点白，偏大则会把最后一两行切掉，后者不可接受。
        val charsPerLine = (colWidth.value / (ReaderSettings.fontSize * 1.10f)).toInt().coerceAtLeast(6)
        // 同样再留一行的余量
        val linesPerColumn =
            ((bodyHeight.value / ReaderSettings.lineHeight).toInt() - 1).coerceAtLeast(3)

        val pages = remember(paragraphs, charsPerLine, linesPerColumn) {
            ReaderPager.paginate(
                count = paragraphs.size,
                textAt = { paragraphs[it] },
                charsPerLine = charsPerLine,
                linesPerColumn = linesPerColumn,
                columns = 2,
            )
        }
        var page by remember(chapterKey, openToken, charsPerLine, linesPerColumn) {
            mutableIntStateOf(initialPage.coerceAtLeast(0))
        }
        val safePage = page.coerceIn(0, pages.lastIndex)

        // 从上一章回翻过来：落在最后一页，并且只执行一次（否则每次重组都跳回末页）
        LaunchedEffect(chapterKey, openToken, pages.size, startAtLastPage) {
            if (startAtLastPage && pages.isNotEmpty()) {
                page = pages.lastIndex
                onConsumedStartAtLast()
            }
        }
        // 页码回传：父层用它存进度（offset = 页序号），续读才能回到这一页
        LaunchedEffect(safePage, pages.size) { onPageChanged(safePage, pages.size) }

        // ── 滚动翻页 ──
        // 双栏以前只能"按一下翻一页"，触屏电视 / 遥控器滚轮 / 投屏鼠标都翻不动。
        // 这里把纵向滚动也接上：拖动或滚轮累计超过阈值就翻一页，到章末自动进下一章；
        // 往回滚超过阈值则回上一页（首页再往回 = 上一章末页），和上下键语义完全一致。
        var dragAccum by remember(chapterKey, openToken) { mutableFloatStateOf(0f) }
        var dragging by remember(chapterKey, openToken) { mutableStateOf(false) }
        // 一次手势只允许翻一页：长距离快滑会产生多个移动事件，
        // 不加这道闸的话"甩一下"能连翻三四页，读起来直接跳到后面去了。
        var turnedInGesture by remember(chapterKey, openToken) { mutableStateOf(false) }
        val dragOffset by animateFloatAsState(
            targetValue = if (dragging) dragAccum.coerceIn(-90f, 90f) * 0.45f else 0f,
            animationSpec = tween(if (dragging) 40 else 160),
            label = "twoColDrag",
        )

        // 翻页节流：换章会让 TwoColumnReader 重组、手势检测重启，
        // 同一次滑动剩下的位移会落到新实例上继续翻页（实测一次能跳 3 页）。
        // 250ms 内只认一次翻页请求，既挡住这个连击，也不影响正常连续翻页。
        var lastTurnAt by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
        fun canTurn(): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastTurnAt < 250L) return false
            lastTurnAt = now
            return true
        }

        fun turnForward() {
            if (!canTurn()) return
            if (safePage < pages.lastIndex) page = safePage + 1
            else if (hasNext) onNext()
        }

        fun turnBackward() {
            if (!canTurn()) return
            if (safePage > 0) page = safePage - 1
            else if (hasPrev) onPrevAtLast()
        }

        // pointerInput / awaitPointerEvent 的 lambda 会被**记住**：它们的 key 里没有 safePage，
        // 直接调用 turnForward() 会一直用第一次组合时捕获的页码（现象：只能翻一页，
        // 之后怎么滑都不动）。用 rememberUpdatedState 保证每次都调到最新的实现。
        val turnForwardNow = rememberUpdatedState { turnForward() }
        val turnBackwardNow = rememberUpdatedState { turnBackward() }

        Box(
            Modifier
                .fillMaxSize()
                .focusRequester(bodyFocus)
                .focusable()
                // 滚轮 / 触控板：一格（或一次）超过半行就当一次翻页。
                // 用底层 awaitPointerEvent 而不是 onPointerEvent —— 后者在
                // 当前 BOM 的公共 API 里不可用（编译期 Unresolved reference）。
                .pointerInput(chapterKey, openToken, pages.size) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.type != PointerEventType.Scroll) continue
                            val dy = e.changes.fold(0f) { acc, c -> acc + c.scrollDelta.y }
                            if (dy > 0.5f) turnForwardNow.value() else if (dy < -0.5f) turnBackwardNow.value()
                            e.changes.forEach { it.consume() }
                        }
                    }
                }
                // 触屏单击：左 28% 上一页、右 28% 下一页、中间 44% 唤出/收起工具条
                .pointerInput(chapterKey, openToken, pages.size) {
                    detectTapGestures(onTap = { pos ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        when {
                            pos.x < w * 0.28f -> turnBackwardNow.value()
                            pos.x > w * 0.72f -> turnForwardNow.value()
                            else -> onToggleControls()
                        }
                    })
                }
                // 手指拖动：拖动过程中内容跟手位移，松手超过 60px 就翻页
                .pointerInput(chapterKey, openToken, pages.size) {
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragging = true
                            dragAccum = 0f
                            turnedInGesture = false
                        },
                        onDragEnd = {
                            val d = dragAccum
                            val already = turnedInGesture
                            dragging = false
                            dragAccum = 0f
                            turnedInGesture = false
                            if (!already) {
                                if (d < -60f) turnForwardNow.value()
                                else if (d > 60f) turnBackwardNow.value()
                            }
                        },
                        onDragCancel = {
                            dragging = false
                            dragAccum = 0f
                            turnedInGesture = false
                        },
                    ) { _, dragAmount ->
                        dragAccum += dragAmount
                        // 拖到尽头立刻翻页，不用等松手（连续滚动的观感）
                        if (!turnedInGesture) {
                            if (dragAccum < -180f) {
                                dragAccum = 0f
                                turnedInGesture = true
                                turnForwardNow.value()
                            } else if (dragAccum > 180f) {
                                dragAccum = 0f
                                turnedInGesture = true
                                turnBackwardNow.value()
                            }
                        }
                    }
                }
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.key) {
                        Key.DirectionDown -> when {
                            safePage < pages.lastIndex -> { page = safePage + 1; true }
                            hasNext -> { onNext(); true }
                            else -> false
                        }
                        Key.DirectionUp -> when {
                            safePage > 0 -> { page = safePage - 1; true }
                            // 首页再往上：回上一章的最后一页，形成"上下键读完一本"的闭环。
                            // 以前这里只 return false，焦点跳到「上一章」按钮，
                            // 实际表现是"双栏只能往后读，读不到前文"。
                            hasPrev -> { onPrevAtLast(); true }
                            else -> false
                        }
                        Key.DirectionLeft -> if (hasPrev) { onPrev(); true } else false
                        Key.DirectionRight -> if (hasNext) { onNext(); true } else false
                        else -> false
                    }
                },
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationY = dragOffset }
                    .padding(start = side, end = side, top = topInset, bottom = bottomInset)
            ) {
                ReaderChapterHead(title, fg, compact = true)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(bodyHeight)
                        // 估算再保守也可能差一两行：宁可裁掉最后的空白，也不要压住底部按钮
                        .clipToBounds()
                ) {
                    val cols = pages[safePage].columns
                    cols.forEachIndexed { i, col ->
                        if (i > 0) Spacer(Modifier.width(gutter))
                        Column(Modifier.width(colWidth).fillMaxHeight()) {
                            col.segments.forEach { seg ->
                                val full = paragraphs.getOrNull(seg.para).orEmpty()
                                val from = seg.from.coerceIn(0, full.length)
                                val to = seg.to.coerceIn(from, full.length)
                                ReaderParagraph(
                                    text = full.substring(from, to),
                                    fg = fg,
                                    // 续排段不缩进：缩进只属于段首
                                    indent = !seg.isContinuation,
                                )
                            }
                        }
                    }
                    // 补足右栏，避免单栏页被拉成整行宽
                    if (cols.size < 2) {
                        Spacer(Modifier.width(gutter))
                        Spacer(Modifier.width(colWidth))
                    }
                }
            }
            // 底部翻页/翻章：双栏必须给出**页级**按钮，否则用户只能靠遥控器上下键，
            // 或者误点「下一章」把本章剩下的十几页整段跳过（这正是"双栏读不下去"的观感）。
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 26.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                if (hasPrev) {
                    ReaderSmallChip("‹ 上一章", fg) { onPrevAtLast() }
                    Spacer(Modifier.width(8.dp))
                }
                if (safePage > 0) {
                    ReaderSmallChip("‹ 上一页", fg) { page = safePage - 1 }
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    "${safePage + 1} / ${pages.size}",
                    color = fg.copy(alpha = 0.55f),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                if (safePage < pages.lastIndex) {
                    ReaderSmallChip("下一页 ›", fg) { page = safePage + 1 }
                    Spacer(Modifier.width(8.dp))
                } else if (hasNext) {
                    ReaderSmallChip("下一章 ›", fg, onNext)
                    Spacer(Modifier.width(8.dp))
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

// ───────────────────── 小件 ─────────────────────

@Composable
private fun ReaderParagraph(text: String, fg: Color, indent: Boolean = true) {
    Text(
        text,
        color = fg,
        fontSize = ReaderSettings.fontSize.sp,
        lineHeight = ReaderSettings.lineHeight.sp,
        // 中文正文首行缩进两字，大屏上比段落间距更像书
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .padding(start = if (indent) (ReaderSettings.fontSize * 2).dp else 0.dp),
    )
}

@Composable
private fun CharsetPanel(
    current: String,
    fg: Color,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(Color(0xB3000000)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .background(Color(0xF21A1A1E), androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                .padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("文字编码", color = Color(0xFFF2F2F5), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "自动识别不准时选一个固定编码。选「自动」恢复识别。",
                color = Color(0xFF9C9CA6),
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(16.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(TextCodec.CHOICES) { c ->
                    val sel = c == current || (c == TextCodec.AUTO && current == TextCodec.AUTO)
                    ReaderTabChip(c, sel) { onPick(c) }
                }
            }
            Spacer(Modifier.height(16.dp))
            ReaderSmallChip("关闭", Color(0xFFD6D6DA), onDismiss)
        }
    }
}

@Composable
private fun ReaderChapterHead(title: String, fg: Color, compact: Boolean = false) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 4.dp else 0.dp, bottom = if (compact) 12.dp else 18.dp)
    ) {
        Text(
            title,
            color = fg,
            fontSize = if (compact) 20.sp else 24.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.width(56.dp).height(2.dp).background(fg.copy(alpha = 0.3f)))
        Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
    }
}

@Composable
private fun ReaderFoot(title: String, fg: Color) {
    Column(Modifier.fillMaxWidth().padding(vertical = 40.dp)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(fg.copy(alpha = 0.12f)))
        Spacer(Modifier.height(14.dp))
        Text(
            "— $title 完 —",
            color = fg.copy(alpha = 0.45f),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ReaderCenterHint(text: String, color: Color) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontSize = 14.sp)
    }
}

@Composable
private fun ReaderSmallChip(label: String, fg: Color, onClick: () -> Unit) {
    FocusableTile(
        corner = 12.dp,
        focusedScale = 1.05f,
        baseColor = Color(0x33000000),
        focusedColor = Color(0x55000000),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = fg,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

/**
 * 菜单键唤出控制条时，焦点要落的第一个功能按钮。
 * 单独做一个重载而不是给 [ReaderSmallChip] 加参数：_chip_ 有大量
 * 「两个位置参数 + trailing lambda」调用，加参数会破坏它们的解析。
 */
@Composable
private fun FirstReaderChip(
    label: String,
    fg: Color,
    requester: FocusRequester,
    onClick: () -> Unit,
) {
    FocusableTile(
        focusRequester = requester,
        corner = 12.dp,
        focusedScale = 1.05f,
        baseColor = Color(0x33000000),
        focusedColor = Color(0x55000000),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = fg,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun ReaderButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 18.dp,
        focusedScale = 1.04f,
        baseColor = Palette.TextPrimary,
        focusedColor = Palette.TextPrimary,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Palette.Ink,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun ReaderTabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 16.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
        focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ReaderEmpty(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.TextMuted, fontSize = 13.sp)
    }
}
