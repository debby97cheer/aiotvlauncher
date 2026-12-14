package com.aiotvlauncher.data.reader

import android.content.Context

/** 开源空壳版不随包内置任何 Legado 书源，用户可自由导入本地 TXT/EPUB/CBZ 或自定义书源 JSON。 */
object BuiltinSources {

    data class Bundle(val asset: String, val label: String)

    val bundles: List<Bundle> = emptyList()

    fun ensureImported(context: Context): Int = 0

    fun bundledKeys(context: Context): Set<String> = emptySet()

    fun importAll(context: Context): Int = 0
}
