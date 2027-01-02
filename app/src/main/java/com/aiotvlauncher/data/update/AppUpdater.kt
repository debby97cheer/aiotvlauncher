package com.aiotvlauncher.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.store.SilentApkInstaller
import com.aiotvlauncher.data.store.StoreInstaller
import com.aiotvlauncher.data.store.StoreMirrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * NextTV 应用内在线更新引擎（纯公开分发仓 + 国内多镜像加速）：
 *
 * - 源码仓保持私有，发版产物仅推送至公开分发仓（默认 `debby97cheer/NextTV-dist`，不含任何源码）；
 * - `latest.json` 优先走 `gcore.jsdelivr.net` / `cdn.jsdelivr.net` / `gh-proxy` 多镜像拉取，
 *   若尚未生成 `latest.json` 则自动回落解析 GitHub Releases API `/releases/latest`；
 * - 按当前设备 `Build.SUPPORTED_ABIS` 精准匹配 `arm64-v8a` / `armeabi-v7a` / `universal` 安装包；
 * - 下载复用 [StoreMirrors] 国内加速线路并执行严格 SHA-256 校验，安装优先走 [SilentApkInstaller]
 *   （Root / 本地 ADB 静默覆盖），回退标准 `FileProvider` 系统安装器。
 */
object AppUpdater {

    private const val TAG = "AppUpdater"
    private const val PREF = "nexttv_updater"
    private const val K_REPO = "dist_repo"
    private const val K_AUTO_CHECK = "auto_check"
    private const val K_IGNORED_CODE = "ignored_version_code"
    private const val K_IGNORED_NAME = "ignored_version_name"
    private const val APK_DIR = "apks"

    /** 默认公开开源分发仓（仅放 latest.json 与 Release APK；可在设置页自定义）。 */
    const val DEFAULT_DIST_REPO = "debby97cheer/aiotvlauncher"
    private const val LEGACY_DIST_REPO = "debby97cheer/NextTV-dist"

    /** 当前内置版本更新说明（离线或在设置页查看「本次更新内容」时直接展示）。 */
    const val CURRENT_VERSION_NOTES: String =
        "- 修复音乐全屏播放页顶部遥控器焦点卡在「返回」无法右移至「玻璃封面 / 全屏封面 / MV 歌词 / 锁屏」等按钮的问题（v1.0.10）"

    data class UpdateApk(
        val abi: String,
        val fileName: String,
        val url: String,
        val size: Long = 0L,
        val sha256: String = "",
    )

    data class UpdateRelease(
        val versionName: String,
        val versionCode: Long,
        val tag: String = "",
        val publishedAt: String = "",
        val changelog: String = "",
        val apks: Map<String, UpdateApk> = emptyMap(),
        val sourceLabel: String = "",
    )

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(
            val downloaded: Long,
            val total: Long,
            val speedBytesPerSec: Long,
            val mirrorLabel: String,
        ) : DownloadState

        data class Verifying(val message: String = "正在校验安装包 SHA-256…") : DownloadState
        data class Installing(val message: String = "正在调起安装…") : DownloadState
        data class ReadyToInstall(val apkPath: String, val message: String = "安装包已就绪") : DownloadState
        data class Succeeded(val message: String = "更新安装完成") : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    var distRepo by mutableStateOf(DEFAULT_DIST_REPO)
        private set
    var autoCheck by mutableStateOf(true)
        private set
    var checking by mutableStateOf(false)
        private set
    var latestRelease by mutableStateOf<UpdateRelease?>(null)
        private set
    var hasNewVersion by mutableStateOf(false)
        private set
    var statusText by mutableStateOf<String?>(null)
        private set
    var dialogVisible by mutableStateOf(false)
        private set
    var downloadState by mutableStateOf<DownloadState>(DownloadState.Idle)
        private set

    @Volatile
    private var initialized = false
    @Volatile
    private var startupChecked = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var downloadJob: Job? = null

    private val metaClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val savedRepo = sp.getString(K_REPO, DEFAULT_DIST_REPO).orEmpty().trim()
            distRepo = if (savedRepo.isEmpty() || savedRepo.equals(LEGACY_DIST_REPO, ignoreCase = true)) {
                if (savedRepo.equals(LEGACY_DIST_REPO, ignoreCase = true)) {
                    sp.edit().putString(K_REPO, DEFAULT_DIST_REPO).apply()
                }
                DEFAULT_DIST_REPO
            } else {
                savedRepo
            }
            autoCheck = sp.getBoolean(K_AUTO_CHECK, true)
            StoreMirrors.init(context)
            SilentApkInstaller.init(context)
            initialized = true
        }
    }

    fun setDistRepo(context: Context, repoOrUrl: String) {
        init(context)
        val clean = repoOrUrl.trim().ifEmpty { DEFAULT_DIST_REPO }
        distRepo = clean
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(K_REPO, clean).apply()
    }

    fun setAutoCheck(context: Context, enabled: Boolean) {
        init(context)
        autoCheck = enabled
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putBoolean(K_AUTO_CHECK, enabled).apply()
    }

    fun currentVersion(context: Context): Pair<String, Long> = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        val name = pi.versionName?.trim().orEmpty().ifEmpty { "0.0.0" }
        val code = if (Build.VERSION.SDK_INT >= 28) {
            pi.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pi.versionCode.toLong()
        }
        name to code
    }.getOrDefault("0.0.0" to 0L)

    /** 稍后再说：关闭弹窗并记住已忽略的远端版本，直到发布更新的版本才再次启动弹窗。 */
    fun ignoreRelease(context: Context, release: UpdateRelease) {
        val sp = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.edit()
            .putLong(K_IGNORED_CODE, release.versionCode)
            .putString(K_IGNORED_NAME, release.versionName)
            .apply()
        dialogVisible = false
    }

    fun dismissDialog() {
        dialogVisible = false
    }

    fun openDialog() {
        if (latestRelease != null) dialogVisible = true
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        downloadState = DownloadState.Idle
    }

    /**
     * 检查更新：
     * - `manual = false`（启动自动检查）：仅执行一次；若发现未忽略的新版本自动弹出升级弹窗；网络失败静默不打扰。
     * - `manual = true`（设置页手动点击）：无视已忽略标记，总是展示检查结果或弹出升级窗。
     */
    suspend fun checkForUpdate(context: Context, manual: Boolean): Result<UpdateRelease?> {
        val appCtx = context.applicationContext
        init(appCtx)
        if (!manual) {
            if (!autoCheck || startupChecked) return Result.success(latestRelease)
            startupChecked = true
        }
        if (checking) return Result.success(latestRelease)

        withContext(Dispatchers.Main) {
            checking = true
            if (manual) statusText = "正在从国内镜像检查最新版本…"
        }

        val (curName, curCode) = currentVersion(appCtx)
        val targetRepo = distRepo
        val result = withContext(Dispatchers.IO) {
            fetchLatestRelease(targetRepo)
        }

        return withContext(Dispatchers.Main) {
            checking = false
            result.fold(
                onSuccess = { rel ->
                    latestRelease = rel
                    val newer = isNewerVersion(rel.versionName, rel.versionCode, curName, curCode)
                    hasNewVersion = newer
                    if (newer) {
                        statusText = "发现新版本 v${rel.versionName}（当前 v$curName）"
                        val sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                        val ignoredCode = sp.getLong(K_IGNORED_CODE, -1L)
                        val ignoredName = sp.getString(K_IGNORED_NAME, "").orEmpty()
                        val isIgnored = (rel.versionCode > 0L && rel.versionCode == ignoredCode) ||
                            (rel.versionCode <= 0L && rel.versionName == ignoredName)
                        if (manual || !isIgnored) {
                            dialogVisible = true
                        }
                    } else {
                        statusText = "当前已是最新版本（v$curName）"
                    }
                    Result.success(rel)
                },
                onFailure = { err ->
                    Log.w(TAG, "检查更新失败（manual=$manual）：${err.message}")
                    if (manual) {
                        statusText = "检查失败：${err.message ?: "网络不可达"}"
                    }
                    Result.failure(err)
                },
            )
        }
    }

    /** 按设备 ABI 自动挑选匹配的安装包并走国内多镜像下载 + SHA-256 校验 + 安装。 */
    fun startDownloadAndInstall(context: Context, release: UpdateRelease) {
        val appCtx = context.applicationContext
        init(appCtx)
        val apk = pickApkForDevice(release, Build.SUPPORTED_ABIS.toList())
        if (apk == null || apk.url.isBlank()) {
            downloadState = DownloadState.Failed("未找到适配当前设备架构的安装包")
            return
        }

        downloadJob?.cancel()
        var myJob: Job? = null
        myJob = scope.launch {
            try {
                val apkDir = File(appCtx.cacheDir, APK_DIR).apply { mkdirs() }
                // 清理旧的更新包，避免堆积占空间
                apkDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith("nexttv_update_")) runCatching { f.delete() }
                }

                if (apk.size > 0L) {
                    val stat = runCatching { StatFs(apkDir.absolutePath) }.getOrNull()
                    if (stat != null && stat.availableBytes < apk.size + 48L * 1024 * 1024) {
                        setDlState(DownloadState.Failed("本机可用存储空间不足，至少需要预留 ${(apk.size / (1024 * 1024)) + 48} MB"))
                        return@launch
                    }
                }

                val safeFile = "nexttv_update_${release.versionName}_${apk.abi}.apk"
                    .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val destFile = File(apkDir, safeFile)
                val partFile = File(apkDir, "$safeFile.part")

                val candidates = StoreMirrors.downloadCandidates(apk.url)
                var readyApk: File? = null
                var lastErr = "所有下载镜像均不可用，可在弹窗中切换镜像线路重试"

                for (cand in candidates) {
                    setDlState(DownloadState.Downloading(0L, apk.size, 0L, cand.label))
                    val r = downloadFromCandidate(cand, apk, partFile, destFile)
                    if (r.isSuccess) {
                        readyApk = r.getOrNull()
                        break
                    } else {
                        lastErr = r.exceptionOrNull()?.message ?: "下载失败"
                        Log.w(TAG, "镜像 ${cand.label} 下载失败：$lastErr")
                        partFile.delete()
                    }
                }

                if (readyApk == null || !readyApk.isFile) {
                    setDlState(DownloadState.Failed(lastErr))
                    return@launch
                }

                installDownloadedApk(appCtx, readyApk)
            } catch (e: CancellationException) {
                if (downloadJob === myJob) {
                    setDlState(DownloadState.Idle)
                }
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "更新异常：${e.message}", e)
                if (downloadJob === myJob) {
                    setDlState(DownloadState.Failed(e.message ?: "更新失败"))
                }
            }
        }
        downloadJob = myJob
    }

    internal fun onExternalInstallCallback(succeeded: Boolean, msg: String) {
        scope.launch(Dispatchers.Main) {
            downloadState = if (succeeded) DownloadState.Succeeded(msg) else DownloadState.Failed(msg)
        }
    }

    /** 重新调起已下载完毕的安装包（例如用户授予「安装未知应用」权限返回后）。 */
    fun triggerSystemInstall(context: Context, apkPath: String) {
        val file = File(apkPath)
        if (!file.isFile) {
            downloadState = DownloadState.Failed("安装包已失效，请重新下载")
            return
        }
        val appCtx = context.applicationContext
        if (!StoreInstaller.canRequestPackageInstalls(appCtx)) {
            downloadState = DownloadState.ReadyToInstall(
                apkPath,
                "请先在系统设置中允许本应用「安装未知应用」，返回后再点「立即安装」",
            )
            StoreInstaller.openInstallPermissionSettings(appCtx)
            return
        }
        launchFileProviderInstall(appCtx, file)
    }

    private suspend fun installDownloadedApk(appCtx: Context, apkFile: File) {
        SilentApkInstaller.init(appCtx)
        // 1) 优先尝试 Root / 本地 ADB 静默覆盖安装（免弹窗一步到位，适用于已 Root 或开启网络 ADB 的电视/盒子）
        if (SilentApkInstaller.mode != SilentApkInstaller.InstallMode.SYSTEM) {
            setDlState(DownloadState.Installing("正在尝试静默覆盖安装…"))
            val outcome = SilentApkInstaller.trySilentInstall(appCtx, apkFile) { msg ->
                scope.launch(Dispatchers.Main) { downloadState = DownloadState.Installing(msg) }
            }
            if (outcome.succeeded) {
                setDlState(DownloadState.Succeeded("更新安装完成（${outcome.viaLabel}）"))
                return
            }
            if (!outcome.allowSystemFallback) {
                setDlState(DownloadState.Failed(outcome.error.ifBlank { "静默安装失败" }))
                return
            }
        }

        // 2) 回退系统安装链：Android 5/6 优先 file:// 公开可读路径 + PackageInstaller 会话兜底，Android 7+ 走 FileProvider + 会话兜底
        if (!StoreInstaller.canRequestPackageInstalls(appCtx)) {
            setDlState(
                DownloadState.ReadyToInstall(
                    apkFile.absolutePath,
                    "安装包已校验就绪！请先在系统设置中允许「安装未知应用」，返回后点击「立即安装」",
                ),
            )
            withContext(Dispatchers.Main) { StoreInstaller.openInstallPermissionSettings(appCtx) }
            return
        }
        setDlState(DownloadState.Installing("正在唤起系统安装器…"))
        withContext(Dispatchers.Main) { launchFileProviderInstall(appCtx, apkFile) }
    }

    private fun launchFileProviderInstall(appCtx: Context, apkFile: File) {
        val intentRes = StoreInstaller.launchCompatSystemInstaller(appCtx, apkFile)
        if (intentRes.isSuccess) {
            downloadState = DownloadState.ReadyToInstall(
                apkFile.absolutePath,
                intentRes.getOrDefault("已唤起系统安装界面，请确认升级"),
            )
            return
        }
        val sessionErr = StoreInstaller.commitSelfUpdateSession(appCtx, apkFile)
        if (sessionErr == null) {
            downloadState = DownloadState.ReadyToInstall(
                apkFile.absolutePath,
                "已通过系统安装会话提交升级，请在弹窗中确认安装",
            )
        } else {
            val firstMsg = intentRes.exceptionOrNull()?.message.orEmpty()
            downloadState = DownloadState.Failed(
                "调起安装器失败：${firstMsg.ifBlank { sessionErr }}（建议开启电视网络 ADB 5555 以启用全自动静默升级）",
            )
        }
    }

    private suspend fun downloadFromCandidate(
        candidate: StoreMirrors.MirrorCandidate,
        apk: UpdateApk,
        partFile: File,
        destFile: File,
    ): Result<File> {
        return try {
            val req = Request.Builder().url(candidate.url).get().build()
            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("${candidate.label} 返回 HTTP ${resp.code}"))
                }
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.startsWith("text/html")) {
                    return Result.failure(IllegalStateException("${candidate.label} 返回网页而非 APK"))
                }
                val body = resp.body
                    ?: return Result.failure(IllegalStateException("${candidate.label} 响应为空"))
                val total = body.contentLength().takeIf { it > 0L } ?: apk.size
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReportMs = 0L
                var winBytes = 0L
                var winStartMs = System.currentTimeMillis()
                var speed = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n
                            winBytes += n

                            val now = System.currentTimeMillis()
                            val elapsed = now - winStartMs
                            if (elapsed >= 450L) {
                                speed = (winBytes * 1000L) / elapsed.coerceAtLeast(1L)
                                winBytes = 0L
                                winStartMs = now
                            }
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                setDlState(DownloadState.Downloading(downloaded, total, speed, candidate.label))
                            }
                        }
                        out.flush()
                    }
                }

                if (downloaded < 512 * 1024L) {
                    return Result.failure(IllegalStateException("${candidate.label} 文件体积异常（${downloaded / 1024} KB）"))
                }
                setDlState(DownloadState.Verifying())
                if (apk.sha256.isNotBlank()) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(apk.sha256.trim(), ignoreCase = true)) {
                        return Result.failure(IllegalStateException("${candidate.label} SHA-256 校验未通过"))
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                Result.success(destFile)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("${candidate.label}: ${e.message ?: "连接失败"}"))
        }
    }

    private suspend fun setDlState(state: DownloadState) {
        withContext(Dispatchers.Main) { downloadState = state }
    }

    // ───────────────────── Manifest / Releases Fetching & Parsing ─────────────────────

    private fun fetchLatestRelease(repoOrUrl: String): Result<UpdateRelease> {
        val trimmed = repoOrUrl.trim()
        val manifestUrls = buildManifestCandidates(trimmed)
        var lastErr: Throwable? = null
        for ((label, url) in manifestUrls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "NextTV-Updater/1.0")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .build()
                metaClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("$label HTTP ${resp.code}")
                    }
                    val body = resp.body?.string().orEmpty()
                    val parsed = if (url.contains("api.github.com/repos/")) {
                        parseGitHubReleaseApi(body, label)
                    } else {
                        parseLatestJson(body, label)
                    }
                    if (parsed != null && parsed.apks.isNotEmpty()) {
                        return Result.success(parsed)
                    }
                    throw IllegalStateException("$label 清单格式无效")
                }
            } catch (t: Throwable) {
                lastErr = t
                Log.d(TAG, "更新源 $label 不可用：${t.message}")
            }
        }
        val msg = lastErr?.message ?: "无法连接到更新服务器"
        return Result.failure(
            IllegalStateException(
                if (msg.contains("404")) "公开分发仓尚未发布版本（请先创建公开仓 $trimmed 并运行 publish_release.ps1）"
                else msg,
            ),
        )
    }

    /** 构造 `latest.json` 实时国内优先多镜像候选列表 + GitHub Releases API + jsDelivr 兜底。 */
    internal fun buildManifestCandidates(repoOrUrl: String): List<Pair<String, String>> {
        val s = repoOrUrl.trim()
        val isGithubRepoUrl = (s.startsWith("https://github.com/", true) || s.startsWith("http://github.com/", true)) &&
            !s.endsWith(".json", true) &&
            !s.contains("/raw/", true)
        if (!isGithubRepoUrl && (s.startsWith("http://", true) || s.startsWith("https://", true))) {
            return listOf("自定义更新源" to s)
        }
        val stripped = s
            .replace(Regex("^https?://github\\.com/", RegexOption.IGNORE_CASE), "")
            .trim('/')
            .removeSuffix(".git")
        val parts = stripped.split('/').filter { it.isNotBlank() }
        val slug = if (parts.size >= 2) "${parts[0]}/${parts[1]}" else stripped
        if (!slug.contains('/')) return emptyList()
        // 注意：gcore.jsdelivr.net 对 @main 分支有 12~24h 强边缘缓存且不受 purge API 刷新，
        // 绝不能排在首位（否则发版后长时间误报「已是最新」）。优先走实时透传的国内镜像！
        val rawUrl = "https://raw.githubusercontent.com/$slug/main/latest.json"
        return listOf(
            "gh-proxy.com" to "https://gh-proxy.com/$rawUrl",
            "gh-proxy.org" to "https://gh-proxy.org/$rawUrl",
            "ghproxy.net" to "https://ghproxy.net/$rawUrl",
            "hk.gh-proxy" to "https://hk.gh-proxy.com/$rawUrl",
            "GitHub Raw" to rawUrl,
            "GitHub Releases API" to "https://api.github.com/repos/$slug/releases/latest",
            "cdn.jsdelivr" to "https://cdn.jsdelivr.net/gh/$slug@main/latest.json",
            "gcore.jsdelivr" to "https://gcore.jsdelivr.net/gh/$slug@main/latest.json",
        )
    }

    internal fun parseLatestJson(raw: String, sourceLabel: String = ""): UpdateRelease? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val versionName = obj.optString("versionName").trim().removePrefix("v").removePrefix("V")
        val versionCode = obj.optLong("versionCode", 0L)
        if (versionName.isEmpty() && versionCode <= 0L) return null
        val apksObj = obj.optJSONObject("apks") ?: return null
        val apks = LinkedHashMap<String, UpdateApk>()
        apksObj.keys().forEach { abi ->
            val a = apksObj.optJSONObject(abi) ?: return@forEach
            val url = a.optString("url").trim()
            if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                apks[abi] = UpdateApk(
                    abi = abi,
                    fileName = a.optString("file").ifBlank { url.substringAfterLast('/') },
                    url = url,
                    size = a.optLong("size", 0L),
                    sha256 = a.optString("sha256").trim().lowercase(),
                )
            }
        }
        if (apks.isEmpty()) return null
        return UpdateRelease(
            versionName = versionName.ifEmpty { versionCode.toString() },
            versionCode = versionCode,
            tag = obj.optString("tag").ifBlank { "v$versionName" },
            publishedAt = obj.optString("publishedAt"),
            changelog = obj.optString("changelog").trim(),
            apks = apks,
            sourceLabel = sourceLabel,
        )
    }

    /** 兜底解析标准 GitHub Releases `/releases/latest` API（即使未推 latest.json 也能识别 3 个架构 APK）。 */
    internal fun parseGitHubReleaseApi(raw: String, sourceLabel: String = ""): UpdateRelease? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val tag = obj.optString("tag_name").trim()
        val versionName = tag.removePrefix("v").removePrefix("V").trim()
        if (versionName.isEmpty()) return null
        val body = obj.optString("body").trim()
        val assets = obj.optJSONArray("assets") ?: JSONArray()
        val apks = LinkedHashMap<String, UpdateApk>()
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").trim()
            val url = a.optString("browser_download_url").trim()
            if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) continue
            val abi = when {
                name.contains("arm64-v8a", ignoreCase = true) || name.contains("arm64", ignoreCase = true) -> "arm64-v8a"
                name.contains("armeabi-v7a", ignoreCase = true) || name.contains("armv7", ignoreCase = true) -> "armeabi-v7a"
                else -> "universal"
            }
            apks[abi] = UpdateApk(
                abi = abi,
                fileName = name,
                url = url,
                size = a.optLong("size", 0L),
                sha256 = "",
            )
        }
        if (apks.isEmpty()) return null
        return UpdateRelease(
            versionName = versionName,
            versionCode = 0L,
            tag = tag,
            publishedAt = obj.optString("published_at"),
            changelog = body,
            apks = apks,
            sourceLabel = sourceLabel,
        )
    }

    /** 按设备支持 ABI 顺序匹配最优 APK：64 位优先 arm64-v8a，32 位优先 armeabi-v7a，最后兜底 universal。 */
    internal fun pickApkForDevice(release: UpdateRelease, supportedAbis: List<String>): UpdateApk? {
        for (abi in supportedAbis) {
            release.apks[abi]?.let { return it }
        }
        return release.apks["universal"] ?: release.apks.values.firstOrNull()
    }

    /** 判断远端版本是否比当前安装版本更新：优先比 `versionCode`，无 code 时按语义版本号逐段比对。 */
    internal fun isNewerVersion(
        remoteName: String,
        remoteCode: Long,
        localName: String,
        localCode: Long,
    ): Boolean {
        if (remoteCode > 0L && localCode > 0L) {
            return remoteCode > localCode
        }
        val rParts = remoteName.removePrefix("v").removePrefix("V").split('.').mapNotNull { it.toIntOrNull() }
        val lParts = localName.removePrefix("v").removePrefix("V").split('.').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
