package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.reader.builtin.BuiltinReaderSource
import com.aiotvlauncher.data.reader.builtin.BuiltinSites
import com.aiotvlauncher.feature.reader.ReaderPager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 阅读链路自检：不开 UI，把「发现 → 详情 → 目录 → 正文 → 进度」逐段跑一遍。
 *
 * ## 为什么要有它
 * 电视上用遥控器验证一条链路要点很多下，任何一次误点都会让"到底哪一步失败"变得不可判断。
 * 自检把每一步的真实结果打成一行 logcat，出问题时能立刻定位是
 * **站点挂了 / 选择器变了 / 正文被加密 / 分章错了 / 进度没落库**。
 *
 * ## 只在调试包运行
 * 调用点用 `FLAG_DEBUGGABLE` 判断（本项目没开 buildConfig 生成，拿不到 BuildConfig.DEBUG）。
 * 正式包不会因为自检凭空发网络请求。
 */
object ReaderSelfCheck {

    private const val TAG = "ReaderSelfCheck"

    /** TXT 链路自检：编码 → 分章 → 正文 → 进度。 */
    suspend fun runTxt(context: Context, location: String): String = buildString {
        val name = location.substringAfterLast('/')
        appendLine("TXT 自检：$name")
        val source = TxtReaderSource(context, location, "")

        val t0 = System.currentTimeMillis()
        val entries = runCatching { source.entries(ProviderCatalog("all", "全部"), 1, null) }
            .getOrElse {
                appendLine("列表 ✗ ${it.message}")
                return@buildString
            }
        val cost = System.currentTimeMillis() - t0
        val entry = entries.firstOrNull()
        if (entry == null) {
            appendLine("列表 ✗ 空")
            return@buildString
        }
        appendLine(
            "编码 ✓ ${source.effectiveCharset}（${if (source.charsetAuto) "自动识别" else "手动指定"}，" +
                "置信度 ${source.charsetConfidence}）"
        )
        appendLine("解析 ✓ ${entry.title} · ${entry.subtitle} · 耗时 ${cost}ms")

        val book = runCatching { source.detail(entry) }.getOrNull()
        if (book == null) {
            appendLine("详情 ✗ 空")
            return@buildString
        }
        val chapters = runCatching { source.chapters(book) }.getOrElse {
            appendLine("目录 ✗ ${it.message}")
            return@buildString
        }
        appendLine("目录 ✓ ${chapters.size} 章 · 首章「${chapters.first().title}」末章「${chapters.last().title}」")

        // 抽查 3 章：首章、中间、末章。中间章能验证"不是只有开头对"
        val idx = listOf(0, chapters.size / 2, chapters.size - 1).distinct()
        idx.forEach { i ->
            val ch = chapters.getOrNull(i) ?: return@forEach
            val c = runCatching { source.content(ch, book) }.getOrNull()
            if (c == null) {
                appendLine("正文[$i] ✗ 空")
            } else {
                val chars = c.paragraphs.sumOf { it.length }
                appendLine(
                    "正文[$i] ✓ 「${ch.title}」${c.paragraphs.size} 段 / $chars 字 · " +
                        "首段「${c.paragraphs.firstOrNull()?.take(28)}」"
                )
            }
        }

        // 进度：写入 → 读回，验证 Room 落库与续读
        val bookId = "txt:$location#book"
        runCatching {
            LibraryStore.saveReading(
                bookId = bookId,
                kind = MediaKind.NOVEL,
                title = book.title,
                chapterId = chapters[chapters.size / 2].id,
                chapterIndex = chapters.size / 2,
                chapterTitle = chapters[chapters.size / 2].title,
                offset = 0,
                totalChapters = chapters.size,
            )
        }
        val back = runCatching { LibraryStore.reading(bookId) }.getOrNull()
        if (back == null) {
            appendLine("进度 ✗ 没读回来")
        } else {
            appendLine(
                "进度 ✓ 第 ${back.chapterIndex + 1}/${back.totalChapters} 章「${back.chapterTitle}」"
            )
        }
    }

    /** 内置书源链路自检：每个源真打一次网络，失败点写清楚。 */
    suspend fun runBuiltin(): String = withContext(Dispatchers.IO) {
        buildString {
            BuiltinSites.ALL.forEach { site ->
                appendLine("─".repeat(40))
                appendLine("内置源：${site.name}（${site.root}）")
                val src = BuiltinReaderSource(site)

                val cats = runCatching { src.catalogs() }.getOrDefault(emptyList())
                appendLine("分类 ✓ ${cats.size} 个：${cats.take(6).joinToString(",") { it.name }}")
                val first = cats.firstOrNull()
                if (first == null) {
                    appendLine("分类 ✗ 空，跳过")
                    return@buildString
                }

                val t0 = System.currentTimeMillis()
                val list = runCatching { src.entries(first, 1, null) }.getOrElse {
                    appendLine("列表 ✗ ${it.message}")
                    return@forEach
                }
                val cost = System.currentTimeMillis() - t0
                if (list.isEmpty()) {
                    appendLine("列表 ✗ 空（选择器可能已变）")
                    return@forEach
                }
                appendLine("列表 ✓ [${first.name}] ${list.size} 本 · ${cost}ms")
                list.take(3).forEach { appendLine("   · ${it.title}${it.subtitle?.let { s -> " / $s" }.orEmpty()}") }

                // 搜索：能配就测，配不了如实说
                if (site.canSearch) {
                    val s = runCatching { src.entries(first, 1, "斗破苍穹") }.getOrElse {
                        appendLine("搜索 ✗ ${it.message}")
                        emptyList()
                    }
                    appendLine("搜索 ${if (s.isEmpty()) "✗ 无结果" else "✓ ${s.size} 条"}")
                } else {
                    appendLine("搜索 — 该站服务端搜索不可用（已如实标注，不影响阅读）")
                }

                val entry = list.first()
                val book = runCatching { src.detail(entry) }.getOrElse {
                    appendLine("详情 ✗ ${it.message}")
                    return@forEach
                }
                if (book == null) {
                    appendLine("详情 ✗ 空")
                    return@forEach
                }
                appendLine(
                    "详情 ✓ ${book.title} · 作者=${book.author ?: "-"} · 状态=${book.status ?: "-"} · " +
                        "字数=${book.wordCount ?: 0} · 章数=${book.chapterCount ?: 0}"
                )

                val chapters = runCatching { src.chapters(book) }.getOrElse {
                    appendLine("目录 ✗ ${it.message}")
                    return@forEach
                }
                appendLine("目录 ✓ ${chapters.size} 章 · 首「${chapters.first().title}」末「${chapters.last().title}」")
                if (chapters.isEmpty()) return@forEach

                val ch = chapters.first()
                val c = runCatching { src.content(ch, book) }.getOrElse {
                    appendLine("正文 ✗ ${it.message}")
                    null
                }
                if (c == null) {
                    appendLine("正文 ✗ 空")
                } else {
                    val chars = c.paragraphs.sumOf { it.length }
                    appendLine("正文 ✓ ${c.paragraphs.size} 段 / $chars 字")
                    c.paragraphs.take(2).forEach { appendLine("   · ${it.take(50)}") }
                }
            }
        }
    }

    /** 调试包里统一入口：TXT + 内置源一起跑一遍。 */
    suspend fun runAll(context: Context) {
        val txtLocations = ReaderHub.sources
            .filter { it.origin == ReaderHub.Origin.TXT && it.location.isNotBlank() }
            .map { it.location }
        txtLocations.forEach { loc ->
            runCatching { runTxt(context, loc) }
                .onSuccess { it.lineSequence().forEach { line -> Log.i(TAG, line) } }
                .onFailure { Log.w(TAG, "TXT 自检异常：${it.message}") }
        }
        runCatching { runBuiltin() }
            .onSuccess { it.lineSequence().forEach { line -> Log.i(TAG, line) } }
            .onFailure { Log.w(TAG, "内置源自检异常：${it.message}") }
        runCatching { runFeatures(context) }
            .onSuccess { it.lineSequence().forEach { line -> Log.i(TAG, line) } }
            .onFailure { Log.w(TAG, "功能自检异常：${it.message}") }
    }

    /**
     * 这一版新增能力的自检：编码识别 / 手动切换 / 双栏分页 / 书源搜索 / 封面刮削。
     *
     * 全部走真实代码路径（真文件、真网络），不构造假数据 ——
     * 假数据能过、真数据不过的自检没有意义。
     */
    suspend fun runFeatures(context: Context): String = withContext(Dispatchers.IO) {
        buildString {
            appendLine("─".repeat(40))
            appendLine("新功能自检")

            // ── 1. 编码识别 ──
            val txt = ReaderHub.sources.firstOrNull {
                it.origin == ReaderHub.Origin.TXT && it.location.isNotBlank()
            }
            if (txt == null) {
                appendLine("编码 — 没有本地 TXT 源，跳过")
            } else {
                val bytes = runCatching {
                    val uri = android.net.Uri.parse(txt.location)
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
                if (bytes == null) {
                    appendLine("编码 ✗ 读不到文件：${txt.location}")
                } else {
                    val auto = TextCodec.decode(bytes, null)
                    appendLine(
                        "编码 ✓ 自动识别 ${auto.charset}（置信度 ${auto.confidence}）· ${bytes.size} 字节"
                    )
                    // 用错编码解的样本，能直观看出"为什么必须识别"
                    val wrong = runCatching {
                        TextCodec.decode(bytes, if (auto.charset == "UTF-8") "GBK" else "UTF-8")
                    }.getOrNull()
                    val badChars = wrong?.text?.take(4000)?.count { it == '\uFFFD' } ?: 0
                    appendLine("编码 · 用错编码时替换字符数=$badChars（越大说明越不能凑合）")
                    // 手动指定：应当与自动结果完全一致（同一份字节、同一个编码）
                    val manual = TextCodec.decode(bytes, auto.charset)
                    val same = manual.text.take(2000) == auto.text.take(2000)
                    appendLine("编码 · 手动指定 ${auto.charset} 与自动结果一致=$same")
                }
            }

            // ── 2. 双栏分页 ──
            // 用本地 TXT 的那本书做样本（不能用 ReaderHub.source()：那是"当前选中源"，
            // 用户可能停在某个内置书源上，拿不到本地正文）
            val txtEntry = ReaderHub.sources.firstOrNull {
                it.origin == ReaderHub.Origin.TXT && it.location.isNotBlank()
            }
            val src = txtEntry?.let { ReaderHub.source(it.key) }
            var sampleParas: List<String> = emptyList()
            if (src is TxtReaderSource) {
                val book = src.detail(
                    com.aiotvlauncher.data.providers.ProviderEntry(id = "book", title = "t")
                )
                val chs = book?.let { src.chapters(it) }.orEmpty()
                val first = chs.firstOrNull()
                if (first != null && book != null) {
                    sampleParas = src.content(first, book)?.paragraphs.orEmpty()
                }
            }
            if (sampleParas.isEmpty()) {
                appendLine("分栏 — 没有可用正文，跳过")
            } else {
                // 1920×1080 下取到的典型值：栏宽约 810dp、字号 19sp、行距 32sp
                val pages = ReaderPager.paginate(
                    texts = sampleParas,
                    charsPerLine = 42,
                    linesPerColumn = 26,
                    columns = 2,
                )
                val maxCol = pages.maxOfOrNull { p ->
                    p.columns.maxOfOrNull { it.segments.size } ?: 0
                } ?: 0
                // 切段后"段落数"不再等于原文段数，改校验字符总数没有丢
                val charsOut = pages.sumOf { p ->
                    p.columns.sumOf { c -> c.segments.sumOf { it.to - it.from } }
                }
                val charsIn = sampleParas.sumOf { it.trim().length }
                appendLine(
                    "分栏 ✓ ${sampleParas.size} 段/${charsIn} 字 → ${pages.size} 页（每页 2 栏，" +
                        "单栏最多 $maxCol 段，切出的字数 $charsOut，无丢字=${charsOut == charsIn}）"
                )
            }

            // ── 3. 书源搜索 ──
            val searchable = ReaderHub.sources.filter { it.ready }
                .mapNotNull { e -> ReaderHub.source(e.key)?.let { e.name to it.canSearch } }
            appendLine(
                "搜索 · 可搜索源：" + searchable.filter { it.second }.joinToString(",") { it.first }
                    .ifBlank { "无" } + "（共 ${searchable.size} 个源）"
            )
            val outcome = ReaderSearch.search("诡秘之主")
            appendLine(
                "搜索 " + if (outcome.hits.isEmpty()) {
                    "✗ 无结果 · 参与 ${outcome.searchedSources} 源 · ${outcome.message ?: "无匹配"}"
                } else {
                    "✓ ${outcome.hits.size} 条 · 参与 ${outcome.searchedSources} 源 · " +
                        "失败 ${outcome.failedSources} 源"
                }
            )
            outcome.hits.take(3).forEach {
                appendLine("   · [${it.sourceName}] ${it.entry.title}${it.entry.author?.let { a -> " / $a" }.orEmpty()}")
            }

            // ── 4. 封面刮削 ──
            val localBook = ReaderHub.shelf.firstOrNull { it.sourceKey.startsWith("txt:") }
            if (localBook == null) {
                appendLine("封面 — 书架上没有本地书，跳过")
            } else {
                val before = localBook.poster
                val scraped = BookCoverScraper.scrape(context, localBook.title, localBook.author)
                scraped.onSuccess { s ->
                    appendLine(
                        "封面 ✓ 「${localBook.title}」→ ${s.matchedTitle}（${s.score} 分）· " +
                            "本地文件 ${java.io.File(s.poster.removePrefix("file://")).length()} 字节"
                    )
                    appendLine("封面 · 刮削前 poster=${before ?: "无"}")
                }.onFailure {
                    appendLine("封面 ✗ 「${localBook.title}」：${it.message}")
                }
            }
        }
    }

    /**
     * 调试专用：扫描本地 txt → 导入 → 自检。
     *
     * 为什么自检里要替用户点这一步：电视上没有遥控器就没法操作，
     * 而"本地导入能不能用"恰恰是要验证的东西。这里走的是**和 UI 完全相同的**
     * [LocalBooks.scanWithState] → [LocalBooks.importInto] → [ReaderHub.importTxtBook]，
     * 不是绕过去的旁路，所以验证结论对 UI 同样成立。
     */
    suspend fun runLocalImport(context: Context, keyword: String? = null): String = buildString {
        appendLine("本地 txt 导入自检")
        val scan = withContext(Dispatchers.IO) { LocalBooks.scanWithState(context) }
        appendLine("扫描 ✓ ${scan.files.size} 个 txt（共享目录权限=${if (scan.needsPermission) "未授予" else "已授予"}）")
        if (scan.files.isEmpty()) {
            appendLine("扫描 ✗ 没找到 txt")
            return@buildString
        }
        scan.files.take(8).forEach { appendLine("   · ${it.name}（${it.sizeText}）${it.hint}") }

        // 优先挑名字里带 keyword 的（用于稳定验证那一本大文件）
        val target = (keyword?.let { k -> scan.files.firstOrNull { it.name.contains(k) } })
            ?: scan.files.maxByOrNull { it.sizeBytes }
            ?: return@buildString
        appendLine("选中：${target.name}（${target.sizeText}）")

        val copy = withContext(Dispatchers.IO) {
            LocalBooks.importInto(context, target.name, target.location)
        }
        copy.onFailure {
            appendLine("导入 ✗ ${it.message}")
            return@buildString
        }
        val loc = copy.getOrThrow()
        appendLine("复制 ✓ ${loc.substringAfterLast('/')}")

        val t0 = System.currentTimeMillis()
        val bookId = ReaderHub.importTxtBook(context, target.name, loc)
        appendLine("入库 ✓ 书架 id=$bookId · 耗时 ${System.currentTimeMillis() - t0}ms")
        appendLine("源数：${ReaderHub.sources.size}（TXT ${ReaderHub.sources.count { it.origin == ReaderHub.Origin.TXT }}）")

        // 复用 runTxt 的解析链路
        append(runTxt(context, loc))
    }
}
