package com.lagradost.api

/**
 * 扩展里的日志入口（`com.lagradost.api.Log`）。
 *
 * 它**不是** `android.util.Log`：扩展 import 的是这个对象。
 * 类不存在时，几乎所有扩展在第一个 `Log.d(...)` 就 `NoClassDefFoundError`，
 * 而这个错误常被扩展自己的 try/catch 吞掉，表现成"搜索 0 条"。
 */
object Log {
    fun d(tag: String?, message: String?) {
        com.aiotvlauncher.data.diag.LogFacade.d(tag ?: "CS3", message.orEmpty())
    }

    fun e(tag: String?, message: String?) {
        com.aiotvlauncher.data.diag.LogFacade.e(tag ?: "CS3", message.orEmpty())
    }

    fun w(tag: String?, message: String?) {
        com.aiotvlauncher.data.diag.LogFacade.w(tag ?: "CS3", message.orEmpty())
    }

    fun i(tag: String?, message: String?) {
        com.aiotvlauncher.data.diag.LogFacade.i(tag ?: "CS3", message.orEmpty())
    }
}
