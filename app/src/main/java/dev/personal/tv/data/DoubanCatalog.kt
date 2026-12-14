package dev.personal.tv.data

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 豆瓣片库与本地搜索索引（参考 SStudioTV 的 `dev/personal/tv/data` 分层思路，按协议自研）。
 *
 * ## 为什么要本地索引
 * 豆瓣没有公开全量 API，逐字搜索只能走 `subject_suggest`，命中率低、受风控影响，
 * 也没法做「类型 × 地区 × 年代 × 评分」筛选。SStudioTV 的做法是把一万多部片名
 * 先从榜单接口分页拉回本地建索引，再用本地索引做中文 / 拼音首字母 / 英文原名匹配。
 * 这里保留同样的结构，但：
 * - 所有片库条目都带 id / 评分 / 海报 / 简介，可直接喂给现有 `CmsApi.Item`；
 * - 索引存私有目录 JSON，进程重启不必重建；
 * - 首次启动后台增量建，`search-seed.json` 作为可选预置种子，装完即可搜。
 *
 * ## 请求链路
 * 不复用全局 `Http.getText`：那条链路在直连失败后会拿 TMDB 专用代理重试豆瓣，
 * 设备侧表现为 20 秒 timeout。这里用独立 OkHttp、直连、8 秒硬超时、不跟随重定向。
 */
object DoubanCatalog {

    private const val TAG = "DoubanCatalog"
    private const val HOST = "https://movie.douban.com"
    private const val SEARCH = "$HOST/j/search_subjects"
    private const val INDEX_FILE = "douban-catalog.json"
    private const val SEED_ASSET = "search-seed.json"
    private const val PAGE_SIZE = 20

    /** 榜单/分类标签：建索引时逐个分页拉，也用于找片的筛选维度。 */
    private val TAGS = listOf(
        "热门", "最新", "豆瓣高分", "冷门佳片", "华语", "欧美", "韩国", "日本",
        "动作", "喜剧", "爱情", "科幻", "悬疑", "犯罪", "恐怖", "成长",
        "动画", "纪录片", "剧情", "经典", "高分", "2020年代", "2010年代",
    )

    private val UA = "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    data class Movie(
        val id: String,
        val title: String,
        val originalTitle: String = "",
        val year: Int = 0,
        val rating: Double = 0.0,
        val poster: String = "",
        val desc: String = "",
        val genres: List<String> = emptyList(),
        val regions: List<String> = emptyList(),
        val url: String = "",
    )

    data class Filter(
        val genre: String? = null,
        val region: String? = null,
        val decade: String? = null,
        val minRating: Double = 0.0,
    )

    /** id → 条目。内存索引恒为唯一数据源，磁盘只是它的快照。 */
    private val index = ConcurrentHashMap<String, Movie>()
    @Volatile private var loaded = false
    @Volatile private var building = false
    @Volatile private var lastBuiltAt = 0L

    /** 汉字 → 拼音首字母，来自 App 自带的 assets/pinyin.tsv（与输入法共用一份数据）。 */
    private val initials = HashMap<Char, Char>()

    fun size(): Int = index.size
    fun lastBuiltAt(): Long = lastBuiltAt
    fun isBuilding(): Boolean = building

    /** 冷启动读磁盘索引 + 可选种子 + 拼音表。全程 IO 线程，不阻塞首帧。 */
    suspend fun init(context: Context) = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        loaded = true
        val app = context.applicationContext
        loadPinyin(app)
        runCatching { readDisk(app) }.onFailure { Log.w(TAG, "读片库缓存失败：${it.message}") }
        if (index.isEmpty()) runCatching { readSeed(app) }.onFailure {
            Log.w(TAG, "读预置索引失败：${it.message}")
        }
        Log.i(TAG, "片库就绪：${index.size} 部（最后建索引 ${lastBuiltAt}）")
    }

    private fun loadPinyin(context: Context) {
        runCatching {
            context.assets.open("pinyin.tsv").bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size < 3) return@forEach
                    val initial = parts[1].firstOrNull() ?: return@forEach
                    parts[2].forEach { ch -> initials.putIfAbsent(ch, initial.uppercaseChar()) }
                }
            }
        }.onFailure { Log.w(TAG, "拼音表不可用：${it.message}") }
    }

    private fun readDisk(context: Context) {
        val f = File(context.filesDir, INDEX_FILE)
        if (!f.isFile) return
        val root = JSONObject(f.readText())
        lastBuiltAt = root.optLong("built_at", 0L)
        mergeArray(root.optJSONArray("items"))
    }

    private fun readSeed(context: Context) {
        runCatching {
            context.assets.open(SEED_ASSET).bufferedReader().use { it.readText() }
        }.getOrNull()?.let { text ->
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return
            mergeArray(root.optJSONArray("items"))
            Log.i(TAG, "预置索引导入 ${index.size} 部")
        }
    }

    private fun mergeArray(arr: JSONArray?) {
        arr ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val title = o.optString("title").trim()
            if (id.isBlank() || title.isBlank()) continue
            index[id] = Movie(
                id = id,
                title = title,
                originalTitle = o.optString("original_title").trim(),
                year = o.optInt("year", 0),
                rating = o.optDouble("rating", 0.0),
                poster = o.optString("poster").trim(),
                desc = o.optString("desc").trim(),
                genres = o.optJSONArray("genres").toStringList(),
                regions = o.optJSONArray("regions").toStringList(),
                url = o.optString("url").trim(),
            )
        }
    }

    private fun JSONArray?.toStringList(): List<String> = buildList {
        this@toStringList ?: return@buildList
        for (i in 0 until this@toStringList.length()) {
            this@toStringList.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }

    /**
     * 后台增量建索引：按标签分页拉 `j/search_subjects`，每拉完一批就落一次盘。
     * 重复调用安全；7 天内已建过则跳过（与 SStudioTV 的更新周期一致）。
     */
    suspend fun buildIndex(context: Context, force: Boolean = false): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        val week = 7L * 24 * 3600 * 1000
        if (!force && lastBuiltAt > 0 && System.currentTimeMillis() - lastBuiltAt < week && index.size > 500) {
            return@withContext index.size
        }
        if (building) return@withContext index.size
        building = true
        try {
            for (tag in TAGS) {
                for (page in 0 until 5) {
                    val url = "$SEARCH?type=movie&tag=${q(tag)}&sort=recommend" +
                        "&page_limit=$PAGE_SIZE&page_start=${page * PAGE_SIZE}"
                    val text = get(url) ?: break
                    val arr = runCatching { JSONObject(text).optJSONArray("subjects") }.getOrNull()
                        ?: break
                    if (arr.length() == 0) break
                    val out = JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id").trim()
                        val title = o.optString("title").trim()
                        if (id.isBlank() || title.isBlank()) continue
                        index[id] = Movie(
                            id = id,
                            title = title,
                            year = o.optString("year").take(4).toIntOrNull() ?: 0,
                            rating = o.optDouble("rate", 0.0),
                            poster = o.optString("cover").ifBlank { o.optString("cover_url") },
                            url = o.optString("url"),
                            genres = listOf(tag),
                        )
                        out.put(o)
                    }
                    if (arr.length() < PAGE_SIZE) break
                }
            }
            lastBuiltAt = System.currentTimeMillis()
            saveDisk(app)
            Log.i(TAG, "建索引完成：${index.size} 部")
        } finally {
            building = false
        }
        index.size
    }

    private fun saveDisk(context: Context) {
        runCatching {
            val root = JSONObject().put("built_at", lastBuiltAt)
            val arr = JSONArray()
            index.values.forEach { m ->
                arr.put(JSONObject()
                    .put("id", m.id).put("title", m.title)
                    .put("original_title", m.originalTitle)
                    .put("year", m.year).put("rating", m.rating)
                    .put("poster", m.poster).put("desc", m.desc)
                    .put("genres", JSONArray(m.genres)).put("regions", JSONArray(m.regions))
                    .put("url", m.url))
            }
            root.put("items", arr)
            File(context.filesDir, INDEX_FILE).writeText(root.toString())
        }.onFailure { Log.w(TAG, "片库缓存写入失败：${it.message}") }
    }

    /** 独立 GET：直连、不跟随重定向，失败返回 null 并记日志。 */
    fun get(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "$HOST/")
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (!r.isSuccessful || body.isBlank()) {
                    Log.w(TAG, "GET ${url.substringAfter(HOST)} → HTTP ${r.code} / ${body.length}B")
                    null
                } else body
            }
        } catch (e: Exception) {
            Log.w(TAG, "GET ${url.substringAfter(HOST)} → ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    fun all(): List<Movie> = index.values.toList()

    /** 中文 / 拼音首字母（ZHZ→甄嬛传）/ 英文原名（gentleman→绅士们）三路匹配。 */
    fun search(query: String, limit: Int = 40): List<Movie> = match(index.values, query, limit)

    /**
     * 与数据源无关的匹配器：TMDB 片库缓存也走这一套，保证两个源的中文 / 拼音 /
     * 英文原名行为一致，不出现「豆瓣搜得到、TMDB 搜不到」的口径差异。
     */
    fun match(rows: Collection<Movie>, query: String, limit: Int = 40): List<Movie> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val ascii = q.all { it.code < 128 }
        val upper = q.uppercase()
        return rows.asSequence()
            .map { m ->
                val score = when {
                    m.title.equals(q, true) -> 1000
                    ascii && m.originalTitle.contains(q, true) -> 900
                    m.title.contains(q, true) -> 700 - (m.title.length - q.length).coerceAtLeast(0)
                    ascii && pinyinInitials(m.title).startsWith(upper) -> 600
                    ascii && pinyinInitials(m.title).contains(upper) -> 400
                    else -> 0
                }
                m to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
    }

    private fun pinyinInitials(title: String): String = buildString {
        title.forEach { ch ->
            val c = initials[ch]
            if (c != null && c.isLetter()) append(c)
            else if (ch.isLetter()) append(ch.uppercaseChar())
        }
    }

    /** 类型 × 地区 × 年代 × 评分筛选 + 本地分页（不做网络请求，翻页不卡）。 */
    fun browse(filter: Filter, page: Int, pageSize: Int = 24): Pair<List<Movie>, Boolean> {
        val rows = index.values.asSequence()
            .filter { m -> filter.genre.isNullOrBlank() || m.genres.any { it.contains(filter.genre, true) } }
            .filter { m -> filter.region.isNullOrBlank() || m.regions.any { it.contains(filter.region, true) } }
            .filter { m -> filter.minRating <= 0 || m.rating >= filter.minRating }
            .filter { m ->
                val decade = filter.decade?.filter { it.isDigit() }?.toIntOrNull()
                decade == null || (m.year > 0 && m.year / 10 * 10 == decade)
            }
            .sortedWith(compareByDescending<Movie> { it.rating }.thenByDescending { it.year })
            .toList()
        val from = (page.coerceAtLeast(1) - 1) * pageSize
        if (from >= rows.size) return emptyList<Movie>() to false
        return rows.subList(from, minOf(from + pageSize, rows.size)) to (from + pageSize < rows.size)
    }

    /** 最近热门：按评分与年份排序的本地快照，同样走分页。 */
    fun hot(page: Int, pageSize: Int = 24): Pair<List<Movie>, Boolean> =
        browse(Filter(), page, pageSize)

    /** 找类似：同类型优先、年代接近、评分接近，用本地索引算，不额外打网络。 */
    fun similar(movie: Movie, limit: Int = 12): List<Movie> = index.values.asSequence()
        .filter { it.id != movie.id }
        .map { m ->
            val genreHit = m.genres.intersect(movie.genres.toSet()).size * 30
            val yearGap = kotlin.math.abs(m.year - movie.year).coerceAtMost(40)
            val ratingGap = kotlin.math.abs(m.rating - movie.rating) * 20
            m to (genreHit + m.rating * 5 - yearGap - ratingGap)
        }
        .sortedByDescending { it.second }
        .take(limit)
        .map { it.first }
        .toList()

    /** 取一条用于元数据补全：标题精确或包含匹配，年份对得上优先。 */
    fun find(title: String, year: String? = null): Movie? = search(title, 8)
        .sortedByDescending { m ->
            (if (m.title == title) 100 else 0) +
                (if (year != null && m.year.toString() == year.take(4)) 50 else 0) + m.rating
        }
        .firstOrNull()

    private fun q(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
