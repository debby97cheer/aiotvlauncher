package com.aiotvlauncher.data.bili

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import org.json.JSONArray

enum class BiliCdnMode(val id: String, val label: String, val hostOverride: String?) {
    AUTO("auto", "自动（默认）", null),
    NO_PCDN("no_pcdn", "优先常规 CDN（避开 PCDN）", null),
    TENCENT("tencent", "腾讯云（cos）", "upos-sz-mirrorcos.bilivideo.com"),
    HUAWEI("huawei", "华为云（hw）", "upos-sz-mirrorhw.bilivideo.com"),
    ALI("ali", "阿里云（ali）", "upos-sz-mirrorali.bilivideo.com"),
    BAIDU("baidu", "百度云（bd）", "upos-sz-mirrorbd.bilivideo.com"),
    ;

    fun next(): BiliCdnMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(id: String?): BiliCdnMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class BiliVideoCodec(val label: String, val prefix: String) {
    AVC("H.264 / AVC", "avc"),
    HEVC("H.265 / HEVC", "hev"),
    AV1("AV1", "av01"),
    ;

    fun next(): BiliVideoCodec = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(raw: String?): BiliVideoCodec = entries.firstOrNull { it.name == raw } ?: AVC
    }
}

enum class BiliAudioQuality(val label: String, val id: Int) {
    AAC_192("AAC 192K（默认）", 30280),
    AAC_132("AAC 132K", 30232),
    AAC_64("AAC 64K", 30216),
    FLAC("Hi-Res / FLAC 无损", 30251),
    ;

    fun next(): BiliAudioQuality = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(id: Int): BiliAudioQuality = entries.firstOrNull { it.id == id } ?: AAC_192
    }
}

enum class BiliCoverRatio(val label: String, val ratio: Float) {
    W16_9("16:9 宽屏", 16f / 9f),
    W4_3("4:3 紧凑", 4f / 3f),
    ;

    fun next(): BiliCoverRatio = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(raw: String?): BiliCoverRatio = entries.firstOrNull { it.name == raw } ?: W16_9
    }
}

enum class BiliPlaybackMode(val label: String) {
    PAUSE("播完暂停"),
    CONTINUOUS("连续播放"),
    LOOP_ONE("单集循环"),
    ;

    fun next(): BiliPlaybackMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(raw: String?): BiliPlaybackMode = entries.firstOrNull { it.name == raw } ?: CONTINUOUS
    }
}

/**
 * B 站（BiliSail 晴湾架构）模块设置：
 * 含推荐流客户端过滤、画质/音质/编码/CDN 偏好、卡片比例与列数、弹幕细粒度配置、搜索历史与账号会话。
 */
object BiliSettings {

    private const val TAG = "BiliSettings"
    private const val PREF = "nexttv_bili"
    private const val K_VISIBLE = "visible"
    private const val K_QUALITY = "quality"
    private const val K_PAGE_SIZE = "page_size"
    private const val K_DEFAULT = "default_tab"
    private const val K_SEARCH = "search_enabled"
    private const val K_SESSDATA = "sessdata"
    private const val K_COOKIE = "visitor_cookie"
    private const val K_AUTH = "auth_cookie"
    private const val K_CSRF = "csrf"
    private const val K_MID = "mid"
    private const val K_UNAME = "uname"
    private const val K_FACE = "face"
    private const val K_DANMAKU = "danmaku_enabled"
    private const val K_DM_SIZE = "dm_font_scale"
    private const val K_DM_OPACITY = "dm_opacity"
    private const val K_DM_LANES = "dm_lanes"
    private const val K_DM_SPEED = "dm_speed"
    private const val K_DM_TOP = "dm_top_enabled"
    private const val K_DM_BOTTOM = "dm_bottom_enabled"
    private const val K_DM_BLOCK_COLOR = "dm_block_colorful"
    private const val K_DM_AREA = "dm_area"
    private const val K_GRID = "grid_columns"
    private const val K_STATS = "show_stats"
    private const val K_PENDING_KEY = "pending_qr_key"
    private const val K_PENDING_AT = "pending_qr_at"
    private const val K_CDN = "cdn_mode"
    private const val K_CODEC = "video_codec"
    private const val K_AUDIO = "audio_quality"
    private const val K_RATIO = "cover_ratio"
    private const val K_PLAY_MODE = "playback_mode"
    private const val K_SHOW_COMMENTS = "default_show_comments"
    private const val K_MIN_PLAYS = "min_play_count"
    private const val K_MIN_DUR = "min_duration_sec"
    private const val K_FILTER_KW = "filter_keywords"
    private const val K_SPONSOR = "sponsor_block"
    private const val K_SEARCH_HIST = "search_history"

    private const val DEFAULT_TAB = "recommend"
    private const val QR_TTL_MS = 180_000L

    var visibleKeys by mutableStateOf(BiliRegions.recommended.map { it.key }.toSet())
        private set
    var quality by mutableStateOf(BiliQuality.Q720)
        private set
    var pageSize by mutableStateOf(20)
        private set
    var defaultTabKey by mutableStateOf(DEFAULT_TAB)
        private set
    var searchEnabled by mutableStateOf(true)
        private set
    var sessData by mutableStateOf("")
        private set
    var visitorCookie by mutableStateOf("")
        private set

    var authCookie by mutableStateOf("")
        private set
    var csrf by mutableStateOf("")
        private set
    var mid by mutableStateOf(0L)
        private set
    var uname by mutableStateOf("")
        private set
    var face by mutableStateOf("")
        private set

    var danmakuEnabled by mutableStateOf(true)
        private set
    var danmakuFontScale by mutableStateOf(0.78f)
        private set
    var danmakuOpacity by mutableStateOf(1f)
        private set
    var danmakuLanes by mutableStateOf(8)
        private set
    var danmakuSpeedMs by mutableStateOf(8000)
        private set
    var danmakuTopEnabled by mutableStateOf(true)
        private set
    var danmakuBottomEnabled by mutableStateOf(true)
        private set
    var danmakuBlockColorful by mutableStateOf(false)
        private set
    var danmakuArea by mutableStateOf(0.75f)
        private set

    var gridColumns by mutableStateOf(4)
        private set
    var showStats by mutableStateOf(true)
        private set

    // BiliSail 新增设置项
    var cdnMode by mutableStateOf(BiliCdnMode.AUTO)
        private set
    var videoCodec by mutableStateOf(BiliVideoCodec.AVC)
        private set
    var audioQuality by mutableStateOf(BiliAudioQuality.AAC_192)
        private set
    var coverRatio by mutableStateOf(BiliCoverRatio.W16_9)
        private set
    var playbackMode by mutableStateOf(BiliPlaybackMode.CONTINUOUS)
        private set
    var defaultShowComments by mutableStateOf(false)
        private set
    var minPlayCount by mutableStateOf(0L)
        private set
    var minDurationSec by mutableStateOf(0L)
        private set
    var filterKeywords by mutableStateOf("")
        private set
    var sponsorBlockEnabled by mutableStateOf(false)
        private set
    var searchHistory by mutableStateOf<List<String>>(emptyList())
        private set

    val isLoggedIn: Boolean get() = authCookie.isNotBlank() && csrf.isNotBlank()

    private var pendingQrKey: String = ""
    private var pendingQrAtMs: Long = 0L

    private var app: Context? = null

    val visibleRegions: List<BiliRegion>
        get() = BiliRegions.recommended.filter { it.key in visibleKeys }

    fun init(context: Context) {
        app = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val raw = p.getString(K_VISIBLE, null)
        visibleKeys = if (raw.isNullOrBlank()) {
            BiliRegions.recommended.map { it.key }.toSet()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.optString(it) }.toSet()
            }.getOrDefault(emptySet())
                .ifEmpty { BiliRegions.recommended.map { it.key }.toSet() }
        }
        quality = BiliQuality.of(p.getInt(K_QUALITY, BiliQuality.Q720.qn))
        pageSize = p.getInt(K_PAGE_SIZE, 20).coerceIn(10, 40)
        defaultTabKey = p.getString(K_DEFAULT, DEFAULT_TAB).orEmpty().ifBlank { DEFAULT_TAB }
        searchEnabled = p.getBoolean(K_SEARCH, true)
        sessData = p.getString(K_SESSDATA, "").orEmpty()
        visitorCookie = p.getString(K_COOKIE, "").orEmpty()
        authCookie = p.getString(K_AUTH, "").orEmpty()
        csrf = p.getString(K_CSRF, "").orEmpty()
        mid = p.getLong(K_MID, 0L)
        uname = p.getString(K_UNAME, "").orEmpty()
        face = p.getString(K_FACE, "").orEmpty()
        danmakuEnabled = p.getBoolean(K_DANMAKU, true)
        danmakuFontScale = p.getFloat(K_DM_SIZE, 0.78f).coerceIn(0.55f, 1.25f)
        danmakuOpacity = p.getFloat(K_DM_OPACITY, 1f).coerceIn(0.35f, 1f)
        danmakuLanes = p.getInt(K_DM_LANES, 8).coerceIn(4, 12)
        danmakuSpeedMs = p.getInt(K_DM_SPEED, 8000).coerceIn(4000, 16000)
        danmakuTopEnabled = p.getBoolean(K_DM_TOP, true)
        danmakuBottomEnabled = p.getBoolean(K_DM_BOTTOM, true)
        danmakuBlockColorful = p.getBoolean(K_DM_BLOCK_COLOR, false)
        danmakuArea = p.getFloat(K_DM_AREA, 0.75f).coerceIn(0.25f, 1f)
        gridColumns = p.getInt(K_GRID, 4).coerceIn(3, 6)
        showStats = p.getBoolean(K_STATS, true)
        cdnMode = BiliCdnMode.of(p.getString(K_CDN, null))
        videoCodec = BiliVideoCodec.of(p.getString(K_CODEC, null))
        audioQuality = BiliAudioQuality.of(p.getInt(K_AUDIO, BiliAudioQuality.AAC_192.id))
        coverRatio = BiliCoverRatio.of(p.getString(K_RATIO, null))
        playbackMode = BiliPlaybackMode.of(p.getString(K_PLAY_MODE, null))
        defaultShowComments = p.getBoolean(K_SHOW_COMMENTS, false)
        minPlayCount = p.getLong(K_MIN_PLAYS, 0L).coerceAtLeast(0L)
        minDurationSec = p.getLong(K_MIN_DUR, 0L).coerceAtLeast(0L)
        filterKeywords = p.getString(K_FILTER_KW, "").orEmpty()
        sponsorBlockEnabled = p.getBoolean(K_SPONSOR, false)
        searchHistory = runCatching {
            val hArr = JSONArray(p.getString(K_SEARCH_HIST, "[]") ?: "[]")
            (0 until hArr.length()).mapNotNull { hArr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
        pendingQrKey = p.getString(K_PENDING_KEY, "").orEmpty()
        pendingQrAtMs = p.getLong(K_PENDING_AT, 0L)
    }

    /** 按 BiliSail 客户端过滤规则筛选推荐流（最短时长 / 最低播放 / 标题与分区关键词）。 */
    fun filterVideos(
        list: List<BiliVideo>,
        minViews: Long = minPlayCount,
        minDur: Long = minDurationSec,
        keywordsRaw: String = filterKeywords,
    ): List<BiliVideo> {
        val kws = keywordsRaw.split(',', '，', ';', '；', '\n')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (minViews <= 0L && minDur <= 0L && kws.isEmpty()) return list
        return list.filter { v ->
            if (minViews > 0L && v.views in 1 until minViews) return@filter false
            if (minDur > 0L && v.durationSec in 1 until minDur) return@filter false
            if (kws.isNotEmpty()) {
                val hay = "${v.title} ${v.region.orEmpty()}".lowercase()
                if (kws.any { it in hay }) return@filter false
            }
            true
        }
    }

    fun recordSearch(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        searchHistory = (listOf(clean) + searchHistory.filter { it != clean }).take(12)
        persist()
    }

    fun clearSearchHistory() {
        searchHistory = emptyList()
        persist()
    }

    fun rememberQrKey(key: String) {
        pendingQrKey = key
        pendingQrAtMs = System.currentTimeMillis()
        persist()
    }

    fun resumeQrKey(): String? = pendingQrKey.takeIf {
        it.isNotBlank() && System.currentTimeMillis() - pendingQrAtMs < QR_TTL_MS
    }

    fun clearQrKey() {
        pendingQrKey = ""
        pendingQrAtMs = 0L
        persist()
    }

    fun toggleRegion(key: String, visible: Boolean) {
        val next = if (visible) visibleKeys + key else visibleKeys - key
        visibleKeys = if (next.isEmpty()) setOf(BiliRegions.recommended.first().key) else next
        persist()
    }

    fun changeQuality(q: BiliQuality) { quality = q; persist() }
    fun changePageSize(size: Int) { pageSize = size.coerceIn(10, 40); persist() }
    fun setDefaultTab(key: String) { defaultTabKey = key; persist() }
    fun changeSearchEnabled(enabled: Boolean) { searchEnabled = enabled; persist() }
    fun changeSessData(value: String) { sessData = value.trim(); persist() }
    fun changeVisitorCookie(value: String) { visitorCookie = value; persist() }
    fun changeDanmakuEnabled(enabled: Boolean) { danmakuEnabled = enabled; persist() }
    fun changeDanmakuFontScale(v: Float) { danmakuFontScale = v.coerceIn(0.55f, 1.25f); persist() }
    fun changeDanmakuOpacity(v: Float) { danmakuOpacity = v.coerceIn(0.35f, 1f); persist() }
    fun changeDanmakuLanes(v: Int) { danmakuLanes = v.coerceIn(4, 12); persist() }
    fun changeDanmakuSpeed(v: Int) { danmakuSpeedMs = v.coerceIn(4000, 16000); persist() }
    fun changeDanmakuTop(v: Boolean) { danmakuTopEnabled = v; persist() }
    fun changeDanmakuBottom(v: Boolean) { danmakuBottomEnabled = v; persist() }
    fun changeDanmakuBlockColorful(v: Boolean) { danmakuBlockColorful = v; persist() }
    fun changeDanmakuArea(v: Float) { danmakuArea = v.coerceIn(0.25f, 1f); persist() }
    fun changeGridColumns(v: Int) { gridColumns = v.coerceIn(3, 6); persist() }
    fun changeShowStats(v: Boolean) { showStats = v; persist() }
    fun changeCdnMode(v: BiliCdnMode) { cdnMode = v; persist() }
    fun changeVideoCodec(v: BiliVideoCodec) { videoCodec = v; persist() }
    fun changeAudioQuality(v: BiliAudioQuality) { audioQuality = v; persist() }
    fun changeCoverRatio(v: BiliCoverRatio) { coverRatio = v; persist() }
    fun changePlaybackMode(v: BiliPlaybackMode) { playbackMode = v; persist() }
    fun changeDefaultShowComments(v: Boolean) { defaultShowComments = v; persist() }
    fun changeMinPlayCount(v: Long) { minPlayCount = v.coerceAtLeast(0L); persist() }
    fun changeMinDurationSec(v: Long) { minDurationSec = v.coerceAtLeast(0L); persist() }
    fun changeFilterKeywords(v: String) { filterKeywords = v.trim(); persist() }
    fun changeSponsorBlock(v: Boolean) { sponsorBlockEnabled = v; persist() }

    fun applyLogin(cookie: String, jct: String, userId: Long, name: String, avatar: String) {
        authCookie = cookie.trim()
        csrf = jct.trim()
        mid = userId
        uname = name
        face = avatar
        val sd = Regex("SESSDATA=([^;]+)").find(authCookie)?.groupValues?.get(1).orEmpty()
        if (sd.isNotBlank()) sessData = sd
        pendingQrKey = ""
        pendingQrAtMs = 0L
        persist()
    }

    fun updateProfile(name: String, avatar: String) {
        uname = name
        face = avatar
        persist()
    }

    fun logout() {
        authCookie = ""
        csrf = ""
        mid = 0L
        uname = ""
        face = ""
        sessData = ""
        persist()
    }

    fun reset() {
        visibleKeys = BiliRegions.recommended.map { it.key }.toSet()
        quality = BiliQuality.Q720
        pageSize = 20
        defaultTabKey = DEFAULT_TAB
        searchEnabled = true
        danmakuEnabled = true
        danmakuFontScale = 0.78f
        danmakuOpacity = 1f
        danmakuLanes = 8
        danmakuSpeedMs = 8000
        danmakuTopEnabled = true
        danmakuBottomEnabled = true
        danmakuBlockColorful = false
        danmakuArea = 0.75f
        gridColumns = 4
        showStats = true
        cdnMode = BiliCdnMode.AUTO
        videoCodec = BiliVideoCodec.AVC
        audioQuality = BiliAudioQuality.AAC_192
        coverRatio = BiliCoverRatio.W16_9
        playbackMode = BiliPlaybackMode.CONTINUOUS
        defaultShowComments = false
        minPlayCount = 0L
        minDurationSec = 0L
        filterKeywords = ""
        sponsorBlockEnabled = false
        persist()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            val arr = JSONArray().apply { visibleKeys.forEach { put(it) } }
            val histArr = JSONArray().apply { searchHistory.forEach { put(it) } }
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_VISIBLE, arr.toString())
                .putInt(K_QUALITY, quality.qn)
                .putInt(K_PAGE_SIZE, pageSize)
                .putString(K_DEFAULT, defaultTabKey)
                .putBoolean(K_SEARCH, searchEnabled)
                .putString(K_SESSDATA, sessData)
                .putString(K_COOKIE, visitorCookie)
                .putString(K_AUTH, authCookie)
                .putString(K_CSRF, csrf)
                .putLong(K_MID, mid)
                .putString(K_UNAME, uname)
                .putString(K_FACE, face)
                .putBoolean(K_DANMAKU, danmakuEnabled)
                .putFloat(K_DM_SIZE, danmakuFontScale)
                .putFloat(K_DM_OPACITY, danmakuOpacity)
                .putInt(K_DM_LANES, danmakuLanes)
                .putInt(K_DM_SPEED, danmakuSpeedMs)
                .putBoolean(K_DM_TOP, danmakuTopEnabled)
                .putBoolean(K_DM_BOTTOM, danmakuBottomEnabled)
                .putBoolean(K_DM_BLOCK_COLOR, danmakuBlockColorful)
                .putFloat(K_DM_AREA, danmakuArea)
                .putInt(K_GRID, gridColumns)
                .putBoolean(K_STATS, showStats)
                .putString(K_CDN, cdnMode.id)
                .putString(K_CODEC, videoCodec.name)
                .putInt(K_AUDIO, audioQuality.id)
                .putString(K_RATIO, coverRatio.name)
                .putString(K_PLAY_MODE, playbackMode.name)
                .putBoolean(K_SHOW_COMMENTS, defaultShowComments)
                .putLong(K_MIN_PLAYS, minPlayCount)
                .putLong(K_MIN_DUR, minDurationSec)
                .putString(K_FILTER_KW, filterKeywords)
                .putBoolean(K_SPONSOR, sponsorBlockEnabled)
                .putString(K_SEARCH_HIST, histArr.toString())
                .putString(K_PENDING_KEY, pendingQrKey)
                .putLong(K_PENDING_AT, pendingQrAtMs)
                .apply()
        }.onFailure { Log.w(TAG, "保存 B 站设置失败：${it.message}") }
    }
}

object BiliSearchHub {
    var pending by mutableStateOf<BiliVideo?>(null)
        private set

    fun open(video: BiliVideo) {
        pending = video
    }

    fun consume(): BiliVideo? {
        val v = pending
        pending = null
        return v
    }
}
