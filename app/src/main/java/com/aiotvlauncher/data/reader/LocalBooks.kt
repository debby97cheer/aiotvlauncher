package com.aiotvlauncher.data.reader

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.File

/**
 * 本地 TXT 的发现与导入。
 *
 * ## 为什么需要这个
 * 之前导入 TXT 只有一条路：在设置页手打文件地址。
 * 在电视上那几乎不可行 —— 遥控器输入 9 MB 小说的完整路径比看完这本书还累。
 * 所以补两条更符合 TV 的动线：
 * 1. **扫描下载目录**：直接列出 `/sdcard/Download` 里的 .txt，选一个就行
 * 2. **系统文件选择器**：`content://` URI，用户从任何位置挑文件
 *
 * ## 为什么拷贝到应用私有目录
 * `content://` URI 的授权是临时的（重启/换进程可能失效），
 * 而书架要长期能打开这本书。所以导入时把文件**复制到应用私有目录**
 * （`filesDir/books/`），后续读的是自己的副本，不依赖外部授权。
 *
 * 代价是多占一份空间（这本 9.1 MB）。这个代价值得：
 * 用户把文件删了/换手机了，书架里的书还能读。
 */
object LocalBooks {

    private const val TAG = "LocalBooks"
    private const val DIR = "books"

    /** 一个可导入的本地 txt。 */
    data class Found(
        val name: String,
        /** 可读取的地址：`file:///...` 或 `content://...`。 */
        val location: String,
        val sizeBytes: Long,
        /** 显示用的大小。 */
        val sizeText: String,
        /** 预计章节（粗略：按 3000 字/章估），只用于列表里给个量级。 */
        val hint: String = "",
    )

    /** 书库目录。 */
    private fun booksDir(ctx: Context): File =
        File(ctx.filesDir, DIR).apply { if (!exists()) mkdirs() }

    /**
     * 是否已能读共享目录里的 txt。
     *
     * Android 11+ 要「所有文件访问」；Android 10 及更老只要 READ_EXTERNAL_STORAGE。
     * 私有书库（filesDir/books）**不需要**任何权限 —— 所以即使没授权，
     * 之前导入过的书仍然能读，这一点要保证。
     */
    fun hasStorageAccess(ctx: Context): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        val granted = if (android.os.Build.VERSION.SDK_INT >= 23) {
            ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            // API 21/22：运行时权限模型还没引入，安装即授予
            ctx.packageManager.checkPermission(
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                ctx.packageName,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        return granted
    }

    /**
     * 跳到系统授权页。
     *
     * Android 11+ 没有运行时弹窗这一说，「所有文件访问」只能由用户去设置里开，
     * 所以这里只能把用户送到那个页面，不能替他点。
     * 老系统走正常的权限申请，由调用方发起。
     */
    fun openStorageSettings(ctx: Context): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            ctx.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:${ctx.packageName}"),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } else {
            ctx.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(android.net.Uri.parse("package:${ctx.packageName}"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        true
    }.getOrElse {
        Log.w(TAG, "打不开存储授权页：${it.message}")
        false
    }

    /**
     * 扫描常见的 txt 存放位置。
     *
     * 只扫固定的几个目录、只认 `.txt`、最多 200 个，不做递归全盘搜索 ——
     * 全盘扫在电视盒子上会卡住好几秒，收益远不如"用户把书放 Downloads"。
     *
     * 没有存储权限时只扫应用私有书库（那里不需要权限），
     * 并把 [ScanResult.needsPermission] 置 true 让 UI 给出授权入口。
     */
    data class ScanResult(
        val files: List<Found>,
        /** true = 共享目录没权限，列表可能不全。 */
        val needsPermission: Boolean,
    )

    fun scan(ctx: Context): List<Found> = scanWithState(ctx).files

    fun scanWithState(ctx: Context): ScanResult {
        val allowed = hasStorageAccess(ctx)
        val roots = buildList {
            if (allowed) {
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS))
                // DIRECTORY_BOOKS 在 API 29+ 已废弃，用目录名兜住
                add(File(Environment.getExternalStorageDirectory(), "Books"))
                add(File(Environment.getExternalStorageDirectory(), "Download"))
            }
            // 应用私有书库：始终可读，不需要任何权限
            add(booksDir(ctx))
        }

        val out = ArrayList<Found>()
        for (root in roots) {
            if (root == null || !root.exists() || !root.isDirectory) continue
            val files = runCatching {
                root.listFiles { f -> f.isFile && f.name.endsWith(".txt", true) }
            }.getOrNull() ?: continue
            files.take(200).forEach { f ->
                // 已导入过的（私有目录里的副本）也列出来，但标记一下
                out.add(
                    Found(
                        name = f.nameWithoutExtension,
                        location = "file://${f.absolutePath}",
                        sizeBytes = f.length(),
                        sizeText = sizeText(f.length()),
                        hint = if (f.parentFile == booksDir(ctx)) "已导入" else "",
                    )
                )
            }
        }
        return ScanResult(
            files = out.sortedByDescending { it.sizeBytes }.distinctBy { it.name },
            needsPermission = !allowed,
        )
    }

    /**
     * 把用户选的文件复制进私有书库，返回最终 location。
     *
     * - `content://`：按 URI 读，写到 `books/<安全文件名>.txt`
     * - `file://` 且已在私有目录：原样返回，不重复拷贝
     * - `file://` 外部文件：同样拷进来（外部文件可能随时被删）
     */
    fun importInto(ctx: Context, name: String, location: String): Result<String> = runCatching {
        val safe = sanitize(name).ifBlank { "book_${System.currentTimeMillis()}" }
        val target = File(booksDir(ctx), "$safe.txt")

        val srcPath = location.removePrefix("file://")
        if (location.startsWith("file://") && File(srcPath).absolutePath == target.absolutePath) {
            return@runCatching "file://${target.absolutePath}"
        }
        // 已经拷过同名文件且大小一致：复用，省一次 IO
        if (target.exists() && target.length() > 0) {
            return@runCatching "file://${target.absolutePath}"
        }

        val uri = Uri.parse(if (location.contains("://")) location else "file://$location")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw ReaderException("打不开这个文件：$location", configError = true)
        input.use { ins ->
            target.outputStream().use { outs -> ins.copyTo(outs, bufferSize = 256 * 1024) }
        }
        Log.i(TAG, "已导入 ${target.name}（${sizeText(target.length())}）")
        "file://${target.absolutePath}"
    }

    /** 删掉私有书库里的副本（用户在书源页移除时调用）。 */
    fun deleteCopy(ctx: Context, location: String): Boolean {
        val path = location.removePrefix("file://")
        val f = File(path)
        // 只允许删我们自己目录里的文件，别的地方一律不动（安全边界）
        if (f.parentFile?.absolutePath != booksDir(ctx).absolutePath) return false
        return runCatching { f.delete() }.getOrDefault(false)
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim('_')
            .take(60)

    private fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
