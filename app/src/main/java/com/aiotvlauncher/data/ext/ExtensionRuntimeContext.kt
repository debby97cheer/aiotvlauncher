package com.aiotvlauncher.data.ext

import android.content.Context

/**
 * 宿主 ABI 里那些"需要一个 Context 但签名里没有"的地方（如
 * `ConfigurableAnimeSource.sourcePreferences`）从这里取。
 *
 * 单独放一个对象而不是把 Context 塞进 ABI 包，是为了让 `eu.kanade.*` 那批
 * 纯 ABI 类不依赖本工程的其它模块。
 */
object ExtensionRuntimeContext {
    @Volatile
    var context: Context? = null
        private set

    fun attach(ctx: Context) {
        context = ctx.applicationContext
    }
}
