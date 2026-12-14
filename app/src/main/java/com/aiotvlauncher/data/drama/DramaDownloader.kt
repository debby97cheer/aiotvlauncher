package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 短剧离线下载。
 *
 * ## 参照 guoapp 的做法
 * guoapp 的下载是「原生调度 + 分集队列 + 暂停/继续/重试/删除/更新新增分集」。
 * 这里做到同一组能力，但实现放在 Kotlin 里，复用已有的 [DramaLocalDecoder]
 * （加密集的"下载"其实就是"解密并留存"，因为解出来的 mp4 才是可播的那份）。
 *
 * ## 为什么串行下载
 * 大屏设备多在客厅 Wi-Fi 上，并发下载会把在播的那一路挤到卡顿。
 * 串行虽然总时长一样，但"边看边下"的体验好得多。
 *
 * ## 与收藏 / 追剧 / 观看记录的关系
 * - 下载任意一集 → 自动加入追剧（`shelf_entry.state = FOLLOW`），
 *   这样"我在下这部剧"和"我在追这部剧"是同一件事，不用用户维护两份列表
 * - 下载完成后播放走本地文件，[DramaEpisodeQueue] 会优先命中，所以进度记录照常写
 * - 删除下载**不动**观看记录：看过就是看过，不该因为清理空间丢失
 */
object DramaDownloader {

    private const val TAG = "DramaDl"
    private const val PREF = "nexttv_downloads"
    private const val K_TASKS = "tasks_json"

    /**
     * 离线缓存功能已停用。
     *
     * 原因：每集都要单独走一次播放取流，而该取流会被服务端按设备会话质量
     * 间歇性拒绝（「取流请求未被接受」），批量下 10 集必然大面积失败；红果分集
     * 又多是 HLS / CENC 加密，直接把响应存成 .mp4 会得到放不了的假文件。
     * 实测表现就是「提示缓存成功但没有视频文件」。这条链路无法稳定修复，
     * 因此按需求移除详情页的两个缓存入口与本功能的新建能力。
     *
     * 只读能力（[localFile] / [isPlaylist] / 已完成任务列表）**保留**：
     * 用户此前已经下好的文件仍可在「我的 → 下载」里点击直接播放，
     * [com.aiotvlauncher.feature.player.EpisodeQueue] 也会优先用本地文件。
     */
    private const val ENABLED = false

    enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    data class Task(
        val id: String,
        val seriesId: String,
        val seriesTitle: String,
        val cover: String?,
        val epIndex: Int,
        val epTitle: String,
        /** 站源那边的分集 id。各站格式不同（红果是 SDK id，MacCMS 是 vod|line|ep），必须存原值。 */
        val episodeId: String = "",
        val state: State = State.QUEUED,
        val progress: Float = 0f,
        val bytes: Long = 0L,
        val error: String? = null,
    ) {
        val fileName: String get() = "ep_$epIndex.mp4"

        /**
         * 下载中的临时文件。
         *
         * 为什么不能直接写目标名：`localFile()` 只判断"文件存在且 >1KB"，
         * 一个下到一半的 mp4 完全满足条件，于是播放器会把半成品当成品去播——
         * 装机实测就是这个问题：连续下 10 集时，第 3 集播完跳到了第 11 集，
         * 因为第 4–10 集都是"正在写"的残缺文件。
         * 所以先写 .part，完成再 rename，让"存在"等价于"完整"。
         */
        val partName: String get() = "ep_$epIndex.part"
    }

    var tasks by mutableStateOf<List<Task>>(emptyList())
        private set

    /**
     * 是否处于「暂停」。
     *
     * 和单集 `cancel` 的区别：cancel 只停一个任务，一次排了几十集之后
     * 想整体停下，只能一集一集点——所以要这个批次级开关。
     * （离线缓存创建入口已停用，此开关只在处理历史遗留任务时可能用到。）
     *
     * 暂停时：正在跑的那一集会停（它没有断点续传，下次整集重下），
     * 排队中的保持 QUEUED 不删，恢复后接着跑。
     */
    var paused by mutableStateOf(false)
        private set

    @Volatile
    private var app: Context? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = HashMap<String, Job>()
    private var pumpJob: Job? = null

    private val http by lazy {
        TlsCompat.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // ───────────────────── 生命周期 ─────────────────────

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        restore()
    }

    /** 读回上次的任务；DONE 的要校验文件还在（用户可能清了数据）。 */
    private fun restore() {
        val ctx = app ?: return
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(K_TASKS, null) ?: return
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = Task(
                    id = o.optString("id"),
                    seriesId = o.optString("seriesId"),
                    seriesTitle = o.optString("seriesTitle"),
                    cover = o.optString("cover").takeIf { it.isNotBlank() },
                    epIndex = o.optInt("epIndex"),
                    epTitle = o.optString("epTitle"),
                    episodeId = o.optString("episodeId"),
                    state = runCatching { State.valueOf(o.optString("state")) }
                        .getOrDefault(State.QUEUED),
                    progress = o.optDouble("progress", 0.0).toFloat(),
                    bytes = o.optLong("bytes", 0L),
                    error = o.optString("error").takeIf { it.isNotBlank() },
                )
                if (t.id.isBlank()) return@mapNotNull null
                // 只保留「状态 DONE 且磁盘文件确实在」的记录。
                // 离线缓存入口已停用（逐集取流会被间歇性拒绝，且红果多为 HLS/加密集，
                // 无法稳定产出可播放文件）：这里不能再把未完成任务自动排队重下，
                // 否则每次冷启动都会后台跑一串必失败的请求并留下误导状态。
                if (t.state == State.DONE && localFile(ctx, t.seriesId, t.epIndex) != null) t
                else null
            }
        }.getOrElse {
            Log.w(TAG, "下载记录解析失败：${it.message}")
            emptyList()
        }
        tasks = list
        persist()
    }

    // ───────────────────── 对外操作 ─────────────────────

    /**
     * 加入下载队列。
     *
     * @param indices 要下的集序号（0 基）。传空表示全部
     */
    fun enqueue(
        context: Context,
        seriesId: String,
        seriesTitle: String,
        cover: String?,
        episodes: List<DramaEpisode>,
        indices: List<Int> = emptyList(),
    ) {
        if (!ENABLED) return
        val picks = (if (indices.isEmpty()) episodes.indices.toList() else indices)
            .filter { it in episodes.indices }

        val existing = tasks.associateBy { it.id }
        val added = picks.mapNotNull { idx ->
            val ep = episodes[idx]
            val id = "$seriesId|$idx"
            val old = existing[id]
            // 已下载或已在队列里就跳过；失败/取消的重新排队
            when (old?.state) {
                State.DONE, State.QUEUED, State.RUNNING -> null
                else -> Task(
                    id = id,
                    seriesId = seriesId,
                    seriesTitle = seriesTitle,
                    cover = cover,
                    epIndex = idx,
                    epTitle = ep.title,
                    episodeId = ep.id,
                )
            }
        }

        if (added.isEmpty()) return
        tasks = tasks.map { t -> added.firstOrNull { it.id == t.id } ?: t } + added
        // 用户又主动加了任务 → 意图明确，自动解除暂停
        paused = false
        persist()

        // 下载即追剧：不用用户再去收藏一次
        scope.launch {
            runCatching {
                LibraryStore.addToShelf("drama:$seriesId", MediaKind.DRAMA, "FOLLOW")
            }.onFailure { Log.w(TAG, "加入追剧失败：${it.message}") }
        }
        pump()
    }

    fun cancel(id: String) {
        running.remove(id)?.cancel()
        tasks = tasks.map { if (it.id == id) it.copy(state = State.CANCELED) else it }
        persist()
    }

    /**
     * 暂停这个批次。
     *
     * 正在跑的那一集会被取消（回到 QUEUED），排队的不动。
     * 为什么正在跑的要回 QUEUED 而不是留在 RUNNING：
     * 下载没有实现分段续传，进程停了文件也就废了，标回 QUEUED 才是真实状态。
     */
    fun pause() {
        paused = true
        running.keys.toList().forEach { id ->
            running.remove(id)?.cancel()
            tasks = tasks.map {
                if (it.id == id && it.state == State.RUNNING) {
                    it.copy(state = State.QUEUED, progress = 0f)
                } else it
            }
        }
        persist()
    }

    /** 恢复：把暂停标志清掉并重新驱动队列。 */
    fun resume() {
        paused = false
        pump()
    }

    /** 取消整个批次：清掉所有未完成的（已完成的保留，它们是资产不是任务）。 */
    fun cancelAllPending(context: Context) {
        paused = true
        running.keys.toList().forEach { it ->
            running.remove(it)?.cancel()
        }
        val keep = tasks.filter { it.state == State.DONE }
        tasks.filter { it.state != State.DONE }.forEach { t ->
            runCatching { File(dirOf(context, t.seriesId), t.fileName).delete() }
            runCatching { File(dirOf(context, t.seriesId), t.partName).delete() }
        }
        tasks = keep
        paused = false
        persist()
    }

    fun retry(id: String) {
        tasks = tasks.map {
            if (it.id == id && it.state != State.DONE) {
                it.copy(state = State.QUEUED, progress = 0f, error = null)
            } else it
        }
        persist()
        pump()
    }

    /** 删除下载：任务记录 + 磁盘文件一起清。观看记录/追剧状态保留。 */
    fun remove(context: Context, id: String) {
        val t = tasks.firstOrNull { it.id == id } ?: return
        running.remove(id)?.cancel()
        runCatching { localFile(context, t.seriesId, t.epIndex)?.delete() }
        tasks = tasks.filterNot { it.id == id }
        persist()
        // 这部剧一集都不剩了，把空目录也删掉
        val dir = dirOf(context, t.seriesId)
        if (dir.exists() && dir.listFiles()?.isEmpty() == true) dir.delete()
    }

    fun clearFinished(context: Context) {
        tasks.filter { it.state == State.DONE }.forEach { remove(context, it.id) }
    }

    fun isDownloaded(context: Context, seriesId: String, epIndex: Int): Boolean =
        localFile(context, seriesId, epIndex) != null

    // ───────────────────── 文件 ─────────────────────

    fun dirOf(context: Context, seriesId: String): File {
        // seriesId 可能含 / : 等字符，换成安全的
        val safe = seriesId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(context.filesDir, "drama_dl/$safe").apply { mkdirs() }
    }

    /** 已下载的本地文件。不存在返回 null。 */
    /**
     * 这个本地文件是不是一段 HLS 播放列表（而不是真正的媒体容器）。
     *
     * 只读前 64 字节：`#EXTM3U` 一定在最前面。历史缓存里已经存在的脏文件
     * 也靠它识别，播放前就能拦住，不必等 ExoPlayer 报 3003。
     */
    fun isPlaylist(file: File?): Boolean = runCatching {
        if (file == null || !file.exists() || file.length() <= 0) return false
        val head = ByteArray(64)
        val n = file.inputStream().use { it.read(head) }
        if (n <= 0) return false
        String(head, 0, n, Charsets.UTF_8).trimStart().startsWith("#EXTM3U")
    }.getOrDefault(false)

    fun localFile(context: Context, seriesId: String, epIndex: Int): File? {
        val f = File(dirOf(context, seriesId), "ep_$epIndex.mp4")
        if (!f.exists() || f.length() <= 1024) return null
        // 同名 .part 还留着说明这一集正在重下，旧成品可能已被覆盖/不完整，不用它
        val part = File(dirOf(context, seriesId), "ep_$epIndex.part")
        if (part.exists()) return null
        return f
    }

    // ───────────────────── 执行 ─────────────────────

    private fun pump() {
        if (!ENABLED || pumpJob?.isActive == true) return
        pumpJob = scope.launch {
            while (!paused) {
                val next = tasks.firstOrNull { it.state == State.QUEUED } ?: break
                runTask(next)
            }
        }
    }

    private suspend fun runTask(task: Task) {
        val ctx = app ?: return
        val src = DramaHub.source() ?: run {
            markFailed(task.id, "站源不可用")
            return
        }

        update(task.id) { it.copy(state = State.RUNNING, progress = 0f, error = null) }

        val job = currentCoroutineContext()[Job]
        if (job != null) running[task.id] = job

        try {
            val out = File(dirOf(ctx, task.seriesId), task.fileName)
            val part = File(dirOf(ctx, task.seriesId), task.partName)
            runCatching { out.delete() }
            runCatching { part.delete() }

            val epId = task.episodeId.ifBlank { "${task.seriesId}|0|${task.epIndex}" }
            val streams = src.resolve(epId).filter { it.playable }
            val best = streams.maxByOrNull { it.height * 1000L + it.bitrate / 1000 }
                ?: throw DramaException("这一集没有可用的播放地址")

            val bytes = if (best.protected && !best.drmKeyHex.isNullOrBlank()) {
                // 加密集：解密器本身就有磁盘缓存，这里只是换个"永久"位置存
                val r = DramaLocalDecoder.decode(
                    context = ctx,
                    url = best.url,
                    keyHex = best.drmKeyHex!!,
                    headers = emptyMap(),
                ) { p, _ -> update(task.id) { it.copy(progress = p * 0.95f) } }
                job?.ensureActive()
                part.outputStream().use { o -> r.file.inputStream().use { it.copyTo(o) } }
                part.length()
            } else {
                downloadTo(best.url, part, task.id, job)
                part.length()
            }

            // 只有完整写完才改名——见 Task.partName 的注释
            if (!part.renameTo(out)) {
                throw DramaException("下载完成但重命名失败")
            }

            // 源给的是 HLS 播放列表时，downloadTo 会把那段 m3u8 文本原样存成 .mp4，
            // 播放器打开后报 ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED(3003)。
            // 这种"假缓存"比失败更糟：用户以为下了 13 集，其实一个都放不了。
            if (isPlaylist(out)) {
                runCatching { out.delete() }
                throw DramaException("这一集是 HLS 流（m3u8），当前不支持离线缓存；换一条线路再缓存")
            }

            update(task.id) {
                it.copy(state = State.DONE, progress = 1f, bytes = bytes, error = null)
            }
            Log.i(TAG, "第 ${task.epIndex + 1} 集下载完成：${bytes / 1024} KB")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户取消：任务已经是 CANCELED，别覆盖成失败
            runCatching { File(dirOf(ctx, task.seriesId), task.fileName).delete() }
            runCatching { File(dirOf(ctx, task.seriesId), task.partName).delete() }
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "第 ${task.epIndex + 1} 集下载失败：${e.message}")
            markFailed(task.id, e.message ?: e.javaClass.simpleName)
        } finally {
            running.remove(task.id)
        }
    }

    private suspend fun downloadTo(
        url: String,
        out: File,
        taskId: String,
        job: Job?,
    ) = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw DramaException("下载失败：HTTP ${resp.code}", retryable = true)
            val body = resp.body ?: throw DramaException("响应体为空")
            val total = body.contentLength()
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Long = 0
                    while (true) {
                        job?.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            update(taskId) { it.copy(progress = (read.toFloat() / total) * 0.95f) }
                        }
                    }
                }
            }
        }
    }

    private fun markFailed(id: String, msg: String) {
        update(id) { it.copy(state = State.FAILED, error = msg) }
    }

    private fun update(id: String, f: (Task) -> Task) {
        tasks = tasks.map { if (it.id == id) f(it) else it }
        persist()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            val arr = JSONArray()
            tasks.forEach { t ->
                arr.put(JSONObject().apply {
                    put("id", t.id)
                    put("seriesId", t.seriesId)
                    put("seriesTitle", t.seriesTitle)
                    put("cover", t.cover ?: "")
                    put("epIndex", t.epIndex)
                    put("epTitle", t.epTitle)
                    put("episodeId", t.episodeId)
                    put("state", t.state.name)
                    put("progress", t.progress.toDouble())
                    put("bytes", t.bytes)
                    put("error", t.error ?: "")
                })
            }
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_TASKS, arr.toString())
                .apply()
        }.onFailure { Log.w(TAG, "保存下载记录失败：${it.message}") }
    }

    /** 供后台任务在退出时中断（App 关掉时不必，进程没了自然停）。 */
    suspend fun stopAll() {
        running.values.forEach { it.cancelAndJoin() }
        running.clear()
        pumpJob?.cancelAndJoin()
        pumpJob = null
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
}
