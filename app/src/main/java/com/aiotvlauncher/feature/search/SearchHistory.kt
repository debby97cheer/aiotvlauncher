package com.aiotvlauncher.feature.search

import android.content.Context

/** 搜索历史：最多留 8 条，最近搜的在最前。 */
object SearchHistory {

    private const val PREF = "nexttv_search"
    private const val KEY = "history"
    private const val LIMIT = 8

    fun load(context: Context): List<String> =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY, "")
            .orEmpty()
            .split("|")
            .filter { it.isNotBlank() }

    fun add(context: Context, keyword: String): List<String> {
        val cleaned = keyword.trim()
        if (cleaned.isBlank()) return load(context)
        val next = (listOf(cleaned) + load(context).filter { it != cleaned }).take(LIMIT)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY, next.joinToString("|")).apply()
        return next
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
