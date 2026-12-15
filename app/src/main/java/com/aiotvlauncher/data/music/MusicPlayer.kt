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
        val p = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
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
                        // 原音源流 403/503/超时时自动用 B 站音频兜底重试一次
                        if (track != null && fallbackTriedIds.add(track.id) &&
                            track.sourceKey != MusicSourceStore.biliSource().key
                        ) {
                            scope.launch {
                                val alt = resolveBiliFallback(track)
                                if (alt != null && current?.id == track.id) {
                                    message = "原音源流异常，已切至 B站音频"
                                    startPlayback(alt, track, MusicSourceStore.biliSource(), fetchMeta = false)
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
            shuffle -> randomOther()
            index < queue.lastIndex -> index + 1
            repeatMode == RepeatMode.OFF && auto -> {
                // 顺序播放到底：停在最后一首的结尾，不回第一首
                player?.pause()
                message = "播放列表已结束"
                return
            }
            else -> 0
        }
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
            shuffle -> randomOther()
            index > 0 -> index - 1
            else -> queue.lastIndex
        }
        load(prevIndex)
    }

    private fun randomOther(): Int {
        if (queue.size <= 1) return index
        var r: Int
        do {
            r = (0 until queue.size).random()
        } while (r == index)
        return r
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

    // ───────────────────── 内部 ─────────────────────

    private fun onTrackEnded() {
        when (repeatMode) {
            RepeatMode.ONE -> {
                player?.seekTo(0)
                player?.play()
            }
            else -> next(auto = true)
        }
    }

    private fun load(i: Int) {
        val track = queue.getOrNull(i) ?: return
        index = i
        positionMs = 0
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
                startPlayback(localStream, track, sourceFor(track), fetchMeta = false)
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

            // 主音源返回空（例如所选脚本后端挂掉或 VIP 受限）时，分两阶段恢复：
            // 阶段 1：仅在「其他未冷却洛雪优选音源」之间并行竞速（最多 3 路），绝不让 B 站兜底抢跑；
            // 阶段 2：全部真音乐源均无可用完整音频时，再回退网易云免费直连与严格时长筛选的 B 站音频兜底。
            val isBiliTrack = track.id.startsWith("BV") || primaryDef?.kind == MusicSourceKind.BILI
            if (stream == null) {
                data class RaceWin(
                    val stream: ResolvedMusicStream,
                    val source: MusicSource,
                    val notice: String,
                    val isBiliFallback: Boolean = false,
                )

                // 阶段 1：优先竞速其他真实音乐源（确保原版音轨与官方歌词 100% 同步）
                var won: RaceWin? = if (!isBiliTrack) {
                    val altLx = MusicSourceStore.recommendedLxSources(6)
                        .filter { it.key != primarySrc.key && !MusicSourceCooldown.isCooled(it.key) }
                        .take(3)
                    if (altLx.isNotEmpty()) {
                        kotlinx.coroutines.withTimeoutOrNull(6_800L) {
                            kotlinx.coroutines.coroutineScope {
                                val winner = kotlinx.coroutines.CompletableDeferred<RaceWin?>()
                                val racers = altLx.map { lx ->
                                    launch(kotlinx.coroutines.Dispatchers.IO) {
                                        val lxStream = runCatching { lx.resolveStream(track) }.getOrNull()
                                        if (lxStream != null && lxStream.url.isNotBlank()) {
                                            MusicSourceCooldown.recordSuccess(lx.key)
                                            winner.complete(
                                                RaceWin(lxStream, lx, "「${track.title}」已由 ${lx.label} 播放"),
                                            )
                                        } else {
                                            MusicSourceCooldown.recordFailure(lx.key)
                                        }
                                    }
                                }
                                launch {
                                    racers.forEach { it.join() }
                                    winner.complete(null)
                                }
                                val picked = winner.await()
                                racers.forEach { it.cancel() }
                                picked
                            }
                        }
                    } else null
                } else null

                // 阶段 2：全部音乐源均受限或未命中时，按「网易云完整免费直连 → 精准时长筛选 B 站音频」兜底
                if (won == null) {
                    won = kotlinx.coroutines.withTimeoutOrNull(6_500L) {
                        kotlinx.coroutines.coroutineScope {
                            val winner = kotlinx.coroutines.CompletableDeferred<RaceWin?>()
                            val racers = mutableListOf<kotlinx.coroutines.Job>()
                            if (!isBiliTrack && primarySrc.key != MusicSourceStore.neteaseSource().key) {
                                racers += launch(kotlinx.coroutines.Dispatchers.IO) {
                                    val neteaseStream = runCatching { resolveNeteaseFallback(track) }.getOrNull()
                                    if (neteaseStream != null && neteaseStream.url.isNotBlank()) {
                                        winner.complete(
                                            RaceWin(
                                                neteaseStream,
                                                MusicSourceStore.neteaseSource(),
                                                "已切换网易云直连播放「${track.title}」",
                                            ),
                                        )
                                    }
                                }
                            }
                            if (primarySrc.key != MusicSourceStore.biliSource().key) {
                                racers += launch(kotlinx.coroutines.Dispatchers.IO) {
                                    // 略晚 250ms 给网易云免费原曲先赢，避免免费歌曲也落去 B 站
                                    if (!isBiliTrack) delay(250)
                                    val biliStream = runCatching { resolveBiliFallback(track) }.getOrNull()
                                    if (biliStream != null && biliStream.url.isNotBlank()) {
                                        winner.complete(
                                            RaceWin(
                                                biliStream,
                                                MusicSourceStore.biliSource(),
                                                "「${track.title}」已精准匹配 B站音频播放",
                                                isBiliFallback = true,
                                            ),
                                        )
                                    }
                                }
                            }
                            launch {
                                racers.forEach { it.join() }
                                winner.complete(null)
                            }
                            val picked = winner.await()
                            racers.forEach { it.cancel() }
                            picked
                        }
                    }
                }
                if (won != null) {
                    stream = won.stream
                    actualSrc = won.source
                    if (won.isBiliFallback) fallbackTriedIds += track.id
                    message = won.notice
                }
            }

            if (stream == null || stream.url.isBlank()) {
                loading = false
                markFailedAndSkip(track, "「${track.title}」在当前与备用音源均取流失败，已跳过")
                return@launch
            }
            failedIds.clear()
            MusicLibrary.addRecent(track)
            startPlayback(stream, track, actualSrc, fetchMeta = true)
        }
    }

    private fun startPlayback(
        stream: ResolvedMusicStream,
        track: MusicTrack,
        metaSource: MusicSource,
        fetchMeta: Boolean,
    ) {
        activeStreamLabel = stream.qualityLabel
        val p = ensurePlayer()
        // 只记主机名：播放地址带签名参数，整条写进诊断日志等于把凭证落盘
        Log.i(TAG, "起播「${track.title}」← ${runCatching { Uri.parse(stream.url).host }.getOrNull() ?: "?"}")
        p.volume = volume
        p.setMediaSource(buildMediaSource(stream.url, stream.headers))
        p.prepare()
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

    private suspend fun resolveBiliFallback(track: MusicTrack): ResolvedMusicStream? {
        val baseKw = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (baseKw.isBlank()) return null
        return runCatching {
            val bili = MusicSourceStore.biliSource()
            // 先搜「歌名 歌手 无损 音频」优先命中 1:1 纯音频投稿（无 MV 剧情前奏、歌词同步率高），
            // 若无合格时长匹配再搜「歌名 歌手」并严格经过 BiliMusicMatcher 过滤超长合集/解说/翻唱。
            val queries = listOf("$baseKw 无损 音频", baseKw)
            for (q in queries) {
                val raw = runCatching { bili.search(q, 1) }.getOrDefault(emptyList())
                val ranked = BiliMusicMatcher.selectBestCandidates(track, raw, maxReturn = 2)
                for (cand in ranked) {
                    val s = runCatching { bili.resolveStream(cand) }.getOrNull()
                    if (s != null) return@runCatching s
                }
            }
            null
        }.getOrNull()
    }

    private suspend fun resolveNeteaseFallback(track: MusicTrack): ResolvedMusicStream? {
        val kw = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (kw.isBlank()) return null
        return runCatching {
            val ne = MusicSourceStore.neteaseSource()
            val cand = ne.search(kw, 1).firstOrNull() ?: return@runCatching null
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
            player?.release()
        }.onFailure { Log.w(TAG, "release: ${it.message}") }
        player = null
    }
}
