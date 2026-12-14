package com.aiotvlauncher.data.anime

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * AnimeFlow 模块配置与本地追番 / 观看进度记录。
 *
 * 完整对齐 openAnimeFlow/AnimeFlow 的主题色板（默认青蓝 `#5CDCF6`）、
 * 启动页、每行卡片数、跳过片头时长（默认 85s）、弹幕与插件同步镜像等设置。
 */
object AnimeSettings {

    private const val PREF = "nexttv_anime"

    enum class Accent(val id: String, val label: String, val argb: Long) {
        CYAN("cyan", "青蓝（默认）", 0xFF5CDCF6L),
        GREEN("green", "翠绿", 0xFF4ADE80L),
        TEAL("teal", "青碧", 0xFF2DD4BFL),
        BLUE("blue", "蔚蓝", 0xFF60A5FAL),
        INDIGO("indigo", "靛蓝", 0xFF818CF8L),
        VIOLET("violet", "紫罗兰", 0xFFA78BFAL),
        PINK("pink", "樱粉", 0xFFF472B6L),
        YELLOW("yellow", "明黄", 0xFFFACC15L),
        ORANGE("orange", "暖橙", 0xFFFB923CL),
        DEEP_ORANGE("deep_orange", "珊瑚橙", 0xFFF97316L),
        ;

        fun next(): Accent = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(id: String?): Accent =
                entries.firstOrNull { it.id == id } ?: CYAN
        }
    }

    enum class StartupSection(val label: String) {
        RECOMMEND("番剧推荐"),
        CALENDAR("新番时间表"),
        RANKING("排行榜"),
        ;

        fun next(): StartupSection = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): StartupSection =
                entries.firstOrNull { it.name == raw } ?: RECOMMEND
        }
    }

    enum class DataSourceMode(val label: String) {
        AUTO("自动（有代理连官方 · 无代理镜像/B站保底）"),
        BANGUMI_MIRROR("Bangumi 镜像直连（fxbgm / 社区镜像）"),
        DIRECT_CN("国内直连（B站番剧·免代理）"),
        BANGUMI("Bangumi 官方（走代理/自建反代）"),
        ;

        fun next(): DataSourceMode = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): DataSourceMode =
                entries.firstOrNull { it.name == raw } ?: AUTO
        }
    }

    enum class PluginMirror(val label: String, val prefix: String) {
        GH_PROXY_ORG("gh-proxy.org", "https://gh-proxy.org/"),
        GH_PROXY_COM("gh-proxy.com", "https://gh-proxy.com/"),
        JSDELIVR("jsDelivr CDN", ""),
        DIRECT("GitHub 直连", ""),
        ;

        fun next(): PluginMirror = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): PluginMirror =
                entries.firstOrNull { it.name == raw } ?: GH_PROXY_COM
        }
    }

    data class WatchHistoryItem(
        val subjectId: Int,
        val title: String,
        val cover: String?,
        val episodeTitle: String,
        val episodeIndex: Int,
        val totalEpisodes: Int,
        val updatedAtMs: Long,
    )

    data class FollowItem(
        val subjectId: Int,
        val title: String,
        val cover: String?,
        val info: String,
        val score: Double,
        val addedAtMs: Long,
    )

    var accent by mutableStateOf(Accent.CYAN)
        private set

    var startupSection by mutableStateOf(StartupSection.RECOMMEND)
        private set

    var gridColumns by mutableIntStateOf(5)
        private set

    var autoPlayNext by mutableStateOf(true)
        private set

    var skipIntroSec by mutableIntStateOf(85)
        private set

    var saveProgress by mutableStateOf(true)
        private set

    var danmakuEnabled by mutableStateOf(true)
        private set

    var useGirigiri by mutableStateOf(true)
        private set

    var useCmsFallback by mutableStateOf(true)
        private set

    var dataSourceMode by mutableStateOf(DataSourceMode.AUTO)
        private set

    var bangumiMirrorUrl by mutableStateOf("")
        private set

    var pluginMirror by mutableStateOf(PluginMirror.GH_PROXY_COM)
        private set

    var customPluginJson by mutableStateOf("")
        private set

    var history by mutableStateOf<List<WatchHistoryItem>>(emptyList())
        private set

    var follows by mutableStateOf<List<FollowItem>>(emptyList())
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
            accent = Accent.of(p.getString("accent", Accent.CYAN.id))
            startupSection = StartupSection.of(p.getString("startup_section", null))
            gridColumns = p.getInt("grid_columns", 5).coerceIn(3, 6)
            autoPlayNext = p.getBoolean("auto_play_next", true)
            skipIntroSec = p.getInt("skip_intro_sec", 85).coerceIn(0, 150)
            saveProgress = p.getBoolean("save_progress", true)
            danmakuEnabled = p.getBoolean("danmaku_enabled", true)
            useGirigiri = p.getBoolean("use_girigiri", true)
            useCmsFallback = p.getBoolean("use_cms_fallback", true)
            dataSourceMode = DataSourceMode.of(p.getString("data_source_mode", null))
            bangumiMirrorUrl = p.getString("bangumi_mirror_url", "").orEmpty()
            pluginMirror = PluginMirror.of(p.getString("plugin_mirror", null))
            customPluginJson = p.getString("custom_plugin_json", "").orEmpty()
            history = decodeHistory(p.getString("history_json", null))
            follows = decodeFollows(p.getString("follows_json", null))
            initialized = true
        }
    }

    fun setAccent(context: Context, value: Accent) {
        accent = value
        prefs(context).edit { putString("accent", value.id) }
    }

    fun setStartupSection(context: Context, value: StartupSection) {
        startupSection = value
        prefs(context).edit { putString("startup_section", value.name) }
    }

    fun setGridColumns(context: Context, value: Int) {
        val clamped = value.coerceIn(3, 6)
        gridColumns = clamped
        prefs(context).edit { putInt("grid_columns", clamped) }
    }

    fun setAutoPlayNext(context: Context, value: Boolean) {
        autoPlayNext = value
        prefs(context).edit { putBoolean("auto_play_next", value) }
    }

    fun setSkipIntroSec(context: Context, value: Int) {
        val clamped = value.coerceIn(0, 150)
        skipIntroSec = clamped
        prefs(context).edit { putInt("skip_intro_sec", clamped) }
    }

    fun setSaveProgress(context: Context, value: Boolean) {
        saveProgress = value
        prefs(context).edit { putBoolean("save_progress", value) }
    }

    fun setDanmakuEnabled(context: Context, value: Boolean) {
        danmakuEnabled = value
        prefs(context).edit { putBoolean("danmaku_enabled", value) }
    }

    fun setUseGirigiri(context: Context, value: Boolean) {
        useGirigiri = value
        prefs(context).edit { putBoolean("use_girigiri", value) }
    }

    fun setDataSourceMode(context: Context, value: DataSourceMode) {
        dataSourceMode = value
        prefs(context).edit { putString("data_source_mode", value.name) }
        BangumiApi.clearCache()
    }

    fun setBangumiMirrorUrl(context: Context, value: String) {
        val clean = value.trim().trimEnd('/')
        bangumiMirrorUrl = clean
        prefs(context).edit { putString("bangumi_mirror_url", clean) }
        BangumiApi.clearCache()
    }

    fun setUseCmsFallback(context: Context, value: Boolean) {
        useCmsFallback = value
        prefs(context).edit { putBoolean("use_cms_fallback", value) }
    }

    fun setPluginMirror(context: Context, value: PluginMirror) {
        pluginMirror = value
        prefs(context).edit { putString("plugin_mirror", value.name) }
    }

    fun setCustomPluginJson(context: Context, raw: String) {
        val trimmed = raw.trim()
        customPluginJson = trimmed
        prefs(context).edit { putString("custom_plugin_json", trimmed) }
    }

    fun recordHistory(
        context: Context,
        subject: BangumiApi.AnimeSubject,
        episodeTitle: String,
        episodeIndex: Int,
        totalEpisodes: Int,
    ) {
        if (!saveProgress) return
        val entry = WatchHistoryItem(
            subjectId = subject.id,
            title = subject.displayTitle,
            cover = subject.cover,
            episodeTitle = episodeTitle,
            episodeIndex = episodeIndex,
            totalEpisodes = totalEpisodes,
            updatedAtMs = System.currentTimeMillis(),
        )
        val updated = (listOf(entry) + history.filter { it.subjectId != subject.id }).take(30)
        history = updated
        prefs(context).edit { putString("history_json", encodeHistory(updated)) }
    }

    fun clearHistory(context: Context) {
        history = emptyList()
        prefs(context).edit { remove("history_json") }
    }

    fun isFollowed(subjectId: Int): Boolean = follows.any { it.subjectId == subjectId }

    fun toggleFollow(context: Context, subject: BangumiApi.AnimeSubject): Boolean {
        val exists = isFollowed(subject.id)
        val updated = if (exists) {
            follows.filter { it.subjectId != subject.id }
        } else {
            val item = FollowItem(
                subjectId = subject.id,
                title = subject.displayTitle,
                cover = subject.cover,
                info = subject.info,
                score = subject.score,
                addedAtMs = System.currentTimeMillis(),
            )
            (listOf(item) + follows.filter { it.subjectId != subject.id }).take(100)
        }
        follows = updated
        prefs(context).edit { putString("follows_json", encodeFollows(updated)) }
        return !exists
    }

    private fun encodeHistory(list: List<WatchHistoryItem>): String {
        val arr = JsonArray()
        for (h in list) {
            arr.add(
                JsonObject().apply {
                    addProperty("id", h.subjectId)
                    addProperty("t", h.title)
                    addProperty("c", h.cover.orEmpty())
                    addProperty("ep", h.episodeTitle)
                    addProperty("idx", h.episodeIndex)
                    addProperty("tot", h.totalEpisodes)
                    addProperty("at", h.updatedAtMs)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeHistory(raw: String?): List<WatchHistoryItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JsonParser.parseString(raw).asJsonArray
            arr.mapNotNull { el ->
                val o = el.asJsonObject
                val id = o.get("id")?.asInt ?: return@mapNotNull null
                WatchHistoryItem(
                    subjectId = id,
                    title = o.get("t")?.asString.orEmpty(),
                    cover = o.get("c")?.asString?.takeIf { it.isNotBlank() },
                    episodeTitle = o.get("ep")?.asString.orEmpty(),
                    episodeIndex = o.get("idx")?.asInt ?: 0,
                    totalEpisodes = o.get("tot")?.asInt ?: 0,
                    updatedAtMs = o.get("at")?.asLong ?: 0L,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeFollows(list: List<FollowItem>): String {
        val arr = JsonArray()
        for (f in list) {
            arr.add(
                JsonObject().apply {
                    addProperty("id", f.subjectId)
                    addProperty("t", f.title)
                    addProperty("c", f.cover.orEmpty())
                    addProperty("i", f.info)
                    addProperty("s", f.score)
                    addProperty("at", f.addedAtMs)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeFollows(raw: String?): List<FollowItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JsonParser.parseString(raw).asJsonArray
            arr.mapNotNull { el ->
                val o = el.asJsonObject
                val id = o.get("id")?.asInt ?: return@mapNotNull null
                FollowItem(
                    subjectId = id,
                    title = o.get("t")?.asString.orEmpty(),
                    cover = o.get("c")?.asString?.takeIf { it.isNotBlank() },
                    info = o.get("i")?.asString.orEmpty(),
                    score = o.get("s")?.asDouble ?: 0.0,
                    addedAtMs = o.get("at")?.asLong ?: 0L,
                )
            }
        }.getOrDefault(emptyList())
    }
}
