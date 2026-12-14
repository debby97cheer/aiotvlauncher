package com.aiotvlauncher.feature.acfun

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.imageLoader
import com.aiotvlauncher.data.acfun.AcFunApi
import com.aiotvlauncher.data.acfun.AcFunComment
import com.aiotvlauncher.data.acfun.AcFunDetail
import com.aiotvlauncher.data.acfun.AcFunRegions
import com.aiotvlauncher.data.acfun.AcFunSearchHub
import com.aiotvlauncher.data.acfun.AcFunSettings
import com.aiotvlauncher.data.acfun.AcFunVideo
import com.aiotvlauncher.data.acfun.acCount
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.player.DanmakuConfig
import com.aiotvlauncher.feature.player.DanmakuItem
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withTimeoutOrNull

private sealed interface AcFunRoute {
    data object Home : AcFunRoute
    data class Detail(val video: AcFunVideo) : AcFunRoute
    data class Comments(val video: AcFunVideo) : AcFunRoute
    data object Settings : AcFunRoute
}

/** 翻页上限。全站 = 1 页排行 + 11 个分区的 pagelet，留一点余量。 */
private const val MAX_PAGE = 20

/**
 * A站 Tab。结构与 B站一致：分区胶囊 + 16:9 卡片网格 + 详情页 + 全局播放器。
 * 区别：这里补齐了 B站没做的「发弹幕 / 发评论」，以及 A站特有的「投香蕉」。
 */
@Composable
fun AcFunScreen(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var route by remember { mutableStateOf<AcFunRoute>(AcFunRoute.Home) }
    var region by remember { mutableStateOf(AcFunSettings.defaultRegion) }
    var videos by remember { mutableStateOf<List<AcFunVideo>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    // 分页：A站 rank 接口支持 page/count，之前只拉了第一页，所以「往下翻就到底」。
    var page by remember { mutableStateOf(1) }
    var loadingMore by remember { mutableStateOf(false) }
    var hasMore by remember { mutableStateOf(true) }
    val gridState = rememberLazyGridState()
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<AcFunDetail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var loginOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var playError by remember { mutableStateOf<String?>(null) }

    fun load() {
        loading = true
        error = null
        // 换分区/点刷新都从第一页重来，避免新旧分区的条目混在一起。
        page = 1
        hasMore = true
        loadingMore = false
        scope.launch {
            val r = runCatching { AcFunApi.feed(region, 1) }
            r.onSuccess { videos = it.items }
                .onFailure { error = "加载失败：${it.message}" }
            loading = false
        }
    }

    /**
     * 触底加载下一页。
     *
     * 去重是必须的：分区（channelId != 0）没有排行榜数据时会回退到首页 pagelet，
     * 那个接口不认 page 参数，每次返回同一批。这种情况「拿不到新条目」就等于到底，
     * 直接把 [hasMore] 置 false，否则会无限重复请求同一页。
     */
    fun loadMore() {
        if (loading || loadingMore || !hasMore) return
        loadingMore = true
        scope.launch {
            val next = page + 1
            if (next > MAX_PAGE) {
                hasMore = false
                loadingMore = false
                return@launch
            }
            runCatching { AcFunApi.feed(region, next) }
                .onSuccess { fp ->
                    val known = videos.mapTo(HashSet()) { it.aid }
                    val fresh = fp.items.filter { it.aid !in known }
                    if (fresh.isEmpty()) {
                        // 该页没有新内容（排行榜与 pagelet 有重叠时会这样），就到头了。
                        hasMore = false
                    } else {
                        videos = videos + fresh
                        // 用服务端给的游标：中间跳过的空分区已经算掉了。
                        page = fp.nextPage
                    }
                }
                // 失败不打扰用户：保留已加载内容，下次滚动会重试（hasMore 仍是 true）。
                .onFailure { }
            loadingMore = false
        }
    }

    fun open(video: AcFunVideo) {
        route = AcFunRoute.Detail(video)
        detailLoading = true
        scope.launch {
            val r = runCatching { AcFunApi.detail(video.aid) }
            r.onSuccess { detail = it }
                .onFailure { error = "详情加载失败：${it.message}" }
            detailLoading = false
        }
    }

    fun play(d: AcFunDetail, cid: Long, part: String) {
        playError = null
        scope.launch {
            val dm = withTimeoutOrNull(2500L) {
                runCatching { AcFunApi.danmaku(cid) }.getOrDefault(emptyList())
            }.orEmpty()
            PlaybackHub.open(
                PlaybackHub.Request(
                    title = if (part.isBlank() || part == "正片") d.video.title else "${d.video.title} · $part",
                    overview = d.desc,
                    backdrop = d.video.cover,
                    // 每个清晰度档位作为一条「线路」，播放器即可切换清晰度。
                    lines = if (d.streams.size > 1) {
                        d.streams.map { s ->
                            CmsApi.Line(s.quality, listOf(CmsApi.Episode(part, s.url)))
                        }
                    } else {
                        listOf(CmsApi.Line("A站", listOf(CmsApi.Episode(part, d.streamUrl))))
                    },
                    lineIndex = 0,
                    episodeIndex = 0,
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0 Safari/537.36",
                        "Referer" to "https://www.acfun.cn/",
                    ),
                    libraryId = "acfun:${d.video.aid}:$cid",
                    kind = MediaKind.ACFUN,
                    danmaku = dm.map { DanmakuItem(it.timeMs, it.text, it.color, it.size) },
                    danmakuConfig = AcFunSettings.toDanmakuConfig(),
                    danmakuEnabled = AcFunSettings.danmakuEnabled,
                )
            )
        }
    }

    LaunchedEffect(region) { load() }

    // 全局搜索点中 A站结果：切 Tab 后由这里接住并直开详情
    LaunchedEffect(Unit) {
        snapshotFlow { AcFunSearchHub.pending }
            .filterNotNull()
            .collect { v ->
                AcFunSearchHub.consume()
                open(v)
            }
    }

    BackHandler(enabled = route != AcFunRoute.Home) {
        route = AcFunRoute.Home
        detail = null
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = 12.dp)) {
            // ── 顶栏第一排：站名 + 分区胶囊 ──
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "A站",
                    color = AcFunColors.Orange,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(16.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    items(AcFunRegions.list) { r ->
                        AcFunChip(r.name, selected = r.id == region) {
                            region = r.id
                            AcFunSettings.changeDefaultRegion(r.id)
                        }
                    }
                }
            }
            // 账号/搜索/设置单独一排：和分区胶囊分开，窄屏也不会挤在一起
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallButton(if (loading) "刷新中…" else "↻ 刷新") { load() }
                Spacer(Modifier.width(10.dp))
                SmallButton(if (AcFunSettings.isLoggedIn) "已登录" else "登录") { loginOpen = true }
                Spacer(Modifier.width(10.dp))
                SmallButton("搜索") { searchOpen = true }
                Spacer(Modifier.width(10.dp))
                SmallButton("设置") { route = AcFunRoute.Settings }
            }
            Spacer(Modifier.height(12.dp))
            if (notice != null) {
                Text(notice!!, color = AcFunColors.Orange, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
            }
            if (error != null) {
                Text(error!!, color = Color(0xFFFF6B6B), fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
            }

            // 触底加载：最后一行露出来就拉下一页。提前 6 个条目触发，滚动手感上不会“到底才转圈”。
            LaunchedEffect(gridState, route, region) {
                snapshotFlow {
                    val info = gridState.layoutInfo
                    val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                    last to info.totalItemsCount
                }.collect { (last, total) ->
                    if (route == AcFunRoute.Home && total > 0 && last >= total - 7) loadMore()
                }
            }

            when (val r = route) {
                AcFunRoute.Home -> {
                    AcFunSectionTitle("全站排行${if (region == 0) "" else " · ${AcFunRegions.list.firstOrNull { it.id == region }?.name ?: ""}"}")
                    Spacer(Modifier.height(10.dp))
                    if (loading && videos.isEmpty()) {
                        Text("加载中…", color = Palette.TextMuted, fontSize = 13.sp)
                    } else {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(AcFunSettings.gridColumns),
                            contentPadding = PaddingValues(bottom = 40.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            items(videos, key = { it.aid }) { v -> AcFunVideoCard(v, onClick = { open(v) }) }
                            // 页脚：加载中 / 到底了。占满整行，不占一个格子。
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Box(
                                    Modifier.fillMaxWidth().padding(vertical = 18.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val text = when {
                                        loadingMore -> "加载中…"
                                        !hasMore && videos.isNotEmpty() -> "没有更多了"
                                        else -> ""
                                    }
                                    if (text.isNotEmpty()) {
                                        Text(text, color = Palette.TextMuted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
                is AcFunRoute.Detail -> {
                    // 不能只靠遥控器返回键：鼠标/触屏用户需要一个看得见的出口
                    SmallButton("‹ 返回 A站首页") {
                        route = AcFunRoute.Home
                        detail = null
                    }
                    Spacer(Modifier.height(10.dp))
                    val d = detail
                    if (d == null) {
                        Text(if (detailLoading) "详情加载中…" else "没有详情数据", color = Palette.TextMuted, fontSize = 13.sp)
                    } else {
                        AcFunDetailView(
                            detail = d,
                            playError = playError,
                            onPlay = { cid, part -> play(d, cid, part) },
                            onComments = { route = AcFunRoute.Comments(d.video) },
                            onNotice = { notice = it },
                        )
                    }
                }
                is AcFunRoute.Comments -> {
                    AcFunCommentsPanel(
                        video = r.video,
                        onDismiss = { route = AcFunRoute.Detail(r.video) },
                        onNotice = { notice = it },
                    )
                }
                AcFunRoute.Settings -> AcFunSettingsPanel(onDismiss = { route = AcFunRoute.Home })
            }
        }

        if (loginOpen) AcFunLoginPanel(onDismiss = { loginOpen = false })
        if (searchOpen) {
            TextInputPanel(
                title = "搜索 A站",
                hint = "输入关键词，搜索 A站视频。",
                label = "关键词",
                initial = keyword,
                onDismiss = { searchOpen = false },
                onSubmit = { value ->
                    keyword = value.trim()
                    searchOpen = false
                    if (keyword.isNotBlank()) scope.launch {
                        loading = true
                        val r = runCatching { AcFunApi.search(keyword) }
                        r.onSuccess {
                            videos = it
                            error = if (it.isEmpty()) "没有搜到相关视频" else null
                        }.onFailure { error = "搜索失败：${it.message}" }
                        loading = false
                    }
                },
            )
        }
        LaunchedEffect(notice) {
            if (notice != null) {
                delay(3000)
                notice = null
            }
        }
    }
}

@Composable
private fun AcFunDetailView(
    detail: AcFunDetail,
    playError: String?,
    onPlay: (Long, String) -> Unit,
    onComments: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val v = detail.video
    var liked by remember(detail) { mutableStateOf(detail.liked) }
    var bananaNotice by remember { mutableStateOf<String?>(null) }
    var danmakuInput by remember { mutableStateOf(false) }
    var lastCid by remember(detail) { mutableStateOf(detail.pages.firstOrNull()?.cid ?: 0L) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
    ) {
        Row {
            Box(Modifier.width(330.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))) {
                AsyncImage(model = v.cover, contentDescription = null, contentScale = ContentScale.Crop)
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.weight(1f)) {
                Text(v.title, color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "UP ${v.author.ifBlank { "A站用户" }} · ${acCount(v.viewCount)} 播放 · ${acCount(v.danmakuCount)} 弹幕",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "${v.channelName} · ${acCount(detail.bananaCount)} 香蕉 · ${acCount(detail.likeCount)} 点赞",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("▶\uFE0E 播放") { onPlay(lastCid, detail.pages.firstOrNull()?.title ?: "正片") }
                    SmallButton(if (liked) "★ 已赞" else "☆ 点赞") {
                        scope.launch {
                            val r = runCatching { AcFunApi.like(v.aid, !liked) }
                            r.onSuccess {
                                liked = !liked
                                onNotice(it)
                            }.onFailure { onNotice("点赞失败：${it.message}") }
                        }
                    }
                    SmallButton("投香蕉") {
                        scope.launch {
                            val r = runCatching { AcFunApi.banana(v.aid, 1) }
                            r.onSuccess { bananaNotice = it }
                                .onFailure { bananaNotice = "投香蕉失败：${it.message}" }
                        }
                    }
                    SmallButton("评论") { onComments() }
                    SmallButton("发弹幕") { danmakuInput = true }
                }
                if (bananaNotice != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(bananaNotice!!, color = AcFunColors.Orange, fontSize = 12.sp)
                }
            }
        }
        if (playError != null) {
            Spacer(Modifier.height(10.dp))
            Text("取流失败：$playError", color = Color(0xFFFF6B6B), fontSize = 12.sp)
        }
        if (detail.pages.size > 1) {
            Spacer(Modifier.height(16.dp))
            AcFunSectionTitle("选集（${detail.pages.size}）")
            Spacer(Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(detail.pages) { p ->
                    SmallButton(if (p.cid == lastCid) "● ${p.title}" else p.title) {
                        lastCid = p.cid
                        onPlay(p.cid, p.title)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        AcFunSectionTitle("简介")
        Spacer(Modifier.height(6.dp))
        Text(
            detail.desc.ifBlank { "这个视频没有简介" },
            color = Palette.TextSecondary,
            fontSize = 13.sp,
            lineHeight = 20.sp,
        )
        Spacer(Modifier.height(40.dp))
    }

    if (danmakuInput) {
        TextInputPanel(
            title = "发送弹幕",
            hint = "登录后可以发送弹幕。文字会从当前播放位置附近发出。",
            label = "弹幕内容",
            initial = "",
            onDismiss = { danmakuInput = false },
            onSubmit = { value ->
                danmakuInput = false
                val text = value.trim()
                if (text.isNotBlank()) scope.launch {
                    val r = runCatching { AcFunApi.sendDanmaku(v.aid, lastCid, text, 0L) }
                    onNotice(r.getOrNull() ?: "发送失败：${r.exceptionOrNull()?.message}")
                }
            },
        )
    }
}

@Composable
private fun AcFunCommentsPanel(
    video: AcFunVideo,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var comments by remember { mutableStateOf<List<AcFunComment>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var input by remember { mutableStateOf(false) }

    LaunchedEffect(video.aid) {
        val r = runCatching { AcFunApi.comments(video.aid) }
        comments = r.getOrDefault(emptyList())
        loading = false
    }

    DialogPanel(onDismiss = onDismiss, title = "评论 · ${video.title.take(16)}") {
        Column(Modifier.fillMaxWidth()) {
            Row {
                AcFunHint("共 ${comments.size} 条热评")
                Spacer(Modifier.weight(1f))
                SmallButton("发表评论") { input = true }
            }
            Spacer(Modifier.height(10.dp))
            if (loading) {
                Text("加载中…", color = Palette.TextMuted, fontSize = 12.sp)
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    comments.forEach { c ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                            Text(
                                "${c.user.ifBlank { "A站用户" }} · ${c.timeText}",
                                color = AcFunColors.Orange,
                                fontSize = 12.sp,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(c.content, color = Palette.TextPrimary, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(2.dp))
                            Text("赞 ${acCount(c.likeCount)}", color = Palette.TextMuted, fontSize = 11.sp)
                        }
                    }
                    if (comments.isEmpty()) Text("还没有评论", color = Palette.TextMuted, fontSize = 12.sp)
                }
            }
        }
    }

    if (input) {
        TextInputPanel(
            title = "发表评论",
            hint = "登录后可以发表评论，请遵守社区规范。",
            label = "评论内容",
            initial = "",
            onDismiss = { input = false },
            onSubmit = { value ->
                input = false
                val text = value.trim()
                if (text.isNotBlank()) scope.launch {
                    val r = runCatching { AcFunApi.addComment(video.aid, text) }
                    onNotice(r.getOrNull() ?: "发表失败：${r.exceptionOrNull()?.message}")
                    if (r.isSuccess) {
                        comments = runCatching { AcFunApi.comments(video.aid) }.getOrDefault(comments)
                    }
                }
            },
        )
    }
}

@Composable
private fun AcFunSettingsPanel(onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var loginOpen by remember { mutableStateOf(false) }

    DialogPanel(onDismiss = onDismiss, title = "A站设置") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            // ── 账号 ──
            AcFunSectionTitle("账号")
            Spacer(Modifier.height(8.dp))
            Text(
                if (AcFunSettings.isLoggedIn) "已登录：${AcFunSettings.uname.ifBlank { AcFunSettings.uid }}"
                else "未登录：登录后才能投香蕉、发弹幕、发评论",
                color = Palette.TextPrimary,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (AcFunSettings.isLoggedIn) {
                    SmallButton("退出登录") {
                        AcFunSettings.logout()
                        result = "已退出登录"
                    }
                } else {
                    SmallButton("扫码登录") { loginOpen = true }
                }
                SmallButton("刷新访客凭证") {
                    AcFunSettings.setVisitor("", "", "")
                    result = "已清除，下次互动时重新获取"
                }
            }

            Spacer(Modifier.height(16.dp))
            // ── 内容偏好 ──
            AcFunSectionTitle("内容偏好")
            Spacer(Modifier.height(8.dp))
            val regionName = AcFunRegions.list.firstOrNull { it.id == AcFunSettings.defaultRegion }?.name ?: "全站排行"
            SmallButton("首页默认分区：$regionName") {
                val i = AcFunRegions.list.indexOfFirst { it.id == AcFunSettings.defaultRegion }
                val next = AcFunRegions.list[(i + 1) % AcFunRegions.list.size]
                AcFunSettings.changeDefaultRegion(next.id)
                result = "首页分区已设为「${next.name}」，下次进入生效"
            }

            Spacer(Modifier.height(16.dp))
            // ── 界面布局 ──
            AcFunSectionTitle("界面布局")
            Spacer(Modifier.height(8.dp))
            SmallButton("每行卡片：${AcFunSettings.gridColumns} 列") {
                AcFunSettings.changeGridColumns(
                    if (AcFunSettings.gridColumns >= 5) 2 else AcFunSettings.gridColumns + 1
                )
            }

            Spacer(Modifier.height(16.dp))
            // ── 播放与弹幕 ──
            AcFunSectionTitle("播放与弹幕")
            Spacer(Modifier.height(8.dp))
            SmallButton("弹幕显示：${if (AcFunSettings.danmakuEnabled) "开" else "关"}") {
                AcFunSettings.setDanmaku(!AcFunSettings.danmakuEnabled)
            }
            Spacer(Modifier.height(8.dp))
            SmallButton("弹幕字号：${AcFunSettings.danmakuSize}") {
                AcFunSettings.changeDanmakuSize(
                    if (AcFunSettings.danmakuSize >= 36) 16 else AcFunSettings.danmakuSize + 4
                )
            }
            AcFunHint("字号改动对下一次播放生效；弹幕内容来自 A站公开接口")

            Spacer(Modifier.height(16.dp))
            // ── 缓存与诊断 ──
            AcFunSectionTitle("缓存与诊断")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallButton("测试连接") {
                    scope.launch { result = AcFunApi.test().getOrElse { "失败：${it.message}" } }
                }
                SmallButton("清除图片缓存") {
                    runCatching {
                        context.imageLoader.memoryCache?.clear()
                        context.imageLoader.diskCache?.clear()
                    }
                    result = "已清除封面缓存"
                }
            }
            Spacer(Modifier.height(8.dp))
            AcFunHint("自检命令：adb shell am start -n com.aiotvlauncher/.MainActivity --es acfun test")

            if (result != null) {
                Spacer(Modifier.height(12.dp))
                Text(result!!, color = AcFunColors.Orange, fontSize = 12.sp)
            }
        }
    }

    if (loginOpen) AcFunLoginPanel(onDismiss = { loginOpen = false })
}
