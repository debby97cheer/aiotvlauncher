package com.lagradost.cloudstream3.plugins

/**
 * 插件入口基类。扩展的 `recloudstream.XxxPlugin : BasePlugin()` 在 `load()` 里
 * 注册各个 MainAPI；我们直接实例化 MainAPI 子类，所以 `load()` 不强制调用，
 * 但类必须存在且可实例化（否则插件类加载就崩）。
 */
abstract class BasePlugin {
    open var name: String = ""
    open var description: String = ""
    open var authors: List<String> = emptyList()
    open var version: Int = 1
    open var tvTypes: List<String> = emptyList()
    open var language: String = "en"

    abstract fun load()
}
