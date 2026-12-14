package com.aiotvlauncher.data.reader.comic

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.reader.BaseReaderSource
import com.aiotvlauncher.data.reader.ReaderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 内置漫画源的统一实现：读 [ComicSite] 描述，按选择器抽数据。
 *
 * ## 与小说链路的关系
 * - **共用**：`ReaderSource` 接口、书架、阅读进度表、全局搜索、详情页 UI
 * - **不共用**：正文抽取。漫画只需要"图片 URL 的有序列表"，没有段落/编码/分页正文那套
 *
 * ## 图片为什么必须在这里取
 * 图片地址几乎都靠**页面里的属性**（`data-url`/`data-src`/`src`）给出，
 * 而不是可推测的规律。把解析放在数据层，UI 拿到的是干净的 URL 列表，
 * 换源不用改阅读器。
 */
class ComicReaderSource(
    private val site: ComicSite,
) : BaseReaderSource() {

    override val key: String get() = site.key
    override val label: String get() = site.name
    override val kind: MediaKind get() = MediaKind.COMIC

    /** 全局搜索只收 `canSearch` 的源（见 [com.aiotvlauncher.data.reader.ReaderSearch]）。 */
    override val canSearch: Boolean get() = site.canSearch

    private val root: String get() = site.root.trimEnd('/')

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            // 这类站点多为短连接，连接池复用会偶发 unexpected end of stream
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .retryOnConnectionFailure(true)
            .build()
    }

    // ───────────────────── 分类 / 列表 ─────────────────────

    override suspend fun catalogs(): List<ProviderCatalog> =
        site.channels.map { ProviderCatalog(id = it.prefix, name = it.label, kind = MediaKind.COMIC) }

    override suspend fun test(): Result<String> = runCatching {
        val first = site.channels.firstOrNull()
            ?: throw ReaderException("这个漫画源没有配置分类", configError = true)
        val catalog = ProviderCatalog(id = first.prefix, name = first.label, kind = MediaKind.COMIC)
        val list = entries(catalog, 1, null)
        if (list.isEmpty()) throw ReaderException("首页能打开但没抽到条目（站点结构可能变了）", retryable = true)
        "连接成功 · ${list.size} 部"
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = withContext(Dispatchers.IO) {
        if (!query.isNullOrBlank()) return@withContext search(query)
        // 站点把"全部"一次性铺在一页里（咚漫 1300+ 部），不做分页
        if (page > 1) return@withContext emptyList()

        val path = site.listPath.ifBlank { "/" }
        val doc = parse(fetchHtml(absolutize(path)))
        parseList(
            doc,
            itemSel = site.listItemSelector,
            nameSel = site.listNameSelector,
            linkSel = site.listLinkSelector,
            coverSel = site.listCoverSelector,
            subSel = site.listSubSelector,
        )
    }

    private suspend fun search(query: String): List<ProviderEntry> {
        if (!site.canSearch) {
            throw ReaderException("「${site.name}」没有可用的站内搜索", configError = true)
        }
        val url = absolutize(site.searchUrl.replace("{k}", URLEncoder.encode(query, "UTF-8")))
        val html = fetchHtml(url)
        Log.d(TAG, "搜索 $url → ${html.length} 字符")
        val doc = parse(html)
        val items = parseList(
            doc,
            itemSel = site.searchItemSelector.ifBlank { site.listItemSelector },
            nameSel = site.searchNameSelector.ifBlank { site.listNameSelector },
            linkSel = site.listLinkSelector,
            coverSel = site.listCoverSelector,
            subSel = site.listSubSelector,
        )
        Log.d(TAG, "搜索解析：${items.size} 条")
        // 搜索结果页常混着推荐位，优先保留标题命中的
        val hit = items.filter { it.title.contains(query, ignoreCase = true) }
        return if (hit.isNotEmpty()) hit else items
    }

    private fun parseList(
        doc: Document,
        itemSel: String,
        nameSel: String,
        linkSel: String,
        coverSel: String,
        subSel: String,
    ): List<ProviderEntry> {
        if (itemSel.isBlank()) return emptyList()
        val out = ArrayList<ProviderEntry>()
        for (el in select(doc, itemSel)) {
            val nameEl = selectFirst(el, nameSel) ?: continue
            val title = nameEl.text().trim()
            if (title.length < 1 || title.length > 60) continue

            // 链接优先从书名元素自身取（书名常常就是 <a>），再退回 linkSel
            val selfHref = nameEl.absUrl("href").ifBlank {
                if (nameEl.tagName().equals("a", true)) nameEl.attr("href") else ""
            }
            val href = selfHref.ifBlank {
                selectFirst(el, linkSel.ifBlank { "a" })?.absUrl("href").orEmpty()
            }
            if (href.isBlank()) continue

            val cover = selectFirst(el, coverSel)?.let { img(it) }.orEmpty()
            val sub = if (subSel.isBlank()) "" else selectFirst(el, subSel)?.text()?.trim().orEmpty()

            out.add(
                ProviderEntry(
                    id = absolutize(href),
                    title = title,
                    subtitle = sub.takeIf { it.isNotBlank() },
                    poster = cover.takeIf { it.isNotBlank() },
                    kind = MediaKind.COMIC,
                    extra = absolutize(href),
                )
            )
        }
        return out.distinctBy { it.id }
    }

    // ───────────────────── 详情 / 目录 ─────────────────────

    override suspend fun detail(entry: ProviderEntry): ReaderBook? = withContext(Dispatchers.IO) {
        val url = entry.extra?.takeIf { it.startsWith("http", true) } ?: entry.id
        val doc = parse(fetchHtml(url))

        val title = selectFirst(doc, site.detailTitleSelector)?.text()?.trim()
            ?.takeIf { it.isNotBlank() } ?: entry.title
        val author = selectFirst(doc, site.detailAuthorSelector)?.text()
            ?.let { cleanAuthor(it) }
            ?: entry.subtitle
        val coverFromMeta = if (site.detailCoverMeta.isNotBlank()) {
            doc.selectFirst("meta[property=${site.detailCoverMeta}]")
                ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
                ?.let { absolutize(it) }
        } else null
        val cover = coverFromMeta
            ?: selectFirst(doc, site.detailCoverSelector)?.let { img(it) }?.takeIf { it.isNotBlank() }
            ?: entry.poster
        val desc = when {
            site.detailDescMeta.isNotBlank() ->
                doc.selectFirst("meta[property=${site.detailDescMeta}]")
                    ?.attr("content")?.trim()?.takeIf { it.length > 4 }
                    ?: selectFirst(doc, site.detailDescSelector)?.text()?.trim()
            else -> selectFirst(doc, site.detailDescSelector)?.text()?.trim()
        }
        val status = selectFirst(doc, site.detailStatusSelector)?.text()?.trim()

        val chapters = loadToc(url, doc)
        ReaderBook(
            id = url,
            title = title,
            author = author,
            poster = cover,
            desc = desc?.takeIf { it.length > 4 },
            kind = MediaKind.COMIC,
            status = status?.takeIf { it.isNotBlank() },
            chapterCount = chapters.size.takeIf { it > 0 },
            sourceKey = key,
            extra = url,
        )
    }

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> =
        withContext(Dispatchers.IO) {
            val url = book.extra?.takeIf { it.startsWith("http", true) } ?: book.id
            val doc = parse(fetchHtml(url))
            val raw = loadToc(url, doc)
            if (raw.isEmpty()) throw ReaderException("没抽到目录（站点结构可能变了）", retryable = true)
            raw.mapIndexed { i, c -> ReaderChapter(id = c.url, title = c.name, index = i, url = c.url) }
        }

    private data class RawChapter(val name: String, val url: String)

    /**
     * 抽目录，并补齐分页。
     *
     * 很多站的目录是"最新 10 话 + 分页"，只抽当前页会导致**前面的章节永远点不到**
     * （咚漫实测：第 1 话在第 2 页，只读第一页会看不到开头）。
     * 所以这里从 `.paginate` 里把 `page=N` 全抓出来逐页取，按 URL 去重。
     */
    private suspend fun loadToc(bookUrl: String, first: Document): List<RawChapter> {
        val merged = ArrayList<RawChapter>()
        val seen = HashSet<String>()
        var current = parseToc(first)
        current.forEach { if (seen.add(it.url)) merged.add(it) }

        val pages = paginatePages(first, bookUrl)
        for (p in pages) {
            if (p <= 1) continue
            val url = withPage(bookUrl, p)
            val doc = runCatching { parse(fetchHtml(url)) }.getOrNull() ?: continue
            val more = parseToc(doc)
            val fresh = more.filter { seen.add(it.url) }
            if (fresh.isEmpty()) break
            merged.addAll(fresh)
        }

        // 目录顺序：站点多为"最新话在前"，[ComicSite.tocReversed] 控制反转
        return if (site.tocReversed) merged.asReversed() else merged
    }

    private fun parseToc(doc: Document): List<RawChapter> {
        val container = site.tocItemSelector.split(',')
            .firstOrNull()?.trim().orEmpty()
            .ifBlank { return emptyList() }

        val out = ArrayList<RawChapter>()
        for (a in select(doc, container)) {
            val nameEl = if (site.tocNameSelector.isBlank()) a else selectFirst(a, site.tocNameSelector) ?: a
            val name = nameEl.text().trim().ifBlank { a.text().trim() }
            if (name.isEmpty() || name.length > 60) continue
            if (site.tocSkipText.any { name == it || name.startsWith(it) }) continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val abs = absolutize(href)
            if (!abs.startsWith("http", true)) continue
            out.add(RawChapter(name, abs))
        }
        return out.distinctBy { it.url }
    }

    /** 从分页控件里抓出所有页码。 */
    private fun paginatePages(doc: Document, bookUrl: String): List<Int> {
        if (site.tocPaginateSelector.isBlank()) return emptyList()
        val pages = LinkedHashSet<Int>()
        for (a in select(doc, site.tocPaginateSelector)) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val n = Regex("[?&]page=(\\d+)").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (n != null && n <= site.tocMaxPages) pages.add(n)
        }
        return pages.sorted()
    }

    private fun withPage(url: String, page: Int): String {
        val noPage = url.replace(Regex("[?&]page=\\d+"), "")
        val sep = if (noPage.contains('?')) "&" else "?"
        return "$noPage${sep}page=$page"
    }

    // ───────────────────── 图片 ─────────────────────

    override suspend fun images(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ComicPages? = withContext(Dispatchers.IO) {
        val url = chapter.url ?: chapter.id
        val doc = parse(fetchHtml(url))

        val out = LinkedHashSet<String>()
        for (el in select(doc, site.pageImageSelector)) {
            val e = if (el.tagName().equals("img", true)) el else el.selectFirst("img") ?: el
            val raw = site.pageImageAttrs
                .asSequence()
                .map { e.attr(it).trim() }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
            if (raw.isBlank()) continue
            if (raw.startsWith("data:")) continue
            if (site.pageImageSkip.any { raw.contains(it, ignoreCase = true) }) continue
            val abs = absolutize(raw)
            if (abs.startsWith("http", true)) out.add(abs)
        }

        Log.i(TAG, "图片 ${chapter.title}：${out.size} 张，首张=${out.firstOrNull()}")
        if (out.isEmpty()) {
            throw ReaderException("这一话没取到图片（站点结构可能变了）", retryable = true)
        }
        ComicPages(chapterId = chapter.id, title = chapter.title, images = out.toList())
    }

    // ───────────────────── 工具 ─────────────────────

    private suspend fun fetchHtml(url: String): String {
        if (!url.startsWith("http", true)) {
            throw ReaderException("地址不合法：$url", configError = true)
        }
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", "$root/")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()

        val result = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) {
                        val retry = r.code >= 500 || r.code == 429
                        throw ReaderException(
                            "HTTP ${r.code}（${if (retry) "可重试" else "站点拒绝或路径已变"}）",
                            retryable = retry,
                        )
                    }
                    decode(r.body?.bytes() ?: ByteArray(0), r.header("Content-Type").orEmpty())
                }
            }
        }
        return result ?: throw ReaderException("请求超时（${TIMEOUT_MS / 1000}s）", retryable = true)
    }

    /** 编码：站点声明 > 严格 UTF-8 > GBK。漫画站也有 GBK 老站，但不该写死。 */
    private fun decode(bytes: ByteArray, contentType: String = ""): String {
        Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { cs ->
                runCatching { String(bytes, charset(cs)) }
                    .getOrNull()?.takeIf { s -> !s.contains('\uFFFD') }?.let { return it }
            }
        val utf8 = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
        if (utf8 != null && !utf8.contains('\uFFFD')) return utf8
        val gbk = runCatching { String(bytes, charset("GBK")) }.getOrNull()
        if (gbk != null && !gbk.contains('\uFFFD')) return gbk
        return utf8 ?: String(bytes, Charsets.UTF_8)
    }

    private fun parse(html: String): Document {
        val doc = Jsoup.parse(html, "$root/")
        doc.outputSettings().prettyPrint(false)
        return doc
    }

    private fun select(scope: Element, selector: String): List<Element> {
        if (selector.isBlank()) return emptyList()
        return runCatching { scope.select(selector).toList() }.getOrElse {
            Log.w(TAG, "选择器无效「$selector」：${it.message}")
            emptyList()
        }
    }

    /** 逗号选择器按**书写顺序**逐个试（jsoup 原生按文档顺序，会取错元素）。 */
    private fun selectFirst(scope: Element, selector: String): Element? {
        if (selector.isBlank()) return null
        for (part in selector.split(',')) {
            val s = part.trim()
            if (s.isEmpty()) continue
            val hit = runCatching { scope.select(s).firstOrNull() }.getOrNull()
            if (hit != null) return hit
        }
        return null
    }

    private fun img(el: Element): String {
        val e = if (el.tagName().equals("img", true)) el else el.selectFirst("img") ?: el
        val src = listOf("data-src", "data-original", "src", "data-url")
            .map { e.attr(it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return absolutize(src)
    }

    private fun absolutize(src: String): String {
        val s = src.trim()
        return when {
            s.isBlank() -> ""
            s.startsWith("http", true) -> s
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> root + s
            else -> "$root/$s"
        }
    }

    private fun cleanAuthor(raw: String): String? {
        val t = raw.replace('\u00A0', ' ')
            .replace(Regex("\\s+"), " ")
            .replace("作家信息", "")
            .trim()
        return t.takeIf { it.isNotBlank() }
    }

    private companion object {
        const val TAG = "ComicReader"
        const val TIMEOUT_MS = 20_000L
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
