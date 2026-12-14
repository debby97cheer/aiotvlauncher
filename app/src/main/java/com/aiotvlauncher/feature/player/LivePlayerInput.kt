package com.aiotvlauncher.feature.player

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key

/**
 * 直播播放器按键与触屏上下滑换台规则（纯函数，便于单元测试核验电视遥控器与触屏交互）。
 */
internal object LivePlayerInput {

    enum class KeyAction {
        PREV_CHANNEL,
        NEXT_CHANNEL,
        OPEN_CONTROLS_ROW,
        OPEN_CHANNEL_LIST,
        OPEN_LINE_PICKER,
        NONE,
    }

    /**
     * 直播模式（未聚焦底部按钮行时）遥控器按键映射：
     * - `↑` / `CH-` / `PageUp` → 上一台；
     * - `↓` / `CH+` / `PageDown` → 下一台；
     * - `OK` / `Enter` → 唤出底栏并直接聚焦按钮行；
     * - `菜单` / `←` → 打开左侧频道列表；
     * - `→` → 打开切换线路（单线时回退频道列表）。
     */
    fun resolveKeyAction(key: Key, nativeKeyCode: Int): KeyAction = when {
        key == Key.DirectionUp ||
            nativeKeyCode == KeyEvent.KEYCODE_CHANNEL_DOWN ||
            nativeKeyCode == KeyEvent.KEYCODE_PAGE_UP -> KeyAction.PREV_CHANNEL

        key == Key.DirectionDown ||
            nativeKeyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
            nativeKeyCode == KeyEvent.KEYCODE_PAGE_DOWN -> KeyAction.NEXT_CHANNEL

        key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter ->
            KeyAction.OPEN_CONTROLS_ROW

        key == Key.Menu || key == Key.DirectionLeft -> KeyAction.OPEN_CHANNEL_LIST

        key == Key.DirectionRight -> KeyAction.OPEN_LINE_PICKER

        else -> KeyAction.NONE
    }

    /**
     * 直播触屏垂直滑动换台判定：
     * - 向上滑动超过阈值（`dy <= -thresholdPx`）→ 下一台（`+1`）；
     * - 向下滑动超过阈值（`dy >= thresholdPx`）→ 上一台（`-1`）；
     * - 未达阈值 → `0`（不换台）。
     */
    fun resolveSwipeDelta(dy: Float, thresholdPx: Float): Int = when {
        dy <= -thresholdPx -> 1
        dy >= thresholdPx -> -1
        else -> 0
    }
}
