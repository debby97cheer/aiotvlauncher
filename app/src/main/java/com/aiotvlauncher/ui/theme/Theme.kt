package com.aiotvlauncher.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.R

/** 深色玻璃质感配色：整体偏冷，强调色用青绿，参考 tvOS 的克制感。 */
object Palette {
    // 近黑底色 + 中性灰层次，参考 NextTGTV：几乎没有彩色，靠明度分层
    val Ink = Color(0xFF0A0A0C)
    val InkElevated = Color(0xFF141417)
    val Glass = Color(0xFF16161A)
    val GlassStrong = Color(0xFF232329)
    val SurfaceFocus = Color(0xFF2C2C34)
    val Hairline = Color(0xFF2A2A31)
    val TextPrimary = Color(0xFFF2F2F5)
    val TextSecondary = Color(0xFF9C9CA6)
    val TextMuted = Color(0xFF6A6A75)
    val Accent = Color(0xFF3FD8C2)
    val AccentSoft = Color(0x333FD8C2)
    val FocusRing = Color(0xFFFFFFFF)
    /** 提醒色：用于「有别的桌面守护正在抢占」这类需要用户处理的状态。 */
    val Warn = Color(0xFFFFB454)

    /**
     * 设置页专用焦点色（绿）。
     *
     * 设置页是一行挨一行的长列表，白色描边在深灰底上区分度不够，经常看不出焦点停在哪。
     * 换成绿色描边 + 淡绿底，焦点位置一眼可见。
     * 只用于设置页：桌面磁贴 / 播放器仍用白色描边，避免整屏变花。
     */
    val FocusGreen = Color(0xFF4ADE80)
    val FocusGreenSoft = Color(0x2A4ADE80)
    val Sky = Color(0xFF7CC7FF)
    val Warm = Color(0xFFFFC46B)
}

/**
 * 正文字体：Inter（variable）。
 *
 * 设计稿的 UI 就是 Inter，字宽、数字字形（尤其时钟的 1/2/9）都依赖它 —— 用系统默认字体
 * 时钟会明显偏窄、气息不对。Inter 走 SIL Open Font License 1.1，许可证原文见
 * docs/licenses/Inter-OFL.txt。
 */
val InterFamily = FontFamily(Font(R.font.inter))

private val Scheme = darkColorScheme(
    primary = Palette.Accent,
    onPrimary = Palette.Ink,
    secondary = Palette.Sky,
    background = Palette.Ink,
    onBackground = Palette.TextPrimary,
    surface = Palette.InkElevated,
    onSurface = Palette.TextPrimary,
)

private val TvTypography = Typography(
    displayLarge = TextStyle(fontFamily = InterFamily, fontSize = 64.sp, fontWeight = FontWeight.Light),
    headlineMedium = TextStyle(fontFamily = InterFamily, fontSize = 28.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontFamily = InterFamily, fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontFamily = InterFamily, fontSize = 18.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontFamily = InterFamily, fontSize = 16.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontFamily = InterFamily, fontSize = 14.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontFamily = InterFamily, fontSize = 15.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun NextTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Scheme,
        typography = TvTypography,
        content = content,
    )
}
