package com.aiotvlauncher.ui.shell

import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.aiotvlauncher.data.prefs.SystemBarPrefs

/**
 * 把 [SystemBarPrefs.Mode] 落到**本应用这一个窗口**上。
 *
 * 为什么全走 AndroidX Compat：平板可能是 API 35+（`systemUiVisibility` 已被彻底忽略），
 * 盒子可能是 API 28（还没有 `WindowInsetsController`）。`WindowInsetsControllerCompat`
 * 在高版本用平台实现、低版本回落到 `View.setSystemUiVisibility`，一套代码覆盖两端。
 *
 * 不做的事：不改系统全局设置、不用 `policy_control`、不申请 root、不动其它应用的窗口。
 * 关掉开关或把档位切回「显示系统栏」就完全恢复。
 */
object SystemBars {

    fun apply(window: Window, mode: SystemBarPrefs.Mode) {
        val decor = window.decorView
        val controller = WindowCompat.getInsetsController(window, decor)

        when (mode) {
            SystemBarPrefs.Mode.SHOW -> {
                // 内容回到系统栏内侧，两个栏都显示 —— 与出厂行为一致。
                WindowCompat.setDecorFitsSystemWindows(window, true)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                controller.show(WindowInsetsCompat.Type.systemBars())
            }

            SystemBarPrefs.Mode.HIDE_STATUS -> {
                // 只收状态栏。decor 仍 fits：底部导航保留，内容不会被导航栏盖住。
                // 状态栏的 insets 归零后，系统会把内容区自然顶上去，不留黑边。
                WindowCompat.setDecorFitsSystemWindows(window, true)
                // 下拉通知栏把状态栏临时唤出后，系统要能自己再收回去，
                // 否则「隐藏状态栏」用着用着就变回常驻了。
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.show(WindowInsetsCompat.Type.navigationBars())
                controller.hide(WindowInsetsCompat.Type.statusBars())
            }

            SystemBarPrefs.Mode.IMMERSIVE -> {
                // 两个栏都收掉，同时允许内容绘制到原本的系统栏区域，画面才真正铺满。
                // transient 行为 = 用户从边缘滑动时系统栏临时出现，松手后自动再隐藏，
                // 不会把返回 / Home 操作锁死（这点和旧 IMMERSIVE_STICKY 等价）。
                WindowCompat.setDecorFitsSystemWindows(window, false)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}
