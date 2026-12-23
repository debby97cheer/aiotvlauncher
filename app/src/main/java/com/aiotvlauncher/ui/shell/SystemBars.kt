package com.aiotvlauncher.ui.shell

import android.graphics.Color
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.aiotvlauncher.data.prefs.SystemBarPrefs

/**
 * 把 [SystemBarPrefs.Mode] 落到**本应用这一个窗口**上。
 *
 * 统一启用标准 Edge-to-Edge（`setDecorFitsSystemWindows(false)` + 透明状态栏/导航栏 + 关闭对比度黑底），
 * 彻底消除 Android 14 底部 48px 纯黑导航栏背景，同时保留系统全面屏手势栏灵敏度。
 */
object SystemBars {

    fun apply(window: Window, mode: SystemBarPrefs.Mode) {
        val decor = window.decorView
        val controller = WindowCompat.getInsetsController(window, decor)

        // 全档位启用 Edge-to-Edge 全屏透明导航栏，消除底部黑条且不破坏 QuickStep 手势
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        when (mode) {
            SystemBarPrefs.Mode.SHOW -> {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                controller.show(WindowInsetsCompat.Type.systemBars())
            }

            SystemBarPrefs.Mode.HIDE_STATUS -> {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.show(WindowInsetsCompat.Type.navigationBars())
                controller.hide(WindowInsetsCompat.Type.statusBars())
            }

            SystemBarPrefs.Mode.IMMERSIVE -> {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}
