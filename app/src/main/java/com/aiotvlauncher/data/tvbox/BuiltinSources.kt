package com.aiotvlauncher.data.tvbox

/**
 * 开源空壳版不内置任何第三方采集站或社区订阅仓。
 * 所有影视源均由用户在「设置 → 影视与片源 → 影视源」中自行添加。
 */
object BuiltinSources {

    const val LABEL = "未添加订阅"

    val sites: List<TvBoxSite> = emptyList()

    fun config(): TvBoxConfig = TvBoxConfig(
        spider = null,
        wallpaper = null,
        logo = null,
        sites = emptyList(),
        parses = emptyList(),
        lives = emptyList(),
        flags = emptyList(),
        ads = emptyList(),
    )

    data class Preset(
        val name: String,
        val url: String,
        val sites: Int,
        val note: String = "",
    )

    val presets: List<Preset> = emptyList()
}
