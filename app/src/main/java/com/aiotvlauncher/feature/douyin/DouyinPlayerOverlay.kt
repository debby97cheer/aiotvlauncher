package com.aiotvlauncher.feature.douyin

import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.aiotvlauncher.R
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.douyin.DouyinApi
import com.aiotvlauncher.data.douyin.DouyinDanmaku
import com.aiotvlauncher.data.douyin.DouyinLiveRoom
import com.aiotvlauncher.data.douyin.DouyinMediaCache
import com.aiotvlauncher.data.douyin.DouyinSettings
import com.aiotvlauncher.data.douyin.DouyinStreamDataSource
import com.aiotvlauncher.data.douyin.DouyinUserProfile
import com.aiotvlauncher.data.douyin.DouyinVideo
import com.aiotvlauncher.data.douyin.DouyinVideoQuality
import com.aiotvlauncher.data.douyin.formatDouyinCount
import com.aiotvlauncher.data.douyin.formatDouyinDuration
import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

private const val TAG = "DouyinPlayer"

/**
 * 抖音全屏遥控 + 触控视频播放器（对齐 `yangyu2004/myDV` 并补齐平板/手机原生触屏手感）：
 * - 播放链路：专用 [DouyinStreamDataSource]（带 Referer/Origin + 仅可信域名 Cookie + 20 跳重定向）
 *   + 三级自动容灾（多 CDN 切换 → 国内直连/代理双向切换 → 重拉详情刷新过期链接）；
 * - 触屏手势：上下滑切上/下一条视频、左右滑快进快退、底部进度条点击/拖拽跳转、
 *   单击显隐控制栏、双击暂停/播放、长按画面 2.0x 临时快放（松手恢复）、右侧悬浮操作栏；
 * - 遥控器：↑/↓ 切视频、←/→ 快退快进 10 秒、确认暂停、菜单键打开完整面板、返回键退出。
 */
@OptIn(UnstableApi::class)
@Composable
fun DouyinVideoPlayerOverlay(
    videos: List<DouyinVideo>,
    startIndex: Int,
    onLoadMore: () -> Unit,
    onOpenAuthor: (DouyinUserProfile) -> Unit,
    onNeedLogin: () -> Unit,
    onClose: () -> Unit,
) {
    if (videos.isEmpty()) {
        onClose()
        return
    }
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val playerFocus = remember { FocusRequester() }
    val firstActionFocus = remember { FocusRequester() }
    var actionRailFocused by remember { mutableStateOf(false) }
    var pendingFocusRail by remember { mutableStateOf(false) }
    var okLongPressJob by remember { mutableStateOf<Job?>(null) }
    var okLongPressFired by remember { mutableStateOf(false) }
    var lastKeySeekTargetMs by remember { mutableLongStateOf(0L) }
    var lastKeySeekAtMs by remember { mutableLongStateOf(0L) }

    var index by remember(startIndex) { mutableIntStateOf(startIndex.coerceIn(0, videos.lastIndex)) }
    val currentVideo = videos.getOrNull(index) ?: videos.first()

    var liked by remember(currentVideo.videoId) { mutableStateOf(currentVideo.isLiked) }
    var collected by remember(currentVideo.videoId) { mutableStateOf(currentVideo.isCollected) }
    var followed by remember(currentVideo.videoId) { mutableStateOf(currentVideo.author?.isFollowed ?: false) }
    var hudVisible by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var firstFrameRendered by remember(currentVideo.videoId) { mutableStateOf(false) }
    var showBufferingHint by remember(currentVideo.videoId) { mutableStateOf(false) }
    var posMs by remember { mutableLongStateOf(0L) }
    var durMs by remember(currentVideo.videoId) { mutableLongStateOf(currentVideo.durationMs) }
    var clockText by remember { mutableStateOf("") }
    var danmakuList by remember(currentVideo.videoId) { mutableStateOf<List<DouyinDanmaku>>(emptyList()) }

    // 三级容灾状态：URL 索引 + 通道切换标记 + 详情刷新后的新鲜 URL 列表
    var refreshedUrls by remember(currentVideo.videoId) { mutableStateOf<List<String>?>(null) }
    var urlAttempt by remember(currentVideo.videoId, DouyinSettings.quality, DouyinSettings.decoderStrategy) {
        mutableIntStateOf(0)
    }
    var channelFlipped by remember(currentVideo.videoId) { mutableStateOf(false) }
    var detailRefreshed by remember(currentVideo.videoId) { mutableStateOf(false) }
    var retryNonce by remember(currentVideo.videoId) { mutableIntStateOf(0) }

    val baseUrls = remember(currentVideo.videoId, DouyinSettings.quality, DouyinSettings.decoderStrategy) {
        DouyinApi.selectVideoUrls(currentVideo, DouyinSettings.quality, DouyinSettings.decoderStrategy)
    }
    val urls = refreshedUrls ?: baseUrls
    val activeUrl = urls.getOrNull(urlAttempt)

    // 触屏手势状态
    var boost2x by remember { mutableStateOf(false) }
    var dragVerticalPx by remember { mutableFloatStateOf(0f) }
    var seekPreviewMs by remember { mutableStateOf<Long?>(null) }
    var seekDeltaSec by remember { mutableIntStateOf(0) }
    var containerWidthPx by remember { mutableIntStateOf(1080) }

    // 动态 OkHttp 客户端引用：切直连/代理时下一次 prepare() 立即生效
    val initialPick = remember {
        runCatching { PlaybackHttp.pickClientFor("https://v26-web.douyinvod.com/") }
            .getOrElse { PlaybackHttp.compatClient to true }
    }
    val usingDirectRef = remember { AtomicReference(initialPick.second) }
    val activeClientRef = remember { AtomicReference<OkHttpClient>(initialPick.first) }

    // 供 Player.Listener 读取最新状态，彻底消除 DisposableEffect 陈旧闭包 Bug
    val latestUrls by rememberUpdatedState(urls)
    val latestVideos by rememberUpdatedState(videos)
    val latestIndex by rememberUpdatedState(index)
    val latestVideo by rememberUpdatedState(currentVideo)
    val latestUrlAttempt by rememberUpdatedState(urlAttempt)
    val latestChannelFlipped by rememberUpdatedState(channelFlipped)
    val latestDetailRefreshed by rememberUpdatedState(detailRefreshed)

    DisposableEffect(Unit) {
        NavSignals.setOverlay("douyin_video", true)
        onDispose { NavSignals.setOverlay("douyin_video", false) }
    }

    BackHandler {
        when {
            menuOpen -> menuOpen = false
            actionRailFocused -> {
                actionRailFocused = false
                runCatching { playerFocus.requestFocus() }
            }
            else -> onClose()
        }
    }

    val player = remember(context) {
        val dsFactory = DouyinStreamDataSource.Factory(
            clientProvider = { activeClientRef.get() },
            cookieProvider = { DouyinApi.activeCookieHeader() },
        )
        val cachedFactory = runCatching {
            DouyinMediaCache.createCacheDataSourceFactory(context, dsFactory)
        }.getOrElse { dsFactory }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 45_000,
                /* bufferForPlaybackMs = */ 250,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500,
            )
            .setBackBuffer(/* backBufferDurationMs = */ 5_000, /* retainBackBufferFromKeyframe = */ true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cachedFactory))
            .build().apply {
                playWhenReady = true
            }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                isBuffering = false
                showBufferingHint = false
            }

            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = (state == Player.STATE_BUFFERING)
                if (state == Player.STATE_READY) {
                    errorMsg = null
                    showBufferingHint = false
                } else if (state == Player.STATE_ENDED) {
                    if (DouyinSettings.autoPlayNext && latestIndex < latestVideos.lastIndex) {
                        index = latestIndex + 1
                    } else {
                        player.seekTo(0)
                        player.play()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val curUrls = latestUrls
                val curIdx = latestUrlAttempt
                val curUrl = curUrls.getOrNull(curIdx).orEmpty()
                Log.w(
                    TAG,
                    "起播异常 vid=${latestVideo.videoId} code=${error.errorCode}(${error.errorCodeName}) " +
                        "attempt=${curIdx + 1}/${curUrls.size} direct=${usingDirectRef.get()} " +
                        "cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message} url=${curUrl.take(96)}",
                )
                // Tier 1: 尝试下一条备用 URL；若当前主机报 403，优先跳过同主机冗余链直接换不同主机
                val failedHost = runCatching { java.net.URI(curUrl).host }.getOrNull()
                if (curIdx + 1 < curUrls.size) {
                    val nextDiffHost = if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && failedHost != null) {
                        ((curIdx + 1) until curUrls.size).firstOrNull { idx ->
                            runCatching { java.net.URI(curUrls[idx]).host }.getOrNull() != failedHost
                        }
                    } else null
                    urlAttempt = nextDiffHost ?: (curIdx + 1)
                    return
                }
                // Tier 2: 双向切换网络通道（国内真实 IP 直连 ↔ 代理通道）从头再试
                if (!latestChannelFlipped) {
                    val (altClient, altDirect) = PlaybackHttp.alternateClient(usingDirectRef.get())
                    activeClientRef.set(altClient)
                    usingDirectRef.set(altDirect)
                    channelFlipped = true
                    urlAttempt = 0
                    retryNonce++
                    notice = if (altDirect) "已自动切换至国内直连通道重试…" else "已自动切换至代理通道重试…"
                    return
                }
                // Tier 3: 重拉一次视频详情，刷新可能过期的 CDN 签名 URL
                if (!latestDetailRefreshed) {
                    detailRefreshed = true
                    val vid = latestVideo.videoId
                    notice = "正在刷新视频播放地址…"
                    scope.launch {
                        runCatching { DouyinApi.fetchVideoDetail(vid) }
                            .onSuccess { fresh ->
                                val freshList = DouyinApi.selectVideoUrls(
                                    fresh,
                                    DouyinSettings.quality,
                                    DouyinSettings.decoderStrategy,
                                )
                                if (freshList.isNotEmpty()) {
                                    // 重置为首选通道再试新鲜链接
                                    val (cli, dir) = PlaybackHttp.pickClientFor(freshList.first())
                                    activeClientRef.set(cli)
                                    usingDirectRef.set(dir)
                                    channelFlipped = false
                                    refreshedUrls = freshList
                                    urlAttempt = 0
                                    retryNonce++
                                } else {
                                    isBuffering = false
                                    errorMsg = "刷新地址失败（${error.errorCodeName}），可上滑切换下一条"
                                }
                            }
                            .onFailure {
                                isBuffering = false
                                errorMsg = "播放失败（${error.errorCodeName}），可点重试或上滑下一条"
                            }
                    }
                    return
                }
                isBuffering = false
                errorMsg = "播放失败（${error.errorCodeName}），可点重试或上滑切换下一条"
            }
        }
        player.addListener(listener)
        onDispose {
            DouyinMediaCache.cancelPreloads()
            player.removeListener(listener)
            player.release()
        }
    }

    // 息屏 / 切换 HDMI 信号源时自动暂停并释放硬件解码器，防止长待机后解码器挂死
    val videoLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(videoLifecycle, player) {
        var stoppedForStandby = false
        var resumeAfter = true
        var savedPos = 0L
        val appCtx = context.applicationContext

        fun suspendPlayer() {
            if (stoppedForStandby) return
            resumeAfter = player.playWhenReady
            savedPos = player.currentPosition.coerceAtLeast(0L)
            stoppedForStandby = true
            DouyinMediaCache.cancelPreloads()
            runCatching {
                player.playWhenReady = false
                player.stop()
            }
        }

        fun resumePlayer() {
            if (!stoppedForStandby) return
            stoppedForStandby = false
            runCatching {
                if (player.mediaItemCount > 0) {
                    if (savedPos > 0L) player.seekTo(savedPos)
                    player.prepare()
                    player.playWhenReady = resumeAfter
                }
            }
        }

        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            when (ev) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> if (!stoppedForStandby) runCatching { player.pause() }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> suspendPlayer()
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> resumePlayer()
                else -> Unit
            }
        }
        val screenRx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.content.Intent.ACTION_SCREEN_OFF -> suspendPlayer()
                    android.content.Intent.ACTION_SCREEN_ON -> {
                        if (videoLifecycle.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                            resumePlayer()
                        }
                    }
                }
            }
        }
        videoLifecycle.lifecycle.addObserver(obs)
        val reg = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                appCtx,
                screenRx,
                android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply {
                    addAction(android.content.Intent.ACTION_SCREEN_ON)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            ) != null
        }.getOrDefault(false)
        onDispose {
            videoLifecycle.lifecycle.removeObserver(obs)
            if (reg) runCatching { appCtx.unregisterReceiver(screenRx) }
        }
    }

    // 后台滑动窗口预加载下 2 条 + 上 1 条视频前 2.5MB，实现上下滑无缝无感秒开
    LaunchedEffect(index, videos.size, DouyinSettings.quality, DouyinSettings.decoderStrategy) {
        DouyinMediaCache.preloadAround(
            context = context,
            videos = videos,
            currentIndex = index,
            quality = DouyinSettings.quality,
            decoderStrategy = DouyinSettings.decoderStrategy,
            clientProvider = { activeClientRef.get() },
            cookieProvider = { DouyinApi.activeCookieHeader() },
        )
    }

    // 仅当真正缓冲超过 1.2 秒才显示轻提示，正常预加载秒开（50~150ms）全程不弹「正在加载视频」
    LaunchedEffect(isBuffering, currentVideo.videoId) {
        if (isBuffering) {
            delay(1_200L)
            if (isBuffering) showBufferingHint = true
        } else {
            showBufferingHint = false
        }
    }

    // 切视频 / 切线路 / 切通道时准备播放
    LaunchedEffect(activeUrl, currentVideo.videoId, retryNonce) {
        errorMsg = null
        isBuffering = true
        showBufferingHint = false
        firstFrameRendered = false
        posMs = 0L
        if (activeUrl.isNullOrBlank()) {
            if (!detailRefreshed) {
                detailRefreshed = true
                runCatching { DouyinApi.fetchVideoDetail(currentVideo.videoId) }
                    .onSuccess { fresh ->
                        val freshList = DouyinApi.selectVideoUrls(
                            fresh,
                            DouyinSettings.quality,
                            DouyinSettings.decoderStrategy,
                        )
                        if (freshList.isNotEmpty()) {
                            refreshedUrls = freshList
                            urlAttempt = 0
                            retryNonce++
                            return@LaunchedEffect
                        }
                    }
            }
            isBuffering = false
            errorMsg = "该视频暂无可用播放地址，请上滑切换下一条"
            return@LaunchedEffect
        }
        if (!channelFlipped) {
            val (cli, dir) = runCatching { PlaybackHttp.pickClientFor(activeUrl) }
                .getOrElse { PlaybackHttp.compatClient to true }
            activeClientRef.set(cli)
            usingDirectRef.set(dir)
        }
        player.setMediaItem(MediaItem.fromUri(activeUrl))
        player.playbackParameters = PlaybackParameters(if (boost2x) 2.0f else DouyinSettings.playbackSpeed)
        player.prepare()
        player.playWhenReady = true
        DouyinSettings.markWatched(currentVideo.videoId)
        currentVideo.author?.userId?.let { uid ->
            scope.launch { DouyinApi.recordWatchHistory(uid, currentVideo.videoId) }
        }
        if (index >= videos.lastIndex - 2) onLoadMore()
    }

    LaunchedEffect(DouyinSettings.playbackSpeed, boost2x) {
        player.playbackParameters = PlaybackParameters(if (boost2x) 2.0f else DouyinSettings.playbackSpeed)
    }

    // 拉取前 2 分钟分片弹幕
    LaunchedEffect(currentVideo.videoId, DouyinSettings.danmakuEnabled) {
        if (!DouyinSettings.danmakuEnabled) {
            danmakuList = emptyList()
            return@LaunchedEffect
        }
        val first = runCatching { DouyinApi.fetchDanmaku(currentVideo, 0L, 60_000L) }.getOrDefault(emptyList())
        danmakuList = first
        if (currentVideo.durationMs > 60_000L) {
            val second = runCatching {
                DouyinApi.fetchDanmaku(currentVideo, 60_000L, minOf(120_000L, currentVideo.durationMs))
            }.getOrDefault(emptyList())
            if (second.isNotEmpty()) {
                danmakuList = (first + second).distinctBy { it.commentId }.sortedBy { it.offsetMs }
            }
        }
    }

    // 进度与右上角时钟轮询
    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            if (seekPreviewMs == null) {
                posMs = player.currentPosition.coerceAtLeast(0L)
            }
            val d = player.duration
            if (d > 0) durMs = d
            clockText = fmt.format(Date())
            delay(250L)
        }
    }

    // HUD 自动淡出（暂停 / 菜单 / 拖拽 / 遥控器聚焦右侧按钮栏期间保持常显）
    LaunchedEffect(hudVisible, menuOpen, actionRailFocused, index, isPlaying, seekPreviewMs) {
        if (hudVisible && !menuOpen && !actionRailFocused && isPlaying && seekPreviewMs == null) {
            delay(4_500L)
            hudVisible = false
        }
    }

    LaunchedEffect(pendingFocusRail, hudVisible) {
        if (pendingFocusRail && hudVisible) {
            delay(50)
            if (runCatching { firstActionFocus.requestFocus(); true }.getOrDefault(false)) {
                actionRailFocused = true
            }
            pendingFocusRail = false
        }
    }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { playerFocus.requestFocus() }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_400L)
            notice = null
        }
    }

    LaunchedEffect(menuOpen) {
        if (!menuOpen) {
            delay(80)
            runCatching { playerFocus.requestFocus() }
        }
    }

    fun switchDelta(delta: Int) {
        lastKeySeekAtMs = 0L
        val next = index + delta
        if (next in videos.indices) {
            index = next
        } else if (delta > 0) {
            onLoadMore()
            notice = "正在加载更多推荐视频…"
        } else {
            notice = "已经是第一条视频"
        }
    }

    fun seekBy(deltaMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val maxDur = durMs.takeIf { it > 0L } ?: player.duration.coerceAtLeast(0L)
        val target = computeDouyinKeySeekTarget(
            currentPosMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = maxDur,
            deltaMs = deltaMs,
            lastTargetMs = lastKeySeekTargetMs,
            elapsedSinceLastMs = if (lastKeySeekAtMs > 0L) now - lastKeySeekAtMs else Long.MAX_VALUE,
        )
        lastKeySeekTargetMs = target
        lastKeySeekAtMs = now
        hudVisible = true
        player.seekTo(target)
        posMs = target
        val sec = deltaMs / 1000L
        val prefix = if (sec >= 0) "快进 +${sec}s" else "快退 ${sec}s"
        notice = "$prefix（${formatDouyinDuration(target)}）"
    }

    fun enterActionRail() {
        hudVisible = true
        pendingFocusRail = true
    }

    fun toggleLike() {
        if (!DouyinApi.isLoggedIn) {
            onNeedLogin()
            return
        }
        val next = !liked
        scope.launch {
            runCatching { DouyinApi.setVideoLiked(currentVideo.videoId, next) }
                .onSuccess { liked = next; notice = if (next) "已点赞" else "已取消点赞" }
                .onFailure { notice = it.message }
        }
    }

    fun toggleCollect() {
        if (!DouyinApi.isLoggedIn) {
            onNeedLogin()
            return
        }
        val next = !collected
        scope.launch {
            runCatching { DouyinApi.setVideoCollected(currentVideo.videoId, next) }
                .onSuccess { collected = next; notice = if (next) "已收藏" else "已取消收藏" }
                .onFailure { notice = it.message }
        }
    }

    fun toggleFollow() {
        val author = currentVideo.author ?: return
        if (!DouyinApi.isLoggedIn) {
            onNeedLogin()
            return
        }
        val next = !followed
        scope.launch {
            runCatching { DouyinApi.setUserFollowed(author.userId, author.secUserId, next) }
                .onSuccess { followed = next; notice = if (next) "已关注 ${author.nickname}" else "已取消关注" }
                .onFailure { notice = it.message }
        }
    }

    val swipeThresholdPx = with(density) { 72.dp.toPx() }
    val dragHintThresholdPx = with(density) { 40.dp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { if (it.width > 0) containerWidthPx = it.width }
            .focusRequester(playerFocus)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (menuOpen || errorMsg != null) return@onPreviewKeyEvent false
                val isConfirm = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.Spacebar
                // 长按 OK 刚送焦到右侧按钮栏时，吞掉同一次按键后续重复 KeyDown 及松手 KeyUp，防止误触发首个按钮
                if (okLongPressFired && isConfirm) {
                    if (ev.type == KeyEventType.KeyUp) {
                        okLongPressFired = false
                    }
                    return@onPreviewKeyEvent true
                }
                // 焦点位于右侧悬浮操作栏时：↑↓ 与确认键交给右侧按钮导航，按 ← 退回视频快进控制态
                if (actionRailFocused) {
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    return@onPreviewKeyEvent when (ev.key) {
                        Key.DirectionLeft -> {
                            actionRailFocused = false
                            pendingFocusRail = false
                            runCatching { playerFocus.requestFocus() }
                            true
                        }
                        Key.Menu -> {
                            menuOpen = true
                            true
                        }
                        else -> false
                    }
                }
                if (isConfirm) {
                    return@onPreviewKeyEvent when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (ev.nativeKeyEvent.repeatCount == 0) {
                                okLongPressFired = false
                                okLongPressJob?.cancel()
                                okLongPressJob = scope.launch {
                                    delay(450L)
                                    okLongPressFired = true
                                    enterActionRail()
                                }
                            }
                            true
                        }
                        KeyEventType.KeyUp -> {
                            okLongPressJob?.cancel()
                            okLongPressJob = null
                            if (!okLongPressFired) {
                                hudVisible = true
                                if (player.isPlaying) player.pause() else player.play()
                            }
                            okLongPressFired = false
                            true
                        }
                        else -> false
                    }
                }
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionDown, Key.ChannelDown, Key.PageDown -> {
                        switchDelta(+1); true
                    }
                    Key.DirectionUp, Key.ChannelUp, Key.PageUp -> {
                        switchDelta(-1); true
                    }
                    Key.DirectionRight, Key.MediaFastForward -> {
                        // 右键固定执行快进（不再抢焦进入右侧功能按钮栏）
                        seekBy(+10_000L)
                        true
                    }
                    Key.DirectionLeft, Key.MediaRewind -> {
                        seekBy(-10_000L)
                        true
                    }
                    Key.Menu -> {
                        // 菜单键进入右侧功能按钮栏；已在按钮栏内再按菜单键打开完整设置面板
                        enterActionRail()
                        true
                    }
                    else -> false
                }
            },
    ) {
        // 视频渲染层：必须加载 R.layout.view_player（app:surface_type="texture_view"），
        // 避免 SurfaceView 在 Compose 叠层/硬件解码切换时卡死在第一帧或与封面层 Z 序冲突。
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.view_player, null) as PlayerView).apply {
                    useController = false
                    isClickable = false
                    isFocusable = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    this.player = player
                }
            },
            update = { view ->
                if (view.player !== player) view.player = player
            },
        )

        // 首帧未出前的封面过渡层：一旦收到首帧或播放器已推进播放位置立刻淡出，绝不挡住视频画面
        val videoVisible = firstFrameRendered || (isPlaying && !isBuffering && posMs > 50L)
        val coverAlpha by animateFloatAsState(
            targetValue = if (videoVisible) 0f else 1f,
            animationSpec = tween(durationMillis = 120),
            label = "dyCoverFade",
        )
        if (coverAlpha > 0.01f && currentVideo.coverUrl.isNotBlank()) {
            AsyncImage(
                model = currentVideo.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .alpha(coverAlpha),
            )
        }

        // 全屏触控手势层：单击显隐 HUD、双击暂停/播放、长按 2.0x 快放、上下滑切视频、左右滑快进快退
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(menuOpen) {
                    detectTapGestures(
                        onTap = {
                            if (menuOpen) menuOpen = false else hudVisible = !hudVisible
                        },
                        onDoubleTap = {
                            if (menuOpen) return@detectTapGestures
                            hudVisible = true
                            if (player.isPlaying) {
                                player.pause()
                                notice = "已暂停（双击继续）"
                            } else {
                                player.play()
                                notice = "继续播放"
                            }
                        },
                        onLongPress = {
                            if (!menuOpen && player.isPlaying) {
                                boost2x = true
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (boost2x) boost2x = false
                        },
                    )
                }
                .pointerInput(menuOpen, currentVideo.videoId, durMs, containerWidthPx) {
                    var dragMode = 0 // 0=未判定, 1=竖滑切视频, 2=横滑快进退
                    var startPosMs = 0L
                    var totalDx = 0f
                    var totalDy = 0f
                    detectDragGestures(
                        onDragStart = {
                            if (menuOpen) return@detectDragGestures
                            dragMode = 0
                            totalDx = 0f
                            totalDy = 0f
                            dragVerticalPx = 0f
                            startPosMs = player.currentPosition.coerceAtLeast(0L)
                        },
                        onDragEnd = {
                            if (dragMode == 1) {
                                if (totalDy <= -swipeThresholdPx) {
                                    switchDelta(+1)
                                } else if (totalDy >= swipeThresholdPx) {
                                    switchDelta(-1)
                                }
                            } else if (dragMode == 2) {
                                seekPreviewMs?.let { target ->
                                    player.seekTo(target)
                                    posMs = target
                                }
                            }
                            dragMode = 0
                            dragVerticalPx = 0f
                            seekPreviewMs = null
                            seekDeltaSec = 0
                        },
                        onDragCancel = {
                            dragMode = 0
                            dragVerticalPx = 0f
                            seekPreviewMs = null
                            seekDeltaSec = 0
                        },
                        onDrag = { change, dragAmount ->
                            if (menuOpen) return@detectDragGestures
                            change.consume()
                            totalDx += dragAmount.x
                            totalDy += dragAmount.y
                            if (dragMode == 0 && (abs(totalDx) > 18f || abs(totalDy) > 18f)) {
                                dragMode = if (abs(totalDy) >= abs(totalDx)) 1 else 2
                            }
                            if (dragMode == 1) {
                                dragVerticalPx = totalDy
                            } else if (dragMode == 2 && durMs > 0L) {
                                val spanMs = minOf(durMs, 90_000L).coerceAtLeast(15_000L)
                                val deltaMs = ((totalDx / containerWidthPx.coerceAtLeast(320)) * spanMs).toLong()
                                val target = (startPosMs + deltaMs).coerceIn(0L, durMs)
                                seekPreviewMs = target
                                seekDeltaSec = ((target - startPosMs) / 1000L).toInt()
                                hudVisible = true
                            }
                        },
                    )
                },
        )

        // 60~120fps VSync 原生 Canvas 丝滑弹幕叠层
        if (DouyinSettings.danmakuEnabled && danmakuList.isNotEmpty()) {
            DouyinDanmakuOverlay(
                comments = danmakuList,
                player = player,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                playbackSpeed = if (boost2x) 2.0f else DouyinSettings.playbackSpeed,
                fontScale = DouyinSettings.danmakuFontScale,
                alpha = DouyinSettings.danmakuAlpha,
                speedFactor = DouyinSettings.danmakuSpeed,
                areaRatio = DouyinSettings.danmakuArea,
            )
        }

        // 右上角时钟
        if (DouyinSettings.showClock && clockText.isNotEmpty()) {
            Text(
                clockText,
                color = Color(0xCCFFFFFF),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(18.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x66000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }

        // 长按 2.0x 临时快放提示
        if (boost2x) {
            Text(
                "2.0x 快放中（松手恢复）",
                color = Color.White,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 20.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xCC111318))
                    .padding(horizontal = 16.dp, vertical = 7.dp),
            )
        } else if (notice != null) {
            Text(
                notice!!,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 20.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xB3000000))
                    .padding(horizontal = 16.dp, vertical = 7.dp),
            )
        }

        // 上下滑切视频实时手势提示
        if (abs(dragVerticalPx) > dragHintThresholdPx) {
            val hintText = when {
                dragVerticalPx <= -swipeThresholdPx -> "松手切换下一条"
                dragVerticalPx < 0f -> "继续上滑切换下一条"
                dragVerticalPx >= swipeThresholdPx -> "松手切换上一条"
                else -> "继续下滑切换上一条"
            }
            Text(
                hintText,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xCC111318))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }

        // 左右滑快进/快退预览 HUD
        seekPreviewMs?.let { target ->
            val sign = if (seekDeltaSec >= 0) "+" else ""
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC111318))
                    .padding(horizontal = 22.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "${sign}${seekDeltaSec}s",
                    color = Color(0xFF60A5FA),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "${formatDouyinDuration(target)} / ${formatDouyinDuration(durMs)}",
                    color = Color.White,
                    fontSize = 14.sp,
                )
            }
        }

        // 仅当网络弱导致真正卡顿超过 1.2 秒时轻提示，日常无缝切视频不闪烁
        if (showBufferingHint && isBuffering && errorMsg == null && seekPreviewMs == null && abs(dragVerticalPx) <= dragHintThresholdPx) {
            Text(
                "网络缓冲中…",
                color = Color(0xE6FFFFFF),
                fontSize = 12.5.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        // 错误提示卡片
        errorMsg?.let { err ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xE0111318))
                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(16.dp))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(err, color = Color(0xFFFCA5A5), fontSize = 14.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SmallButton("重试") {
                        channelFlipped = false
                        detailRefreshed = false
                        urlAttempt = 0
                        retryNonce++
                    }
                    SmallButton("切通道重试") {
                        val (altClient, altDirect) = PlaybackHttp.alternateClient(usingDirectRef.get())
                        activeClientRef.set(altClient)
                        usingDirectRef.set(altDirect)
                        channelFlipped = true
                        urlAttempt = 0
                        retryNonce++
                    }
                    SmallButton("下一条") { switchDelta(+1) }
                    SmallButton("返回") { onClose() }
                }
            }
        }

        // 右侧抖音风格悬浮操作栏（触屏直接点击；遥控器按 菜单键 / 长按 OK 进入，↑↓ 选按钮，← / 返回退回视频）
        if (hudVisible && !menuOpen) {
            val hasAuthor = currentVideo.author != null
            val railFocusable = actionRailFocused || pendingFocusRail
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 16.dp)
                    .onFocusChanged { actionRailFocused = it.hasFocus },
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                currentVideo.author?.let { author ->
                    TouchActionPill(
                        title = "作者",
                        sub = author.nickname.take(4),
                        canFocus = railFocusable,
                        focusRequester = firstActionFocus,
                    ) {
                        onClose()
                        onOpenAuthor(author)
                    }
                }
                TouchActionPill(
                    title = if (liked) "已赞" else "点赞",
                    sub = formatDouyinCount(currentVideo.likeCount),
                    highlighted = liked,
                    highlightColor = Color(0xFFEF4444),
                    canFocus = railFocusable,
                    focusRequester = if (!hasAuthor) firstActionFocus else null,
                    onClick = ::toggleLike,
                )
                TouchActionPill(
                    title = if (collected) "已藏" else "收藏",
                    sub = formatDouyinCount(currentVideo.collectCount),
                    highlighted = collected,
                    highlightColor = Color(0xFFF59E0B),
                    canFocus = railFocusable,
                    onClick = ::toggleCollect,
                )
                if (currentVideo.author != null) {
                    TouchActionPill(
                        title = if (followed) "已关" else "关注",
                        sub = if (followed) "已关注" else "+关注",
                        highlighted = followed,
                        highlightColor = Color(0xFF22C55E),
                        canFocus = railFocusable,
                        onClick = ::toggleFollow,
                    )
                }
                TouchActionPill(
                    title = if (DouyinSettings.danmakuEnabled) "弹幕开" else "弹幕关",
                    sub = "弹幕",
                    highlighted = DouyinSettings.danmakuEnabled,
                    canFocus = railFocusable,
                    onClick = { DouyinSettings.chooseDanmakuEnabled(!DouyinSettings.danmakuEnabled) },
                )
                TouchActionPill(
                    title = "${DouyinSettings.playbackSpeed}x",
                    sub = "倍速",
                    canFocus = railFocusable,
                    onClick = {
                        val quick = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
                        val nextIdx = (quick.indexOf(DouyinSettings.playbackSpeed) + 1) % quick.size
                        DouyinSettings.chooseSpeed(quick[nextIdx])
                        notice = "倍速：${quick[nextIdx]}x"
                    },
                )
                TouchActionPill("更多", "设置", canFocus = railFocusable) { menuOpen = true }
            }
        }

        // 底部信息栏 + 可拖拽/点击进度条 + 快捷按钮
        if (hudVisible && !menuOpen) {
            val shownPos = seekPreviewMs ?: posMs
            val fraction = if (durMs > 0L) (shownPos.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
                    .padding(start = 24.dp, end = 96.dp, top = 16.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "@${currentVideo.author?.nickname ?: "抖音作者"}",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "${index + 1}/${videos.size}  ·  ${DouyinSettings.quality.label}  ·  ${DouyinSettings.playbackSpeed}x",
                        color = Color(0xB3FFFFFF),
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    SmallButton("上一条") { switchDelta(-1) }
                    Spacer(Modifier.width(6.dp))
                    SmallButton("下一条") { switchDelta(+1) }
                    Spacer(Modifier.width(6.dp))
                    SmallButton(if (isPlaying) "暂停" else "播放") {
                        if (player.isPlaying) player.pause() else player.play()
                    }
                    Spacer(Modifier.width(6.dp))
                    SmallButton("退出") { onClose() }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    currentVideo.description,
                    color = Color(0xE6FFFFFF),
                    fontSize = 13.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))

                // 触控友好进度条：支持直接点按任意位置跳转或横向拖动
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatDouyinDuration(shownPos), color = Color(0xCCFFFFFF), fontSize = 11.5.sp)
                    Spacer(Modifier.width(10.dp))
                    var barWidthPx by remember { mutableIntStateOf(1) }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(26.dp)
                            .onSizeChanged { if (it.width > 0) barWidthPx = it.width }
                            .pointerInput(durMs, barWidthPx) {
                                detectTapGestures { offset ->
                                    if (durMs > 0L) {
                                        val p = (offset.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                                        val target = (durMs * p).toLong()
                                        player.seekTo(target)
                                        posMs = target
                                    }
                                }
                            }
                            .pointerInput(durMs, barWidthPx) {
                                detectHorizontalDragGestures(
                                    onDragEnd = {
                                        seekPreviewMs?.let { target ->
                                            player.seekTo(target)
                                            posMs = target
                                        }
                                        seekPreviewMs = null
                                        seekDeltaSec = 0
                                    },
                                    onDragCancel = {
                                        seekPreviewMs = null
                                        seekDeltaSec = 0
                                    },
                                    onHorizontalDrag = { change, _ ->
                                        change.consume()
                                        if (durMs > 0L) {
                                            val p = (change.position.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                                            val target = (durMs * p).toLong()
                                            seekPreviewMs = target
                                            seekDeltaSec = ((target - posMs) / 1000L).toInt()
                                        }
                                    },
                                )
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0x44FFFFFF)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(fraction)
                                    .background(Color.White),
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(formatDouyinDuration(durMs), color = Color(0xCCFFFFFF), fontSize = 11.5.sp)
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    if (actionRailFocused) {
                        "右侧操作栏：↑↓ 选按钮 · 确认键执行 · 菜单键打开完整设置 · ← / 返回键回到视频"
                    } else {
                        "触控：上下滑切视频 · 左右滑快进退 · 双击暂停 · 长按 2x  |  遥控：↑↓切视频 · ←→快退快进 · 菜单/长按OK选右侧按钮"
                    },
                    color = if (actionRailFocused) Palette.FocusGreen else Color(0x88FFFFFF),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 右侧快捷菜单（对齐 myDV 播放器菜单）
        if (menuOpen) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(340.dp)
                    .background(Color(0xF014161D))
                    .border(1.dp, Color(0x22FFFFFF))
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("播放菜单", color = Palette.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    SmallButton("关闭") { menuOpen = false }
                }

                Text("互动与作者", color = Palette.TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton(if (liked) "已点赞" else "点赞") { toggleLike() }
                    SmallButton(if (collected) "已收藏" else "收藏") { toggleCollect() }
                    if (currentVideo.author != null) {
                        SmallButton(if (followed) "已关注" else "关注") { toggleFollow() }
                    }
                }
                currentVideo.author?.let { author ->
                    SmallButton("查看作者主页：${author.nickname}") {
                        menuOpen = false
                        onClose()
                        onOpenAuthor(author)
                    }
                }

                Text("清晰度", color = Palette.TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DouyinVideoQuality.entries.forEach { q ->
                        val sel = q == DouyinSettings.quality
                        FocusableTile(
                            corner = 10.dp,
                            baseColor = if (sel) Palette.TextPrimary else Color(0x18FFFFFF),
                            focusedColor = if (sel) Palette.TextPrimary else Color(0x2EFFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { DouyinSettings.chooseQuality(q); notice = "清晰度：${q.label}" },
                        ) {
                            Text(
                                q.label,
                                color = if (sel) Palette.Ink else Palette.TextSecondary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                Text("倍速（0.5x – 3.0x）", color = Palette.TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DouyinSettings.SPEEDS.take(4).forEach { sp ->
                        SpeedChip(sp, DouyinSettings.playbackSpeed == sp) { DouyinSettings.chooseSpeed(sp) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DouyinSettings.SPEEDS.drop(4).forEach { sp ->
                        SpeedChip(sp, DouyinSettings.playbackSpeed == sp) { DouyinSettings.chooseSpeed(sp) }
                    }
                }

                Text("弹幕与播放选项", color = Palette.TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton(if (DouyinSettings.danmakuEnabled) "弹幕：开" else "弹幕：关") {
                        DouyinSettings.chooseDanmakuEnabled(!DouyinSettings.danmakuEnabled)
                    }
                    SmallButton(if (DouyinSettings.autoPlayNext) "连播：开" else "连播：单曲循环") {
                        DouyinSettings.chooseAutoPlayNext(!DouyinSettings.autoPlayNext)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("字号 ${(DouyinSettings.danmakuFontScale * 100).toInt()}%") {
                        val next = when {
                            DouyinSettings.danmakuFontScale < 0.9f -> 1.0f
                            DouyinSettings.danmakuFontScale < 1.15f -> 1.25f
                            DouyinSettings.danmakuFontScale < 1.35f -> 1.45f
                            else -> 0.8f
                        }
                        DouyinSettings.chooseDanmakuFontScale(next)
                    }
                    SmallButton(if (DouyinSettings.showClock) "时钟：开" else "时钟：关") {
                        DouyinSettings.chooseShowClock(!DouyinSettings.showClock)
                    }
                }
                SmallButton("手动切换网络通道（当前：${if (usingDirectRef.get()) "国内直连" else "代理通道"}）") {
                    val (altClient, altDirect) = PlaybackHttp.alternateClient(usingDirectRef.get())
                    activeClientRef.set(altClient)
                    usingDirectRef.set(altDirect)
                    channelFlipped = true
                    urlAttempt = 0
                    retryNonce++
                    menuOpen = false
                    notice = if (altDirect) "已切到国内直连通道" else "已切到代理通道"
                }
            }
        }
    }
}

/**
 * 计算遥控器方向键快进/快退的目标进度：
 * 在 600ms 连续按键窗口内基于上一次目标叠加，防止 ExoPlayer 异步 seek 尚未落盘时吞掉连按步进。
 */
internal fun computeDouyinKeySeekTarget(
    currentPosMs: Long,
    durationMs: Long,
    deltaMs: Long,
    lastTargetMs: Long,
    elapsedSinceLastMs: Long,
    coalesceWindowMs: Long = 600L,
): Long {
    val base = if (elapsedSinceLastMs in 0L until coalesceWindowMs) {
        lastTargetMs.coerceAtLeast(0L)
    } else {
        currentPosMs.coerceAtLeast(0L)
    }
    val raw = base + deltaMs
    return if (durationMs > 0L) raw.coerceIn(0L, durationMs) else raw.coerceAtLeast(0L)
}

@Composable
private fun TouchActionPill(
    title: String,
    sub: String,
    highlighted: Boolean = false,
    highlightColor: Color = Color(0xFF60A5FA),
    canFocus: Boolean = true,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier.focusProperties { this.canFocus = canFocus },
        corner = 14.dp,
        focusedScale = 1.06f,
        baseColor = if (highlighted) highlightColor.copy(alpha = 0.30f) else Color(0x8814161D),
        focusedColor = if (highlighted) highlightColor.copy(alpha = 0.45f) else Color(0xCC242836),
        borderColor = if (highlighted) highlightColor.copy(alpha = 0.7f) else Color(0x33FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .width(64.dp)
                .padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                title,
                color = if (highlighted) Color.White else Palette.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Text(
                sub,
                color = Color(0xCCFFFFFF),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SpeedChip(speed: Float, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 10.dp,
        baseColor = if (selected) Palette.TextPrimary else Color(0x18FFFFFF),
        focusedColor = if (selected) Palette.TextPrimary else Color(0x2EFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            "${speed}x",
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

/**
 * 60–120fps VSync 驱动原生 Canvas 弹幕叠层：
 * - 用 `withFrameNanos` + 单调时钟插值平滑推进播放位置，彻底告别 250ms 轮询的 4fps 跳帧卡顿；
 * - 预分配无重叠轨道并复用 `android.graphics.Paint` 直接绘制描边 + 白字，每帧零 Compose 重组与布局开销；
 * - 暂停/缓冲时自动平滑定格，拖动进度或倍速播放时实时同步。
 */
@Composable
private fun DouyinDanmakuOverlay(
    comments: List<DouyinDanmaku>,
    player: ExoPlayer,
    isPlaying: Boolean,
    isBuffering: Boolean,
    playbackSpeed: Float,
    fontScale: Float,
    alpha: Float,
    speedFactor: Float,
    areaRatio: Float,
) {
    val density = LocalDensity.current
    val textSizePx = with(density) { (16f * fontScale.coerceIn(0.7f, 1.8f)).sp.toPx() }
    val rowHeightPx = textSizePx * 1.48f
    val topPaddingPx = with(density) { 16.dp.toPx() }
    val travelMs = (9_000f / speedFactor.coerceIn(0.6f, 1.6f)).toLong().coerceAtLeast(3_000L)
    val clampedAlpha = (alpha.coerceIn(0.3f, 1f) * 255f).toInt()

    val fillPaint = remember(textSizePx, clampedAlpha) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(clampedAlpha, 255, 255, 255)
            textSize = textSizePx
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            style = Paint.Style.FILL
        }
    }
    val strokePaint = remember(textSizePx, clampedAlpha) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb((clampedAlpha * 0.72f).toInt(), 0, 0, 0)
            textSize = textSizePx
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            style = Paint.Style.STROKE
            strokeWidth = (textSizePx * 0.14f).coerceAtLeast(2.2f)
            strokeJoin = Paint.Join.ROUND
        }
    }

    // 预计算每条弹幕文本宽度，避免在每帧绘制里重复 measureText
    val measuredWidths = remember(comments, textSizePx) {
        FloatArray(comments.size) { i -> fillPaint.measureText(comments[i].text) }
    }

    // 使用 VSync 帧时钟 + 单调时钟平滑插值当前播放毫秒（无 Compose 状态树重组，仅重绘 Canvas）
    var smoothPosMs by remember(comments) { mutableLongStateOf(player.currentPosition.coerceAtLeast(0L)) }
    val latestPlaying by rememberUpdatedState(isPlaying)
    val latestBuffering by rememberUpdatedState(isBuffering)
    val latestSpeed by rememberUpdatedState(playbackSpeed)

    LaunchedEffect(player, comments) {
        var anchorPos = player.currentPosition.coerceAtLeast(0L)
        var anchorUptime = SystemClock.uptimeMillis()
        var lastSyncUptime = anchorUptime
        while (true) {
            withFrameNanos {
                val now = SystemClock.uptimeMillis()
                val moving = latestPlaying && !latestBuffering
                if (now - lastSyncUptime >= 250L) {
                    val realPos = player.currentPosition.coerceAtLeast(0L)
                    val est = if (moving) {
                        anchorPos + ((now - anchorUptime) * latestSpeed).toLong()
                    } else {
                        anchorPos
                    }
                    // 仅在偏差超过 90ms（如用户 seek 或卡顿恢复）或暂停时重锚，日常保持完全平滑推进
                    if (!moving || abs(realPos - est) > 90L) {
                        anchorPos = realPos
                        anchorUptime = now
                    }
                    lastSyncUptime = now
                }
                smoothPosMs = if (moving) {
                    anchorPos + ((now - anchorUptime) * latestSpeed).toLong()
                } else {
                    anchorPos
                }
            }
        }
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(areaRatio.coerceIn(0.25f, 0.95f)),
    ) {
        val width = size.width
        val height = size.height
        if (width <= 1f || height <= rowHeightPx) return@Canvas
        val rows = ((height - topPaddingPx) / rowHeightPx).toInt().coerceIn(3, 12)
        val curPos = smoothPosMs
        val native = drawContext.canvas.nativeCanvas
        val baselineOffset = -fillPaint.fontMetrics.ascent

        // 二分定位第一条可能可见的弹幕（comments 按 offsetMs 升序排列）
        val minOffset = curPos - travelMs
        var lo = 0
        var hi = comments.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (comments[mid].offsetMs < minOffset) lo = mid + 1 else hi = mid
        }

        var drawn = 0
        for (i in lo until comments.size) {
            val c = comments[i]
            if (c.offsetMs > curPos) break
            val elapsed = curPos - c.offsetMs
            if (elapsed > travelMs) continue
            val textW = measuredWidths[i]
            val progress = elapsed.toFloat() / travelMs.toFloat()
            // 从屏幕右侧完全进入，匀速滚过整个屏幕直到尾部完全移出左侧
            val x = width - (width + textW + 48f) * progress
            if (x + textW < -16f || x > width + 16f) continue
            val lane = i % rows
            val y = topPaddingPx + lane * rowHeightPx + baselineOffset
            native.drawText(c.text, x, y, strokePaint)
            native.drawText(c.text, x, y, fillPaint)
            if (++drawn >= 36) break
        }
    }
}

/**
 * 抖音直播间全屏播放器（专用防盗链流数据源 + 双通道容灾 + 触屏上下滑切直播间）。
 */
@OptIn(UnstableApi::class)
@Composable
fun DouyinLivePlayerOverlay(
    rooms: List<DouyinLiveRoom>,
    startIndex: Int,
    onClose: () -> Unit,
) {
    if (rooms.isEmpty()) {
        onClose()
        return
    }
    val context = LocalContext.current
    val density = LocalDensity.current
    val focusReq = remember { FocusRequester() }
    var index by remember(startIndex) { mutableIntStateOf(startIndex.coerceIn(0, rooms.lastIndex)) }
    val room = rooms.getOrNull(index) ?: rooms.first()
    var urlIdx by remember(room.roomId, DouyinSettings.quality) { mutableIntStateOf(0) }
    var channelFlipped by remember(room.roomId) { mutableStateOf(false) }
    var retryNonce by remember(room.roomId) { mutableIntStateOf(0) }
    var hudVisible by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val urls = remember(room.roomId, DouyinSettings.quality) {
        DouyinApi.selectLiveUrls(room, DouyinSettings.quality)
    }
    val activeUrl = urls.getOrNull(urlIdx)

    val initialPick = remember {
        runCatching { PlaybackHttp.pickClientFor("https://pull-hls-l1.douyincdn.com/") }
            .getOrElse { PlaybackHttp.compatClient to true }
    }
    val usingDirectRef = remember { AtomicReference(initialPick.second) }
    val activeClientRef = remember { AtomicReference<OkHttpClient>(initialPick.first) }

    val latestUrls by rememberUpdatedState(urls)
    val latestUrlIdx by rememberUpdatedState(urlIdx)
    val latestChannelFlipped by rememberUpdatedState(channelFlipped)

    DisposableEffect(Unit) {
        NavSignals.setOverlay("douyin_live", true)
        onDispose { NavSignals.setOverlay("douyin_live", false) }
    }
    BackHandler { onClose() }

    val player = remember(context) {
        val dsFactory = DouyinStreamDataSource.Factory(
            clientProvider = { activeClientRef.get() },
            cookieProvider = { DouyinApi.activeCookieHeader() },
        )
        val liveLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(4_000, 15_000, 500, 1_500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        ExoPlayer.Builder(context)
            .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setLoadControl(liveLoadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build().apply { playWhenReady = true }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = (state == Player.STATE_BUFFERING)
                if (state == Player.STATE_READY) errorMsg = null
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "直播起播异常 code=${error.errorCode}(${error.errorCodeName}) idx=${latestUrlIdx}/${latestUrls.size}")
                if (latestUrlIdx + 1 < latestUrls.size) {
                    urlIdx = latestUrlIdx + 1
                    return
                }
                if (!latestChannelFlipped) {
                    val (altClient, altDirect) = PlaybackHttp.alternateClient(usingDirectRef.get())
                    activeClientRef.set(altClient)
                    usingDirectRef.set(altDirect)
                    channelFlipped = true
                    urlIdx = 0
                    retryNonce++
                    return
                }
                isBuffering = false
                errorMsg = "直播流连接断开（${error.errorCodeName}），可上下滑切换直播间或点重试"
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // 直播间息屏/切信号源自动断流释放解码器，回到前台自动重连
    val liveLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(liveLifecycle, player) {
        var stoppedForStandby = false
        val appCtx = context.applicationContext

        fun suspendLive() {
            if (stoppedForStandby) return
            stoppedForStandby = true
            runCatching {
                player.playWhenReady = false
                player.stop()
            }
        }

        fun resumeLive() {
            if (!stoppedForStandby) return
            stoppedForStandby = false
            runCatching {
                if (player.mediaItemCount > 0) {
                    player.prepare()
                    player.playWhenReady = true
                }
            }
        }

        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            when (ev) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> suspendLive()
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> resumeLive()
                else -> Unit
            }
        }
        val screenRx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.content.Intent.ACTION_SCREEN_OFF -> suspendLive()
                    android.content.Intent.ACTION_SCREEN_ON -> {
                        if (liveLifecycle.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                            resumeLive()
                        }
                    }
                }
            }
        }
        liveLifecycle.lifecycle.addObserver(obs)
        val reg = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                appCtx,
                screenRx,
                android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply {
                    addAction(android.content.Intent.ACTION_SCREEN_ON)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            ) != null
        }.getOrDefault(false)
        onDispose {
            liveLifecycle.lifecycle.removeObserver(obs)
            if (reg) runCatching { appCtx.unregisterReceiver(screenRx) }
        }
    }

    LaunchedEffect(activeUrl, room.roomId, retryNonce) {
        errorMsg = null
        hudVisible = true
        isBuffering = true
        if (activeUrl.isNullOrBlank()) {
            isBuffering = false
            errorMsg = "该直播间暂无可用播放流"
            return@LaunchedEffect
        }
        if (!channelFlipped) {
            val (cli, dir) = runCatching { PlaybackHttp.pickClientFor(activeUrl) }
                .getOrElse { PlaybackHttp.compatClient to true }
            activeClientRef.set(cli)
            usingDirectRef.set(dir)
        }
        player.setMediaItem(MediaItem.fromUri(activeUrl))
        player.prepare()
        player.playWhenReady = true
    }

    LaunchedEffect(hudVisible) {
        if (hudVisible) {
            delay(4_500L)
            hudVisible = false
        }
    }

    LaunchedEffect(Unit) {
        delay(80)
        runCatching { focusReq.requestFocus() }
    }

    val swipeThresholdPx = with(density) { 72.dp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusReq)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionDown, Key.ChannelDown -> {
                        if (rooms.size > 1) index = (index + 1) % rooms.size
                        true
                    }
                    Key.DirectionUp, Key.ChannelUp -> {
                        if (rooms.size > 1) index = (index - 1 + rooms.size) % rooms.size
                        true
                    }
                    Key.DirectionCenter, Key.Enter -> {
                        hudVisible = !hudVisible
                        true
                    }
                    else -> false
                }
            },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.view_player, null) as PlayerView).apply {
                    useController = false
                    isClickable = false
                    isFocusable = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = player
                }
            },
            update = { view ->
                if (view.player !== player) view.player = player
            },
        )

        // 触屏：单击显隐栏、上下滑切直播间
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(rooms.size) {
                    detectTapGestures(onTap = { hudVisible = !hudVisible })
                }
                .pointerInput(rooms.size) {
                    var totalDy = 0f
                    detectDragGestures(
                        onDragStart = { totalDy = 0f },
                        onDragEnd = {
                            if (rooms.size > 1) {
                                if (totalDy <= -swipeThresholdPx) index = (index + 1) % rooms.size
                                else if (totalDy >= swipeThresholdPx) index = (index - 1 + rooms.size) % rooms.size
                            }
                            totalDy = 0f
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            totalDy += amount.y
                        },
                    )
                },
        )

        if (isBuffering && errorMsg == null) {
            Text(
                "正在连接直播间…",
                color = Color(0xE6FFFFFF),
                fontSize = 13.5.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xAA000000))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        errorMsg?.let { err ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xE0111318))
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(err, color = Color(0xFFFCA5A5), fontSize = 13.5.sp)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("重试") { channelFlipped = false; urlIdx = 0; retryNonce++ }
                    SmallButton("切通道") {
                        val (altClient, altDirect) = PlaybackHttp.alternateClient(usingDirectRef.get())
                        activeClientRef.set(altClient)
                        usingDirectRef.set(altDirect)
                        channelFlipped = true
                        urlIdx = 0
                        retryNonce++
                    }
                    SmallButton("退出") { onClose() }
                }
            }
        }

        if (hudVisible) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
                    .padding(horizontal = 24.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${room.owner?.nickname ?: "主播"} · ${room.title}",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "直播中  ·  ${room.viewerCountText.ifBlank { "在线观看" }}  ·  上下滑 / ↑↓ 切直播间 (${index + 1}/${rooms.size})",
                        color = Color(0xB3FFFFFF),
                        fontSize = 12.sp,
                    )
                }
                if (rooms.size > 1) {
                    SmallButton("上一间") { index = (index - 1 + rooms.size) % rooms.size }
                    Spacer(Modifier.width(6.dp))
                    SmallButton("下一间") { index = (index + 1) % rooms.size }
                    Spacer(Modifier.width(6.dp))
                }
                SmallButton("换流 (${urlIdx + 1}/${urls.size.coerceAtLeast(1)})") {
                    if (urls.isNotEmpty()) urlIdx = (urlIdx + 1) % urls.size
                }
                Spacer(Modifier.width(6.dp))
                SmallButton("退出") { onClose() }
            }
        }
    }
}
