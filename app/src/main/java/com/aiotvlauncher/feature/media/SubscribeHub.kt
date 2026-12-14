package com.aiotvlauncher.feature.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 订阅面板的开关放在 App 级：影视页和设置页都能唤起同一个面板。
 */
object SubscribeHub {
    var visible by mutableStateOf(false)
        private set

    /** 打开订阅面板时是否直接展开「添加订阅」输入（排障/自动化用）。 */
    var addOnOpen by mutableStateOf(false)
        private set

    fun open(add: Boolean = false) {
        addOnOpen = add
        visible = true
    }

    fun consumeAdd() {
        addOnOpen = false
    }

    fun close() {
        visible = false
        addOnOpen = false
    }
}
