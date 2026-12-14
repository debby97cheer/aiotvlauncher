package com.aiotvlauncher.data.douyin

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray

data class DouyinUserProfile(
    val userId: String,
    val secUserId: String,
    val nickname: String,
    val avatarUrl: String = "",
    val biography: String = "",
    val followerCount: Long = 0,
    val followingCount: Long = 0,
    val receivedLikeCount: Long = 0,
    val publishedCount: Long = 0,
    val likedCount: Long = 0,
    val isFollowed: Boolean = false,
)

data class DouyinBitRate(
    val gearName: String,
    val width: Int = 0,
    val height: Int = 0,
    val h264Urls: List<String> = emptyList(),
    val hevcUrls: List<String> = emptyList(),
    val defaultUrls: List<String> = emptyList(),
    val isHevc: Boolean = false,
)

data class DouyinVideo(
    val videoId: String,
    val description: String,
    val coverUrl: String,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val author: DouyinUserProfile? = null,
    val likeCount: Long = 0,
    val commentCount: Long = 0,
    val collectCount: Long = 0,
    val shareCount: Long = 0,
    val createdAtSec: Long = 0,
    val contentType: Int = 0,
    val isLiked: Boolean = false,
    val isCollected: Boolean = false,
    val danmakuToken: String = "",
    val bitRates: List<DouyinBitRate> = emptyList(),
    val h264Urls: List<String> = emptyList(),
    val hevcUrls: List<String> = emptyList(),
    val defaultUrls: List<String> = emptyList(),
) {
    /** 是否横屏视频（用于推荐流「过滤竖屏视频」开关）。 */
    val isLandscape: Boolean get() = width <= 0 || height <= 0 || width >= height
}

data class DouyinLiveRoom(
    val roomId: String,
    val title: String,
    val coverUrl: String = "",
    val viewerCountText: String = "",
    val owner: DouyinUserProfile? = null,
    val hlsStreams: Map<String, String> = emptyMap(),
    val flvStreams: Map<String, String> = emptyMap(),
    val status: Int = 0,
)

data class DouyinHotSearch(
    val word: String,
    val popularity: Long = 0,
    val rank: Int = 0,
)

data class DouyinDanmaku(
    val commentId: String,
    val text: String,
    val offsetMs: Long,
)

data class DouyinPage<T>(
    val items: List<T>,
    val nextCursor: Long = 0,
    val hasMore: Boolean = false,
)

enum class DouyinVideoQuality(val label: String) {
    AUTO("自动"),
    P1080("1080P"),
    P720("720P"),
    P480("480P"),
}

enum class DouyinDecoderStrategy(val label: String) {
    SMART("智能兼容"),
    H264_FIRST("H.264 优先"),
    FORCE_H264("强制 H.264"),
}

enum class DouyinBrowseMode(val label: String) {
    GRID("大屏网格"),
    DIRECT_FEED("直接刷视频"),
}

enum class DouyinLibraryTab(val label: String) {
    PUBLISHED("作品"),
    LIKED("喜欢"),
    COLLECTED("收藏"),
    FOLLOWING("关注"),
    HISTORY("历史"),
}

/** 抖音模块偏好设置（持久化到本地，参考 myDV 设置项）。 */
object DouyinSettings {
    private const val PREF = "nexttv_douyin_settings"
    private const val K_BROWSE = "browse_mode"
    private const val K_QUALITY = "quality"
    private const val K_DECODER = "decoder"
    private const val K_FILTER_VERTICAL = "filter_vertical"
    private const val K_SPEED = "speed"
    private const val K_DANMAKU_ON = "danmaku_on"
    private const val K_DANMAKU_FONT = "danmaku_font"
    private const val K_DANMAKU_ALPHA = "danmaku_alpha"
    private const val K_DANMAKU_SPEED = "danmaku_speed"
    private const val K_DANMAKU_AREA = "danmaku_area"
    private const val K_CLOCK = "show_clock"
    private const val K_AUTO_NEXT = "auto_next"
    private const val K_SEARCH_HISTORY = "search_history"
    private const val K_WATCHED = "watched_ids"

    val SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

    var browseMode by mutableStateOf(DouyinBrowseMode.GRID)
        private set
    var quality by mutableStateOf(DouyinVideoQuality.AUTO)
        private set
    var decoderStrategy by mutableStateOf(DouyinDecoderStrategy.H264_FIRST)
        private set
    var filterVertical by mutableStateOf(false)
        private set
    var playbackSpeed by mutableFloatStateOf(1.0f)
        private set
    var danmakuEnabled by mutableStateOf(true)
        private set
    var danmakuFontScale by mutableFloatStateOf(1.0f)
        private set
    var danmakuAlpha by mutableFloatStateOf(0.85f)
        private set
    var danmakuSpeed by mutableFloatStateOf(1.0f)
        private set
    var danmakuArea by mutableFloatStateOf(0.45f)
        private set
    var showClock by mutableStateOf(true)
        private set
    var autoPlayNext by mutableStateOf(true)
        private set
    var searchHistory by mutableStateOf<List<String>>(emptyList())
        private set

    private val watchedSet = LinkedHashSet<String>()
    @Volatile
    private var app: Context? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        browseMode = DouyinBrowseMode.entries.firstOrNull { it.name == p.getString(K_BROWSE, null) }
            ?: DouyinBrowseMode.GRID
        quality = DouyinVideoQuality.entries.firstOrNull { it.name == p.getString(K_QUALITY, null) }
            ?: DouyinVideoQuality.AUTO
        decoderStrategy = DouyinDecoderStrategy.entries.firstOrNull { it.name == p.getString(K_DECODER, null) }
            ?: DouyinDecoderStrategy.H264_FIRST
        filterVertical = p.getBoolean(K_FILTER_VERTICAL, false)
        playbackSpeed = p.getFloat(K_SPEED, 1.0f).coerceIn(0.5f, 3.0f)
        danmakuEnabled = p.getBoolean(K_DANMAKU_ON, true)
        danmakuFontScale = p.getFloat(K_DANMAKU_FONT, 1.0f).coerceIn(0.75f, 1.5f)
        danmakuAlpha = p.getFloat(K_DANMAKU_ALPHA, 0.85f).coerceIn(0.3f, 1.0f)
        danmakuSpeed = p.getFloat(K_DANMAKU_SPEED, 1.0f).coerceIn(0.6f, 1.6f)
        danmakuArea = p.getFloat(K_DANMAKU_AREA, 0.45f).coerceIn(0.25f, 1.0f)
        showClock = p.getBoolean(K_CLOCK, true)
        autoPlayNext = p.getBoolean(K_AUTO_NEXT, true)
        searchHistory = runCatching {
            val arr = JSONArray(p.getString(K_SEARCH_HISTORY, "[]") ?: "[]")
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
        synchronized(watchedSet) {
            watchedSet.clear()
            p.getString(K_WATCHED, "").orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { watchedSet.add(it) }
        }
    }

    fun chooseBrowseMode(mode: DouyinBrowseMode) { browseMode = mode; save { putString(K_BROWSE, mode.name) } }
    fun chooseQuality(q: DouyinVideoQuality) { quality = q; save { putString(K_QUALITY, q.name) } }
    fun chooseDecoder(d: DouyinDecoderStrategy) { decoderStrategy = d; save { putString(K_DECODER, d.name) } }
    fun chooseFilterVertical(on: Boolean) { filterVertical = on; save { putBoolean(K_FILTER_VERTICAL, on) } }
    fun chooseSpeed(s: Float) { playbackSpeed = s.coerceIn(0.5f, 3.0f); save { putFloat(K_SPEED, playbackSpeed) } }
    fun chooseDanmakuEnabled(on: Boolean) { danmakuEnabled = on; save { putBoolean(K_DANMAKU_ON, on) } }
    fun chooseDanmakuFontScale(v: Float) { danmakuFontScale = v.coerceIn(0.75f, 1.5f); save { putFloat(K_DANMAKU_FONT, danmakuFontScale) } }
    fun chooseDanmakuAlpha(v: Float) { danmakuAlpha = v.coerceIn(0.3f, 1.0f); save { putFloat(K_DANMAKU_ALPHA, danmakuAlpha) } }
    fun chooseDanmakuSpeed(v: Float) { danmakuSpeed = v.coerceIn(0.6f, 1.6f); save { putFloat(K_DANMAKU_SPEED, danmakuSpeed) } }
    fun chooseDanmakuArea(v: Float) { danmakuArea = v.coerceIn(0.25f, 1.0f); save { putFloat(K_DANMAKU_AREA, danmakuArea) } }
    fun chooseShowClock(on: Boolean) { showClock = on; save { putBoolean(K_CLOCK, on) } }
    fun chooseAutoPlayNext(on: Boolean) { autoPlayNext = on; save { putBoolean(K_AUTO_NEXT, on) } }

    fun addSearchHistory(keyword: String) {
        val k = keyword.trim()
        if (k.isEmpty()) return
        val next = (listOf(k) + searchHistory.filterNot { it == k }).take(16)
        searchHistory = next
        save { putString(K_SEARCH_HISTORY, JSONArray(next).toString()) }
    }

    fun clearSearchHistory() {
        searchHistory = emptyList()
        save { putString(K_SEARCH_HISTORY, "[]") }
    }

    fun markWatched(videoId: String) {
        if (videoId.isBlank()) return
        val serialized = synchronized(watchedSet) {
            watchedSet.remove(videoId)
            watchedSet.add(videoId)
            while (watchedSet.size > 300) {
                val it = watchedSet.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
            watchedSet.joinToString(",")
        }
        save { putString(K_WATCHED, serialized) }
    }

    fun isWatched(videoId: String): Boolean = synchronized(watchedSet) { videoId in watchedSet }

    fun clearWatched() {
        synchronized(watchedSet) { watchedSet.clear() }
        save { remove(K_WATCHED) }
    }

    private fun save(block: android.content.SharedPreferences.Editor.() -> Unit) {
        app?.getSharedPreferences(PREF, Context.MODE_PRIVATE)?.edit()?.apply(block)?.apply()
    }
}

fun formatDouyinCount(count: Long): String = when {
    count >= 100_000_000L -> String.format(java.util.Locale.US, "%.1f亿", count / 100_000_000.0)
    count >= 10_000L -> String.format(java.util.Locale.US, "%.1f万", count / 10_000.0)
    else -> count.toString()
}

fun formatDouyinDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val h = sec / 3600L
    val m = (sec % 3600L) / 60L
    val s = sec % 60L
    return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(java.util.Locale.US, "%02d:%02d", m, s)
}
