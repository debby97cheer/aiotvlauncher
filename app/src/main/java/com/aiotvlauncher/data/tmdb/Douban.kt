package com.aiotvlauncher.data.tmdb

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import dev.personal.tv.data.DoubanCatalog
import dev.personal.tv.data.TmdbCatalog
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 豆瓣元数据（社区 JSON 源 / 自建代理）。
 *
 * 豆瓣没有公开 API，README 里一直挂着「需要社区 JS 源地址」。这里不假定某一种
 * 源的返回格式：地址可配置，兼容 {q} 模板与 ?q= 查询串，响应兼容
 * subjects[] / list[] / data.list[] / 根数组，字段名做多套兜底。
 *
 * 定位是 **TMDB 的补充与兜底，且只补缺、不覆盖**：TMDB / 采集站已经给出的
 * 海报、简介、评分一律保留，豆瓣只往空位里填（冷门片、中文片、TMDB 不可用），
 * 并在详情页用 ratingSource 标出「豆瓣」，不把两个来源混在一起说成 TMDB。
 */
object Douban {

    private const val TAG = "Douban"

    /** 只缓存"查到了"的结果；null（超时/风控/源失效）不写，避免一次失败就把一部片子判死。 */
    private val cache = HashMap<String, Info>()
    /** Hero 高清横版剧照缓存：subjectId -> backdropUrl。 */
    private val backdropCache = HashMap<String, String>()

    data class Info(
        val title: String,
        val rating: Double?,
        val poster: String?,
        val backdrop: String?,
        val desc: String?,
        val year: String?,
    )

    /** 设置页填的优先，其次订阅配置里的 douban 字段；相对路径按订阅地址解析。 */
    fun url(): String {
        val raw = ProviderHub.doubanUrl.trim().ifBlank { TvBoxStore.config?.douban.orEmpty() }.trim()
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://", true)) return raw
        val base = TvBoxStore.baseUrl.takeIf { it.startsWith("http") }
        return runCatching { com.aiotvlauncher.data.providers.LiveRepository.resolve(base, raw) }
            .getOrDefault(raw)
    }
    /**
     * 4.5：没填自定义源时走**内置豆瓣接口**（豆瓣网页自己用的两个公开 JSON 端点）：
     *   GET movie.douban.com/j/subject_suggest?q=关键词      → 搜索建议（id/title/year/img）
     *   GET movie.douban.com/j/subject_abstract?subject_id=  → 评分 / 短评 / 类型 / 地区
     * 两个都不需要 key，只要带上浏览器 UA 与 Referer。
     */
    private const val BUILTIN_SUGGEST = "https://movie.douban.com/j/subject_suggest?q={q}"
    private const val BUILTIN_SEARCH = "https://movie.douban.com/j/search_subjects"
    private const val BUILTIN_ABSTRACT = "https://movie.douban.com/j/subject_abstract?subject_id="

    /**
     * 首次启动在后台建本地片库索引。SStudioTV 的做法是「预置种子 + 后台增量建」，
     * 这里由 Application 调一次，不阻塞首帧；7 天内已建过会自动跳过。
     */
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                DoubanCatalog.init(app)
                DoubanCatalog.buildIndex(app)
            }.onFailure { Log.w(TAG, "建索引失败：${it.message}") }
        }
        // TMDB 索引在冷启动就建：Application.onCreate 已先调 Tmdb.loadProxy()，
        // key 与通路这时都已就绪。以前只靠 searchLocal() 惰性触发，用户不搜片名
        // 就永远不会启动，设置页一直显示「TMDB 索引 0」。
        TmdbCatalog.ensure(app)
    }

    /** 本地索引规模，设置页/诊断页展示用。 */
    fun indexSize(): Int = DoubanCatalog.size() + TmdbCatalog.size()

    /**
     * 按 SStudioTV 思路做本地索引搜索：中文、拼音首字母、英文原名。
     * 数据源规则：**没填 TMDB key 时只用豆瓣**；填了 key 则 TMDB 结果排前，
     * 豆瓣结果补在后面（TMDB 连不上或没建索引时自动只剩豆瓣，等于回退）。
     */
    fun searchLocal(query: String, limit: Int = 40): List<DoubanCatalog.Movie> {
        TmdbCatalog.ensure(appContext)
        val tmdb = if (Tmdb.hasKey()) TmdbCatalog.search(query, limit) else emptyList()
        val douban = DoubanCatalog.search(query, limit)
        return (tmdb + douban)
            .distinctBy { it.title + "|" + it.year }
            .take(limit)
    }

    /** 按类型 × 地区 × 年代 × 评分筛选，结果来自本地片库，翻页不发网络请求。 */
    fun browseLocal(
        genre: String? = null,
        region: String? = null,
        decade: String? = null,
        minRating: Double = 0.0,
        page: Int = 1,
        pageSize: Int = 24,
    ) = DoubanCatalog.browse(
        DoubanCatalog.Filter(genre, region, decade, minRating), page, pageSize
    )

    /** 最近热门：本地片库按评分/年份排序分页。 */
    fun hot(page: Int = 1, pageSize: Int = 24) = DoubanCatalog.hot(page, pageSize)

    /** 找类似：本地按类型 / 年代 / 评分算相似度，不额外请求网络。 */
    fun similar(title: String, year: String? = null, limit: Int = 12) =
        DoubanCatalog.find(title, year)?.let { DoubanCatalog.similar(it, limit) } ?: emptyList()
    private val BROWSER_HEADERS = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Safari/537.36",
        "Referer" to "https://movie.douban.com/",
        "Accept" to "application/json, text/plain, */*",
    )

    /** 没填自定义源也算配置好了：内置接口兜底。 */
    fun configured(): Boolean = true

    /** 当前是不是在用内置接口（设置页要据此显示"内置"而不是"未设置"）。 */
    fun usingBuiltin(): Boolean = url().isBlank()

    fun clear() = cache.clear()

    suspend fun test(): Result<String> = runCatching {
        if (!configured()) error("还没填豆瓣源地址")
        // 设置页测的是「我配的这个源」：不能用内置接口的回落结果冒充自定义源可用
        val info = (if (usingBuiltin()) {
            search("流浪地球", null)
        } else {
            runCatching { searchCustom("流浪地球", null) }
                .getOrElse { error("自定义源请求失败：${it.message}") }
        }) ?: error(
            if (usingBuiltin()) {
                "内置豆瓣端点不可达且本地索引为空。豆瓣请求走独立直连客户端（不挂 TMDB 代理），" +
                    "请检查设备网络或 DNS；日志 TAG=DoubanCatalog 会打印每个端点的 HTTP 码"
            } else {
                "自定义源与内置端点都没解析出条目：${url()}"
            }
        )
        // 「测试连接」顺带把 TMDB 索引真正建起来：同步抓一页，点完立刻能看到
        // 真实数字；全量（每类 5 页）继续由后台 ensure 跑。失败时 status() 会
        // 带上通路与错误原因，不再只显示一个让人困惑的「0」。
        val ctx = appContext
        TmdbCatalog.ensure(ctx)
        val tmdbState = if (Tmdb.hasKey()) {
            ctx?.let {
                runCatching { TmdbCatalog.buildIndex(it, force = true, pages = 1) }
                    .onFailure { e -> Log.w(TAG, "TMDB 快速建索引失败：${e.message}") }
            }
            " · TMDB ${TmdbCatalog.status()}"
        } else " · 未配 TMDB，按规则使用豆瓣"

        "豆瓣源可用 · ${info.title} " +
            "${info.rating?.let { "%.1f 分".format(it) } ?: "（无评分）"}" +
            " · 豆瓣索引 ${DoubanCatalog.size()} 部" + tmdbState
    }

    /**
     * 补元数据。豆瓣定位是「只补缺、不覆盖」：采集站 / TMDB 已经给出的字段
     * （海报、剧照、简介、年份、评分）一律保留，豆瓣只往空位里填。
     * 否则一个质量差的社区源会把精心匹配的 TMDB 剧照和简介冲掉。
     *
     * 唯一的例外是**豆瓣评分**：它总是独立写进 [CmsApi.Item.doubanRating]，
     * 不管 `rating` 里是不是已经有 TMDB 分。详情页靠这两个独立字段并排画角标，
     * 复用同一个 `rating` 只会让后写入的一方把前一方覆盖掉。
     */
    suspend fun enrich(item: CmsApi.Item): CmsApi.Item {
        val info = lookup(item) ?: return item

        val doubanRated = item.rating == null && info.rating != null
        return item.copy(
            // 采集站常把「没图」写成空字符串而不是 null，只判 null 会漏补
            pic = item.pic?.takeIf { it.isNotBlank() } ?: info.poster,
            backdrop = item.backdrop?.takeIf { it.isNotBlank() } ?: info.backdrop,
            desc = item.desc?.takeIf { it.length > 10 }
                ?: info.desc?.takeIf { it.length > 10 },
            year = item.year ?: info.year,
            rating = item.rating ?: info.rating,
            ratingSource = if (doubanRated) "豆瓣" else item.ratingSource,
            // 豆瓣评分单独留一份：TMDB 分已在时也带上，详情页做双评分角标
            doubanRating = info.rating ?: item.doubanRating,
        )
    }

    /**
     * 统一查询入口：命中缓存直接用，成功才写缓存。
     *
     * 旧实现把 null 也写进缓存，一次超时 / 风控就把这部片子的豆瓣分永久判死
     * （进程不重启就再也不发请求），表现正是「详情页只剩 TMDB 一个角标」。
     */
    private suspend fun lookup(item: CmsApi.Item): Info? {
        if (!configured()) return null
        val key = cleanTitle(item.name) + "|" + item.year.orEmpty()
        cache[key]?.let { return it }

        val found = runCatching { search(cleanTitle(item.name), item.year) }
            .onFailure { Log.w(TAG, "豆瓣查询失败「${item.name}」：${it.message}") }
            .getOrNull()
        // 查不到也要留一行日志：详情页只剩 TMDB 角标时，日志里能直接看到是"没匹配"还是"请求挂了"
        if (found == null) Log.d(TAG, "豆瓣无匹配「${item.name}」year=${item.year}")
        if (found != null) cache[key] = found
        return found
    }

    private suspend fun search(query: String, year: String?): Info? {
        if (usingBuiltin()) return builtinSearch(query, year)
        // 订阅/设置里配的自定义源经常整站失效（换域名、被墙、返回 HTML 登录页）。
        // 这时不能让豆瓣分整个消失：有一次失败就退回内置 movie.douban.com 再试一次。
        val fromCustom = runCatching { searchCustom(query, year) }
            .onFailure { Log.w(TAG, "自定义豆瓣源不可用（${url()}）：${it.message}，回退内置接口") }
            .getOrNull()
        return fromCustom ?: builtinSearch(query, year)
    }

    /** 自定义 JSON 源：地址可配，返回格式不假定，字段名多套兜底。 */
    private suspend fun searchCustom(query: String, year: String?): Info? {
        val base = url()
        val q = URLEncoder.encode(query, "UTF-8")
        val target = when {
            base.contains("{q}") -> base.replace("{q}", q)
            base.contains("?") -> "$base&q=$q" + (year?.let { "&year=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
            else -> "$base?q=$q" + (year?.let { "&year=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
        }
        val text = Http.getText(target, timeoutMs = 10_000)
        val arr = findArray(text) ?: return null

        var best: Info? = null
        var bestScore = 0.0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.str("title") ?: o.str("name") ?: continue
            val score = nameScore(query, title)
            if (score <= bestScore) continue
            bestScore = score
            best = Info(
                title = title,
                rating = o.rating(),
                poster = o.str("cover") ?: o.str("poster") ?: o.str("pic")
                    ?: o.str("image") ?: o.str("cover_url"),
                backdrop = o.str("backdrop") ?: o.str("backdrop_url"),
                desc = o.str("intro") ?: o.str("desc") ?: o.str("overview") ?: o.str("summary"),
                year = o.str("year") ?: o.str("date")?.take(4),
            )
        }
        return best?.takeIf { bestScore >= 50 }
    }

    private fun findArray(text: String): JSONArray? {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrNull()
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        return root.optJSONArray("subjects")
            ?: root.optJSONArray("list")
            ?: root.optJSONArray("items")
            ?: root.optJSONObject("data")?.let { d ->
                d.optJSONArray("subjects") ?: d.optJSONArray("list") ?: d.optJSONArray("items")
            }
    }

    /**
     * 内置豆瓣：先 search_suggest 找条目，再用 subject_abstract 补评分。
     * 只取名字最像的那条；评分是豆瓣自己的 10 分制，写进 Info.rating。
     */
    private suspend fun builtinSearch(query: String, year: String?): Info? = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(query, "UTF-8")
        // 端点 1：官网搜索建议。走独立直连客户端，避开全局 Http 的「TMDB 代理回退」——
        // 那条链路在设备侧表现为豆瓣测试连 timeout 20 秒。
        var arr = DoubanCatalog.get(BUILTIN_SUGGEST.replace("{q}", q))
            ?.let { runCatching { JSONArray(it.trim()) }.getOrNull() }
        // 端点 2：榜单检索（subject_suggest 被风控时仍可能可用）
        if (arr == null || arr.length() == 0) {
            Log.w(TAG, "subject_suggest 不可用，回退 search_subjects")
            arr = DoubanCatalog.get("$BUILTIN_SEARCH?type=movie&tag=$q&page_limit=20&page_start=0")
                ?.let { runCatching { JSONObject(it).optJSONArray("subjects") }.getOrNull() }
        }
        // 端点 3：本地片库索引（中文 / 拼音首字母 / 英文原名），离线也能出结果
        if (arr == null || arr.length() == 0) {
            Log.w(TAG, "内置端点均不可用，改用本地片库索引（${DoubanCatalog.size()} 部）")
            return@withContext DoubanCatalog.find(query, year)?.toInfo()
        }

        var best: JSONObject? = null
        var bestId = ""
        var bestScore = 0.0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").ifBlank { o.optString("name") }
            var score = nameScore(query, title)
            if (year != null && o.optString("year").startsWith(year.take(4))) score += 12
            if (score > bestScore) {
                bestScore = score
                best = o
                bestId = o.optString("id")
            }
        }
        if (bestScore < 50) return@withContext null
        val winner = best ?: return@withContext null

        var rating: Double? = null
        var desc: String? = null
        if (bestId.isNotBlank()) {
            runCatching {
                val text = DoubanCatalog.get(BUILTIN_ABSTRACT + bestId) ?: return@runCatching
                val subject = JSONObject(text).optJSONObject("subject") ?: return@runCatching
                rating = subject.optString("rate").toDoubleOrNull()
                desc = subject.optJSONObject("short_comment")?.optString("content")
                    ?.takeIf { it.length > 20 }
            }
        }
        // 评分端点失败时用本地片库已存的评分补上，详情页仍有豆瓣分
        if (rating == null) rating = DoubanCatalog.find(query, year)?.rating?.takeIf { it > 0 }

        Info(
            title = winner.optString("title"),
            rating = rating,
            poster = (winner.optString("img").ifBlank { winner.optString("cover") })
                .takeIf { it.startsWith("http") },
            backdrop = null,
            desc = desc,
            year = winner.optString("year").takeIf { it.length >= 4 },
        )
    }

    private fun DoubanCatalog.Movie.toInfo(): Info = Info(
        title = title,
        rating = rating.takeIf { it > 0 },
        poster = poster.takeIf { it.startsWith("http") },
        backdrop = null,
        desc = desc.takeIf { it.isNotBlank() },
        year = year.takeIf { it > 0 }?.toString(),
    )

    private fun nameScore(query: String, title: String): Double {
        val a = query.replace(" ", "").lowercase()
        val b = title.replace(" ", "").lowercase()
        return when {
            a.isEmpty() || b.isEmpty() -> 0.0
            a == b -> 100.0
            a.contains(b) || b.contains(a) -> 80.0
            else -> {
                val common = a.filter { it in b }.length
                if (common.toDouble() / a.length >= 0.6) 55.0 else 0.0
            }
        }
    }

    /** 兼容 10 分制的 "7.9" / {"value":7.9} / 5 分制的 vote_average。 */
    private fun JSONObject.rating(): Double? {
        val raw = opt("rate") ?: opt("rating") ?: opt("score") ?: opt("vote_average")
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            is JSONObject -> (raw.opt("value") as? Number)?.toDouble()
                ?: raw.optString("value").toDoubleOrNull()
            else -> null
        } ?: return null
        if (value <= 0) return null
        // 5 分制（TMDB 风格）转成 10 分制，避免详情页出现 "4.3 分" 这种误读
        return if (value <= 5.0 && opt("vote_average") != null) value * 2 else value
    }

    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && it != "null" }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(Regex("""[（(【\[].*?[）)】\]]"""), " ")
        .replace(Regex("第[一二三四五六七八九十0-9]+季"), " ")
        .replace(Regex("(?i)\\b(4k|1080p|720p|hdr|web-?dl|bluray)\\b"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private const val BUILTIN_CHART =
        "https://movie.douban.com/j/search_subjects?type={type}&tag={tag}&sort=recommend&page_limit={limit}&page_start=0"

    /**
     * 豆瓣榜单：不需要任何 API Key，返回带 `cover` 海报与 10 分制评分的条目。
     *
     * 用途是 **TMDB 没配置时的整页兜底**：没填 key 时 TMDB 的 trending/popular
     * 一条也拿不到，首页和分类页会只剩文字或黑块。豆瓣这条公开端点自带海报，
     * 正好补上"有片可看"的第一屏。
     *
     * 条目没有播放线路：点进详情页后由 SourceFinder 按片名去订阅源里找片源，
     * 这与 TMDB 条目（`tmdb:` 开头）的处理路径一致。
     */
    suspend fun chart(
        tag: String = "热门",
        tv: Boolean = false,
        limit: Int = 20,
    ): List<CmsApi.Item> = withContext(Dispatchers.IO) {
        fun fromNetwork(arr: JSONArray): List<CmsApi.Item> =
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val title = o.optString("title").takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val rawCover = o.optString("cover").takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val cover = upgradePosterUrl(rawCover) ?: rawCover
                CmsApi.Item(
                    id = "douban:" + o.optString("id"),
                    name = title,
                    pic = cover,
                    remarks = o.optString("rate").takeIf { it.isNotBlank() },
                    year = null,
                    area = null,
                    typeName = if (tv) "剧集" else "电影",
                    desc = null,
                    lines = emptyList(),
                    rating = o.optString("rate").toDoubleOrNull(),
                    ratingSource = "豆瓣",
                    doubanRating = o.optString("rate").toDoubleOrNull(),
                )
            }

        runCatching {
            val url = BUILTIN_CHART
                .replace("{type}", if (tv) "tv" else "movie")
                .replace("{tag}", URLEncoder.encode(tag, "UTF-8"))
                .replace("{limit}", limit.toString())
            // 与 builtinSearch 同一条独立直连链路：首页/找片以前走 Http.getText，
            // 直连失败会拿 TMDB 代理重试豆瓣，设备侧就是整屏空白 + timeout。
            val text = DoubanCatalog.get(url)
            val arr = text?.let { runCatching { JSONObject(it).optJSONArray("subjects") }.getOrNull() }
            if (arr != null && arr.length() > 0) {
                return@withContext fromNetwork(arr)
            }
            // 网络不可用 → 本地片库：按类型/地区/评分筛选，翻页不发请求（不卡）
            Log.w(TAG, "豆瓣榜单不可用（$tag），回退本地片库 ${DoubanCatalog.size()} 部")
            val generic = tag in setOf("热门", "最新", "豆瓣高分", "冷门佳片", "经典", "高分")
            val filter = DoubanCatalog.Filter(
                genre = if (generic) null else tag,
                minRating = if (tag == "豆瓣高分" || tag == "高分") 8.0 else 0.0,
            )
            val (rows, _) = DoubanCatalog.browse(filter, 1, limit)
            rows.map { m ->
                CmsApi.Item(
                    id = "douban:" + m.id,
                    name = m.title,
                    pic = upgradePosterUrl(m.poster) ?: m.poster,
                    remarks = m.rating.takeIf { it > 0 }?.let { "%.1f".format(it) },
                    year = m.year.takeIf { it > 0 }?.toString(),
                    area = m.regions.firstOrNull(),
                    typeName = if (tv) "剧集" else "电影",
                    desc = m.desc.takeIf { it.isNotBlank() },
                    lines = emptyList(),
                    rating = m.rating.takeIf { it > 0 },
                    ratingSource = "豆瓣",
                    doubanRating = m.rating.takeIf { it > 0 },
                )
            }
        }.getOrElse {
            Log.w(TAG, "豆瓣榜单失败（$tag）：${it.message}")
            emptyList()
        }
    }

    /**
     * 批量补缺图：只处理 `pic` 为空的条目，并发上限 [max] 条。
     *
     * 首页/分类页一屏几十个条目，逐个按片名搜豆瓣会打几十个请求；
     * 这里限流 + 并发，且失败一律保留原条目（订阅源自带的海报优先，不覆盖）。
     */
    suspend fun enrichMissing(
        items: List<CmsApi.Item>,
        max: Int = 6,
    ): List<CmsApi.Item> = coroutineScope {
        val effectiveMax = if (com.aiotvlauncher.data.prefs.DevicePerf.isLowEndCached()) minOf(max, 3) else max
        val missing = items.indices.filter { items[it].pic.isNullOrBlank() }.take(effectiveMax)
        if (missing.isEmpty()) return@coroutineScope items
        val patched = missing.associateWith { idx ->
            async(Dispatchers.IO) { runCatching { enrich(items[idx]) }.getOrDefault(items[idx]) }
        }.mapValues { it.value.await() }
        items.mapIndexed { idx, item -> patched[idx] ?: item }
    }

    /**
     * 将豆瓣低清缩略图（`s_ratio_poster` / `sqxs` / `m`）升级为官方高清大图（`l`）；
     * `Images.kt` 拦截器在 `/view/photo/l/` 偶发 404/403 时会自动回落原 `s_ratio_poster` 兜底。
     */
    fun upgradePosterUrl(url: String?): String? {
        if (url.isNullOrBlank()) return url
        if (!url.contains("doubanio.com", ignoreCase = true)) return url
        return url
            .replace("/view/photo/s_ratio_poster/", "/view/photo/l/")
            .replace("/view/photo/sqxs/", "/view/photo/l/")
            .replace("/view/photo/m/", "/view/photo/l/")
    }

    /**
     * 无 TMDB API Key 时为影视首页 Hero 获取官方高清横版剧照（Still）：
     * 1. 优先查豆瓣官方 Rexxar 剧照接口，筛选 `width > height` 的横版高清剧照（1080p+）；
     * 2. 次选解析豆瓣剧照页 HTML 提取官方剧照并升级 `/view/photo/l/`；
     * 3. 以上均不可用时回退官方高清海报（`/view/photo/l/`），原豆瓣缩略图做最终冗余兜底。
     */
    suspend fun fetchHeroBackdrop(item: CmsApi.Item): CmsApi.Item = withContext(Dispatchers.IO) {
        if (!item.backdrop.isNullOrBlank()) return@withContext item
        val upgradedPic = upgradePosterUrl(item.pic) ?: item.pic
        val subjectId = resolveSubjectId(item)
        if (subjectId.isNullOrBlank()) {
            return@withContext if (upgradedPic != item.pic) item.copy(pic = upgradedPic) else item
        }
        backdropCache[subjectId]?.let { cached ->
            return@withContext item.copy(pic = upgradedPic, backdrop = cached)
        }
        val isTv = item.typeName?.contains("剧") == true
        val still = fetchRexxarStill(subjectId, isTv)
            ?: fetchRexxarStill(subjectId, !isTv)
            ?: fetchPhotosHtmlStill(subjectId)
        val bestBackdrop = still ?: upgradedPic
        if (!still.isNullOrBlank()) {
            backdropCache[subjectId] = still
        }
        item.copy(pic = upgradedPic, backdrop = bestBackdrop)
    }

    private suspend fun resolveSubjectId(item: CmsApi.Item): String? {
        if (item.id.startsWith("douban:")) {
            val id = item.id.removePrefix("douban:").trim()
            if (id.all { it.isDigit() } && id.isNotEmpty()) return id
        }
        val q = cleanTitle(item.name).ifBlank { item.name.trim() }
        if (q.isBlank()) return null
        val url = BUILTIN_SUGGEST.replace("{q}", URLEncoder.encode(q, "UTF-8"))
        val text = DoubanCatalog.get(url) ?: return null
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            if (id.all { it.isDigit() } && id.isNotEmpty()) return id
        }
        return null
    }

    private suspend fun fetchRexxarStill(subjectId: String, isTv: Boolean): String? {
        val kind = if (isTv) "tv" else "movie"
        val url = "https://m.douban.com/rexxar/api/v2/$kind/$subjectId/photos?type=S&start=0&count=8"
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148",
            "Referer" to "https://m.douban.com/movie/subject/$subjectId/",
            "Accept" to "application/json, text/plain, */*",
        )
        val text = runCatching { Http.getText(url, headers = headers) }.getOrNull() ?: return null
        val photos = runCatching { JSONObject(text).optJSONArray("photos") }.getOrNull() ?: return null
        var bestLandscape: Pair<Int, String>? = null
        var firstAny: String? = null
        for (i in 0 until photos.length()) {
            val p = photos.optJSONObject(i) ?: continue
            val img = p.optJSONObject("image") ?: continue
            val large = img.optJSONObject("large") ?: img.optJSONObject("normal") ?: continue
            val rawUrl = large.optString("url").takeIf { it.startsWith("http") } ?: continue
            val hiUrl = upgradePosterUrl(rawUrl) ?: rawUrl
            if (firstAny == null) firstAny = hiUrl
            val w = large.optInt("width", 0)
            val h = large.optInt("height", 0)
            if (w > h && w >= 600) {
                if (bestLandscape == null || w > bestLandscape.first) {
                    bestLandscape = w to hiUrl
                }
            }
        }
        return bestLandscape?.second ?: firstAny
    }

    private fun fetchPhotosHtmlStill(subjectId: String): String? {
        val url = "https://movie.douban.com/subject/$subjectId/photos?type=S"
        val html = DoubanCatalog.get(url) ?: return null
        val m = Regex("""https?://img\d\.doubanio\.com/view/photo/[a-z_]+/public/(p\d+\.(?:jpg|webp))""", RegexOption.IGNORE_CASE)
            .find(html) ?: return null
        return "https://img9.doubanio.com/view/photo/l/public/${m.groupValues[1]}"
    }

    fun log(message: String) = Log.d(TAG, message)
}

/**
 * 详情页元数据的统一入口：先 TMDB（片长 / 导演 / 演职员 / 剧照），
 * 再豆瓣（中文评分 / 简介 / 冷门片兜底）。两路都失败就保留采集站原数据。
 */
object MetadataHub {
    /**
     * 两个评分走**两个独立字段**，互不覆盖：
     *   · `tmdbRating`   ← TMDB 的 vote_average（10 分制）
     *   · `doubanRating` ← 豆瓣的 rate（TMDB 有没有分都会单独查一次）
     *
     * `rating` / `ratingSource` 只当"主评分"给首页、分类页、收藏卡复用，
     * 详情页不再靠它二选一，避免"谁后写入谁把对方顶掉"。
     */
    suspend fun detail(item: CmsApi.Item): CmsApi.Item {
        val tmdb = runCatching { Tmdb.detail(item) }.getOrElse {
            Log.w("MetadataHub", "TMDB 失败：${it.message}")
            item
        }

        // 旧条目（首页/分类页拿到的）没有 tmdbRating，从主评分兜一次。
        // 只认「确定来自 TMDB」的分（标签为 TMDB，或条目本身带 tmdbId 且没有别的来源标签）：
        // 收藏表里存的 rating 可能是豆瓣分，硬当成 TMDB 分会让两个角标显示同一个数。
        val tmdbRating = tmdb.tmdbRating ?: tmdb.rating?.takeIf {
            tmdb.ratingSource == "TMDB" ||
                (tmdb.ratingSource == null && tmdb.tmdbId != null)
        }
        val withTmdb = tmdb.copy(tmdbRating = tmdbRating)

        // 豆瓣：一次独立查询，无论 TMDB 有没有分都会写 doubanRating；其余字段仍是「只补缺」，
        // 不覆盖 TMDB 已给出的任何值。失败（网络 / 风控 / 无匹配）在 Douban.lookup 里记日志。
        val enriched = runCatching { Douban.enrich(withTmdb) }.getOrElse {
            Log.w("MetadataHub", "豆瓣失败：${it.message}")
            withTmdb
        }
        val doubanRating = enriched.doubanRating

        return enriched.copy(
            // 主评分：TMDB 优先，其次豆瓣；两个都没有就保留原值
            rating = tmdbRating ?: doubanRating ?: enriched.rating,
            ratingSource = when {
                tmdbRating != null -> "TMDB"
                doubanRating != null -> "豆瓣"
                else -> enriched.ratingSource
            },
        )
    }
}
