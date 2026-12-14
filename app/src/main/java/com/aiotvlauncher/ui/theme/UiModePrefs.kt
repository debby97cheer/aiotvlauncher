package com.aiotvlauncher.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 用户在「设置 → 界面模式」里选的界面档位。
 *
 * - [AUTO]：默认值，完全沿用 5.7.14 的行为（按 screenWidthDp < 600 自动分档）。
 *   升级用户不会有任何感知变化。
 * - [PHONE] / [TV]：手动强制。用于两种 AUTO 判错的场景：
 *   ① 手机横屏 / 平板 / 折叠屏展开，宽度超过 600dp 却被当成电视，留白和列数过大；
 *   ② 电视接了小尺寸显示器或开了分屏，宽度掉到 600dp 以下被当成手机。
 *
 * 这一档只控制**布局**（留白、列数、导航形态、弹窗密度），不改变内容源与功能权限。
 */
enum class UiMode(val label: String, val hint: String) {
    AUTO(
        "自动（按屏幕宽度）",
        "窄于 600dp 用手机布局，否则用电视布局。绝大多数设备保持这一项即可。",
    ),
    PHONE(
        "手机界面",
        "强制窄屏布局：16dp 留白、2–3 列海报、顶部横滑页签、顶栏 3 个标签 + 更多。",
    ),
    TV(
        "电视界面",
        "强制宽屏布局：52dp 留白、5–7 列海报、设置页左侧双栏、顶栏铺开全部标签。",
    ),
}

/**
 * 单一状态源：Compose 读 [mode] 会自动重组，非 Compose 侧（方向锁）读 [current]。
 *
 * 落盘用独立的小 preferences 文件，不和订阅、代理、门控混在一起，
 * 也方便以后「恢复默认」时只清这一个键。
 */
object UiModePrefs {

    private const val PREF = "nexttv_ui"
    private const val KEY_MODE = "ui_mode"

    var mode by mutableStateOf(UiMode.AUTO)
        private set

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        if (loaded) return
        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
        }.getOrNull()
        mode = UiMode.entries.firstOrNull { it.name == raw } ?: UiMode.AUTO
        loaded = true
    }

    fun set(context: Context, value: UiMode) {
        mode = value
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, value.name).apply()
        }
        // 立刻应用方向，不等下次启动：用户在设置页点一下就能看到横/竖屏行为变化。
        applyOrientation(context)
    }

    /** 给 MainActivity 的方向策略用（不在 Compose 里读，语义更清楚）。 */
    val current: UiMode get() = mode

    // ── 方向策略 ────────────────────────────────────────────────────────
    //
    // 清单写死 landscape。运行时 `requestedOrientation` 优先级更高，所以这里统一算出
    // 该设成什么，MainActivity 启动与设置页切换共用同一份规则，不会出现"重启后又变回去"。
    //
    //  AUTO  → 电视/盒子锁横屏（与清单一致），手机跟随系统
    //  TV    → 明确锁横屏（手机上模拟电视就该横着用）
    //  PHONE → 跟随系统方向（电视没有传感器，仍会保持横屏，只是不再强制）
    fun orientationFor(context: Context, forcePhone: Boolean = false): Int {
        if (forcePhone) return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val pm = context.applicationContext.packageManager
        val isTv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        return when (mode) {
            UiMode.TV -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            UiMode.PHONE -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            UiMode.AUTO -> if (isTv) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** Compose 侧传进来的可能是 ContextWrapper，往上找到真正的 Activity。 */
    fun applyOrientation(context: Context) {
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull() ?: return
        runCatching { activity.requestedOrientation = orientationFor(activity) }
    }
}
