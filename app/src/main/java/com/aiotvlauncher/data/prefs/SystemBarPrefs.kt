package com.aiotvlauncher.data.prefs

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 系统状态栏 / 导航栏的显示策略。
 *
 * 电视盒子（N1）通常由系统自己把状态栏收掉，而手机/平板装了本应用之后，
 * 系统状态栏会一直挂在顶部，画面被挤在中间，看起来「不能全屏」。
 * 这里做成一个可随时改回的设置项：**只影响本应用自己的窗口**，不改系统设置、
 * 不用 root、不写全局 `policy_control`，关掉开关即刻恢复原状。
 *
 * 三档而不是简单的开/关：只隐藏状态栏最稳妥（保留手势条与返回能力），
 * 全屏沉浸则把状态栏和导航栏一起收掉、内容铺满整块屏。用户按自己的设备选。
 */
object SystemBarPrefs {

    enum class Mode(val label: String, val hint: String) {
        /** 保持系统默认：状态栏与导航栏都显示，老设备行为完全不变。 */
        SHOW(
            "显示系统栏",
            "保持系统默认。状态栏与导航栏都显示，内容不铺到系统栏下方。",
        ),

        /** 只收掉顶部状态栏，底部手势条/导航键保留，返回操作不受影响。 */
        HIDE_STATUS(
            "隐藏状态栏",
            "只收掉顶部状态栏，底部导航仍保留。适合只想去掉时间/电量那条黑边的设备。",
        ),

        /** 状态栏 + 导航栏一起收掉，内容铺满全屏；从屏幕边缘滑动可临时唤出系统栏。 */
        IMMERSIVE(
            "全屏沉浸",
            "状态栏与导航栏都隐藏，画面铺满整块屏。从屏幕边缘滑动可临时唤出系统栏。",
        ),
        ;

        fun next(): Mode = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): Mode = entries.firstOrNull { it.name == raw } ?: SHOW
        }
    }

    private const val PREF = "nexttv_system_bars"
    private const val KEY = "mode"
    private const val KEY_WALLPAPER_PASSTHROUGH = "system_wallpaper_passthrough_v2"
    private const val KEY_SHOW_BATTERY = "show_battery_badge"

    /** 当前档位。用 Compose state 承载，设置页点一下立即驱动窗口重设。 */
    var mode by mutableStateOf(Mode.SHOW)
        private set

    /**
     * 真·系统壁纸透底开关（默认关闭）：
     * 默认由应用层直接渲染壁纸以确保切换壁纸时即时显示不闪黑；
     * 若需透出系统底层 ImageWallpaper（例如配合特定系统手势动画），可手动开启。
     */
    var wallpaperPassthrough by mutableStateOf(false)
        private set

    /** 右上角状态胶囊是否显示电量徽章（默认开启）。 */
    var showBattery by mutableStateOf(true)
        private set

    private var loaded = false

    /** 必须在主 Activity 的窗口初始化之前读回来，否则重启后又显示系统栏。 */
    fun init(context: Context) {
        if (loaded) return
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        mode = Mode.of(sp.getString(KEY, null))
        wallpaperPassthrough = sp.getBoolean(KEY_WALLPAPER_PASSTHROUGH, false)
        showBattery = sp.getBoolean(KEY_SHOW_BATTERY, true)
        app.orchard.tv.wallpaper.Wallpapers.systemWallpaperPassthrough = wallpaperPassthrough
        app.orchard.tv.wallpaper.Wallpapers.showBatteryBadge = showBattery
        loaded = true
    }

    fun set(context: Context, value: Mode) {
        mode = value
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, value.name)
            .apply()
    }

    fun setWallpaperPassthrough(context: Context, enabled: Boolean) {
        wallpaperPassthrough = enabled
        app.orchard.tv.wallpaper.Wallpapers.systemWallpaperPassthrough = enabled
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WALLPAPER_PASSTHROUGH, enabled)
            .apply()
        if (enabled) {
            app.orchard.tv.wallpaper.Wallpapers.syncCurrentToSystem()
        }
    }

    fun setShowBattery(context: Context, enabled: Boolean) {
        showBattery = enabled
        app.orchard.tv.wallpaper.Wallpapers.showBatteryBadge = enabled
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_BATTERY, enabled)
            .apply()
    }
}
