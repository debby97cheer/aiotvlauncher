package com.aiotvlauncher.data.prefs

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 播放器相关设置。
 *
 * 用 Compose 的 mutableStateOf 存内存态，改完立刻生效（播放中的界面会跟着变），
 * 同时写 SharedPreferences，下次启动还在。
 */
object PlayerPrefs {

    private const val PREF = "nexttv_player"

    /**
     * 缓冲策略：直接映射到 ExoPlayer 的 `DefaultLoadControl`。
     *
     * 大屏上看剧时，网络抖动一次就卡一下最影响观感；但把缓冲开太大，
     * 起播又要等很久。所以做成三档让用户按自己的网络选，而不是写死一个值。
     */
    enum class BufferPolicy(
        val label: String,
        /** 低水位：低于此值持续拉流补缓（毫秒）。 */
        val minBufferMs: Int,
        /** 缓冲上限：达到此值暂停拉流省带宽（毫秒）。 */
        val maxBufferMs: Int,
        /** 起播前至少缓多少毫秒。 */
        val bufferForPlaybackMs: Int,
        /** 卡顿后补到多少毫秒立即恢复播放。 */
        val bufferForPlaybackAfterRebufferMs: Int,
        /** 点播 HLS 并发预读窗口大小（分片数）。 */
        val prefetchConcurrency: Int,
    ) {
        SPEED("极速起播（2 路预读）", 15_000, 45_000, 1_200, 2_500, 2),
        BALANCED("平衡流畅（3 路预读·默认）", 30_000, 90_000, 1_800, 3_500, 3),
        QUALITY("深度抗卡顿（4 路预读）", 45_000, 150_000, 2_500, 5_000, 4),
        UNLIMITED("无限缓冲（暂停持续缓·5h自动清）", 60_000, 300_000, 1_800, 3_500, 5),
        ;

        val isUnlimited: Boolean get() = this == UNLIMITED

        fun next(): BufferPolicy = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): BufferPolicy =
                entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: BALANCED
        }
    }

    /** 三态：关闭 / 一直显示 / 只在控件出现时显示。 */
    enum class Osd(val label: String) {
        OFF("关闭"),
        ON("显示"),
        AUTO("条件显示");

        fun next(): Osd = entries[(ordinal + 1) % entries.size]
    }

    /** 影片详情页背景展示模式。 */
    enum class DetailTrailerMode(val label: String) {
        AUTO_NETWORK("按网络自动（Wi-Fi / 有线播预告）"),
        ALWAYS_TRAILER("始终播放预告片"),
        POSTER_ONLY("仅显示海报背景"),
        ;

        fun next(): DetailTrailerMode = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): DetailTrailerMode =
                entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO_NETWORK
        }
    }

    /** 详情页预告片数据源偏好。 */
    enum class TrailerSource(val label: String) {
        AUTO("自动（豆瓣 → 猫眼 → B站）"),
        DOUBAN("仅豆瓣官方预告"),
        MAOYAN("仅猫眼电影预告"),
        BILI("仅 B 站预告"),
        ;

        fun next(): TrailerSource = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): TrailerSource =
                entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
        }
    }

    /** 时钟 */
    var clock by mutableStateOf(Osd.AUTO)
        private set

    /** 实时网速 */
    var netSpeed by mutableStateOf(Osd.OFF)
        private set

    /** 视频分辨率 */
    var resolution by mutableStateOf(Osd.AUTO)
        private set

    /** 一集播完自动接下一集。默认开启。 */
    var autoNext by mutableStateOf(true)
        private set

    /**
     * 一部剧播完后：优先自动接同名下一季，找不到下一季就随机无缝播另一部。
     * 默认开启；关闭后仍停在原来的「已看完」提示。
     */
    var autoNextSeries by mutableStateOf(true)
        private set

    /**
     * 提前多少秒开始预加载下一集。
     *
     * 为什么需要它：短剧一集往往只有 1–3 分钟，等播完再解析+解密，
     * 中间必然黑屏几秒。提前准备好，播完就只剩一次本地起播，观感是连续的。
     *
     * 0 表示不预加载（纯靠播完后现场加载）。默认 25 秒——短剧节奏快，
     * 太早预加载会浪费一次解密，太晚又来不及。
     */
    var preloadLeadSec by mutableIntStateOf(25)
        private set

    /** 起播缓冲策略。 */
    var bufferPolicy by mutableStateOf(BufferPolicy.BALANCED)
        private set

    /** 点播 HLS（.m3u8）多线程并发预读：打破单连接限速，默认开启。 */
    var hlsPrefetch by mutableStateOf(true)
        private set

    /** 详情页点击「播放」时自动优选最高画质、速度最快的源直接起播（关闭则先弹出选源抽屉）。默认开启。 */
    var directBestSource by mutableStateOf(true)
        private set

    /**
     * 是否显示「正在准备第 N 集」角标。
     *
     * 默认开：这是"切集不是卡死"的唯一提示，关掉后用户只能靠画面变化猜。
     * 但它确实会挡住左上角一小块画面，所以允许关。
     */
    var showPreloadHint by mutableStateOf(true)
        private set

    /** 默认画面比例：适应 / 填充 / 裁剪 */
    var resizeLabel by mutableStateOf("适应")
        private set

    /** 快进 / 快退步长（秒） */
    var seekStep by mutableIntStateOf(10)
        private set

    /** 详情页背景展示方式：按网络自动 / 始终播放预告 / 仅海报背景。 */
    var detailTrailerMode by mutableStateOf(DetailTrailerMode.AUTO_NETWORK)
        private set

    /** 详情页预告片数据源。 */
    var trailerSource by mutableStateOf(TrailerSource.AUTO)
        private set

    /** 播预告时是否将详情页文字/按钮下移到底部以免遮挡预告画面（false=默认不移动，true=自动下移，上键/上滑展开）。 */
    var detailTrailerLowerUi by mutableStateOf(false)
        private set

    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        clock = p.enumOf("clock", Osd.AUTO)
        netSpeed = p.enumOf("net_speed", Osd.OFF)
        resolution = p.enumOf("resolution", Osd.AUTO)
        autoNext = p.getBoolean("auto_next", true)
        autoNextSeries = p.getBoolean("auto_next_series", true)
        preloadLeadSec = p.getInt("preload_lead_sec", 25).coerceIn(0, 120)
        bufferPolicy = BufferPolicy.of(p.getString("buffer_policy", null))
        hlsPrefetch = p.getBoolean("hls_prefetch", true)
        directBestSource = p.getBoolean("direct_best_source", true)
        showPreloadHint = p.getBoolean("show_preload_hint", true)
        resizeLabel = p.getString("resize", "适应") ?: "适应"
        seekStep = p.getInt("seek_step", 10)
        detailTrailerMode = DetailTrailerMode.of(p.getString("detail_trailer_mode", null))
        trailerSource = TrailerSource.of(p.getString("trailer_source", null))
        detailTrailerLowerUi = p.getBoolean("detail_trailer_lower_ui", false)
        loaded = true
    }

    fun setClock(context: Context, value: Osd) = persist(context, "clock", value.name) { clock = value }
    fun setNetSpeed(context: Context, value: Osd) = persist(context, "net_speed", value.name) { netSpeed = value }
    fun setResolution(context: Context, value: Osd) = persist(context, "resolution", value.name) { resolution = value }
    fun setAutoNext(context: Context, value: Boolean) = persist(context, "auto_next", value) { autoNext = value }
    fun setAutoNextSeries(context: Context, value: Boolean) =
        persist(context, "auto_next_series", value) { autoNextSeries = value }
    fun setPreloadLeadSec(context: Context, value: Int) =
        persist(context, "preload_lead_sec", value.coerceIn(0, 120)) { preloadLeadSec = value.coerceIn(0, 120) }
    fun setBufferPolicy(context: Context, value: BufferPolicy) =
        persist(context, "buffer_policy", value.name) { bufferPolicy = value }
    fun setHlsPrefetch(context: Context, value: Boolean) =
        persist(context, "hls_prefetch", value) { hlsPrefetch = value }
    fun setDirectBestSource(context: Context, value: Boolean) =
        persist(context, "direct_best_source", value) { directBestSource = value }
    fun setShowPreloadHint(context: Context, value: Boolean) =
        persist(context, "show_preload_hint", value) { showPreloadHint = value }

    /** 预加载阈值可选项（秒）。设置页直接铺成胶囊，比让用户输数字省事。 */
    val preloadOptions: List<Int> = listOf(0, 10, 20, 30, 45, 60)

    /** 预加载阈值的可读描述。 */
    fun preloadLabel(sec: Int): String = when {
        sec <= 0 -> "关闭预加载"
        sec < 60 -> "提前 $sec 秒"
        else -> "提前 ${sec / 60} 分钟"
    }
    fun setResize(context: Context, value: String) = persist(context, "resize", value) { resizeLabel = value }
    fun setSeekStep(context: Context, value: Int) = persist(context, "seek_step", value) { seekStep = value }
    fun setDetailTrailerMode(context: Context, value: DetailTrailerMode) =
        persist(context, "detail_trailer_mode", value.name) { detailTrailerMode = value }
    fun setTrailerSource(context: Context, value: TrailerSource) =
        persist(context, "trailer_source", value.name) { trailerSource = value }
    fun setDetailTrailerLowerUi(context: Context, value: Boolean) =
        persist(context, "detail_trailer_lower_ui", value) { detailTrailerLowerUi = value }

    private fun persist(context: Context, key: String, value: Any, apply: () -> Unit) {
        apply()
        val editor = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
        when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
        }
        editor.apply()
    }

    private fun android.content.SharedPreferences.enumOf(key: String, fallback: Osd): Osd =
        runCatching { Osd.valueOf(getString(key, fallback.name) ?: fallback.name) }.getOrDefault(fallback)
}
