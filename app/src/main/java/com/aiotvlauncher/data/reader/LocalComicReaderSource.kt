package com.aiotvlauncher.data.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ComicPages
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * 本地漫画源（支持扫码传入的 `.cbz` / `.zip` 漫画压缩包、`.pdf` 漫画以及图片目录），
 * 同时提供纯 Kotlin `.epub` → `.txt` 提取工具供本地小说书架复用。
 *
 * 目录约定：`filesDir/comics/<bookDir>/`
 * - 子目录含图片 → 每个子目录对应一话（自然数字排序）
 * - 根目录平铺图片 → 单话「全本」
 * - 含 `book.pdf` → 使用 Android 内置 `PdfRenderer` 按需懒渲染为 PNG 供 [ComicReaderView] 显示
 */
class LocalComicReaderSource(
    private val context: Context,
    private val dirPath: String,
    private val bookTitle: String,
) : BaseReaderSource() {

    override val key: String get() = "comic:$dirPath"
    override val label: String get() = "本地漫画"
    override val kind: MediaKind get() = MediaKind.COMIC
    override val canSearch: Boolean get() = false

    private data class ChapterSpec(
        val id: String,
        val title: String,
        val images: List<File> = emptyList(),
        val pdfFile: File? = null,
        val pdfStartPage: Int = 0,
        val pdfEndPageExclusive: Int = 0,
    )

    @Volatile
    private var cachedChapters: List<ChapterSpec>? = null

    private fun rootDir(): File = File(dirPath)

    private fun loadSpecs(): List<ChapterSpec> {
        cachedChapters?.let { return it }
        val root = rootDir()
        if (!root.exists() || !root.isDirectory) return emptyList()

        // 1) PDF 模式
        val pdf = File(root, "book.pdf").takeIf { it.isFile }
            ?: root.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".pdf", true) }
        if (pdf != null) {
            val total = pdfPageCount(pdf)
            val specs = if (total <= 0) {
                emptyList()
            } else if (total <= PDF_CHAPTER_SPLIT_THRESHOLD) {
                listOf(ChapterSpec("pdf:0:$total", "全本（共 $total 页）", pdfFile = pdf, pdfStartPage = 0, pdfEndPageExclusive = total))
            } else {
                val list = ArrayList<ChapterSpec>()
                var start = 0
                var part = 1
                while (start < total) {
                    val end = (start + PDF_PAGES_PER_CHAPTER).coerceAtMost(total)
                    list += ChapterSpec(
                        id = "pdf:$start:$end",
                        title = "第${part}部分（${start + 1}-${end}页）",
                        pdfFile = pdf,
                        pdfStartPage = start,
                        pdfEndPageExclusive = end,
                    )
                    start = end
                    part++
                }
                list
            }
            cachedChapters = specs
            return specs
        }

        // 2) 多话子目录模式（跳过内部 pages/ 缓存目录）
        val subDirs = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "pages" }
            ?.sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .orEmpty()

        val chapterSpecs = ArrayList<ChapterSpec>()
        for (sub in subDirs) {
            val imgs = collectImagesRecursive(sub)
            if (imgs.isNotEmpty()) {
                chapterSpecs += ChapterSpec(
                    id = "dir:${sub.name}",
                    title = sub.name,
                    images = imgs,
                )
            }
        }
        // 根目录直属图片（排除自动生成的 cover.jpg 仅当已有子目录时）
        val rootImgs = root.listFiles()
            ?.filter { it.isFile && isImageFile(it.name) && (chapterSpecs.isEmpty() || it.name != "cover.jpg") }
            ?.sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .orEmpty()
        if (rootImgs.isNotEmpty()) {
            chapterSpecs.add(
                0,
                ChapterSpec(
                    id = "dir:root",
                    title = if (chapterSpecs.isEmpty()) "全本（${rootImgs.size} 页）" else "序章 / 封面",
                    images = rootImgs,
                ),
            )
        }
        cachedChapters = chapterSpecs
        return chapterSpecs
    }

    override suspend fun test(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val specs = loadSpecs()
            if (specs.isEmpty()) error("本地漫画目录为空")
            "本地漫画 · ${specs.size} 话"
        }
    }

    override suspend fun entries(catalog: ProviderCatalog, page: Int, query: String?): List<ProviderEntry> {
        if (page > 1) return emptyList()
        val specs = withContext(Dispatchers.IO) { loadSpecs() }
        if (!query.isNullOrBlank() && !bookTitle.contains(query, ignoreCase = true)) return emptyList()
        return listOf(
            ProviderEntry(
                id = "book",
                title = bookTitle,
                subtitle = "${specs.size} 话",
                kind = MediaKind.COMIC,
                chapterCount = specs.size,
                extra = dirPath,
            ),
        )
    }

    override suspend fun detail(entry: ProviderEntry): ReaderBook = withContext(Dispatchers.IO) {
        val specs = loadSpecs()
        val cover = firstCoverFile(rootDir())?.let { "file://${it.absolutePath}" }
        ReaderBook(
            id = "book",
            title = bookTitle,
            poster = cover,
            kind = MediaKind.COMIC,
            chapterCount = specs.size,
            sourceKey = key,
            desc = "本地导入漫画 · 共 ${specs.size} 话",
        )
    }

    override suspend fun chapters(book: ReaderBook): List<ReaderChapter> = withContext(Dispatchers.IO) {
        loadSpecs().mapIndexed { idx, spec ->
            ReaderChapter(
                id = spec.id,
                title = spec.title,
                index = idx,
            )
        }
    }

    override suspend fun images(chapter: ReaderChapter, book: ReaderBook): ComicPages? = withContext(Dispatchers.IO) {
        val specs = loadSpecs()
        val spec = specs.firstOrNull { it.id == chapter.id }
            ?: specs.getOrNull(chapter.index)
            ?: return@withContext null
        val urls = if (spec.pdfFile != null) {
            renderPdfRange(rootDir(), spec.pdfFile, spec.pdfStartPage, spec.pdfEndPageExclusive)
                .map { "file://${it.absolutePath}" }
        } else {
            spec.images.map { "file://${it.absolutePath}" }
        }
        if (urls.isEmpty()) return@withContext null
        ComicPages(
            chapterId = chapter.id,
            title = spec.title,
            images = urls,
        )
    }

    data class ImportComicResult(
        val title: String,
        val dirPath: String,
        val coverPath: String?,
        val chapterCount: Int,
        val pageCount: Int,
    )

    enum class ZipContentKind { COMIC, NOVEL, UNKNOWN }

    companion object {
        private const val TAG = "LocalComic"
        private const val COMICS_DIR = "comics"
        private const val PDF_CHAPTER_SPLIT_THRESHOLD = 40
        private const val PDF_PAGES_PER_CHAPTER = 30
        private const val PDF_MAX_WIDTH = 1440

        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

        fun comicsRoot(ctx: Context): File =
            File(ctx.filesDir, COMICS_DIR).apply { if (!exists()) mkdirs() }

        fun isImageFile(name: String): Boolean {
            val base = name.substringAfterLast('/').substringAfterLast('\\')
            if (base.startsWith(".") || base.startsWith("__")) return false
            val ext = base.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXTS
        }

        /** 快速判断一个 `.zip` 是漫画图片包还是小说文本包。 */
        fun inspectZipKind(zipFile: File): ZipContentKind = runCatching {
            var imgCount = 0
            var txtCount = 0
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val n = e.name.replace('\\', '/')
                    if (n.contains("__MACOSX/") || n.substringAfterLast('/').startsWith("._")) continue
                    when {
                        isImageFile(n) -> imgCount++
                        n.endsWith(".txt", true) -> txtCount++
                    }
                    if (imgCount >= 2) return@runCatching ZipContentKind.COMIC
                }
            }
            when {
                imgCount > 0 -> ZipContentKind.COMIC
                txtCount > 0 -> ZipContentKind.NOVEL
                else -> ZipContentKind.UNKNOWN
            }
        }.getOrDefault(ZipContentKind.UNKNOWN)

        /** 解压 `.cbz` / `.zip` 漫画包到私有目录（带 Zip-Slip 防护），返回目录与封面。 */
        fun extractComicArchive(ctx: Context, displayName: String, archiveFile: File): Result<ImportComicResult> =
            runCatching {
                val safeTitle = sanitize(displayName).ifBlank { "comic_${System.currentTimeMillis()}" }
                val destRoot = File(comicsRoot(ctx), safeTitle)
                if (destRoot.exists()) destRoot.deleteRecursively()
                destRoot.mkdirs()
                val canonicalRoot = destRoot.canonicalPath + File.separator

                var pageCount = 0
                val rawEntries = mutableListOf<Pair<String, String>>() // entryName -> normalizedRelPath

                ZipFile(archiveFile).use { zf ->
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (e.isDirectory) continue
                        val norm = e.name.replace('\\', '/').trimStart('/')
                        if (norm.contains("__MACOSX/") || norm.substringAfterLast('/').startsWith("._")) continue
                        if (!isImageFile(norm)) continue
                        rawEntries += e.name to norm
                    }
                    if (rawEntries.isEmpty()) error("压缩包内未找到漫画图片")

                    // 若所有图片都包在同一个顶层文件夹里，剥掉这一层，让里面的子目录直接成为各话
                    val topSegments = rawEntries.map { it.second.substringBefore('/') }.distinct()
                    val stripTop = topSegments.size == 1 && rawEntries.all { it.second.contains('/') }
                    val prefixToStrip = if (stripTop) "${topSegments.first()}/" else ""

                    for ((entryName, norm) in rawEntries) {
                        val rel = if (prefixToStrip.isNotEmpty()) norm.removePrefix(prefixToStrip) else norm
                        val parts = rel.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
                        if (parts.isEmpty()) continue
                        val safeRel = when {
                            parts.size == 1 -> sanitizeFileName(parts[0])
                            else -> sanitize(parts.first()) + File.separator + sanitizeFileName(parts.drop(1).joinToString("_"))
                        }
                        val outFile = File(destRoot, safeRel)
                        if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
                            Log.w(TAG, "跳过非法压缩路径：$entryName")
                            continue
                        }
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(zf.getEntry(entryName)).use { input ->
                            FileOutputStream(outFile).use { output ->
                                input.copyTo(output, bufferSize = 32 * 1024)
                            }
                        }
                        pageCount++
                    }
                }
                if (pageCount == 0) error("未提取到有效漫画图片")
                val source = LocalComicReaderSource(ctx, destRoot.absolutePath, displayName)
                val chapters = source.loadSpecs().size.coerceAtLeast(1)
                val cover = firstCoverFile(destRoot)?.absolutePath
                ImportComicResult(
                    title = displayName,
                    dirPath = destRoot.absolutePath,
                    coverPath = cover,
                    chapterCount = chapters,
                    pageCount = pageCount,
                )
            }

        /** 导入单张/多张图片或 `.pdf` 为本地漫画。 */
        fun importPdfComic(ctx: Context, displayName: String, pdfFile: File): Result<ImportComicResult> =
            runCatching {
                val safeTitle = sanitize(displayName).ifBlank { "pdf_${System.currentTimeMillis()}" }
                val destRoot = File(comicsRoot(ctx), safeTitle)
                if (destRoot.exists()) destRoot.deleteRecursively()
                destRoot.mkdirs()
                val dstPdf = File(destRoot, "book.pdf")
                pdfFile.copyTo(dstPdf, overwrite = true)

                val total = pdfPageCount(dstPdf)
                if (total <= 0) error("PDF 文件无法解析或页数为 0")
                val coverFile = renderSinglePdfPage(dstPdf, 0, File(destRoot, "cover.jpg"), maxWidth = 720)
                val chapters = if (total <= PDF_CHAPTER_SPLIT_THRESHOLD) 1 else (total + PDF_PAGES_PER_CHAPTER - 1) / PDF_PAGES_PER_CHAPTER
                ImportComicResult(
                    title = displayName,
                    dirPath = destRoot.absolutePath,
                    coverPath = coverFile?.absolutePath,
                    chapterCount = chapters,
                    pageCount = total,
                )
            }

        /** 从含 `.txt` 的 `.zip` 中提取首本/合并 `.txt` 到书库目录。 */
        fun extractTxtFromZip(ctx: Context, displayName: String, zipFile: File): Result<File> =
            runCatching {
                val booksDir = File(ctx.filesDir, "books").apply { mkdirs() }
                val safe = sanitize(displayName).ifBlank { "book_${System.currentTimeMillis()}" }
                val target = File(booksDir, "$safe.txt")
                ZipFile(zipFile).use { zf ->
                    val txtEntries = zf.entries().asSequence()
                        .filter { !it.isDirectory && it.name.endsWith(".txt", true) && !it.name.contains("__MACOSX/") }
                        .sortedWith { a, b -> naturalCompare(a.name, b.name) }
                        .toList()
                    if (txtEntries.isEmpty()) error("压缩包内未找到 TXT 文件")
                    FileOutputStream(target).use { out ->
                        for (e in txtEntries) {
                            zf.getInputStream(e).use { it.copyTo(out, bufferSize = 64 * 1024) }
                            out.write("\n\n".toByteArray())
                        }
                    }
                }
                target
            }

        /**
         * 纯 Kotlin `.epub` 解析：读取 `META-INF/container.xml` → OPF spine → Jsoup 提取各章正文，
         * 写入 UTF-8 `.txt` 至 `filesDir/books/`，无缝复用阅读页排版与分章进度。
         */
        fun extractEpubToTxt(ctx: Context, displayName: String, epubFile: File): Result<Pair<String, File>> =
            runCatching {
                val booksDir = File(ctx.filesDir, "books").apply { mkdirs() }
                var resolvedTitle = displayName
                val chaptersOut = StringBuilder()

                ZipFile(epubFile).use { zf ->
                    val containerEntry = zf.getEntry("META-INF/container.xml")
                    val opfPath = if (containerEntry != null) {
                        val xml = zf.getInputStream(containerEntry).bufferedReader().use { it.readText() }
                        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
                        doc.selectFirst("rootfile")?.attr("full-path")?.trim()
                    } else {
                        null
                    } ?: zf.entries().asSequence().firstOrNull { it.name.endsWith(".opf", true) }?.name

                    val orderedHtmlPaths = mutableListOf<String>()
                    if (!opfPath.isNullOrBlank()) {
                        val opfEntry = zf.getEntry(opfPath)
                        if (opfEntry != null) {
                            val opfDir = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                            val opfXml = zf.getInputStream(opfEntry).bufferedReader().use { it.readText() }
                            val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())
                            val metaTitle = opfDoc.selectFirst("dc|title, title")?.text()?.trim().orEmpty()
                            if (metaTitle.isNotBlank()) resolvedTitle = metaTitle

                            val manifest = HashMap<String, String>()
                            opfDoc.select("manifest > item").forEach { item ->
                                val id = item.attr("id")
                                val href = item.attr("href")
                                if (id.isNotBlank() && href.isNotBlank()) {
                                    manifest[id] = resolveRelativePath(opfDir, href)
                                }
                            }
                            opfDoc.select("spine > itemref").forEach { ref ->
                                val idref = ref.attr("idref")
                                manifest[idref]?.let { orderedHtmlPaths += it }
                            }
                        }
                    }

                    if (orderedHtmlPaths.isEmpty()) {
                        zf.entries().asSequence()
                            .filter {
                                !it.isDirectory &&
                                    (it.name.endsWith(".xhtml", true) || it.name.endsWith(".html", true) || it.name.endsWith(".htm", true))
                            }
                            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
                            .forEach { orderedHtmlPaths += it.name }
                    }

                    var chapterIdx = 0
                    for (path in orderedHtmlPaths) {
                        val entry = zf.getEntry(path)
                            ?: zf.getEntry(path.removePrefix("/"))
                            ?: continue
                        val html = zf.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val doc = Jsoup.parse(html)
                        doc.select("script, style").remove()
                        val heading = doc.selectFirst("h1, h2, h3")?.text()?.trim()
                            ?.takeIf { it.isNotBlank() && it.length <= 40 }
                            ?: doc.title().trim().takeIf { it.isNotBlank() && it.length <= 40 }
                        val paragraphs = doc.select("p, div")
                            .map { it.text().trim() }
                            .filter { it.isNotBlank() }
                            .distinct()
                            .ifEmpty {
                                doc.body()?.text()?.trim()?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
                            }
                        if (paragraphs.isEmpty()) continue
                        chapterIdx++
                        val chapTitle = heading ?: "第${chapterIdx}章"
                        val hasChapMarker = chapTitle.startsWith("第") || chapTitle.startsWith("Chapter", ignoreCase = true)
                        chaptersOut.append(if (hasChapMarker) chapTitle else "第${chapterIdx}章 $chapTitle").append("\n\n")
                        for (p in paragraphs) {
                            chaptersOut.append(p).append("\n")
                        }
                        chaptersOut.append("\n")
                    }
                }

                if (chaptersOut.isBlank()) error("EPUB 文件未解析出正文内容")
                val safe = sanitize(resolvedTitle).ifBlank { "epub_${System.currentTimeMillis()}" }
                val target = File(booksDir, "$safe.txt")
                target.writeText(chaptersOut.toString(), Charsets.UTF_8)
                resolvedTitle to target
            }

        private fun resolveRelativePath(baseDir: String, href: String): String {
            val cleanHref = href.substringBefore('#').substringBefore('?')
            val combined = if (cleanHref.startsWith("/")) cleanHref.removePrefix("/") else "$baseDir$cleanHref"
            val stack = ArrayDeque<String>()
            for (seg in combined.split('/')) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(seg)
                }
            }
            return stack.joinToString("/")
        }

        private fun collectImagesRecursive(dir: File): List<File> =
            dir.walkTopDown()
                .filter { it.isFile && isImageFile(it.name) }
                .sortedWith { a, b -> naturalCompare(a.relativeTo(dir).path, b.relativeTo(dir).path) }
                .toList()

        private fun firstCoverFile(root: File): File? {
            File(root, "cover.jpg").takeIf { it.isFile }?.let { return it }
            return collectImagesRecursive(root).firstOrNull()
        }

        private fun pdfPageCount(pdfFile: File): Int = runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        }.getOrDefault(0)

        private fun renderSinglePdfPage(pdfFile: File, pageIndex: Int, outFile: File, maxWidth: Int = PDF_MAX_WIDTH): File? =
            runCatching {
                if (outFile.isFile && outFile.length() > 0L) return@runCatching outFile
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                        renderer.openPage(pageIndex).use { page ->
                            val scale = (maxWidth.toFloat() / page.width.coerceAtLeast(1)).coerceIn(1f, 2.5f)
                            val w = (page.width * scale).toInt().coerceAtLeast(1)
                            val h = (page.height * scale).toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                Canvas(bmp).drawColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                                }
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }
                outFile
            }.getOrNull()

        private fun renderPdfRange(root: File, pdfFile: File, start: Int, endExclusive: Int): List<File> {
            val pagesDir = File(root, "pages").apply { mkdirs() }
            val out = ArrayList<File>()
            runCatching {
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        val actualEnd = endExclusive.coerceAtMost(renderer.pageCount)
                        for (idx in start until actualEnd) {
                            val file = File(pagesDir, "page_%04d.jpg".format(idx + 1))
                            if (!file.isFile || file.length() == 0L) {
                                renderer.openPage(idx).use { page ->
                                    val scale = (PDF_MAX_WIDTH.toFloat() / page.width.coerceAtLeast(1)).coerceIn(1f, 2.2f)
                                    val w = (page.width * scale).toInt().coerceAtLeast(1)
                                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    try {
                                        Canvas(bmp).drawColor(Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        FileOutputStream(file).use { fos ->
                                            bmp.compress(Bitmap.CompressFormat.JPEG, 86, fos)
                                        }
                                    } finally {
                                        bmp.recycle()
                                    }
                                }
                            }
                            if (file.isFile) out += file
                        }
                    }
                }
            }
            return out
        }

        /** 自然数字排序：保证 `2.jpg` 排在 `10.jpg` 前面、`第2话` 排在 `第10话` 前面。 */
        fun naturalCompare(a: String, b: String): Int {
            var ia = 0
            var ib = 0
            val la = a.length
            val lb = b.length
            while (ia < la && ib < lb) {
                val ca = a[ia]
                val cb = b[ib]
                if (ca.isDigit() && cb.isDigit()) {
                    var na = 0L
                    while (ia < la && a[ia].isDigit()) {
                        na = na * 10 + (a[ia] - '0')
                        ia++
                    }
                    var nb = 0L
                    while (ib < lb && b[ib].isDigit()) {
                        nb = nb * 10 + (b[ib] - '0')
                        ib++
                    }
                    if (na != nb) return na.compareTo(nb)
                } else {
                    val d = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                    if (d != 0) return d
                    ia++
                    ib++
                }
            }
            return la.compareTo(lb)
        }

        private fun sanitize(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').take(60)

        private fun sanitizeFileName(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) {
                sanitize(name.substring(0, dot)) + "." + name.substring(dot + 1).lowercase().take(8)
            } else {
                sanitize(name)
            }
        }
    }
}
