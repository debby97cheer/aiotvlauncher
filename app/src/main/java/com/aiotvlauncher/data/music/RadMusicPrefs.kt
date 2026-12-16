package com.aiotvlauncher.data.music

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit

/**
 * Rad Music Material Design 3（Material You）主题与播放器偏好配置。
 *
 * 颜色体系直接移植自 `zbl201054/rad-music` `web/styles.css`：
 * 6 套预设种子主题（Violet 默认紫罗兰、Ocean、Sunset、Forest、Sakura、Mono）
 * 以及全屏「壁纸沉浸模式 / 歌词分栏模式」与悬浮播放栏样式开关。
 */
object RadMusicPrefs {

    private const val PREF = "nexttv_rad_music"

    enum class RadTheme(
        val id: String,
        val label: String,
        val seedHex: Long,
        val primaryHex: Long,
        val onPrimaryHex: Long,
        val primaryContainerHex: Long,
        val secondaryContainerHex: Long,
        val onSecondaryContainerHex: Long,
        val surfaceHex: Long,
        val surfaceLowHex: Long,
        val surfaceCardHex: Long,
        val surfaceHighHex: Long,
        val outlineVariantHex: Long,
    ) {
        VIOLET(
            id = "violet",
            label = "紫罗兰（默认）",
            seedHex = 0xFF9A7BFFL,
            primaryHex = 0xFFB49DFFL,
            onPrimaryHex = 0xFF30274DL,
            primaryContainerHex = 0xFF403565L,
            secondaryContainerHex = 0xFF2F2A5FL,
            onSecondaryContainerHex = 0xFFDEC8FFL,
            surfaceHex = 0xFF18161EL,
            surfaceLowHex = 0xFF1E1C29L,
            surfaceCardHex = 0xFF242130L,
            surfaceHighHex = 0xFF2C283AL,
            outlineVariantHex = 0xFF4E485EL,
        ),
        OCEAN(
            id = "ocean",
            label = "海洋蓝",
            seedHex = 0xFF45B3FFL,
            primaryHex = 0xFF72C4FFL,
            onPrimaryHex = 0xFF0B2D47L,
            primaryContainerHex = 0xFF17466BL,
            secondaryContainerHex = 0xFF1B3B5AL,
            onSecondaryContainerHex = 0xFFCFEAFFL,
            surfaceHex = 0xFF13181FL,
            surfaceLowHex = 0xFF19212BL,
            surfaceCardHex = 0xFF1F2936L,
            surfaceHighHex = 0xFF263343L,
            outlineVariantHex = 0xFF3F5166L,
        ),
        SUNSET(
            id = "sunset",
            label = "日落橙",
            seedHex = 0xFFFF8059L,
            primaryHex = 0xFFFF9B7AL,
            onPrimaryHex = 0xFF4A1F12L,
            primaryContainerHex = 0xFF692F1EL,
            secondaryContainerHex = 0xFF542929L,
            onSecondaryContainerHex = 0xFFFFDAD0L,
            surfaceHex = 0xFF1B1516L,
            surfaceLowHex = 0xFF241B1DL,
            surfaceCardHex = 0xFF2C2124L,
            surfaceHighHex = 0xFF36282CL,
            outlineVariantHex = 0xFF5B4449L,
        ),
        FOREST(
            id = "forest",
            label = "森系绿",
            seedHex = 0xFF46D39AL,
            primaryHex = 0xFF6FE2B3L,
            onPrimaryHex = 0xFF0E3A2AL,
            primaryContainerHex = 0xFF1A543EL,
            secondaryContainerHex = 0xFF1B4536L,
            onSecondaryContainerHex = 0xFFC5F7E1L,
            surfaceHex = 0xFF121916L,
            surfaceLowHex = 0xFF18221EL,
            surfaceCardHex = 0xFF1F2C27L,
            surfaceHighHex = 0xFF273731L,
            outlineVariantHex = 0xFF3E554DL,
        ),
        SAKURA(
            id = "sakura",
            label = "樱花粉",
            seedHex = 0xFFFF8AB5L,
            primaryHex = 0xFFFFA4C7L,
            onPrimaryHex = 0xFF4A182BL,
            primaryContainerHex = 0xFF68253FL,
            secondaryContainerHex = 0xFF522338L,
            onSecondaryContainerHex = 0xFFFFD8E6L,
            surfaceHex = 0xFF1B1518L,
            surfaceLowHex = 0xFF241B20L,
            surfaceCardHex = 0xFF2C2127L,
            surfaceHighHex = 0xFF372830L,
            outlineVariantHex = 0xFF5C4350L,
        ),
        MONO(
            id = "mono",
            label = "极简灰",
            seedHex = 0xFFC3C9D4L,
            primaryHex = 0xFFD3D8E0L,
            onPrimaryHex = 0xFF1E2126L,
            primaryContainerHex = 0xFF383C44L,
            secondaryContainerHex = 0xFF30343CL,
            onSecondaryContainerHex = 0xFFEEF1F6L,
            surfaceHex = 0xFF141518L,
            surfaceLowHex = 0xFF1B1C20L,
            surfaceCardHex = 0xFF222429L,
            surfaceHighHex = 0xFF2A2D33L,
            outlineVariantHex = 0xFF474B54L,
        ),
        ;

        val primary get() = Color(primaryHex)
        val onPrimary get() = Color(onPrimaryHex)
        val primaryContainer get() = Color(primaryContainerHex)
        val secondaryContainer get() = Color(secondaryContainerHex)
        val onSecondaryContainer get() = Color(onSecondaryContainerHex)
        val surface get() = Color(surfaceHex)
        val surfaceLow get() = Color(surfaceLowHex)
        val surfaceCard get() = Color(surfaceCardHex)
        val surfaceHigh get() = Color(surfaceHighHex)
        val outlineVariant get() = Color(outlineVariantHex)

        companion object {
            fun of(id: String?): RadTheme = entries.firstOrNull { it.id == id } ?: VIOLET
        }
    }

    enum class RadPlayerMode(val label: String) {
        COVER_WALLPAPER("壁纸沉浸模式"),
        LYRIC_SPLIT("歌词分栏模式"),
        ;

        fun toggle(): RadPlayerMode = if (this == COVER_WALLPAPER) LYRIC_SPLIT else COVER_WALLPAPER

        companion object {
            fun of(raw: String?): RadPlayerMode =
                entries.firstOrNull { it.name == raw } ?: COVER_WALLPAPER
        }
    }

    var theme by mutableStateOf(RadTheme.VIOLET)
        private set

    var playerMode by mutableStateOf(RadPlayerMode.COVER_WALLPAPER)
        private set

    var compactBar by mutableStateOf(false)
        private set

    var preferredQualityLabel by mutableStateOf("自动最高")
        private set

    @Volatile
    private var initialized = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val p = prefs(context)
            theme = RadTheme.of(p.getString("theme", RadTheme.VIOLET.id))
            playerMode = RadPlayerMode.of(p.getString("player_mode", null))
            compactBar = p.getBoolean("compact_bar", false)
            preferredQualityLabel = p.getString("quality_label", "自动最高") ?: "自动最高"
            initialized = true
        }
    }

    fun setTheme(context: Context, value: RadTheme) {
        theme = value
        prefs(context).edit { putString("theme", value.id) }
    }

    fun setPlayerMode(context: Context, value: RadPlayerMode) {
        playerMode = value
        prefs(context).edit { putString("player_mode", value.name) }
    }

    fun setCompactBar(context: Context, value: Boolean) {
        compactBar = value
        prefs(context).edit { putBoolean("compact_bar", value) }
    }

    fun setPreferredQuality(context: Context, label: String) {
        preferredQualityLabel = label
        prefs(context).edit { putString("quality_label", label) }
    }

    fun cycleQuality(context: Context) {
        val opts = listOf("自动最高", "无损 FLAC", "极高 320K", "标准 128K")
        val next = opts[(opts.indexOf(preferredQualityLabel).coerceAtLeast(0) + 1) % opts.size]
        preferredQualityLabel = next
        prefs(context).edit { putString("quality_label", next) }
    }
}
