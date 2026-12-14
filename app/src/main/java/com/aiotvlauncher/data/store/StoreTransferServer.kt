package com.aiotvlauncher.data.store

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.reader.LocalComicReaderSource
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.data.remote.RemoteInputHub
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID

/**
 * 商店 Tab 局域网「扫码传文件」服务。
 *
 * - 支持手机扫码打开网页，单选或多选上传任意文件（流式写入磁盘，64KB 缓冲，支持大体积 APK / FLAC / 漫画包不 OOM）；
 * - 按扩展名与内容自动分发：
 *   - `.apk` → 保存并直接调用 [StoreInstaller.installLocalApk] 调起安装；
 *   - `.txt` / `.md` / `.epub`（以及含 txt 的 `.zip`）→ 自动导入「阅读」Tab 书架；
 *   - `.cbz` / 含图 `.zip` / `.pdf` → 自动解压/登记漫画并导入「阅读」Tab 书架；
 *   - `.mp3` / `.flac` / `.m4a` / `.wav` / `.ogg` / `.aac` / `.opus` / `.wma` / `.ape` + `.lrc` → 自动导入「音乐 → 本地音乐」；
 *   - 其它格式 → 安全保存至应用私有 `transfers/` 目录。
 */
object StoreTransferServer {

    private const val TAG = "StoreTransfer"
    private val CANDIDATE_PORTS = 8792..8799
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L // 2 GiB

    enum class FileCategory(val label: String) {
        APK("应用 APK"),
        NOVEL("小说"),
        COMIC("漫画"),
        MUSIC("音乐"),
        OTHER("其他文件"),
    }

    data class ActiveTransfer(
        val fileName: String,
        val receivedBytes: Long,
        val totalBytes: Long,
    )

    data class TransferRecord(
        val id: String,
        val fileName: String,
        val sizeBytes: Long,
        val category: FileCategory,
        val status: String,
        val localPath: String?,
        val ok: Boolean,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }

    var running by mutableStateOf(false)
        private set

    var url by mutableStateOf<String?>(null)
        private set

    var errorMessage by mutableStateOf<String?>(null)
        private set

    var activeTransfer by mutableStateOf<ActiveTransfer?>(null)
        private set

    val records = mutableStateListOf<TransferRecord>()

    private var appContext: Context? = null
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    private val AUDIO_EXTS = setOf("mp3", "flac", "m4a", "wav", "ogg", "aac", "opus", "wma", "ape", "alac")
    private val NOVEL_EXTS = setOf("txt", "md", "epub")
    private val COMIC_EXTS = setOf("cbz", "pdf")

    /** 根据文件名初步归类（`.zip` 需落盘后按内部文件二次判定）。 */
    fun classifyByName(fileName: String): FileCategory {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            ext == "apk" -> FileCategory.APK
            ext in NOVEL_EXTS -> FileCategory.NOVEL
            ext in COMIC_EXTS -> FileCategory.COMIC
            ext in AUDIO_EXTS || ext == "lrc" -> FileCategory.MUSIC
            else -> FileCategory.OTHER
        }
    }

    @Synchronized
    fun start(context: Context): String? {
        appContext = context.applicationContext
        if (running && url != null) return url
        errorMessage = null
        val ip = RemoteInputHub.localIp(context)
        if (ip == null) {
            errorMessage = "未检测到局域网 IP，请先将设备连接到 Wi-Fi 或有线网络"
            return null
        }

        var boundSocket: ServerSocket? = null
        var boundPort = 0
        for (port in CANDIDATE_PORTS) {
            val s = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            }.getOrNull()
            if (s != null) {
                boundSocket = s
                boundPort = port
                break
            }
        }
        if (boundSocket == null) {
            errorMessage = "局域网端口（8792-8799）均被占用，请稍后重试"
            return null
        }

        serverSocket = boundSocket
        val endpoint = "http://$ip:$boundPort/"
        postMain {
            running = true
            url = endpoint
            errorMessage = null
        }
        acceptThread = Thread({ acceptLoop(boundSocket) }, "store-transfer-accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "扫码传文件服务已启动：$endpoint")
        return endpoint
    }

    @Synchronized
    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        postMain {
            running = false
            url = null
            activeTransfer = null
        }
    }

    fun clearRecords() {
        postMain { records.clear() }
    }

    private fun postMain(block: () -> Unit) {
        val h = mainHandler
        if (h == null || Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            h.post(block)
        }
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (true) {
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            Thread(
                {
                    runCatching { handleClient(client) }
                        .onFailure { Log.w(TAG, "连接处理异常：${it.message}") }
                },
                "store-transfer-req",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    // ───────────────────── HTTP / Streaming ─────────────────────

    private fun handleClient(client: Socket) {
        client.use { s ->
            s.soTimeout = 60_000
            val input = BufferedInputStream(s.getInputStream(), 64 * 1024)
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val reqLine = lines.firstOrNull().orEmpty().split(" ")
            val method = reqLine.getOrNull(0).orEmpty().uppercase()
            val rawTarget = reqLine.getOrNull(1).orEmpty()
            val path = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val headers = lines.drop(1).mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
            }.toMap()

            val out = s.getOutputStream()
            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                out.flush()
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(out, 200, "text/html; charset=utf-8", mobilePageHtml().toByteArray())

                method == "GET" && path == "/api/history" ->
                    respond(out, 200, "application/json; charset=utf-8", historyJson().toByteArray())

                method == "POST" && path == "/upload" ->
                    handleUpload(input, out, headers, query)

                else ->
                    respond(out, 404, "text/plain; charset=utf-8", "Not Found".toByteArray())
            }
        }
    }

    private fun handleUpload(
        input: InputStream,
        out: OutputStream,
        headers: Map<String, String>,
        query: String,
    ) {
        val ctx = appContext
        if (ctx == null) {
            respondJson(out, 500, JSONObject().put("ok", false).put("status", "服务未初始化"))
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength <= 0L || contentLength > MAX_FILE_BYTES) {
            respondJson(out, 400, JSONObject().put("ok", false).put("status", "文件为空或超过 2GB 限制"))
            return
        }

        val rawName = queryParam(query, "name")
            ?: headers["x-file-name"]?.let { urlDecode(it) }
            ?: "upload_${System.currentTimeMillis()}.bin"
        val cleanName = sanitizeFileName(rawName)
        if (cleanName.isBlank()) {
            respondJson(out, 400, JSONObject().put("ok", false).put("status", "非法文件名"))
            return
        }

        val tmpDir = File(ctx.cacheDir, "transfer_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "${UUID.randomUUID()}_$cleanName.part")

        try {
            postMain { activeTransfer = ActiveTransfer(cleanName, 0L, contentLength) }
            var received = 0L
            var lastUiMs = 0L
            val buf = ByteArray(64 * 1024)
            FileOutputStream(tmpFile).use { fos ->
                while (received < contentLength) {
                    val toRead = minOf(buf.size.toLong(), contentLength - received).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n < 0) break
                    if (n == 0) continue
                    fos.write(buf, 0, n)
                    received += n
                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 160L || received >= contentLength) {
                        lastUiMs = now
                        val snap = received
                        postMain { activeTransfer = ActiveTransfer(cleanName, snap, contentLength) }
                    }
                }
                fos.flush()
            }

            if (received < contentLength) {
                tmpFile.delete()
                val rec = TransferRecord(
                    id = UUID.randomUUID().toString(),
                    fileName = cleanName,
                    sizeBytes = received,
                    category = classifyByName(cleanName),
                    status = "传输中断（已收 ${formatSize(received)} / ${formatSize(contentLength)}）",
                    localPath = null,
                    ok = false,
                )
                addRecord(rec)
                respondJson(out, 400, JSONObject().put("ok", false).put("status", rec.status))
                return
            }

            val rec = routeUploadedFile(ctx, tmpFile, cleanName)
            addRecord(rec)
            respondJson(
                out,
                200,
                JSONObject()
                    .put("ok", rec.ok)
                    .put("fileName", rec.fileName)
                    .put("category", rec.category.label)
                    .put("status", rec.status)
                    .put("size", formatSize(rec.sizeBytes)),
            )
        } catch (e: Throwable) {
            Log.w(TAG, "接收文件失败 $cleanName：${e.message}")
            val rec = TransferRecord(
                id = UUID.randomUUID().toString(),
                fileName = cleanName,
                sizeBytes = tmpFile.length(),
                category = classifyByName(cleanName),
                status = "处理失败：${e.message ?: "未知错误"}",
                localPath = null,
                ok = false,
            )
            addRecord(rec)
            respondJson(out, 500, JSONObject().put("ok", false).put("status", rec.status))
        } finally {
            postMain { activeTransfer = null }
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
    }

    // ───────────────────── 自动分类与分发导入 ─────────────────────

    internal fun routeUploadedFile(
        ctx: Context,
        tempFile: File,
        originalName: String,
    ): TransferRecord {
        val ext = originalName.substringAfterLast('.', "").lowercase()
        val displayTitle = originalName.substringBeforeLast('.').ifBlank { originalName }
        val size = tempFile.length()

        // 1) APK → 移入 apks 缓存目录并直接调起安装
        if (ext == "apk") {
            val apksDir = File(ctx.cacheDir, "apks").apply { mkdirs() }
            val safeApk = buildString {
                for (ch in originalName) {
                    append(if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_')
                }
            }.let { if (it.endsWith(".apk", true)) it else "$it.apk" }
            val dst = File(apksDir, safeApk)
            moveOrCopy(tempFile, dst)
            val (ok, msg) = StoreInstaller.installLocalApk(ctx, dst, displayTitle)
            return TransferRecord(
                id = UUID.randomUUID().toString(),
                fileName = originalName,
                sizeBytes = size,
                category = FileCategory.APK,
                status = msg,
                localPath = dst.absolutePath,
                ok = ok,
            )
        }

        // 2) 小说 TXT / MD
        if (ext == "txt" || ext == "md") {
            val booksDir = File(ctx.filesDir, "books").apply { mkdirs() }
            val safeBase = sanitizeDirName(displayTitle).ifBlank { "book_${System.currentTimeMillis()}" }
            val dst = File(booksDir, "$safeBase.txt")
            moveOrCopy(tempFile, dst)
            ReaderHub.importTxtBook(ctx, displayTitle, "file://${dst.absolutePath}")
            return TransferRecord(
                id = UUID.randomUUID().toString(),
                fileName = originalName,
                sizeBytes = size,
                category = FileCategory.NOVEL,
                status = "已自动导入「阅读」书架",
                localPath = dst.absolutePath,
                ok = true,
            )
        }

        // 3) 小说 EPUB → 解析各章转为 UTF-8 TXT 并入书架
        if (ext == "epub") {
            val res = LocalComicReaderSource.extractEpubToTxt(ctx, displayTitle, tempFile)
            return res.fold(
                onSuccess = { (title, txtFile) ->
                    ReaderHub.importTxtBook(ctx, title, "file://${txtFile.absolutePath}")
                    TransferRecord(
                        id = UUID.randomUUID().toString(),
                        fileName = originalName,
                        sizeBytes = size,
                        category = FileCategory.NOVEL,
                        status = "EPUB 已解析并导入「阅读」书架",
                        localPath = txtFile.absolutePath,
                        ok = true,
                    )
                },
                onFailure = { e ->
                    TransferRecord(
                        id = UUID.randomUUID().toString(),
                        fileName = originalName,
                        sizeBytes = size,
                        category = FileCategory.NOVEL,
                        status = "EPUB 解析失败：${e.message}",
                        localPath = null,
                        ok = false,
                    )
                },
            )
        }

        // 4) 漫画 CBZ / ZIP（自动识别含图→漫画，含 TXT→小说）
        if (ext == "cbz" || ext == "zip") {
            val zipKind = if (ext == "cbz") {
                LocalComicReaderSource.ZipContentKind.COMIC
            } else {
                LocalComicReaderSource.inspectZipKind(tempFile)
            }
            when (zipKind) {
                LocalComicReaderSource.ZipContentKind.COMIC -> {
                    val res = LocalComicReaderSource.extractComicArchive(ctx, displayTitle, tempFile)
                    return res.fold(
                        onSuccess = { comic ->
                            ReaderHub.importLocalComic(
                                context = ctx,
                                displayName = comic.title,
                                dirPath = comic.dirPath,
                                coverPath = comic.coverPath,
                                chapterCount = comic.chapterCount,
                            )
                            TransferRecord(
                                id = UUID.randomUUID().toString(),
                                fileName = originalName,
                                sizeBytes = size,
                                category = FileCategory.COMIC,
                                status = "已导入「阅读」书架（${comic.chapterCount} 话 · ${comic.pageCount} 页）",
                                localPath = comic.dirPath,
                                ok = true,
                            )
                        },
                        onFailure = { e ->
                            TransferRecord(
                                id = UUID.randomUUID().toString(),
                                fileName = originalName,
                                sizeBytes = size,
                                category = FileCategory.COMIC,
                                status = "漫画解压失败：${e.message}",
                                localPath = null,
                                ok = false,
                            )
                        },
                    )
                }

                LocalComicReaderSource.ZipContentKind.NOVEL -> {
                    val res = LocalComicReaderSource.extractTxtFromZip(ctx, displayTitle, tempFile)
                    return res.fold(
                        onSuccess = { txtFile ->
                            ReaderHub.importTxtBook(ctx, displayTitle, "file://${txtFile.absolutePath}")
                            TransferRecord(
                                id = UUID.randomUUID().toString(),
                                fileName = originalName,
                                sizeBytes = size,
                                category = FileCategory.NOVEL,
                                status = "已从压缩包提取小说并导入「阅读」书架",
                                localPath = txtFile.absolutePath,
                                ok = true,
                            )
                        },
                        onFailure = { e ->
                            TransferRecord(
                                id = UUID.randomUUID().toString(),
                                fileName = originalName,
                                sizeBytes = size,
                                category = FileCategory.NOVEL,
                                status = "提取失败：${e.message}",
                                localPath = null,
                                ok = false,
                            )
                        },
                    )
                }

                LocalComicReaderSource.ZipContentKind.UNKNOWN -> Unit // 落到下方「其他文件」保存
            }
        }

        // 5) 漫画 PDF
        if (ext == "pdf") {
            val res = LocalComicReaderSource.importPdfComic(ctx, displayTitle, tempFile)
            return res.fold(
                onSuccess = { comic ->
                    ReaderHub.importLocalComic(
                        context = ctx,
                        displayName = comic.title,
                        dirPath = comic.dirPath,
                        coverPath = comic.coverPath,
                        chapterCount = comic.chapterCount,
                    )
                    TransferRecord(
                        id = UUID.randomUUID().toString(),
                        fileName = originalName,
                        sizeBytes = size,
                        category = FileCategory.COMIC,
                        status = "PDF 已导入「阅读」书架（共 ${comic.pageCount} 页）",
                        localPath = comic.dirPath,
                        ok = true,
                    )
                },
                onFailure = { e ->
                    TransferRecord(
                        id = UUID.randomUUID().toString(),
                        fileName = originalName,
                        sizeBytes = size,
                        category = FileCategory.COMIC,
                        status = "PDF 导入失败：${e.message}",
                        localPath = null,
                        ok = false,
                    )
                },
            )
        }

        // 6) 音乐（音频文件 + 同名 LRC 歌词）
        if (ext in AUDIO_EXTS) {
            val musicDir = MusicLibrary.musicDir(ctx)
            val dst = File(musicDir, originalName)
            moveOrCopy(tempFile, dst)
            val track = MusicLibrary.importLocalAudio(ctx, dst, originalName)
            return TransferRecord(
                id = UUID.randomUUID().toString(),
                fileName = originalName,
                sizeBytes = size,
                category = FileCategory.MUSIC,
                status = "已导入「音乐 → 本地音乐」：${track.title}",
                localPath = dst.absolutePath,
                ok = true,
            )
        }
        if (ext == "lrc") {
            val musicDir = MusicLibrary.musicDir(ctx)
            val dst = File(musicDir, originalName)
            moveOrCopy(tempFile, dst)
            return TransferRecord(
                id = UUID.randomUUID().toString(),
                fileName = originalName,
                sizeBytes = size,
                category = FileCategory.MUSIC,
                status = "歌词已保存到「音乐」本地目录（播放同名歌曲自动匹配）",
                localPath = dst.absolutePath,
                ok = true,
            )
        }

        // 7) 其它文件保存至 transfers 目录
        val outDir = File(ctx.filesDir, "transfers").apply { mkdirs() }
        val dst = File(outDir, originalName)
        moveOrCopy(tempFile, dst)
        return TransferRecord(
            id = UUID.randomUUID().toString(),
            fileName = originalName,
            sizeBytes = size,
            category = FileCategory.OTHER,
            status = "已保存至应用目录 transfers/$originalName",
            localPath = dst.absolutePath,
            ok = true,
        )
    }

    private fun moveOrCopy(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun addRecord(rec: TransferRecord) {
        postMain {
            records.add(0, rec)
            while (records.size > 40) records.removeAt(records.lastIndex)
        }
    }

    // ───────────────────── 工具函数 ─────────────────────

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (buf.size() > 64 * 1024) return null
        }
        return buf.toString("UTF-8").removeSuffix("\r\n\r\n")
    }

    private fun queryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val k = pair.substringBefore('=')
            if (k == key) return urlDecode(pair.substringAfter('=', ""))
        }
        return null
    }

    private fun urlDecode(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    internal fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isBlank() || base == "." || base == "..") return ""
        return base.filter { ch ->
            ch !in setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000') &&
                (ch.code >= 0x20)
        }.trim().take(120)
    }

    private fun sanitizeDirName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').take(60)

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun respond(out: OutputStream, code: Int, contentType: String, body: ByteArray) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun respondJson(out: OutputStream, code: Int, obj: JSONObject) {
        respond(out, code, "application/json; charset=utf-8", obj.toString().toByteArray())
    }

    private fun historyJson(): String {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject()
                    .put("fileName", r.fileName)
                    .put("size", formatSize(r.sizeBytes))
                    .put("category", r.category.label)
                    .put("status", r.status)
                    .put("ok", r.ok),
            )
        }
        return arr.toString()
    }

    private fun mobilePageHtml(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
<title>NextTV 扫码传文件</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif; background: #0e1015; color: #eef2f8; }
  .wrap { max-width: 560px; margin: 0 auto; padding: 20px 16px 40px; }
  h1 { margin: 0 0 6px; font-size: 21px; font-weight: 600; }
  .sub { margin: 0 0 18px; color: #8c96a8; font-size: 13px; line-height: 1.5; }
  .tags { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 18px; }
  .tag { background: #1a1f2b; border: 1px solid #2b3242; border-radius: 999px; padding: 5px 11px; font-size: 12px; color: #c7d1e0; }
  .drop { display: block; border: 1.5px dashed #42506d; border-radius: 16px; padding: 28px 16px; text-align: center; background: #141821; cursor: pointer; transition: border-color .15s, background .15s; }
  .drop:active, .drop.drag { border-color: #6ea8fe; background: #182030; }
  .drop b { display: block; font-size: 16px; margin-bottom: 6px; color: #fff; }
  .drop span { font-size: 12px; color: #8c96a8; }
  input[type=file] { display: none; }
  .section { margin-top: 22px; font-size: 13px; color: #8c96a8; margin-bottom: 10px; }
  .list { display: flex; flex-direction: column; gap: 10px; }
  .card { background: #161a24; border: 1px solid #252c3b; border-radius: 12px; padding: 12px 14px; }
  .row { display: flex; justify-content: space-between; align-items: center; gap: 10px; }
  .fname { font-size: 14px; font-weight: 500; word-break: break-all; }
  .cat { font-size: 11px; padding: 2px 8px; border-radius: 999px; background: #232b3d; color: #b7c8e6; white-space: nowrap; }
  .status { margin-top: 6px; font-size: 12px; color: #9aa7bd; }
  .ok { color: #6ee7b7; }
  .err { color: #fca5a5; }
  .bar { margin-top: 8px; height: 5px; border-radius: 999px; background: #232938; overflow: hidden; }
  .bar > i { display: block; height: 100%; width: 0%; background: #60a5fa; transition: width .12s; }
</style>
</head>
<body>
<div class="wrap">
  <h1>NextTV 扫码传文件</h1>
  <p class="sub">同局域网直传，上传完成后电视端自动安装或导入到对应页面（支持一次多选）。</p>
  <div class="tags">
    <span class="tag">APK → 直接安装</span>
    <span class="tag">TXT / EPUB → 阅读书架</span>
    <span class="tag">CBZ / ZIP / PDF → 漫画书架</span>
    <span class="tag">MP3 / FLAC / M4A / LRC → 本地音乐</span>
  </div>

  <label class="drop" id="drop">
    <b>点击选择文件（支持多选）</b>
    <span>支持 APK、小说、漫画压缩包/PDF、无损音乐及 LRC 歌词</span>
    <input type="file" id="picker" multiple />
  </label>

  <div class="section" id="queueTitle" style="display:none;">本次上传队列</div>
  <div class="list" id="queue"></div>

  <div class="section">最近传输记录</div>
  <div class="list" id="history"><div class="card"><div class="status">暂无传输记录</div></div></div>
</div>
<script>
const picker = document.getElementById('picker');
const drop = document.getElementById('drop');
const queueEl = document.getElementById('queue');
const queueTitle = document.getElementById('queueTitle');
const historyEl = document.getElementById('history');

function fmtSize(b) {
  if (b >= 1073741824) return (b / 1073741824).toFixed(2) + ' GB';
  if (b >= 1048576) return (b / 1048576).toFixed(1) + ' MB';
  if (b >= 1024) return Math.round(b / 1024) + ' KB';
  return b + ' B';
}
function esc(s) {
  return String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

async function loadHistory() {
  try {
    const r = await fetch('/api/history');
    const arr = await r.json();
    if (!arr.length) {
      historyEl.innerHTML = '<div class="card"><div class="status">暂无传输记录</div></div>';
      return;
    }
    historyEl.innerHTML = arr.map(it =>
      '<div class="card"><div class="row"><div class="fname">' + esc(it.fileName) +
      '</div><span class="cat">' + esc(it.category) + '</span></div>' +
      '<div class="status ' + (it.ok ? 'ok' : 'err') + '">' + esc(it.status) + ' · ' + esc(it.size) + '</div></div>'
    ).join('');
  } catch (e) {}
}

function uploadOne(file) {
  return new Promise(resolve => {
    queueTitle.style.display = 'block';
    const card = document.createElement('div');
    card.className = 'card';
    card.innerHTML = '<div class="row"><div class="fname">' + esc(file.name) + '</div><span class="cat">' + fmtSize(file.size) + '</span></div>' +
      '<div class="status">等待上传…</div><div class="bar"><i></i></div>';
    queueEl.prepend(card);
    const st = card.querySelector('.status');
    const bar = card.querySelector('.bar > i');

    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload?name=' + encodeURIComponent(file.name), true);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.upload.onprogress = ev => {
      if (ev.lengthComputable && ev.total > 0) {
        const pct = Math.min(100, Math.round((ev.loaded / ev.total) * 100));
        bar.style.width = pct + '%';
        st.textContent = '上传中 ' + pct + '%（' + fmtSize(ev.loaded) + ' / ' + fmtSize(ev.total) + '）';
      }
    };
    xhr.onload = () => {
      try {
        const j = JSON.parse(xhr.responseText || '{}');
        bar.style.width = '100%';
        st.className = 'status ' + (j.ok ? 'ok' : 'err');
        st.textContent = j.status || ('完成 HTTP ' + xhr.status);
      } catch (e) {
        st.className = 'status err';
        st.textContent = '响应异常：HTTP ' + xhr.status;
      }
      loadHistory();
      resolve();
    };
    xhr.onerror = () => {
      st.className = 'status err';
      st.textContent = '网络中断，请确认手机和电视在同一局域网';
      resolve();
    };
    xhr.send(file);
  });
}

async function handleFiles(fileList) {
  const files = Array.from(fileList || []);
  for (const f of files) {
    await uploadOne(f);
  }
  picker.value = '';
}

picker.addEventListener('change', () => handleFiles(picker.files));
drop.addEventListener('dragover', e => { e.preventDefault(); drop.classList.add('drag'); });
drop.addEventListener('dragleave', () => drop.classList.remove('drag'));
drop.addEventListener('drop', e => {
  e.preventDefault();
  drop.classList.remove('drag');
  handleFiles(e.dataTransfer.files);
});
loadHistory();
</script>
</body>
</html>
""".trimIndent()
}
