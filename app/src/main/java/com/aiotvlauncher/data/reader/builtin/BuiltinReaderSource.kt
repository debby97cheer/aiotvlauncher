package com.aiotvlauncher.data.reader.builtin

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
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
 * 内置书源的统一实现：读 [BuiltinSite] 描述，按选择器抽数据。
 *
 * ## 一句话设计
 * 一个类 + 一堆数据 = 多个书源。新增站点只加一条 [BuiltinSites.ALL]，不改这里。
 *
 * ## 为什么不复用 Legado 引擎
 * Legado 引擎（`data/reader/legado/`）是为**外来书源 JSON** 造的，链路是
 * `规则字符串 → RuleSplitter → RuleEngine → js 运行时`，光是跑通就要 jsoup + JsoupXpath + QuickJS。
 * 内置源的结构是我们自己跟站点对齐过的，直接用 jsoup 选择器最省、最不容易坏，
 * 而且出问题时能一眼在代码里看到是哪个选择器。
 *
 * 两条链路并存是刻意的：内置源保证"开箱一定有能读的"，Legado 源负责"用户自己扩充"。
 */
class BuiltinReaderSource(
    private val site: BuiltinSite,
) : BaseReaderSource() {

    override val key: String get() = site.key
    override val label: String get() = site.name
    override val kind: MediaKind get() = site.kind

    /**
     * 这个源能不能搜索。
     *
     * UI 在用户点「搜索」**之前**就要知道，否则会先弹输入框、
     * 输完才被告知"此源不支持搜索"，白输入一次。
     */
    val searchable: Boolean get() = site.canSearch

    /** 全局搜索只看这个字段（见 [com.aiotvlauncher.data.reader.ReaderSearch]）。 */
    override val canSearch: Boolean get() = site.canSearch

    private val root: String get() = site.root.trimEnd('/')

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            // 这类站点多为 HTTP/1.0 或短连接，连接池复用会偶发
            // `unexpected end of stream`（照搬视频侧踩过的坑）
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .retryOnConnectionFailure(true)
            .build()
    }

    // ───────────────────── 分类 ─────────────────────

    override suspend fun catalogs(): List<ProviderCatalog> =
        site.channels.map { ProviderCatalog(id = it.prefix, name = it.label, kind = site.kind) }

    override suspend fun test(): Result<String> = runCatching {
        val cats = site.channels
        if (cats.isEmpty()) throw ReaderException("这个内置源没有配置分类", configError = true)
        val list = entries(ProviderCatalog(id = cats.first().prefix, name = cats.first().label), 1, null)
        if (list.isEmpty()) throw ReaderException("首页能打开但没抽到书目（站点结构可能变了）", retryable = true)
        "连接成功 · ${cats.size} 个分类，首屏 ${list.size} 本"
    }

    // ───────────────────── 列表 / 搜索 ─────────────────────

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = withContext(Dispatchers.IO) {
        if (!query.isNullOrBlank()) return@withContext search(query, page)

        val html = fetchHtml(listUrl(catalog.id, page))
        val doc = parse(html)
        parseList(
            doc,
            itemSel = site.listItemSelector,
            nameSel = site.listNameSelector,
            urlSel = site.listUrlSelector,
            coverSel = site.listCoverSelector,
            subSel = site.listSubSelector,
        )
    }

    /** 站内搜索。没配搜索地址时明确抛「不支持」，不要静默返回空让用户瞎猜。 */
    private suspend fun search(query: String, page: Int): List<ProviderEntry> {
        if (!site.canSearch) {
            throw ReaderException("「${site.name}」没有可用的站内搜索，请改用分类浏览", configError = true)
        }
        val url = site.searchUrl
            .replace("{k}", enc(query))
            .replace("{p}", page.toString())
        val doc = parse(fetchHtml(url))
        val items = parseList(
            doc,
            itemSel = site.searchItemSelector.ifBlank { site.listItemSelector },
            nameSel = site.searchNameSelector.ifBlank { site.listNameSelector },
            urlSel = site.searchUrlSelector.ifBlank { site.listUrlSelector },
            coverSel = site.searchCoverSelector.ifBlank { site.listCoverSelector },
            subSel = site.listSubSelector,
        )
        // 搜索页常常混入"相关推荐/最新更新"这类区块，只保留标题命中关键词的条目
        val hit = items.filter { it.title.contains(query, ignoreCase = true) }
        return if (hit.isNotEmpty()) hit else items
    }

    private fun listUrl(channel: String, page: Int): String {
        val prefix = channel.ifBlank { site.channels.firstOrNull()?.prefix.orEmpty() }
        val path = if (page <= 1) {
            site.listFirstPagePattern.replace("{c}", prefix)
        } else {
            site.listPagePattern.replace("{c}", prefix).replace("{p}", page.toString())
        }
        return absolutize(path)
    }

    /**
     * 列表页解析。
     *
     * 有个真实坑：`ul.list li` 这类选择器在很多站会**同时命中侧栏推荐**，
     * 抽出来一堆重复书。所以这里去掉没有书名/没有地址的项，再按地址去重。
     */
    private fun parseList(
        doc: Document,
        itemSel: String,
        nameSel: String,
        urlSel: String,
        coverSel: String,
        subSel: String,
    ): List<ProviderEntry> {
        val items = select(doc, itemSel)
        val out = ArrayList<ProviderEntry>(items.size)
        for (el in items) {
            val nameEl = selectFirst(el, nameSel) ?: continue
            val title = nameEl.text().trim()
            if (title.isEmpty()) continue
            // 书名过短/过长的多半是"更多""全部"这类按钮
            if (title.length < 2 || title.length > 60) continue

            // 地址优先从**书名元素**取：书名链接一定指向书籍页；
            // `urlSel` 是兜底（有些站书名是纯文本，链接在别处）。
            val fromName = (nameEl as? Element)?.absUrl("href").orEmpty()
            val href = fromName.ifBlank {
                if (urlSel.isBlank()) "" else selectFirst(el, urlSel)?.absUrl("href").orEmpty()
            }
            if (href.isBlank()) continue

            val cover = selectFirst(el, coverSel)
                ?.let { img(it) }
                .orEmpty()
                .ifBlank { deriveListCoverUrl(href) }
            val sub = if (subSel.isBlank()) "" else selectFirst(el, subSel)?.text()?.trim().orEmpty()

            out.add(
                ProviderEntry(
                    id = href,
                    title = title,
                    subtitle = sub.takeIf { it.isNotBlank() },
                    poster = cover.takeIf { it.isNotBlank() },
                    kind = site.kind,
                    extra = href,
                )
            )
        }
        return out.distinctBy { it.id }
    }

    /**
     * 列表项没有 `<img>` 时按书籍地址推导封面。
     *
     * 写法与 [deriveTocUrl] 一致：正则捕获组从后往前替换，避免 `$1` 吃掉 `$12`。
     * 推导失败返回空串，卡片自动回落到书名首字占位，不会因此丢条目。
     */
    private fun deriveListCoverUrl(bookUrl: String): String {
        if (site.listCoverUrlFrom.isBlank() || site.listCoverUrlTo.isBlank()) return ""
        return runCatching {
            Regex(site.listCoverUrlFrom).find(bookUrl)?.let { m ->
                var s = site.listCoverUrlTo.replace("{ROOT}", root)
                for (i in m.groupValues.indices.reversed()) {
                    s = s.replace("\$$i", m.groupValues[i])
                }
                absolutize(s)
            } ?: ""
        }.getOrDefault("")
    }

    // ───────────────────── 详情 / 目录 ─────────────────────

    override suspend fun detail(entry: ProviderEntry): ReaderBook? = withContext(Dispatchers.IO) {
        val url = entry.extra?.takeIf { it.startsWith("http", true) } ?: entry.id
        val doc = parse(fetchHtml(url))

        // 元标签优先：`og:novel:*` 是站点为 SEO 埋的标准字段，改版时最不容易动
        val meta: (String) -> String = { name ->
            doc.selectFirst("meta[property=$name]")?.attr("content").orEmpty().trim()
        }
        fun pick(metaKey: String, selector: String): String? {
            if (site.bookUseMeta) {
                meta(metaKey).takeIf { it.isNotBlank() }?.let { return it }
            }
            if (selector.isBlank()) return null
            return selectFirst(doc, selector)?.text()?.trim()?.takeIf { it.isNotBlank() }
        }

        val title = pick("og:novel:book_name", site.bookNameSelector) ?: entry.title
        val author = pick("og:novel:author", site.bookAuthorSelector)
        val status = pick("og:novel:status", site.bookStatusSelector)
        val desc = pick("og:description", site.bookDescSelector)?.takeIf { it.length > 4 }
        val coverRaw = if (site.bookUseMeta) {
            meta("og:image").takeIf { it.isNotBlank() }
        } else null
        val poster = when {
            coverRaw != null -> absolutize(coverRaw)
            site.bookCoverSelector.isBlank() -> entry.poster
            else -> selectFirst(doc, site.bookCoverSelector)?.let { img(it) }?.takeIf { it.isNotBlank() }
                ?: entry.poster
        }

        val chapters = loadToc(url, doc)
        ReaderBook(
            id = url,
            title = title,
            author = cleanAuthor(author),
            poster = poster,
            desc = desc,
            kind = site.kind,
            status = status,
            wordCount = if (site.bookWordCountSelector.isBlank()) null else
                selectFirst(doc, site.bookWordCountSelector)?.text()?.let { parseWordCount(it) },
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
            if (raw.isEmpty()) {
                throw ReaderException("没抽到目录（站点结构可能变了）", retryable = true)
            }
            raw.mapIndexed { i, c ->
                ReaderChapter(
                    id = c.url,
                    title = c.name,
                    index = i,
                    url = c.url,
                )
            }
        }

    /**
     * 取完整目录。
     *
     * 两条路：
     * - [BuiltinSite.tocUrlFrom] 为空：目录就在详情页里，直接抽
     * - 非空：先按正则跳到独立目录页，再抽（含多页目录）
     */
    private suspend fun loadToc(bookUrl: String, bookDoc: Document): List<RawChapter> {
        if (site.tocUrlFrom.isBlank()) return parseToc(bookDoc)

        val tocUrl = deriveTocUrl(bookUrl)
        if (tocUrl.isBlank()) return parseToc(bookDoc)

        val first = parseToc(parse(fetchHtml(tocUrl)))
        if (first.isEmpty()) {
            // 独立目录页抽不到就退回详情页，至少还能读最新几十章
            Log.w(TAG, "目录页抽空，回退详情页：$tocUrl")
            return parseToc(bookDoc)
        }
        if (site.tocPagePattern.isBlank()) return first

        // 多页目录：第 1 页地址里的 `_1.html` 剥成前缀，逐页抓。
        //
        // **必须按"这一页有没有新增章节"来停止**，不能只看"这页有没有抽到东西"。
        // 新笔趣阁的 `mulu_2.html` 会返回和 `mulu_1.html` 一模一样的内容，
        // 只判空的话会一路抓到 100 页上限，得到 100×28=2800 章（全是重复）。
        // 实测就踩了这个：目录显示 2800 章，而全书只有 28 章。
        val base = tocUrl.substringBeforeLast("_").ifBlank { tocUrl }
        val out = ArrayList(first)
        val seenUrls = first.map { it.url }.toHashSet()
        var page = 2
        while (page <= MAX_TOC_PAGES) {
            val url = site.tocPagePattern
                .replace("{t}", base.removeSuffix(".html"))
                .replace("{p}", page.toString())
            if (url == tocUrl) break
            val more = runCatching { parseToc(parse(fetchHtml(url))) }.getOrElse { emptyList() }
            if (more.isEmpty()) break
            val fresh = more.filter { seenUrls.add(it.url) }
            // 一页里全是老章节 = 站点在重复返回同一份目录，停
            if (fresh.isEmpty()) break
            out.addAll(fresh)
            page++
        }
        return out
    }

    /** 详情页地址 → 完整目录页地址。 */
    private fun deriveTocUrl(bookUrl: String): String {
        if (site.tocUrlFrom.isBlank()) return ""
        return runCatching {
            Regex(site.tocUrlFrom).find(bookUrl)?.let { m ->
                var s = site.tocUrlTo.replace("{ROOT}", root)
                // 从后往前替换，避免 $1 把 $12 的前缀吃掉
                for (i in m.groupValues.indices.reversed()) {
                    s = s.replace("\$$i", m.groupValues[i])
                }
                absolutize(s)
            } ?: ""
        }.getOrElse { "" }
    }

    private data class RawChapter(val name: String, val url: String)

    /**
     * 目录解析。
     *
     * 三个真实问题都在这儿处理：
     * 1. `tocContainerSelector` 是**多个候选**，站点可能只命中其中一个；
     * 2. 目录里常混着「开始阅读」「TXT下载」这类非章节链接；
     * 3. 同一章可能因为"最新章节"区块而重复出现两次（去重 + 保序）。
     */
    private fun parseToc(doc: Document): List<RawChapter> {
        val container = site.tocContainerSelector
            .split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { sel -> selectFirst(doc, sel) }
            .firstOrNull { el -> select(el, site.tocItemSelector).isNotEmpty() }
            ?: doc

        val linkSel = site.tocItemSelector.split(',').firstOrNull()?.trim().orEmpty()
            .ifBlank { "a" }

        val out = ArrayList<RawChapter>()
        val seen = HashSet<String>()
        for (a in select(container, linkSel)) {
            val name = a.text().trim()
            if (name.isEmpty() || name.length > 60) continue
            if (site.tocSkipText.any { name == it || name.startsWith(it) }) continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val abs = absolutize(href)
            if (!abs.startsWith("http", true)) continue
            if (!seen.add(abs)) continue
            out.add(RawChapter(name, abs))
        }

        // 章节顺序：三种站三种处理
        // 1. tocSortByNumber：目录页本身乱序（倒序 + 续接 + 重复），按章节号重排
        // 2. tocReversed：目录页整体倒序，反转即可
        // 3. 其余：按页面原顺序（多数站就是正序）
        val ordered = when {
            site.tocSortByNumber -> sortByChapterNumber(out)
            site.tocReversed -> out.asReversed()
            else -> out
        }
        return ordered
    }

    /**
     * 按章节号重排。
     *
     * 从标题里抓第一个数字（支持「第123章」「第 123 章」「第十二章」这类中文数字只取阿拉伯数字，
     * 中文数字靠 [cnToInt] 兜）。抓不到的（番外、序章）排到最后并保持原相对顺序。
     *
     * 为什么要这个：新笔趣阁的目录页是"28→16 倒序，再 1→28 正序续接"的混合，
     * 光看页面顺序根本排不出正确阅读顺序，用户点"下一章"会跳到错误的章。
     */
    private fun sortByChapterNumber(list: List<RawChapter>): List<RawChapter> =
        list.sortedWith(
            compareBy(
                { chapterNumber(it.name) ?: Int.MAX_VALUE },
                { it.name }
            )
        )

    /** 从章节标题里取章号。取不到返回 null。 */
    private fun chapterNumber(title: String): Int? {
        Regex("第\\s*(\\d+)\\s*[章节回]").find(title)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("(\\d+)\\s*[章节回]").find(title)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("第\\s*([零一二三四五六七八九十百千]+)\\s*[章节回]").find(title)?.let {
            return cnToInt(it.groupValues[1])
        }
        return null
    }

    /** 中文数字 → int，覆盖到「一万」这类。认不出返回 null。 */
    private fun cnToInt(s: String): Int? {
        val digit = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        val unit = mapOf('十' to 10, '百' to 100, '千' to 1000, '万' to 10000)
        var total = 0
        var section = 0
        var lastDigit = 0
        for (ch in s) {
            val d = digit[ch]
            if (d != null) {
                lastDigit = d
                continue
            }
            val u = unit[ch] ?: return null
            val base = if (lastDigit == 0) 1 else lastDigit
            section += base * u
            lastDigit = 0
            if (u == 10000) {
                total += section
                section = 0
            }
        }
        val r = total + section + lastDigit
        return r.takeIf { it > 0 }
    }

    /**
     * 从「作者：xxx」里剥掉前缀。
     *
     * 不能只 `removePrefix("作者：")`：真实页面里常带全角空格
     * （`作&nbsp;&nbsp;者：`、`作者 ：`），前缀形态有好几种，
     * 用正则一次吃掉「作者 + 若干空白/冒号」最稳。
     */
    private fun cleanAuthor(raw: String?): String? {
        val t = normalizeSpaces(raw?.trim().orEmpty())
        if (t.isEmpty()) return null
        val cleaned = t.replace(Regex("^\\s*作\\s*者\\s*[：:]?\\s*"), "").trim()
        return cleaned.takeIf { it.isNotBlank() }
    }

    // ───────────────────── 正文 ─────────────────────

    override suspend fun content(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ReaderContent? = withContext(Dispatchers.IO) {
        var url = chapter.url ?: chapter.id
        val acc = ArrayList<String>()
        var guard = 0
        // 正文分页：一页约 2–3 千字，真实章节常被拆 2–5 页。
        // 上限 20 页，防止某个站的"下一页"自指导致死循环。
        while (url.isNotBlank() && guard < MAX_PAGES) {
            guard++
            val doc = parse(fetchHtml(url))
            acc.addAll(extractParagraphs(doc))
            if (site.nextPageText.isBlank()) break
            url = nextPageUrl(doc).orEmpty()
        }

        val cleaned = acc
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { line -> site.contentDropText.any { line.contains(it) } }
            // 章节首行常是标题本身，和阅读页顶部的章名重复
            .let { lines -> if (lines.firstOrNull() == chapter.title) lines.drop(1) else lines }

        if (cleaned.isEmpty()) {
            throw ReaderException("这一章没抽到正文（站点结构可能变了）", retryable = true)
        }
        ReaderContent(
            chapterId = chapter.id,
            title = chapter.title,
            paragraphs = cleaned,
        )
    }

    private fun nextPageUrl(doc: Document): String? {
        val scopes = site.nextPageSelector.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        for (scope in scopes) {
            val box = selectFirst(doc, scope) ?: continue
            val a = select(box, "a").firstOrNull { it.text().trim() == site.nextPageText } ?: continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) continue
            val abs = absolutize(href)
            if (abs.startsWith("http", true)) return abs
        }
        return null
    }

    private fun extractParagraphs(doc: Document): List<String> {
        val box = site.contentSelector
            .split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { sel -> selectFirst(doc, sel) }
            .firstOrNull { it.text().trim().length > 80 }
            ?: return emptyList()

        // 站点把段落塞进 base64 的，先还原成 HTML 再走正常路径
        if (site.contentBase64) {
            val decoded = decodeBase64Blocks(box.html())
            if (decoded.isNotBlank()) {
                val sub = Jsoup.parse(decoded, box.baseUri())
                if (site.contentParagraphSelector.isNotBlank()) {
                    val ps = select(sub, site.contentParagraphSelector).map { it.text().trim() }
                    if (ps.isNotEmpty()) return ps
                }
            }
        }

        if (site.contentParagraphSelector.isNotBlank()) {
            val ps = select(box, site.contentParagraphSelector)
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
            if (ps.size >= 2) return ps
        }

        // 兜底：按 innerText 的行切。很多站正文就是一个 div 里塞 `<br>` 分行的纯文本。
        return box.wholeText()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /**
     * 还原 `qsbs.bb('<base64>')` 这类写法。
     *
     * 有的站为了防采集，把每个 `<p>` base64 之后再用 `document.writeln` 写出来。
     * 这里不做通用 JS 执行（那要 QuickJS + 完整沙箱），只认这一种明确形态：
     * 匹配所有 `xx.bb('...')` 的字符串参数，逐个 base64 解码后拼起来。
     */
    private fun decodeBase64Blocks(html: String): String {
        val re = Regex("""\w+\.bb\(\s*['"]([A-Za-z0-9+/=\s]+)['"]\s*\)""")
        val sb = StringBuilder()
        var found = false
        for (m in re.findAll(html)) {
            val raw = m.groupValues[1].replace(Regex("\\s"), "")
            val bytes = runCatching {
                android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
            }.getOrNull() ?: continue
            found = true
            sb.append(String(bytes, Charsets.UTF_8))
        }
        if (!found) return ""
        // 段落之间补换行，避免 `<p>a</p><p>b</p>` 粘成一行
        return sb.toString().replace("</p>", "</p>\n")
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

        // 站点偶发 500 / 429 很常见（新笔趣阁实测同一个分类页第一次 500、紧接着 200）。
        // 只把可重试错误自动重发一次，403/404 这类规则问题仍立刻如实上报。
        var last: ReaderException? = null
        for (attempt in 0 until 2) {
            val outcome = runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        client.newCall(req).execute().use { r ->
                            if (!r.isSuccessful) {
                                // 403/404 是"这个站拦了/结构变了"，不是临时网络问题
                                val retry = r.code >= 500 || r.code == 429
                                throw ReaderException(
                                    "HTTP ${r.code}（${if (retry) "可重试" else "站点拒绝或路径已变"}）",
                                    retryable = retry,
                                )
                            }
                            decode(r.body?.bytes() ?: ByteArray(0), r.header("Content-Type").orEmpty())
                        }
                    }
                } ?: throw ReaderException("请求超时（${TIMEOUT_MS / 1000}s）", retryable = true)
            }
            outcome.onSuccess { return it }
            val e = outcome.exceptionOrNull()
            if (e is ReaderException && e.retryable) {
                last = e
                if (attempt == 0) kotlinx.coroutines.delay(400)
                continue
            }
            throw (e as? ReaderException)
                ?: ReaderException(e?.message ?: "读取失败", retryable = true, cause = e)
        }
        throw last ?: ReaderException("读取失败", retryable = true)
    }

    /**
     * 编码识别。
     *
     * 优先级：站点写死的 charset > **响应头里的 charset** > UTF-8 试解 > GBK 试解。
     *
     * 响应头这一层很重要：`Content-Type: text/html; charset=utf-8` 是站点自己的声明，
     * 比"中文站十有八九是 GBK"这种经验判断可靠得多。
     * 曾经因为写死 GBK 把一个 UTF-8 站整站解成乱码，
     * 连带字数/作者/章节名三个字段一起错（一个编码错伪装成三个解析 bug）。
     */
    private fun decode(bytes: ByteArray, contentType: String = ""): String {
        site.charset?.let { cs ->
            return runCatching { String(bytes, charset(cs)) }.getOrDefault("")
        }
        // 响应头声明了编码就信它
        Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)
            ?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { cs ->
                runCatching { String(bytes, charset(cs)) }
                    .getOrNull()
                    ?.takeIf { s -> !s.contains('\uFFFD') }
                    ?.let { return it }
            }

        val utf8 = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
        if (utf8 != null && !utf8.contains('\uFFFD')) return utf8
        val gbk = runCatching { String(bytes, charset("GBK")) }.getOrNull()
        if (gbk != null && !gbk.contains('\uFFFD')) return gbk
        return listOfNotNull(utf8, gbk)
            .minByOrNull { s -> s.count { it == '\uFFFD' } }
            ?: String(bytes, Charsets.UTF_8)
    }

    private fun parse(html: String): Document {
        // baseUri 给根地址：选择器抽出来的 href 才能通过 absUrl() 正确补全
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

    private fun selectFirst(scope: Element, selector: String): Element? {
        if (selector.isBlank()) return null
        // **必须按书写顺序逐个试**，不能直接 `select("h1 a, h1")`：
        // jsoup 的逗号选择器按**文档顺序**返回，`<h1>` 在 `<h1 a>` 前面，
        // 于是"优先用书名链接"的意图会失效，取到整个 `<h1>`
        // （速读谷实测：书名变成「187.2万字我真没想当武林盟主」，字数被拼进了标题）。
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
        val src = listOf("data-src", "data-original", "src", "lazy-src")
            .map { e.attr(it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return absolutize(src)
    }

    private fun absolutize(src: String): String = when {
        src.isBlank() -> ""
        src.startsWith("http", true) -> src
        src.startsWith("//") -> "https:$src"
        src.startsWith("/") -> root + src
        else -> "$root/$src"
    }

    /**
     * `490.0万字` / `12,345` / `1.2亿` → 数字。
     *
     * 两个真实坑：
     * 1. 站点里的小数点常是**全角** `．` 或 `。`，只认 ASCII `.` 会把 `454.6万字` 读成 `454`；
     * 2. 中文站大量用「亿」，不处理会少四个数量级。
     * 读不出来返回 null，不瞎猜。
     */
    private fun parseWordCount(text: String): Long? {
        val t = normalizeSpaces(text)
            .replace("．", ".").replace("。", ".").replace(",", "")
            .trim()
        val m = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(亿|万|千)?").find(t) ?: return null
        val base = m.groupValues[1].toDoubleOrNull() ?: return null
        val mul = when (m.groupValues[2]) {
            "亿" -> 100_000_000.0
            "万" -> 10_000.0
            "千" -> 1_000.0
            else -> 1.0
        }
        return (base * mul).toLong().takeIf { it > 0 }
    }

    /**
     * 把各种"看着是空格但不是空格"的字符统一成半角空格。
     *
     * 中文站的标题/作者/字数里混 `&nbsp;`(U+00A0)、全角空格(U+3000)、
     * 细空格(U+2009) 非常常见。正则里的 `\s` 在 Java 默认模式下**不匹配** U+00A0，
     * 于是 `187.2万字`（数字与万之间有 nbsp）会退化成 `187`，
     * `作 者：` 也剥不掉前缀。先归一化再匹配最稳。
     */
    private fun normalizeSpaces(s: String): String = s
        .replace('\u00A0', ' ')
        .replace('\u3000', ' ')
        .replace('\u2000', ' ')
        .replace('\u2009', ' ')
        .replace('\u202F', ' ')
        .replace(Regex("[ \\t]{2,}"), " ")

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private companion object {
        const val TAG = "BuiltinReader"
        const val TIMEOUT_MS = 20_000L
        const val MAX_PAGES = 20
        const val MAX_TOC_PAGES = 100
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
