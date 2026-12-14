package com.aiotvlauncher.data.gate

import android.content.Context

/**
 * 开源空壳版不再包含任何隐藏高级功能或秘籍解锁。
 *
 * 所有内容源配置入口（TVBox 订阅 / 直播源 / 书源 / 音乐源 / 扩展插件 / WeBox 脚本）均默认向用户开放、
 * 初始为空壳，由用户自行按需添加；不内置任何第三方资源或 NSFW 开关。
 */
object HiddenGate {

    enum class Dir { UP, DOWN, LEFT, RIGHT }

    /** 开源版无隐藏门控，所有用户自定义配置入口直接可用。 */
    val unlocked: Boolean = true

    val progress: Int = 0

    /** 开源版永久关闭 NSFW 开关。 */
    val showNsfwToggle: Boolean = false

    fun init(context: Context) = Unit

    fun feed(dir: Dir): Boolean = false

    fun applyUnlocked(value: Boolean) = Unit

    fun lock() = Unit
}
