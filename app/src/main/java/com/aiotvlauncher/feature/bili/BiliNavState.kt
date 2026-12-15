package com.aiotvlauncher.feature.bili

/**
 * B 站 Tab 内部返回栈与列表锚点记录：
 * - 从首页/直播/我的/搜索/动态/收藏夹打开视频（进详情或直接起播）时，记录来源页与点开的视频键；
 * - 返回时弹回来源页而非一律硬跳首页，并交由对应列表把滚动位置与遥控器焦点还原到原视频卡片。
 */
internal class BiliReturnStack(private val maxDepth: Int = 16) {
    private val backStack = ArrayDeque<BiliRoute>()
    private val anchors = LinkedHashMap<BiliRoute, String>()

    val depth: Int get() = backStack.size

    fun recordAnchor(route: BiliRoute, key: String) {
        if (key.isNotBlank()) {
            anchors[route] = key
        }
    }

    fun clearAnchor(route: BiliRoute) {
        anchors.remove(route)
    }

    fun anchorFor(route: BiliRoute): String? = anchors[route]

    fun push(from: BiliRoute, anchorKey: String? = null) {
        if (!anchorKey.isNullOrBlank()) {
            anchors[from] = anchorKey
        }
        backStack.addLast(from)
        while (backStack.size > maxDepth) {
            backStack.removeFirst()
        }
    }

    fun popOrHome(): BiliRoute = backStack.removeLastOrNull() ?: BiliRoute.Home

    fun clearStack() {
        backStack.clear()
    }
}
