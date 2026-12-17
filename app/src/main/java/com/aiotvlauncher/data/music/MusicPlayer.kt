package com.aiotvlauncher.data.music

import android.content.Context
import android.net.Uri
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.data.providers.MusicSource
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.providers.ResolvedMusicStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 洛雪脚本音源短期熔断器：
 * 某些第三方脚本后端长期宕机或超时（如免费公益站失效），若每次切歌都重新等待 8~10 秒，
 * 会让人感觉播放器“卡死”。连续失败达到阈值后冷却 10 分钟，期间直接跳过主源进入快速备选竞速；
 * 用户主动切换音源或熔断到期后自动恢复。
 */
internal object MusicSourceCooldown {
    private const val FAIL_THRESHOLD = 2
    private const val COOLDOWN_MS = 10 * 60_000L

    private val failCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val cooledUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isCooled(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = cooledUntil[key] ?: return false
        if (nowMs >= until) {
            cooledUntil.remove(key)
            failCounts.remove(key)
            return false
        }
        return true
    }

    fun recordSuccess(key: String) {
        failCounts.remove(key)
        cooledUntil.remove(key)
    }

    fun recordFailure(key: String, nowMs: Long = System.currentTimeMillis(), immediate: Boolean = false) {
        val next = if (immediate) FAIL_THRESHOLD else (failCounts[key] ?: 0) + 1
        failCounts[key] = next
        if (next >= FAIL_THRESHOLD) {
            cooledUntil[key] = nowMs + COOLDOWN_MS
        }
    }

    fun clear(key: String? = null) {
        if (key == null) {
            failCounts.clear()
            cooledUntil.clear()
        } else {
            failCounts.remove(key)
            cooledUntil.remove(key)
        }
    }
}

/** 播放模式。电视上没有"单曲循环按钮"的习惯位置，做成一个按钮循环切换三种状态。 */
enum class RepeatMode(val label: String) {
    ALL("列表循环"),
    ONE("单曲循环"),
    OFF("顺序播放"),
}

/**
 * 音乐播放器。
 *
 * ## 为什么不用 ExoPlayer 的 ConcatenatingMediaSource 一次性塞整个队列
 * 音乐源的播放地址**有时效**（洛雪 API 返回的 URL 带签名，约 20 分钟过期；
 * 网易云直连也是临时地址）。如果起播时就把 200 首的地址全解析出来，
 * 播到第 30 首时前面的地址早就失效了。所以这里刻意做"单曲播放 + 手动队列"：
 * 换歌时现解析当前这一首。代价是切歌多一次网络往返（通常 200–400ms），
 * 换来的是长时间连续播放不会中途全挂。
 *
 * ## 状态全部是 Compose State
 * UI 只读 [current]/[positionMs]/[playing] 这些字段，不持有 player 引用，
 * 这样播放页和底部迷你条不需要互相传状态，也不会因为重组丢失引用。
 */
object MusicPlayer {

    private const val TAG = "MusicPlayer"
    private const val PREF = "nexttv_music"
    private const val K_VOLUME = "volume"
    private const val K_REPEAT = "repeat"

    /** 与各音乐源取流接口保持一致：部分 CDN 没有浏览器 UA 会直接拒绝。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    private var player: ExoPlayer? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var ticker: Job? = null
    private var loadJob: Job? = null
    private var sleepJob: Job? = null
    private var appContext: Context? = null

    var queue by mutableStateOf<List<MusicTrack>>(emptyList())
        private set
    var index by mutableStateOf(0)
        private set
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var positionMs by mutableStateOf(0L)
        private set
    var durationMs by mutableStateOf(0L)
        private set
    var volume by mutableStateOf(0.85f)
        private set
    var repeatMode by mutableStateOf(RepeatMode.ALL)
        private set
    var shuffle by mutableStateOf(false)
        private set
    /** 固定随机播放顺序表：开启随机后「下一首/上一首」严格沿此顺序走，队列面板也按此真实顺序展示。 */
    private var shuffleOrder: List<Int> = emptyList()
    var lyric by mutableStateOf<List<LyricLine>>(emptyList())
        private set
    var coverUrl by mutableStateOf<String?>(null)
        private set
    /** 顶部提示（取不到地址、歌词为空之类的短暂信息）。 */
    var message by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    /** 当前正在播放的实际音质 / 来源标签（如 `B站 192K`、`Hi-Res FLAC`）。 */
    var activeStreamLabel by mutableStateOf<String?>(null)
        private set
    /** 播放倍速（0.75x ~ 1.5x）。 */
    var playbackSpeed by mutableStateOf(1.0f)
        private set
    /** 睡眠定时剩余秒数（0 表示未开启）。 */
    var sleepRemainingSec by mutableStateOf(0)
        private set
    /** 是否开启「播完当前歌曲后停止」。 */
    var sleepAfterCurrent by mutableStateOf(false)
        private set

    private val fallbackTriedIds = mutableSetOf<String>()

    val current: MusicTrack? get() = queue.getOrNull(index)
    val hasNext: Boolean get() = queue.size > 1
    val hasPrev: Boolean get() = queue.size > 1

    // ───────────────────── 初始化 ─────────────────────

    /**
     * 读偏好，**不创建播放器**。
     *
     * 5.7.13 之前这里会 `ensurePlayer()` + `player?.volume = ...`：等于冷启动就 new 一个
     * ExoPlayer（几十 MB、还要注册音频焦点、起音轨渲染器），而且 Media3 的 `Player`
     * **只能在主线程访问**，一旦 init 被挪到 IO 线程（启动优化的正常做法）就直接抛
     * `IllegalStateException: Player is accessed on the wrong thread` —— 首帧刚出就闪退。
     *
     * 现在 init 只剩读 SharedPreferences（任何线程都安全），播放器在真正播放那一刻
     * 由 [ensurePlayer] 创建 —— 顺带省掉"从不听歌的用户"的这部分内存与启动开销。
     * 音量/循环模式在 [ensurePlayer] 里会重新套到播放器上，不会丢。
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        volume = p.getFloat(K_VOLUME, 0.85f).coerceIn(0f, 1f)
        repeatMode = runCatching { RepeatMode.valueOf(p.getString(K_REPEAT, "")!!) }
            .getOrDefault(RepeatMode.ALL)
    }

    private fun buildMediaSource(url: String, headers: Map<String, String>): MediaSource {
        val ctx = appContext ?: error("MusicPlayer 未初始化")
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: UA
        val extra = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val httpFactory = OkHttpDataSource.Factory(PlaybackHttp.client)
            .setUserAgent(ua)
        if (extra.isNotEmpty()) httpFactory.setDefaultRequestProperties(extra)
        val dataSource = DefaultDataSource.Factory(ctx, httpFactory)
        return DefaultMediaSourceFactory(dataSource).createMediaSource(MediaItem.fromUri(url))
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val ctx = appContext ?: error("MusicPlayer 未初始化")
        val httpFactory = OkHttpDataSource.Factory(PlaybackHttp.client)
            .setUserAgent(UA)
        val dataSource = DefaultDataSource.Factory(ctx, httpFactory)
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            // 音乐专用低内存深缓冲（320K 音频 15 秒仅约 600KB），起播快且彻底消除网络波动导致的播放卡顿
            .setBufferDurationsMs(15_000, 60_000, 600, 1_500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val p = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setLoadControl(loadControl)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true, // 处理音频焦点：来电/别的 App 播放时自动让出
                )
                // 拔耳机 / HDMI 断流时暂停，而不是继续空跑
                setHandleAudioBecomingNoisy(true)
                volume = this@MusicPlayer.volume
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        playing = isPlaying
                        if (isPlaying) startTicker()
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        buffering = state == Player.STATE_BUFFERING
                        when (state) {
                            Player.STATE_READY -> {
                                val d = duration
                                if (d != C.TIME_UNSET && d > 0) durationMs = d
                            }
                            Player.STATE_ENDED -> onTrackEnded()
                            else -> Unit
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val track = current
                        val name = track?.title.orEmpty()
                        Log.w(TAG, "播放失败「$name」：${error.errorCodeName} ${error.message}")
                        // 播放中途流异常（如 CDN 403/断流）：优先切换其他真实音乐源重播，绝不私自切回 B 站放视频
                        if (track != null && fallbackTriedIds.add(track.id)) {
                            scope.launch {
                                val alt = resolveNextRealMusicSource(track, excludeKey = sourceFor(track).key)
                                if (alt != null && current?.id == track.id) {
                                    message = "原线路波动，已切换 ${alt.second.label} 续播"
                                    startPlayback(alt.first, track, alt.second, fetchMeta = false)
                                    return@launch
                                }
                                markFailedAndSkip(track, "「$name」播放失败（${error.errorCodeName}），已跳过")
                            }
                            return
                        }
                        markFailedAndSkip(track, "「$name」播放失败（${error.errorCodeName}），已跳过")
                    }
                })
        }
        player = p
        return p
    }

    private fun markFailedAndSkip(track: MusicTrack?, notice: String) {
        message = notice
        track?.id?.let { failedIds += it }
        loading = false
        if (failedIds.size >= queue.size) {
            playing = false
            return
        }
        scope.launch {
            delay(650)
            next(auto = true)
        }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                player?.let { p ->
                    if (p.isPlaying) {
                        positionMs = p.currentPosition.coerceAtLeast(0)
                        val d = p.duration
                        if (d != C.TIME_UNSET && d > 0) durationMs = d
                    }
                }
                delay(400)
            }
        }
    }

    // ───────────────────── 队列控制 ─────────────────────

    /**
     * 用一份列表替换队列并从 [startIndex] 开始播。
     * 列表与队列是「同一批歌、同一顺序」时只切歌，不重建队列——
     * 否则从搜索结果点第 3 首，会把用户之前攒的播放列表冲掉。
     */
    fun play(list: List<MusicTrack>, startIndex: Int = 0) {
        if (list.isEmpty()) return
        failedIds.clear()
        fallbackTriedIds.clear()
        message = null
        val sameQueue = list.size == queue.size &&
            list.indices.all { list[it].id == queue[it].id }
        if (!sameQueue) queue = list
        val i = startIndex.coerceIn(0, queue.lastIndex)
        if (shuffle) rebuildShuffleOrder(anchorIndex = i) else shuffleOrder = emptyList()
        load(i)
    }

    fun playAt(i: Int) {
        failedIds.clear()
        fallbackTriedIds.clear()
        message = null
        if (i in queue.indices) load(i)
    }

    fun toggle() {
        val p = player ?: return
        if (current == null) return
        if (p.isPlaying) p.pause() else p.play()
    }

    /** 追加到队尾；队列为空时直接开始播。 */
    fun enqueue(track: MusicTrack) {
        if (queue.any { it.id == track.id }) return
        queue = queue + track
    }

    /** 插到当前曲目后面（"下一首播放"）。 */
    fun playNext(track: MusicTrack) {
        val list = queue.toMutableList()
        list.add((index + 1).coerceAtMost(list.size), track)
        queue = list
    }

    fun removeAt(i: Int) {
        if (i !in queue.indices) return
        val wasCurrent = i == index
        queue = queue.filterIndexed { idx, _ -> idx != i }
        when {
            queue.isEmpty() -> stop()
            wasCurrent -> load(index.coerceAtMost(queue.lastIndex))
            i < index -> index -= 1
        }
    }

    fun clearQueue() {
        queue = emptyList()
        stop()
    }

    fun next(auto: Boolean = false) {
        if (queue.isEmpty()) return
        if (queue.size == 1) {
            if (auto) {
                player?.seekTo(0)
                player?.play()
            } else {
                load(0)
            }
            return
        }
        val nextIndex = when {
            shuffle -> nextInShuffleOrder(auto)
            index < queue.lastIndex -> index + 1
            repeatMode == RepeatMode.OFF && auto -> {
                // 顺序播放到底：停在最后一首的结尾，不回第一首
                player?.pause()
                message = "播放列表已结束"
                return
            }
            else -> 0
        }
        if (nextIndex < 0) return
        load(nextIndex)
    }

    /** 按键"上一首"：播了 3 秒以上先回到本曲开头，这是音乐播放器的通用手感。 */
    fun prev() {
        if (queue.isEmpty()) return
        if (positionMs > 3000) {
            player?.seekTo(0)
            positionMs = 0
            return
        }
        val prevIndex = when {
            shuffle -> prevInShuffleOrder()
            index > 0 -> index - 1
            else -> queue.lastIndex
        }
        load(prevIndex)
    }

    private fun rebuildShuffleOrder(anchorIndex: Int) {
        if (queue.isEmpty()) {
            shuffleOrder = emptyList()
            return
        }
        val safeAnchor = anchorIndex.coerceIn(0, queue.lastIndex)
        val others = queue.indices.filter { it != safeAnchor }.shuffled()
        shuffleOrder = listOf(safeAnchor) + others
    }

    private fun ensureShuffleOrder(): List<Int> {
        if (shuffleOrder.size != queue.size || !shuffleOrder.contains(index)) {
            rebuildShuffleOrder(index)
        }
        return shuffleOrder
    }

    private fun nextInShuffleOrder(auto: Boolean): Int {
        val ord = ensureShuffleOrder()
        if (ord.isEmpty()) return 0
        val pos = ord.indexOf(index).coerceAtLeast(0)
        if (pos + 1 < ord.size) return ord[pos + 1]
        if (repeatMode == RepeatMode.OFF && auto) {
            player?.pause()
            message = "随机列表已播完"
            return -1
        }
        return ord.first()
    }

    private fun prevInShuffleOrder(): Int {
        val ord = ensureShuffleOrder()
        if (ord.isEmpty()) return 0
        val pos = ord.indexOf(index).coerceAtLeast(0)
        return if (pos > 0) ord[pos - 1] else ord.last()
    }

    /** 返回当前真实播放先后顺序对应的队列索引列表（随机模式下按固定随机序排列）。 */
    fun displayQueueOrder(): List<Int> {
        if (queue.isEmpty()) return emptyList()
        return if (shuffle) ensureShuffleOrder() else queue.indices.toList()
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0, maxOf(durationMs, 0))
        player?.seekTo(target)
        positionMs = target
    }

    fun seekBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    fun applyVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        player?.volume = volume
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.edit()?.putFloat(K_VOLUME, volume)?.apply()
    }

    fun adjustVolume(delta: Float) = applyVolume(volume + delta)

    fun toggleShuffle() {
        shuffle = !shuffle
        if (shuffle) rebuildShuffleOrder(index) else shuffleOrder = emptyList()
    }

    fun cycleRepeat() {
        repeatMode = when (repeatMode) {
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
            RepeatMode.OFF -> RepeatMode.ALL
        }
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.edit()?.putString(K_REPEAT, repeatMode.name)?.apply()
    }

    fun clearMessage() {
        message = null
    }

    /** 设置播放倍速（支持 0.75x / 1.0x / 1.25x / 1.5x）。 */
    fun applyPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        playbackSpeed = clamped
        player?.setPlaybackSpeed(clamped)
        message = "播放速度已调至 ${clamped}x"
    }

    /** 设置睡眠定时（分钟；传入 <= 0 表示关闭）。 */
    fun setSleepTimerMinutes(minutes: Int) {
        sleepJob?.cancel()
        sleepAfterCurrent = false
        if (minutes <= 0) {
            sleepRemainingSec = 0
            message = "已关闭睡眠定时"
            return
        }
        sleepRemainingSec = minutes * 60
        message = "睡眠定时已开启：$minutes 分钟后自动暂停"
        sleepJob = scope.launch {
            while (sleepRemainingSec > 0 && isActive) {
                delay(1_000)
                sleepRemainingSec = (sleepRemainingSec - 1).coerceAtLeast(0)
            }
            if (isActive && sleepRemainingSec == 0) {
                player?.pause()
                message = "睡眠定时已到，已自动暂停播放"
            }
        }
    }

    /** 设置「播完当前这一首后自动暂停」。 */
    fun setSleepAfterCurrentTrack() {
        sleepJob?.cancel()
        sleepRemainingSec = 0
        sleepAfterCurrent = true
        message = "将在播完当前歌曲后自动暂停"
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepRemainingSec = 0
        sleepAfterCurrent = false
    }

    /** 播中一键切换音源并按当前进度重新起播本曲（无需重头听）。 */
    fun replayWithSource(sourceKey: String) {
        val track = current ?: return
        val resumePos = positionMs
        MusicSourceStore.setActive(sourceKey)
        failedIds.clear()
        fallbackTriedIds.clear()
        val label = MusicSourceStore.byKey(sourceKey)?.name ?: sourceKey
        message = "正在切换至「$label」重播…"
        load(index, seekAfterReadyMs = resumePos)
    }

    // ───────────────────── 内部 ─────────────────────

    private fun onTrackEnded() {
        if (sleepAfterCurrent) {
            sleepAfterCurrent = false
            player?.pause()
            message = "本曲播放完毕，已按睡眠定时暂停"
            return
        }
        when (repeatMode) {
            RepeatMode.ONE -> {
                player?.seekTo(0)
                player?.play()
            }
            else -> next(auto = true)
        }
    }

    private fun load(i: Int, seekAfterReadyMs: Long = 0L) {
        val track = queue.getOrNull(i) ?: return
        index = i
        positionMs = seekAfterReadyMs
        durationMs = track.durationMs ?: 0
        coverUrl = track.cover
        lyric = emptyList()
        activeStreamLabel = null
        loading = true

        loadJob?.cancel()
        loadJob = scope.launch {
            // 本地导入音频：直接走 file:// 离线播放，并自动加载同目录同名 .lrc 歌词
            val localFileUrl = track.extra?.takeIf {
                track.sourceKey == MusicLibrary.LOCAL_SOURCE_KEY || it.startsWith("file://")
            }
            if (localFileUrl != null) {
                val f = java.io.File(localFileUrl.removePrefix("file://"))
                if (!f.isFile) {
                    loading = false
                    markFailedAndSkip(track, "本地音频文件不存在，已跳过")
                    return@launch
                }
                val extLabel = f.extension.uppercase().ifBlank { "本地" }
                val localStream = ResolvedMusicStream(url = localFileUrl, qualityLabel = "本地 $extLabel")
                failedIds.clear()
                MusicLibrary.addRecent(track)
                startPlayback(localStream, track, sourceFor(track), fetchMeta = false, seekAfterReadyMs = seekAfterReadyMs)
                val lrcRaw = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    MusicLibrary.readSiblingLyric(localFileUrl)
                }
                if (!lrcRaw.isNullOrBlank()) {
                    lyric = MusicLyric.parse(lrcRaw)
                }
                return@launch
            }

            val primarySrc = sourceFor(track)
            val primaryDef = MusicSourceStore.byKey(primarySrc.key)
            val isPrimaryLx = primaryDef?.kind == MusicSourceKind.LX_SCRIPT
            // 失效洛雪脚本冷却期内直接跳过漫长等待，秒进备选音源竞速，消除每首歌干等 10 秒的假死体验
            val primaryCooled = isPrimaryLx && MusicSourceCooldown.isCooled(primarySrc.key)
            val primaryTimeoutMs = if (isPrimaryLx) 8_000L else 6_000L
            var stream = if (primaryCooled) {
                null
            } else {
                kotlinx.coroutines.withTimeoutOrNull(primaryTimeoutMs) {
                    runCatching { primarySrc.resolveStream(track) }.getOrNull()
                }
            }
            if (isPrimaryLx && !primaryCooled) {
                if (stream != null && stream.url.isNotBlank()) {
                    MusicSourceCooldown.recordSuccess(primarySrc.key)
                } else {
                    MusicSourceCooldown.recordFailure(primarySrc.key)
                }
            }
            var actualSrc = primarySrc

            // 主音源返回空时，只在真实音乐源之间竞速（最多 3 路未冷却洛雪脚本 → 酷我完整直连 / 网易云完整直连），
            // 严格遵守用户所选音源：除非用户主动选择了 B 站音频源或曲目本身是 BV 号，否则绝不偷偷切回 B 站放视频！
            val isBiliTrack = track.id.startsWith("BV") || primaryDef?.kind == MusicSourceKind.BILI
            if (stream == null && !isBiliTrack) {
                val alt = resolveNextRealMusicSource(track, excludeKey = primarySrc.key)
                if (alt != null) {
                    stream = alt.first
                    actualSrc = alt.second
                    message = "「${track.title}」已由 ${alt.second.label} 播放"
                }
            }

            if (stream == null || stream.url.isBlank()) {
                loading = false
                markFailedAndSkip(track, "「${track.title}」在当前与备用音源均取流失败，已跳过")
                return@launch
            }
            failedIds.clear()
            MusicLibrary.addRecent(track)
            startPlayback(stream, track, actualSrc, fetchMeta = true, seekAfterReadyMs = seekAfterReadyMs)
        }
    }

    private fun startPlayback(
        stream: ResolvedMusicStream,
        track: MusicTrack,
        metaSource: MusicSource,
        fetchMeta: Boolean,
        seekAfterReadyMs: Long = 0L,
    ) {
        activeStreamLabel = stream.qualityLabel
        val p = ensurePlayer()
        // 只记主机名：播放地址带签名参数，整条写进诊断日志等于把凭证落盘
        Log.i(TAG, "起播「${track.title}」← ${runCatching { Uri.parse(stream.url).host }.getOrNull() ?: "?"}")
        p.volume = volume
        p.setPlaybackSpeed(playbackSpeed)
        p.setMediaSource(buildMediaSource(stream.url, stream.headers))
        p.prepare()
        if (seekAfterReadyMs > 1_000L) {
            p.seekTo(seekAfterReadyMs)
        }
        p.play()
        loading = false

        if (fetchMeta) {
            scope.launch {
                coverUrl = runCatching { sourceFor(track).cover(track) }.getOrNull()
                    ?: runCatching { metaSource.cover(track) }.getOrNull()
                    ?: track.cover
            }
            scope.launch {
                val primaryLyric = runCatching { sourceFor(track).lyric(track) }.getOrNull().orEmpty()
                lyric = primaryLyric.ifEmpty {
                    runCatching { metaSource.lyric(track) }.getOrNull().orEmpty()
                }
            }
        }
    }

    /**
     * 仅在真实音乐源池内竞速接管（绝不私自跳转 B 站视频）：
     * 1) 优先并行竞速最多 3 个未冷却的洛雪脚本源（支持 kw/wy 双平台）；
     * 2) 全部未命中时尝试酷我完整直连与网易云完整直连（已严格拦截 10s/30s VIP 试听）。
     */
    private suspend fun resolveNextRealMusicSource(
        track: MusicTrack,
        excludeKey: String,
    ): Pair<ResolvedMusicStream, MusicSource>? {
        val altLx = MusicSourceStore.recommendedLxSources(6)
            .filter { it.key != excludeKey && !MusicSourceCooldown.isCooled(it.key) }
            .take(3)
        if (altLx.isNotEmpty()) {
            val lxWon = kotlinx.coroutines.withTimeoutOrNull(7_000L) {
                kotlinx.coroutines.coroutineScope {
                    val winner = kotlinx.coroutines.CompletableDeferred<Pair<ResolvedMusicStream, MusicSource>?>()
                    val jobs = altLx.map { lx ->
                        launch(kotlinx.coroutines.Dispatchers.IO) {
                            val s = runCatching { lx.resolveStream(track) }.getOrNull()
                            if (s != null && s.url.isNotBlank()) {
                                MusicSourceCooldown.recordSuccess(lx.key)
                                winner.complete(s to lx)
                            } else {
                                MusicSourceCooldown.recordFailure(lx.key)
                            }
                        }
                    }
                    launch {
                        jobs.forEach { it.join() }
                        winner.complete(null)
                    }
                    val picked = winner.await()
                    jobs.forEach { it.cancel() }
                    picked
                }
            }
            if (lxWon != null) return lxWon
        }

        // 二级直连兜底：酷我完整直连 ↔ 网易云完整直连（不回跳 B 站）
        return kotlinx.coroutines.withTimeoutOrNull(5_000L) {
            kotlinx.coroutines.coroutineScope {
                val winner = kotlinx.coroutines.CompletableDeferred<Pair<ResolvedMusicStream, MusicSource>?>()
                val jobs = mutableListOf<kotlinx.coroutines.Job>()
                val kwSrc = MusicSourceStore.kuwoSource()
                if (kwSrc.key != excludeKey) {
                    jobs += launch(kotlinx.coroutines.Dispatchers.IO) {
                        val s = runCatching { kwSrc.resolveStream(track) }.getOrNull()
                        if (s != null && s.url.isNotBlank()) winner.complete(s to kwSrc)
                    }
                }
                val neSrc = MusicSourceStore.neteaseSource()
                if (neSrc.key != excludeKey) {
                    jobs += launch(kotlinx.coroutines.Dispatchers.IO) {
                        val s = runCatching { resolveNeteaseFallback(track) }.getOrNull()
                        if (s != null && s.url.isNotBlank()) winner.complete(s to neSrc)
                    }
                }
                launch {
                    jobs.forEach { it.join() }
                    winner.complete(null)
                }
                val picked = winner.await()
                jobs.forEach { it.cancel() }
                picked
            }
        }
    }

    private suspend fun resolveNeteaseFallback(track: MusicTrack): ResolvedMusicStream? {
        val kw = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (kw.isBlank()) return null
        return runCatching {
            val ne = MusicSourceStore.neteaseSource()
            val cand = if (!KuwoMusicEngine.isKuwoId(track.id) && track.id.all { it.isDigit() }) {
                track
            } else {
                ne.search(kw, 1).firstOrNull() ?: return@runCatching null
            }
            ne.resolveStream(cand)
        }.getOrNull()
    }

    private val failedIds = mutableSetOf<String>()

    /**
     * 决定一首歌优先走哪个音源：
     * - B 站曲目（`BV...`）只归 B 站解析；
     * - 其余网易云 / 洛雪 / GD 体系的曲目（包括「最近播放」「收藏」里曾保存过的老记录），
     *   只要用户当前选中的活跃音源属于同一曲库协议（如切换成了「长青SVIP音源」等洛雪脚本），
     *   就**优先走用户当前选中的活跃音源**，不再被历史 `track.sourceKey` 锁死在旧源上。
     */
    internal fun pickPrimarySourceDef(track: MusicTrack, activeDef: MusicSourceDef, trackDef: MusicSourceDef?): MusicSourceDef {
        if (track.id.startsWith("BV")) {
            return if (trackDef?.kind == MusicSourceKind.BILI) trackDef else activeDef
        }
        val activeSupportsCatalog = activeDef.kind != MusicSourceKind.BILI
        if (activeSupportsCatalog) return activeDef
        return trackDef ?: activeDef
    }

    private fun sourceFor(track: MusicTrack): MusicSource {
        if (track.id.startsWith("BV")) return MusicSourceStore.biliSource()
        val trackDef = track.sourceKey?.let { MusicSourceStore.byKey(it) }
        val chosen = pickPrimarySourceDef(track, MusicSourceStore.active, trackDef)
        return MusicSourceStore.source(chosen)
    }

    private fun stop() {
        loadJob?.cancel()
        player?.stop()
        player?.clearMediaItems()
        playing = false
        positionMs = 0
        durationMs = 0
        lyric = emptyList()
        coverUrl = null
    }

    /** 退出 App 时调用（当前没有后台 Service，进程结束播放就结束）。 */
    fun release() {
        runCatching {
            ticker?.cancel()
            loadJob?.cancel()
            sleepJob?.cancel()
            player?.release()
        }.onFailure { Log.w(TAG, "release: ${it.message}") }
        player = null
    }
}
