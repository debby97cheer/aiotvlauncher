package com.aiotvlauncher.data.reader.legado

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
import com.aiotvlauncher.data.reader.BaseReaderSource
import com.aiotvlauncher.data.reader.ReaderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Legado 书源的 `ReaderSource` 实现。
 *
 * ## 一条请求到正文的完整链路
 * ```
 * entries()     搜索 / 发现 → 列表页
 *   └ bookList 切分条目，再对每条的 name/author/bookUrl 求值
 * detail()      详情页 → 书名/作者/简介/封面/目录地址
 *   └ bookInfo.init（AllInOne 正则或 js 返回 JSON）+ @put/@get
 * chapters()    目录页 → 章节，nextTocUrl 支持多页
 * content()     章节页 → 正文，nextContentUrl 支持分页拼接
 * images()      漫画：正文规则里的图片
 * ```
 *
 * ## 三处刻意的取舍
 * **1. 不做 Cookie 池。** 需要登录的源在这里会明确失败，而不是"能搜、正文空白"。
 * 有 `loginUrl` 的源在 [test] 与 [limitations] 里如实提示。
 *
 * **2. `webView:true` 报配置错误。** 这类规则要浏览器渲染后取 DOM。报错比返回空正文有用。
 *
 * **3. 单条字段规则失败不抛异常。** coverUrl 挂了只是封面空；只有
 * 「列表为空 / 目录为空 / 正文为空」才抛 [ReaderException]，因为那才是"读不了"。
 */
class LegadoReaderSource(
    val source: BookSource,
) : BaseReaderSource() {

    private val TAG = "LegadoReader"

    override val key: String get() = "legado:${source.url}"
    override val label: String get() = source.name
    override val kind: MediaKind
        get() = if (source.isComic) MediaKind.COMIC else MediaKind.NOVEL

    /** 视频书源：阅读页据此改走播放链路，不再套「章节 → 正文排版」。 */
    val isVideo: Boolean get() = source.isVideo

    /** 书源自己声明了 searchUrl 才算能搜。 */
    override val canSearch: Boolean get() = source.canSearch

    /** `@put`/`@get`、`java.put`/`java.get` 共用。一个源一个表。 */
    private val sessionVars = ConcurrentHashMap<String, String>()

    @Volatile private var sourceVariable: String = source.variable

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val http by lazy { LegadoHttp(client, source) }

    /**
     * js 运行时。
     *
     * 与 [engine] 互相引用（js 里 `java.getString` 要跑规则，规则里的 `@js:` 要跑 js），
     * 所以两边都必须**显式写类型**，否则 Kotlin 的类型推断会递归爆掉。
     */
    private val js: LegadoJs by lazy {
        LegadoJs(
            defaultHeaders = { sourceHeaderMap() },
            defaultReferer = { source.url },
            ruleEval = { rule, result, base ->
                engine.eval(RuleEngine.Ctx(source = result, baseUrl = base), rule).joinToString("\n")
            },
            ruleCount = { rule, result ->
                engine.rows(RuleEngine.Ctx(source = result, baseUrl = source.url), rule).size
            },
            fetcher = { url, headers, post, body -> http.fetchBlocking(url, headers, post, body) },
        ).also { rt -> rt.setSourceVariableListener { v -> sourceVariable = v } }
    }

    private val engine: RuleEngine by lazy { RuleEngine(js) }

    // ═════════════════════ 元信息 ═════════════════════

    override suspend fun test(): Result<String> = runCatching {
        val notes = limitations()
        val probe: String = when {
            source.canExplore -> {
                val cat = source.explore.catalog().firstOrNull()
                    ?: throw ReaderException("发现地址解析不出分类（写法可能是本项目不认的格式）", configError = true)
                http.fetch(expandUrl(cat.url, key = null, page = 1, base = source.url))
            }
            source.canSearch -> http.fetch(
                expandUrl(source.search.url, key = "测试", page = 1, base = source.url)
            )
            else -> throw ReaderException("这个源既没有搜索地址也没有发现地址", configError = true)
        }
        if (probe.isBlank()) throw ReaderException("站点返回空内容", retryable = true)
        buildString {
            append("连接成功 · 返回 ").append(probe.length).append(" 字符")
            if (notes.isNotEmpty()) append("\n注意：").append(notes.joinToString("；"))
        }
    }

    /**
     * 分类：优先用 exploreUrl 解析出的入口。
     * 没有发现页的源给一个「搜索」占位，让用户至少能搜。
     */
    override suspend fun catalogs(): List<ProviderCatalog> {
        val list = source.explore.catalog().mapIndexed { i, e ->
            ProviderCatalog(id = "ex:$i", name = e.title, kind = kind, key = "ex:$i")
        }
        if (list.isNotEmpty()) return list
        return listOf(ProviderCatalog(id = "search", name = "搜索", kind = kind, key = "search"))
    }

    // ═════════════════════ 列表 ═════════════════════

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = withContext(Dispatchers.IO) {
        if (!query.isNullOrBlank()) search(query, page) else explore(catalog, page)
    }

    private suspend fun search(query: String, page: Int): List<ProviderEntry> {
        if (!source.canSearch) {
            throw ReaderException("「${source.name}」没有搜索规则，只能从发现页进", configError = true)
        }
        val rule = UrlRule.parse(source.search.url)
        val url = expandUrl(rule.url, key = query, page = page, base = source.url)
        val html = http.fetch(
            url = url,
            extraHeaders = rule.headers,
            post = rule.isPost,
            body = expandUrl(rule.body, key = query, page = page, base = source.url),
            charset = rule.charset,
        )
        return parseList(html, url, query, page, source.search)
    }

    private suspend fun explore(catalog: ProviderCatalog, page: Int): List<ProviderEntry> {
        val items = source.explore.catalog()
        val idx = catalog.id.removePrefix("ex:").toIntOrNull()
        val item = idx?.let { items.getOrNull(it) }
            ?: throw ReaderException("这个分类已失效，回设置里刷新书源", retryable = true)

        val rule = UrlRule.parse(item.url)
        val url = expandUrl(rule.url, key = null, page = page, base = source.url)
        val html = http.fetch(
            url = url,
            extraHeaders = rule.headers,
            post = rule.isPost,
            body = expandUrl(rule.body, key = null, page = page, base = source.url),
            charset = rule.charset,
        )

        // Legado 约定：发现规则缺的字段回落到搜索规则
        val rules = RuleSearch(
            bookList = source.explore.bookList.ifBlank { source.search.bookList },
            name = source.explore.name.ifBlank { source.search.name },
            author = source.explore.author.ifBlank { source.search.author },
            kind = source.explore.kind.ifBlank { source.search.kind },
            wordCount = source.explore.wordCount.ifBlank { source.search.wordCount },
            lastChapter = source.explore.lastChapter.ifBlank { source.search.lastChapter },
            intro = source.explore.intro.ifBlank { source.search.intro },
            coverUrl = source.explore.coverUrl.ifBlank { source.search.coverUrl },
            bookUrl = source.explore.bookUrl.ifBlank { source.search.bookUrl },
        )
        return parseList(html, url, null, page, rules)
    }

    private fun parseList(
        html: String,
        url: String,
        key: String?,
        page: Int,
        rules: RuleSearch,
    ): List<ProviderEntry> {
        if (rules.bookList.isBlank()) {
            throw ReaderException("书源没写列表规则（bookList），搜不出东西", configError = true)
        }
        val c = ctx(html, url, key = key, page = page)
        val rows = engine.rows(c, rules.bookList)
        if (rows.isEmpty()) {
            Log.d(TAG, "${source.name} 列表为空：$url")
            return emptyList()
        }

        val out = ArrayList<ProviderEntry>(rows.size)
        for (row in rows) {
            val name = engine.firstOn(c, row, rules.name).orEmpty().trim()
            // 没书名说明这条不是书（导航块/广告位）
            if (name.isEmpty()) continue
            val bookUrl = engine.firstOn(c, row, rules.bookUrl, asUrl = true)
            if (bookUrl.isNullOrBlank()) {
                Log.d(TAG, "${source.name} 条目缺详情地址：$name")
                continue
            }
            // `@js:` bookList 常返回「每行一个 JSON 字符串」。规则里的 `$.coverUrl`
            // 在这种行上偶尔取不到值，卡片就变成灰块。这里直接从行 JSON 兜底一次，
            // 覆盖 coverUrl/cover/pic/image/poster 等常见字段名。
            val cover = engine.firstOn(c, row, rules.coverUrl, asUrl = true)
                ?: (row as? RuleEngine.Row.Json)?.let { j ->
                    runCatching {
                        val o = JSONObject(j.text)
                        sequenceOf("coverUrl", "cover", "pic", "image", "poster")
                            .mapNotNull { o.optString(it).takeIf { v -> v.startsWith("http", true) } }
                            .firstOrNull()
                    }.getOrNull()
                }
            out.add(
                ProviderEntry(
                    id = bookUrl,
                    title = name,
                    subtitle = engine.firstOn(c, row, rules.kind),
                    poster = cover,
                    desc = engine.firstOn(c, row, rules.intro),
                    author = engine.firstOn(c, row, rules.author),
                    kind = kind,
                    extra = bookUrl,
                    year = engine.firstOn(c, row, rules.lastChapter),
                )
            )
        }
        return out
    }

    // ═════════════════════ 详情 ═════════════════════

    override suspend fun detail(entry: ProviderEntry): ReaderBook? = withContext(Dispatchers.IO) {
        val bookUrl = entry.extra ?: entry.id
        val html = http.fetch(bookUrl)
        val c = ctx(html, bookUrl)

        // bookInfo.init 先跑：跑通后 `@get:{x}` 才有东西可取
        val initMap = if (source.bookInfo.init.isNotBlank()) runBookInfoInit(c) else null

        fun field(rule: String): String? {
            if (rule.isBlank()) return null
            // 写成固定地址的规则（`tocUrl: "https://x.com/toc"`）直接返回，
            // 不能丢给规则引擎——`https://` 里的 `//` 会被当成 XPath 求值成空。
            // 真实书源里"目录地址写死"的情况很多（尤其配合固定 API 的站）。
            val fixedUrl = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).find(rule.trim())
            if (fixedUrl != null) return rule.trim()

            // `@get:{x}`：从 init 的结果里按 key 取。
            // 用字符类而不是 `\{`：Android 的部分正则实现对转义花括号比较挑，
            // 实测 `\{` 会抛 "Syntax error in regexp pattern near index 16"。
            val get = Regex("^@get:[{]\\s*([^}]+?)\\s*[}]$").find(rule.trim())
            if (get != null) return initMap?.get(get.groupValues[1].trim())
            return engine.first(c, rule)
        }

        val title = field(source.bookInfo.name)?.takeIf { it.isNotBlank() } ?: entry.title
        val author = field(source.bookInfo.author)?.takeIf { it.isNotBlank() } ?: entry.author

        // 目录地址：源里没写就用详情页地址
        val tocUrl = if (source.bookInfo.tocUrl.isBlank()) {
            bookUrl
        } else {
            field(source.bookInfo.tocUrl)?.let { engine.absolutize(it, bookUrl) } ?: bookUrl
        }

        val bookVars = RuleEngine.BookVars(
            name = title,
            author = author.orEmpty(),
            bookUrl = bookUrl,
            tocUrl = tocUrl,
            origin = source.url,
            originName = source.name,
            kind = field(source.bookInfo.kind).orEmpty(),
            intro = field(source.bookInfo.intro).orEmpty(),
            coverUrl = field(source.bookInfo.coverUrl).orEmpty(),
        )

        // 目录在这里预取一次：详情页要显示章节数，也省掉打开时再请求
        val chapters = runCatching { loadChapters(bookVars) }.getOrElse {
            Log.d(TAG, "${source.name} 取目录失败：${it.message}")
            emptyList()
        }

        ReaderBook(
            id = bookUrl,
            title = title,
            author = author,
            poster = field(source.bookInfo.coverUrl)?.let { engine.absolutize(it, bookUrl) }
                ?: entry.poster,
            desc = field(source.bookInfo.intro)?.let { cleanIntro(it) } ?: entry.desc,
            kind = kind,
            status = field(source.bookInfo.lastChapter),
            wordCount = field(source.bookInfo.wordCount)?.filter { it.isDigit() }?.toLongOrNull(),
            chapterCount = chapters.size.takeIf { it > 0 },
            sourceKey = key,
            extra = JSONObject().apply { put("tocUrl", tocUrl) }.toString(),
        )
    }

    /**
     * 跑 `bookInfo.init`。
     *
     * 两种真实形态（都有对应书源实测）：
     * - `@put:{n:"[property$=book_name]@content", …}` —— 批量求值写进 vars
     * - `@js:…` 返回 `{n:"书名", a:"作者", …}` —— 直接当映射表
     *
     * 跑不通返回 null，字段规则退回各自正常求值。
     */
    private fun runBookInfoInit(c: RuleEngine.Ctx): Map<String, String>? = runCatching {
        val rule = source.bookInfo.init.trim()

        // 同样避开 `\{`：用 `[{]` 字符类
        val put = Regex("^@put:\\s*([{][\\s\\S]*[}])$").find(rule)
        if (put != null) {
            val obj = JSONObject(put.groupValues[1])
            obj.keys().forEach { k ->
                val raw = obj.optString(k)
                if (raw.isNotBlank()) {
                    engine.first(c, raw)?.let { v -> c.vars[k] = v }
                }
            }
            // @get 会直接读 c.vars，这里返回同一份表
            return@runCatching c.vars.toMap()
        }

        val out = engine.first(c, rule) ?: return@runCatching null
        val t = out.trim()
        if (!t.startsWith("{")) return@runCatching null
        val o = JSONObject(t)
        val map = LinkedHashMap<String, String>()
        o.keys().forEach { k -> map[k] = o.optString(k) }
        map
    }.getOrNull()

    // ═════════════════════ 目录 ═════════════════════

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> =
        withContext(Dispatchers.IO) {
            val tocUrl = runCatching {
                JSONObject(book.extra.orEmpty()).optString("tocUrl")
            }.getOrNull().orEmpty().ifBlank { book.id }

            loadChapters(
                RuleEngine.BookVars(
                    name = book.title,
                    author = book.author.orEmpty(),
                    bookUrl = book.id,
                    tocUrl = tocUrl,
                    origin = source.url,
                    originName = source.name,
                    kind = book.kind.name,
                    intro = book.desc.orEmpty(),
                    coverUrl = book.poster.orEmpty(),
                )
            )
        }

    /** 拉目录，支持 `nextTocUrl` 多页顺序追加。 */
    private suspend fun loadChapters(bookVars: RuleEngine.BookVars): List<ReaderChapter> {
        if (source.toc.chapterList.isBlank()) {
            throw ReaderException("这个源没写目录规则（chapterList），读不了", configError = true)
        }

        val out = ArrayList<ReaderChapter>()
        val visited = HashSet<String>()
        var nextUrl: String? = bookVars.tocUrl
        var pages = 0

        while (!nextUrl.isNullOrBlank()) {
            if (!visited.add(nextUrl)) break
            if (++pages > MAX_TOC_PAGES) {
                Log.d(TAG, "目录超过 $MAX_TOC_PAGES 页，停止")
                break
            }
            val url = nextUrl
            val html = http.fetch(url)
            val c = ctx(html, url, book = bookVars)
            val rows = engine.rows(c, source.toc.chapterList)

            if (rows.isEmpty() && out.isEmpty()) {
                throw ReaderException("目录规则没取到章节（规则可能过期）", retryable = true)
            }

            for (row in rows) {
                if (isTrue(engine.firstOn(c, row, source.toc.isVolume))) continue
                val title = engine.firstOn(c, row, source.toc.chapterName) ?: continue
                val chUrl = engine.firstOn(c, row, source.toc.chapterUrl, asUrl = true) ?: continue
                out.add(
                    ReaderChapter(
                        id = chUrl,
                        title = title,
                        index = out.size,
                        locked = isTrue(engine.firstOn(c, row, source.toc.isVip)) ||
                            isTrue(engine.firstOn(c, row, source.toc.isPay)),
                        url = chUrl,
                    )
                )
            }

            nextUrl = if (source.toc.nextTocUrl.isBlank()) {
                null
            } else {
                val raw = engine.firstUrl(c, source.toc.nextTocUrl)
                // js 返回 []/null/"": 没有下一页
                if (raw.isNullOrBlank() || raw == "[]" || raw == "null" || visited.contains(raw)) null
                else raw
            }
        }
        return out
    }

    private fun isTrue(v: String?): Boolean {
        val t = v?.trim().orEmpty()
        if (t.isEmpty()) return false
        return !(t == "null" || t == "false" || t == "0" || t.equals("none", true))
    }

    // ═════════════════════ 正文 ═════════════════════

    override suspend fun content(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ReaderContent? = withContext(Dispatchers.IO) {
        if (source.isComic) return@withContext null
        if (source.content.content.isBlank()) {
            throw ReaderException("这个源没写正文规则（ruleContent.content）", configError = true)
        }
        val url = chapter.url ?: chapter.id
        val html = collectContentPages(url, book, chapter)
        if (html.isBlank()) throw ReaderException("这一章没取到正文", retryable = true)

        val cleaned = applyReplaceRegex(html)
        val paragraphs = engine.htmlToParagraphs(cleaned)
        if (paragraphs.isEmpty()) throw ReaderException("这一章正文为空", retryable = true)
        ReaderContent(chapterId = chapter.id, title = chapter.title, paragraphs = paragraphs)
    }

    override suspend fun images(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ComicPages? = withContext(Dispatchers.IO) {
        if (!source.isComic) return@withContext null
        if (source.content.content.isBlank()) {
            throw ReaderException("这个源没写正文规则，取不到图片", configError = true)
        }
        val url = chapter.url ?: chapter.id
        val html = collectContentPages(url, book, chapter)

        // 漫画正文规则有两种产出：
        // - `![]("url")` markdown 列表（G社那类把图片列表拼成 markdown）
        // - `<img src="…">` HTML
        val md = Regex("!\\[[^\\]]*]\\(\\s*\"?([^\")\\s]+)\"?\\s*\\)").findAll(html)
            .map { engine.absolutize(it.groupValues[1], url) }
            .filter { it.isNotBlank() }
            .toList()
        val imgs = if (md.isNotEmpty()) md else engine.htmlImages(html, url)
        if (imgs.isEmpty()) throw ReaderException("这一话没取到图片", retryable = true)
        ComicPages(
            chapterId = chapter.id,
            title = chapter.title,
            images = imgs.distinct(),
        )
    }

    /**
     * 取正文并拼接 `nextContentUrl` 后续页。
     *
     * 设 [MAX_CONTENT_PAGES] 上限：有些源的下一页规则会指回自己，
     * 不封顶就是死循环。
     */
    private suspend fun collectContentPages(
        firstUrl: String,
        book: ReaderBook,
        chapter: ReaderChapter,
    ): String {
        val bookVars = RuleEngine.BookVars(
            name = book.title,
            author = book.author.orEmpty(),
            bookUrl = book.id,
            tocUrl = firstUrl,
            origin = source.url,
            originName = source.name,
            kind = book.kind.name,
            intro = book.desc.orEmpty(),
            coverUrl = book.poster.orEmpty(),
        )
        val chapterVars = RuleEngine.ChapterVars(
            title = chapter.title, url = firstUrl, index = chapter.index, baseUrl = firstUrl,
        )

        val sb = StringBuilder()
        val visited = HashSet<String>()
        var url: String? = firstUrl
        var pages = 0

        while (!url.isNullOrBlank() && pages < MAX_CONTENT_PAGES) {
            if (!visited.add(url)) break
            val html = http.fetch(url)
            val c = ctx(html, url, book = bookVars, chapter = chapterVars)
            val part = engine.first(c, source.content.content)
            // 首段没命中就把整页丢进去（通用抽取还能捞出点东西，比空白强）
            sb.append(part ?: if (pages == 0) html else "").append('\n')
            pages++

            url = if (source.content.nextContentUrl.isBlank()) null else {
                val next = engine.firstUrl(c, source.content.nextContentUrl)
                if (next.isNullOrBlank() || visited.contains(next)) null else next
            }
        }
        return sb.toString()
    }

    /** `replaceRegex: "##正则##替换"`。 */
    private fun applyReplaceRegex(html: String): String {
        val rr = source.content.replaceRegex
        if (rr.isBlank()) return html
        val parts = RuleSplitter.split(rr).regexParts
        if (parts.isEmpty()) return html
        return parts.fold(html) { acc, p -> p.apply(acc) }
    }

    private fun cleanIntro(intro: String): String {
        val text = if (intro.contains('<')) engine.htmlToParagraphs(intro).joinToString("\n") else intro
        return text.replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    // ═════════════════════ URL 展开 ═════════════════════

    /**
     * 把 URL 规则展开成可请求地址。
     *
     * 顺序：补相对地址 → 换 `{{key}}`/`{{page}}` → 剩余 `{{}}` 交给 js。
     * 反过来会让 `/search?q={{key}}` 的相对路径判断出错。
     */
    private fun expandUrl(rule: String, key: String?, page: Int, base: String): String {
        var url = engine.absolutize(rule, base)
        url = Placeholders.apply(url, key, page)
        if (url.contains("{{")) {
            url = engine.expandMustache(ctx("", base, key = key, page = page), url)
        }
        return url.trim()
    }

    private fun ctx(
        html: String,
        url: String,
        key: String? = null,
        page: Int = 1,
        book: RuleEngine.BookVars? = null,
        chapter: RuleEngine.ChapterVars? = null,
    ): RuleEngine.Ctx = RuleEngine.Ctx(
        source = html,
        baseUrl = url,
        key = key,
        page = page,
        book = book,
        chapter = chapter,
        title = chapter?.title.orEmpty(),
        vars = sessionVars,
        jsLib = source.jsLib,
        sourceVariable = sourceVariable,
        sourceComment = source.comment,
    )

    private fun sourceHeaderMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["User-Agent"] = com.aiotvlauncher.data.tvbox.Http.UA
        UrlRule.parseHeaders(source.header).forEach { (k, v) -> out[k] = v }
        return out
    }

    /** 给 UI 用：这个源有哪些已知限制。 */
    fun limitations(): List<String> {
        val out = ArrayList<String>()
        if (source.loginUrl.isNotBlank()) out.add("需登录，登录后的内容取不到")
        if (source.content.webJs.isNotBlank()) out.add("正文要 WebView 解密（不支持）")
        if (source.search.url.contains("webView")) out.add("搜索页要浏览器渲染（不支持）")
        if (source.toc.chapterList.isBlank()) out.add("缺目录规则")
        if (source.content.content.isBlank()) out.add("缺正文规则")
        if (source.explore.catalog().isEmpty() && !source.canSearch) out.add("既无搜索也无发现")
        return out
    }

    private companion object {
        const val MAX_TOC_PAGES = 30
        const val MAX_CONTENT_PAGES = 6
    }
}
