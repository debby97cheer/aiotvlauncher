package com.aiotvlauncher.data.diag

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃落盘。
 *
 * ## 为什么需要
 * 用户报「点某个按钮就闪退」时，最缺的永远是那一份堆栈：`adb logcat` 要现场抓，
 * 电视上装 logcat 又不现实。这里挂一个全局 `UncaughtExceptionHandler`，
 * 在进程被系统杀掉之前把**线程名 + 完整堆栈 + 版本号 + 时间**写进
 * `filesDir/crash/nexttv_crash_<时间>.txt`，之后再从「关于与赞助 → 最近一次崩溃」
 * 里直接看到，不用连电脑。
 *
 * ## 边界
 * - 只做记录，**不改**崩溃后的行为：写盘之后仍然交给系统默认处理器（正常弹"应用已停止"）。
 * - 写盘本身用 runCatching 包住：诊断代码自己炸掉是最糟的情况。
 * - 只保留最近 10 份，避免刷满用户存储。
 */
object CrashGuard {

    private const val TAG = "NextTVCrash"
    private const val DIR = "crash"
    private const val KEEP = 10

    @Volatile
    private var installed = false
    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        if (installed) return
        installed = true
        // 统一委托给根包 CrashGuard 持有唯一的默认异常处理器，
        // 避免 SpiderLoader 重装处理器时把落盘链路从链上顶掉。
        com.aiotvlauncher.CrashGuard.install()
    }

    internal fun recordIfReady(thread: Thread, error: Throwable) {
        val app = appContext ?: return
        runCatching { record(app, thread, error) }
            .onFailure { Log.w(TAG, "写崩溃日志失败：${it.message}") }
    }

    private fun record(app: Context, thread: Thread, error: Throwable) {
        val dir = File(app.filesDir, DIR).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "nexttv_crash_$stamp.txt")

        val version = runCatching {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            "${pi.versionName}（${if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else 0L}）"
        }.getOrDefault("?")

        val text = buildString {
            appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("版本：$version")
            appendLine("线程：${thread.name}（id=${thread.id}）")
            appendLine("异常：${error.javaClass.name}: ${error.message}")
            appendLine("──── 堆栈 ────")
            appendLine(error.stackTraceToString())
        }
        file.writeText(text)
        Log.e(TAG, "崩溃已记录：${file.absolutePath}\n$text")

        // 只留最近 KEEP 份
        runCatching {
            dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
        }
    }

    /** 最近一份崩溃日志；没有返回 null。 */
    fun latestFile(context: Context): File? =
        File(context.filesDir, DIR)
            .listFiles()
            ?.filter { it.name.startsWith("nexttv_crash_") }
            ?.maxByOrNull { it.name }

    /** 给「关于」页直接展示的文本（截断到 6000 字，够看堆栈头部）。 */
    fun latestText(context: Context): String? =
        runCatching { latestFile(context)?.readText()?.take(6000) }.getOrNull()

    fun clear(context: Context) {
        runCatching { File(context.filesDir, DIR).listFiles()?.forEach { it.delete() } }
    }
}
