package com.aiotvlauncher.data.db

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.PlaybackHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 「上次是怎么把这部片播出来的」直链缓存。
 *
 * ## 为什么需要它
 * 收藏 / 继续观看 / 最近播放落库时只存了标题、海报、进度，**没有播放地址**
 * （[com.aiotvlauncher.data.db.MediaItemEntity] 的 payload 是条目 id，不是流地址）。
 * 于是「我的」页点一张卡片只能拿着标题去跑 `SourceFinder.find()` 全网站源搜索，
 * 搜不到就一直停在「正在搜索片源并准备播放…」——短剧 / 冷门片尤其明显。
 *
 * 本类在 [PlaybackHub.open] 里统一挂钩：任何一次成功起播，都把它实际用的线路列表
 * 按 `libraryId` 记住。下次从「我的」页点同一条目，直接拿这份线路进播放器，
 * 不再搜片源、不再进详情页。
 *
 * ## 边界
 * - 只存 http(s) 直链，最多 [MAX_ENTRIES] 条，超出按时间淘汰；磁盘快照在私有目录。
 * - 这是**加速缓存**不是权威数据：地址过期时播放器会自己报错/换线路，
 *   上层仍保留「没有缓存就回退搜片源」的路径，不会因为缓存失效而卡死。
 * - 不存 DRM 密钥、不存账号 Cookie；headers 只留播放必需的防盗链头。
 */
object PlayLinkCache {

    private const val TAG = "PlayLinkCache"
    private const val FILE = "play-links.json"
    private const val MAX_ENTRIES = 200

    data class Entry(
        val lines: List<CmsApi.Line>,
        val lineIndex: Int,
        val episodeIndex: Int,
        val headers: Map<String, String>,
        val savedAt: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val io = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { r ->
            Thread(r, "nexttv-play-link-cache").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    )
    @Volatile private var app: Context? = null
    @Volatile private var loaded = false

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        io.launch { runCatching { readDisk() }.onFailure { Log.w(TAG, "读直链缓存失败：${it.message}") } }
    }

    private fun readDisk() {
        val ctx = app ?: return
        val f = File(ctx.filesDir, FILE)
        if (!f.isFile) {
            loaded = true
            return
        }
        val root = runCatching { JSONObject(f.readText()) }.getOrElse {
            loaded = true
            return
        }
        val obj = root.optJSONObject("items") ?: JSONObject()
        obj.keys().forEach { key ->
            val o = obj.optJSONObject(key) ?: return@forEach
            val e = parse(o) ?: return@forEach
            if (e.lines.isNotEmpty()) entries[key] = e
        }
        loaded = true
        Log.i(TAG, "直链缓存载入 ${entries.size} 条")
    }

    private fun parse(o: JSONObject): Entry? = runCatching {
        val lines = buildList {
            val arr = o.optJSONArray("lines") ?: return@buildList
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                val eps = buildList {
                    val ea = l.optJSONArray("episodes") ?: return@buildList
                    for (j in 0 until ea.length()) {
                        val ep = ea.optJSONObject(j) ?: continue
                        val url = ep.optString("url")
                        if (url.startsWith("http")) add(CmsApi.Episode(ep.optString("name"), url))
                    }
                }
                if (eps.isNotEmpty()) add(CmsApi.Line(l.optString("name"), eps))
            }
        }
        val h = buildMap {
            val ho = o.optJSONObject("headers") ?: return@buildMap
            ho.keys().forEach { k -> put(k, ho.optString(k)) }
        }
        Entry(lines, o.optInt("line_index"), o.optInt("episode_index"), h, o.optLong("saved_at"))
    }.getOrNull()

    /** 统一在播放器起播处调用：把这次真正能播的线路记下来。 */
    fun save(req: PlaybackHub.Request) {
        val id = req.libraryId?.takeIf { it.isNotBlank() } ?: return
        saveLines(id, req.lines, req.lineIndex, req.episodeIndex, req.headers)
    }

    /**
     * 详情页点收藏时也能记：这时片源已经搜到、但用户还没播过。
     * 不记的话，刚收藏的影视片点开仍要重新搜一遍片源。
     */
    fun saveLines(
        libraryId: String,
        lines: List<CmsApi.Line>,
        lineIndex: Int = 0,
        episodeIndex: Int = 0,
        headers: Map<String, String> = emptyMap(),
    ) {
        if (libraryId.isBlank()) return
        val usable = lines.map { line ->
            line.copy(episodes = line.episodes.filter { it.url.startsWith("http") })
        }.filter { it.episodes.isNotEmpty() }
        if (usable.isEmpty()) return

        val e = Entry(
            lines = usable,
            lineIndex = lineIndex.coerceAtLeast(0),
            episodeIndex = episodeIndex.coerceAtLeast(0),
            headers = headers.filterKeys { it.isNotBlank() },
            savedAt = System.currentTimeMillis(),
        )
        // 两种键都写：libraryId 原样 +（仅非短剧）去掉 cms: 前缀的裸 id 别名。
        // 短剧（drama:）id 与采集站数字 id 可能撞号，严禁混入 bare: 别名池。
        entries[libraryId] = e
        if (!libraryId.startsWith("drama:")) {
            val bare = libraryId.removePrefix("cms:")
            if (bare.isNotBlank() && bare != libraryId) entries["bare:$bare"] = e
        }

        // 队列模式（短剧连播）首集线路只是临时的，仍然值得记：下次至少能直接起播第一集。
        trim()
        io.launch { runCatching { writeDisk() } }
    }

    private fun trim() {
        if (entries.size <= MAX_ENTRIES) return
        val keep = entries.values.sortedByDescending { it.savedAt }.take(MAX_ENTRIES).toSet()
        entries.entries.removeIf { it.value !in keep }
    }

    private fun writeDisk() {
        val ctx = app ?: return
        val items = JSONObject()
        entries.forEach { (k, e) ->
            val lines = JSONArray()
            e.lines.forEach { l ->
                val eps = JSONArray()
                l.episodes.forEach { ep -> eps.put(JSONObject().put("name", ep.name).put("url", ep.url)) }
                lines.put(JSONObject().put("name", l.name).put("episodes", eps))
            }
            val h = JSONObject()
            e.headers.forEach { (k2, v) -> h.put(k2, v) }
            items.put(k, JSONObject()
                .put("lines", lines)
                .put("line_index", e.lineIndex)
                .put("episode_index", e.episodeIndex)
                .put("headers", h)
                .put("saved_at", e.savedAt))
        }
        val target = File(ctx.filesDir, FILE)
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        val payload = JSONObject().put("version", 1).put("items", items).toString()
        tmp.writeText(payload)
        if (!tmp.renameTo(target)) {
            target.writeText(payload)
            tmp.delete()
        }
    }

    /**
     * 反查直链。`itemId` 按前缀严格隔离：
     * - `drama:` 只查 `drama:` 键，避免与采集站数字 id 串台；
     * - `cms:` 查 `cms:` 与 `bare:`；
     * - 裸 id 查自身、`cms:` 与 `bare:`。
     */
    fun entryFor(itemId: String): Entry? {
        if (itemId.isBlank()) return null
        val keys = when {
            itemId.startsWith("drama:") -> listOf(itemId)
            itemId.startsWith("cms:") -> listOf(itemId, "bare:${itemId.removePrefix("cms:")}")
            else -> listOf(itemId, "cms:$itemId", "bare:$itemId")
        }
        keys.forEach { k -> entries[k]?.takeIf { it.lines.isNotEmpty() }?.let { return it } }
        return null
    }

    fun linesFor(itemId: String): List<CmsApi.Line> = entryFor(itemId)?.lines ?: emptyList()

    fun size(): Int = entries.size
}
