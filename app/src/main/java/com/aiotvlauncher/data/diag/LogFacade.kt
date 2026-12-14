package com.aiotvlauncher.data.diag

import android.util.Log

/**
 * 与 `android.util.Log` **同名同形**的门面，用来把应用自己的日志同时送进两个地方：
 *
 *  1. logcat（行为完全不变，adb / 现有排查方式照旧）；
 *  2. [DiagLog] 的内存缓冲 —— 诊断日志导出的 `[2] 关键事件` 段。
 *
 * ## 为什么必须这么做
 * Android 从 4.1 起就把 READ_LOGS 收成 signature|privileged 权限，
 * 普通应用读不到 logcat。部分固件（实测 OPPO A77 / Android 7.1）更干脆：
 * `logcat -d --pid=<自己>` 能启动、退出码 0，但**一行都不返回**。
 * 这种机器上，导出的日志里如果只有"读不到 logcat"就完全没用了。
 *
 * 与其去改几百处 `Log.w(...)` / `Log.i(...)` 调用，这里提供一个签名兼容的
 * `object`，各文件只要把 import 改成 `...LogFacade as Log`，
 * 原有代码一行都不用动，日志就自动进缓冲。
 *
 * ## 注意
 * - 只接管**本工程源码**的日志；OkHttp / media3 等三方库仍只写 logcat。
 * - v/d 不进缓冲（量太大、价值低），i/w/e/wtf 才记。
 * - 这里自己必须继续用系统 Log，否则会无限递归。
 */
object LogFacade {

    const val VERBOSE = Log.VERBOSE
    const val DEBUG = Log.DEBUG
    const val INFO = Log.INFO
    const val WARN = Log.WARN
    const val ERROR = Log.ERROR
    const val ASSERT = Log.ASSERT

    fun v(tag: String, msg: String): Int = Log.v(tag, msg)
    fun v(tag: String, msg: String, tr: Throwable?): Int = Log.v(tag, msg, tr)

    fun d(tag: String, msg: String): Int = Log.d(tag, msg)
    fun d(tag: String, msg: String, tr: Throwable?): Int = Log.d(tag, msg, tr)

    fun i(tag: String, msg: String): Int =
        Log.i(tag, msg).also { DiagLog.record("I", tag, msg) }

    fun i(tag: String, msg: String, tr: Throwable?): Int =
        Log.i(tag, msg, tr).also { DiagLog.record("I", tag, msg, tr) }

    fun w(tag: String, msg: String): Int =
        Log.w(tag, msg).also { DiagLog.record("W", tag, msg) }

    fun w(tag: String, msg: String, tr: Throwable?): Int =
        Log.w(tag, msg, tr).also { DiagLog.record("W", tag, msg, tr) }

    fun e(tag: String, msg: String): Int =
        Log.e(tag, msg).also { DiagLog.record("E", tag, msg) }

    fun e(tag: String, msg: String, tr: Throwable?): Int =
        Log.e(tag, msg, tr).also { DiagLog.record("E", tag, msg, tr) }

    fun wtf(tag: String, msg: String): Int =
        Log.wtf(tag, msg).also { DiagLog.record("E", tag, "WTF: $msg") }

    fun wtf(tag: String, msg: String, tr: Throwable?): Int =
        Log.wtf(tag, msg, tr).also { DiagLog.record("E", tag, "WTF: $msg", tr) }

    fun println(priority: Int, tag: String, msg: String): Int =
        Log.println(priority, tag, msg).also {
            if (priority >= INFO) DiagLog.record("I", tag, msg)
        }

    fun isLoggable(tag: String, level: Int): Boolean = Log.isLoggable(tag, level)

    fun getStackTraceString(tr: Throwable?): String = Log.getStackTraceString(tr)
}
