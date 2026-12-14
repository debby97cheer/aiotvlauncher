package dev.personal.tv.data

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * TMDB 片库缓存与本地索引。
 *
 * 与 [DoubanCatalog] 共用同一套 `Movie` 结构、`match()` 匹配器和磁盘快照格式，
 * 所以中文 / 拼音首字母 / 英文原名、筛选与分页的行为在两个源之间完全一致。
 * 差别只在数据来源：TMDB 需要 API Key，走 `Tmdb.proxy` 那条链路；没配 key 时
 * 整个模块不启用，首页与搜索自然回落到豆瓣源。
 *
 * TMDB 连不上时不抛错、不覆盖已有缓存：上层按「TMDB 优先，失败回退豆瓣」处理。
 */
object TmdbCatalog {

    private const val TAG = "TmdbCatalog"
    private const val FILE = "tmdb-catalog.json"
    private const val WEEK_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_MS = 30_000L

    private val index = ConcurrentHashMap<String, DoubanCatalog.Movie>()
    @Volatile private var loaded = false
    @Volatile private var started = false
    @Volatile private var lastBuiltAt = 0L
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var lastError: String? = null

    fun size(): Int = index.size
    fun all(): List<DoubanCatalog.Movie> = index.values.toList()
    fun lastBuiltAt(): Long = lastBuiltAt

    /** 设置页展示用：索引为 0 时必须说清是「没配 key」还是「通路不可达」。 */
    fun status(): String = when {
        !Tmdb.hasKey() -> "未配 TMDB API Key"
        index.isNotEmpty() -> "已建 ${index.size} 部"
        lastError != null -> "索引 0：$lastError"
        else -> "索引 0：尚未建成，正在后台重试"
    }

    /**
     * 启动后台建索引。
     *
     * 之前只在 `Douban.searchLocal()` 里惰性触发，用户如果只点设置页「测试连接」
     * 就永远不会启动，于是一直显示「TMDB 索引 0」。现在 Application 冷启动和
     * 测试连接都会显式触发；失败后放开 `started` 并做 30 秒节流，避免一次网络
     * 抖动把索引永久锁死在 0。
     */
    fun ensure(context: Context?, force: Boolean = false) {
        if (context == null || !Tmdb.hasKey()) return
        val now = System.currentTimeMillis()
        if (!force && (started || now - lastAttemptAt < RETRY_MS)) return
        started = true
        lastAttemptAt = now
        CoroutineScope(Dispatchers.IO).launch {
            val r = runCatching {
                init(context.applicationContext)
                buildIndex(context.applicationContext, force = force)
            }
            r.onFailure {
                lastError = "建索引异常：${it.message}"
                Log.w(TAG, lastError!!)
            }
            if (index.isEmpty()) started = false // 下次进来还能再试
            else lastError = null
        }
    }

    fun search(query: String, limit: Int = 40): List<DoubanCatalog.Movie> =
        DoubanCatalog.match(index.values, query, limit)

    suspend fun init(context: Context) = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        loaded = true
        val f = File(context.filesDir, FILE)
        if (!f.isFile) return@withContext
        runCatching {
            val root = JSONObject(f.readText())
            lastBuiltAt = root.optLong("built_at", 0L)
            val arr = root.optJSONArray("items") ?: return@withContext
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val title = o.optString("title").trim()
                if (id.isBlank() || title.isBlank()) continue
                // 写入 buildIndex 用的是 "tmdb:<id>"；这里必须用同一个键，
                // 否则重启后载入的条目与新建的条目在同一张表里两套 key，去重与配对全乱。
                index["tmdb:$id"] = DoubanCatalog.Movie(
                    id = "tmdb:$id",
                    title = title,
                    originalTitle = o.optString("original_title"),
                    year = o.optInt("year"),
                    rating = o.optDouble("rating"),
                    poster = o.optString("poster"),
                    desc = o.optString("desc"),
                    genres = o.optJSONArray("genres").strings(),
                    regions = o.optJSONArray("regions").strings(),
                )
            }
            Log.i(TAG, "TMDB 片库缓存载入 ${index.size} 部")
        }.onFailure { Log.w(TAG, "读 TMDB 片库缓存失败：${it.message}") }
    }

    /**
     * 分页拉 popular / top_rated（每类前 5 页，约 200 部起步）。
     * 一次失败就停，保留已有缓存；7 天内不重复建。
     */
    suspend fun buildIndex(context: Context, force: Boolean = false, pages: Int = 5): Int = withContext(Dispatchers.IO) {
        if (!Tmdb.hasKey()) return@withContext index.size
        if (!force && lastBuiltAt > 0 && System.currentTimeMillis() - lastBuiltAt < WEEK_MS && index.isNotEmpty()) {
            return@withContext index.size
        }
        val key = Tmdb.apiKey
        // 关键：必须走 Tmdb.apiBase()。项目默认通路是内置中转 api.tmdb.org，
        // 官方域名 api.themoviedb.org 在国内直连必超时 —— 之前本类把它写死成
        // 官方域名，于是每页都超时、索引永远 0，设置页还只显示一个光秃秃的「0」。
        val base = Tmdb.apiBase()
        // 只有「官方域名」通路才挂 TMDB 专用代理；内置/自建中转直连即可，
        // 挂上不可用的代理反而会把本来通的请求带崩。
        val proxy = Tmdb.proxy.takeIf {
            it.isNotBlank() && Tmdb.route == Tmdb.ROUTE_OFFICIAL
        }
        Log.i(TAG, "开始建索引：base=$base proxy=${proxy ?: "直连"}")
        lastError = null
        for (kind in listOf("popular", "top_rated")) {
            for (page in 1..pages.coerceAtLeast(1)) {
                val url = "$base/movie/$kind?api_key=$key&language=zh-CN&page=$page"
                val text = runCatching {
                    Http.getText(url, timeoutMs = 10_000, proxy = proxy, totalBudgetMs = 12_000)
                }.getOrElse {
                    lastError = "$base 的 $kind 第 $page 页不可达：${it.message}"
                    Log.w(TAG, "$lastError（保留已有缓存）")
                    break
                }
                val arr = runCatching { JSONObject(text).optJSONArray("results") }.getOrNull() ?: break
                if (arr.length() == 0) break
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    val title = o.optString("title").ifBlank { o.optString("name") }.trim()
                    if (id.isBlank() || title.isBlank()) continue
                    val poster = o.optString("poster_path").takeIf { it.isNotBlank() }
                        ?.let { "https://image.tmdb.org/t/p/w500$it" }.orEmpty()
                    index["tmdb:$id"] = DoubanCatalog.Movie(
                        id = "tmdb:$id",
                        title = title,
                        originalTitle = o.optString("original_title"),
                        year = o.optString("release_date").take(4).toIntOrNull() ?: 0,
                        rating = o.optDouble("vote_average", 0.0),
                        poster = poster,
                        desc = o.optString("overview"),
                        genres = emptyList(),
                        regions = listOf(o.optString("original_language").uppercase()),
                    )
                }
            }
        }
        if (index.isNotEmpty()) {
            lastBuiltAt = System.currentTimeMillis()
            save(context.applicationContext)
        }
        Log.i(TAG, "TMDB 建索引完成：${index.size} 部")
        index.size
    }

    private fun save(context: Context) {
        runCatching {
            val arr = JSONArray()
            index.values.forEach { m ->
                arr.put(JSONObject()
                    .put("id", m.id.removePrefix("tmdb:")).put("title", m.title)
                    .put("original_title", m.originalTitle).put("year", m.year)
                    .put("rating", m.rating).put("poster", m.poster).put("desc", m.desc)
                    .put("genres", JSONArray(m.genres)).put("regions", JSONArray(m.regions)))
            }
            File(context.filesDir, FILE).writeText(
                JSONObject().put("built_at", lastBuiltAt).put("items", arr).toString()
            )
        }.onFailure { Log.w(TAG, "TMDB 片库缓存写入失败：${it.message}") }
    }

    private fun JSONArray?.strings(): List<String> = buildList {
        this@strings ?: return@buildList
        for (i in 0 until this@strings.length()) {
            this@strings.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }

    /** 7 天缓存周期的单位是毫秒，避免各处自己算。 */
    fun cacheTtlMs(): Long = WEEK_MS
}
