package com.lagradost.cloudstream3.plugins

import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.ExtractorApi

/**
 * 官方 .cs3 的插件基类（`class XxxPlugin : CloudstreamPlugin()`）。
 *
 * 扩展只会 override `load`、`registerMainAPI`、`registerExtractorAPI`，
 * 所以这三个必须是 **open**（有扩展实测 override 了 registerMainAPI，
 * 如果这里声明成 final，它在类加载阶段就 IncompatibleClassChangeError）。
 */
abstract class CloudstreamPlugin {
    abstract fun load(context: Context)

    open fun registerMainAPI(api: MainAPI) = Unit

    open fun registerExtractorAPI(api: ExtractorApi) = Unit

    open fun beforeUnload() = Unit
}
