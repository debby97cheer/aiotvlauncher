package com.aiotvlauncher.data.providers

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.net.PlaybackHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 直播频道并发测速与可用性筛选引擎。
 *
 * - 并发控制（HTTP/HLS 最多 12 路，WeBox 脚本最多 3 路），单条线路短超时 3.5s，不会把盒子网络和内存拖死；
 * - HLS `.m3u8` 验证 HTTP 2xx 且正文含 `#EXTM3U`；HTTP 直链读取首批 256 字节有效媒体数据后立即取消连接；
 * - 测速结果按频道持久保存在内存态（切 Tab 不丢），支持直播页自动汇总到独立「可播放」分组按延迟升序展示，
 *   并在点播频道时优先使用实测延迟最低的可用线路直连起播。
 */
object LiveSpeedTester {

    const val GROUP_PLAYABLE = "可播放"

    enum class Status { UNTESTED, TESTING, PLAYABLE, UNPLAYABLE }

    data class LineResult(
        val url: String,
        val ok: Boolean,
        val latencyMs: Long,
    )

    data class ChannelResult(
        val status: Status,
        val bestLatencyMs: Long = Long.MAX_VALUE,
        val okCount: Int = 0,
        val totalCount: Int = 0,
        val sortedUrls: List<String> = emptyList(),
        val resolvedWebox: List<ProviderStream> = emptyList(),
        val testedAtMs: Long = safeElapsedRealtime(),
    )

    private fun safeElapsedRealtime(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)

    private const val PREF_NAME = "nexttv_live_speed"
    private const val KEY_IDLE_AUTO = "idle_auto_test"
    private const val CACHE_FILE = "live_speed_cache.json"
    private const val SAVE_INTERVAL_CHANNELS = 30

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var batchJob: Job? = null
    @Volatile private var httpSem = Semaphore(12)
    @Volatile private var idleHttpSem = Semaphore(4)
    @Volatile private var weboxSem = Semaphore(3)

    @Volatile private var appCtx: Context? = null
    @Volatile private var cacheLoaded = false
    private val saveLock = Any()
    private val unsavedCount = AtomicInteger(0)

    // 暂停/续测队列（支持上万频道随时暂停，稍后或切页回来继续从断点往下测）
    @Volatile private var savedQueue: List<LiveChannel> = emptyList()
    @Volatile private var savedQueueIndex: Int = 0
    @Volatile private var savedQueueIdleMode: Boolean = false
    @Volatile private var savedQueueLabel: String = ""

    data class StartSummary(
        val queued: Int,
        val skippedPlayable: Int,
        val alreadyAllDone: Boolean = false,
    )

    private val probeClient by lazy {
        PlaybackHttp.client.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    /** 频道测速结果表（key = [probeKey]）。 */
    val results = mutableStateMapOf<String, ChannelResult>()

    var running by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set
    var idleMode by mutableStateOf(false)
        private set
    var idleYielding by mutableStateOf(false)
        private set
    var idleAutoTest by mutableStateOf(false)
        private set
    var doneCount by mutableIntStateOf(0)
        private set
    var totalCount by mutableIntStateOf(0)
        private set
    var targetLabel by mutableStateOf("")
        private set

    val remainingCount: Int
        get() = (totalCount - doneCount).coerceAtLeast(0)

    fun init(context: Context) {
        val app = context.applicationContext
        if (appCtx == null && com.aiotvlauncher.data.prefs.DevicePerf.isLowEnd(app)) {
            httpSem = Semaphore(4)
            idleHttpSem = Semaphore(2)
            weboxSem = Semaphore(1)
        }
        appCtx = app
        idleAutoTest = runCatching {
            app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_IDLE_AUTO, false)
        }.getOrDefault(false)
        if (!cacheLoaded) {
            cacheLoaded = true
            loadFromDisk(File(app.filesDir, CACHE_FILE))
        }
    }

    fun setIdleAutoTest(context: Context, enabled: Boolean) {
        init(context)
        idleAutoTest = enabled
        runCatching {
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_IDLE_AUTO, enabled).apply()
        }
        if (!enabled && running && idleMode) {
            pause()
        }
    }

    fun probeKey(channel: LiveChannel): String {
        val base = "${channel.name.trim().lowercase()}|${channel.group.trim().lowercase()}"
        return if (channel.isCustom) "custom|${channel.source.trim().lowercase()}|$base" else base
    }

    fun resultOf(channel: LiveChannel): ChannelResult? = results[probeKey(channel)]

    /** 返回按实测延迟升序排列的可用线路 + 其余备用线路。 */
    fun orderedUrls(channel: LiveChannel): List<String> {
        val r = resultOf(channel) ?: return channel.urls
        if (r.sortedUrls.isEmpty()) return channel.urls
        val existing = channel.urls.toSet()
        val front = r.sortedUrls.filter { it in existing }
        val rest = channel.urls.filterNot { it in front.toSet() }
        return front + rest
    }

    /** 2 分钟内测速缓存过的 WeBox 直播流，点击时可直接复用免再跑 JS。 */
    fun cachedWeboxStreams(channel: LiveChannel): List<ProviderStream>? {
        val r = resultOf(channel) ?: return null
        if (r.resolvedWebox.isEmpty()) return null
        return if (SystemClock.elapsedRealtime() - r.testedAtMs <= 120_000L) r.resolvedWebox else null
    }

    /** 暂停当前测速并保留断点与已测成果（落盘保存），稍后点「继续测速」接着测。 */
    fun pause() {
        val wasRunning = running
        batchJob?.cancel()
        batchJob = null
        running = false
        idleYielding = false
        resetInFlightTesting()
        if (wasRunning && savedQueueIndex < savedQueue.size) {
            paused = true
        }
        saveToDiskAsync()
    }

    /** 停止并清空待测队列（保留已测出的结果并落盘）。 */
    fun stop() {
        batchJob?.cancel()
        batchJob = null
        running = false
        paused = false
        idleMode = false
        idleYielding = false
        savedQueue = emptyList()
        savedQueueIndex = 0
        resetInFlightTesting()
        saveToDiskAsync()
    }

    fun clear() {
        stop()
        results.clear()
        doneCount = 0
        totalCount = 0
        targetLabel = ""
        appCtx?.let { ctx ->
            runCatching { File(ctx.filesDir, CACHE_FILE).delete() }
        }
    }

    /** 从暂停断点继续测速。 */
    fun resume(): Boolean {
        if (running) return true
        val rem = savedQueue.drop(savedQueueIndex)
        if (rem.isEmpty()) {
            paused = false
            return false
        }
        paused = false
        launchQueue(
            queue = savedQueue,
            startIndex = savedQueueIndex,
            label = savedQueueLabel,
            idle = savedQueueIdleMode,
            initialDone = doneCount,
            initialTotal = totalCount,
        )
        return true
    }

    /**
     * 后台空闲自动测速：仅在用户开启了「空闲测速」、当前没有在跑且没有手动暂停时触发；
     * 只测尚未测过的频道（绝对跳过已测可用的频道），并且只要有视频/音乐在播放就自动暂停避让。
     */
    fun ensureIdleBackground(channels: List<LiveChannel>) {
        if (!idleAutoTest || running || paused) return
        val untested = selectTargets(channels, forceRetest = false, onlyUntested = true).first
        if (untested.isEmpty()) return
        startBatch(channels, label = "后台空闲", forceRetest = false, idle = true, onlyUntested = true)
    }

    /**
     * 筛选需要测速的频道集合（纯函数便于单测）：
     * - `forceRetest = false`（默认）：**严格跳过所有已测为 `PLAYABLE` 的频道**；
     *   优先测完全未测过的频道；若都已测过且 `!onlyUntested`，则仅复测之前 `UNPLAYABLE` 的频道；
     * - `forceRetest = true`（手动重测全部）：包含全部有源频道（含之前可播频道）。
     */
    internal fun selectTargets(
        channels: List<LiveChannel>,
        forceRetest: Boolean,
        onlyUntested: Boolean = false,
    ): Pair<List<LiveChannel>, Int> {
        val playableSourceList = channels.filter { it.hasPlayableSource }
        if (forceRetest) return playableSourceList to 0
        var skippedPlayable = 0
        val untested = ArrayList<LiveChannel>()
        val unplayable = ArrayList<LiveChannel>()
        for (ch in playableSourceList) {
            val prev = results[probeKey(ch)]
            when (prev?.status) {
                Status.PLAYABLE -> skippedPlayable++
                Status.UNPLAYABLE -> unplayable += ch
                else -> untested += ch
            }
        }
        val chosen = when {
            untested.isNotEmpty() -> untested
            onlyUntested -> emptyList()
            else -> unplayable
        }
        return chosen to skippedPlayable
    }

    /** 对给定频道列表启动并发测速。默认自动跳过已测可用的频道；传 `forceRetest = true` 时强制全量重测。 */
    fun startBatch(
        channels: List<LiveChannel>,
        label: String,
        forceRetest: Boolean = false,
        idle: Boolean = false,
        onlyUntested: Boolean = false,
    ): StartSummary {
        batchJob?.cancel()
        batchJob = null
        running = false
        paused = false
        idleYielding = false
        resetInFlightTesting()

        val (list, skippedPlayable) = selectTargets(channels, forceRetest = forceRetest, onlyUntested = onlyUntested)
        if (list.isEmpty()) {
            return StartSummary(
                queued = 0,
                skippedPlayable = skippedPlayable,
                alreadyAllDone = skippedPlayable > 0,
            )
        }
        launchQueue(
            queue = list,
            startIndex = 0,
            label = label,
            idle = idle,
            initialDone = 0,
            initialTotal = list.size,
        )
        return StartSummary(queued = list.size, skippedPlayable = skippedPlayable)
    }

    private fun launchQueue(
        queue: List<LiveChannel>,
        startIndex: Int,
        label: String,
        idle: Boolean,
        initialDone: Int,
        initialTotal: Int,
    ) {
        savedQueue = queue
        savedQueueIndex = startIndex
        savedQueueIdleMode = idle
        savedQueueLabel = label

        running = true
        paused = false
        idleMode = idle
        idleYielding = false
        doneCount = initialDone
        totalCount = initialTotal
        targetLabel = label

        batchJob = scope.launch {
            try {
                // 空闲模式分批更小（12 个/批，4 并发），手动前台测速 36 个/批（12 并发），既快又不撑爆 N1 内存
                val chunkSize = if (idle) 12 else 36
                var cursor = startIndex
                while (cursor < queue.size) {
                    // 看电影/看直播/听歌期间自动避让，绝不与播放器抢占电视带宽
                    while (shouldYieldForPlayback()) {
                        idleYielding = true
                        delay(2_000L)
                    }
                    idleYielding = false

                    val end = (cursor + chunkSize).coerceAtMost(queue.size)
                    val chunk = queue.subList(cursor, end)
                    coroutineScope {
                        chunk.map { ch ->
                            async {
                                val key = probeKey(ch)
                                val prev = results[key]
                                results[key] = ChannelResult(
                                    status = Status.TESTING,
                                    bestLatencyMs = prev?.bestLatencyMs ?: Long.MAX_VALUE,
                                    okCount = prev?.okCount ?: 0,
                                    totalCount = ch.urls.size.coerceAtLeast(if (ch.weboxRef != null) 1 else 0),
                                    sortedUrls = prev?.sortedUrls.orEmpty(),
                                )
                                val tested = probeChannel(ch, gentle = idle)
                                results[key] = tested
                                doneCount++
                                if (unsavedCount.incrementAndGet() >= SAVE_INTERVAL_CHANNELS) {
                                    unsavedCount.set(0)
                                    saveToDiskAsync()
                                }
                            }
                        }.awaitAll()
                    }
                    cursor = end
                    savedQueueIndex = cursor
                    if (idle) delay(350L)
                }
                // 全部测完清空断点
                savedQueue = emptyList()
                savedQueueIndex = 0
                paused = false
                saveToDiskAsync()
            } catch (e: CancellationException) {
                resetInFlightTesting()
                saveToDiskAsync()
                throw e
            } finally {
                running = false
                idleYielding = false
            }
        }
    }

    private fun shouldYieldForPlayback(): Boolean {
        val videoPlaying = runCatching { com.aiotvlauncher.feature.player.PlaybackHub.request != null }.getOrDefault(false)
        val musicPlaying = runCatching { com.aiotvlauncher.data.music.MusicPlayer.playing }.getOrDefault(false)
        return videoPlaying || (idleMode && musicPlaying)
    }

    private fun resetInFlightTesting() {
        results.entries.filter { it.value.status == Status.TESTING }.forEach { (k, v) ->
            if (v.sortedUrls.isNotEmpty() && v.bestLatencyMs < Long.MAX_VALUE) {
                results[k] = v.copy(status = Status.PLAYABLE)
            } else {
                results.remove(k)
            }
        }
    }

    /** 将测速缓存异步原子落盘（供下次打开/重启电视直接复用）。 */
    fun saveToDiskAsync() {
        val ctx = appCtx ?: return
        val snapshot = results.entries
            .filter { it.value.status == Status.PLAYABLE || it.value.status == Status.UNPLAYABLE }
            .associate { it.key to it.value }
        scope.launch {
            saveSnapshotToFile(File(ctx.filesDir, CACHE_FILE), snapshot)
        }
    }

    internal fun serializeResults(map: Map<String, ChannelResult>): String {
        val root = JSONObject()
        for ((k, v) in map) {
            if (v.status != Status.PLAYABLE && v.status != Status.UNPLAYABLE) continue
            val obj = JSONObject()
            obj.put("s", if (v.status == Status.PLAYABLE) "P" else "U")
            if (v.bestLatencyMs < Long.MAX_VALUE) obj.put("ms", v.bestLatencyMs)
            obj.put("ok", v.okCount)
            obj.put("tot", v.totalCount)
            if (v.sortedUrls.isNotEmpty()) {
                val arr = JSONArray()
                v.sortedUrls.take(6).forEach { arr.put(it) }
                obj.put("u", arr)
            }
            root.put(k, obj)
        }
        return root.toString()
    }

    internal fun deserializeResults(json: String): Map<String, ChannelResult> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, ChannelResult>(root.length())
        val it = root.keys()
        while (it.hasNext()) {
            val k = it.next()
            val obj = root.optJSONObject(k) ?: continue
            val st = when (obj.optString("s")) {
                "P" -> Status.PLAYABLE
                "U" -> Status.UNPLAYABLE
                else -> continue
            }
            val ms = if (obj.has("ms")) obj.optLong("ms", Long.MAX_VALUE) else Long.MAX_VALUE
            val ok = obj.optInt("ok", 0)
            val tot = obj.optInt("tot", 0)
            val urls = buildList {
                val arr = obj.optJSONArray("u")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i).trim()
                        if (u.isNotBlank()) add(u)
                    }
                }
            }
            out[k] = ChannelResult(
                status = st,
                bestLatencyMs = ms,
                okCount = ok,
                totalCount = tot,
                sortedUrls = urls,
            )
        }
        return out
    }

    internal fun saveSnapshotToFile(file: File, snapshot: Map<String, ChannelResult>) {
        synchronized(saveLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(serializeResults(snapshot), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    internal fun loadFromDisk(file: File) {
        if (!file.isFile) return
        val json = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val restored = deserializeResults(json)
        if (restored.isNotEmpty()) {
            restored.forEach { (k, v) ->
                if (!results.containsKey(k)) results[k] = v
            }
        }
    }

    suspend fun probeChannel(channel: LiveChannel, gentle: Boolean = false): ChannelResult {
        val sem = if (gentle) idleHttpSem else httpSem
        val ref = channel.weboxRef
        if (ref != null && channel.urls.isEmpty()) {
            return weboxSem.withPermit {
                val start = SystemClock.elapsedRealtime()
                val streams = withTimeoutOrNull(4_500L) {
                    runCatching { LiveRepository.resolveWeboxLive(ref) }.getOrDefault(emptyList())
                }.orEmpty()
                if (streams.isEmpty()) {
                    return@withPermit ChannelResult(Status.UNPLAYABLE, totalCount = 1)
                }
                val first = streams.first()
                val firstUrl = first.url.orEmpty()
                if (firstUrl.isBlank()) {
                    return@withPermit ChannelResult(Status.UNPLAYABLE, totalCount = streams.size)
                }
                val probe = sem.withPermit {
                    probeSingleUrl(firstUrl, first.headers.ifEmpty { channel.headers })
                }
                val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(probe.latencyMs)
                if (probe.ok) {
                    ChannelResult(
                        status = Status.PLAYABLE,
                        bestLatencyMs = elapsed,
                        okCount = 1,
                        totalCount = streams.size,
                        sortedUrls = streams.mapNotNull { it.url?.takeIf { u -> u.isNotBlank() } },
                        resolvedWebox = streams,
                    )
                } else {
                    ChannelResult(Status.UNPLAYABLE, totalCount = streams.size)
                }
            }
        }

        if (channel.urls.isEmpty()) {
            return ChannelResult(Status.UNPLAYABLE, totalCount = 0)
        }

        // 限制每个频道最多同时测前 6 条线路，避免单频道 20 条线把并发槽打满
        val urlsToTest = channel.urls.take(6)
        val lineResults = coroutineScope {
            urlsToTest.map { url ->
                async {
                    sem.withPermit { probeSingleUrl(url, channel.headers) }
                }
            }.awaitAll()
        }
        val okLines = lineResults.filter { it.ok }.sortedBy { it.latencyMs }
        return if (okLines.isNotEmpty()) {
            val okSet = okLines.map { it.url }.toSet()
            val ordered = okLines.map { it.url } + channel.urls.filterNot { it in okSet }
            ChannelResult(
                status = Status.PLAYABLE,
                bestLatencyMs = okLines.first().latencyMs,
                okCount = okLines.size,
                totalCount = channel.urls.size,
                sortedUrls = ordered,
            )
        } else {
            ChannelResult(
                status = Status.UNPLAYABLE,
                okCount = 0,
                totalCount = channel.urls.size,
            )
        }
    }

    internal fun probeSingleUrl(url: String, headers: Map<String, String>): LineResult {
        val clean = url.trim()
        val start = SystemClock.elapsedRealtime()
        if (clean.startsWith("udp://", ignoreCase = true) || clean.startsWith("rtp://", ignoreCase = true)) {
            val ok = probeUdp(clean)
            return LineResult(clean, ok, (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L))
        }
        if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) {
            return LineResult(clean, false, Long.MAX_VALUE)
        }
        val looksHls = clean.contains(".m3u8", ignoreCase = true) ||
            clean.contains("/m3u8", ignoreCase = true) ||
            clean.contains("type=m3u8", ignoreCase = true)

        val rb = Request.Builder().url(clean).get()
        var hasUa = false
        for ((k, v) in headers) {
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            rb.header(k, v)
        }
        if (!hasUa) {
            rb.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36")
        }
        val call = probeClient.newCall(rb.build())
        return try {
            call.execute().use { resp ->
                val latency = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                if (!resp.isSuccessful) return LineResult(clean, false, latency)
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json")) {
                    return LineResult(clean, false, latency)
                }
                val body = resp.body ?: return LineResult(clean, false, latency)
                val ins = body.byteStream()
                val buf = ByteArray(if (looksHls) 4096 else 512)
                var readTotal = 0
                val target = if (looksHls) 64 else 16
                while (readTotal < target) {
                    val n = ins.read(buf, readTotal, buf.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                runCatching { call.cancel() }
                val ok = evaluateProbeSample(looksHls, ct, buf, readTotal)
                LineResult(clean, ok, latency)
            }
        } catch (_: Throwable) {
            runCatching { call.cancel() }
            LineResult(clean, false, Long.MAX_VALUE)
        }
    }

    /** 纯函数判定首批字节是否像真实可播流（供单元测试直接覆盖）。 */
    internal fun evaluateProbeSample(
        looksHls: Boolean,
        contentType: String,
        sample: ByteArray,
        length: Int,
    ): Boolean {
        if (length <= 0) return false
        val textHead = runCatching {
            String(sample, 0, minOf(length, 512), Charsets.UTF_8).trimStart()
        }.getOrDefault("")
        if (textHead.startsWith("<!DOCTYPE", ignoreCase = true) ||
            textHead.startsWith("<html", ignoreCase = true)
        ) {
            return false
        }
        val isM3u8 = textHead.startsWith("#EXTM3U")
        if (looksHls || contentType.contains("mpegurl")) {
            return isM3u8
        }
        // 非 m3u8 直链：收到有效二进制媒体流或实际返回了 #EXTM3U 都视为可播
        return isM3u8 || length >= 16
    }

    private fun probeUdp(url: String): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.host ?: return false
        val port = uri.port
        if (port <= 0) return false
        val group = InetAddress.getByName(host)
        val pkt = DatagramPacket(ByteArray(256), 256)
        if (group.isMulticastAddress) {
            MulticastSocket(port).use { sock ->
                sock.soTimeout = 1500
                @Suppress("DEPRECATION")
                sock.joinGroup(group)
                sock.receive(pkt)
                @Suppress("DEPRECATION")
                sock.leaveGroup(group)
                pkt.length > 0
            }
        } else {
            DatagramSocket(port).use { sock ->
                sock.soTimeout = 1500
                sock.receive(pkt)
                pkt.length > 0
            }
        }
    }.getOrDefault(false)
}
