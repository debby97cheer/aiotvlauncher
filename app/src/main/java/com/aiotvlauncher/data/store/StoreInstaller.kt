package com.aiotvlauncher.data.store

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.FileProvider
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Open Shelf APK 多镜像下载、SHA-256 校验、PackageInstaller 会话安装与 FileProvider 回退器。
 */
object StoreInstaller {

    private const val TAG = "StoreInstaller"
    private const val APK_DIR = "apks"
    internal const val EXTRA_APP_ID = "store_app_id"
    internal const val EXTRA_APK_PATH = "store_apk_path"

    sealed interface JobState {
        data class Downloading(
            val downloaded: Long,
            val total: Long,
            val speedBytesPerSec: Long,
            val mirrorLabel: String,
        ) : JobState

        data class Checking(val message: String = "正在校验安装包…") : JobState
        data class Installing(val message: String = "正在调起系统安装…") : JobState
        data class Succeeded(val message: String = "安装完成") : JobState
        data class Failed(
            val message: String,
            val cachedApkPath: String? = null,
        ) : JobState
    }

    val jobs = mutableStateMapOf<String, JobState>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTasks = ConcurrentHashMap<String, Job>()

    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }

    fun cancel(appId: String) {
        activeTasks.remove(appId)?.cancel()
        jobs.remove(appId)
    }

    fun dismiss(appId: String) {
        jobs.remove(appId)
    }

    fun startInstall(
        context: Context,
        app: StoreCatalog.StoreApp,
        apk: StoreCatalog.StoreApk,
    ) {
        val appCtx = context.applicationContext
        SilentApkInstaller.init(appCtx)
        // 仅在强制使用系统安装器时提前校验未知来源权限；自动/Root/本地 ADB 静默安装不依赖该权限
        if (SilentApkInstaller.mode == SilentApkInstaller.InstallMode.SYSTEM &&
            !canRequestPackageInstalls(appCtx)
        ) {
            jobs[app.id] = JobState.Failed("请先在系统设置中允许本应用「安装未知应用」后重试")
            openInstallPermissionSettings(appCtx)
            return
        }
        activeTasks.remove(app.id)?.cancel()

        val task = scope.launch {
            try {
                val apkDir = File(appCtx.cacheDir, APK_DIR).apply { mkdirs() }
                pruneOldApks(apkDir)

                if (apk.size > 0L) {
                    val stat = runCatching { StatFs(apkDir.absolutePath) }.getOrNull()
                    if (stat != null && stat.availableBytes < apk.size + 32L * 1024 * 1024) {
                        updateState(app.id, JobState.Failed("本机可用存储空间不足"))
                        return@launch
                    }
                }

                val safeName = buildString {
                    val raw = "${app.id}_${apk.name.ifBlank { "app.apk" }}"
                    for (ch in raw) {
                        append(if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_')
                    }
                }.let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
                val destFile = File(apkDir, safeName)
                val partFile = File(apkDir, "$safeName.part")

                val candidates = StoreMirrors.downloadCandidates(apk.url)
                var downloadedFile: File? = null
                var lastErr = "所有下载镜像均不可用"

                for (candidate in candidates) {
                    updateState(
                        app.id,
                        JobState.Downloading(0L, apk.size, 0L, candidate.label),
                    )
                    val res = downloadSingleMirror(app.id, candidate, apk, partFile, destFile)
                    if (res.isSuccess) {
                        downloadedFile = res.getOrNull()
                        break
                    } else {
                        lastErr = res.exceptionOrNull()?.message ?: "下载失败"
                        partFile.delete()
                    }
                }

                val readyApk = downloadedFile
                if (readyApk == null || !readyApk.isFile) {
                    updateState(app.id, JobState.Failed(lastErr))
                    return@launch
                }

                updateState(app.id, JobState.Installing())
                installApkChain(appCtx, app.id, app.pkg, readyApk)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "下载/安装失败 ${app.id}: ${e.message}")
                updateState(app.id, JobState.Failed(e.message ?: "下载失败"))
            } finally {
                activeTasks.remove(app.id)
            }
        }
        activeTasks[app.id] = task
    }

    /**
     * 安装扫码/本地传入的 APK 文件：优先通过 PackageInstaller 会话安装，
     * 失败时自动回退至 FileProvider 调起系统安装界面。
     */
    fun installLocalApk(
        context: Context,
        apkFile: File,
        displayName: String = apkFile.name,
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        if (!apkFile.isFile || apkFile.length() < 4096L) {
            return false to "APK 文件无效或体积异常"
        }
        val safeName = buildString {
            for (ch in apkFile.name) {
                append(if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_')
            }
        }.let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
        val apkDir = File(appCtx.cacheDir, APK_DIR).apply { mkdirs() }
        val readyFile = if (apkFile.parentFile?.absolutePath == apkDir.absolutePath) {
            apkFile
        } else {
            File(apkDir, safeName).also { dst ->
                if (dst.exists()) dst.delete()
                if (!apkFile.renameTo(dst)) {
                    apkFile.copyTo(dst, overwrite = true)
                    apkFile.delete()
                }
            }
        }

        SilentApkInstaller.init(appCtx)
        if (SilentApkInstaller.mode == SilentApkInstaller.InstallMode.SYSTEM &&
            !canRequestPackageInstalls(appCtx)
        ) {
            openInstallPermissionSettings(appCtx)
            return false to "请先允许「安装未知应用」权限，授权后在传输列表中点击即可安装"
        }

        val pkgName = runCatching {
            @Suppress("DEPRECATION")
            appCtx.packageManager.getPackageArchiveInfo(readyFile.absolutePath, 0)?.packageName.orEmpty()
        }.getOrDefault("")
        val jobId = "local:$safeName"
        val appTitle = displayName.removeSuffix(".apk")
        scope.launch {
            updateState(jobId, JobState.Installing("正在安装 $appTitle…"))
            installApkChain(appCtx, jobId, pkgName, readyFile)
        }
        return true to "已开始安装：$appTitle"
    }

    /**
     * 统一安装链：优先 Root / 本地 ADB 静默安装（免电脑、不弹系统安装器），
     * 仅在未命中且允许回退时调用系统 PackageInstaller / FileProvider。
     */
    private suspend fun installApkChain(
        appCtx: Context,
        appId: String,
        pkg: String,
        readyApk: File,
    ) {
        val outcome = SilentApkInstaller.trySilentInstall(appCtx, readyApk) { status ->
            scope.launch(Dispatchers.Main) {
                jobs[appId] = JobState.Installing(status)
            }
        }
        if (outcome.succeeded) {
            runCatching { readyApk.delete() }
            updateState(appId, JobState.Succeeded("安装完成（${outcome.viaLabel}）"))
            StoreCatalog.refreshInstalled(appCtx)
            return
        }
        if (!outcome.allowSystemFallback) {
            updateState(appId, JobState.Failed(outcome.error.ifBlank { "静默安装失败" }))
            return
        }
        if (!canRequestPackageInstalls(appCtx)) {
            updateState(
                appId,
                JobState.Failed("静默安装未就绪，请允许「安装未知应用」或在商店顶栏开启本地 ADB 调试"),
            )
            openInstallPermissionSettings(appCtx)
            return
        }
        updateState(appId, JobState.Installing("正在唤起系统安装器…"))
        commitPackageInstaller(appCtx, appId, pkg, readyApk)
    }

    private suspend fun downloadSingleMirror(
        appId: String,
        candidate: StoreMirrors.MirrorCandidate,
        apk: StoreCatalog.StoreApk,
        partFile: File,
        destFile: File,
    ): Result<File> {
        return try {
            val req = Request.Builder().url(candidate.url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("${candidate.label} 返回 HTTP ${resp.code}"))
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("text/html")) {
                    return Result.failure(IllegalStateException("${candidate.label} 返回了网页而非 APK"))
                }
                val body = resp.body
                    ?: return Result.failure(IllegalStateException("${candidate.label} 响应为空"))
                val total = body.contentLength().takeIf { it > 0L } ?: apk.size
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReportMs = 0L
                var speedWindowBytes = 0L
                var speedWindowStartMs = System.currentTimeMillis()
                var currentSpeed = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            out.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            downloaded += read
                            speedWindowBytes += read

                            val now = System.currentTimeMillis()
                            val elapsed = now - speedWindowStartMs
                            if (elapsed >= 450L) {
                                currentSpeed = (speedWindowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                                speedWindowBytes = 0L
                                speedWindowStartMs = now
                            }
                            if (now - lastReportMs >= 220L) {
                                lastReportMs = now
                                updateState(
                                    appId,
                                    JobState.Downloading(downloaded, total, currentSpeed, candidate.label),
                                )
                            }
                        }
                        out.flush()
                    }
                }

                if (downloaded < 4096L) {
                    return Result.failure(IllegalStateException("${candidate.label} 文件体积异常（$downloaded B）"))
                }

                updateState(appId, JobState.Checking())
                if (apk.sha256.isNotBlank()) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(apk.sha256.trim(), ignoreCase = true)) {
                        return Result.failure(
                            IllegalStateException("${candidate.label} SHA-256 校验失败"),
                        )
                    }
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                Result.success(destFile)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("${candidate.label}: ${e.message ?: "连接失败"}"))
        }
    }

    private suspend fun commitPackageInstaller(
        context: Context,
        appId: String,
        pkg: String,
        apkFile: File,
    ) {
        try {
            val pi = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (pkg.isNotBlank()) {
                params.setAppPackageName(pkg)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val sessionId = pi.createSession(params)
            val session = pi.openSession(sessionId)
            session.use { s ->
                s.openWrite("base.apk", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 32 * 1024)
                    }
                    s.fsync(out)
                }
                val callbackIntent = Intent(context, StoreInstallReceiver::class.java).apply {
                    putExtra(EXTRA_APP_ID, appId)
                    putExtra(EXTRA_APK_PATH, apkFile.absolutePath)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val sender = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    flags,
                ).intentSender
                s.commit(sender)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "PackageInstaller 失败，切到系统安装器回退: ${e.message}")
            val opened = installViaFileProvider(context, apkFile)
            if (opened) {
                updateState(appId, JobState.Installing("已调起系统安装界面，请确认安装"))
            } else {
                updateState(appId, JobState.Failed("调起安装器失败：${e.message}", apkFile.absolutePath))
            }
        }
    }

    private const val SELF_UPDATE_APP_ID = "__self_update__"

    /**
     * 全版本兼容的系统安装器拉起（解决 Android 5/6 小米电视不认 `content://` 报 `No Activity found`）：
     * - API < 24（Android 5/6）：将 APK 复制到全局可读的 `externalCacheDir/apks/`（并 `chmod 644`），
     *   优先使用 `file://` URI 匹配 `ACTION_VIEW` / `ACTION_INSTALL_PACKAGE`；
     * - API >= 24（Android 7+）：使用 `FileProvider` `content://` 匹配 `ACTION_VIEW` / `ACTION_INSTALL_PACKAGE`；
     * - 每个候选 Intent 均经过 `resolveActivity` 校验，避免无响应崩溃。
     */
    fun launchCompatSystemInstaller(context: Context, apkFile: File): Result<String> {
        if (!apkFile.isFile || apkFile.length() < 4096L) {
            return Result.failure(IllegalStateException("安装包文件不存在或体积异常"))
        }
        val pm = context.packageManager
        val mime = "application/vnd.android.package-archive"
        val candidates = mutableListOf<Pair<String, Intent>>()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            val publicFile = prepareWorldReadableApk(context, apkFile)
            val fileUri = Uri.fromFile(publicFile)
            candidates += "系统安装器 (file:// VIEW)" to Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            @Suppress("DEPRECATION")
            candidates += "系统安装器 (file:// INSTALL_PACKAGE)" to Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = fileUri
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_RETURN_RESULT, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.files", apkFile)
        }.getOrNull()?.let { contentUri ->
            candidates += "系统安装器 (FileProvider VIEW)" to Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            @Suppress("DEPRECATION")
            candidates += "系统安装器 (FileProvider INSTALL_PACKAGE)" to Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = contentUri
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        var lastErr: Throwable? = null
        for ((label, intent) in candidates) {
            val resolved = runCatching { intent.resolveActivity(pm) }.getOrNull()
            if (resolved == null) continue
            val started = runCatching { context.startActivity(intent) }
            if (started.isSuccess) {
                Log.i(TAG, "已通过 $label 拉起安装：${resolved.flattenToShortString()}")
                return Result.success("已唤起系统安装界面，请确认安装")
            }
            lastErr = started.exceptionOrNull()
        }
        return Result.failure(lastErr ?: IllegalStateException("系统未注册可用的 APK 安装器 Activity"))
    }

    /** Android 5.0+ 原生 PackageInstaller 会话自更新兜底（即使厂商阉割 ACTION_VIEW 安装入口也能触发安装确认）。 */
    fun commitSelfUpdateSession(context: Context, apkFile: File): String? {
        return try {
            val pi = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val sessionId = pi.createSession(params)
            val session = pi.openSession(sessionId)
            session.use { s ->
                s.openWrite("base.apk", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input -> input.copyTo(out, 32 * 1024) }
                    s.fsync(out)
                }
                val callbackIntent = Intent(context, StoreInstallReceiver::class.java).apply {
                    putExtra(EXTRA_APP_ID, SELF_UPDATE_APP_ID)
                    putExtra(EXTRA_APK_PATH, apkFile.absolutePath)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val sender = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags).intentSender
                s.commit(sender)
            }
            null
        } catch (e: Throwable) {
            Log.w(TAG, "PackageInstaller 自更新会话失败: ${e.message}")
            e.message ?: "PackageInstaller 会话失败"
        }
    }

    private fun prepareWorldReadableApk(context: Context, src: File): File {
        val extDir = runCatching { context.externalCacheDir?.let { File(it, APK_DIR).apply { mkdirs() } } }.getOrNull()
        val target = if (extDir != null && extDir.isDirectory && extDir.canWrite()) {
            val dst = File(extDir, src.name)
            if (dst.absolutePath != src.absolutePath) {
                runCatching { src.copyTo(dst, overwrite = true) }
            }
            if (dst.isFile && dst.length() == src.length()) dst else src
        } else {
            src
        }
        runCatching {
            target.parentFile?.setExecutable(true, false)
            target.parentFile?.setReadable(true, false)
            target.setReadable(true, false)
        }
        return target
    }

    fun installViaFileProvider(context: Context, apkFile: File): Boolean =
        launchCompatSystemInstaller(context, apkFile).isSuccess

    internal suspend fun updateState(appId: String, state: JobState) {
        withContext(Dispatchers.Main) {
            jobs[appId] = state
        }
    }

    internal fun onReceiverCallback(
        context: Context,
        appId: String,
        apkPath: String?,
        status: Int,
        message: String?,
        confirmIntent: Intent?,
    ) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                if (appId == SELF_UPDATE_APP_ID) {
                    com.aiotvlauncher.data.update.AppUpdater.onExternalInstallCallback(true, "系统安装会话已完成更新")
                } else {
                    jobs[appId] = JobState.Succeeded("安装成功")
                    scope.launch {
                        StoreCatalog.refreshInstalled(context.applicationContext)
                    }
                }
                if (!apkPath.isNullOrBlank()) {
                    runCatching { File(apkPath).delete() }
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                if (appId == SELF_UPDATE_APP_ID) {
                    com.aiotvlauncher.data.update.AppUpdater.onExternalInstallCallback(false, "已取消本次安装")
                } else {
                    jobs.remove(appId)
                }
            }
            else -> {
                val hint = humanizeInstallFailure(status, message)
                if (appId == SELF_UPDATE_APP_ID) {
                    com.aiotvlauncher.data.update.AppUpdater.onExternalInstallCallback(false, hint)
                } else {
                    jobs[appId] = JobState.Failed(hint, apkPath)
                }
            }
        }
    }

    private fun humanizeInstallFailure(status: Int, raw: String?): String = when (status) {
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装冲突：设备已装有不同签名的同包名应用"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "安装不兼容：系统版本或芯片架构不支持此安装包"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "安装失败：设备存储空间不足"
        PackageInstaller.STATUS_FAILURE_INVALID -> "安装包损坏或格式无效"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "安装被系统拦截，可尝试点击「系统安装器安装」"
        else -> raw?.takeIf { it.isNotBlank() } ?: "安装失败（错误码 $status）"
    }

    private fun pruneOldApks(dir: File) {
        val now = System.currentTimeMillis()
        val files = dir.listFiles()?.toList().orEmpty()
        files.filter { it.name.endsWith(".part") && now - it.lastModified() > 30 * 60_000L }
            .forEach { it.delete() }
        val apks = files.filter { it.name.endsWith(".apk", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
        apks.drop(2).forEach { it.delete() }
    }
}

class StoreInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appId = intent.getStringExtra(StoreInstaller.EXTRA_APP_ID).orEmpty()
        if (appId.isBlank()) return
        val apkPath = intent.getStringExtra(StoreInstaller.EXTRA_APK_PATH)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        StoreInstaller.onReceiverCallback(context, appId, apkPath, status, msg, confirm)
    }
}
