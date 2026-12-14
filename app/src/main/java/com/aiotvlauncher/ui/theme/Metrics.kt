package com.aiotvlauncher.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.content.pm.PackageManager

/**
 * 屏幕尺寸分档（手机 / 电视共用一套布局代码）。
 *
 * ## 为什么需要
 *
 * 这原本是一个纯电视应用：所有留白都按 1080p 写的（左右各 52dp、顶栏从 y=24 起、
 * 海报墙一屏 5 列）。装到手机上（宽度 360–430dp）后，52dp 的左右留白就吃掉四分之一
 * 宽度，5 列海报每张只剩 50dp，颗粒感和触摸热区都不达标。
 *
 * 这里只做**一件事**：把「这块屏幕是不是窄屏」变成一个可读的布尔，
 * 各页按它切换留白与列数。不做完整的响应式框架 —— 电视端才是主场景，
 * 手机端要的是"能正常看、能点得到"，而不是另一套设计。
 *
 * 阈值取 600dp：Material 的 compact/medium 分界，也是"手机竖屏"与
 * "电视/横屏平板"的实际分水岭。
 */
object Metrics {

    /**
     * 窄屏（手机竖屏、小屏平板）。
     *
     * 5.7.16 起这里是**全 App 唯一的分档入口**：默认仍按屏宽自动判断，
     * 但用户在「设置 → 界面模式」里选了手机/电视后会强制覆盖。
     * 各页不要再自己写 `maxWidth < 600.dp` / `screenWidthDp < 600`，
     * 否则手动切换会只改一半界面（实测最容易漏的就是源设置弹窗）。
     */
    @Composable
    @ReadOnlyComposable
    fun compact(): Boolean = when (UiModePrefs.mode) {
        UiMode.PHONE -> true
        UiMode.TV -> false
        UiMode.AUTO -> autoCompact()
    }

    /**
     * AUTO 档的判定：宽度之外，再排除「手机横屏」这一种误判。
     *
     * OPPO A77（720p / 320dpi）竖屏 360dp、横屏 **640dp**，只按 `width < 600`
     * 判断的话，一转横屏就掉进电视布局：52dp 左右留白 + 5~7 列海报，
     * 在 5.5 寸屏上必然挤成一团、文案互相压住 —— 这正是「横屏元素重叠」的成因。
     *
     * 判据用「有电话功能 && 短边 < 600dp」：手机横竖屏的短边都是 360dp，
     * 而电视盒子通常没有 telephony（或短边 ≥ 540dp 但无电话功能），不会被误伤。
     */
    @Composable
    @ReadOnlyComposable
    private fun autoCompact(): Boolean {
        val cfg = LocalConfiguration.current
        if (cfg.screenWidthDp < 600) return true
        val handset = runCatching {
            LocalContext.current.packageManager
                .hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }.getOrDefault(false)
        return handset && cfg.smallestScreenWidthDp < 600
    }

    /** 页面左右留白：电视 52dp（给顶栏时钟/状态胶囊让位），手机 16dp。 */
    @Composable
    @ReadOnlyComposable
    fun pagePad(): Dp = if (compact()) 16.dp else 52.dp

    /** 网格列数：电视默认多，手机少。 */
    @Composable
    @ReadOnlyComposable
    fun columns(tv: Int, phone: Int): Int = if (compact()) phone else tv
}
