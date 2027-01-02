package com.aiotvlauncher.feature.player

import android.net.Uri
import android.view.LayoutInflater
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.aiotvlauncher.R
import com.aiotvlauncher.data.drama.DramaAutoNext
import com.aiotvlauncher.data.parse.LocalProxy
import com.aiotvlauncher.data.parse.ParseRepository
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.providers.PlaybackReport
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

private const val CONTROLS_TIMEOUT_MS = 4_000L
/** 控制条自动隐藏的检查周期；单一 watchdog 用，避免把计时绑在一堆易抖动的 key 上。 */
private const val CONTROLS_HIDE_TICK_MS = 250L
/** 收起控制条后，「再按一次返回退出」的待命窗口。 */
private const val EXIT_ARM_WINDOW_MS = 2_000L
/**
 * 无缝连播时播放列表最多留几条。
 *
 * 每接一集往列表尾巴加一条、播过的不删（删当前项之前的条目有打断播放的风险）。
 * 留一个小上限：超过就不再新挂，退回「解析好再 setMediaItem」的老路，
 * 避免一部长剧挂上千条 MediaItem 占内存。
 */
private const val SEAMLESS_MAX_ITEMS = 32

/** 播放器上可能弹出的浮层，同一时刻只会有一个。 */
private sealed interface Overlay {
    data object Episodes : Overlay
    /** 直播左侧频道列表抽屉。 */
    data object LiveChannels : Overlay
    /** 同名剧的其它季。只有短剧连播才显示按钮。 */
    data object Seasons : Overlay
    /** 短剧清晰度。普通影视没有这个概念，按钮也不显示。 */
    data object Quality : Overlay
    data object Audio : Overlay
    data object Subtitle : Overlay
    /** 字幕外观：颜色/字号/位置/背景/透明度等，实时作用于 SubtitleView。 */
    data object SubtitleStyle : Overlay
    /** B 站 / A 站弹幕参数设置：开关/字号/透明度/速度/轨道/区域/彩色过滤，实时生效并持久化。 */
    data object Danmaku : Overlay
    data object MediaInfo : Overlay
}

/**
 * 全屏播放页。
 *
 * 遥控器映射：
 * - 未聚焦到按钮行：左右快退/快进 10 秒，OK 播放/暂停，上键选集，下键进入按钮行
 * - 聚焦到按钮行：左右切换按钮，OK 执行，上键回到画面
 * - 返回：有浮层先收浮层，否则退出播放
 *
 * 起播之前显示的是「全屏剧照 + 片名 + 正在准备播放」，和原版一致——
 * 黑屏配一行小字太生硬，观众会以为卡死了。
 */
/**
 * 把用户配置应用到 Media3 自带的 SubtitleView。
 * 这里刻意读取 SubtitleStylePrefs 的每一项状态：它们都是 mutableStateOf，
 * Compose 会因此追踪，设置面板一改，AndroidView 的 update 就会重跑，样式即时生效。
 * 用 runCatching 包裹：某些定制 ROM 上 SubtitleView 可能为空或样式参数被拒，
 * 不能让字幕设置把整个播放器带崩。
 */
@OptIn(UnstableApi::class)
private fun applySubtitleStyle(view: PlayerView) {
    // 读取状态建立重组依赖
    val color = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.textColor
    val size = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.fontSize
    val pos = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.position
    val bgColor = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.bgColor
    val bgAlpha = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.bgAlpha
    val edge = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.edge
    val font = com.aiotvlauncher.data.prefs.SubtitleStylePrefs.font
    runCatching {
        val sub = view.subtitleView ?: return@runCatching
        sub.setStyle(com.aiotvlauncher.data.prefs.SubtitleStylePrefs.captionStyle())
        sub.setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, size.sp)
        sub.setBottomPaddingFraction(pos.bottomFraction)
        sub.setApplyEmbeddedStyles(false)   // 完全用我们的样式，忽略字幕文件内嵌样式
        sub.setApplyEmbeddedFontSizes(false)
    }.onFailure { android.util.Log.w("SubtitleStyle", "应用字幕样式失败：${it.message}") }
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(request: PlaybackHub.Request, onClose: () -> Unit) {
    val context = LocalContext.current

    /**
     * 当前这一集的线路列表。
     *
     * 普通影视：就是 `request.lines`（一部片子十几条采集线路，播放中可能换线）。
     * 短剧：**每集各有自己的清晰度列表**，切集时整体替换。
     * 所以它必须是可变状态，不能直接读 request.lines。
     */
    var lines by remember { mutableStateOf(request.lines) }

    var lineIndex by remember {
        mutableIntStateOf(request.lineIndex.coerceIn(0, (request.lines.size - 1).coerceAtLeast(0)))
    }

    // ── 直播换台（request.live 非空时生效）──
    /** 当前频道在 request.live 里的下标。 */
    var liveIndex by remember {
        mutableIntStateOf(
            request.liveIndex.coerceIn(0, (request.live.size - 1).coerceAtLeast(0))
        )
    }
    /** 换台后标题/台标要跟着变；影视/短剧仍用 request 里的值。 */
    var displayTitle by remember { mutableStateOf(request.title) }
    var displayBackdrop by remember { mutableStateOf(request.backdrop) }
    var episodeIndex by remember {
        mutableIntStateOf(
            (if (request.queue != null) request.startEpisodeIndex else request.episodeIndex)
                .coerceIn(0, ((request.queue?.count ?: Int.MAX_VALUE) - 1).coerceAtLeast(0))
        )
    }

    var controlsVisible by remember { mutableStateOf(true) }
    /**
     * 控制条最近一次「被显示 / 被交互」的单调时间戳。
     *
     * 旧实现用 `interaction` 当 LaunchedEffect 的 key 来重启 4 秒计时，key 任一抖动
     * 都会取消重来；焦点抖动、连续按键时偶发表现为「控制条一直不隐藏」。
     * 现在计时只认这个时间戳，与组合状态的变化次数无关。
     */
    var lastControlsActionAt by remember {
        mutableLongStateOf(android.os.SystemClock.elapsedRealtime())
    }
    var overlay by remember { mutableStateOf<Overlay?>(null) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var bufferedPosition by remember { mutableLongStateOf(0L) }
    var buffering by remember { mutableStateOf(true) }
    var bufferingSinceMs by remember { mutableLongStateOf(0L) }
    var bufferingElapsedSec by remember { mutableIntStateOf(0) }
    var activePrefetchCount by remember { mutableIntStateOf(0) }
    var started by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var failTick by remember { mutableIntStateOf(0) }
    /** 最近一次 onPlayerError 的错误码：只在 IO/解析/解码类错误上触发兼容重试。 */
    var lastErrorCode by remember { mutableIntStateOf(0) }
    /** 最近一次 HTTP 状态码（如 403/404/444），用于快速判定 CDN 地域拦截并给出准确诊断。 */
    var lastHttpStatus by remember { mutableIntStateOf(0) }
    /** 每条线路只允许自动切换一次另一网络通道（直连真实 IP ↔ 代理），避免无限重试。 */
    var compatRetryDone by remember { mutableStateOf(false) }
    /** 当前正在使用的通道是否为国内直连真实 IP 通道。 */
    var usingDirectClient by remember { mutableStateOf(false) }
    /** 本集已失败过的线路下标，避免多线路容灾时在两条坏线之间来回乒乓。 */
    val triedLines = remember(episodeIndex, request.title) { mutableSetOf<Int>() }
    /** 本次真正交给播放器的地址（可能已过解析服务 / 本地代理），兼容重试要用同一条。 */
    var lastPlayUrl by remember { mutableStateOf("") }
    var retried by remember { mutableIntStateOf(0) }
    var tracksTick by remember { mutableIntStateOf(0) }
    var videoWidth by remember { mutableIntStateOf(0) }
    var videoHeight by remember { mutableIntStateOf(0) }
    var speedIndex by remember { mutableIntStateOf(0) }
    var resize by remember { mutableStateOf(ResizeMode.of(PlayerPrefs.resizeLabel)) }
    var clockText by remember { mutableStateOf("") }
    var netText by remember { mutableStateOf("") }
    var rowFocused by remember { mutableStateOf(false) }
    var buttonIndex by remember { mutableIntStateOf(0) }
    /**
     * 「打开浮层」那一次物理按键的确认键 KeyUp 需要被吞掉。
     *
     * KeyDown 在按钮行里执行 onClick 打开浮层后，[LaunchedEffect] 会把焦点抢到浮层的
     * 「关闭」按钮；而公共组件 FocusableTile 把 onClick 放在 KeyUp。同一次按键的 KeyUp
     * 于是被「关闭」接住 → onDismiss → 浮层一闪而过（长按不松没有 KeyUp 才留得住）。
     * 这里在根节点把它消费掉，浮层就能正常停住；之后的确认键仍可正常关闭浮层。
     */
    var swallowNextConfirmUp by remember { mutableStateOf(false) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    /** 进度条快进/拖动时的实时预览位置与抽取帧。 */
    var seekPreviewMs by remember { mutableStateOf<Long?>(null) }
    var seekPreviewBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var seekPreviewLoading by remember { mutableStateOf(false) }
    var seekPreviewAutoHideTick by remember { mutableIntStateOf(0) }
    /** 遥控器连续快进/快退防抖待提交位置（320ms 无继续按键再一次性 seek，连按时先滑预览帧不反复清缓冲）。 */
    var pendingRemoteSeekMs by remember { mutableStateOf<Long?>(null) }
    /** 触屏手势实时提示（双击快进/暂停、长按 2x 倍速、上下滑亮度/音量、左右滑进度）。 */
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var gestureHintTick by remember { mutableIntStateOf(0) }
    var touchScrubbing by remember { mutableStateOf(false) }
    var touchScrubDeltaSec by remember { mutableIntStateOf(0) }
    var longPressBoostActive by remember { mutableStateOf(false) }
    /** 弹幕开关与参数：播放器内即时调节并实时作用于 DanmakuOverlay，同时回写对应平台设置。 */
    var danmakuOn by remember(request) { mutableStateOf(request.danmakuEnabled) }
    var danmakuConfig by remember(request) { mutableStateOf(request.danmakuConfig) }
    /** 当前播放集的实时弹幕列表：静态请求来自 request.danmaku，短剧连播队列按集动态拉取并缓存。 */
    var activeDanmaku by remember(request) { mutableStateOf(request.danmaku) }
    /** 起播前解析服务的状态提示，挂在等待页上。 */
    var parseLabel by remember { mutableStateOf<String?>(null) }

    // ───────────── 连播状态 ─────────────
    /** 连播队列（短剧才有）。MemoQueue 让「预加载」与「真正切换」共用一次解密结果。 */
    val queue = remember(request.queue) { request.queue?.let { MemoQueue(it) } }

    /**
     * 正在切换到另一集。
     *
     * 它只用来**抑制等待页**：切集不该再显示一遍全屏剧照——
     * 那正是用户说的"黑屏"。本地文件起播只有 200ms 左右，
     * 保留上一帧画面 + 顶部一行集数提示，观感是连续的。
     */
    var switching by remember { mutableStateOf(false) }

    /** 切集时顶部那行提示（"第 3 集"），2 秒后自动消失。 */
    var switchHint by remember { mutableStateOf<String?>(null) }

    /** 预加载状态，决定底部是否显示"正在准备下一集"。 */
    var preloadState by remember { mutableStateOf<PreloadState>(PreloadState.Idle) }

    /** 自动连播连续失败次数：超过阈值就停下问用户，不无限重试。 */
    var autoFailStreak by remember { mutableIntStateOf(0) }

    /** 用户关掉连播后，播完这一集给个"下一集"的出口，而不是卡在最后一帧。 */
    var showNextPrompt by remember { mutableStateOf(false) }

    /**
     * 当前清晰度标签 + 可选档位。
     *
     * 只有短剧这类"每集各自解析"的源才有意义：它的线路就是清晰度。
     * 普通影视的 `lines` 是采集线路（量子/非凡…），不用这套，走「选集」浮层里的线路切换。
     */
    var qualityLabel by remember { mutableStateOf<String?>(null) }
    var qualityOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    /** 切清晰度中：避免连点。 */
    var qualityBusy by remember { mutableStateOf(false) }
    /** 换清晰度后要恢复到的播放位置（毫秒）。 */
    var pendingSeek by remember { mutableStateOf<Long?>(null) }
    var pendingPlay by remember { mutableStateOf(false) }

    // ─────────── 无缝接续（短剧连播） ───────────
    //
    // 旧做法：预加载只是把下一集的**直链解析好**塞进缓存，真正切集时仍然
    // `setMediaItem()` + `prepare()` —— 等于把整条播放管线推倒重来，
    // 必然有 0.3–2 秒的"空等"（用户看到的就是画面停住、左上角挂着"正在准备第 N 集"）。
    //
    // 现在多走一步：解析好的下一集**直接 addMediaItem 挂进 ExoPlayer 的播放列表**。
    // ExoPlayer 会在当前这一集播放的同时把下一条的索引/首片缓冲好，
    // 播完自动 transition（没有任何重新 prepare 的窗口）。
    /** 已经挂进播放列表的下一集序号；-1 表示没有。 */
    var seamlessIndex by remember { mutableIntStateOf(-1) }
    /** 无缝接续时下一集的线路，transition 后直接同步到 lines，不再重新解析。 */
    var seamlessLines by remember { mutableStateOf<List<CmsApi.Line>?>(null) }
    /** ExoPlayer 自己切集后要同步到的集号（由播放器回调写入）。 */
    var autoAdvanceTo by remember { mutableStateOf<Int?>(null) }
    /** 下一次 currentUrl 变化是"播放器已经切过去了"，不要再 setMediaItem。 */
    var skipNextLoad by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val appContext = LocalContext.current.applicationContext

    val rootFocus = remember { FocusRequester() }
    val overlayFocus = remember { FocusRequester() }

    // ─────────── 控制条显隐：全部状态变更收口到这四个函数 ───────────
    /** 任意交互：只刷新计时起点，不改变显隐。按钮点击、按键、进度拖动都走这里。 */
    fun noteControlsAction() {
        lastControlsActionAt = android.os.SystemClock.elapsedRealtime()
    }

    /** 显示控制条并从现在重新计时 4 秒。 */
    fun showControls() {
        controlsVisible = true
        noteControlsAction()
    }

    /**
     * 隐藏控制条，同时清掉按钮行焦点。
     *
     * 旧实现只写 `controlsVisible = false`；若用户此前聚焦过按钮行（rowFocused=true），
     * 这个残留会让重新显示后的自动隐藏条件 `!rowFocused` 恒不成立，
     * 表现就是「按返回收起一次以后，控制条再也不会自动隐藏」。
     */
    fun hideControls() {
        controlsVisible = false
        rowFocused = false
        buttonIndex = 0
        noteControlsAction()
    }

    /** 画面点击/触摸：可见则立即隐藏，已隐藏则显示。 */
    fun toggleControls() {
        if (controlsVisible) hideControls() else showControls()
    }

    val episodes = lines.getOrNull(lineIndex)?.episodes.orEmpty()
    val lineName = lines.getOrNull(lineIndex)?.name.orEmpty()

    /**
     * 当前要播的地址。
     *
     * 两种模式：
     * - 普通模式：`lines[lineIndex].episodes[episodeIndex]`（线路里的第 N 集）
     * - 连播模式：每条 line 只带 1 集（就是当前集），`episodeIndex` 是**队列里的集序号**。
     *   所以这里取 `episodes.first()`，而不是 `episodes[episodeIndex]`——
     *   否则第二集就会越界。
     */
    // DASH（B 站大会员高画质）：起播源是本地生成的 MPD 清单，音视频分离，
    // 由 DashMediaSource 解析；若 DASH 失败则切回 false，回落 lines 里的普通直链。
    var useDashMpd by remember(request) { mutableStateOf(!request.dashMpdPath.isNullOrBlank()) }
    val dashMpdUrl = if (useDashMpd) {
        request.dashMpdPath?.takeIf { it.isNotBlank() }?.let { "file://${it.replace('\\', '/')}" }
    } else null
    val currentUrl = dashMpdUrl ?: if (queue != null) {
        episodes.firstOrNull()?.url.orEmpty()
    } else {
        episodes.getOrNull(episodeIndex)?.url.orEmpty()
    }

    /** 集名：连播模式下问队列要（它知道"第 7 集"），否则读线路里的集名。 */
    val episodeName = if (queue != null) {
        runCatching { queue.titleOf(episodeIndex) }.getOrDefault("")
    } else {
        episodes.getOrNull(episodeIndex)?.name.orEmpty()
    }

    /** 有下一集吗？（连播模式下问队列，普通模式问当前线路） */
    val hasNext: Boolean = if (queue != null) episodeIndex + 1 < queue.count
    else episodeIndex + 1 < episodes.size

    val kind = if (dashMpdUrl != null) "DASH" else if (currentUrl.contains(".m3u8", ignoreCase = true)) "HLS" else "直链"

    /**
     * 把一个地址包成 MediaItem（外挂字幕一并挂上）。
     * 起播与"预加载下一集"共用同一份构造逻辑，避免两处的字幕/参数不一致。
     */
    fun mediaItemOf(playUrl: String): MediaItem = MediaItem.Builder()
        .setUri(playUrl)
        // 必须显式声明流类型。
        //
        // 扩展（以及 TVBox 的 spider）常把播放地址包成
        // `http://localhost:PORT/m3u8?url=<真实地址>&referer=...`：
        // 路径只有 `/m3u8`，**没有 `.m3u8` 后缀**。Media3 的 DefaultMediaSourceFactory
        // 是按 URI 路径猜类型的（不看 query），猜不出来就走 ProgressiveMediaSource，
        // 拿 m3u8 文本喂给各个 extractor —— 结果就是
        // `None of the available extractors could read the stream` 黑屏。
        // 这里按地址特征直接给出 MIME，播放器就不再靠后缀猜。
        .apply {
            val lower = playUrl.lowercase()
            when {
                lower.contains(".m3u8") || lower.contains("/m3u8?") ||
                    lower.contains("type=m3u8") || lower.contains("/hls") ->
                    setMimeType(MimeTypes.APPLICATION_M3U8)
                lower.contains(".mpd") || lower.contains("/mpd?") ->
                    setMimeType(MimeTypes.APPLICATION_MPD)
            }
        }
        .setSubtitleConfigurations(
            request.subtitles.mapIndexed { index, sub ->
                val path = sub.url.substringBefore('?')
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(
                        if (path.endsWith(".vtt", true)) MimeTypes.TEXT_VTT
                        else MimeTypes.APPLICATION_SUBRIP
                    )
                    .setLanguage(sub.lang)
                    .setLabel(sub.label)
                    .setSelectionFlags(if (index == 0) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            }
        )
        .build()

    /**
     * 能否把下一集提前挂进播放列表（真正无缝）。
     *
     * 只在「短剧连播 + 明文流 + 用户开着自动连播」时启用：
     * - 加密分集每一集的内容密钥不同，而 DRM 会话是建播放器时按这一集的 key 配的，
     *   提前挂进去会用错密钥（宁可走原来的切换路径，也不能放出一段花屏）；
     * - 网页播放页要先过解析服务，直链是运行时算出来的，同样不提前挂。
     */
    fun seamlessEligible(url: String): Boolean =
        queue != null &&
            request.drmKeyHex == null &&
            PlayerPrefs.autoNext &&
            url.isNotBlank() &&
            !url.contains(".m3u8.html", true) &&
            !ParseRepository.looksLikeWebPage(url)

    /**
     * 当前播放用的 OkHttpClient。
     *
     * 首次播放用 PlaybackHttp.client（保持 OPPO / 电视的原样路径）；只有播放失败后
     * 才会切成 PlaybackHttp.compatClient（直连 + 净化 DNS）。放进 AtomicReference 是为了
     * 让 DataSource.Factory 每次 createDataSource() 都读到当下这一个 client，
     * 切通道时无需重建 player。
     */
    val playbackClientRef = remember {
        AtomicReference(com.aiotvlauncher.data.net.PlaybackHttp.client)
    }

    /**
     * 播放头：按优先级读取：
     * 1) 连播队列实时头（每集取流更新签名 Cookie / Referer）；
     * 2) 当前线路独立头（Aniyomi/CloudStream 多视频床每条线路各自的 Referer/UA/Origin）；
     * 3) 会话级默认头 liveHeaders / request.headers。
     *
     * 用 AtomicReference 同步给 ExoPlayer 后台 IO 线程上的 createDataSource()，
     * 换线路/换集时保证线程安全且立刻切到新线路对应的 Referer，避免串台触发 403。
     */
    var liveHeaders by remember(request) { mutableStateOf(request.headers) }
    val activeHeadersRef = remember { AtomicReference(request.headers) }
    val currentHeaders: () -> Map<String, String> = {
        request.queue?.headers.orEmpty()
            .ifEmpty { lines.getOrNull(lineIndex)?.headers.orEmpty() }
            .ifEmpty { liveHeaders }
    }
    activeHeadersRef.set(currentHeaders())

    val isLiveStream = request.live.isNotEmpty()
    val lowEndDevice = remember(appContext) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(appContext) }
    val transferMeter = remember { PlayerTransferMeter() }
    val activePlayUrlRef = remember { AtomicReference("") }
    val thumbExtractorRef = remember { AtomicReference<SeekThumbnailExtractor?>(null) }
    var liveZapping by remember { mutableStateOf(false) }
    val livePrewarmer = remember(isLiveStream, lowEndDevice) {
        if (isLiveStream && request.live.size > 1) {
            LiveChannelPrewarmer(
                maxCacheBytes = if (lowEndDevice) 3L * 1024 * 1024 else 6L * 1024 * 1024,
            )
        } else null
    }
    val cacheSessionGen = remember { UnlimitedDiskCache.beginSession() }
    val bufferPolicy = PlayerPrefs.bufferPolicy
    val hlsPrefetcher = remember(isLiveStream, lowEndDevice, bufferPolicy) {
        if (isLiveStream) {
            null
        } else {
            val (concurrency, cacheBudget) = HlsSegmentPrefetcher.resolvePrefetchConfig(bufferPolicy, lowEndDevice)
            HlsSegmentPrefetcher(
                clientProvider = { playbackClientRef.get() },
                headersProvider = { request.queue?.headers.orEmpty().ifEmpty { activeHeadersRef.get() } },
                transferMeter = transferMeter,
                maxCacheBytes = cacheBudget,
                prefetchAhead = concurrency,
                enabledProvider = { PlayerPrefs.hlsPrefetch },
                onPlaylistCallback = { resolvedUrl, m3u8Text ->
                    val key = activePlayUrlRef.get()
                    if (key.isNotBlank()) {
                        thumbExtractorRef.get()?.ingestHlsPlaylist(key, resolvedUrl, m3u8Text)
                    }
                },
                onSegmentCachedCallback = { segUrl, bytes ->
                    thumbExtractorRef.get()?.prewarmFromCachedSegment(
                        segUrl = segUrl,
                        rawBytes = bytes,
                        headers = request.queue?.headers.orEmpty().ifEmpty { activeHeadersRef.get() },
                    )
                },
            )
        }
    }

    val player = remember {
        // 可切换的 DataSource.Factory：每次新建 DataSource 都拿当下的 client 与最新的 headers。
        // 换集/换线路时签名 Cookie / Referer 自动刷新；兼容重试切 client 也无需重建 player。
        val http = object : DataSource.Factory {
            override fun createDataSource(): DataSource {
                val factory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(
                    playbackClientRef.get()
                )
                val hdrs = request.queue?.headers.orEmpty().ifEmpty { activeHeadersRef.get() }
                val uaEntry = hdrs.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                val ua = uaEntry?.value?.takeIf { it.isNotBlank() }
                    ?: eu.kanade.tachiyomi.network.NetworkHelper.DEFAULT_USER_AGENT
                factory.setUserAgent(ua)
                val props = LinkedHashMap<String, String>(hdrs.size)
                for ((k, v) in hdrs) {
                    if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                        props[k] = v
                    }
                }
                if (props.isNotEmpty()) {
                    factory.setDefaultRequestProperties(props)
                }
                return PrefetchingDataSource(
                    upstream = factory.createDataSource(),
                    prefetcher = hlsPrefetcher,
                    transferMeter = transferMeter,
                    livePrewarmer = livePrewarmer,
                )
            }
        }

        // 加密分集（cenc-aes-ctr）：源方已给出内容密钥，这里交给 ExoPlayer 的
        // ClearKey DRM 会话去解码。密钥解析失败就退回普通播放，由播放器报错，
        // 不在这里静默吞掉——用户需要知道为什么黑屏。
        // 用 DefaultDataSource 兜住 file:// 与 content://：
        // 短剧解密后是本地文件，只挂 HttpDataSource 会直接报 MalformedURLException。
        val baseHttp = if (!isLiveStream) {
            UnlimitedDiskCache.wrapDynamicDataSourceFactory(appContext, http) {
                PlayerPrefs.bufferPolicy.isUnlimited
            }
        } else {
            http
        }
        val dataSource = androidx.media3.datasource.DefaultDataSource.Factory(context, baseHttp)

        val keyBytes = request.drmKeyHex?.let { parseHexKey(it) }
        val drmManager = keyBytes?.let { bytes ->
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(
                    C.CLEARKEY_UUID,
                    androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER,
                )
                .setMultiSession(false)
                .build(LocalMediaDrmCallback(bytes))
        }
        val sourceFactory = DefaultMediaSourceFactory(dataSource)
            .setLoadErrorHandlingPolicy(ResilientLoadErrorHandlingPolicy())
            .let { f ->
                if (drmManager == null) f
                else f.setDrmSessionManagerProvider { drmManager }
            }

        // 缓冲策略：
        // - 点播默认开启时间优先（prioritizeTimeOverSizeThresholds=true）+ 15s 回退缓冲（低配机 8s），
        //   避免高码率 1080P/4K 电影提前撞字节阈值停下预读，同时快退 10 秒可秒开不重下；
        // - 直播保持精简缓冲确保换台秒开；低配 2GB 盒子收紧上限防 OOM。
        val policy = PlayerPrefs.bufferPolicy
        val minBuf = if (isLiveStream) 3_000 else policy.minBufferMs
        val maxBuf = if (isLiveStream) 12_000
        else com.aiotvlauncher.data.prefs.DevicePerf.playerMaxBufferMs(appContext, policy.maxBufferMs)
        val playBuf = if (isLiveStream) 350 else policy.bufferForPlaybackMs
        val rebuf = if (isLiveStream) 900 else policy.bufferForPlaybackAfterRebufferMs
        val targetBytes = com.aiotvlauncher.data.prefs.DevicePerf.playerTargetBufferBytes(appContext)
        val backBufMs = if (isLiveStream) 0 else com.aiotvlauncher.data.prefs.DevicePerf.playerBackBufferMs(appContext)

        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuf, maxBuf, playBuf, rebuf)
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(backBufMs, true)
            .build()

        ExoPlayer.Builder(context)
            // 解码器初始化失败时回退到其它解码器/软解：某些华为/鸿蒙 MediaCodec 上
            // 创建 HEVC 解码器会直接 DECODER_INIT_FAILED，对 OPPO / 电视无副作用。
            //
            // 同时把 PlayerAudioTap 的透传处理器挂到音频链上：语音字幕直接从解码后的
            // PCM 取音频（不录音、不需要麦克风权限）。没有订阅者时等同于零开销。
            .setRenderersFactory(
                com.aiotvlauncher.data.asr.PlayerAudioTap.TapRenderersFactory(context)
                    .setEnableDecoderFallback(true),
            )
            .setMediaSourceFactory(sourceFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    buffering = state == Player.STATE_BUFFERING && playWhenReady
                    if (state == Player.STATE_READY) {
                        started = true
                        liveZapping = false
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    isPlaying = playWhenReady
                    buffering = playbackState == Player.STATE_BUFFERING && playWhenReady
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    tracksTick++
                }

                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                }

                /**
                 * 无缝接续落地：ExoPlayer 播完当前这条、自己走到播放列表里的下一条时回调。
                 *
                 * 这时**不该**再 setMediaItem（那会把刚缓冲好的下一条又推倒重来），
                 * 只需要把集号、集名、线路这些 UI 状态对齐，然后继续给下下集排队。
                 */
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                    val target = seamlessIndex
                    if (target < 0) return
                    com.aiotvlauncher.data.diag.LogFacade.i(
                        "PlayerAutoNext",
                        "播放列表自动接续到第 ${target + 1} 集（无需重新 prepare）",
                    )
                    autoAdvanceTo = target
                }

                override fun onPlayerError(error: PlaybackException) {
                    val httpCode = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                        ?.responseCode ?: 0
                    lastHttpStatus = httpCode
                    lastError = if (httpCode > 0) {
                        "${error.errorCodeName}（${error.errorCode} · HTTP $httpCode）"
                    } else {
                        "${error.errorCodeName}（${error.errorCode}）"
                    }
                    lastErrorCode = error.errorCode
                    failTick++
                    buffering = false
                }
            })
        }
    }

    /** 最近一次有效播放位置快照 [posMs, durMs]：防止退出释放 player 后 finally 读到 0/-9223372036854775807 把进度抹零。 */
    val latestProgress = remember { longArrayOf(0L, 0L) }

    val thumbExtractor = remember(hlsPrefetcher, lowEndDevice) {
        SeekThumbnailExtractor(
            context = appContext,
            clientProvider = { playbackClientRef.get() },
            cachedSegmentProvider = { url -> hlsPrefetcher?.getCachedBytes(url) },
            enablePrewarm = !lowEndDevice,
        ).also { thumbExtractorRef.set(it) }
    }

    DisposableEffect(hlsPrefetcher) {
        onDispose { hlsPrefetcher?.release() }
    }

    DisposableEffect(thumbExtractor) {
        onDispose { thumbExtractor.release() }
    }

    DisposableEffect(Unit) {
        onDispose {
            // 退出播放器必须停掉语音识别：LiveCaptionHub 是全局单例，
            // 不停会一直在后台吃音频/CPU（而且字幕会残留到下一个视频）。
            com.aiotvlauncher.data.asr.LiveCaptionHub.stop()
            livePrewarmer?.release()
            // 恢复窗口亮度为系统自动，避免触屏调亮后整个桌面被锁死在播放器亮度
            runCatching {
                var c: android.content.Context? = context
                while (c is android.content.ContextWrapper && c !is android.app.Activity) {
                    c = c.baseContext
                }
                val win = (c as? android.app.Activity)?.window
                if (win != null) {
                    val lp = win.attributes
                    if (lp.screenBrightness >= 0f) {
                        lp.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        win.attributes = lp
                    }
                }
            }
            val pos = runCatching { player.currentPosition }.getOrDefault(0L)
            val dur = runCatching { player.duration }.getOrDefault(0L)
            if (dur > 0L && pos > 0L) {
                latestProgress[0] = pos
                latestProgress[1] = dur
            }
            player.release()
        }
    }

    // 息屏 / 切换 HDMI 信号源 / 退后台保护：
    // 小米电视通常只有一路 4K 硬件解码器，若退后台或灭屏期间继续持有 MediaCodec，
    // 长时间待机唤醒或切回信号源极易引发解码器/Surface 死锁卡死。
    // ON_PAUSE 先暂停，ON_STOP / ACTION_SCREEN_OFF 彻底 stop() 交还硬件解码器，回来自动 prepare() 续播。
    val playerLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(playerLifecycleOwner, player) {
        var stoppedByBackground = false
        var resumeAfterBackground = false
        var savedPosMs = 0L

        fun suspendDecoder(reason: String) {
            if (stoppedByBackground) return
            resumeAfterBackground = player.playWhenReady
            savedPosMs = if (request.live.isEmpty()) player.currentPosition.coerceAtLeast(0L) else 0L
            stoppedByBackground = true
            runCatching {
                hlsPrefetcher?.reset()
                player.playWhenReady = false
                player.stop()
            }
            com.aiotvlauncher.data.diag.LogFacade.i("PlayerLifecycle", "$reason：已停止解码器交还硬件资源（pos=${savedPosMs}ms）")
        }

        fun restoreDecoder() {
            if (!stoppedByBackground) return
            stoppedByBackground = false
            runCatching {
                if (player.mediaItemCount > 0) {
                    if (request.live.isEmpty() && savedPosMs > 0L) {
                        player.seekTo(savedPosMs)
                    }
                    player.prepare()
                    player.playWhenReady = resumeAfterBackground
                }
            }
            com.aiotvlauncher.data.diag.LogFacade.i("PlayerLifecycle", "回到前台：已重建解码器恢复播放（resume=$resumeAfterBackground）")
        }

        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                    if (!stoppedByBackground) runCatching { player.pause() }
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> suspendDecoder("退后台/切信号源(ON_STOP)")
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> restoreDecoder()
                else -> Unit
            }
        }
        val screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.content.Intent.ACTION_SCREEN_OFF -> suspendDecoder("电视息屏(SCREEN_OFF)")
                    android.content.Intent.ACTION_SCREEN_ON -> {
                        if (playerLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                            restoreDecoder()
                        }
                    }
                }
            }
        }
        playerLifecycleOwner.lifecycle.addObserver(observer)
        val screenReg = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                appContext,
                screenReceiver,
                android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply {
                    addAction(android.content.Intent.ACTION_SCREEN_ON)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            ) != null
        }.getOrDefault(false)
        onDispose {
            playerLifecycleOwner.lifecycle.removeObserver(observer)
            if (screenReg) runCatching { appContext.unregisterReceiver(screenReceiver) }
        }
    }

    // 设置里开了「进入播放器自动开始」就直接开语音字幕（失败静默，不打扰起播）。
    LaunchedEffect(Unit) {
        val tr = com.aiotvlauncher.data.translate.TranslationPrefs
        if (tr.enabled && tr.autoStart && !com.aiotvlauncher.data.asr.LiveCaptionHub.running) {
            com.aiotvlauncher.data.asr.LiveCaptionHub.start(context)
        }
    }

    /**
     * 起播 / 换线路 / 切集都走这里。
     *
     * key 用 `currentUrl` 而不是 `(lineIndex, episodeIndex)`：
     * 切集时 lines 整体换了一份，URL 才是唯一可靠的"我要播哪一集"标识。
     */
    LaunchedEffect(currentUrl) {
        // 无缝接续：播放器自己已经切到下一条了，这里只同步状态，绝不能再来一次 setMediaItem
        if (skipNextLoad) {
            skipNextLoad = false
            return@LaunchedEffect
        }
        // 手工切集/换清晰度：旧的无缝队列作废
        seamlessIndex = -1
        seamlessLines = null
        if (currentUrl.isBlank()) {
            errorText = "没有可播放的地址"
            return@LaunchedEffect
        }
        errorText = null
        lastError = null
        // 每一集都重新给一次自愈机会；注意**不**把 client 切回默认，
        // 同一会话继续用已验证能播的那条通道。
        compatRetryDone = false
        buffering = true
        bufferingSinceMs = 0L
        bufferingElapsedSec = 0
        bufferedPosition = 0L
        hlsPrefetcher?.reset()
        // 切集或直播换台不重置 started：配合 PlayerView.keep_content_on_player_reset 保留上一帧画面，
        // 避免每次换台闪全屏黑底「正在准备播放…」，首次进入播放器才需要展示等待页。
        if (!switching && !liveZapping) started = false

        // 解析服务：网页播放页 / spider parse=1 的地址先过 parses[]，拿到直链再起播。
        // 启发式兜底覆盖采集站的网页线路；明确标记的走 request.parseTargets。
        //
        // 短剧（queue != null）**不做**启发式解析：短剧源 resolve() 出来的已经是直链，
        // 但红果的直链没有 .mp4 后缀（形如 `/video/tos/cn/...?a=8662&ch=...`），
        // looksLikeWebPage 会把它误判成网页，于是先跑一遍解析服务——解析服务返回
        // 「拦截页/CAPTCHA」后要等很久才放弃，用户看到的就是永远停在「正在解析线路…」。
        // 本地 MPD 是 DASH 清单，绝不能送进网页解析服务（会 waste 一次解析并可能覆盖成空）
        val needParse = dashMpdUrl == null && (currentUrl in request.parseTargets ||
            (queue == null && ParseRepository.available() && ParseRepository.looksLikeWebPage(currentUrl)))
        var playUrl = currentUrl
        parseLabel = null
        if (needParse) {
            parseLabel = "正在解析线路…"
            val resolved = runCatching {
                ParseRepository.resolve(currentUrl, lineName)
            }.getOrNull()
            if (resolved != null) {
                playUrl = if (resolved.headers.isNotEmpty()) {
                    // 解析服务附带的请求头用本地代理承载，不用改 DataSource
                    LocalProxy.wrap(resolved.url, resolved.headers)
                } else resolved.url
                parseLabel = "解析服务 · ${resolved.from}"
            } else {
                parseLabel = null
            }
        }

        // 按播放分流规则为当前 URL 选择初始网络通道（国内直连真实 IP 或代理通道），
        // 每条新线路均拥有一次双向通道容灾机会。
        val hdrsNow = currentHeaders()
        activeHeadersRef.set(hdrsNow)
        val (pickedClient, isDirect) = com.aiotvlauncher.data.net.PlaybackHttp.pickClientFor(playUrl)
        playbackClientRef.set(pickedClient)
        usingDirectClient = isDirect
        compatRetryDone = false
        com.aiotvlauncher.data.diag.LogFacade.i(
            "PlayDiag",
            "起播[${lineIndex + 1}/${lines.size}] direct=$isDirect hdrs=${hdrsNow.keys} url=${playUrl.take(120)}",
        )

        // 外挂字幕挂到 MediaItem 上，播放器的「字幕」浮层会把它列成一条 TEXT 轨道
        // 记下真正使用的地址：兼容重试必须复用这一条，不能退回未解析的 currentUrl。
        lastPlayUrl = playUrl
        activePlayUrlRef.set(playUrl)
        runCatching {
            val mediaItem = mediaItemOf(playUrl)
            player.setMediaItem(mediaItem)
            player.prepare()
            player.playWhenReady = true
        }.onFailure { err ->
            com.aiotvlauncher.data.diag.LogFacade.w("PlayDiag", "播放器初始化媒体失败：${err.message}", err)
            lastError = "起播异常：${err.message ?: err.javaClass.simpleName}"
            lastErrorCode = PlaybackException.ERROR_CODE_UNSPECIFIED
            buffering = false
            failTick++
        }
    }

    LaunchedEffect(resize) {
        playerView?.resizeMode = resize.mode
    }

    LaunchedEffect(Unit) {
        while (true) {
            val pos = player.currentPosition.coerceAtLeast(0L)
            val dur = player.duration.coerceAtLeast(0L)
            position = pos
            duration = dur
            bufferedPosition = player.bufferedPosition.coerceAtLeast(pos)
            activePrefetchCount = hlsPrefetcher?.activeWindowSize() ?: 0
            if (dur > 0L && pos > 0L) {
                latestProgress[0] = pos
                latestProgress[1] = dur
            }
            ended = player.playbackState == Player.STATE_ENDED
            // 按钮态必须跟 playWhenReady（用户播放意图）绑定，而不是 player.isPlaying：
            // ExoPlayer 在 STATE_BUFFERING 期间 isPlaying 恒为 false，以前轮询会把暂停按钮
            // 立刻翻回「播放」，用户点播放反而不断重发 play()，看着像闪一下暂停又变回播放。
            isPlaying = player.playWhenReady
            // 监听器的 BUFFERING 事件偶尔漏掉 READY（HLS 拖动后尤其明显），
            // 这里每 0.5 秒用当前状态兜一次，免得"缓冲中"永久挂在画面上
            val isBufferingNow = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
            buffering = isBufferingNow
            if (started && isBufferingNow && errorText == null) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (bufferingSinceMs == 0L) bufferingSinceMs = now
                bufferingElapsedSec = ((now - bufferingSinceMs) / 1000L).toInt()
            } else {
                bufferingSinceMs = 0L
                bufferingElapsedSec = 0
            }
            delay(500)
        }
    }

    // 起播后延迟 3 秒再静默预热预览帧索引（仅解析轻量 HLS m3u8 文本），
    // 确保首段起播缓冲独占全部带宽，绝不和播放器抢连接。
    LaunchedEffect(started, lastPlayUrl) {
        if (!started || request.live.isNotEmpty() || lastPlayUrl.isBlank()) return@LaunchedEffect
        delay(3_000)
        thumbExtractor.prepare(lastPlayUrl, currentHeaders())
    }

    // 预览帧抽取：遥控器快进或拖动进度条时防抖 120ms 取最近关键帧（直播不抽帧）。
    // 已有预览图时保留上一帧直至新帧到达，避免连按方向键反复闪回「正在加载预览帧…」。
    LaunchedEffect(seekPreviewMs, lastPlayUrl) {
        val target = seekPreviewMs
        if (target == null || duration <= 0L || request.live.isNotEmpty() || lastPlayUrl.isBlank()) {
            if (target == null) seekPreviewBitmap = null
            seekPreviewLoading = false
            return@LaunchedEffect
        }
        if (seekPreviewBitmap == null) seekPreviewLoading = true
        try {
            delay(120)
            val bmp = thumbExtractor.frameAt(lastPlayUrl, currentHeaders(), target)
            if (seekPreviewMs == target) {
                if (bmp != null) seekPreviewBitmap = bmp
                seekPreviewLoading = false
            }
        } finally {
            if (seekPreviewMs == target) seekPreviewLoading = false
        }
    }

    // 遥控器连续快进/快退防抖提交：320ms 内连续按键只滑移预览帧，停手后一次性 seek 避免反复清缓冲
    LaunchedEffect(pendingRemoteSeekMs) {
        val target = pendingRemoteSeekMs ?: return@LaunchedEffect
        delay(320)
        if (pendingRemoteSeekMs == target) {
            player.seekTo(target)
            pendingRemoteSeekMs = null
        }
    }

    // 触屏手势提示自动淡出（长按 2x 倍速或持续拖动期间保持常亮）
    LaunchedEffect(gestureHintTick, longPressBoostActive, touchScrubbing) {
        if (gestureHint == null || longPressBoostActive || touchScrubbing) return@LaunchedEffect
        delay(1_200)
        if (!longPressBoostActive && !touchScrubbing) gestureHint = null
    }

    // 遥控器快进或点击进度条触发的预览卡片自动收起：
    // 正在抽帧时最多等到出图后再展示 2.4 秒，绝不还没出图就被提前收起。
    LaunchedEffect(seekPreviewAutoHideTick, seekPreviewLoading, touchScrubbing) {
        if (seekPreviewAutoHideTick == 0 || touchScrubbing) return@LaunchedEffect
        delay(if (seekPreviewLoading) 5_500 else 2_600)
        if (!touchScrubbing) {
            seekPreviewMs = null
            seekPreviewBitmap = null
            seekPreviewLoading = false
        }
    }

    // 断点续播：进播放器时如果上次看到一半，直接 seek 回去。
    // 只跳一次（started 之后不再跳），否则用户手动拖动进度会被反复拉回原处。
    var resumed by remember(request.libraryId) { mutableStateOf(false) }
    LaunchedEffect(request.libraryId, started) {
        if (resumed || !started) return@LaunchedEffect
        resumed = true
        val from = request.resumeFromMs
        if (from > 5_000) {
            // 距离结束不到 5% 的进度不再续播，直接从头 —— 否则一进去就"看完"了
            val dur = player.duration
            if (dur <= 0 || from < dur * 95 / 100) player.seekTo(from)
        }
    }

    // 本地进度记忆：每 5 秒落一次库，退出时补最后一次。
    // 与上面的飞牛上报是两条独立通道——这条不依赖任何外部服务，离线也能续播。
    LaunchedEffect(request.libraryId) {
        val id = request.libraryId ?: return@LaunchedEffect
        try {
            while (true) {
                delay(5_000)
                val pos = player.currentPosition
                val dur = player.duration
                if (dur > 0L && pos > 0L) {
                    latestProgress[0] = pos
                    latestProgress[1] = dur
                    saveLocalProgress(pos, dur, request, id, lines, lineIndex, episodeIndex, episodeName)
                }
            }
        } finally {
            withContext(NonCancellable) {
                saveLocalProgress(
                    latestProgress[0], latestProgress[1],
                    request, id, lines, lineIndex, episodeIndex, episodeName,
                )
            }
        }
    }

    // 播放记录上报：飞牛 /play/record。播放中每 30 秒一次，退出播放器时补最后一次。
    // 上报失败不影响播放（runCatching 吞掉），也不阻塞 UI。
    LaunchedEffect(request.report) {
        val report = request.report ?: return@LaunchedEffect
        try {
            while (true) {
                delay(30_000)
                val pos = player.currentPosition
                val dur = player.duration
                if (dur > 0L && pos > 0L) {
                    latestProgress[0] = pos
                    latestProgress[1] = dur
                    reportProgress(pos, dur, report)
                }
            }
        } finally {
            withContext(NonCancellable) {
                reportProgress(latestProgress[0], latestProgress[1], report)
            }
        }
    }

    // 起播失败自动换线路。采集站里"网页播放页"和真直链混着放，
    // 点到网页页会直接报 PARSING_CONTAINER_UNSUPPORTED，自动兜一条最省事。
    LaunchedEffect(failTick) {
        if (failTick == 0) return@LaunchedEffect
        // ── 双向网络通道容灾：报 2001/2004 等 IO/解析错误时，先切另一通道（直连真实 IP ↔ 代理）原地重试一次 ──
        // 例外：境外视频床（如 maxstream/streamwish）在代理通道上已返回 403，切去直连真实 IP 只会破坏 fake-IP/出口一致性，直接换下一条线路更快。
        val targetUrl = lastPlayUrl.ifBlank { currentUrl }
        val skipOverseasDirectFallback = !usingDirectClient &&
            lastHttpStatus == 403 &&
            com.aiotvlauncher.data.net.PlaybackHttp.classifyStream(targetUrl) ==
            com.aiotvlauncher.data.net.PlaybackHttp.StreamRegion.OVERSEAS
        if (!compatRetryDone && !skipOverseasDirectFallback && lastErrorCode in 2000..4999) {
            compatRetryDone = true
            val (altClient, altDirect) = com.aiotvlauncher.data.net.PlaybackHttp.alternateClient(usingDirectClient)
            usingDirectClient = altDirect
            com.aiotvlauncher.data.diag.LogFacade.i(
                "PlayCompat",
                "播放失败(code=$lastErrorCode)，自动切换${if (altDirect) "国内直连真实IP" else "代理/默认"}通道重试",
            )
            playbackClientRef.set(altClient)
            hlsPrefetcher?.reset()
            lastError = null
            buffering = true
            player.setMediaItem(mediaItemOf(targetUrl))
            player.prepare()
            player.playWhenReady = true
            return@LaunchedEffect
        }
        // B 站 DASH 高画质失败时，优先退回预置普通直链；若未预置则按需解析普通 MP4 直链兜底
        if (useDashMpd) {
            if (lines.any { l -> l.episodes.any { it.url.isNotBlank() } }) {
                com.aiotvlauncher.data.diag.LogFacade.w("PlayCompat", "DASH 播放失败，回退普通直链")
                useDashMpd = false
                lastError = null
                return@LaunchedEffect
            }
            val resolver = request.dashFallbackResolver
            if (resolver != null) {
                val fb = runCatching {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { resolver() }
                }.getOrNull()
                if (fb != null && fb.first.isNotBlank()) {
                    com.aiotvlauncher.data.diag.LogFacade.w("PlayCompat", "DASH 播放失败，动态解析普通 MP4 直链兜底")
                    val epTitle = lines.firstOrNull()?.episodes?.firstOrNull()?.name ?: displayTitle
                    liveHeaders = fb.second
                    activeHeadersRef.set(fb.second)
                    lines = listOf(CmsApi.Line("B 站（兼容直链）", listOf(CmsApi.Episode(epTitle, fb.first)), headers = fb.second))
                    lineIndex = 0
                    episodeIndex = 0
                    useDashMpd = false
                    lastError = null
                    return@LaunchedEffect
                }
            }
        }
        triedLines.add(lineIndex)
        val maxRetries = if (queue != null && lastHttpStatus in setOf(404, 444)) 2 else 6
        if (retried < maxRetries && lines.size > 1) {
            val next = lines.indices
                .filter { it !in triedLines && lines[it].episodes.any { ep -> ep.url.isNotBlank() } }
                .firstOrNull()
            if (next != null) {
                retried++
                lineIndex = next
                // 普通模式：换线路后从该线路第一集重新起播。
                // 连播模式：每集只有一条 line、一集内容，换"线路"意义是换清晰度，
                // 不能把 episodeIndex 归零，否则会跳回第一集。
                if (queue == null) episodeIndex = 0
                return@LaunchedEffect
            }
        }
        errorText = lastError ?: "播放失败"
    }

    // 换线路成功起播后，把重试计数与失败记录清掉，下一集还能继续兜底
    LaunchedEffect(started) {
        if (started) {
            retried = 0
            triedLines.clear()
        }
    }

    // ═════════════════════ 连播引擎 ═════════════════════

    /**
     * 切到第 [target] 集。
     *
     * 流程刻意分成两步：
     * 1. 先 `queue.load(target)` —— 大概率命中预加载缓存，0 耗时；
     * 2. 再替换 `lines`，让上面的 `LaunchedEffect(currentUrl)` 去真正起播。
     *
     * 全程不重置 `started`，所以不会闪一遍全屏剧照（那是用户说的"黑屏"）。
     *
     * [auto] = true 表示由"播完自动接"触发，失败时自动往后跳一集；
     * false 表示用户手动点的，失败就停在错误提示上，别擅自换内容。
     */
    fun switchTo(target: Int, auto: Boolean) {
        val q = queue ?: return
        if (switching) return
        switching = true
        ended = false
        // 这条路径会 setMediaItem 重建播放列表，之前挂的无缝条目作废
        seamlessIndex = -1
        seamlessLines = null
        autoAdvanceTo = null
        scope.launch {
            var t = target
            var attempts = 0
            var ok = false
            // 最多试 3 集：某一集坏掉不该让整部剧停在这里
            while (t in 0 until q.count && attempts < 3) {
                attempts++
                // 预加载已经就绪时不再亮"正在准备"——那行字会让用户以为又要等一遍
                val ready = (preloadState as? PreloadState.Ready)?.index == t
                if (!ready) preloadState = PreloadState.Loading(t)
                val r = runCatching { q.load(t) }
                val loaded = r.getOrNull()
                if (!loaded.isNullOrEmpty()) {
                    lines = loaded
                    lineIndex = 0
                    episodeIndex = t
                    switchHint = q.titleOf(t)
                    showNextPrompt = false
                    autoFailStreak = 0
                    ok = true
                    break
                }
                com.aiotvlauncher.data.diag.LogFacade.w(
                    "PlayerAutoNext",
                    "第 ${t + 1} 集加载失败：${r.exceptionOrNull()?.message}",
                )
                // 用户手动点的：不擅自跳到下一集
                if (!auto) break
                autoFailStreak++
                t++
            }

            // 复位必须放在 finally 语义的位置：
            // 之前成功分支直接 return@launch，switching 永远是 true，
            // 于是「第二次自动连播」被 `if (switching) return` 挡掉——
            // 装机实测就是这个现象：第 1 集接第 2 集正常，第 2 集播完就停住了。
            switching = false
            preloadState = PreloadState.Idle
            if (!ok) {
                errorText = when {
                    t >= q.count && target + 1 < q.count ->
                        "后面几集都加载失败，请换清晰度或返回选集"
                    else -> "第 ${target + 1} 集加载失败，请换清晰度或返回选集"
                }
            }
        }
    }

    /**
     * 预加载：提前把下一集解析好，**并挂进播放列表**。
     *
     * 为什么值得做：短剧每集 1–3 分钟，一集结束时现场解析要 1–3 秒
     * （加密还要走解密代理）。提前做好，播完就只剩一次列表内切换，观感连续。
     *
     * 阈值：`剩余 ≤ max(用户设定, 本集时长的 1/3，最多 60 秒)`。
     * 只按用户设定的固定秒数（默认 25s）时，60 秒一集的短剧经常"刚准备完就播完了"；
     * 按时长取比例能把短集的准备窗口拉到整集的三分之一。
     *
     * 用轮询而不是 `LaunchedEffect(position)`：position 每 0.5 秒变一次，
     * 拿它当 key 会让协程反复重建，反而更慢。
     */
    LaunchedEffect(queue, episodeIndex) {
        val q = queue ?: return@LaunchedEffect
        preloadState = PreloadState.Idle
        if (!PlayerPrefs.autoNext) return@LaunchedEffect
        val next = episodeIndex + 1
        if (next >= q.count) return@LaunchedEffect
        val leadMs = PlayerPrefs.preloadLeadSec * 1000L

        while (true) {
            delay(400)
            if (!PlayerPrefs.autoNext) return@LaunchedEffect
            val dur = player.duration
            if (dur <= 0L) continue
            val remain = dur - player.currentPosition
            // 短集：按整集时长的 1/3 提前（上限 60s），长集：至少用户设定的秒数
            val window = maxOf(leadMs, (dur / 3).coerceIn(0L, 60_000L))
            if (window <= 0L) return@LaunchedEffect
            if (remain > window) continue

            preloadState = PreloadState.Loading(next)
            val r = runCatching { q.load(next) }
            val loaded = r.getOrNull()
            val ok = !loaded.isNullOrEmpty()
            preloadState = if (ok) PreloadState.Ready(next) else PreloadState.Failed(next)
            if (!ok) {
                com.aiotvlauncher.data.diag.LogFacade.w(
                    "PlayerAutoNext",
                    "预加载第 ${next + 1} 集失败：${r.exceptionOrNull()?.message}",
                )
                return@LaunchedEffect
            }

            // ── 真正无缝的关键一步 ──
            // 把下一集挂到播放列表尾巴上。ExoPlayer 会在当前集继续播的同时
            // 预读下一条的索引与首片，播完直接 transition，没有重新 prepare 的黑屏窗口。
            val nextUrl = loaded!!.firstOrNull()?.episodes?.firstOrNull()?.url.orEmpty()
            if (seamlessEligible(nextUrl) && player.mediaItemCount <= SEAMLESS_MAX_ITEMS) {
                runCatching {
                    player.addMediaItem(mediaItemOf(nextUrl))
                    seamlessIndex = next
                    seamlessLines = loaded
                }.onFailure {
                    com.aiotvlauncher.data.diag.LogFacade.w("PlayerAutoNext", "挂入播放列表失败：${it.message}")
                }
            }
            // 顺手在后台预取下一集的红果自带弹幕，无缝切集时 00:00 立刻出弹幕
            if (danmakuOn && q.supportsDanmaku) {
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { q.danmakuOf(next) }
                }
            }
            return@LaunchedEffect
        }
    }

    // 短剧连播队列按集动态加载红果官方时间轴弹幕（切换分集或打开弹幕时自动刷新）
    LaunchedEffect(queue, episodeIndex, danmakuOn) {
        val q = queue ?: return@LaunchedEffect
        if (!q.supportsDanmaku) return@LaunchedEffect
        activeDanmaku = emptyList()
        if (!danmakuOn) return@LaunchedEffect
        // 等待播放器拿到本集真实时长（最多 1.2s），让红果分页接口精准翻到本集结尾
        var dur = player.duration.coerceAtLeast(0L)
        if (dur <= 0L) {
            repeat(6) {
                delay(200)
                dur = player.duration.coerceAtLeast(0L)
                if (dur > 0L) return@repeat
            }
        }
        val loaded = runCatching { q.danmakuOf(episodeIndex, dur) }.getOrDefault(emptyList())
        activeDanmaku = loaded
    }

    /**
     * 播放列表自动接续后的状态对齐。
     *
     * 顺序很讲究：先记下"这次 currentUrl 变化不需要重新起播"（[skipNextLoad]），
     * 再更新 lines/episodeIndex —— 否则 `LaunchedEffect(currentUrl)` 会立刻
     * `setMediaItem` 把播放器刚切过去的那一条又重来一遍，无缝就白做了。
     */
    LaunchedEffect(autoAdvanceTo) {
        val target = autoAdvanceTo ?: return@LaunchedEffect
        autoAdvanceTo = null
        val q = queue
        val newLines = seamlessLines
        if (q == null || newLines == null) return@LaunchedEffect
        val newUrl = newLines.firstOrNull()?.episodes?.firstOrNull()?.url.orEmpty()
        if (newUrl.isNotBlank() && newUrl != currentUrl) skipNextLoad = true
        seamlessIndex = -1
        seamlessLines = null
        lines = newLines
        lineIndex = 0
        episodeIndex = target
        switchHint = q.titleOf(target)
        showNextPrompt = false
        ended = false
        autoFailStreak = 0
        preloadState = PreloadState.Idle
    }

    // 一集放完：接下一集 / 提示已看完 / 等用户决定
    LaunchedEffect(ended) {
        if (!ended) return@LaunchedEffect
        showControls()
        val q = queue

        // 普通影视：保持原行为（线路内部顺序切集）
        if (q == null) {
            if (!PlayerPrefs.autoNext) return@LaunchedEffect
            delay(1200)
            if (episodeIndex + 1 < episodes.size) episodeIndex += 1
            return@LaunchedEffect
        }

        // 最后一集：先试「同名下一季 → 随机换剧」，拿不到才回落到「已看完」提示。
        // 续播请求是全新的 Request，播放壳按 request 重建播放器，观感上是接着放。
        if (episodeIndex + 1 >= q.count) {
            if (PlayerPrefs.autoNext && PlayerPrefs.autoNextSeries) {
                val next = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.aiotvlauncher.data.drama.DramaAutoNext
                        .nextRequest(request.title, request.libraryId.orEmpty())
                }
                if (next != null) {
                    PlaybackHub.open(next)
                    return@LaunchedEffect
                }
            }
            showNextPrompt = true
            return@LaunchedEffect
        }
        // 用户关了自动连播：停在最后一帧，给"下一集"按钮
        if (!PlayerPrefs.autoNext) {
            showNextPrompt = true
            return@LaunchedEffect
        }
        // 已经挂进播放列表的话，ExoPlayer 会自己接过去（onMediaItemTransition），
        // 这里再 switchTo 会抢跑，反而多一次重新 prepare。
        if (seamlessIndex == episodeIndex + 1) {
            delay(1500)
            // 兜底：播放列表这条路没接上（用户手动拖到结尾 / 播放器没自动转），
            // 才走普通切集；否则 autoAdvanceTo 已经把状态对齐了。
            if (seamlessIndex == episodeIndex + 1) switchTo(episodeIndex + 1, auto = true)
            return@LaunchedEffect
        }
        // 自动接下一集：不再延迟 1.2 秒——那 1.2 秒就是黑屏
        switchTo(episodeIndex + 1, auto = true)
    }

    // 清晰度档位：每集解析完才知道有哪些档（不同集可能不一样）。
    LaunchedEffect(queue, episodeIndex) {
        val q = queue ?: return@LaunchedEffect
        if (qualityBusy) return@LaunchedEffect
        qualityOptions = runCatching { q.qualities(episodeIndex) }.getOrDefault(emptyList())
        qualityLabel = runCatching { q.defaultQuality(episodeIndex) }.getOrNull()
            ?: qualityOptions.firstOrNull()
    }

    /**
     * 切换清晰度：重新解析这一集并起播。
     *
     * 为什么不复用 `switchTo`：那是"换一集"，会重置进度、改集号；
     * 换清晰度是"同一集换个档"，要保留播放位置。
     */
    fun switchQuality(target: String) {
        val q = queue ?: return
        if (qualityBusy || target == qualityLabel) return
        qualityBusy = true
        val keepPos = player.currentPosition
        val wasPlaying = player.isPlaying
        scope.launch {
            val r = runCatching { q.load(episodeIndex, target) }
            val loaded = r.getOrNull()
            if (!loaded.isNullOrEmpty()) {
                qualityLabel = target
                lines = loaded
                lineIndex = 0
                // 分辨率与轨道信息随新流重算。
                // 不清的话，新流解码出首帧之前右上角还挂着旧的 1920×1080，
                // 用户会以为"切了没生效"。清成 0 后 OSD 暂时不显示分辨率，
                // 等 onVideoSizeChanged 回调再填新值。
                videoWidth = 0
                videoHeight = 0
                tracksTick++
                started = false
                // 等新 MediaItem 准备好再 seek 回原位置 —— 立刻 seek 会被 setMediaItem 冲掉
                pendingSeek = keepPos
                pendingPlay = wasPlaying
            } else {
                switchHint = "「$target」不可用"
            }
            qualityBusy = false
        }
    }

    // 换清晰度后恢复播放位置与播放状态
    LaunchedEffect(started, pendingSeek) {
        val target = pendingSeek ?: return@LaunchedEffect
        if (!started) return@LaunchedEffect
        if (target > 3_000) player.seekTo(target)
        if (pendingPlay) player.play()
        pendingSeek = null
    }

    // 切集提示 2.2 秒后自动淡出
    LaunchedEffect(switchHint) {
        if (switchHint != null) {
            delay(2200)
            switchHint = null
        }
    }

    // 控制条自动隐藏：单一 watchdog + 最后交互时间戳。
    // 旧实现 LaunchedEffect(controlsVisible, interaction, overlay, rowFocused) 只要任一
    // key 变化就取消重开 4 秒计时，连续按键 / 焦点抖动时偶发「一直不隐藏」；
    // rowFocused 残留 true 还会让隐藏条件恒不成立。现在计时不被组合状态变化打断：
    // 每 250ms 检查「可见 + 无浮层 + 不在按钮行 + 距上次交互 ≥4s」。
    LaunchedEffect(Unit) {
        while (true) {
            delay(CONTROLS_HIDE_TICK_MS)
            val idle = android.os.SystemClock.elapsedRealtime() - lastControlsActionAt
            val normalHide = controlsVisible && overlay == null && !rowFocused &&
                idle >= CONTROLS_TIMEOUT_MS
            // 焦点错乱兜底：万一 rowFocused 被留在 true（遥控器停在按钮行、
            // 浮层来回切换等），三倍时间后仍强制隐藏并清焦点，不让控制条永久常亮。
            val stuckHide = controlsVisible && overlay == null && rowFocused &&
                idle >= CONTROLS_TIMEOUT_MS * 3
            if (normalHide || stuckHide) hideControls()
        }
    }

    // 隐藏后把焦点还给根节点：否则焦点仍留在已消失的按钮行上，
    // 下一次按键会被当成按钮行操作，出现「按了没反应」的错乱感。
    LaunchedEffect(controlsVisible) {
        if (!controlsVisible && overlay == null) {
            delay(30)
            runCatching { rootFocus.requestFocus() }
        }
    }

    // 无限缓冲：切换影片/片源时自动清空旧缓存并启动新片后台持续预缓存（暂停时也持续缓冲）；
    // 退出播放器（看完电影）时通过 DisposableEffect 自动清理全部磁盘缓存。
    LaunchedEffect(currentUrl, bufferPolicy, isLiveStream) {
        if (isLiveStream || !bufferPolicy.isUnlimited || currentUrl.isBlank()) {
            UnlimitedDiskCache.stopPreload()
            return@LaunchedEffect
        }
        UnlimitedDiskCache.purgeIfExpired(appContext)
        val upstreamFactory = object : DataSource.Factory {
            override fun createDataSource(): DataSource {
                val f = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(playbackClientRef.get())
                val hdrs = request.queue?.headers.orEmpty().ifEmpty { activeHeadersRef.get() }
                val uaEntry = hdrs.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                f.setUserAgent(uaEntry?.value?.takeIf { it.isNotBlank() } ?: eu.kanade.tachiyomi.network.NetworkHelper.DEFAULT_USER_AGENT)
                val props = hdrs.filter { !it.key.equals("User-Agent", true) && it.value.isNotBlank() }
                if (props.isNotEmpty()) f.setDefaultRequestProperties(props)
                return f.createDataSource()
            }
        }
        UnlimitedDiskCache.startPreload(
            context = appContext,
            url = currentUrl,
            headers = currentHeaders(),
            upstreamFactory = upstreamFactory,
            client = playbackClientRef.get(),
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            UnlimitedDiskCache.clear(appContext, expectedGen = cacheSessionGen)
        }
    }

    var overlayOpenedAtMs by remember { mutableStateOf(0L) }
    LaunchedEffect(overlay) {
        if (overlay != null) {
            overlayOpenedAtMs = android.os.SystemClock.elapsedRealtime()
            // 略晚一点再抢焦点：让「打开浮层」那一次按键的 KeyUp 先落在根节点，
            // 由下面的 swallowNextConfirmUp 消费掉，别被浮层的「关闭」按钮接走。
            // 慢设备首帧可能还没挂上，重试几次确保焦点落入浮层。
            repeat(4) { attempt ->
                delay(if (attempt == 0) 120L else 80L)
                if (runCatching { overlayFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
            }
        } else {
            // 浮层关闭后焦点回到根节点，按钮行聚焦状态同步清掉，
            // 否则 watchdog 的 !rowFocused 条件会一直不成立。
            rowFocused = false
            // 浮层可能停留很久，关掉时重新给 4 秒，避免控制条立刻消失。
            if (controlsVisible) noteControlsAction()
            delay(30)
            runCatching { rootFocus.requestFocus() }
        }
    }

    // 焦点兜底：从详情页跳过来时，播放器的焦点请求可能打空，
    // 一旦根节点没拿到焦点，遥控器按什么都不会有反应。这里重试几次，拿到就停。
    var gotFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        repeat(4) {
            delay(120)
            if (!gotFocus) runCatching { rootFocus.requestFocus() }
        }
    }

    // 时钟每秒对一次
    LaunchedEffect(Unit) {
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        while (true) {
            clockText = fmt.format(java.util.Date())
            delay(1000)
        }
    }

    // 实时网速：优先读取播放器真实传输字节（主读取链路 + HLS 并发预读总吞吐，2 秒滑动平均），
    // 消除 TrafficStats.getTotalRxBytes 混入其他应用流量导致的“假网速”误导；非 HTTP 流兜底读本应用 UID 流量。
    LaunchedEffect(Unit) {
        val uid = android.os.Process.myUid()
        var lastPlayerBytes = transferMeter.totalBytes()
        var lastUidBytes = android.net.TrafficStats.getUidRxBytes(uid)
        val window = ArrayDeque<Long>()
        var zeroStallSec = 0
        var lastHealedEp = -1
        var healCount = 0
        while (true) {
            delay(1000)
            val nowPlayer = transferMeter.totalBytes()
            val nowUid = android.net.TrafficStats.getUidRxBytes(uid)
            val deltaPlayer = (nowPlayer - lastPlayerBytes).coerceAtLeast(0L)
            val deltaUid = if (lastUidBytes >= 0L && nowUid >= lastUidBytes) nowUid - lastUidBytes else -1L
            lastPlayerBytes = nowPlayer
            lastUidBytes = nowUid

            val sample = when {
                nowPlayer > 0L -> deltaPlayer
                deltaUid >= 0L -> deltaUid
                else -> -1L
            }
            // 短剧/红果连播 0 B/s 停滞自愈：直链临时签名失效或 CDN 单连接卡死时，连续 10 秒 0 流量自动失效缓存重取全新直链续播
            val q = queue
            if (q != null && buffering && isPlaying && !ended && (sample <= 1024L)) {
                zeroStallSec++
                if (lastHealedEp != episodeIndex) {
                    lastHealedEp = episodeIndex
                    healCount = 0
                }
                if (zeroStallSec >= 10 && healCount < 2) {
                    zeroStallSec = 0
                    healCount++
                    val keepPos = player.currentPosition.coerceAtLeast(0L)
                    runCatching { (q as? MemoQueue)?.invalidate(episodeIndex) }
                    if (keepPos > 2_000L) {
                        pendingSeek = keepPos
                        pendingPlay = true
                    }
                    switchHint = "连接停滞，正在自动刷新本集最新直链（第 $healCount 次）…"
                    switchTo(episodeIndex, auto = false)
                }
            } else {
                zeroStallSec = 0
            }
            if (sample < 0L) {
                netText = "—"
            } else {
                window.addLast(sample)
                while (window.size > 2) window.removeFirst()
                netText = formatNetSpeed(window.average().toLong())
            }
        }
    }

    /**
     * 返回键：三段式，播放绝不因为「收一下控制条」就被关掉。
     *
     * - 有浮层（选集/线路/设置）→ 只收浮层；
     * - 控制条**显示**中 → 收起控制条、视频继续播，并进入 2 秒「再按一次退出」待命；
     * - 待命窗口内再按返回 → 退出播放器（这就是用户要的「连按两次返回」）；
     * - 其余情况（控制条已隐藏、也没有待命）→ 呼出控制条，不退出。
     *
     * 以前这里是 `overlay = null else onClose()`：控制条显示时按返回直接退出，
     * 用户想收控制条继续看却把播放器关了。
     */
    var exitArmedUntil by remember { mutableLongStateOf(0L) }
    var exitHint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(exitArmedUntil) {
        if (exitArmedUntil > 0L) {
            delay(EXIT_ARM_WINDOW_MS)
            exitArmedUntil = 0L
            exitHint = null
        }
    }
    BackHandler {
        if (overlay != null) {
            overlay = null
            exitArmedUntil = 0L
            exitHint = null
            return@BackHandler
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (exitArmedUntil > now) {
            onClose()
            return@BackHandler
        }
        if (controlsVisible) {
            // 第一次按：收起控制条，**不动播放状态**，视频照常放
            // hideControls() 会一并清掉按钮行焦点，避免之后自动隐藏失效
            hideControls()
            exitArmedUntil = now + EXIT_ARM_WINDOW_MS
            exitHint = "再按一次返回退出播放"
        } else {
            // 控制条已隐藏且不在待命窗口：呼出控制条，仍然不退出
            showControls()
            exitArmedUntil = 0L
            exitHint = null
        }
    }

    /**
     * 直播换台：把当前频道换成相对位置 +delta 的那个。
     *
     * 只替换 `lines`（每个频道自己的线路表），真正的起播仍交给
     * `LaunchedEffect(currentUrl)`——和「换线路」是同一条路径，
     * 所以失败自动兜底、缓冲提示、控件状态都不需要另写一套。
     */
    var liveSwitchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // 直播停留 300ms 后后台静默预热下一台 (+1) 与上一台 (-1) 的 DNS/TCP/TLS、HLS 清单及起播首片，
    // 让遥控器 ↑/↓ 或触屏上下滑换台近乎无缝秒开。
    LaunchedEffect(liveIndex, request.live.size, started) {
        if (livePrewarmer == null || request.live.size <= 1) return@LaunchedEffect
        delay(300)
        livePrewarmer.prewarmNeighbors(request.live, liveIndex)
    }

    fun switchLiveChannelTo(targetIndex: Int) {
        val list = request.live
        if (list.isEmpty()) return
        val n = list.size
        val next = ((targetIndex % n) + n) % n
        val ch = list[next]
        liveSwitchJob?.cancel()
        liveZapping = true
        if (ch.urls.isEmpty() && ch.weboxRef != null) {
            liveIndex = next
            displayTitle = ch.name
            displayBackdrop = ch.logo
            switchHint = "${next + 1}/$n  ${ch.name}（解析中…）"
            if (controlsVisible) noteControlsAction()
            val ref = ch.weboxRef
            liveSwitchJob = scope.launch {
                val resolved = com.aiotvlauncher.data.providers.LiveRepository.resolveWeboxLive(ref)
                if (resolved.isEmpty()) {
                    switchHint = "「${ch.name}」没有可用线路"
                    return@launch
                }
                liveHeaders = resolved.first().headers
                lines = resolved.mapIndexed { i, st ->
                    CmsApi.Line(
                        name = st.name.ifBlank { "线路 ${i + 1} · ${st.tag}" },
                        episodes = listOf(CmsApi.Episode(name = "直播", url = st.url.orEmpty())),
                        headers = st.headers,
                    )
                }
                lineIndex = 0
                episodeIndex = 0
                retried = 0
                errorText = null
                switchHint = "${next + 1}/$n  ${ch.name}"
            }
            return
        }
        if (ch.urls.isEmpty()) {
            switchHint = "「${ch.name}」没有可用线路"
            return
        }
        liveIndex = next
        displayTitle = ch.name
        displayBackdrop = ch.logo
        liveHeaders = ch.headers.ifEmpty { request.headers }
        lines = ch.urls.mapIndexed { i, url ->
            CmsApi.Line(
                name = "线路 ${i + 1} · " + if (url.contains(".m3u8", true)) "HLS" else "直链",
                episodes = listOf(CmsApi.Episode(name = "直播", url = url)),
                headers = ch.headers,
            )
        }
        lineIndex = 0
        episodeIndex = 0
        retried = 0
        errorText = null
        // 顶部提示「3/120 频道名」，2 秒后自动消失；未展开控制条时不强行弹底栏遮画面
        switchHint = "${next + 1}/$n  ${ch.name}"
        if (controlsVisible) noteControlsAction()
    }

    fun switchLiveChannel(delta: Int) = switchLiveChannelTo(liveIndex + delta)

    // ─────────── 选季：手动挑同名剧的任意一季 ───────────
    // 自动续播只在「最后一集播完」时接下一季；这里是用户随时主动换季。
    // 搜索只在点开浮层后发起，不给起播流程增加任何网络等待。
    var seasonOptions by remember {
        mutableStateOf<List<DramaAutoNext.SeasonChoice>>(emptyList())
    }
    var seasonLoading by remember { mutableStateOf(false) }
    var seasonError by remember { mutableStateOf<String?>(null) }
    var seasonSwitching by remember { mutableStateOf<String?>(null) }

    fun loadSeasons() {
        if (seasonLoading) return
        seasonLoading = true
        seasonError = null
        scope.launch {
            val list = withContext(kotlinx.coroutines.Dispatchers.IO) {
                DramaAutoNext.seasonChoices(request.title, request.libraryId.orEmpty())
            }
            seasonOptions = list
            seasonLoading = false
        }
    }

    fun switchSeason(choice: DramaAutoNext.SeasonChoice) {
        if (seasonSwitching != null) return
        seasonSwitching = "正在准备「${choice.title}」…"
        seasonError = null
        // 换季要重新取流。先暂停旧播放器，少一个「预加载下一集」跟它抢
        // 同一个红果设备会话；失败时再恢复播放，用户不会卡在静止画面。
        runCatching { player.pause() }
        isPlaying = false
        scope.launch {
            val next = withContext(kotlinx.coroutines.Dispatchers.IO) {
                DramaAutoNext.requestForSeason(choice)
            }
            if (next != null) {
                // 全新 Request：播放壳按 key 重建播放器，观感上是直接换季接着播，
                // 不会复用上一季的 player / lines / 集号。
                PlaybackHub.open(next)
            } else {
                seasonSwitching = null
                seasonError = "这一季暂时取不到分集，点同一季可重试"
                runCatching { player.play() }
                isPlaying = true
            }
        }
    }

    fun togglePlayPause() {
        val next = !player.playWhenReady
        if (next) player.play() else player.pause()
        isPlaying = next
        buffering = player.playbackState == Player.STATE_BUFFERING && next
    }

    val controls: List<CtrlItem> = buildList {
        // 首键：暂停 / 播放。遥控器 OK 也行，但按钮行里必须有一个看得见的开关
        add(
            CtrlItem(if (isPlaying) "❚❚ 暂停" else "▶\uFE0E 播放") {
                togglePlayPause()
            }
        )
        if (request.live.size > 1) {
            add(CtrlItem("频道列表") { overlay = Overlay.LiveChannels })
        }
        if (hasNext) {
            add(
                CtrlItem("下一集") {
                    if (queue != null) switchTo(episodeIndex + 1, auto = false)
                    else if (episodeIndex + 1 < episodes.size) episodeIndex += 1
                }
            )
        }
        val epBtnLabel = when {
            request.live.isNotEmpty() -> if (lines.size > 1) "切换线路" else "线路"
            queue == null && lines.size > 1 && lines.all { it.episodes.size <= 1 } -> "换源"
            lines.size > 1 -> "选集 / 换源"
            else -> "选集"
        }
        add(CtrlItem(epBtnLabel) { overlay = Overlay.Episodes })
        // 只有短剧连播（libraryId=drama:…）才有「季」的概念：
        // 普通影视的线路是采集站，视频书源是另一套 id，都不加这个按钮。
        if (queue != null && request.libraryId.orEmpty().startsWith("drama:")) {
            add(CtrlItem("选季") {
                overlay = Overlay.Seasons
                loadSeasons()
            })
        }
        // 只给短剧（queue 模式）显示：普通影视的线路不是画质档位
        if (queue != null && qualityOptions.isNotEmpty()) {
            add(CtrlItem("清晰度 ${qualityLabel ?: "默认"}") { overlay = Overlay.Quality })
        }
        if (!isLiveStream) {
            add(
                CtrlItem("跳片头 +85s") {
                    val dur = player.duration.coerceAtLeast(0L)
                    val target = (player.currentPosition + 85_000L).let {
                        if (dur > 0L) it.coerceAtMost((dur - 2_000L).coerceAtLeast(0L)) else it
                    }
                    player.seekTo(target)
                    gestureHint = "已跳过片头 (+85s)"
                    gestureHintTick++
                }
            )
        }
        add(
            CtrlItem("倍速 ${formatSpeed(SPEEDS[speedIndex])}") {
                speedIndex = (speedIndex + 1) % SPEEDS.size
                player.setPlaybackSpeed(SPEEDS[speedIndex])
            }
        )
        add(
            CtrlItem("画面 ${resize.label}") {
                resize = ResizeMode.entries[(resize.ordinal + 1) % ResizeMode.entries.size]
            }
        )
        add(CtrlItem("音轨") { overlay = Overlay.Audio })
        add(CtrlItem("字幕") { overlay = Overlay.Subtitle })
        add(CtrlItem("字幕外观") { overlay = Overlay.SubtitleStyle })
        val supportsDanmaku = request.kind == com.aiotvlauncher.data.db.MediaKind.BILI ||
            request.kind == com.aiotvlauncher.data.db.MediaKind.ACFUN ||
            queue?.supportsDanmaku == true ||
            activeDanmaku.isNotEmpty()
        if (supportsDanmaku) {
            add(
                CtrlItem(if (danmakuOn) "弹幕 开" else "弹幕 关") {
                    danmakuOn = !danmakuOn
                    when (request.kind) {
                        com.aiotvlauncher.data.db.MediaKind.BILI ->
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuEnabled(danmakuOn)
                        com.aiotvlauncher.data.db.MediaKind.ACFUN ->
                            com.aiotvlauncher.data.acfun.AcFunSettings.setDanmaku(danmakuOn)
                        com.aiotvlauncher.data.db.MediaKind.DRAMA ->
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.setEnabled(context, danmakuOn)
                        else -> Unit
                    }
                }
            )
            add(
                CtrlItem("弹幕设置") {
                    overlay = Overlay.Danmaku
                }
            )
        }
        // 语音字幕是纯开关：开了字幕直接叠在画面上，不弹窗。样式在「字幕外观」里调。
        val liveCaptionOn = com.aiotvlauncher.data.asr.LiveCaptionHub.running
        val liveCaptionStarting = com.aiotvlauncher.data.asr.LiveCaptionHub.starting
        val liveCaptionLabel = when {
            liveCaptionStarting -> "语音字幕 加载中"
            liveCaptionOn -> "语音字幕 开"
            else -> "语音字幕"
        }
        add(
            CtrlItem(liveCaptionLabel) {
                val r = com.aiotvlauncher.data.asr.LiveCaptionHub.toggle(context)
                r.exceptionOrNull()?.message?.let {
                    android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show()
                }
            },
        )
        if (!isLiveStream) {
            val unlimitedOn = PlayerPrefs.bufferPolicy.isUnlimited
            val cachedMb = UnlimitedDiskCache.cachedBytes / (1024L * 1024L)
            add(
                CtrlItem(
                    if (unlimitedOn) {
                        if (cachedMb > 0L) "无限缓冲 ${cachedMb}MB" else "无限缓冲 · 开"
                    } else {
                        "无限缓冲 · 关"
                    },
                ) {
                    val next = if (unlimitedOn) PlayerPrefs.BufferPolicy.BALANCED else PlayerPrefs.BufferPolicy.UNLIMITED
                    PlayerPrefs.setBufferPolicy(context, next)
                    gestureHint = if (next.isUnlimited) {
                        "已开启无限缓冲（暂停时持续后台落盘，退出/切片/5h 自动清理）"
                    } else {
                        "已关闭无限缓冲，恢复平衡流畅模式"
                    }
                    gestureHintTick++
                },
            )
        }
        add(CtrlItem("媒体信息") { overlay = Overlay.MediaInfo })
        // 尾键：返回详情页。位置固定在最右，找得到、退得出
        add(CtrlItem("✕ 返回") { onClose() })
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .onFocusChanged { if (it.isFocused) gotFocus = true }
            // 捕获阶段拦截：打开「选集」等浮层时，焦点会在几十毫秒内切到浮层里的首个按钮，
            // 遥控器松手时的 KeyUp 若留到冒泡阶段会被浮层子项的 clickable 先吃掉导致浮层秒关！
            // 在 onPreviewKeyEvent 拦截该次 KeyUp 即可 100% 保证浮层稳定常驻。
            .onPreviewKeyEvent { event ->
                val isConfirm = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter
                if (event.type == KeyEventType.KeyUp && isConfirm) {
                    val withinGuard = overlay != null &&
                        (android.os.SystemClock.elapsedRealtime() - overlayOpenedAtMs) < 350L
                    if (swallowNextConfirmUp || withinGuard) {
                        swallowNextConfirmUp = false
                        return@onPreviewKeyEvent true
                    }
                }
                false
            }
            .onKeyEvent { event ->
                // 必须放在所有早退之前：overlay 分支对非返回键一律 return false，
                // 若排在它后面，这次 KeyUp 就永远轮不到这里消费。
                // 只吞「本次打开浮层」的那一个确认键 KeyUp：标志随即清除，
                // 之后用户再按确定键可正常操作 / 关闭浮层；返回键、方向键、长按都不受影响。
                if (event.type == KeyEventType.KeyUp &&
                    (event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter) &&
                    swallowNextConfirmUp
                ) {
                    swallowNextConfirmUp = false
                    return@onKeyEvent true
                }
                if (overlay != null) {
                    // 浮层自己处理按键与焦点，这里只把返回键吃掉
                    if (event.key == Key.Back || event.key == Key.Escape) {
                        if (event.type == KeyEventType.KeyDown) overlay = null
                        return@onKeyEvent true
                    }
                    return@onKeyEvent false
                }
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false

                // 直播遥控器（电视最顺手布局，控制条隐藏或未聚焦到底部按钮行时一步响应）：
                // - ↑ / CH-：上一台；↓ / CH+：下一台（无需先唤出控制条）
                // - OK / Enter：唤出控制条并直接聚焦底部按钮行（←/→ 选频道列表/切换线路/画面/返回，↑/↓ 退出按钮行）
                // - 菜单键 / ←：直接打开左侧「频道列表」抽屉
                // - →：打开「切换线路」浮层（单线路时打开频道列表）
                if (request.live.isNotEmpty() && !rowFocused) {
                    val action = LivePlayerInput.resolveKeyAction(
                        key = event.key,
                        nativeKeyCode = event.nativeKeyEvent.keyCode,
                    )
                    when (action) {
                        LivePlayerInput.KeyAction.PREV_CHANNEL -> {
                            switchLiveChannel(-1)
                            return@onKeyEvent true
                        }
                        LivePlayerInput.KeyAction.NEXT_CHANNEL -> {
                            switchLiveChannel(1)
                            return@onKeyEvent true
                        }
                        LivePlayerInput.KeyAction.OPEN_CONTROLS_ROW -> {
                            showControls()
                            rowFocused = true
                            buttonIndex = 0
                            swallowNextConfirmUp = true
                            return@onKeyEvent true
                        }
                        LivePlayerInput.KeyAction.OPEN_CHANNEL_LIST -> {
                            overlay = if (request.live.size > 1) Overlay.LiveChannels else Overlay.Episodes
                            return@onKeyEvent true
                        }
                        LivePlayerInput.KeyAction.OPEN_LINE_PICKER -> {
                            overlay = when {
                                lines.size > 1 -> Overlay.Episodes
                                request.live.size > 1 -> Overlay.LiveChannels
                                else -> Overlay.Episodes
                            }
                            return@onKeyEvent true
                        }
                        LivePlayerInput.KeyAction.NONE -> Unit
                    }
                }

                // 短剧播放且控制条收起时：遥控器上下键直接切换上一集 / 下一集，不先弹出控制条
                if (!controlsVisible && request.kind == com.aiotvlauncher.data.db.MediaKind.DRAMA) {
                    val q = queue
                    if (q != null && event.key == Key.DirectionUp) {
                        if (episodeIndex > 0) {
                            switchTo(episodeIndex - 1, auto = false)
                        } else {
                            android.widget.Toast.makeText(context, "已经是第一集了", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        return@onKeyEvent true
                    }
                    if (q != null && event.key == Key.DirectionDown) {
                        if (episodeIndex + 1 < q.count) {
                            switchTo(episodeIndex + 1, auto = false)
                        } else {
                            android.widget.Toast.makeText(context, "已经是最后一集了", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        return@onKeyEvent true
                    }
                }

                // 任何按键都把控件亮起来，这是电视播放器的基本手感（返回键除外）；
                // 点播中直接按左右键时顺手一步快退/快进并立刻展示预览帧，免得多按一次。
                if (!controlsVisible) {
                    if (event.key == Key.Back || event.key == Key.Escape) return@onKeyEvent false
                    showControls()
                    if (request.live.isEmpty() && (event.key == Key.DirectionLeft || event.key == Key.DirectionRight)) {
                        val step = PlayerPrefs.seekStep * 1000L
                        val base = pendingRemoteSeekMs ?: seekPreviewMs ?: player.currentPosition
                        val maxPos = if (duration > 0L) duration else Long.MAX_VALUE
                        val target = if (event.key == Key.DirectionLeft) {
                            (base - step).coerceAtLeast(0L)
                        } else {
                            (base + step).coerceIn(0L, maxPos)
                        }
                        seekPreviewMs = target
                        pendingRemoteSeekMs = target
                        seekPreviewAutoHideTick++
                        position = target
                    }
                    return@onKeyEvent true
                }

                if (rowFocused) {
                    when (event.key) {
                        Key.DirectionLeft -> {
                            buttonIndex = (buttonIndex - 1).coerceAtLeast(0)
                            true
                        }

                        Key.DirectionRight -> {
                            buttonIndex = (buttonIndex + 1).coerceAtMost(controls.lastIndex)
                            true
                        }

                        Key.DirectionUp, Key.DirectionDown -> {
                            rowFocused = false
                            true
                        }

                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                            // 打开浮层的按钮（选集/清晰度/音轨/字幕/媒体信息）在 KeyDown 执行，
                            // 抢先把标志置上，好让根节点吞掉同一次按键的 KeyUp。
                            swallowNextConfirmUp = true
                            controls.getOrNull(buttonIndex)?.onClick?.invoke()
                            // 纯动作按钮（暂停/倍速/画面/返回）没打开浮层，不吞它的 KeyUp
                            if (overlay == null) swallowNextConfirmUp = false
                            noteControlsAction()
                            true
                        }

                        else -> false
                    }
                } else {
                    noteControlsAction()
                    when (event.key) {
                        Key.DirectionLeft -> {
                            val step = PlayerPrefs.seekStep * 1000L
                            val base = pendingRemoteSeekMs ?: seekPreviewMs ?: player.currentPosition
                            val target = (base - step).coerceAtLeast(0L)
                            seekPreviewMs = target
                            pendingRemoteSeekMs = target
                            seekPreviewAutoHideTick++
                            position = target
                            true
                        }

                        Key.DirectionRight -> {
                            val step = PlayerPrefs.seekStep * 1000L
                            val base = pendingRemoteSeekMs ?: seekPreviewMs ?: player.currentPosition
                            val maxPos = if (duration > 0L) duration else Long.MAX_VALUE
                            val target = (base + step).coerceIn(0L, maxPos)
                            seekPreviewMs = target
                            pendingRemoteSeekMs = target
                            seekPreviewAutoHideTick++
                            position = target
                            true
                        }

                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                            val pending = pendingRemoteSeekMs
                            if (pending != null) {
                                pendingRemoteSeekMs = null
                                player.seekTo(pending)
                            } else {
                                togglePlayPause()
                            }
                            true
                        }

                        Key.DirectionUp -> {
                            // 短剧播放中且控制条收起时：遥控器上键直接切上一集
                            val q = queue
                            if (request.kind == com.aiotvlauncher.data.db.MediaKind.DRAMA && q != null && !controlsVisible) {
                                if (episodeIndex > 0) {
                                    switchTo(episodeIndex - 1, auto = false)
                                } else {
                                    android.widget.Toast.makeText(context, "已经是第一集了", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                overlay = Overlay.Episodes
                            }
                            true
                        }

                        Key.Menu -> {
                            overlay = Overlay.Episodes
                            true
                        }

                        Key.DirectionDown -> {
                            // 短剧播放中且控制条收起时：遥控器下键直接切下一集；控制条已展开时下键聚焦到底部按钮行
                            val q = queue
                            if (request.kind == com.aiotvlauncher.data.db.MediaKind.DRAMA && q != null && !controlsVisible) {
                                if (episodeIndex + 1 < q.count) {
                                    switchTo(episodeIndex + 1, auto = false)
                                } else {
                                    android.widget.Toast.makeText(context, "已经是最后一集了", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                rowFocused = true
                                buttonIndex = 0
                            }
                            true
                        }

                        else -> false
                    }
                }
            }
            .focusProperties { canFocus = overlay == null }
            .focusable()
            // 触屏手势（平板 / 手机）：
            // 1. 单击：显隐控制条；
            // 2. 双击：左 1/3 快退、中间 1/3 暂停/播放、右 1/3 快进（带预览帧）；
            // 3. 长按：按住临时 2.0x 倍速播放，松手自动恢复原倍速；
            // 4. 左右滑动：全屏滑移进度并实时显示缓存预览帧，松手一次性跳转；
            // 5. 左半屏上下滑调亮度、右半屏上下滑调媒体音量（自动避让顶部/底部系统手势边缘）。
            .pointerInput(overlay, errorText, started, duration, request.live.isEmpty(), speedIndex) {
                if (overlay != null || errorText != null || !started) return@pointerInput
                detectTapGestures(
                    onTap = { toggleControls() },
                    onDoubleTap = { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        when {
                            request.live.isEmpty() && offset.x < w / 3f -> {
                                val step = PlayerPrefs.seekStep * 1000L
                                val base = pendingRemoteSeekMs ?: player.currentPosition
                                val target = (base - step).coerceAtLeast(0L)
                                pendingRemoteSeekMs = null
                                position = target
                                player.seekTo(target)
                                seekPreviewMs = target
                                seekPreviewAutoHideTick++
                                showControls()
                                gestureHint = "⏪ 快退 ${PlayerPrefs.seekStep} 秒"
                                gestureHintTick++
                            }
                            request.live.isEmpty() && offset.x > w * 2f / 3f -> {
                                val step = PlayerPrefs.seekStep * 1000L
                                val base = pendingRemoteSeekMs ?: player.currentPosition
                                val maxPos = if (duration > 0L) duration else Long.MAX_VALUE
                                val target = (base + step).coerceIn(0L, maxPos)
                                pendingRemoteSeekMs = null
                                position = target
                                player.seekTo(target)
                                seekPreviewMs = target
                                seekPreviewAutoHideTick++
                                showControls()
                                gestureHint = "⏩ 快进 ${PlayerPrefs.seekStep} 秒"
                                gestureHintTick++
                            }
                            else -> {
                                togglePlayPause()
                                gestureHint = if (player.playWhenReady) "▶\uFE0E 继续播放" else "❚❚ 已暂停"
                                gestureHintTick++
                            }
                        }
                    },
                    onLongPress = {
                        if (request.live.isEmpty() && player.playWhenReady) {
                            longPressBoostActive = true
                            player.setPlaybackSpeed(2.0f)
                            gestureHint = "⏩ 2.0x 倍速播放"
                        }
                    },
                    onPress = {
                        try {
                            tryAwaitRelease()
                        } finally {
                            if (longPressBoostActive) {
                                longPressBoostActive = false
                                player.setPlaybackSpeed(SPEEDS[speedIndex])
                                gestureHint = null
                            }
                        }
                    },
                )
            }
            .pointerInput(overlay, errorText, started, duration, request.live.size) {
                val isLiveMulti = request.live.size > 1
                if (overlay != null) return@pointerInput
                if (!isLiveMulti && (errorText != null || !started)) return@pointerInput
                val touchSlop = viewConfiguration.touchSlop
                val edgeMarginPx = 48.dp.toPx()
                val liveSwipeThresholdPx = 56.dp.toPx()
                val audioManager = appContext.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                val maxVol = audioManager?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startX = down.position.x
                    val startY = down.position.y
                    val viewW = size.width.toFloat().coerceAtLeast(1f)
                    val viewH = size.height.toFloat().coerceAtLeast(1f)
                    if (startY < edgeMarginPx || startY > viewH - edgeMarginPx) return@awaitEachGesture

                    var mode = 0 // 0=未锁定, 1=水平进度, 2=左侧亮度, 3=右侧音量, 4=直播上下滑换台
                    var liveSwipeDy = 0f
                    val startPosMs = player.currentPosition.coerceAtLeast(0L)
                    var scrubTargetMs = startPosMs
                    val activityWindow = (context as? android.app.Activity)?.window
                    val startBrightness = runCatching {
                        val b = activityWindow?.attributes?.screenBrightness ?: -1f
                        if (b in 0f..1f) b else {
                            val sys = android.provider.Settings.System.getInt(
                                context.contentResolver,
                                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                                128,
                            )
                            (sys / 255f).coerceIn(0.05f, 1f)
                        }
                    }.getOrDefault(0.5f)
                    val startVol = audioManager?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)?.toFloat() ?: 0f

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val dx = change.position.x - startX
                            val dy = change.position.y - startY

                            if (mode == 0) {
                                if (kotlin.math.abs(dx) < touchSlop && kotlin.math.abs(dy) < touchSlop) continue
                                mode = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                                    if (request.live.isEmpty() && started && errorText == null && duration > 0L) 1 else break
                                } else if (isLiveMulti && startX in (viewW * 0.18f)..(viewW * 0.82f)) {
                                    // 直播触屏：中间 64% 区域上下滑动直接换台（上滑下一台 / 下滑上一台），
                                    // 左右各留 18% 边缘仍可上下滑调亮度与音量；缓冲或报错时也可直接滑走换台。
                                    4
                                } else {
                                    if (!started || errorText != null) break
                                    if (startX < viewW / 2f) 2 else 3
                                }
                                if (mode == 1) {
                                    touchScrubbing = true
                                    touchScrubDeltaSec = 0
                                }
                            }

                            change.consume()
                            when (mode) {
                                1 -> {
                                    val spanMs = (duration / 8L).coerceIn(90_000L, 240_000L)
                                    val deltaMs = ((dx / viewW) * spanMs).toLong()
                                    scrubTargetMs = (startPosMs + deltaMs).coerceIn(0L, duration)
                                    touchScrubDeltaSec = ((scrubTargetMs - startPosMs) / 1000L).toInt()
                                    seekPreviewMs = scrubTargetMs
                                    position = scrubTargetMs
                                }
                                2 -> {
                                    val delta = (-dy / (viewH * 0.65f))
                                    val nextB = (startBrightness + delta).coerceIn(0.02f, 1f)
                                    activityWindow?.let { win ->
                                        val lp = win.attributes
                                        lp.screenBrightness = nextB
                                        win.attributes = lp
                                    }
                                    gestureHint = "亮度 ${(nextB * 100).toInt()}%"
                                }
                                3 -> {
                                    val delta = (-dy / (viewH * 0.65f)) * maxVol
                                    val nextVol = (startVol + delta).toInt().coerceIn(0, maxVol)
                                    audioManager?.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, nextVol, 0)
                                    val pct = (nextVol * 100 / maxVol).coerceIn(0, 100)
                                    gestureHint = if (nextVol == 0) "已静音" else "音量 $pct%"
                                }
                                4 -> {
                                    liveSwipeDy = dy
                                    val swipeDelta = LivePlayerInput.resolveSwipeDelta(dy, liveSwipeThresholdPx)
                                    val n = request.live.size
                                    if (swipeDelta != 0 && n > 0) {
                                        val previewIdx = ((liveIndex + swipeDelta) % n + n) % n
                                        val targetName = request.live[previewIdx].name
                                        gestureHint = if (swipeDelta > 0) {
                                            "↑ 松手切换下一台：$targetName"
                                        } else {
                                            "↓ 松手切换上一台：$targetName"
                                        }
                                    } else {
                                        gestureHint = if (dy < 0f) "↑ 继续上滑切下一台" else "↓ 继续下滑切上一台"
                                    }
                                }
                            }
                        }
                    } finally {
                        if (mode == 1) {
                            touchScrubbing = false
                            pendingRemoteSeekMs = null
                            position = scrubTargetMs
                            player.seekTo(scrubTargetMs)
                            seekPreviewMs = null
                            seekPreviewBitmap = null
                            seekPreviewLoading = false
                        } else if (mode == 2 || mode == 3) {
                            gestureHintTick++
                        } else if (mode == 4) {
                            val swipeDelta = LivePlayerInput.resolveSwipeDelta(liveSwipeDy, liveSwipeThresholdPx)
                            gestureHint = null
                            if (swipeDelta != 0) {
                                switchLiveChannel(swipeDelta)
                            }
                        }
                    }
                }
            }
    ) {
        // 读取字幕样式状态：任一配置改变都会让本 Composable 重组，
        // 从而重跑 AndroidView 的 update，把新样式应用到 SubtitleView。
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.textColor
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.fontSize
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.position
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.bgColor
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.bgAlpha
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.edge
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.font
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.view_player, null) as PlayerView)
                    .also { playerView = it }
            },
            update = { view ->
                if (view.player !== player) view.player = player
                view.resizeMode = resize.mode
                // 字幕外观：读取 SubtitleStylePrefs 的状态，配置一变 Compose 会重组本 lambda，
                // 样式即时应用到 Media3 自带的 SubtitleView（不碰字幕解析，兼容 VTT/SRT/内嵌）。
                applySubtitleStyle(view)
            },
        )

        // 弹幕叠加在视频之上、控件之下。支持 B 站 / A 站与红果短剧官方自带时间轴弹幕。
        if (started && errorText == null && activeDanmaku.isNotEmpty() && danmakuOn) {
            DanmakuOverlay(
                items = activeDanmaku,
                positionMs = position,
                playing = isPlaying,
                modifier = Modifier.fillMaxSize(),
                config = danmakuConfig,
            )
        }

        // 实时语音字幕直接叠在画面上（不弹窗）。样式与「字幕外观」共用同一套配置，
        // 开启后像外挂字幕一样跟随播放，手指上下拖动还能调位置。
        LiveCaptionLayer()

        // 起播前：全屏剧照 + 片名 + 实时起播诊断日志（节点 / 网速 / 耗时 / 换源建议）
        if (!started && errorText == null) {
            PreparingScreen(
                title = displayTitle,
                backdrop = displayBackdrop,
                kind = parseLabel ?: kind,
                lineName = lines.getOrNull(lineIndex)?.name.orEmpty(),
                targetUrl = currentUrl,
                netSpeedText = netText,
                retried = retried,
            )
        }

        errorText?.let { msg ->
            // 失败页要有一个**看得见**的出口：以前只有一句"按返回键退出"，
            // 遥控器没电/在触屏电视上/用户误按到别处时会被困在这一页。
            // 实体返回键的行为完全不变（见上面的 BackHandler），这里只是多一个按钮。
            val errorFocus = remember { FocusRequester() }
            LaunchedEffect(msg) {
                // 失败页是全屏的，底下不该再压着选集/线路浮层：
                // 留着的话第一次按返回只会把那个看不见的浮层关掉，用户以为"返回键失灵"。
                overlay = null
                kotlinx.coroutines.delay(80)
                runCatching { errorFocus.requestFocus() }
            }
            Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("播放失败", color = Palette.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(msg, color = Palette.TextMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(14.dp))
                    Text("已自动尝试 ${retried} 条备用线路", color = Palette.TextMuted, fontSize = 12.sp)
                    // 网络自检：只在「系统 DNS 被本机 hosts 污染」这种环境问题上出声。
                    // 解析正常时什么都不显示——不给每条失败都塞一段猜测，那只会干扰判断。
                    // 这一步要发 DNS 查询，必须放 IO 线程，别卡住失败页。
                    var dnsHint by remember(msg) { mutableStateOf<String?>(null) }
                    LaunchedEffect(msg) {
                        // 失败先落进诊断时间线：现场的人只要导出日志，就能看到"哪条地址、什么错"
                        com.aiotvlauncher.data.diag.DiagLog.error(
                            "player", "播放失败：$msg url=$currentUrl",
                        )
                        dnsHint = com.aiotvlauncher.data.net.PlaybackDnsProbe.hint(currentUrl, lastHttpStatus)
                    }
                    dnsHint?.let { hint ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            hint,
                            color = Palette.Warm,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                    // 加密内容要单独说明，否则用户只会看到「容器损坏」这种无意义代码。
                    // 这类失败不是网络问题，换线路也没用，得把原因讲清楚。
                    if (request.drmKeyHex != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "本集是 DRM 加密内容：已按源方密钥尝试解码，播放内核仍拒绝。\n" +
                                "可以换一个清晰度或换一集试试；这类内容通常需要登录态授权。",
                            color = Palette.Warm,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    FocusableTile(
                        modifier = Modifier.focusRequester(errorFocus),
                        corner = 14.dp,
                        focusedScale = 1.05f,
                        baseColor = Palette.TextPrimary,
                        focusedColor = Palette.TextPrimary,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            // 和返回键同一条路径：先关掉叠在上面的面板，再退出播放器
                            if (overlay != null) overlay = null else onClose()
                        },
                    ) {
                        Text(
                            "‹ 返回",
                            color = Palette.Ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 26.dp, vertical = 11.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "遥控器返回键同样可用；想在选集里换线路也可以先返回",
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
        }

        // 右上角叠加信息。条件显示 = 跟着控件走，观影时完全消失
        val osdWithControls = controlsVisible && started && errorText == null
        val showClock = osdVisible(PlayerPrefs.clock, osdWithControls)
        val showNet = osdVisible(PlayerPrefs.netSpeed, osdWithControls)
        val showRes = osdVisible(PlayerPrefs.resolution, osdWithControls) && videoWidth > 0

        if (started && (showClock || showNet || showRes)) {
            Row(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 22.dp, end = 30.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showClock) OsdText(clockText)
                if (showNet) OsdText(netText)
                if (showRes) OsdText("$videoWidth×$videoHeight")
            }
        }

        // 弹幕快捷按钮只在 B 站 / A 站 / 红果短剧或有弹幕且控件可见时出现，观影时自动隐藏
        val showDanmakuQuick = request.kind == com.aiotvlauncher.data.db.MediaKind.BILI ||
            request.kind == com.aiotvlauncher.data.db.MediaKind.ACFUN ||
            queue?.supportsDanmaku == true ||
            activeDanmaku.isNotEmpty()
        if (controlsVisible && started && errorText == null && showDanmakuQuick) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 30.dp, top = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                com.aiotvlauncher.feature.media.SmallButton(
                    if (danmakuOn) "弹幕 开" else "弹幕 关"
                ) {
                    danmakuOn = !danmakuOn
                    when (request.kind) {
                        com.aiotvlauncher.data.db.MediaKind.BILI ->
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuEnabled(danmakuOn)
                        com.aiotvlauncher.data.db.MediaKind.ACFUN ->
                            com.aiotvlauncher.data.acfun.AcFunSettings.setDanmaku(danmakuOn)
                        com.aiotvlauncher.data.db.MediaKind.DRAMA ->
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.setEnabled(context, danmakuOn)
                        else -> Unit
                    }
                }
                com.aiotvlauncher.feature.media.SmallButton("弹幕参数") {
                    overlay = Overlay.Danmaku
                }
            }
        }

        // ═════════ 连播相关 UI ═════════

        // 切集提示：顶部一行"第 3 集"，2.2 秒自动消失。
        // 这是"切集不是黑屏"的关键视觉锚点——画面即使有 200ms 过渡，用户也知道发生了什么。
        switchHint?.let { hint ->
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 26.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 18.dp, vertical = 8.dp)
            ) {
                Text(hint, color = Palette.TextPrimary, fontSize = 14.sp)
            }
        }

        // 预加载提示：移到左上角、小字、无背景框。
        //
        // 原来放在底部中央 + 半透明黑底，正好压在画面主体的下三分之一——
        // 用户截图里那块"正在准备第9集"的方块就是最刺眼的东西。
        // 现在改成左上角的角标文字：位置固定不跳（不受控件显隐影响），
        // 无底色所以不遮挡画面，字号降到 11 并压到 OSD 时钟下方一行。
        if (PlayerPrefs.showPreloadHint) {
            (preloadState as? PreloadState.Loading)?.let { st ->
                Text(
                    "正在准备第 ${st.index + 1} 集…",
                    color = Color(0xB3FFFFFF),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 26.dp, top = 52.dp),
                )
            }
        }

        // 播完之后的收尾：关掉连播 / 已是最后一集 / 后面几集全挂
        if (showNextPrompt && errorText == null) {
            NextUpCard(
                episodeLabel = if (hasNext) {
                    runCatching { queue?.titleOf(episodeIndex + 1) }.getOrNull() ?: "下一集"
                } else null,
                canPlayNext = hasNext,
                onNext = {
                    showNextPrompt = false
                    if (queue != null) switchTo(episodeIndex + 1, auto = false)
                    else if (episodeIndex + 1 < episodes.size) episodeIndex += 1
                },
                onClose = onClose,
            )
        }

        // 触屏左右滑动进度时的居中实时预览帧卡片（复用预读缓存秒出图）
        if (touchScrubbing && seekPreviewMs != null && duration > 0L && errorText == null && overlay == null) {
            val previewPos = seekPreviewMs ?: position
            val deltaSign = if (touchScrubDeltaSec >= 0) "+${touchScrubDeltaSec}s" else "${touchScrubDeltaSec}s"
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xE0101218))
                    .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(14.dp))
                    .padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                seekPreviewBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 216.dp, height = 122.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    "${formatTime(previewPos)} / ${formatTime(duration)}  ($deltaSign)",
                    color = Palette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // 触屏手势轻量提示胶囊（双击快进/暂停、长按 2x 倍速、亮度、音量、直播上下滑换台预览）
        gestureHint?.takeIf { !touchScrubbing && overlay == null }?.let { tip ->
            Box(
                modifier = Modifier
                    .align(if (longPressBoostActive) Alignment.TopCenter else Alignment.Center)
                    .padding(top = if (longPressBoostActive) 30.dp else 0.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xD0101218))
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            ) {
                Text(
                    tip,
                    color = Palette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // 播放中缓冲指示胶囊：持续缓冲 ≥1s 时居中轻展示真实播放网速与已缓冲秒数；
        // 超过 8s 且存在备用线路时提示一键按 ↑ / 菜单键切换更快源。
        if (started && buffering && errorText == null && bufferingElapsedSec >= 1 && overlay == null) {
            val bufferedAheadSec = ((bufferedPosition - position).coerceAtLeast(0L) / 1000L).toInt()
            val speedLabel = netText.ifBlank { "测速中" }
            val prefetchTag = if (activePrefetchCount > 1 && kind == "HLS") " · ${activePrefetchCount}路预读" else ""
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xC8101218))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "缓冲中 · $speedLabel · 已缓 ${bufferedAheadSec}s$prefetchTag",
                    color = Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (bufferingElapsedSec >= 8 && lines.size > 1) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (request.live.isNotEmpty()) {
                            "当前线路偏慢，按 → 切换线路或 ↑/↓ 换台"
                        } else {
                            "当前线路偏慢，按 ↑ 或菜单键可切换更快线路"
                        },
                        color = Palette.Accent,
                        fontSize = 11.sp,
                    )
                }
            }
        }

        // 「再按一次返回退出」提示：控制条收起后仍要显示，所以独立于控制条
        exitHint?.let { text ->
            Text(
                text,
                color = Palette.TextPrimary,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xCC101014))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }

        if (controlsVisible && errorText == null && started) {
            PlayerControls(
                modifier = Modifier.align(Alignment.BottomCenter),
                title = displayTitle,
                overview = request.overview,
                lineName = lineName,
                kind = kind,
                episodeName = episodeName,
                position = position,
                duration = duration,
                bufferedPosition = bufferedPosition,
                prefetchCount = activePrefetchCount,
                controls = controls,
                rowFocused = rowFocused,
                focusedIndex = buttonIndex,
                buffering = buffering,
                previewMs = seekPreviewMs,
                previewBitmap = seekPreviewBitmap,
                previewLoading = seekPreviewLoading,
                onScrubPreview = { ms ->
                    noteControlsAction()
                    seekPreviewMs = ms
                    if (ms == null) seekPreviewBitmap = null
                },
                onRowClick = { index ->
                    // 这里是**指针点击**按钮（遥控器确认键走 onKeyEvent，不经过这里）。
                    // 旧实现把 rowFocused 置 true，触摸设备没有「上键退出按钮行」，
                    // 残留后自动隐藏条件 !rowFocused 恒不成立 —— 这正是「本地用遥控器
                    // 测正常、真机点过按钮后控制条再也不隐藏」的成因。
                    buttonIndex = index
                    noteControlsAction()
                    controls[index].onClick()
                },
                onSeek = { fraction ->
                    // 拖/点进度条属于交互，刷新计时，避免拖到一半控制条消失
                    noteControlsAction()
                    if (duration > 0) {
                        val target = (duration * fraction).toLong()
                        position = target
                        player.seekTo(target)
                        seekPreviewMs = target
                        seekPreviewAutoHideTick++
                    }
                },
            )
        }

        when (overlay) {
            Overlay.Episodes -> EpisodeOverlay(
                title = displayTitle,
                lines = lines,
                lineIndex = lineIndex,
                episodeIndex = episodeIndex,
                firstFocus = overlayFocus,
                // 连播模式：集名来自队列，否则网格里只会有当前这一集
                episodeTitles = queue?.let { q ->
                    (0 until q.count).map { runCatching { q.titleOf(it) }.getOrDefault("第 ${it + 1} 集") }
                },
                onDismiss = { overlay = null },
                onLine = { idx ->
                    if (idx != lineIndex && idx in lines.indices) {
                        val keepPos = player.currentPosition.coerceAtLeast(0L)
                        val wasPlaying = player.playWhenReady
                        lineIndex = idx
                        // 普通影视切源保留当前集号与播放进度；连播模式每条 line 对应清晰度，集号也不归零
                        if (queue == null) {
                            val targetMax = (lines[idx].episodes.size - 1).coerceAtLeast(0)
                            episodeIndex = episodeIndex.coerceIn(0, targetMax)
                        }
                        if (request.live.isEmpty() && keepPos > 3_000L) {
                            pendingSeek = keepPos
                            pendingPlay = wasPlaying
                        }
                        switchHint = "已切换：${lines[idx].name}"
                        // 电影（单集）切源后直接收起面板回到全屏播放
                        if (queue == null && lines[idx].episodes.size <= 1) {
                            overlay = null
                        }
                    } else if (queue == null && lines.getOrNull(idx)?.episodes?.size ?: 0 <= 1) {
                        overlay = null
                    }
                },
                onEpisode = { idx ->
                    overlay = null
                    if (queue != null) {
                        // 连播模式必须走 switchTo：它要先把那一集的地址解析出来
                        if (idx != episodeIndex) switchTo(idx, auto = false)
                    } else {
                        episodeIndex = idx
                    }
                },
            )

            Overlay.LiveChannels -> LiveChannelsOverlay(
                channels = request.live,
                currentIndex = liveIndex,
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
                onPick = { idx ->
                    overlay = null
                    if (idx != liveIndex) switchLiveChannelTo(idx)
                },
            )

            Overlay.Seasons -> SeasonOverlay(
                currentTitle = displayTitle,
                options = seasonOptions,
                loading = seasonLoading,
                error = seasonError,
                switching = seasonSwitching,
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
                onPick = { switchSeason(it) },
            )

            Overlay.Quality -> QualityOverlay(
                current = qualityLabel,
                options = qualityOptions,
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
                onPick = { q ->
                    overlay = null
                    switchQuality(q)
                },
            )

            Overlay.Audio -> TrackOverlay(
                title = "音轨",
                options = player.currentTracks.trackOptions(C.TRACK_TYPE_AUDIO),
                isSubtitle = false,
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
                onDisable = {},
                onPick = { option ->
                    player.currentTracks.overrideFor(option)?.let { ov ->
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .setOverrideForType(ov)
                            .build()
                    }
                    overlay = null
                },
            )

            Overlay.Subtitle -> TrackOverlay(
                title = "字幕",
                options = player.currentTracks.trackOptions(C.TRACK_TYPE_TEXT),
                isSubtitle = true,
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
                onDisable = {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    overlay = null
                },
                onPick = { option ->
                    player.currentTracks.overrideFor(option)?.let { ov ->
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(ov)
                            .build()
                    }
                    overlay = null
                },
            )

            Overlay.SubtitleStyle -> SubtitleStyleOverlay(
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
            )

            Overlay.Danmaku -> DanmakuSettingsOverlay(
                enabled = danmakuOn,
                config = danmakuConfig,
                hasDanmaku = activeDanmaku.isNotEmpty(),
                isBili = request.kind == com.aiotvlauncher.data.db.MediaKind.BILI,
                firstFocus = overlayFocus,
                onToggleEnabled = { on ->
                    danmakuOn = on
                    when (request.kind) {
                        com.aiotvlauncher.data.db.MediaKind.BILI ->
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuEnabled(on)
                        com.aiotvlauncher.data.db.MediaKind.ACFUN ->
                            com.aiotvlauncher.data.acfun.AcFunSettings.setDanmaku(on)
                        com.aiotvlauncher.data.db.MediaKind.DRAMA ->
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.setEnabled(context, on)
                        else -> Unit
                    }
                },
                onConfigChange = { next ->
                    danmakuConfig = next
                    when (request.kind) {
                        com.aiotvlauncher.data.db.MediaKind.BILI -> {
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuFontScale(next.fontScale)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuOpacity(next.opacity)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuLanes(next.lanes)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuSpeed(next.durationMs.toInt())
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuArea(next.area)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuTop(next.showTop)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuBottom(next.showBottom)
                            com.aiotvlauncher.data.bili.BiliSettings.changeDanmakuBlockColorful(next.blockColorful)
                        }
                        com.aiotvlauncher.data.db.MediaKind.ACFUN -> {
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuSize((next.fontScale * 25f).toInt())
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuOpacity(next.opacity)
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuLanes(next.lanes)
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuSpeed(next.durationMs.toInt())
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuArea(next.area)
                            com.aiotvlauncher.data.acfun.AcFunSettings.changeDanmakuBlockColorful(next.blockColorful)
                        }
                        com.aiotvlauncher.data.db.MediaKind.DRAMA -> {
                            com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.saveConfig(context, next)
                        }
                        else -> Unit
                    }
                },
                onDismiss = { overlay = null },
            )


            Overlay.MediaInfo -> MediaInfoOverlay(
                info = MediaInfo(
                    lineName = lineName,
                    kind = kind,
                    videoWidth = videoWidth,
                    videoHeight = videoHeight,
                    videoCodec = player.currentTracks.videoFormatOf()?.codecs,
                    frameRate = player.currentTracks.videoFormatOf()?.frameRate ?: 0f,
                    bitrate = player.currentTracks.videoFormatOf()?.bitrate ?: 0,
                    audioCodec = player.currentTracks.audioFormatOf()?.codecs,
                    channelCount = player.currentTracks.audioFormatOf()?.channelCount ?: 0,
                    position = position,
                    duration = duration,
                    bufferedPosition = player.bufferedPosition.coerceAtLeast(0),
                    speed = player.playbackParameters.speed,
                ),
                firstFocus = overlayFocus,
                onDismiss = { overlay = null },
            )

            null -> Unit
        }
    }
}

/** 起播等待页：整屏剧照压暗，中间展示片名与实时起播诊断（节点 / 网速 / 耗时 / 换源建议）。 */
@Composable
private fun PreparingScreen(
    title: String,
    backdrop: String?,
    kind: String,
    lineName: String = "",
    targetUrl: String = "",
    netSpeedText: String = "",
    retried: Int = 0,
) {
    var elapsedSec by remember(targetUrl, lineName) { mutableIntStateOf(0) }
    LaunchedEffect(targetUrl, lineName) {
        elapsedSec = 0
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            elapsedSec++
        }
    }
    val host = remember(targetUrl) {
        runCatching { java.net.URI(targetUrl).host.orEmpty() }.getOrDefault("")
            .ifBlank { if (targetUrl.startsWith("http://127.0.0.1")) "本机代理" else "" }
    }
    val stageLine = when {
        kind.contains("解析") || kind.contains("取流") || kind.contains("解密") ->
            "正在 $kind…（已耗时 ${elapsedSec}s）"
        targetUrl.isBlank() ->
            "正在获取播放线路地址…（已耗时 ${elapsedSec}s）"
        elapsedSec <= 2 ->
            "正在连接资源节点${if (host.isNotBlank()) "（$host）" else ""}…"
        else ->
            "正在缓冲首帧${if (netSpeedText.isNotBlank()) " · 实时网速 $netSpeedText" else ""} · 已等待 ${elapsedSec}s"
    }
    val diagHint = when {
        elapsedSec >= 8 ->
            "等待较久（${elapsedSec}s），该资源站可能响应超时或节点拥堵，建议按 ↓ 键切换其他线路或返回换源"
        elapsedSec >= 4 && (netSpeedText.isBlank() || netSpeedText.startsWith("0") || (netSpeedText.endsWith("B/s") && !netSpeedText.contains("MB") && !netSpeedText.contains("KB"))) ->
            "当前几乎无下行流量，可能是资源站连接缓慢或网络受限，可按 ↓ 键尝试其他线路"
        elapsedSec >= 4 ->
            "正在持续拉取首包数据，若片源码率较高请稍候，也可按 ↓ 键切线路"
        else -> null
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (backdrop != null) {
            AsyncImage(
                model = coil.request.ImageRequest.Builder(LocalContext.current)
                    .data(backdrop)
                    .size(1280, 720)
                    .build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(3.dp),
            )
        }
        Box(Modifier.fillMaxSize().background(Color(0xAA000000)))
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                title,
                color = Palette.TextPrimary,
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 20.dp),
            )
            Spacer(Modifier.height(14.dp))
            val meta = buildList {
                add("播放 · $kind")
                if (lineName.isNotBlank()) add("线路：$lineName")
                if (retried > 0) add("已自动重试 $retried 次")
            }.joinToString(" · ")
            Text(meta, color = Palette.TextSecondary, fontSize = 13.sp)
            Spacer(Modifier.height(18.dp))
            Text(stageLine, color = Palette.TextPrimary.copy(alpha = 0.88f), fontSize = 13.sp)
            if (diagHint != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    diagHint,
                    color = Palette.Warm,
                    fontSize = 12.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.widthIn(max = 600.dp),
                )
            }
        }
    }
}

/** 底部控制区：片名 / 线路 / 简介 / 进度 / 按钮行。 */
/**
 * 上报播放进度（飞牛 `/play/record`）。
 *
 * 放在文件末尾而不是 PlayerOsd 里：它依赖 `player` 实例，属于「副作用」，
 * OSD 那层只负责画。
 */
private suspend fun reportProgress(
    posMs: Long,
    durMs: Long,
    report: PlaybackReport,
) {
    if (durMs <= 0L || posMs <= 0L) return
    runCatching {
        if (report.fnosSignPath != null) {
            com.aiotvlauncher.data.providers.FnOsProvider.reportPlayback(
                report = report,
                posSec = posMs / 1000L,
                durSec = durMs / 1000L,
            )
            return@runCatching
        }
        val body = JSONObject().apply {
            put("item_id", report.itemId)
            put("position", (posMs / 1000L).toInt())
            put("duration", (durMs / 1000L).toInt())
        }
        report.episodeId?.let { body.put("episode_id", it) }
        Http.postJson(report.url, body.toString(), report.headers)
    }
}

// ───────────── 轨道相关的小工具（副作用留在本文件，浮层只画） ─────────────
/** 把 ExoPlayer 的 currentTracks 抽成浮层能直接渲染的选项列表。 */
private fun androidx.media3.common.Tracks.trackOptions(type: Int): List<TrackOption> = buildList {
    groups.forEachIndexed { groupIndex, group ->
        if (group.type != type) return@forEachIndexed
        for (i in 0 until group.length) {
            val format = group.mediaTrackGroup.getFormat(i)
            add(
                TrackOption(
                    label = format.label ?: format.language ?: "轨道 ${size + 1}",
                    groupIndex = groupIndex,
                    trackIndex = i,
                )
            )
        }
    }
}

/** 用选项里的原始索引重建 TrackSelectionOverride。 */
private fun androidx.media3.common.Tracks.overrideFor(
    option: TrackOption,
): androidx.media3.common.TrackSelectionOverride? {
    // 轨道可能在浮层打开后被换线换掉，找不到就返回 null，调用方跳过 override
    val group = groups.getOrNull(option.groupIndex) ?: return null
    return androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, option.trackIndex)
}

private fun androidx.media3.common.Tracks.videoFormatOf(): androidx.media3.common.Format? =
    groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
        ?.takeIf { it.length > 0 }?.mediaTrackGroup?.getFormat(0)

private fun androidx.media3.common.Tracks.audioFormatOf(): androidx.media3.common.Format? =
    groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }
        ?.takeIf { it.length > 0 }?.mediaTrackGroup?.getFormat(0)

/**
 * 本地进度落库。
 *
 * 与飞牛 `/play/record` 的区别：这条完全不依赖外部服务，纯本地，
 * 所以离线/采集站片源也能续播。写失败只打日志，不影响播放。
 */
private suspend fun saveLocalProgress(
    posMs: Long,
    durMs: Long,
    request: PlaybackHub.Request,
    id: String,
    lines: List<com.aiotvlauncher.data.tvbox.CmsApi.Line>,
    lineIndex: Int,
    episodeIndex: Int,
    /** 集名。连播模式下由队列提供——lines 里只有当前这一集，按下标取会越界。 */
    episodeNameOverride: String? = null,
) {
    if (durMs <= 0L || posMs <= 0L) return
    com.aiotvlauncher.data.db.LibraryStore.saveProgress(
        itemId = id,
        kind = request.kind,
        title = request.title,
        poster = request.backdrop,
        lineIndex = lineIndex,
        lineName = lines.getOrNull(lineIndex)?.name,
        episodeIndex = episodeIndex,
        episodeName = episodeNameOverride
            ?: lines.getOrNull(lineIndex)?.episodes?.getOrNull(episodeIndex)?.name,
        positionMs = posMs,
        durationMs = durMs,
    )
}


/**
 * 播完一集后的收尾卡片。
 *
 * 三种情况复用同一张卡：
 * - 关了自动连播 → 「下一集」按钮，用户点才走
 * - 已经是最后一集 → 只显示「已看完全部」，给个退出出口
 * - 自动连播连续失败 → 同第一张，但文案不同
 *
 * 为什么不自动倒计时跳下一集：用户关了连播就是不想被带走，
 * 这时候替她数秒等于没关。
 */
@Composable
private fun NextUpCard(
    episodeLabel: String?,
    canPlayNext: Boolean,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Box(
        Modifier.fillMaxSize().background(Color(0xB3000000)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (canPlayNext) "这一集看完了" else "已看完最后一集",
                color = Palette.TextPrimary,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (episodeLabel != null) {
                Spacer(Modifier.height(8.dp))
                Text("下一集：$episodeLabel", color = Palette.TextSecondary, fontSize = 13.sp)
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (canPlayNext) {
                    FocusableTile(
                        modifier = Modifier.focusRequester(focus),
                        corner = 18.dp,
                        focusedScale = 1.04f,
                        baseColor = Palette.TextPrimary,
                        focusedColor = Palette.TextPrimary,
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = onNext,
                    ) {
                        Text(
                            "▶\uFE0E  播放下一集",
                            color = Palette.Ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                        )
                    }
                }
                FocusableTile(
                    modifier = if (canPlayNext) Modifier else Modifier.focusRequester(focus),
                    corner = 18.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x26FFFFFF),
                    focusedColor = Color(0x3DFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = onClose,
                ) {
                    Text(
                        if (canPlayNext) "退出" else "返回选集",
                        color = Palette.TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

/**
 * 预加载状态。UI 只关心两件事：要不要显示"正在准备下一集"、下一集好了没。
 */
internal sealed interface PreloadState {
    data object Idle : PreloadState
    data class Loading(val index: Int) : PreloadState
    data class Ready(val index: Int) : PreloadState
    data class Failed(val index: Int) : PreloadState
}

/**
 * 把 "00112233...eeff" 解析成 16 字节密钥。
 *
 * 长度为奇数、含非 hex 字符、长度不是 16 字节时返回 null——
 * 上层据此退回普通播放，而不是构造一个错误的 DRM 会话让播放器崩在 native 层。
 */
private fun parseHexKey(hex: String): ByteArray? {
    val clean = hex.trim().removePrefix("0x").removePrefix("0X")
    if (clean.length != 32 || clean.length % 2 != 0) return null
    return runCatching {
        ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }.getOrNull()
}
