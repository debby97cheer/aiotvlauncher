package com.aiotvlauncher.data.providers

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 开源空壳版不内置任何直播源地址，所有 M3U / TXT 直播源均由用户自行添加。
 */
object BuiltinLiveSources {

    data class Entry(val name: String, val url: String, val category: String)

    const val CAT_IPV4 = "纯 IPv4"
    const val CAT_IPV6 = "纯 IPv6"
    const val CAT_MIXED = "IPv4 + IPv6"
    const val CAT_OVERSEA = "海外"
    const val CAT_OTHER = "其他"

    val all: List<Entry> = emptyList()

    var enabled by mutableStateOf<Set<String>>(emptySet())
        private set

    var revision by mutableStateOf(0)
        private set

    fun init(context: Context) {
        enabled = emptySet()
    }

    fun isOn(url: String): Boolean = false

    fun toggle(context: Context, url: String) = Unit

    fun setAll(context: Context, on: Boolean) = Unit

    fun resetToDefault(context: Context) {
        enabled = emptySet()
        revision++
    }

    fun active(): List<Entry> = emptyList()

    fun activeEntries(): List<Entry> = emptyList()
}
