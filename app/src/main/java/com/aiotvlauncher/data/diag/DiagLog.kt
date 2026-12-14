package com.aiotvlauncher.data.diag

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 轻量「关键事件」环形缓冲。
 *
 * ## 为什么要有它
 * 导出日志的主力是 logcat（信息最全），但**不是所有机器都允许读**：
 * 部分电视固件 / 精简 ROM 把 `logcat` 二进制裁掉了，`ProcessBuilder` 直接失败；
 * 这时唯一还能留下的现场，就是我们自己在代码里主动记的事件。
 *
 * 所以这里刻意只记「跨机器对比时真正有用」的东西：启动、源加载、播放失败、
 * 网络自检结论、导出动作本身。**不记**按键、翻页这类噪音。
 *
 * ## 边界
 * - 有上限（[CAPACITY] 条，每条截断到 [MAX_LEN] 字符），长期运行不会吃内存；
 * - 只在内存里，进程结束即消失（崩溃现场由 [CrashGuard] 单独落盘）；
 * - 写日志本身不能抛异常，任何一条失败都静默。
 */
object DiagLog {

    private const val CAPACITY = 2000
    private const val MAX_LEN = 300
    private const val TAG = "DiagLog"

    private val buffer = ArrayDeque<String>(CAPACITY)
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun event(tag: String, message: String) = append("I", tag, message, null, true)

    @Synchronized
    fun warn(tag: String, message: String) = append("W", tag, message, null, true)

    @Synchronized
    fun error(tag: String, message: String, error: Throwable? = null) =
        append("E", tag, message, error, true)

    /** 给 [LogFacade] 用：把系统 Log 的 (级别, tag, 正文, 异常) 原样收进缓冲。 */
    @Synchronized
    fun record(level: String, tag: String, message: String, error: Throwable? = null) =
        append(level, tag, message, error, false)

    private fun append(
        level: String,
        tag: String,
        message: String,
        error: Throwable?,
        echoLogcat: Boolean,
    ) {
        runCatching {
            val one = buildString {
                append(stamp.format(Date()))
                append(' ').append(level).append('/').append(tag).append(": ")
                append(message.take(MAX_LEN))
                error?.let {
                    append(" | ").append(it.javaClass.simpleName).append(": ")
                    append(it.message.orEmpty().take(160))
                    // 只带第一帧调用点：完整堆栈在 logcat / 崩溃文件里，这里只要"谁抛的"
                    it.stackTrace.firstOrNull()?.let { f ->
                        append(" @").append(f.fileName).append(':').append(f.lineNumber)
                    }
                }
            }
            // LogFacade 进来的已经写进 logcat 了，别重复刷两遍
            if (echoLogcat) {
                if (level == "E") Log.e(TAG, one) else Log.i(TAG, one)
            }
            synchronized(buffer) {
                if (buffer.size >= CAPACITY) buffer.removeFirst()
                buffer.addLast(one)
            }
        }
    }

    /** 按时间顺序返回快照（导出时调用）。 */
    fun snapshot(): List<String> = synchronized(buffer) { buffer.toList() }

    fun clear() = synchronized(buffer) { buffer.clear() }
}
