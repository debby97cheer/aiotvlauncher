package com.aiotvlauncher.data.reader

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 苹果CMS v10 的书源适配（小说 / 漫画都走这套）。
 *
 * ## 为什么和 [com.aiotvlauncher.data.drama.MacCmsSource] 分开写
 * 短剧那边解析的是 `vod_play_url`（**播放地址**）；
 * 这边的章节内容在另一套字段里，且分两种形态：
 *
 * 1. **小说**：`vod_content` 是章节正文；章节列表在 `vod_play_url` 里
 *    （形如 `第1章$http://.../1.html#第2章$...`），每章是一个**网页地址**，
 *    正文要再请求那个网页再抽文本。
 * 2. **漫画**：图和小说一样靠 `vod_play_url` 里的每章地址，
 *    但每章地址返回的是一个图片列表页，需要抽 `<img>`。
 *
 * 所以这里的核心是「章节地址 → 正文/图片」这一跳，和短剧完全不同。
 *
 * ## 抓正文的稳妥做法
 * 苹果CMS 站点的正文 HTML 结构各家不同，无法写死某一个选择器。
 * 这里用**通用抽取**：去掉 script/style/nav/footer，取文本密度最高的块。
 * 规则引擎（Legado）留给 P3；P2 的目标是"能读"，不是"适配每一个站"。
 */
class MacCmsReaderSource(
    private val baseUrl: String,
    /** 这本书是小说还是漫画。参数名不能叫 kind —— 会和 ReaderSource.kind 冲突。 */
    private val bookKind: MediaKind = MediaKind.NOVEL,
    private val name: String = "",
    /** 分类 id → 名称，可留空（从 ac=list 自动读）。 */
    private val channelRaw: String = "",
) : BaseReaderSource() {

    override val key: String get() = "maccms-reader:$baseUrl"
    override val label: String get() = name.ifBlank { "苹果CMS 书源" }
    override val kind: MediaKind get() = bookKind

    private val root: String get() = baseUrl.trimEnd('/')
    private val api: String get() = "/api.php/provide/vod/"

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun test(): Result<String> = runCatching {
        val o = fetchPage("list", emptyMap())
        val n = o.optJSONArray("list")?.length() ?: 0
        if (n == 0) throw ReaderException("接口通了但列表为空，可能不是苹果CMS")
        "连接成功 · 首屏 $n 条"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val manual = channelRaw.split(',', '，').mapNotNull { p ->
            val t = p.trim()
            if (t.isBlank()) return@mapNotNull null
            val b = t.split('|', '｜')
            if (b.size >= 2) ProviderCatalog(id = b[0].trim(), name = b[1].trim(), kind = bookKind)
            else ProviderCatalog(id = t, name = t, kind = bookKind)
        }
        if (manual.isNotEmpty()) return manual

        return runCatching {
            val o = fetchPage("list", emptyMap())
            val arr = o.optJSONArray("class") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = c.optString("type_id")
                val nm = c.optString("type_name")
                if (id.isBlank() || nm.isBlank()) null
                else ProviderCatalog(id = id, name = nm, kind = bookKind)
            }
        }.getOrElse {
            Log.w(TAG, "取分类失败：${it.message}")
            listOf(ProviderCatalog(id = "all", name = "全部", kind = bookKind))
        }.ifEmpty { listOf(ProviderCatalog(id = "all", name = "全部", kind = bookKind)) }
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = withContext(Dispatchers.IO) {
        val extra = buildMap {
            put("pg", page.toString())
            if (catalog.id != "all" && catalog.id.isNotBlank()) put("t", catalog.id)
            if (!query.isNullOrBlank()) put("wd", query)
        }
        val o = fetchPage(if (query.isNullOrBlank()) "list" else "detail", extra)
        val arr = o.optJSONArray("list") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val it = arr.optJSONObject(i) ?: return@mapNotNull null
            ProviderEntry(
                id = it.optString("vod_id"),
                title = it.optString("vod_name").ifBlank { "未命名" },
                subtitle = it.optString("vod_remarks").takeIf { s -> s.isNotBlank() },
                poster = it.optString("vod_pic").takeIf { s -> s.isNotBlank() },
                desc = it.optString("vod_blurb")
                    .ifBlank { it.optString("vod_content").stripHtml() }
                    .takeIf { s -> s.isNotBlank() },
                author = it.optString("vod_actor").takeIf { s -> s.isNotBlank() },
                kind = bookKind,
                chapterCount = it.optString("vod_total").toIntOrNull(),
                extra = it.optString("vod_id"),
            )
        }
    }

    override suspend fun detail(entry: ProviderEntry): ReaderBook? = withContext(Dispatchers.IO) {
        val o = fetchOne(entry.id) ?: return@withContext null
        ReaderBook(
            id = entry.id,
            title = o.optString("vod_name").ifBlank { entry.title },
            author = o.optString("vod_actor").takeIf { s -> s.isNotBlank() },
            poster = o.optString("vod_pic").takeIf { s -> s.isNotBlank() },
            desc = o.optString("vod_content").stripHtml().takeIf { s -> s.isNotBlank() },
            kind = bookKind,
            status = o.optString("vod_remarks").takeIf { s -> s.isNotBlank() },
            chapterCount = parseChapters(o).size,
            sourceKey = key,
        )
    }

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> =
        withContext(Dispatchers.IO) {
            val o = fetchOne(book.id) ?: throw ReaderException("没找到这本书")
            parseChapters(o).mapIndexed { i, c ->
                ReaderChapter(
                    id = c.url,
                    title = c.name,
                    index = i,
                    locked = false,
                    url = c.url,
                )
            }
        }

    override suspend fun content(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ReaderContent? = withContext(Dispatchers.IO) {
        if (bookKind == MediaKind.COMIC) return@withContext null
        val url = chapter.url ?: return@withContext null
        val html = fetchHtml(url)
        val text = extractArticleText(html)
        if (text.isBlank()) throw ReaderException("这一章没抽到正文（站点结构可能变了）", retryable = true)
        ReaderContent(
            chapterId = chapter.id,
            title = chapter.title,
            paragraphs = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }

    override suspend fun images(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ComicPages? = withContext(Dispatchers.IO) {
        if (bookKind != MediaKind.COMIC) return@withContext null
        val url = chapter.url ?: return@withContext null
        val html = fetchHtml(url)
        val imgs = extractImages(html)
        if (imgs.isEmpty()) throw ReaderException("这一话没抽到图片", retryable = true)
        ComicPages(chapterId = chapter.id, title = chapter.title, images = imgs)
    }

    // ───────────────────── HTTP ─────────────────────

    private suspend fun fetchPage(ac: String, extra: Map<String, String>): JSONObject {
        if (root.isBlank()) throw ReaderException("还没填站点地址", configError = true)
        val url = buildString {
            append(root).append(api).append("?ac=").append(ac)
            extra.forEach { (k, v) -> append("&").append(k).append("=").append(enc(v)) }
        }
        val text = request(url)
        return runCatching { JSONObject(text) }.getOrElse {
            throw ReaderException("返回的不是 JSON（可能不是苹果CMS）。片段：${text.take(100)}", configError = true)
        }
    }

    private suspend fun fetchOne(vodId: String): JSONObject? {
        val o = fetchPage("detail", mapOf("ids" to vodId))
        return o.optJSONArray("list")?.optJSONObject(0)
    }

    private suspend fun fetchHtml(url: String): String = request(url)

    private suspend fun request(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", root + "/")
            .build()
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw ReaderException("HTTP ${r.code}", retryable = r.code >= 500)
                    r.body?.bytes()?.let { decode(it) }.orEmpty()
                }
            }
        } ?: throw ReaderException("请求超时", retryable = true)
    }

    /** 很多中文站点是 GBK，UTF-8 解出替换字符就换 GBK 再试。 */
    private fun decode(bytes: ByteArray): String {
        val utf8 = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
        if (utf8 != null && !utf8.contains('\uFFFD')) return utf8
        return runCatching { String(bytes, charset("GBK")) }.getOrDefault(utf8.orEmpty())
    }

    // ───────────────────── 解析 ─────────────────────

    private data class RawChapter(val name: String, val url: String)

    /**
     * 章节列表在 `vod_play_url` 里：`第1章$http://a#第2章$http://b`，
     * 多线路用 `$$$` 分隔（取第一条线路即可）。
     */
    private fun parseChapters(o: JSONObject): List<RawChapter> {
        val raw = o.optString("vod_play_url").substringBefore("$$$")
        if (raw.isBlank()) return emptyList()
        val parsed = raw.split('#').mapNotNull { seg ->
            if (seg.isBlank()) return@mapNotNull null
            val bits = seg.split('$')
            val n = bits.getOrNull(0)?.trim().orEmpty()
            val u = (bits.getOrNull(1) ?: bits.getOrNull(0))?.trim().orEmpty()
            if (!u.startsWith("http", true)) return@mapNotNull null
            RawChapter(n, u)
        }
        // 有些站点不给章节名（直接 `$url#$url`），按序号补
        return parsed.mapIndexed { i, c ->
            if (c.name.isBlank()) c.copy(name = "第 ${i + 1} 章") else c
        }
    }

    /**
     * 从正文页抽文本。
     *
     * 通用做法（不依赖具体站点的 class 名）：
     * 1. 去掉 script / style / nav / header / footer / 注释
     * 2. 把 `<br>` `<p>` `</div>` 变成换行
     * 3. 去标签，反转义
     * 4. 按行清洗：丢掉过短的行（导航/按钮残留）、保留正文
     *
     * 这套能覆盖大部分站；抽不准的站留给 P3 的 Legado 规则。
     */
    private fun extractArticleText(html: String): String {
        var h = html
        listOf("script", "style", "nav", "header", "footer", "aside", "form").forEach { tag ->
            h = h.replace(Regex("<$tag[\\s\\S]*?</$tag>", RegexOption.IGNORE_CASE), "")
        }
        h = h.replace(Regex("<!--[\\s\\S]*?-->"), "")
        h = h.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        h = h.replace(Regex("</p\\s*>", RegexOption.IGNORE_CASE), "\n")
        h = h.replace(Regex("</div\\s*>", RegexOption.IGNORE_CASE), "\n")
        val text = h.replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")

        return text.split('\n')
            .map { it.trim().replace(Regex("[ \\t]{2,}"), " ") }
            // 丢掉导航/按钮残留：短行、含"上一章/下一章/目录"的
            .filter { line ->
                line.length >= 8 &&
                    !line.contains("上一章") && !line.contains("下一章") &&
                    !line.contains("返回目录") && !line.contains("加入书签") &&
                    !line.contains("章节报错") && !line.contains("请记住本站")
            }
            .joinToString("\n")
    }

    private fun extractImages(html: String): List<String> {
        val out = ArrayList<String>()
        val re = Regex("<img[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        re.findAll(html).forEach { m ->
            val src = m.groupValues[1].trim()
            if (src.isBlank()) return@forEach
            // 过滤站标/图标
            if (src.contains("logo", true) || src.contains("icon", true) || src.contains("avatar", true)) return@forEach
            out.add(absolutize(src))
        }
        return out.distinct()
    }

    private fun absolutize(src: String): String = when {
        src.startsWith("http", true) -> src
        src.startsWith("//") -> "https:$src"
        src.startsWith("/") -> root + src
        else -> "$root/$src"
    }

    private fun String.stripHtml(): String =
        replace(Regex("<[^>]+>"), " ").replace("&nbsp;", " ").trim()

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private companion object {
        const val TAG = "MacCmsReader"
        const val TIMEOUT_MS = 15_000L
        const val UA = "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 Chrome/120.0 Safari/537.36"
    }
}
