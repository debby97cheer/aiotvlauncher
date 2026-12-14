package com.aiotvlauncher.data.tvbox

import org.json.JSONObject
import java.net.URLEncoder

/**
 * 苹果CMS v10 / 采集接口（TVBox 里的 type 0 站点）客户端。
 *
 * 这类站点不需要 spider，就是一个 JSON HTTP 接口：
 *   ?ac=videolist&t=分类&pg=页码     列表（不传 t 即首页/全部）
 *   ?ac=videolist&wd=关键词          搜索
 *   ?ac=detail&ids=ID               详情（部分站只认 ac=videolist&ids=）
 *   ?ac=class                       分类表
 */
object CmsApi {

    /**
     * 搜索型推送源在**缺 `wd`** 时返回的纯文本开头。
     *
     * 实测 `https://so.yinpai.xyz/api.php?type=quark`（夸克|推送 / 优惜|推送 …
     * 同一后端）不带 wd → 302 到源站、返回 12 字节的「参数错误」；
     * 带上 `wd=任意词` → 立刻返回标准 maccms JSON。所以这不是站点坏了，
     * 是这类源压根没有列表页。响应很短 + 以这些词开头，才判成「搜索型」，
     * 避免把正常的 HTML/XML 拦截页误判。
     */
    private val SEARCH_ONLY_HINTS = listOf(
        "参数错误", "缺少参数", "请输入关键词", "请输入搜索", "关键词不能为空",
    )

    data class Category(val id: String, val name: String)

    data class Episode(val name: String, val url: String)

    data class Line(
        val name: String,
        val episodes: List<Episode>,
        val headers: Map<String, String> = emptyMap(),
    )

    /** 演职员：详情页的圆形头像行用它。role 是角色名或职务；tmdbId 用于点击查看全部作品。 */
    data class Person(
        val name: String,
        val role: String,
        val avatar: String?,
        val tmdbId: Int? = null,
    )

    /** 剧集分季概要（TMDB `/tv/{id}` 的 `seasons[]`）。 */
    data class TvSeason(
        val seasonNumber: Int,
        val name: String,
        val episodeCount: Int,
        val airDate: String? = null,
        val poster: String? = null,
    ) {
        val label: String get() = if (seasonNumber == 0) "特别篇" else "第${seasonNumber}季"
    }

    /** 剧集单集信息（TMDB `/tv/{id}/season/{n}` 的 `episodes[]`）。 */
    data class TvEpisode(
        val seasonNumber: Int,
        val episodeNumber: Int,
        val name: String,
        val overview: String? = null,
        val runtime: Int? = null,
        val airDate: String? = null,
        val still: String? = null,
        val rating: Double? = null,
    ) {
        val code: String get() = "S%02dE%02d".format(seasonNumber, episodeNumber)
        val metaText: String
            get() = listOfNotNull(
                runtime?.takeIf { it > 0 }?.let { "$it 分钟" },
                airDate?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
    }

    data class Item(
        val id: String,
        val name: String,
        val pic: String?,
        val remarks: String?,
        val year: String?,
        val area: String?,
        val typeName: String?,
        val desc: String?,
        val lines: List<Line>,
        // 以下由 TMDB 补齐，采集站一般不给
        val rating: Double? = null,
        val backdrop: String? = null,
        val tmdbId: Int? = null,
        val isTv: Boolean = false,
        val runtime: Int? = null,
        val genres: List<String> = emptyList(),
        val director: String? = null,
        val cast: List<Person> = emptyList(),
        /** 主评分来源标签：TMDB / 豆瓣。首页、分类页、收藏卡仍按 `rating` 显示单个角标。 */
        val ratingSource: String? = null,
        /** TMDB 评分（10 分制）。
         *
         * 与 [rating] 分开存：`rating` 是"主评分"，给首页/分类页的单个角标用；详情页要
         * **同时**显示 TMDB 与豆瓣两个角标，只能靠这个独立字段，否则谁后写入谁覆盖，
         * 详情页就只剩一个来源。
         */
        val tmdbRating: Double? = null,
        /** 豆瓣评分（10 分制）：与 [tmdbRating] 并排显示；null 表示豆瓣没给。 */
        val doubanRating: Double? = null,
        /** 剧集分季列表（由 TMDB `/tv/{id}` 补齐）。 */
        val seasons: List<TvSeason> = emptyList(),
    ) {
        /** "tmdb:1234" 这种 id 里能直接解出数字 id，省一次搜索。 */
        val parsedTmdbId: Int?
            get() = tmdbId ?: id.removePrefix("tmdb:").toIntOrNull()?.takeIf { id.startsWith("tmdb:") }

        /** 剧集时长按"每集"讲，电影按"片长"讲。 */
        val durationText: String?
            get() = runtime?.takeIf { it > 0 }?.let { if (isTv) "每集 $it 分钟" else "$it 分钟" }
    }

    data class Page(val page: Int, val pageCount: Int, val items: List<Item>)

    /**
     * 分类表。
     *
     * [timeoutMs] 是**两次尝试合起来**的预算：`ac=class` / `ac=list` 是同一件事的
     * 两种写法，第一个不通时第二个大概率也不通，各给一份超时等于白等两倍。
     * 搜索路径上（[com.aiotvlauncher.data.providers.ProviderSearch]）会传更小的值。
     */
    suspend fun categories(site: TvBoxSite, timeoutMs: Int = 12_000): List<Category> {
        val attempts = listOf(
            build(site.api, mapOf("ac" to "class")),
            build(site.api, mapOf("ac" to "list")),
        )
        val deadline = System.currentTimeMillis() + timeoutMs
        for (url in attempts) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 500) break
            val list = runCatching {
                parseCategories(JSONObject(Http.getText(url, timeoutMs = left, totalBudgetMs = left)))
            }.getOrNull()
            if (!list.isNullOrEmpty()) return list
        }
        return emptyList()
    }

    suspend fun list(site: TvBoxSite, typeId: String?, page: Int): Page {
        val params = LinkedHashMap<String, String>()
        params["ac"] = "videolist"
        if (!typeId.isNullOrBlank()) params["t"] = typeId
        params["pg"] = page.toString()
        return parsePage(Http.getText(build(site.api, params)))
    }

    /**
     * 关键词搜索。
     *
     * [timeoutMs] 是**整站一次搜索**的总预算（直连 + 兜底代理共用），不是每段一次。
     * 旧实现是 `runCatching { ... }.getOrElse { 再试一次 }`：一次网络超时会在
     * [Http.getText] 里先翻倍（直连 + 代理），再被这里翻倍，12s 的配置实际能等 48s。
     * 现在只在「已经拿到响应、但正文解析不了」（半截 JSON / 拦截页）时才补一次——
     * 那种情况拿响应很快，重试成本低；网络超时直接放弃，让这个源本轮没结果。
     */
    suspend fun search(site: TvBoxSite, keyword: String, page: Int = 1, timeoutMs: Int = 12_000): Page {
        val params = LinkedHashMap<String, String>()
        params["ac"] = "videolist"
        params["wd"] = keyword
        params["pg"] = page.toString()
        val url = build(site.api, params)
        val text = Http.getText(url, timeoutMs = timeoutMs, totalBudgetMs = timeoutMs)
        return runCatching { parsePage(text) }.getOrElse { err ->
            val networkFailure = err is java.io.IOException ||
                err.message.orEmpty().startsWith("HTTP ")
            if (networkFailure) throw err
            parsePage(Http.getText(url, timeoutMs = timeoutMs, totalBudgetMs = timeoutMs))
        }
    }

    /** 详情拿不到时返回 null，调用方用列表里已有的数据兜底（列表通常已带播放地址）。 */
    suspend fun detail(site: TvBoxSite, id: String): Item? {
        val attempts = listOf(
            build(site.api, mapOf("ac" to "detail", "ids" to id)),
            build(site.api, mapOf("ac" to "videolist", "ids" to id)),
        )
        for (url in attempts) {
            val item = runCatching { parsePage(Http.getText(url)).items.firstOrNull() }.getOrNull()
            if (item != null) return item
        }
        return null
    }

    // ---------- 解析 ----------

    private fun parseCategories(root: JSONObject): List<Category> {
        val arr = root.optJSONArray("class")
            ?: root.optJSONArray("classes")
            ?: root.optJSONObject("data")?.optJSONArray("class")
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("type_id").ifBlank { o.optString("id") }
            val name = o.optString("type_name").ifBlank { o.optString("name") }
            if (id.isBlank() || name.isBlank()) null else Category(id, name)
        }
    }

    private fun parsePage(text: String): Page {
        // 采集站挂掉时常返回 XML 错误页 / CDN 的 HTML 拦截页。直接丢给 JSONObject
        // 会得到 "Value <?xml of type java.lang.String cannot be converted to JSONObject"，
        // 用户完全看不懂；这里先判首尾，给出能看懂的原因，也让上层快速走豆瓣兜底。
        val t = text.trimStart()
        if (!t.startsWith("{") && !t.startsWith("[")) {
            // 网盘「推送 / 盘搜」类接口（例如 `api.php?type=quark`）没有列表能力：
            // 不带 `wd` 就回一句纯文本「参数错误」，带上 `wd=关键词` 才返回 maccms JSON。
            // 这类站点在订阅里同样被分类成采集站，浏览页默认打开「最新」目录，
            // 于是 100% 命中这里。以前只报「站点返回的不是 JSON（参数错误…）」，
            // 用户完全不知道下一步该干嘛；改成一句能照做的指引。
            val searchOnly = t.length < 200 && SEARCH_ONLY_HINTS.any { t.startsWith(it) }
            throw IllegalArgumentException(
                if (searchOnly) {
                    "这是搜索型推送源，没有「最新」列表（站点要求 wd 搜索词）；" +
                        "请点「搜索」输入关键词"
                } else {
                    "站点返回的不是 JSON（${t.take(28).replace("\n", " ")}…）"
                },
            )
        }
        val root = JSONObject(t)
        val arr = root.optJSONArray("list")
            ?: root.optJSONObject("data")?.optJSONArray("list")
            ?: root.optJSONArray("data")
        val items = ArrayList<Item>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                items += parseItem(o)
            }
        }
        val pageCount = root.optInt("pagecount", 0)
            .let { if (it > 0) it else root.optInt("page_count", 0) }
        return Page(
            page = root.optInt("page", 1),
            pageCount = pageCount,
            items = items,
        )
    }

    private fun parseItem(o: JSONObject): Item = Item(
        id = o.optString("vod_id").ifBlank { o.optString("id") },
        name = o.optString("vod_name").ifBlank { o.optString("name") },
        pic = o.optString("vod_pic").ifBlank { o.optString("pic") }.ifBlank { null },
        remarks = o.optString("vod_remarks").ifBlank { null },
        year = o.optString("vod_year").ifBlank { null },
        area = o.optString("vod_area").ifBlank { null },
        typeName = o.optString("type_name").ifBlank { o.optString("vod_class") }.ifBlank { null },
        desc = stripHtml(o.optString("vod_content")).ifBlank { null },
        lines = parseLines(o.optString("vod_play_from"), o.optString("vod_play_url")),
    )

    private val LINE_SEP = "\$" + "\$" + "\$"

    private fun parseLines(from: String, playUrl: String): List<Line> {
        if (playUrl.isBlank()) return emptyList()
        val names = if (from.isBlank()) emptyList() else from.split(LINE_SEP)
        val groups = playUrl.split(LINE_SEP)
        return groups.mapIndexedNotNull { idx, group ->
            val episodes = group.split("#").mapNotNull { seg ->
                val s = seg.trim()
                if (s.isEmpty()) return@mapNotNull null
                val cut = s.indexOf('$')
                if (cut <= 0) Episode("正片", s) else Episode(s.substring(0, cut), s.substring(cut + 1))
            }
            if (episodes.isEmpty()) null
            else Line(names.getOrNull(idx)?.ifBlank { "线路${idx + 1}" } ?: "线路${idx + 1}", episodes)
        }
    }

    private fun stripHtml(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun build(api: String, params: Map<String, String>): String {
        val base = api.trim()
        val sep = if (base.contains('?')) "&" else "?"
        val query = params.entries.joinToString("&") { (k, v) ->
            k + "=" + URLEncoder.encode(v, "UTF-8")
        }
        return base + sep + query
    }
}
