package com.aiotvlauncher.data.prefs

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.text.Cue
import androidx.media3.ui.CaptionStyleCompat

/**
 * 播放器字幕外观配置。
 *
 * 设计思路（参考 FongMi TV 的字幕外观面板，但为本项目重写）：
 * - 不改字幕文本解析（继续由 Media3 的 TEXT 轨道负责），只把样式应用到
 *   [androidx.media3.ui.SubtitleView]，因此对 VTT/SRT/内嵌字幕一视同仁；
 * - 所有字段走 SharedPreferences + Compose mutableStateOf，改完立即生效；
 * - 每种枚举提供 label 与 next()，方便 TV 遥控器「点击轮换」交互。
 */
object SubtitleStylePrefs {
    private const val PREF = "nexttv_subtitle_style"

    private const val K_COLOR = "text_color"
    private const val K_SIZE = "font_size"
    private const val K_POSITION = "position"
    private const val K_BG_COLOR = "bg_color"
    private const val K_BG_ALPHA = "bg_alpha"
    private const val K_EDGE = "edge"
    private const val K_FONT = "font"
    private const val K_FREE_POS = "free_bottom"
    private const val K_FREE_X = "free_x"

    /** 预设字幕颜色。value 为 ARGB int。 */
    enum class TextColor(val label: String, val argb: Int) {
        WHITE("纯白", 0xFFFFFFFF.toInt()),
        YELLOW("暖黄", 0xFFFFD54F.toInt()),
        CYAN("青蓝", 0xFF4DD0E1.toInt()),
        GREEN("薄荷绿", 0xFF81C784.toInt()),
        CORAL("珊瑚色", 0xFFFF8A65.toInt()),
        PINK("柔粉", 0xFFF48FB1.toInt());

        companion object {
            fun of(v: Int): TextColor = entries.firstOrNull { it.argb == v } ?: WHITE
        }
        fun next(): TextColor = entries[(ordinal + 1) % entries.size]
    }

    /** 字号（sp），作用于 SubtitleView.setFixedTextSize。 */
    enum class FontSize(val label: String, val sp: Float) {
        SMALL("小", 18f), MEDIUM("中", 24f), LARGE("大", 32f), XLARGE("超大", 42f);
        fun next(): FontSize = entries[(ordinal + 1) % entries.size]
        companion object {
            fun of(v: Float): FontSize = entries.minByOrNull { kotlin.math.abs(it.sp - v) } ?: MEDIUM
        }
    }

    /** 显示位置：底部留白占比，越小越靠下。 */
    enum class Position(val label: String, val bottomFraction: Float) {
        LOW("底部", 0.04f), MIDDLE("中下", 0.18f), HIGH("偏上", 0.34f);
        fun next(): Position = entries[(ordinal + 1) % entries.size]
        companion object {
            fun of(v: Float): Position = entries.minByOrNull { kotlin.math.abs(it.bottomFraction - v) } ?: LOW
        }
    }

    /** 描边/背景效果，映射到 CaptionStyleCompat.EDGE_TYPE_*。 */
    enum class EdgeStyle(val label: String, val edgeType: Int) {
        OUTLINE("清晰描边", CaptionStyleCompat.EDGE_TYPE_OUTLINE),
        SHADOW("柔和阴影", CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW),
        // Media3 没有 EDGE_TYPE_BACKGROUND；半透明底靠「背景色 + 无描边」实现，
        // 背景色的透明度由 bgAlpha 控制（见 captionStyle）。
        BACKGROUND("半透明底", CaptionStyleCompat.EDGE_TYPE_NONE),
        NONE("无效果", CaptionStyleCompat.EDGE_TYPE_NONE);
        fun next(): EdgeStyle = entries[(ordinal + 1) % entries.size]
        companion object {
            fun of(v: String): EdgeStyle = entries.firstOrNull { it.name == v } ?: OUTLINE
        }
    }

    /** 字体族。system 用系统默认；其余按需由资源提供，缺失时回退 system。 */
    enum class FontFamily(val label: String) {
        SYSTEM("清晰无衬线"), CONDENSED("紧凑"), SERIF("衬线");
        fun next(): FontFamily = entries[(ordinal + 1) % entries.size]
        companion object {
            fun of(v: String): FontFamily = entries.firstOrNull { it.name == v } ?: SYSTEM
        }
    }

    // ---- 内存态（Compose 直接读，改完立即重组）----
    var textColor by mutableStateOf(TextColor.WHITE)
        private set
    var fontSize by mutableStateOf(FontSize.MEDIUM)
        private set
    var position by mutableStateOf(Position.LOW)
        private set
    var bgColor by mutableStateOf(TextColor.WHITE)
        private set
    /** 背景透明度 0..100（0 全透明，100 不透明）。 */
    var bgAlpha by mutableIntStateOf(45)
        private set
    var edge by mutableStateOf(EdgeStyle.OUTLINE)
        private set
    var font by mutableStateOf(FontFamily.SYSTEM)
        private set

    /**
     * 自由位置：拖动字幕时微调的底部留白比例（0.02..0.60）。
     * -1 表示「跟随 position 枚举」，这样遥控器仍可用三档切换。
     */
    var freeBottomFraction by mutableFloatStateOf(-1f)
        private set

    /**
     * 水平位置：0=靠左，0.5=居中，1=靠右。-1 表示居中（默认）。
     * 由「字幕外观」里的左右箭头调整，语音字幕层按它平移。
     */
    var freeHorizontalFraction by mutableFloatStateOf(-1f)
        private set

    fun horizontalFraction(): Float =
        if (freeHorizontalFraction >= 0f) freeHorizontalFraction else 0.5f

    fun setFreeHorizontalFraction(context: Context, f: Float, persistNow: Boolean = true) {
        freeHorizontalFraction = f.coerceIn(0f, 1f)
        if (persistNow) persist(context) { putFloat(K_FREE_X, freeHorizontalFraction) }
    }

    /** 上下箭头：按比例步进；到底/到顶自动夹住。 */
    fun nudgeVertical(context: Context, delta: Float) {
        setFreeBottomFraction(context, bottomFraction() + delta)
    }

    /** 左右箭头：按比例步进。 */
    fun nudgeHorizontal(context: Context, delta: Float) {
        setFreeHorizontalFraction(context, horizontalFraction() + delta)
    }

    /** 回到正中（清除自由位置）。 */
    fun centerCaption(context: Context) {
        freeBottomFraction = -1f
        freeHorizontalFraction = -1f
        persist(context) {
            remove(K_FREE_POS)
            remove(K_FREE_X)
        }
    }

    /** 实际使用的底部留白比例（优先自由位置）。 */
    fun bottomFraction(): Float =
        if (freeBottomFraction >= 0f) freeBottomFraction else position.bottomFraction

    /**
     * 拖动字幕改位置；会覆盖枚举档位。
     * 拖动过程请传 persistNow=false（只改内存，避免每帧写盘卡顿），松手时再落盘。
     */
    fun setFreeBottomFraction(context: Context, f: Float, persistNow: Boolean = true) {
        freeBottomFraction = f.coerceIn(0.02f, 0.60f)
        if (persistNow) persist(context) { putFloat(K_FREE_POS, freeBottomFraction) }
    }

    /** 恢复成三档枚举（清除自由位置）。 */
    fun clearFreeBottomFraction(context: Context) {
        freeBottomFraction = -1f
        persist(context) { remove(K_FREE_POS) }
    }

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        textColor = runCatching { TextColor.of(p.getInt(K_COLOR, TextColor.WHITE.argb)) }
            .getOrDefault(TextColor.WHITE)
        fontSize = runCatching { FontSize.of(p.getFloat(K_SIZE, FontSize.MEDIUM.sp)) }
            .getOrDefault(FontSize.MEDIUM)
        position = runCatching { Position.of(p.getFloat(K_POSITION, Position.LOW.bottomFraction)) }
            .getOrDefault(Position.LOW)
        bgColor = runCatching { TextColor.of(p.getInt(K_BG_COLOR, 0xFF000000.toInt())) }
            .getOrDefault(TextColor.WHITE)
        bgAlpha = p.getInt(K_BG_ALPHA, 45).coerceIn(0, 100)
        edge = runCatching { EdgeStyle.of(p.getString(K_EDGE, EdgeStyle.OUTLINE.name).orEmpty()) }
            .getOrDefault(EdgeStyle.OUTLINE)
        font = runCatching { FontFamily.of(p.getString(K_FONT, FontFamily.SYSTEM.name).orEmpty()) }
            .getOrDefault(FontFamily.SYSTEM)
        freeBottomFraction = p.getFloat(K_FREE_POS, -1f)
        freeHorizontalFraction = p.getFloat(K_FREE_X, -1f)
    }

    @Volatile private var loaded = false

    private fun persist(context: Context, block: android.content.SharedPreferences.Editor.() -> Unit) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().apply(block).apply()
    }

    fun setTextColor(context: Context, v: TextColor) {
        textColor = v; persist(context) { putInt(K_COLOR, v.argb) }
    }

    fun setFontSize(context: Context, v: FontSize) {
        fontSize = v; persist(context) { putFloat(K_SIZE, v.sp) }
    }

    fun setPosition(context: Context, v: Position) {
        position = v
        // 选档位时清掉拖动得到的自由位置，否则档位看起来「点了没反应」。
        freeBottomFraction = -1f
        persist(context) {
            putFloat(K_POSITION, v.bottomFraction)
            remove(K_FREE_POS)
        }
    }

    fun setBgColor(context: Context, v: TextColor) {
        bgColor = v; persist(context) { putInt(K_BG_COLOR, v.argb) }
    }

    fun setBgAlpha(context: Context, v: Int) {
        bgAlpha = v.coerceIn(0, 100); persist(context) { putInt(K_BG_ALPHA, bgAlpha) }
    }

    fun setEdge(context: Context, v: EdgeStyle) {
        edge = v; persist(context) { putString(K_EDGE, v.name) }
    }

    fun setFont(context: Context, v: FontFamily) {
        font = v; persist(context) { putString(K_FONT, v.name) }
    }

    fun reset(context: Context) {
        freeBottomFraction = -1f
        freeHorizontalFraction = -1f
        textColor = TextColor.WHITE
        fontSize = FontSize.MEDIUM
        position = Position.LOW
        bgColor = TextColor.WHITE
        bgAlpha = 45
        edge = EdgeStyle.OUTLINE
        font = FontFamily.SYSTEM
        persist(context) {
            putInt(K_COLOR, textColor.argb)
            putFloat(K_SIZE, fontSize.sp)
            putFloat(K_POSITION, position.bottomFraction)
            putInt(K_BG_COLOR, bgColor.argb)
            putInt(K_BG_ALPHA, bgAlpha)
            putString(K_EDGE, edge.name)
            putString(K_FONT, font.name)
        }
    }

    /** 按字体族解析 Typeface；system 为 null（交给系统默认），其余用系统内置族近似。 */
    fun typeface(): android.graphics.Typeface? = when (font) {
        FontFamily.SYSTEM -> null
        FontFamily.CONDENSED -> android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.NORMAL)
        FontFamily.SERIF -> android.graphics.Typeface.SERIF
    }

    /** 组装 Media3 的 CaptionStyleCompat；背景色附加透明度。 */
    fun captionStyle(): CaptionStyleCompat {
        val bg = android.graphics.Color.argb(
            (bgAlpha * 255 / 100f).toInt().coerceIn(0, 255),
            android.graphics.Color.red(bgColor.argb),
            android.graphics.Color.green(bgColor.argb),
            android.graphics.Color.blue(bgColor.argb),
        )
        return CaptionStyleCompat(
            textColor.argb,
            bg,
            android.graphics.Color.TRANSPARENT, // windowColor：整块窗口底色，不用
            edge.edgeType,
            android.graphics.Color.BLACK,       // edgeColor：描边用黑，深浅画面都清楚
            typeface(),
        )
    }
}
