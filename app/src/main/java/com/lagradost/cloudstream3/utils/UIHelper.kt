package com.lagradost.cloudstream3.utils

/**
 * 上游的 UI 小工具集合。扩展偶用它算 dp、改背景色；
 * 这里只保留"能被解析"的最小集合（我们的界面是 Compose，没法被它改）。
 */
object UIHelper {
    fun dpToPx(context: android.content.Context, dp: Float): Int =
        (dp * context.resources.displayMetrics.density).toInt()

    fun pxToDp(context: android.content.Context, px: Float): Float =
        px / context.resources.displayMetrics.density

    fun getResourceId(context: android.content.Context, name: String, type: String = "drawable"): Int =
        context.resources.getIdentifier(name, type, context.packageName)
}
