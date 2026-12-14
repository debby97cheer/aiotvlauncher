package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.DramaSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 当前登录红果账号的**云端只读快照**在 App 内的唯一持有者。
 *
 * ## 跨设备一致性的约定（这一条最重要）
 * 最近观看与收藏**不落本机磁盘、不写本地副本**：所有设备都从同一个账号的云端接口
 * 重新拉取，内存里只保留本次会话的展示快照。这样「手机上看过 / 另一台电视收藏」
 * 之后，本设备只要重新进入短剧页或点同步，看到的就是同一份数据，
 * 不会出现「本机缓存比云端新、越同步越不一致」。
 *
 * 触发重新拉取的时机（由 `DramaScreen` 负责）：
 * 1. 进入短剧页强制拉一次；
 * 2. 页面驻留期间每 60 秒拉一次；
 * 3. 播放结束回到短剧页拉一次（进度刚在云端被更新）；
 * 4. 登录 / 退出 / 导入凭证导致 `DramaHub.revision` 变化时清空并强制拉；
 * 5. 用户点「同步」。
 *
 * ## 失败策略
 * [HgAccountCloud] 的 72232 签名栈里 `x-medusa` 尚未实网验证，云端可能返回空 200。
 * 这时**不拿本机书架冒充云端数据**（那会破坏一致性），而是保留空快照 + 把
 * `status` 里的失败原因显示出来，用户可重试。
 */
object HgAccountHub {

    private const val TAG = "HgAccountHub"
    private const val TTL_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)
    private val favoriteDetailBusy = AtomicBoolean(false)
    private val favoriteDetailCache = ConcurrentHashMap<String, Pair<String, String>>()

    var snapshot by mutableStateOf(emptySnapshot())
        private set

    /** 给 UI 的状态行：未登录 / 云端同步成功 / 云端不可用原因。 */
    var status by mutableStateOf("未登录")
        private set

    var loading by mutableStateOf(false)
        private set

    var loggedIn by mutableStateOf(false)
        private set

    /** 最近一次成功发起同步的时间戳，仅用于展示和 TTL 判定。 */
    var lastSyncMs by mutableStateOf(0L)
        private set

    private fun emptySnapshot() = HgAccountCloud.Snapshot(
        uid = "",
        name = "",
        history = emptyList(),
        favorites = emptyList(),
        fromCloud = false,
    )

    /**
     * 拉取云端快照。
     *
     * @param force true 忽略 20 秒内的节流；进入页面、登录态变化、定时同步、用户点同步都用它。
     */
    fun refresh(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (busy.get() || now - lastSyncMs < TTL_MS)) return
        if (!busy.compareAndSet(false, true)) return
        loading = true
        val ctx = context.applicationContext
        scope.launch {
            try {
                val cloud = HgAccountCloud(ctx)
                val snap = cloud.load()
                val text = cloud.statusText()
                val isLoggedIn = cloud.loggedIn()
                withContext(Dispatchers.Main.immediate) {
                    snapshot = snap
                    status = text
                    loggedIn = isLoggedIn
                    lastSyncMs = System.currentTimeMillis()
                    // 云端收藏每次都是只有 id 的新快照，把已补齐的标题封面回填回去
                    applyFavoriteDetails()
                }
                Log.i(
                    TAG,
                    "云端同步完成：来源=${if (snap.fromCloud) "云端" else "降级空快照"} " +
                        "最近观看=${snap.history.size} 收藏=${snap.favorites.size}",
                )
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    loading = false
                    busy.set(false)
                }
            }
        }
    }

    /** 登录态变化 / 退出登录时调用：立即清空内存快照，避免短暂显示上一个账号的数据。 */
    fun reset() {
        snapshot = emptySnapshot()
        status = "等待同步"
        loggedIn = false
        loading = false
        lastSyncMs = 0L
    }

    /**
     * 按需补齐收藏卡片的标题与封面。
     *
     * 收藏接口只下发 `series_id` + 收藏时间，直接渲染就是一排「已收藏短剧」占位块。
     * 这里按 id 去官网详情页读 `og:title` / `og:image`（免签名、只读 head），
     * 每 4 个一批并发，每批完成就把结果写回内存快照，海报逐批变成真实剧名与封面。
     * 结果只在进程内缓存、不落盘，与其它设备一致性无关（补齐的是公开剧集资料）。
     */
    fun ensureFavoriteDetails() {
        val pending = snapshot.favorites
            .filter { it.seriesId.isNotBlank() && (it.title.isBlank() || it.cover.isBlank()) }
            .map { it.seriesId }
            .distinct()
            .filterNot { favoriteDetailCache.containsKey(it) }
            .take(60)
        if (pending.isEmpty()) return
        if (!favoriteDetailBusy.compareAndSet(false, true)) return
        scope.launch {
            try {
                pending.chunked(4).forEach { batch ->
                    coroutineScope {
                        batch.map { id ->
                            async {
                                HgWebCatalog.detailBrief(id)?.let { brief ->
                                    favoriteDetailCache[id] = brief
                                }
                            }
                        }.awaitAll()
                    }
                    withContext(Dispatchers.Main.immediate) { applyFavoriteDetails() }
                }
            } finally {
                favoriteDetailBusy.set(false)
            }
        }
    }

    /** 把已补齐的资料写回内存快照；重新赋值 snapshot 会触发 Compose 重组。 */
    private fun applyFavoriteDetails() {
        if (favoriteDetailCache.isEmpty()) return
        var changed = false
        val updated = snapshot.favorites.map { f ->
            val brief = favoriteDetailCache[f.seriesId]
            if (brief != null && (f.title.isBlank() || f.cover.isBlank())) {
                changed = true
                f.copy(title = brief.first, cover = brief.second)
            } else f
        }
        if (changed) snapshot = snapshot.copy(favorites = updated)
    }

    /** 账号昵称（云端探测失败时为空）。 */
    fun accountName(): String = snapshot.name.takeIf { it.isNotBlank() } ?: "红果账号"

    /** 最近观看 → 短剧页可复用的卡片模型。 */
    fun watchRows(): List<DramaSummary> = snapshot.history.map { item ->
        val percent = if (item.durationMs > 0L) {
            (item.positionMs * 100L / item.durationMs).coerceIn(0L, 100L).toInt()
        } else 0
        val progress = buildString {
            if (item.episodeIndex > 0) append("看到第 ${item.episodeIndex} 集")
            if (percent in 1..99) {
                if (isNotEmpty()) append(" · ")
                append("$percent%")
            }
        }.ifBlank { null }
        DramaSummary(
            id = item.seriesId,
            title = item.title.ifBlank { "最近观看" },
            cover = item.cover.ifBlank { null },
            episodeCount = item.episodeCount.takeIf { it > 0 },
            category = progress,
            sourceKey = "drama:hgcloud",
        )
    }

    /** 收藏 → 短剧页可复用的卡片模型。 */
    fun favoriteRows(): List<DramaSummary> = snapshot.favorites.map { item ->
        val whenText = if (item.collectedAt > 0L) {
            runCatching {
                SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.collectedAt))
            }.getOrNull()?.let { "收藏于 $it" }
        } else null
        DramaSummary(
            id = item.seriesId,
            title = item.title.ifBlank { "已收藏短剧" },
            cover = item.cover.ifBlank { null },
            category = whenText,
            sourceKey = "drama:hgcloud",
        )
    }

    /** 状态行里的「最近同步」文案。 */
    fun syncedText(): String = if (lastSyncMs == 0L) "" else {
        runCatching {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(lastSyncMs))
        }.getOrDefault("")
    }
}
