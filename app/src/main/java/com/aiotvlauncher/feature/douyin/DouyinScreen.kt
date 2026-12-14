package com.aiotvlauncher.feature.douyin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.douyin.DouyinApi
import com.aiotvlauncher.data.douyin.DouyinApiException
import com.aiotvlauncher.data.douyin.DouyinBrowseMode
import com.aiotvlauncher.data.douyin.DouyinDecoderStrategy
import com.aiotvlauncher.data.douyin.DouyinHotSearch
import com.aiotvlauncher.data.douyin.DouyinLibraryTab
import com.aiotvlauncher.data.douyin.DouyinLiveRoom
import com.aiotvlauncher.data.douyin.DouyinSettings
import com.aiotvlauncher.data.douyin.DouyinUserProfile
import com.aiotvlauncher.data.douyin.DouyinVideo
import com.aiotvlauncher.data.douyin.DouyinVideoQuality
import com.aiotvlauncher.data.douyin.formatDouyinCount
import com.aiotvlauncher.data.douyin.formatDouyinDuration
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class DouyinSection(val label: String) {
    RECOMMEND("推荐"),
    SEARCH("搜索"),
    LIVE("直播"),
    MINE("我的"),
    SETTINGS("设置"),
}

private data class VideoPlayerSession(
    val videos: List<DouyinVideo>,
    val startIndex: Int,
    val source: String,
)

/**
 * 导航栏「抖音」主页面（参考 `yangyu2004/myDV` 与 `mytv-android/myDV`）：
 * - 免登录直刷推荐视频（支持网格模式 / 直接刷视频模式、过滤竖屏视频）；
 * - 实时热搜 Top20 + 搜索历史 + 关键词搜索；
 * - 关注主播直播间（HLS 优先 + FLV 兜底）；
 * - 个人中心（作品 / 喜欢 / 收藏 / 关注 / 观看历史）与作者主页；
 * - 完整设置项（画质、解码策略、倍速、弹幕、过滤竖屏、三合一登录）。
 */
@Composable
fun DouyinScreen(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var section by remember { mutableStateOf(DouyinSection.RECOMMEND) }
    var notice by remember { mutableStateOf<String?>(null) }
    var showLogin by remember { mutableStateOf(false) }

    // 推荐流状态
    var recVideos by remember { mutableStateOf<List<DouyinVideo>>(emptyList()) }
    var recCursor by remember { mutableLongStateOf(1L) }
    var recHasMore by remember { mutableStateOf(true) }
    var recLoading by remember { mutableStateOf(false) }
    var recError by remember { mutableStateOf<String?>(null) }
    var directFeedAutoOpened by remember { mutableStateOf(false) }

    // 搜索状态
    var searchQuery by remember { mutableStateOf("") }
    var showSearchInput by remember { mutableStateOf(false) }
    var hotSearches by remember { mutableStateOf<List<DouyinHotSearch>>(emptyList()) }
    var searchResults by remember { mutableStateOf<List<DouyinVideo>>(emptyList()) }
    var searchCursor by remember { mutableLongStateOf(0L) }
    var searchHasMore by remember { mutableStateOf(false) }
    var searchLoading by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }

    // 直播状态（默认免登录直接展示热门直播，可按分区切换；已登录时也可切到「关注主播」）
    var livePartitionKey by remember { mutableStateOf(DouyinApi.PUBLIC_LIVE_PARTITIONS.first().key) }
    var liveRooms by remember { mutableStateOf<List<DouyinLiveRoom>>(emptyList()) }
    var liveLoading by remember { mutableStateOf(false) }
    var liveError by remember { mutableStateOf<String?>(null) }

    // 我的 / 作者主页状态
    var mineTab by remember { mutableStateOf(DouyinLibraryTab.LIKED) }
    var mineVideos by remember { mutableStateOf<List<DouyinVideo>>(emptyList()) }
    var mineFollowing by remember { mutableStateOf<List<DouyinUserProfile>>(emptyList()) }
    var mineCursor by remember { mutableLongStateOf(0L) }
    var mineHasMore by remember { mutableStateOf(false) }
    var mineLoading by remember { mutableStateOf(false) }
    var mineError by remember { mutableStateOf<String?>(null) }

    var authorProfile by remember { mutableStateOf<DouyinUserProfile?>(null) }
    var authorVideos by remember { mutableStateOf<List<DouyinVideo>>(emptyList()) }
    var authorCursor by remember { mutableLongStateOf(0L) }
    var authorHasMore by remember { mutableStateOf(false) }
    var authorLoading by remember { mutableStateOf(false) }
    var authorError by remember { mutableStateOf<String?>(null) }

    // 全屏播放器浮层
    var videoPlayer by remember { mutableStateOf<VideoPlayerSession?>(null) }
    var livePlayerIndex by remember { mutableStateOf<Int?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_600L)
            notice = null
        }
    }

    fun loadRecommendations(reset: Boolean) {
        if (recLoading) return
        recLoading = true
        if (reset) {
            recError = null
            recCursor = 1L
        }
        scope.launch {
            runCatching {
                DouyinApi.fetchRecommendations(
                    refreshIndex = if (reset) 1L else recCursor,
                    filterVertical = DouyinSettings.filterVertical,
                )
            }.onSuccess { page ->
                recVideos = if (reset) page.items else (recVideos + page.items).distinctBy { it.videoId }
                recCursor = page.nextCursor
                recHasMore = page.hasMore
                recError = if (recVideos.isEmpty()) "暂未获取到推荐视频，请点击「换一批」或扫码登录" else null
                // 实时同步正在播放的推荐队列
                videoPlayer?.let { vp ->
                    if (vp.source == "rec") videoPlayer = vp.copy(videos = recVideos)
                }
                if (reset && !directFeedAutoOpened &&
                    DouyinSettings.browseMode == DouyinBrowseMode.DIRECT_FEED &&
                    recVideos.isNotEmpty()
                ) {
                    directFeedAutoOpened = true
                    videoPlayer = VideoPlayerSession(recVideos, 0, "rec")
                }
            }.onFailure { e ->
                recError = e.message ?: "加载推荐视频失败"
            }
            recLoading = false
        }
    }

    fun runSearch(keyword: String, reset: Boolean) {
        val q = keyword.trim()
        if (q.isEmpty() || searchLoading) return
        searchQuery = q
        DouyinSettings.addSearchHistory(q)
        searchLoading = true
        if (reset) {
            searchResults = emptyList()
            searchCursor = 0L
            searchError = null
        }
        scope.launch {
            runCatching {
                DouyinApi.searchVideos(q, if (reset) 0L else searchCursor)
            }.onSuccess { page ->
                searchResults = if (reset) page.items else (searchResults + page.items).distinctBy { it.videoId }
                searchCursor = page.nextCursor
                searchHasMore = page.hasMore
                searchError = if (searchResults.isEmpty()) "没有找到「$q」相关视频" else null
            }.onFailure { e ->
                searchError = e.message ?: "搜索失败"
            }
            searchLoading = false
        }
    }

    fun loadLiveRooms(partitionKey: String = livePartitionKey) {
        if (liveLoading) return
        livePartitionKey = partitionKey
        liveLoading = true
        liveError = null
        scope.launch {
            val res = runCatching {
                if (partitionKey == DouyinApi.FOLLOWED_LIVE_KEY) {
                    DouyinApi.fetchFollowedLiveRooms()
                } else {
                    DouyinApi.fetchPublicLiveRooms(partitionKey)
                }
            }
            res.onSuccess { list ->
                liveRooms = list
                liveError = if (list.isEmpty()) {
                    if (partitionKey == DouyinApi.FOLLOWED_LIVE_KEY) "当前关注的主播暂无开播"
                    else "该分区暂无在播直播间，可切换其他分区或点击刷新"
                } else null
            }.onFailure { e ->
                liveRooms = emptyList()
                liveError = e.message ?: "加载直播列表失败"
            }
            liveLoading = false
        }
    }

    fun loadMine(tab: DouyinLibraryTab, reset: Boolean) {
        if (mineLoading) return
        if (!DouyinApi.isLoggedIn) {
            mineError = "登录后可查看你的作品、喜欢、收藏、关注与观看历史"
            mineVideos = emptyList()
            mineFollowing = emptyList()
            return
        }
        mineLoading = true
        if (reset) {
            mineError = null
            mineCursor = 0L
        }
        scope.launch {
            if (tab == DouyinLibraryTab.FOLLOWING) {
                runCatching { DouyinApi.fetchFollowing(if (reset) 0L else mineCursor) }
                    .onSuccess { p ->
                        mineFollowing = if (reset) p.items else (mineFollowing + p.items).distinctBy { it.secUserId }
                        mineCursor = p.nextCursor
                        mineHasMore = p.hasMore
                        if (mineFollowing.isEmpty()) mineError = "暂无关注列表"
                    }
                    .onFailure { mineError = it.message ?: "加载关注列表失败" }
            } else {
                runCatching { DouyinApi.fetchLibraryVideos(tab, DouyinApi.currentUser, if (reset) 0L else mineCursor) }
                    .onSuccess { p ->
                        mineVideos = if (reset) p.items else (mineVideos + p.items).distinctBy { it.videoId }
                        mineCursor = p.nextCursor
                        mineHasMore = p.hasMore
                        if (mineVideos.isEmpty()) mineError = "「${tab.label}」暂无内容"
                    }
                    .onFailure { mineError = it.message ?: "加载${tab.label}失败" }
            }
            mineLoading = false
        }
    }

    fun openAuthor(user: DouyinUserProfile) {
        authorProfile = user
        authorVideos = emptyList()
        authorCursor = 0L
        authorHasMore = false
        authorError = null
        authorLoading = true
        scope.launch {
            runCatching { DouyinApi.fetchUserProfile(user.secUserId) }
                .onSuccess { full -> authorProfile = full }
            runCatching { DouyinApi.fetchLibraryVideos(DouyinLibraryTab.PUBLISHED, user, 0L) }
                .onSuccess { p ->
                    authorVideos = p.items
                    authorCursor = p.nextCursor
                    authorHasMore = p.hasMore
                    if (p.items.isEmpty()) authorError = "该作者暂无公开作品"
                }
                .onFailure { authorError = it.message ?: "加载作者作品失败" }
            authorLoading = false
        }
    }

    fun loadMoreAuthor() {
        val u = authorProfile ?: return
        if (authorLoading || !authorHasMore) return
        authorLoading = true
        scope.launch {
            runCatching { DouyinApi.fetchLibraryVideos(DouyinLibraryTab.PUBLISHED, u, authorCursor) }
                .onSuccess { p ->
                    authorVideos = (authorVideos + p.items).distinctBy { it.videoId }
                    authorCursor = p.nextCursor
                    authorHasMore = p.hasMore
                }
            authorLoading = false
        }
    }

    LaunchedEffect(Unit, DouyinSettings.filterVertical, reloadTick) {
        loadRecommendations(reset = true)
    }

    LaunchedEffect(section, DouyinApi.isLoggedIn) {
        when (section) {
            DouyinSection.SEARCH -> {
                if (hotSearches.isEmpty()) {
                    runCatching { DouyinApi.fetchHotSearches() }.onSuccess { hotSearches = it }
                }
            }
            DouyinSection.LIVE -> loadLiveRooms()
            DouyinSection.MINE -> loadMine(mineTab, reset = true)
            else -> Unit
        }
    }

    BackHandler(enabled = authorProfile != null) {
        authorProfile = null
    }

    Box(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Metrics.pagePad()),
        ) {
            // 顶部功能条
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
            ) {
                Text("抖音", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DouyinSection.entries.forEach { s ->
                        val active = s == section && authorProfile == null
                        FocusableTile(
                            corner = 13.dp,
                            focusedScale = 1.04f,
                            baseColor = if (active) Palette.TextPrimary else Color(0x16FFFFFF),
                            focusedColor = if (active) Palette.TextPrimary else Color(0x28FFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = {
                                authorProfile = null
                                section = s
                            },
                        ) {
                            Text(
                                s.label,
                                color = if (active) Palette.Ink else Palette.TextSecondary,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (section == DouyinSection.RECOMMEND && authorProfile == null) {
                    SmallButton("直接刷视频") {
                        if (recVideos.isNotEmpty()) {
                            videoPlayer = VideoPlayerSession(recVideos, 0, "rec")
                        } else {
                            loadRecommendations(reset = true)
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    SmallButton(if (DouyinSettings.filterVertical) "仅横屏：开" else "仅横屏：关") {
                        DouyinSettings.chooseFilterVertical(!DouyinSettings.filterVertical)
                        notice = if (DouyinSettings.filterVertical) "已开启过滤竖屏视频" else "已关闭过滤竖屏视频"
                    }
                    Spacer(Modifier.width(6.dp))
                    SmallButton(if (recLoading) "加载中…" else "换一批") {
                        loadRecommendations(reset = true)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                SmallButton(
                    if (DouyinApi.isLoggedIn) (DouyinApi.currentUser?.nickname ?: "已登录") else "登录"
                ) {
                    showLogin = true
                }
            }

            notice?.let { msg ->
                Spacer(Modifier.height(4.dp))
                Text(msg, color = Color(0xFFFBBF24), fontSize = 12.sp)
            }

            Spacer(Modifier.height(10.dp))

            // 若正在查看作者主页，覆盖显示作者详情与作品
            val author = authorProfile
            if (author != null) {
                AuthorProfileSection(
                    author = author,
                    videos = authorVideos,
                    loading = authorLoading,
                    error = authorError,
                    hasMore = authorHasMore,
                    onBack = { authorProfile = null },
                    onToggleFollow = {
                        if (!DouyinApi.isLoggedIn) {
                            showLogin = true
                        } else {
                            val next = !author.isFollowed
                            scope.launch {
                                runCatching { DouyinApi.setUserFollowed(author.userId, author.secUserId, next) }
                                    .onSuccess {
                                        authorProfile = author.copy(isFollowed = next)
                                        notice = if (next) "已关注 ${author.nickname}" else "已取消关注"
                                    }
                                    .onFailure { notice = it.message }
                            }
                        }
                    },
                    onPlay = { idx -> videoPlayer = VideoPlayerSession(authorVideos, idx, "author") },
                    onLoadMore = { loadMoreAuthor() },
                )
            } else {
                when (section) {
                    DouyinSection.RECOMMEND -> {
                        DouyinVideoGrid(
                            videos = recVideos,
                            loading = recLoading,
                            error = recError,
                            hasMore = recHasMore,
                            emptyHint = "正在准备抖音推荐流…",
                            onRetry = { loadRecommendations(reset = true) },
                            onLoadMore = { loadRecommendations(reset = false) },
                            onPlay = { idx -> videoPlayer = VideoPlayerSession(recVideos, idx, "rec") },
                        )
                    }

                    DouyinSection.SEARCH -> {
                        Column(Modifier.fillMaxSize()) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FocusableTile(
                                    modifier = Modifier.weight(1f),
                                    corner = 12.dp,
                                    baseColor = Color(0x18FFFFFF),
                                    focusedColor = Color(0x2BFFFFFF),
                                    borderColor = Color(0x22FFFFFF),
                                    focusedBorderColor = Palette.FocusRing,
                                    onClick = { showSearchInput = true },
                                ) {
                                    Text(
                                        if (searchQuery.isBlank()) "点击输入关键词搜索抖音视频…" else "当前搜索：$searchQuery（点击修改）",
                                        color = if (searchQuery.isBlank()) Palette.TextMuted else Palette.TextPrimary,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                    )
                                }
                                SmallButton("搜索") { showSearchInput = true }
                                if (searchResults.isNotEmpty()) {
                                    SmallButton("清空结果") { searchResults = emptyList(); searchQuery = ""; searchError = null }
                                }
                            }
                            if (DouyinSettings.searchHistory.isNotEmpty() && searchResults.isEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("搜索历史", color = Palette.TextMuted, fontSize = 12.sp)
                                    Spacer(Modifier.width(10.dp))
                                    SmallButton("清空") { DouyinSettings.clearSearchHistory() }
                                }
                                Spacer(Modifier.height(6.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(DouyinSettings.searchHistory) { h ->
                                        SmallButton(h) { runSearch(h, reset = true) }
                                    }
                                }
                            }
                            if (hotSearches.isNotEmpty() && searchResults.isEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                Text("抖音热搜榜", color = Palette.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(8.dp))
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(2),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    itemsIndexed(hotSearches.take(20)) { i, item ->
                                        FocusableTile(
                                            corner = 10.dp,
                                            baseColor = Color(0x12FFFFFF),
                                            focusedColor = Color(0x28FFFFFF),
                                            borderColor = Color.Transparent,
                                            focusedBorderColor = Palette.FocusRing,
                                            onClick = { runSearch(item.word, reset = true) },
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    "${i + 1}",
                                                    color = if (i < 3) Color(0xFFF59E0B) else Palette.TextMuted,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.width(24.dp),
                                                )
                                                Text(
                                                    item.word,
                                                    color = Palette.TextPrimary,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                if (item.popularity > 0) {
                                                    Text(
                                                        formatDouyinCount(item.popularity),
                                                        color = Palette.TextMuted,
                                                        fontSize = 11.sp,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                Spacer(Modifier.height(10.dp))
                                DouyinVideoGrid(
                                    videos = searchResults,
                                    loading = searchLoading,
                                    error = searchError,
                                    hasMore = searchHasMore,
                                    emptyHint = "输入关键词或点击热搜开始探索",
                                    onRetry = { runSearch(searchQuery, reset = true) },
                                    onLoadMore = { runSearch(searchQuery, reset = false) },
                                    onPlay = { idx -> videoPlayer = VideoPlayerSession(searchResults, idx, "search") },
                                )
                            }
                        }
                    }

                    DouyinSection.LIVE -> {
                        DouyinLiveSection(
                            selectedPartition = livePartitionKey,
                            rooms = liveRooms,
                            loading = liveLoading,
                            error = liveError,
                            onSelectPartition = { key -> loadLiveRooms(key) },
                            onRefresh = { loadLiveRooms(livePartitionKey) },
                            onLogin = { showLogin = true },
                            onOpenRoom = { idx -> livePlayerIndex = idx },
                        )
                    }

                    DouyinSection.MINE -> {
                        Column(Modifier.fillMaxSize()) {
                            if (!DouyinApi.isLoggedIn) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("登录抖音同步你的个人内容", color = Palette.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Spacer(Modifier.height(8.dp))
                                        Text("支持局域网手机扫码推 Cookie、网页扫码与手动粘贴", color = Palette.TextMuted, fontSize = 12.5.sp)
                                        Spacer(Modifier.height(14.dp))
                                        SmallButton("立即登录") { showLogin = true }
                                    }
                                }
                            } else {
                                val u = DouyinApi.currentUser
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0x14FFFFFF))
                                        .padding(14.dp),
                                ) {
                                    if (!u?.avatarUrl.isNullOrBlank()) {
                                        AsyncImage(
                                            model = u?.avatarUrl,
                                            contentDescription = u?.nickname,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(48.dp).clip(CircleShape),
                                        )
                                        Spacer(Modifier.width(12.dp))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(u?.nickname ?: "已登录抖音", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            "关注 ${formatDouyinCount(u?.followingCount ?: 0)}  ·  粉丝 ${formatDouyinCount(u?.followerCount ?: 0)}  ·  获赞 ${formatDouyinCount(u?.receivedLikeCount ?: 0)}",
                                            color = Palette.TextMuted,
                                            fontSize = 12.sp,
                                        )
                                    }
                                    SmallButton("退出登录") {
                                        DouyinApi.logout()
                                        notice = "已退出抖音账号，恢复免登录访客模式"
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    DouyinLibraryTab.entries.forEach { t ->
                                        val sel = t == mineTab
                                        FocusableTile(
                                            corner = 12.dp,
                                            baseColor = if (sel) Palette.TextPrimary else Color(0x16FFFFFF),
                                            focusedColor = if (sel) Palette.TextPrimary else Color(0x28FFFFFF),
                                            borderColor = Color.Transparent,
                                            focusedBorderColor = Palette.FocusRing,
                                            onClick = { mineTab = t; loadMine(t, reset = true) },
                                        ) {
                                            Text(
                                                t.label,
                                                color = if (sel) Palette.Ink else Palette.TextSecondary,
                                                fontSize = 12.sp,
                                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                            )
                                        }
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                if (mineTab == DouyinLibraryTab.FOLLOWING) {
                                    LazyVerticalGrid(
                                        columns = GridCells.Fixed(3),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        itemsIndexed(mineFollowing) { _, person ->
                                            FocusableTile(
                                                corner = 12.dp,
                                                baseColor = Color(0x14FFFFFF),
                                                focusedColor = Color(0x28FFFFFF),
                                                borderColor = Color.Transparent,
                                                focusedBorderColor = Palette.FocusRing,
                                                onClick = { openAuthor(person) },
                                            ) {
                                                Row(
                                                    Modifier.fillMaxWidth().padding(12.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    if (person.avatarUrl.isNotBlank()) {
                                                        AsyncImage(
                                                            model = person.avatarUrl,
                                                            contentDescription = person.nickname,
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier.size(40.dp).clip(CircleShape),
                                                        )
                                                        Spacer(Modifier.width(10.dp))
                                                    }
                                                    Column(Modifier.weight(1f)) {
                                                        Text(person.nickname, color = Palette.TextPrimary, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        if (person.biography.isNotBlank()) {
                                                            Text(person.biography, color = Palette.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    DouyinVideoGrid(
                                        videos = mineVideos,
                                        loading = mineLoading,
                                        error = mineError,
                                        hasMore = mineHasMore,
                                        emptyHint = "暂无内容",
                                        onRetry = { loadMine(mineTab, reset = true) },
                                        onLoadMore = { loadMine(mineTab, reset = false) },
                                        onPlay = { idx -> videoPlayer = VideoPlayerSession(mineVideos, idx, "mine") },
                                    )
                                }
                            }
                        }
                    }

                    DouyinSection.SETTINGS -> {
                        DouyinSettingsSection(
                            onOpenLogin = { showLogin = true },
                            onNotice = { notice = it },
                        )
                    }
                }
            }
        }

        // 搜索输入面板
        if (showSearchInput) {
            TextInputPanel(
                title = "搜索抖音视频",
                hint = "输入关键词、作者名或话题",
                label = "搜索关键词",
                initial = searchQuery,
                onDismiss = { showSearchInput = false },
                onSubmit = { q ->
                    showSearchInput = false
                    runSearch(q, reset = true)
                },
            )
        }

        // 三合一登录浮层
        if (showLogin) {
            DouyinLoginOverlay(
                onSuccess = { msg ->
                    notice = msg
                    reloadTick++
                },
                onDismiss = { showLogin = false },
            )
        }

        // 全屏视频播放器
        videoPlayer?.let { session ->
            DouyinVideoPlayerOverlay(
                videos = session.videos,
                startIndex = session.startIndex,
                onLoadMore = {
                    when (session.source) {
                        "rec" -> loadRecommendations(reset = false)
                        "search" -> runSearch(searchQuery, reset = false)
                        "author" -> loadMoreAuthor()
                    }
                },
                onOpenAuthor = { author -> openAuthor(author) },
                onNeedLogin = {
                    videoPlayer = null
                    showLogin = true
                },
                onClose = { videoPlayer = null },
            )
        }

        // 全屏直播播放器
        livePlayerIndex?.let { idx ->
            DouyinLivePlayerOverlay(
                rooms = liveRooms,
                startIndex = idx,
                onClose = { livePlayerIndex = null },
            )
        }
    }
}

@Composable
private fun DouyinVideoGrid(
    videos: List<DouyinVideo>,
    loading: Boolean,
    error: String?,
    hasMore: Boolean,
    emptyHint: String,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onPlay: (Int) -> Unit,
) {
    val screenW = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val cols = when {
        screenW >= 1100 -> 5
        screenW >= 800 -> 4
        else -> 3
    }
    if (videos.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    when {
                        loading -> "正在加载抖音视频…"
                        error != null -> error
                        else -> emptyHint
                    },
                    color = if (error != null) Color(0xFFFCA5A5) else Palette.TextMuted,
                    fontSize = 14.sp,
                )
                if (!loading) {
                    Spacer(Modifier.height(12.dp))
                    SmallButton("重试") { onRetry() }
                }
            }
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(cols),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(videos, key = { _, v -> v.videoId }) { idx, video ->
            FocusableTile(
                corner = 14.dp,
                focusedScale = 1.03f,
                baseColor = Color(0xFF14161D),
                focusedColor = Color(0xFF1D202A),
                borderColor = Color(0x16FFFFFF),
                focusedBorderColor = Palette.FocusRing,
                onClick = { onPlay(idx) },
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 10f)
                            .background(Color(0xFF0E1015)),
                    ) {
                        if (video.coverUrl.isNotBlank()) {
                            AsyncImage(
                                model = video.coverUrl,
                                contentDescription = video.description,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(40.dp)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))),
                        )
                        if (video.durationMs > 0) {
                            Text(
                                formatDouyinDuration(video.durationMs),
                                color = Color.White,
                                fontSize = 10.5.sp,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(6.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x99000000))
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            "赞 ${formatDouyinCount(video.likeCount)}",
                            color = Color(0xE6FFFFFF),
                            fontSize = 10.5.sp,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(6.dp),
                        )
                    }
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            video.description,
                            color = Palette.TextPrimary,
                            fontSize = 12.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 17.sp,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "@${video.author?.nickname ?: "抖音用户"}",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (hasMore || loading) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    SmallButton(if (loading) "加载更多中…" else "加载更多") {
                        if (!loading) onLoadMore()
                    }
                }
            }
        }
    }
}

@Composable
private fun DouyinLiveSection(
    selectedPartition: String,
    rooms: List<DouyinLiveRoom>,
    loading: Boolean,
    error: String?,
    onSelectPartition: (String) -> Unit,
    onRefresh: () -> Unit,
    onLogin: () -> Unit,
    onOpenRoom: (Int) -> Unit,
) {
    val allPartitions = remember {
        DouyinApi.PUBLIC_LIVE_PARTITIONS + DouyinApi.LivePartition(DouyinApi.FOLLOWED_LIVE_KEY, "我的关注")
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(allPartitions, key = { it.key }) { p ->
                    val sel = p.key == selectedPartition
                    FocusableTile(
                        corner = 14.dp,
                        focusedScale = 1.04f,
                        baseColor = if (sel) Palette.TextPrimary else Color(0x18FFFFFF),
                        focusedColor = if (sel) Palette.TextPrimary else Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = { onSelectPartition(p.key) },
                    ) {
                        Text(
                            p.label,
                            color = if (sel) Palette.Ink else Palette.TextSecondary,
                            fontSize = 12.5.sp,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            SmallButton(if (loading) "刷新中…" else "刷新") { onRefresh() }
        }

        if (rooms.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        when {
                            loading -> "正在加载热门直播间…"
                            error != null -> error
                            else -> "当前分区暂无在播直播间"
                        },
                        color = Palette.TextSecondary,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (selectedPartition == DouyinApi.FOLLOWED_LIVE_KEY && !DouyinApi.isLoggedIn) {
                            SmallButton("去登录") { onLogin() }
                        }
                        SmallButton("重试") { onRefresh() }
                    }
                }
            }
            return
        }

        val liveCols = if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 900) 4 else 3
        LazyVerticalGrid(
            columns = GridCells.Fixed(liveCols),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 20.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(rooms, key = { _, r -> r.roomId }) { idx, room ->
                FocusableTile(
                    corner = 14.dp,
                    focusedScale = 1.03f,
                    baseColor = Color(0xFF14161D),
                    focusedColor = Color(0xFF1D202A),
                    borderColor = Color(0x16FFFFFF),
                    focusedBorderColor = Palette.FocusRing,
                    onClick = { onOpenRoom(idx) },
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 10f).background(Color(0xFF0E1015))) {
                            if (room.coverUrl.isNotBlank()) {
                                AsyncImage(
                                    model = room.coverUrl,
                                    contentDescription = room.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Text(
                                "LIVE · ${room.viewerCountText.ifBlank { "直播中" }}",
                                color = Color.White,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xCCDC2626))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        Column(Modifier.padding(10.dp)) {
                            Text(room.title, color = Palette.TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(3.dp))
                            Text(room.owner?.nickname ?: "主播", color = Palette.TextMuted, fontSize = 11.5.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuthorProfileSection(
    author: DouyinUserProfile,
    videos: List<DouyinVideo>,
    loading: Boolean,
    error: String?,
    hasMore: Boolean,
    onBack: () -> Unit,
    onToggleFollow: () -> Unit,
    onPlay: (Int) -> Unit,
    onLoadMore: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x16FFFFFF))
                .padding(14.dp),
        ) {
            SmallButton("返回") { onBack() }
            Spacer(Modifier.width(12.dp))
            if (author.avatarUrl.isNotBlank()) {
                AsyncImage(
                    model = author.avatarUrl,
                    contentDescription = author.nickname,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(46.dp).clip(CircleShape),
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(author.nickname, color = Palette.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                if (author.biography.isNotBlank()) {
                    Text(author.biography, color = Palette.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    "粉丝 ${formatDouyinCount(author.followerCount)}  ·  获赞 ${formatDouyinCount(author.receivedLikeCount)}  ·  作品 ${author.publishedCount}",
                    color = Palette.TextMuted,
                    fontSize = 11.5.sp,
                )
            }
            SmallButton(if (author.isFollowed) "已关注" else "关注") { onToggleFollow() }
        }
        Spacer(Modifier.height(10.dp))
        DouyinVideoGrid(
            videos = videos,
            loading = loading,
            error = error,
            hasMore = hasMore,
            emptyHint = "暂无作品",
            onRetry = onLoadMore,
            onLoadMore = onLoadMore,
            onPlay = onPlay,
        )
    }
}

@Composable
private fun DouyinSettingsSection(
    onOpenLogin: () -> Unit,
    onNotice: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("浏览与播放设置（参考 myDV）", color = Palette.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)

        SettingPillRow("默认浏览模式") {
            DouyinBrowseMode.entries.forEach { m ->
                OptionPill(m.label, DouyinSettings.browseMode == m) {
                    DouyinSettings.chooseBrowseMode(m)
                    onNotice("默认浏览模式：${m.label}")
                }
            }
        }

        SettingPillRow("默认画质") {
            DouyinVideoQuality.entries.forEach { q ->
                OptionPill(q.label, DouyinSettings.quality == q) {
                    DouyinSettings.chooseQuality(q)
                    onNotice("默认画质：${q.label}")
                }
            }
        }

        SettingPillRow("解码策略") {
            DouyinDecoderStrategy.entries.forEach { d ->
                OptionPill(d.label, DouyinSettings.decoderStrategy == d) {
                    DouyinSettings.chooseDecoder(d)
                    onNotice("解码策略：${d.label}")
                }
            }
        }

        SettingPillRow("推荐流与播放器选项") {
            OptionPill(if (DouyinSettings.filterVertical) "过滤竖屏：开" else "过滤竖屏：关", DouyinSettings.filterVertical) {
                DouyinSettings.chooseFilterVertical(!DouyinSettings.filterVertical)
            }
            OptionPill(if (DouyinSettings.autoPlayNext) "播完连播：开" else "播完连播：关", DouyinSettings.autoPlayNext) {
                DouyinSettings.chooseAutoPlayNext(!DouyinSettings.autoPlayNext)
            }
            OptionPill(if (DouyinSettings.showClock) "播放器时钟：开" else "播放器时钟：关", DouyinSettings.showClock) {
                DouyinSettings.chooseShowClock(!DouyinSettings.showClock)
            }
        }

        SettingPillRow("弹幕设置") {
            OptionPill(if (DouyinSettings.danmakuEnabled) "弹幕：开" else "弹幕：关", DouyinSettings.danmakuEnabled) {
                DouyinSettings.chooseDanmakuEnabled(!DouyinSettings.danmakuEnabled)
            }
            SmallButton("字号 ${(DouyinSettings.danmakuFontScale * 100).toInt()}%") {
                val next = if (DouyinSettings.danmakuFontScale >= 1.35f) 0.8f else DouyinSettings.danmakuFontScale + 0.2f
                DouyinSettings.chooseDanmakuFontScale(next)
            }
            SmallButton("透明度 ${(DouyinSettings.danmakuAlpha * 100).toInt()}%") {
                val next = if (DouyinSettings.danmakuAlpha <= 0.45f) 1.0f else DouyinSettings.danmakuAlpha - 0.15f
                DouyinSettings.chooseDanmakuAlpha(next)
            }
            SmallButton("速度 ${String.format(java.util.Locale.US, "%.1fx", DouyinSettings.danmakuSpeed)}") {
                val next = if (DouyinSettings.danmakuSpeed >= 1.5f) 0.8f else DouyinSettings.danmakuSpeed + 0.2f
                DouyinSettings.chooseDanmakuSpeed(next)
            }
            SmallButton("区域 ${(DouyinSettings.danmakuArea * 100).toInt()}%") {
                val next = if (DouyinSettings.danmakuArea >= 0.9f) 0.3f else DouyinSettings.danmakuArea + 0.2f
                DouyinSettings.chooseDanmakuArea(next)
            }
        }

        SettingPillRow("账号与缓存") {
            SmallButton(if (DouyinApi.isLoggedIn) "切换/重新登录" else "登录抖音账号") { onOpenLogin() }
            if (DouyinApi.isLoggedIn) {
                SmallButton("退出登录") {
                    DouyinApi.logout()
                    onNotice("已退出登录")
                }
            }
            SmallButton("清空已看去重记录") {
                DouyinSettings.clearWatched()
                onNotice("已清空推荐去重历史")
            }
        }
    }
}

@Composable
private fun SettingPillRow(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x12FFFFFF))
            .padding(14.dp),
    ) {
        Text(title, color = Palette.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun OptionPill(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 12.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color(0x18FFFFFF),
        focusedColor = if (selected) Palette.TextPrimary else Color(0x2BFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
        )
    }
}
