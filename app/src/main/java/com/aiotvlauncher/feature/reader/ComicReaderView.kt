package com.aiotvlauncher.feature.reader

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.reader.ReaderSettings
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 漫画阅读器。
 *
 * ## 两种阅读方式
 * - **连续滚动**（默认）：整话图片竖着排，滚到底自动接下一话。
 *   条漫（Webtoon 类）本来就是一张长图接一张，这是唯一"不用点"的读法。
 * - **整页翻页**：一屏一张，左右键翻页、翻到底进下一话。
 *   适合单页分镜的正统漫画，也是唯一支持缩放的模式（缩放后可用方向键平移）。
 *
 * ## 为什么不用一个 LazyVerticalGrid 了事
 * 阅读器要处理四件 UI 层很难补救的事：进度（第几页）、跨话续读、
 * 图片预加载（否则每滑一下都要等）、以及"缩放后平移"的按键语义。
 * 这些都需要独立的焦点与滚动状态，和小说正文的排版逻辑没有共性。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ComicReaderView(
    chapter: ReaderChapter,
    pages: ComicPages?,
    loading: Boolean,
    error: String?,
    chapters: List<ReaderChapter>,
    openToken: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    /** 打开时定位到的页码（续读用）。 */
    initialPage: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onCatalog: () -> Unit,
    onBack: () -> Unit,
    onActiveChapter: (ReaderChapter) -> Unit,
    onPageChanged: (Int) -> Unit,
    loadPages: suspend (ReaderChapter) -> ComicPages?,
    /** 菜单键唤出的工具条是否显示。隐藏时方向键全归翻页/平移。 */
    controlsVisible: Boolean = false,
    onControlsDismiss: () -> Unit = {},
    onToggleControls: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bg = Color(0xFF0B0B0D)
    val fg = Color(0xFFD9D9DE)

    val continuous = ReaderSettings.comicContinuous
    val bodyFocus = remember { FocusRequester() }
    /** 菜单键唤出工具条时，焦点落在第一个功能按钮（连续/翻页）上。 */
    val controlsFocus = remember { FocusRequester() }

    LaunchedEffect(controlsVisible) {
        if (controlsVisible) {
            delay(80)
            runCatching { controlsFocus.requestFocus() }
        } else {
            runCatching { bodyFocus.requestFocus() }
        }
    }
    androidx.activity.compose.BackHandler(enabled = controlsVisible) { onControlsDismiss() }

    // 内容到达后抢焦点：否则方向键先去工具栏，翻页/滚动都没反应
    LaunchedEffect(openToken, pages?.chapterId, continuous) {
        if (pages != null) runCatching { bodyFocus.requestFocus() }
    }
    LaunchedEffect(openToken) { runCatching { bodyFocus.requestFocus() } }

    // 点了「连续/翻页」「缩放」之后，焦点留在工具条上；此时按方向键
    // 会去切换工具条按钮，而不是翻页/平移（实测：放大后按右键毫无反应）。
    // 这两个开关任意一个变化，都把焦点还给内容区。
    LaunchedEffect(continuous, ReaderSettings.comicZoom) {
        runCatching { bodyFocus.requestFocus() }
    }

    Box(Modifier.fillMaxSize().background(bg)) {
        when {
            loading -> ComicCenterHint("正在加载「${chapter.title}」…", fg)
            error != null -> ComicCenterHint(error, Palette.Warm)
            pages == null || pages.images.isEmpty() -> ComicCenterHint("这一话没有图片", fg)
            continuous -> ComicContinuous(
                chapter = chapter,
                pages = pages,
                chapters = chapters,
                openToken = openToken,
                hasNext = hasNext,
                bodyFocus = bodyFocus,
                onActiveChapter = onActiveChapter,
                onPageChanged = onPageChanged,
                onNext = onNext,
                onToggleControls = onToggleControls,
                loadPages = loadPages,
            )
            else -> androidx.compose.runtime.key(openToken, pages.chapterId) {
                ComicPaged(
                    chapter = chapter,
                    pages = pages,
                    openToken = openToken,
                    initialPage = initialPage,
                    hasPrev = hasPrev,
                    hasNext = hasNext,
                    bodyFocus = bodyFocus,
                    onPrev = onPrev,
                    onNext = onNext,
                    onPageChanged = onPageChanged,
                    onToggleControls = onToggleControls,
                )
            }
        }

        // ───── 顶部工具条（菜单键唤出；隐藏时画面全屏，不再被工具条夹断）─────
        if (controlsVisible) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FocusableTile(
                corner = 14.dp,
                focusedScale = 1.04f,
                baseColor = Color(0x66000000),
                focusedColor = Color(0xAA000000),
                borderColor = Color(0x33FFFFFF),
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
                chapter.title,
                color = fg.copy(alpha = 0.75f),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            FirstComicChip(
                if (continuous) "连续" else "翻页",
                fg,
                controlsFocus,
            ) {
                ReaderSettings.applyComicContinuous(!continuous)
            }
            // 缩放只对"整页"有意义：条漫按宽度铺满，放大后只会左右裁掉内容
            if (!continuous) {
                Spacer(Modifier.width(6.dp))
                ComicChip("缩放 ${ReaderSettings.comicZoomLabel}", fg) {
                    ReaderSettings.applyComicZoom((ReaderSettings.comicZoom + 1) % 3)
                }
            }
            Spacer(Modifier.width(6.dp))
            ComicChip("目录", fg, onCatalog)
        }
        } // if (controlsVisible)

        // ───── 底部翻话 ─────
        if (controlsVisible) Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            if (hasPrev) ComicChip("‹ 上一话", fg, onPrev) else Text("", fontSize = 1.sp)
            Spacer(Modifier.width(10.dp))
            Text(
                "第 ${chapters.indexOfFirst { it.id == chapter.id } + 1} / ${chapters.size} 话",
                color = fg.copy(alpha = 0.5f),
                fontSize = 11.sp,
            )
            Spacer(Modifier.width(10.dp))
            if (hasNext) ComicChip("下一话 ›", fg, onNext) else Text("已是最新一话", color = fg.copy(alpha = 0.45f), fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
        }
    }
}

// ═══════════════════ 连续滚动 ═══════════════════

private data class ComicLine(
    val chapter: ReaderChapter,
    /** 该话内的第几张（-1 = 话标题行）。 */
    val page: Int,
    val url: String?,
    val isHead: Boolean,
    val key: String,
)

@Composable
private fun ComicContinuous(
    chapter: ReaderChapter,
    pages: ComicPages,
    chapters: List<ReaderChapter>,
    openToken: Int,
    hasNext: Boolean,
    bodyFocus: FocusRequester,
    onActiveChapter: (ReaderChapter) -> Unit,
    onPageChanged: (Int) -> Unit,
    onNext: () -> Unit,
    onToggleControls: () -> Unit,
    loadPages: suspend (ReaderChapter) -> ComicPages?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var stream by remember { mutableStateOf<List<Pair<ReaderChapter, List<String>>>>(emptyList()) }
    var loadingMore by remember { mutableStateOf(false) }
    var exhausted by remember { mutableStateOf(false) }

    LaunchedEffect(openToken, pages.chapterId) {
        stream = listOf(chapter to pages.images)
        exhausted = false
        runCatching { listState.scrollToItem(0) }
    }

    val lines = remember(stream) {
        stream.flatMap { (ch, imgs) ->
            val head = ComicLine(ch, -1, null, isHead = true, key = "${ch.id}#head")
            val body = imgs.mapIndexed { i, u ->
                ComicLine(ch, i, u, isHead = false, key = "${ch.id}#$i")
            }
            listOf(head) + body
        }
    }

    fun loadMore() {
        if (loadingMore || exhausted) return
        val lastCh = stream.lastOrNull()?.first ?: return
        val idx = chapters.indexOfFirst { it.id == lastCh.id }
        if (idx < 0 || idx >= chapters.lastIndex) {
            exhausted = true
            return
        }
        val next = chapters[idx + 1]
        loadingMore = true
        scope.launch {
            val p = runCatching { loadPages(next) }.getOrNull()
            if (p != null && p.images.isNotEmpty()) {
                stream = stream + (next to p.images)
                // 预取下一话前几页：滚到那里时已经在缓存里
                preloadComicImages(context, p.images.take(3))
            } else {
                exhausted = true
            }
            loadingMore = false
        }
    }

    // 滚到距离末尾 3 张就预取下一话
    LaunchedEffect(openToken, stream.size) {
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.collect { (last, total) ->
            if (total > 0 && last >= total - 3) loadMore()
        }
    }

    // 可见位置 → 进度（章节 + 页），并驱动顶部章名跟随
    LaunchedEffect(lines) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { i ->
            val line = lines.getOrNull(i) ?: return@collect
            onActiveChapter(line.chapter)
            if (line.page >= 0) {
                onPageChanged(line.page)
                // 预加载当前页往后 3 张（只预取当前话，避免一次排太多请求）
                val imgs = stream.firstOrNull { it.first.id == line.chapter.id }?.second.orEmpty()
                preloadComicImages(context, imgs.drop(line.page + 1).take(3))
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(bodyFocus)
            .focusable()
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onToggleControls() })
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionDown -> { scope.launch { listState.animateScrollBy(560f) }; true }
                    Key.DirectionUp -> { scope.launch { listState.animateScrollBy(-560f) }; true }
                    Key.DirectionRight -> if (hasNext) { onNext(); true } else false
                    Key.DirectionLeft -> false
                    else -> false
                }
            },
    ) {
        LazyColumn(
            state = listState,
            // 工具条不再常驻，去掉上下留白；图片之间也不留缝（原来 2.dp + 话标题
            // 14dp 分隔会把同一话的连续画面切成一段一段）。
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            items(lines.size, key = { lines[it].key }) { i ->
                val line = lines[i]
                if (line.isHead) {
                    // 换话标记只占 0 高度：进度仍靠它上报，但不再插入视觉分隔
                    Box(Modifier)
                } else {
                    ComicPageImage(line.url.orEmpty())
                }
            }
            if (loadingMore) {
                item(key = "more") {
                    Text(
                        "正在加载下一话…",
                        color = fgColor().copy(alpha = 0.45f),
                        fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

// ═══════════════════ 整页翻页 ═══════════════════

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComicPaged(
    chapter: ReaderChapter,
    pages: ComicPages,
    openToken: Int,
    initialPage: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    bodyFocus: FocusRequester,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onPageChanged: (Int) -> Unit,
    onToggleControls: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(
        initialPage = initialPage.coerceIn(0, (pages.images.size - 1).coerceAtLeast(0)),
        pageCount = { pages.images.size },
    )

    val zoom = ReaderSettings.comicZoomScale
    var pan by remember(openToken, zoom) { mutableStateOf(Offset.Zero) }

    // 换页即上报进度 + 预取后 2 张
    LaunchedEffect(pager.currentPage, pages.chapterId) {
        onPageChanged(pager.currentPage)
        preloadComicImages(context, pages.images.drop(pager.currentPage + 1).take(2))
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(bodyFocus)
            .focusable()
            .pointerInput(pages.images.size, hasPrev, hasNext) {
                detectTapGestures(
                    onDoubleTap = {
                        ReaderSettings.applyComicZoom((ReaderSettings.comicZoom + 1) % 3)
                    },
                    onTap = { pos ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        when {
                            pos.x < w * 0.28f -> {
                                val p = pager.currentPage
                                if (p > 0) scope.launch { pager.animateScrollToPage(p - 1) }
                                else if (hasPrev) onPrev()
                            }
                            pos.x > w * 0.72f -> {
                                val p = pager.currentPage
                                if (p < pages.images.lastIndex) scope.launch { pager.animateScrollToPage(p + 1) }
                                else if (hasNext) onNext()
                            }
                            else -> onToggleControls()
                        }
                    },
                )
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val page = pager.currentPage
                val last = pages.images.lastIndex
                val zoomed = zoom > 1.01f
                val step = 220f
                val maxPan = 1000f * (zoom - 1f) / 2f
                when (ev.key) {
                    Key.DirectionLeft -> when {
                        // 放大态先平移，顶到左边缘才翻页
                        zoomed && pan.x > -maxPan + 2f -> {
                            pan = pan.copy(x = (pan.x - step).coerceAtLeast(-maxPan)); true
                        }
                        page > 0 -> { scope.launch { pager.animateScrollToPage(page - 1) }; true }
                        hasPrev -> { onPrev(); true }
                        else -> false
                    }
                    Key.DirectionRight -> when {
                        zoomed && pan.x < maxPan - 2f -> {
                            pan = pan.copy(x = (pan.x + step).coerceAtMost(maxPan)); true
                        }
                        page < last -> { scope.launch { pager.animateScrollToPage(page + 1) }; true }
                        hasNext -> { onNext(); true }
                        else -> false
                    }
                    Key.DirectionUp -> when {
                        zoomed -> { pan = pan.copy(y = (pan.y - step).coerceAtLeast(-maxPan)); true }
                        page > 0 -> { scope.launch { pager.animateScrollToPage(page - 1) }; true }
                        else -> false
                    }
                    Key.DirectionDown -> when {
                        zoomed -> { pan = pan.copy(y = (pan.y + step).coerceAtMost(maxPan)); true }
                        page < last -> { scope.launch { pager.animateScrollToPage(page + 1) }; true }
                        else -> false
                    }
                    else -> false
                }
            },
    ) {
        HorizontalPager(
            state = pager,
            // 工具条改成菜单键唤出后不再常驻，整页可以真正占满一屏，
            // 不再被上 52dp / 下 44dp 的工具条留白「夹断」。
            modifier = Modifier.fillMaxSize(),
        ) { i ->
            Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
                AsyncImage(
                    model = pages.images[i],
                    contentDescription = "第 ${i + 1} 页",
                    // 恒用 Fit：整张漫画页等比缩放、完整落在同一屏内。
                    // 以前放大档切到 FillWidth，会把一页撑出屏幕、看起来像被切成两半。
                    // 放大仍由下面的 graphicsLayer(scaleX/Y) 在 Fit 基础上做。
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoom,
                            scaleY = zoom,
                            translationX = if (zoom > 1.01f) pan.x else 0f,
                            translationY = if (zoom > 1.01f) pan.y else 0f,
                        ),
                )
            }
        }

        Text(
            "${pager.currentPage + 1} / ${pages.images.size}",
            color = Color(0xFFB0B0B8),
            fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 30.dp, bottom = 12.dp),
        )
    }
}

// ═══════════════════ 小组件 ═══════════════════

@Composable
private fun ComicPageImage(url: String) {
    // 不给固定高度：长条漫每张高度差很多，写死高度会裁掉上下半页。
    // FillWidth + fillMaxWidth 让 Coil 按图片自身比例算高度，
    // 加载中高度为 0，图片到达后自然撑开（配合 LazyColumn 不会跳动）。
    // 以前限宽 760dp 居中：左右两条大黑边 + 居中框，看起来像把同一页
    // 「分隔」成了几块。现在按屏幕宽度铺满，连续画面一气贯通。
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        AsyncImage(
            model = url,
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 菜单键唤出工具条时焦点落点（单独重载，避免破坏 ComicChip 的 trailing lambda 调用）。 */
@Composable
private fun FirstComicChip(
    label: String,
    fg: Color,
    requester: FocusRequester,
    onClick: () -> Unit,
) {
    FocusableTile(
        focusRequester = requester,
        corner = 14.dp,
        focusedScale = 1.04f,
        baseColor = Color(0x33000000),
        focusedColor = Color(0x66000000),
        borderColor = Color(0x22FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = fg,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun ComicCenterHint(text: String, color: Color) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontSize = 14.sp)
    }
}

@Composable
private fun ComicChip(label: String, fg: Color, onClick: () -> Unit) {
    FocusableTile(
        corner = 14.dp,
        focusedScale = 1.04f,
        baseColor = Color(0x33000000),
        focusedColor = Color(0x66000000),
        borderColor = Color(0x22FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = fg,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun fgColor(): Color = Color(0xFFD9D9DE)

/** 预取图片：Coil 进内存/磁盘缓存，滑到那里时直接出图，不用等转圈。 */
private fun preloadComicImages(context: android.content.Context, urls: List<String>) {
    if (urls.isEmpty()) return
    val loader = context.imageLoader
    urls.forEach { u ->
        loader.enqueue(
            ImageRequest.Builder(context)
                .data(u)
                // 目标尺寸给个上界：预取整张原图会白白吃内存
                .size(1080, 1920)
                .build()
        )
    }
}

