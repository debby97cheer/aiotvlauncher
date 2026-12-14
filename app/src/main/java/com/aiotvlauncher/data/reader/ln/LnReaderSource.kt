package com.aiotvlauncher.data.reader.ln

import android.content.Context
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.js.JsRuntime
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
import com.aiotvlauncher.data.reader.BaseReaderSource
import com.aiotvlauncher.data.reader.ReaderException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * 一个 LNReader 插件 = 一个阅读源。
 *
 * 插件接口（LNReader v3 约定，全部是 async 方法）：
 * ```
 * popularNovels(page, { showLatestNovels, filters })  → [{ name, cover, path }]
 * searchNovels(query, page, filters)                  → [{ name, cover, path }]
 * parseNovel(novelPath, { isNovel })                  → { name, cover, summary, author, artist,
 *                                                          status, genres, chapters: [...] }
 * parseChapter(chapterPath)                           → HTML 正文
 * ```
 * 里面怎么抽 HTML 完全由插件自己决定（cheerio），宿主只负责给 `require` 和 `fetch`。
 *
 * ## 为什么要缓存 parseNovel
 * 一本书的章节目录动辄几百章，插件每次都要重新抓目录页。
 * 详情页取一次、打开阅读页再取一次就够了；再点一次章节还要重抓就明显卡。
 */
class LnReaderSource(
    private val context: Context,
    private val pluginId: String,
    private val title: String,
) : BaseReaderSource() {

    override val key: String = LnRepo.keyOf(pluginId)
    override val label: String = title
    override val kind: MediaKind = MediaKind.NOVEL
    override val canSearch: Boolean = true

    @Volatile private var loaded = false
    private val novelCache = HashMap<String, JSONObject>()

    private suspend fun ensurePlugin() {
        if (loaded) return
        val code = LnRepo.codeOf(context, pluginId)
            ?: throw ReaderException("插件文件不见了，请到「书源」里重新安装", configError = true)
        JsRuntime.lnInstall(key, code).getOrThrow()
        loaded = true
    }

    private fun args(vararg values: Any?): String = JSONArray().apply {
        values.forEach { put(it ?: JSONObject.NULL) }
    }.toString()

    private suspend fun call(method: String, argsJson: String = "[]"): String =
        JsRuntime.lnCall(key, method, argsJson).getOrElse {
            throw ReaderException(it.message ?: "插件调用失败", retryable = true)
        }

    /**
     * 插件的默认筛选值。
     *
     * 插件的 popularNovels / searchNovels 普遍直接读 `filters.xxx.value`，
     * 传空对象进去会直接抛 "Cannot read properties of undefined"。
     * 宿主侧不提供筛选 UI，所以拿插件自己声明的默认值兜住。
     */
    private var filtersJson: String? = null

    private suspend fun filters(): String = filtersJson ?: run {
        val json = JsRuntime.lnCall(key, "@filters").getOrElse { "{}" }
        val safe = json.takeIf { it.startsWith("{") } ?: "{}"
        com.aiotvlauncher.data.diag.LogFacade.d("LnSource", "$pluginId 默认筛选 = $safe")
        filtersJson = safe
        safe
    }

    // ───────────────────── 目录 / 搜索 ─────────────────────

    override suspend fun catalogs(): List<ProviderCatalog> = listOf(
        ProviderCatalog(id = "hot", name = "热门", kind = MediaKind.NOVEL, searchable = true),
        ProviderCatalog(id = "latest", name = "最近更新", kind = MediaKind.NOVEL, searchable = true),
    )

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        ensurePlugin()
        val f = filters()
        val text = if (!query.isNullOrBlank()) {
            call("searchNovels", "[${quote(query.trim())}, ${page.coerceAtLeast(1)}, $f]")
        } else {
            val opts = JSONObject()
                .put("showLatestNovels", catalog.id == "latest")
                .put("filters", JSONObject(f))
            call("popularNovels", args(page.coerceAtLeast(1), opts))
        }
        return parseList(text)
    }

    private fun quote(s: String): String = JSONObject.quote(s)

    private fun parseList(text: String): List<ProviderEntry> {
        val arr = runCatching { JSONArray(text) }.getOrNull()
            ?: throw ReaderException("插件返回的不是列表", retryable = true)
        val out = ArrayList<ProviderEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path").ifBlank { o.optString("url") }
            if (path.isBlank()) continue
            out += ProviderEntry(
                id = path,
                title = o.optString("name").ifBlank { "未命名" },
                subtitle = o.optString("author").takeIf { it.isNotBlank() },
                poster = o.optString("cover").takeIf { it.isNotBlank() && it != "null" },
                desc = o.optString("summary").takeIf { it.isNotBlank() },
                author = o.optString("author").takeIf { it.isNotBlank() },
                kind = MediaKind.NOVEL,
                extra = path,
            )
        }
        return out
    }

    // ───────────────────── 详情 / 目录 ─────────────────────

    private suspend fun novel(path: String): JSONObject {
        novelCache[path]?.let { return it }
        ensurePlugin()
        val opts = JSONObject().put("isNovel", true)
        val text = call("parseNovel", args(path, opts))
        val o = runCatching { JSONObject(text) }.getOrElse {
            throw ReaderException("插件没解析出这本书（${it.message}）", retryable = true)
        }
        novelCache[path] = o
        return o
    }

    override suspend fun detail(entry: ProviderEntry): ReaderBook? {
        val path = entry.extra ?: entry.id
        val o = novel(path)
        val chapters = o.optJSONArray("chapters")
        return ReaderBook(
            id = path,
            title = o.optString("name").ifBlank { entry.title },
            author = o.optString("author").takeIf { it.isNotBlank() },
            poster = o.optString("cover").takeIf { it.isNotBlank() },
            desc = o.optString("summary").takeIf { it.isNotBlank() },
            kind = MediaKind.NOVEL,
            status = o.optString("status").takeIf { it.isNotBlank() },
            chapterCount = chapters?.length(),
            sourceKey = key,
            extra = path,
        )
    }

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> {
        val path = book.extra ?: book.id
        val o = novel(path)
        val arr = o.optJSONArray("chapters") ?: return emptyList()
        val out = ArrayList<ReaderChapter>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val cp = c.optString("path").ifBlank { c.optString("url") }
            if (cp.isBlank()) continue
            out += ReaderChapter(
                id = cp,
                title = c.optString("name").ifBlank { "第 ${i + 1} 章" },
                index = c.optInt("chapterNumber", i + 1),
                url = cp,
            )
        }
        return out
    }

    // ───────────────────── 正文 ─────────────────────

    override suspend fun content(chapter: ReaderChapter, book: ReaderBook): ReaderContent? {
        val path = chapter.url ?: chapter.id
        val html = call("parseChapter", args(path))
        val paragraphs = htmlToParagraphs(html)
        if (paragraphs.isEmpty()) {
            throw ReaderException("这一章是空的（可能要登录/付费，或插件选择器失效）")
        }
        return ReaderContent(
            chapterId = chapter.id,
            title = chapter.title,
            paragraphs = paragraphs,
        )
    }

    override suspend fun test(): Result<String> = runCatching {
        ensurePlugin()
        val opts = JSONObject().put("showLatestNovels", false).put("filters", JSONObject(filters()))
        val list = parseList(call("popularNovels", args(1, opts)))
        if (list.isEmpty()) error("插件能装载，但热门列表是空的（站点可能改版）")
        "「${list.first().title}」等 ${list.size} 本"
    }

    /** 正文 HTML → 段落。p 优先；没有 p 就按换行切（很多站用 <br> 排版）。 */
    private fun htmlToParagraphs(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return splitLines(html)
        doc.select("script, style, ins, iframe, noscript, .ads, #ads").remove()
        val ps = doc.select("p, div.paragraph, div.content-line")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && it != "\u00a0" }
        if (ps.size >= 2) return ps
        val body = doc.body()?.html().orEmpty()
        val fromBody = splitLines(
            body.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("<[^>]+>"), "\n")
        )
        return if (fromBody.size > ps.size) fromBody else ps
    }

    private fun splitLines(raw: String): List<String> {
        val text = raw
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        return text.split("\n")
            .map { it.replace('\u00a0', ' ').trim() }
            .filter { it.isNotEmpty() }
    }
}
