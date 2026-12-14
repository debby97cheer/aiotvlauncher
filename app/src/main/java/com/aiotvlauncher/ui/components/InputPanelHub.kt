package com.aiotvlauncher.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 输入浮层的全局可见性。
 *
 * 为什么需要它：输入浮层画在各 Tab 内容里，而顶栏是 App 级后绘制的，
 * 浮层顶部一旦超屏就会被 Tab 胶囊压住（「手机输入」和「设置」叠在一起）。
 * 让浮层在打开时把状态登记到这里，App 壳层据此收起顶栏，从根上避免重叠。
 */
object InputPanelHub {
    var visible by mutableStateOf(false)
        private set

    /** 打开中的浮层数量：设置页可能同时有对话框和浮层，用计数避免互相踩。 */
    private var openCount by mutableIntStateOf(0)

    fun open() {
        openCount++
        visible = true
    }

    fun close() {
        openCount = (openCount - 1).coerceAtLeast(0)
        visible = openCount > 0
    }
}
