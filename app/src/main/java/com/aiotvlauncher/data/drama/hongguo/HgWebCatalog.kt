package com.aiotvlauncher.data.drama.hongguo

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.DramaException
import com.aiotvlauncher.data.drama.DramaPage
import com.aiotvlauncher.data.drama.DramaSummary
import com.aiotvlauncher.data.net.DohDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 红果**官网分类 / 榜单**目录（hongguoduanju.com 的服务端渲染页面）。
 *
 * ## 为什么直接读网页
 * 分类页与榜单页都是 SSR：HTML 里直接带 `/detail?series_id=` 卡片、封面、集数、
 * 标签和分页链接，不需要 App 侧 72232 签名，也不需要网页 JS 运行时。
 * 这是与 [HgAccountCloud]（账号云端数据）完全不同的另一条通道，两者不要混用。
 *
 * ## 页面实测（2026-11-14，HTTP 200）
 * - 分类页 `/category/real-drama`：题材 24 项子路径、分页到 34 页。
 * - 榜单页 `/rank/hot-drama`：`榜单类型` 导航给 7 个榜单，`榜单分类` tab 给 4 个类型。
 * - 题材子路径**只在 real-drama 下存在**：`/category/comic-drama/romance` 等实测 404，
 *   所以切到漫剧 / AI剧 / 漫画时必须把题材清空，见 [Selection.supportsTopic]。
 *
 * ## 与播放链路的边界
 * 本类只产出 [DramaSummary]（`id` 就是官网的 `series_id`，19 位雪花 ID，
 * 与 openhongguo SDK 的 seriesId 同一套）。详情、分集、取流仍由内置红果源承担，
 * 短剧页在官网模式下会显式走 `DramaHub.hongguo()`，不碰已验证的播放链路。
 */
object HgWebCatalog {

    private const val TAG = "HgWebCatalog"
    private const val BASE = "https://hongguoduanju.com"
    private const val HOST = "hongguoduanju.com"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private const val CACHE_LIMIT = 64

    /** 一个筛选项。`id` 既用于拼 URL，也用于 UI 去重判定。 */
    data class Option(val id: String, val label: String)

    /** 榜单入口：榜单页 nav 里的 7 个，顺序与网页一致。 */
    val boards = listOf(
        Option("hot-drama", "热播榜"),
        Option("prestige-drama", "臻果榜"),
        Option("subscribe-drama", "预约榜"),
        Option("new-drama", "新剧榜"),
        Option("hot-search-drama", "热搜榜"),
        Option("must-watch-drama", "必看榜"),
        Option("followed-drama", "收藏榜"),
    )

    /**
     * 分类页的类型导航。
     *
     * 网页同时列出了「全部」和「真人剧」，但两者都指向 `/category/real-drama`，
     * 属于重复项；按页面实际分类路径去重后是这 4 条（保留「全部」作为不限类型的标签）。
     * 榜单页另有一组自己的类型 tab，见 [rankTypes]。
     */
    val types = listOf(
        Option("real-drama", "全部"),
        Option("comic-drama", "漫剧"),
        Option("ai-drama", "AI剧"),
        Option("comic", "漫画"),
    )

    /** 热播榜专属的类型 tab，对应 `/rank/hot-*-drama` 四个页面。 */
    private val rankTypes = listOf(
        Option("real-drama", "全部"),
        Option("comic-drama", "漫剧"),
        Option("real-only", "真人剧"),
        Option("ai-drama", "AI剧"),
    )

    /** 题材：分类页筛选行除「全部」外的 24 项，slug 与中文按网页顺序一一对应。 */
    val topics = listOf(
        Option("", "全部"),
        Option("romance", "爱情"),
        Option("period", "年代"),
        Option("comeback", "逆袭"),
        Option("legend", "传奇"),
        Option("growth", "成长"),
        Option("family", "家庭"),
        Option("clan", "家族"),
        Option("cute-kids", "萌宝"),
        Option("suspense", "悬疑"),
        Option("thriller", "惊悚"),
        Option("horror", "恐怖"),
        Option("supernatural", "志怪"),
        Option("costume", "古装"),
        Option("fantasy", "玄幻"),
        Option("wonder", "奇幻"),
        Option("urban", "都市"),
        Option("youth", "青春"),
        Option("comedy", "喜剧"),
        Option("sci-fi", "科幻"),
        Option("disaster", "灾难"),
        Option("action-adventure", "动作冒险"),
        Option("war", "战争"),
        Option("variety", "综艺"),
        Option("drama", "剧情"),
    )

    /**
     * 当前筛选组合。
     *
     * @param board 榜单 slug，空串表示「分类浏览」（不是榜单）。
     * @param type 分类 slug；热播榜下复用同一字段表达榜单类型 tab。
     * @param topic 题材 slug，空串表示不限。
     */
    data class Selection(
        val board: String = "",
        val type: String = "real-drama",
        val topic: String = "",
    ) {
        /** 题材行是否可用：榜单页没有题材筛选，且题材子路径只在 real-drama 下存在。 */
        val supportsTopic: Boolean get() = board.isEmpty() && type == "real-drama"
    }

    /** 按当前榜单返回可用的类型行；非热播榜没有类型 tab，返回空列表让 UI 收起这一行。 */
    fun typeOptions(board: String): List<Option> = when {
        board.isEmpty() -> types
        board == "hot-drama" -> rankTypes
        else -> emptyList()
    }

    private val http: OkHttpClient = OkHttpClient.Builder()
        // 官网通道直连：不挂系统/自研代理；DohDns 负责 IPv4 优先与补 A 记录。
        .dns(DohDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 只在内存里的页面缓存：切筛选来回点不重复打官网，进程重启自然失效。 */
    private val cache = ConcurrentHashMap<String, DramaPage>()

    /** series_id → (标题, 封面)，给账号收藏补资料用。 */
    private val briefCache = ConcurrentHashMap<String, Pair<String, String>>()

    /** 低内存回调时释放纯内存缓存；磁盘/索引/播放数据都不受影响。 */
    fun clearMemoryCaches() {
        cache.clear()
        briefCache.clear()
    }

    private val OG_TITLE = Regex(
        "<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']",
        RegexOption.IGNORE_CASE,
    )
    private val OG_IMAGE = Regex(
        "<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']",
        RegexOption.IGNORE_CASE,
    )

    fun clearCache() {
        cache.clear()
    }

    /**
     * 拉取一页目录。
     *
     * 返回的 `DramaPage.hasMore` 由网页分页链接里的最大页码决定，
     * 短剧页用它驱动「下滑自动加载」，语义与现有站源完全一致。
     */
    suspend fun browse(selection: Selection, page: Int): DramaPage = withContext(Dispatchers.IO) {
        val safePage = page.coerceAtLeast(1)
        val url = urlOf(selection, safePage)
        cache[url]?.let { return@withContext it }

        val html = fetch(url)
        val (items, maxPage) = parse(html)
        if (items.isEmpty()) {
            Log.w(TAG, "页面没有解析出卡片：${url.substringAfter(BASE)}（长度 ${html.length}）")
        } else {
            Log.i(
                TAG,
                "目录就绪 ${url.substringAfter(BASE)}：${items.size} 条 / 共 $maxPage 页",
            )
        }
        val result = DramaPage(
            items = items,
            // 网页分页组件在所有分类页都渲染到 34 页，但部分榜单实际只有 5 页。
            // 一旦某页解析不出卡片就停，避免「继续下滑自动加载」无限翻空页。
            hasMore = items.isNotEmpty() && safePage < maxPage,
            cursor = null,
            total = maxPage,
        )
        if (cache.size > CACHE_LIMIT) cache.clear()
        cache[url] = result
        result
    }

    /**
     * 官网**搜索结果**接口（网页 `/search` 的前端就是调它）。
     *
     * 和 openhongguo SDK 的 `search()` 不一样：这个接口按 `query` 返回完整结果，
     * 且 `page` 真的能翻页。实测「持械入宋」第 1 页有 1/2/3/4/5/7/9/11 季，
     * **第 6/8/10 季在第 2 页**；同名/衍生剧多的时候，正季还可能排在更后面。
     * 所以按接口返回的 `totalPages` 动态翻页（默认上限 20 页），5 页一批并发取，
     * 再由调用方通过 [shouldStop] 在「季号已连续、后面不再冒出新季」时提前收手。
     *
     * 返回的 `id` 就是 `series_id`（19 位雪花 ID），与内置红果源同一套，
     * 可直接交给 `detail() / episodes()` 起播。
     */
    suspend fun searchSeries(
        query: String,
        maxPages: Int = 20,
        shouldStop: ((List<DramaSummary>) -> Boolean)? = null,
    ): List<DramaSummary> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrNull()
            ?: return@withContext emptyList()
        val out = ArrayList<DramaSummary>()
        val seen = HashSet<String>()

        fun fetchPage(page: Int): String? = runCatching {
            val request = Request.Builder()
                .url("$BASE/api/search/result/?query=$encoded&page=$page")
                .header("User-Agent", UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Encoding", "identity")
                .header("Referer", "$BASE/search/$encoded")
                .get()
                .build()
            http.newCall(request).execute().use { r ->
                if (!r.isSuccessful || r.request.url.host != HOST) null
                else r.body?.string().orEmpty()
            }
        }.getOrNull()

        fun parseItems(body: String): List<DramaSummary> = runCatching {
            val arr = JSONObject(body).optJSONArray("searchList")
            if (arr == null) {
                emptyList()
            } else {
                (0 until arr.length()).mapNotNull { i ->
                    val node = arr.optJSONObject(i) ?: return@mapNotNull null
                    val vd = node.optJSONObject("video_data") ?: return@mapNotNull null
                    val id = vd.optString("series_id")
                        .ifBlank { node.optString("keyword") }
                    val title = vd.optString("series_title")
                        .ifBlank { node.optString("name") }.trim()
                    if (id.isBlank() || title.isBlank()) return@mapNotNull null
                    DramaSummary(
                        id = id,
                        title = title,
                        cover = vd.optString("series_cover")
                            .takeIf { it.startsWith("http") },
                        description = vd.optString("series_intro")
                            .takeIf { it.isNotBlank() },
                        episodeCount = vd.optInt("episode_cnt", 0).takeIf { it > 0 },
                        sourceKey = "drama:hgweb",
                    )
                }
            }
        }.getOrDefault(emptyList())

        fun add(items: List<DramaSummary>) {
            items.forEach { if (seen.add(it.id)) out.add(it) }
        }

        val firstBody = fetchPage(1) ?: return@withContext emptyList()
        val totalPages = runCatching { JSONObject(firstBody).optInt("totalPages", 1) }
            .getOrDefault(1).coerceAtLeast(1)
        val limit = maxPages.coerceIn(1, 20).coerceAtMost(totalPages)
        add(parseItems(firstBody))
        var lastPage = 1
        if (limit > 1) {
            coroutineScope {
                var from = 2
                while (from <= limit) {
                    val to = (from + 4).coerceAtMost(limit)
                    val bodies = (from..to).map { n -> async { fetchPage(n) } }.awaitAll()
                    bodies.filterNotNull().forEach { add(parseItems(it)) }
                    lastPage = to
                    // 每批给调用方一次早停机会：后面全是衍生剧时不必翻到 20 页。
                    if (shouldStop?.invoke(out.toList()) == true) break
                    from = to + 1
                }
            }
        }
        Log.i(TAG, "官网搜索「$query」：${out.size} 条 / 翻到 $lastPage 页（共 $totalPages 页）")
        out
    }

    /**
     * 按 `series_id` 取官网详情页的标题与封面。
     *
     * 账号收藏接口只返回 `series_id` + 收藏时间，没有标题和封面，所以卡片会显示成
     * 「已收藏短剧」的占位块。官网详情页是 SSR，`<head>` 里就有 `og:title` / `og:image`，
     * 免签名、免设备会话；这里逐行只读到 `</head>` 就断开，避免为每部剧下载整页
     * （整页约 570KB，head 只有十几 KB）。
     */
    suspend fun detailBrief(seriesId: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        if (seriesId.isBlank()) return@withContext null
        briefCache[seriesId]?.let { return@withContext it }
        val result = try {
            val request = Request.Builder()
                .url("$BASE/detail?series_id=$seriesId")
                .header("User-Agent", UA)
                .header("Accept", "text/html")
                .header("Accept-Encoding", "identity")
                .header("Referer", "$BASE/")
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful || response.request.url.host != HOST) {
                    null
                } else {
                    val head = StringBuilder()
                    val source = response.body?.source()
                    if (source != null) {
                        while (head.length < 120_000) {
                            val line = source.readUtf8Line() ?: break
                            head.append(line).append('\n')
                            if (line.contains("</head>", ignoreCase = true)) break
                        }
                    }
                    val text = head.toString()
                    val title = OG_TITLE.find(text)?.groupValues?.get(1).orEmpty()
                        .substringBefore("_高清")
                        .substringBefore("_红果")
                        .replace("&amp;", "&")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'")
                        .trim()
                        .take(60)
                    val cover = OG_IMAGE.find(text)?.groupValues?.get(1).orEmpty().trim()
                    if (title.isBlank()) null else title to cover
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "详情补齐失败 $seriesId：${e.javaClass.simpleName}")
            null
        }
        if (result != null) {
            if (briefCache.size > 300) briefCache.clear()
            briefCache[seriesId] = result
        }
        result
    }

    private fun urlOf(sel: Selection, page: Int): String {
        val path = when {
            sel.board.isNotBlank() && sel.board == "hot-drama" ->
                when (sel.type) {
                    "comic-drama" -> "/rank/hot-comic-drama"
                    "real-only" -> "/rank/hot-real-drama"
                    "ai-drama" -> "/rank/hot-ai-drama"
                    else -> "/rank/hot-drama"
                }

            sel.board.isNotBlank() -> "/rank/${sel.board}"

            // 题材子路径只在真人剧分类下存在，其余类型一律不拼题材
            sel.type == "real-drama" && sel.topic.isNotBlank() ->
                "/category/real-drama/${sel.topic}"

            else -> "/category/${sel.type}"
        }
        return BASE + path + if (page > 1) "?page=$page" else ""
    }

    private fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            // 官网对 OkHttp 自动加的 gzip 处理不稳定，显式 identity（与 HgQrLogin 一致）
            .header("Accept-Encoding", "identity")
            .header("Referer", "$BASE/")
            .get()
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful || body.isBlank()) {
                    throw DramaException(
                        "红果官网返回 HTTP ${response.code}（内容长度 ${body.length}）",
                        retryable = true,
                    )
                }
                if (response.request.url.host != HOST) {
                    throw DramaException("红果官网跳转到了非预期域名，已停止解析", retryable = false)
                }
                body
            }
        } catch (e: DramaException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "官网目录请求失败：${e.javaClass.simpleName}")
            throw DramaException("红果官网连接失败：${e.javaClass.simpleName}", retryable = true, cause = e)
        }
    }

    /**
     * 解析 SSR 卡片。
     *
     * 分类页的卡片是「一个 a 包住封面 + 标题 + 集数 + 标签」；
     * 榜单页的卡片是「article 里两个 a（封面链接 / 标题链接）+ h2 + 指标」。
     * 统一做法：从每个详情链接出发，向上找最近的、含标题或集数文本的祖先当容器，
     * 再按 id 去重（榜单页同一部剧有两个链接）。
     */
    private fun parse(html: String): Pair<List<DramaSummary>, Int> {
        val doc = Jsoup.parse(html, BASE)
        val out = ArrayList<DramaSummary>()
        val seen = HashSet<String>()
        val idPattern = Regex("series_id=(\\d+)")
        val episodePattern = Regex("(\\d+)\\s*集")

        for (link in doc.select("a[href*=/detail?series_id=]")) {
            val id = idPattern.find(link.attr("href"))?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) continue

            var box: Element = link
            repeat(5) {
                if (box.selectFirst("h2, [class*=title], [class*=episode]") == null) {
                    box = box.parent() ?: box
                }
            }

            val image = box.selectFirst("img[src]")
            val webp = box.selectFirst("source[srcset]")
            val cover = listOfNotNull(
                webp?.attr("srcset")?.substringBefore(" ")?.trim(),
                image?.attr("abs:src"),
                image?.attr("src"),
            ).firstOrNull { it.startsWith("http") }

            var title = box.selectFirst("h2")?.text()?.trim().orEmpty()
            if (title.isBlank()) title = box.selectFirst("[class*=title]")?.text()?.trim().orEmpty()
            if (title.isBlank()) title = image?.attr("alt")?.removeSuffix("封面")?.trim().orEmpty()
            if (title.isBlank()) continue

            val episodeCount = episodePattern.find(box.text())?.groupValues?.get(1)?.toIntOrNull()
            val tags = box.select("[class*=tag-text]")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() && it != title }
                .distinct()
                .take(3)

            out.add(
                DramaSummary(
                    id = id,
                    title = title,
                    cover = cover,
                    episodeCount = episodeCount,
                    category = tags.joinToString(" · ").ifBlank { null },
                    sourceKey = "drama:hgweb",
                )
            )
        }

        val pagePattern = Regex("page=(\\d+)")
        val maxPage = doc.select("a[href*=page=]")
            .mapNotNull { pagePattern.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull()
            ?.coerceAtLeast(1)
            ?: 1
        return out to maxPage
    }
}
