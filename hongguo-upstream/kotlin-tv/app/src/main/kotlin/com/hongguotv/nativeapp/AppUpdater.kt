// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.UpdateNotes
import com.hongguotv.core.AppUpdateRepository
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 界面显示用的短版本号：去掉 CI 构建号（0.37.1+68 → 0.37.1）。
 *  仅用于给用户看的文案；装机上报、崩溃日志、版本比对、APK 文件名等数据通道一律用完整 BuildConfig.VERSION_NAME，
 *  完整构建号在「版本与更新」面板里仍可见，方便报问题时定位。 */
internal fun displayVersion(): String = BuildConfig.VERSION_NAME.substringBefore('+')

/** Foreground-only updater: no background service, and no networking or prompts during playback. */
class AppUpdater(private val activity: Activity, private val idle: () -> Boolean, private val onRow: (String) -> Unit = {}) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val repository = AppUpdateRepository()
    private val preferences = activity.getSharedPreferences("app_updates", Activity.MODE_PRIVATE)
    private val apk = File(activity.cacheDir, "updates/update.apk")
    private var task: Future<*>? = null
    private var generation = 0
    private var active = false
    private var busy = false
    private var available: AppUpdate? = null
    private var ready = false
    private var permissionRequested = false
    private var dialog: AlertDialog? = null
    /** show() 里主动替换旧弹窗时为真：这次的 dismiss 不该算「用户关掉了提示」。 */
    private var replacing = false
    val showing get() = dialog?.isShowing == true
    private var statusView: TextView? = null
    private var statusScroll: ScrollView? = null
    private var anchor: View? = null
    private var actionButton: android.widget.Button? = null
    private var status = "当前版本 ${displayVersion()}"
    private var retryAfter = 0L
    private var promptedThisSession = false
    private var checkedThisSession = false
    /** 当前「版本与更新」行的值（含状态后缀），设置页重建时用它恢复显示。 */
    var rowText: String = "已随 NextTV 统一更新"
        private set
    private val auto get() = false
    private val poll = object : Runnable {
        override fun run() {
            // 内嵌于 NextTV 运行：禁用上游独立自更新轮询，避免弹出包名/签名不匹配提示
        }
    }
    fun resume() {
        active = true
        // 清理早期版本可能残留在缓存目录的上游独立安装包
        if (apk.exists()) worker.execute { runCatching { apk.delete() } }
    }
    fun pause() {
        active = false; main.removeCallbacks(poll); interrupt()
        dialog?.dismiss()
    }
    fun interrupt() {
        generation++; task?.cancel(true); task = null; repository.cancel(); busy = false
    }
    fun destroy() {
        pause(); worker.shutdownNow()
        // TLS socket close may send close_notify; it must not run on Android's main thread.
        Thread({ repository.close() }, "hongguotv-update-cleanup").start()
    }
    /**
     * 更新说明来自远程 `update.json`，长度不可控：整段塞进弹窗会把弹窗撑高。
     * 统一交给 [UpdateNotes.summarize] 做去标记 + 限条数 + 限字数 + 折叠。
     */
    private fun notesText(raw: String): String = UpdateNotes.summarize(raw)
    private fun updateStatus(text: String) { status = text; statusView?.text = text; fitStatus() }
    /**
     * 把结论同步到设置页「版本与更新 · xxx」那行上。失败以前只写进弹窗正文，
     * 用户不看面板就以为「没有更新」（2026-11-27）。
     */
    private fun row(text: String) {
        if (text == rowText) return
        rowText = text
        onRow(text)
    }
    /** 与当前版本有关的提示（检查失败 / 已是最新），自动带上当前版本号。 */
    private fun rowHint(hint: String) = row("${displayVersion()} · $hint")
    /** 更新说明可能很长：限制正文高度并允许滚动，避免把「立即安装」按钮挤出屏幕。 */
    private fun fitStatus() {
        val scroll = statusScroll ?: return
        val text = statusView ?: return
        scroll.post {
            if (scroll !== statusScroll) return@post
            val max = (activity.resources.displayMetrics.heightPixels * 0.42f).toInt()
            val target = if (text.height > max) max else ViewGroup.LayoutParams.WRAP_CONTENT
            val lp = scroll.layoutParams ?: return@post
            if (lp.height != target) { lp.height = target; scroll.layoutParams = lp }
        }
    }
    private fun renderActions() {
        actionButton?.apply {
            text = when { busy -> "处理中…"; ready -> "立即安装"; available != null -> "下载新版"; else -> "检查更新" }
            // Keep D-pad focus stable while the request runs; action methods reject duplicates.
            isEnabled = true
        }
    }
    fun show(from: View?) {
        if (!active) return
        anchor = from
        replacing = true
        dialog?.dismiss()
        replacing = false
        val next = TvDialog.info(
            activity,
            "版本与更新 · ${displayVersion()}",
            "红果模块已内置于 NextTV，请前往 NextTV「设置 → 关于与赞助 → 在线更新」统一检测和升级。\n\n当前红果内核：${BuildConfig.VERSION_NAME}",
        )
        dialog = next
        next.setOnDismissListener {
            if (dialog === next) dialog = null
            if (from?.isAttachedToWindow == true) from.requestFocus()
        }
        next.show()
    }
    /**
     * 语音/外部指令入口：内嵌模式直接提示在 NextTV 设置里统一升级。
     */
    fun checkNow(from: View?) {
        show(from)
    }

    private fun <T> work(stage: () -> String = { "unknown" }, onFail: ((Exception) -> Unit)? = null, action: () -> T, done: (T) -> Unit) {
        busy = true; renderActions(); val ticket = ++generation
        task = worker.submit {
            try {
                val result = action()
                main.post { if (active && generation == ticket) { busy = false; done(result); renderActions() } }
            } catch (e: Exception) {
                // 失败静默无法定位问题：带上阶段与目标版本，7 天内可在 CLS 看到某版本的失败聚集
                InstallStatsPing.reportUpdateFail(activity, stage(), available?.versionName ?: "-")
                main.post { if (active && generation == ticket) {
                    busy = false
                    if (onFail != null) onFail(e) else {
                        ready = false; retryAfter = System.currentTimeMillis()+10*60*1000L
                        updateStatus(if (e is IOException) e.message ?: "更新失败，请重试" else "更新校验失败，请重试")
                        rowHint("下载失败，点此重试")
                    }
                    renderActions()
                } }
            }
        }
    }
    /** @return true when the request actually started; callers may retry later otherwise. */
    private fun check(manual: Boolean): Boolean {
        if (busy || !active) return false
        // 「不打扰」只约束自动检查（前台、目录页、无弹窗）。手动/语音检查是用户当场要的，
        // 停在播放页也该立刻执行——以前把 idle() 一刀切，语音喊「检查更新」只会开个空面板。
        if (!manual && !idle()) return false
        // 自动检查的两道闸：失败 10 分钟退避；成功 6 小时一次。
        // 但「本次启动的第一次」必须无条件查——available/ready 只在内存里，重启后不复查就再也
        // 不知道该升级了（0.35.0 用户重启后弹窗消失就是这么来的）。手动/语音同样不受限。
        if (!manual) {
            val now0 = System.currentTimeMillis()
            if (now0 < preferences.getLong("fail_until", 0)) return false
            if (checkedThisSession) {
                val lastOk = preferences.getLong("last_success", 0)
                if (now0 >= lastOk && now0 - lastOk < 6 * 60 * 60 * 1000L) return false
            }
        }
        preferences.edit().putLong("last_attempt", System.currentTimeMillis()).apply()
        updateStatus("正在检查新版…")
        work(stage = { "parse" }, onFail = { e ->
            // 失败也要可见 + 可重试：10 分钟后自动重来，行值显示「检查失败」，进面板能看到每个源的错因
            preferences.edit().putLong("fail_until", System.currentTimeMillis() + 10 * 60 * 1000L).apply()
            updateStatus("检查失败：${e.message ?: "网络不可用"}\n\n10 分钟后自动重试，也可以点下面的「检查更新」立即重试。")
            rowHint("检查失败，点此重试")
        }, action = { repository.latest() }) { update ->
            available = update.takeIf { it.newerThan(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT) }; ready = false
            preferences.edit().putLong("last_success", System.currentTimeMillis()).remove("fail_until").apply()
            if (available == null) {
                updateStatus(if (update.versionCode > BuildConfig.VERSION_CODE && update.minSdk > Build.VERSION.SDK_INT) "新版需要 Android API ${update.minSdk}，当前电视继续使用本版" else "已是最新版本 ${displayVersion()}")
                rowHint("已是最新")
                worker.execute { apk.delete() }
            } else {
                updateStatus("发现 ${update.versionName} · ${"%.1f".format(update.size/1048576.0)} MB\n${notesText(update.notes)}")
                row("发现 ${update.versionName}")
                if (manual || auto) download()
            }
        }
        return true
    }
    private fun download() {
        val update = available ?: return
        if (busy || !active || !idle()) return
        updateStatus("正在下载 ${update.versionName}…")
        row("下载 ${update.versionName} 中…")
        val ticket = generation + 1
        var stage = "download"
        work(stage = { stage }, action = {
            repository.download(update, apk) { percent -> main.post { if (generation == ticket && active) updateStatus("正在下载 ${update.versionName} · $percent%") } }
            stage = "verify"
            validateApk(update)
        }) {
            ready = true; updateStatus("${update.versionName} 已下载并校验\n${notesText(update.notes)}\n\n确认后由系统覆盖安装，保留本机记录。")
            row("${update.versionName} 待安装")
            if (idle() && dialog == null && !promptedThisSession) show(activity.currentFocus)
        }
    }
    @Suppress("DEPRECATION")
    private fun validateApk(update: AppUpdate) {
        if (!UpdateFiles.verify(apk, update)) throw IOException("安装包校验未通过，请重新下载")
        val pm = activity.packageManager
        // API 28/29 的 getPackageArchiveInfo 只在带 GET_SIGNATURES 时才收集证书，
        // 仅传 GET_SIGNING_CERTIFICATES 会让 candidate.signingInfo 为 null（API 30 起修复）。
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES
        val candidate = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("安装包无法识别")
        val installed = pm.getPackageInfo(activity.packageName, flags)
        val version = if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode else candidate.versionCode.toLong()
        fun signers(info: android.content.pm.PackageInfo) =
            ((if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null) ?: info.signatures)?.map { it.toCharsString() }?.toSet().orEmpty()
        // ApplicationInfo.minSdkVersion 要 API 24，低版本读不到就跳过这一项
        val candidateMinSdk = if (Build.VERSION.SDK_INT >= 24) candidate.applicationInfo?.minSdkVersion ?: 0 else 0
        if (candidate.packageName != activity.packageName || version != update.versionCode || candidate.versionName != update.versionName || version <= BuildConfig.VERSION_CODE ||
            signers(installed).isEmpty() || signers(installed) != signers(candidate))
            throw IOException("新版包名、版本或签名不匹配，已阻止安装")
        // minSdk 只拦「包要求比清单声明更高」：声明值可以高于包实际值（同一个包同时兼容低版本设备），
        // 严格等值会让每次调整声明都必须换一个包，0.30.9 就因此拦下了所有存量用户。
        if (candidateMinSdk > update.minSdk)
            throw IOException("新版要求 Android API $candidateMinSdk，高于清单声明的 ${update.minSdk}，已阻止安装")
    }
    private fun install() {
        val update = available ?: return
        if (busy || !active || !ready) return
        work(stage = { "install" }, action = { validateApk(update) }) {
            try {
                if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
                    permissionRequested = true
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                } else {
                    val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
                    activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("更新安装包", uri) })
                }
            } catch (_: Exception) { permissionRequested = false; updateStatus("电视未提供安装或授权入口，请通过系统文件管理器安装新版") }
        }
    }
}
