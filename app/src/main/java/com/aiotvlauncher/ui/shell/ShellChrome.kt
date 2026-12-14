package com.aiotvlauncher.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 顶栏（导航）的显隐状态。
 *
 * v3.0 起改成「按内容消费状态动态隐藏」：谁在消费内容（播视频、放音乐、看正文），
 * 谁就**声明一个 hold**；hold 全部释放后导航自动回来。之前的做法是各页面直接
 * `hide()/show()`，页面一多就互相打架 —— 音乐页把导航藏了、切到设置页没人恢复，
 * 或者从详情页返回后导航还压在上面。集中到一个「占位集合」后，这类残留不可能发生：
 *
 * - 每个 hold 有唯一 reason（"player" / "music" / "reader" / "modal"），重复声明幂等；
 * - 每次由 [apply] **整体替换**期望集合，不做增量加减，因此页面切换时旧 hold
 *   会自然消失，不需要每个页面记得清理；
 * - `summon=true` 的 hold（音乐播放）允许用 ↑ 临时唤出导航 —— 否则一边听歌一边
 *   就再也切不了 Tab；其余 hold（播放器/阅读正文）禁止唤出，因为方向键另有用途。
 */
object ShellChrome {

    /** reason -> 是否允许按 ↑ 临时唤出。 */
    private var holds by mutableStateOf<Map<String, Boolean>>(emptyMap())

    var topBarVisible by mutableStateOf(true)
        private set

    /** 只要有一个「禁止唤出」的 hold，↑ 就不生效。 */
    var autoShowEnabled by mutableStateOf(true)
        private set

    /** 每次「唤出」自增，供 UI 触发一次 focusRequester 请求（状态相等不会重复触发）。 */
    var showTick by mutableIntStateOf(0)
        private set

    /** 当前被哪些原因占着（调试/测试用）。 */
    val heldReasons: Set<String> get() = holds.keys

    /** 是否因为内容消费而隐藏（区别于用户手动按 ↓ 收起）。 */
    val hiddenByContent: Boolean get() = holds.isNotEmpty()

    /**
     * 整体替换 hold 集合。**这是唯一推荐的入口**：每次状态变化时算出「现在应该是
     * 哪些 hold」，交给它比对即可，不需要关心上一次是什么。
     */
    fun apply(desired: Map<String, Boolean>) {
        if (desired == holds) return
        holds = desired
        autoShowEnabled = desired.values.none { !it }
        if (desired.isEmpty()) {
            // 内容消费结束 → 恢复显示。用户手动收起的场景不会走到这里：
            // 那时 desired 也是空，但因为与上次相同会提前 return。
            if (!topBarVisible) {
                topBarVisible = true
                showTick++
            }
        } else if (topBarVisible) {
            topBarVisible = false
        }
    }

    /** 释放所有 hold 并恢复导航（切后台 / 回前台 / 退出沉浸）。 */
    fun clear() = apply(emptyMap())

    fun show() {
        if (!autoShowEnabled) return
        if (!topBarVisible) {
            topBarVisible = true
            showTick++
        }
    }

    fun hide() {
        if (topBarVisible) topBarVisible = false
    }

    fun setVisible(visible: Boolean) {
        if (visible) show() else hide()
    }

    // ── 兼容旧调用点（v2.x 的 enter/release）。新代码请用 apply。──

    fun enterImmersive() = apply(holds + ("legacy" to false))

    fun releaseImmersive() {
        apply(holds - "legacy")
    }

    fun dismiss() {
        hide()
    }
}
