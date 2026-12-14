package com.aiotvlauncher.data.reader

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import android.net.Uri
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * TXT 书源：本地导入的 txt，或一个 http(s) 直链 txt。
 *
 * ## 为什么 P2 先做这个
 * 阅读骨架要验证的是「书架 → 目录 → 正文排版 → 进度续读」这条链路。
 * TXT 是最干净的一条：不需要解析第三方网页、不依赖任何站点存活，
 * 自带一份文件就能把链路跑通。把 UI 和进度做扎实，P3 接 Legado 时只换数据源。
 *
 * ## 自动分章
 * 中文 txt 的章节标题格式很杂，这里用一组正则按优先级匹配：
 * `第一章 xxx` / `第1章` / `Chapter 1` / `卷一 xxx`。
 * 一个都匹配不上时按固定字数切（每 3000 字一章），保证任何文件都能读。
 */
class TxtReaderSource(
    private val context: Context,
    /** 只有一本书：用户在设置里填了一个地址，或导入了一个文件。 */
    private val location: String,
    private val bookTitle: String,
    /**
     * 用户手动指定的编码；null = 自动识别。
     *
     * 自动识别对 99% 的中文 txt 够用，但存在真实的例外：
     * 某些 BBS 导出的 BIG5 文本、某些作者用 UTF-16 存的稿子，
     * 统计模型会猜错。这时用户能指定一次，选择记在 [ReaderSettings] 里。
     */
    private val charsetOverride: String? = null,
) : BaseReaderSource() {

    override val key: String get() = "txt:$location"
    override val label: String get() = "TXT 文件"
    override val kind: MediaKind get() = MediaKind.NOVEL

    /** 本地 TXT 只有一个"书名包含"式的过滤，不是真正的全文检索。 */
    override val canSearch: Boolean get() = false

    /** 实际生效的编码（自动识别过的话是识别结果）。 */
    @Volatile
    var effectiveCharset: String? = null
        private set

    /** 自动识别的置信度，0-100；手动指定时为 100。 */
    @Volatile
    var charsetConfidence: Int = 0
        private set

    /** 是不是自动识别的（UI 上显示「自动 · GBK」还是「GBK」）。 */
    @Volatile
    var charsetAuto: Boolean = true
        private set

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 解析结果缓存：一本书只分章一次。 */
    @Volatile private var parsed: Parsed? = null

    private class Parsed(
        val title: String,
        val chapters: List<Pair<String, String>>, // title to body
    )

    override suspend fun test(): Result<String> = runCatching {
        val p = ensureParsed()
        "读取成功 · ${p.chapters.size} 章"
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        if (page > 1) return emptyList()
        val p = ensureParsed()
        // 搜索：只有书名命中才返回（TXT 源没有全文检索，全文搜太慢）
        if (!query.isNullOrBlank() && !p.title.contains(query, ignoreCase = true)) return emptyList()
        return listOf(
            ProviderEntry(
                id = "book",
                title = p.title,
                subtitle = "${p.chapters.size} 章",
                kind = MediaKind.NOVEL,
                chapterCount = p.chapters.size,
                extra = location,
            )
        )
    }

    override suspend fun detail(entry: ProviderEntry): ReaderBook? {
        val p = ensureParsed()
        return ReaderBook(
            id = entry.id.ifBlank { "book" },
            title = p.title,
            kind = MediaKind.NOVEL,
            chapterCount = p.chapters.size,
            sourceKey = key,
            desc = "本地导入的 TXT · ${p.chapters.size} 章",
        )
    }

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> = withContext(Dispatchers.IO) {
        val p = ensureParsed()
        p.chapters.mapIndexed { i, (t, body) ->
            ReaderChapter(
                id = i.toString(),
                title = t,
                index = i,
                sizeHint = body.length,
            )
        }
    }

    override suspend fun content(
        chapter: ReaderChapter,
        book: ReaderBook,
    ): ReaderContent? = withContext(Dispatchers.IO) {
        val p = ensureParsed()
        val idx = chapter.index.coerceIn(0, (p.chapters.size - 1).coerceAtLeast(0))
        val (title, body) = p.chapters.getOrNull(idx) ?: return@withContext null
        ReaderContent(
            chapterId = chapter.id,
            title = title,
            paragraphs = splitParagraphs(body),
            nextChapterId = (idx + 1).takeIf { it < p.chapters.size }?.toString(),
            prevChapterId = (idx - 1).takeIf { it >= 0 }?.toString(),
        )
    }

    // ───────────────────── 读取与分章 ─────────────────────

    private suspend fun ensureParsed(): Parsed = withContext(Dispatchers.IO) {
        parsed?.let { return@withContext it }
        val bytes = readBytes()
        val decoded = TextCodec.decode(bytes, charsetOverride)
        effectiveCharset = decoded.charset
        charsetConfidence = decoded.confidence
        charsetAuto = decoded.auto
        Log.i(
            "TxtReaderSource",
            "解码 ${location.substringAfterLast('/')}：${decoded.charset}" +
                (if (decoded.auto) "（自动，置信度 ${decoded.confidence}）" else "（手动指定）") +
                "，${bytes.size} 字节",
        )
        val title = bookTitle.ifBlank { guessTitle(decoded.text) }
        val chapters = splitChapters(decoded.text)
        Parsed(title, chapters).also { parsed = it }
    }

    private fun readBytes(): ByteArray {
        // 1) http(s)：直接下载
        if (location.startsWith("http", true)) {
            val req = Request.Builder().url(location).header("User-Agent", UA).build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw ReaderException("下载失败（HTTP ${r.code}）", retryable = r.code >= 500)
                return r.body?.bytes() ?: throw ReaderException("下载失败：响应为空", retryable = true)
            }
        }
        // 2) content:// / file://：用户从系统文件选择器导入
        val uri = Uri.parse(if (location.contains("://")) location else "file://$location")
        return context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw ReaderException("打不开这个文件：$location", configError = true)
    }

    /**
     * 编码识别已移到 [TextCodec]（BOM → ICU → 严格 UTF-8 → GB18030/BIG5 打分）。
     *
     * 这里保留旧的私有实现会变成"两套规则各判一次"，出问题时无法确定是哪套生效。
     */
    private fun guessTitle(text: String): String {
        // 取第一行非空、长度合理的内容当书名
        text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && it.length <= 30 && !CHAPTER_RE.any { re -> re.containsMatchIn(it) } }
            ?.let { return it }
        return "未命名"
    }

    private fun splitChapters(text: String): List<Pair<String, String>> {
        // 统一换行，去掉 BOM
        val t = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        val lines = t.split('\n')

        // 先标记出所有章节标题所在行
        val marks = ArrayList<Pair<Int, String>>() // lineIndex to title
        lines.forEachIndexed { i, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.length > 40) return@forEachIndexed
            // `第一卷 xxx` / `第七卷 倒吊人` 是**卷标**，不是章节。
            // 早期把它当章节会切出一个空章（卷标下一行就是下一章标题），
            // 在阅读页表现为"点进去一片空白"。
            if (VOLUME_RE.any { it.containsMatchIn(line) }) return@forEachIndexed
            if (CHAPTER_RE.any { it.containsMatchIn(line) }) marks.add(i to line)
        }

        if (marks.size >= 3) {
            val out = ArrayList<Pair<String, String>>(marks.size)
            marks.forEachIndexed { k, (start, title) ->
                val end = if (k + 1 < marks.size) marks[k + 1].first else lines.size
                val body = lines.subList((start + 1).coerceAtMost(end), end).joinToString("\n").trim()
                // 空正文的"章节"多半是误判的卷标/分隔行：丢掉，不要给用户一个点进去空白的条目。
                // 但全书只有极少数这种条目标记时保留，避免把真·空章也删光了。
                if (body.isEmpty() && marks.size > 8) return@forEachIndexed
                out.add(title to body)
            }
            if (out.size >= 3) return out
        }

        // 认不出章节：按字数硬切，保证能读
        val chunkSize = 3000
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        while (i < t.length) {
            val end = (i + chunkSize).coerceAtMost(t.length)
            out.add("第 ${out.size + 1} 节" to t.substring(i, end))
            i = end
        }
        return out.ifEmpty { listOf("全文" to t) }
    }

    private fun splitParagraphs(body: String): List<String> =
        body.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 Chrome/120.0 Safari/537.36"

        /**
         * 章节标题正则，按严格度排序。
         * 只匹配"整行就是标题"的行，避免正文里提到"第三章"被误判。
         */
        val CHAPTER_RE = listOf(
            Regex("^第\\s*[0-9零一二三四五六七八九十百千万]+\\s*[章节回集篇]\\s*.{0,30}$"),
            Regex("^[0-9]{1,4}[、.．]\\s*.{1,30}$"),
            Regex("^Chapter\\s+[0-9]+.{0,30}$", RegexOption.IGNORE_CASE),
            Regex("^卷[0-9零一二三四五六七八九十]+\\s*.{0,30}$"),
        )

        /**
         * 卷标正则：`第一部 小丑`、`第七卷 倒吊人`、`第一卷`、`第二部总结`。
         *
         * 这些行**不能**当章节：
         * 真实文件里 `第七卷 倒吊人` 后面紧跟 `第一章 欢迎`，
         * 若把卷标当章节，就会切出一个正文字数为 0 的章节，
         * 表现为阅读页点进去一片空白（诡秘之主实测踩到）。
         *
         * 注意 `[章节]` 里的 `节` 已在章节正则保留，这里只拦「部」和单独的「卷 N」。
         */
        val VOLUME_RE = listOf(
            // 第 N 部 [名称] / 第 N 部总结
            Regex("^第\\s*[0-9零一二三四五六七八九十百千万]+\\s*部\\s*.{0,30}$"),
            // 第 N 卷 名称（注意与 `卷N 名称` 区分：两者都是卷标）
            Regex("^第\\s*[0-9零一二三四五六七八九十百千万]+\\s*卷\\s*.{0,30}$"),
            // 卷N 名称 / 卷N
            Regex("^卷\\s*[0-9零一二三四五六七八九十百千万]+\\s*.{0,30}$"),
        )
    }
}
