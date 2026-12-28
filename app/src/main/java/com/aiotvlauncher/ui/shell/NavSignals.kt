package com.aiotvlauncher.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * 各页面把自己的「核心消费状态」上报给外壳。
 *
 * 为什么用全局单例而不是回调：页面可能在 Crossfade 里被销毁/重建，回调容易丢；
 * 而外壳只需要在每帧读一次布尔值。页面离开时在 `onDispose` 里复位，
 * 外壳切 Tab 时也会强制复位（双保险），保证不会因为某个页面忘了清理而
 * 让导航栏一直藏着。
 */
object NavSignals {

    /**
     * 阅读页正处于「正文阅读」状态：
     * 已经打开某一章，且正文/漫画页**加载成功**。
     *
     * 详情页（选章）不算 —— 那一层还需要导航和返回；加载失败也不算，
     * 否则用户会被困在一个没有导航的错误页里。
     */
    var readerReading by mutableStateOf(false)
        private set

    fun updateReaderReading(value: Boolean) {
        readerReading = value
    }

    /**
     * 影视首页（海报墙）已经向下滚出一屏以上：导航栏应保持收起。
     *
     * 这是"滚动驱动"的沉浸态，和设置里那个「自动隐藏」是两套东西：
     * - 那个只在应用页按空闲时间收放；
     * - 这个是海报墙自己的浏览手势：往下看片就收，滚回顶部才放出来。
     *
     * 由 [com.aiotvlauncher.feature.media.HomeScreen] 上报，外壳在 holds 里读它。
     */
    var mediaScrolled by mutableStateOf(false)
        private set

    fun updateMediaScrolled(value: Boolean) {
        if (mediaScrolled != value) mediaScrolled = value
    }

    /**
     * 页面内的**全屏覆盖层**（选线路、选集、评论、登录、源设置…）。
     *
     * 外壳的 Tab 栏是浮在内容之上画的，覆盖层在内容里画，于是导航会压住覆盖层
     * （4.9 截图里"选择播放线路"的标题被 Tab 文字盖住就是这个原因）。
     * 覆盖层打开时上报一个 reason，外壳据此把 Tab 栏收起。
     *
     * 用集合而不是布尔：可能同时开两层（选集套线路），谁先关都不该把导航提前放出来。
     */
    private var overlays by mutableStateOf<Set<String>>(emptySet())
    val overlayOpen: Boolean get() = overlays.isNotEmpty()

    fun setOverlay(reason: String, open: Boolean) {
        overlays = if (open) overlays + reason else overlays - reason
    }

    /**
     * 当前内容页主焦点目标（如影片详情页的「播放」按钮）：
     * 当焦点停在顶部导航栏按 ↓ 时，若几何 2D 寻焦失败（例如预告下移模式将按钮推到屏幕下方靠左，
     * 与右上角顶栏胶囊横纵向均错开），外壳通过此入口直接把焦点精准送回内容区，防止卡死在顶栏。
     */
    @Volatile
    private var contentFocus: FocusRequester? = null
    private var viewContentFocus: (() -> Boolean)? = null

    fun registerContentFocus(requester: FocusRequester) {
        contentFocus = requester
    }

    fun unregisterContentFocus(requester: FocusRequester) {
        if (contentFocus === requester) contentFocus = null
    }

    fun registerViewContentFocus(handler: () -> Boolean) {
        viewContentFocus = handler
    }

    fun unregisterViewContentFocus(handler: () -> Boolean) {
        if (viewContentFocus === handler) viewContentFocus = null
    }

    fun requestContentFocus(): Boolean {
        val viewHandler = viewContentFocus
        if (viewHandler != null && runCatching { viewHandler() }.getOrDefault(false)) {
            return true
        }
        val target = contentFocus ?: return false
        return runCatching { target.requestFocus(); true }.getOrDefault(false)
    }

    fun reset() {
        readerReading = false
        mediaScrolled = false
        overlays = emptySet()
    }
}
