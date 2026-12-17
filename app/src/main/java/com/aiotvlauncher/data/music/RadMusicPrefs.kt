package com.aiotvlauncher.data.music

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit

/**
 * 音乐模块全局视觉、MV 歌词、可视化、锁屏与息屏偏好配置（100% 净室原创）。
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
            surfaceHex = 0xFF121A17L,
            surfaceLowHex = 0xFF182420L,
            surfaceCardHex = 0xFF1F2E28L,
            surfaceHighHex = 0xFF263831L,
            outlineVariantHex = 0xFF3F594FL,
        ),
        SAKURA(
            id = "sakura",
            label = "樱花粉",
            seedHex = 0xFFFF7AA8L,
            primaryHex = 0xFFFF9EBEL,
            onPrimaryHex = 0xFF4D1529L,
            primaryContainerHex = 0xFF6B223CL,
            secondaryContainerHex = 0xFF542237L,
            onSecondaryContainerHex = 0xFFFFD8E4L,
            surfaceHex = 0xFF1B1418L,
            surfaceLowHex = 0xFF241B20L,
            surfaceCardHex = 0xFF2E2228L,
            surfaceHighHex = 0xFF382931L,
            outlineVariantHex = 0xFF5C4451L,
        ),
        MONO(
            id = "mono",
            label = "极简灰",
            seedHex = 0xFFC7C9D1L,
            primaryHex = 0xFFE2E4ECL,
            onPrimaryHex = 0xFF1C1D22L,
            primaryContainerHex = 0xFF393B44L,
            secondaryContainerHex = 0xFF2F3139L,
            onSecondaryContainerHex = 0xFFE8EAF2L,
            surfaceHex = 0xFF121316L,
            surfaceLowHex = 0xFF181A1FL,
            surfaceCardHex = 0xFF1F2128L,
            surfaceHighHex = 0xFF282B33L,
            outlineVariantHex = 0xFF474A56L,
        ),
        ;

        val seed: Color get() = Color(seedHex)
        val primary: Color get() = Color(primaryHex)
        val onPrimary: Color get() = Color(onPrimaryHex)
        val primaryContainer: Color get() = Color(primaryContainerHex)
        val secondaryContainer: Color get() = Color(secondaryContainerHex)
        val onSecondaryContainer: Color get() = Color(onSecondaryContainerHex)
        val surface: Color get() = Color(surfaceHex)
        val surfaceLow: Color get() = Color(surfaceLowHex)
        val surfaceCard: Color get() = Color(surfaceCardHex)
        val surfaceHigh: Color get() = Color(surfaceHighHex)
        val outlineVariant: Color get() = Color(outlineVariantHex)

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

    /** 6 种氛围背景模式（含动态流光、律动脉冲、莫奈、隐现、漫游、极简纯暗）。 */
    enum class BackdropStyle(val label: String, val shortLabel: String) {
        RHYTHM("律动脉冲", "律动"),
        DYNAMIC("动态流光", "流光"),
        MONET("莫奈印象", "莫奈"),
        FADE("隐现柔雾", "隐现"),
        WANDER("漫游星轨", "漫游"),
        MINIMAL("极简纯暗", "纯暗"),
        ;

        fun next(): BackdropStyle = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): BackdropStyle =
                entries.firstOrNull { it.name == raw } ?: RHYTHM
        }
    }

    /** 18 种 MV 歌词动画风格（净室原创 Canvas / Compose 渲染引擎）。 */
    enum class MvLyricStyle(val label: String, val desc: String) {
        CLASSIC("流光", "单行大字居中，逐字旋转扫光，随呼吸轻浮"),
        TILT("倾诉", "自动断句与电影级微倾角透视回正，低语质感"),
        CADENZA("心象", "单字散落浮现并缓缓聚拢，脑海碎片感"),
        PARTITA("云阶", "沿引导斜线逐块错落拾级而下"),
        FUME("浮名", "满屏多层景深堆叠，镜头追随当前句推移"),
        PENDOLO("回环", "沿倾斜椭圆轨道循环推进，近大远小纵深"),
        CLADDAGH("群唱", "聊天气泡左右轮流发言，间奏飘出音符"),
        MONET("莫奈", "艺术海报双栏：左侧诗意歌词、右侧肖像、底频谱"),
        CAPPELLA("时计", "封面嵌入精密钟表盘，歌词沿表盘弧线擒纵推进"),
        HANABI("花火", "日系 PV 烟花绽放粒子束，色块随段落变化"),
        METAPHOR("隐喻", "半调网点印刷与流动融球暗墨分镜"),
        NEBBIA("雾笺", "雨夜起雾车窗与滑落水珠，指尖划开显字"),
        DIORAMA("镜台", "3D 透视网格点阵空间，镜头穿行推进"),
        MACHI("町景", "微缩霓虹街景天际线，广告灯牌逐字点亮"),
        STILL("静止", "超低占用三行居中清晰排版，零背景晃动"),
        LUMIERE("绘光", "斜向体积光束与飘动浮尘，光影照亮铭文"),
        TEMPERA("商籁", "诗稿画框、细边框与镂空巨字水印"),
        SONNET("凝彩", "几何色块与网点重组，高反差撞色美学"),
        ;

        fun next(): MvLyricStyle = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): MvLyricStyle =
                entries.firstOrNull { it.name == raw } ?: CLASSIC
        }
    }

    /** 播放页四态沉浸舞台（全端 TV / 手机横竖屏自动装备）。 */
    enum class PlayerStageTab(val label: String) {
        COVER("玻璃封面"),
        FULL_COVER("全屏封面"),
        LYRIC("MV 歌词"),
        INFO("详情"),
        ;

        companion object {
            fun of(raw: String?): PlayerStageTab =
                entries.firstOrNull { it.name == raw } ?: COVER
        }
    }

    /** 5 种 Avee / Vizzy 风格音乐可视化波形 + 关闭。 */
    enum class VisualizerStyle(val label: String) {
        OFF("关闭"),
        RING("环形"),
        BARS("条形"),
        MIRROR("镜像"),
        WAVE("波形"),
        DOTS("点阵"),
        ;

        fun next(): VisualizerStyle = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): VisualizerStyle =
                entries.firstOrNull { it.name == raw } ?: RING
        }
    }

    /** 16 种锁屏播放样式。 */
    enum class LockScreenStyle(val label: String) {
        CLASSIC_LYRIC("经典歌词"),
        BIG_COVER("大封面"),
        IMMERSIVE_LYRIC("沉浸歌词"),
        SPLIT("分屏"),
        VINYL("彩胶唱片"),
        GIANT_CLOCK("巨型时钟"),
        MAGAZINE("音乐月刊"),
        CASSETTE("磁带"),
        RING("圆环"),
        AFTERGLOW("余晖"),
        SPECTRUM("律动频谱"),
        NEON("霓虹"),
        MINIMAL("极简"),
        POLAROID("拍立得"),
        TERMINAL("终端"),
        GLASS_CANVAS("玻璃画布"),
        ;

        fun next(): LockScreenStyle = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): LockScreenStyle =
                entries.firstOrNull { it.name == raw } ?: CLASSIC_LYRIC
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
    var backdropStyle by mutableStateOf(BackdropStyle.RHYTHM)
        private set
    var mvLyricStyle by mutableStateOf(MvLyricStyle.CLASSIC)
        private set
    var playerStageTab by mutableStateOf(PlayerStageTab.COVER)
        private set
    var visualizerStyle by mutableStateOf(VisualizerStyle.RING)
        private set
    var wordByWordLyric by mutableStateOf(true)
        private set
    var smartMotion by mutableStateOf(true)
        private set
    var openPlayerOnTrackClick by mutableStateOf(false)
        private set
    var lockScreenEnabled by mutableStateOf(false)
        private set
    var aodEnabled by mutableStateOf(false)
        private set
    var lockScreenStyle by mutableStateOf(LockScreenStyle.CLASSIC_LYRIC)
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
            backdropStyle = BackdropStyle.of(p.getString("backdrop_style", null))
            mvLyricStyle = MvLyricStyle.of(p.getString("mv_lyric_style", null))
            playerStageTab = PlayerStageTab.of(p.getString("player_stage_tab", null))
            visualizerStyle = VisualizerStyle.of(p.getString("visualizer_style", null))
            wordByWordLyric = p.getBoolean("word_by_word_lyric", true)
            smartMotion = p.getBoolean("smart_motion", true)
            openPlayerOnTrackClick = p.getBoolean("open_player_on_click", false)
            lockScreenEnabled = p.getBoolean("lock_screen_enabled", false)
            aodEnabled = p.getBoolean("aod_enabled", false)
            lockScreenStyle = LockScreenStyle.of(p.getString("lock_screen_style", null))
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

    fun setBackdropStyle(context: Context, style: BackdropStyle) {
        backdropStyle = style
        prefs(context).edit { putString("backdrop_style", style.name) }
    }

    fun setMvLyricStyle(context: Context, style: MvLyricStyle) {
        mvLyricStyle = style
        prefs(context).edit { putString("mv_lyric_style", style.name) }
    }

    fun setPlayerStageTab(context: Context, tab: PlayerStageTab) {
        playerStageTab = tab
        prefs(context).edit { putString("player_stage_tab", tab.name) }
    }

    fun setVisualizerStyle(context: Context, style: VisualizerStyle) {
        visualizerStyle = style
        prefs(context).edit { putString("visualizer_style", style.name) }
    }

    fun setWordByWordLyric(context: Context, enabled: Boolean) {
        wordByWordLyric = enabled
        prefs(context).edit { putBoolean("word_by_word_lyric", enabled) }
    }

    fun setSmartMotion(context: Context, enabled: Boolean) {
        smartMotion = enabled
        prefs(context).edit { putBoolean("smart_motion", enabled) }
    }

    fun setOpenPlayerOnTrackClick(context: Context, enabled: Boolean) {
        openPlayerOnTrackClick = enabled
        prefs(context).edit { putBoolean("open_player_on_click", enabled) }
    }

    fun setLockScreenEnabled(context: Context, enabled: Boolean) {
        lockScreenEnabled = enabled
        prefs(context).edit { putBoolean("lock_screen_enabled", enabled) }
    }

    fun setAodEnabled(context: Context, enabled: Boolean) {
        aodEnabled = enabled
        prefs(context).edit { putBoolean("aod_enabled", enabled) }
    }

    fun setLockScreenStyle(context: Context, style: LockScreenStyle) {
        lockScreenStyle = style
        prefs(context).edit { putString("lock_screen_style", style.name) }
    }

    fun cycleQuality(context: Context) {
        val opts = listOf("自动最高", "无损 FLAC", "极高 320K", "标准 128K")
        val next = opts[(opts.indexOf(preferredQualityLabel).coerceAtLeast(0) + 1) % opts.size]
        preferredQualityLabel = next
        prefs(context).edit { putString("quality_label", next) }
    }
}
