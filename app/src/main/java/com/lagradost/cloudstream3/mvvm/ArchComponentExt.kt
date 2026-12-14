package com.lagradost.cloudstream3.mvvm

import com.aiotvlauncher.data.diag.LogFacade as Log

/** 扩展里 `logError(e)` 做兜底日志，签名 (Throwable)V。 */
fun logError(t: Throwable) {
    Log.w("CloudStreamExt", "扩展内部报错", t)
}

fun logError(t: Throwable, message: String) {
    Log.w("CloudStreamExt", message, t)
}

inline fun <T> safe(fn: () -> T): T? = runCatching(fn).onFailure { logError(it) }.getOrNull()

/**
 * 扩展用它包一层网络调用：失败返回 null，不抛。
 *
 * **必须打日志**：以前是 `runCatching{}.getOrNull()`，扩展内部任何异常都被无声吞掉，
 * 表现成「loadLinks 返回 true、线路 0 条」却查不到原因（Anichi 就卡在这里）。
 * 上游 `safeApiCall` 也会写日志，这里只是把行为对齐。
 */
suspend fun <T> safeApiCall(call: suspend () -> T?): T? =
    runCatching { call() }
        .onFailure { logError(it, "扩展 safeApiCall 失败") }
        .getOrNull()
