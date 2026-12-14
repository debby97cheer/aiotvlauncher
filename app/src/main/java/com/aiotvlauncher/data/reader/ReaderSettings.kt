package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/**
 * 阅读器的排版与阅读偏好（跨进程持久化）。
 *
 * ## 为什么要持久化
 * 之前这些值只是进程内变量：退出 App 再进，字号、主题、栏数全回到默认。
 * 用户在电视上被遥控器折磨着调好字号，结果下次还得再调一遍，很恼人。
 *
 * ## 字段范围
 * - 排版：字号 / 行距 / 主题 / 栏数
 * - 阅读方式：连续滚动 or 按屏翻页
 * - 每本 TXT 的编码选择（手动指定过的才记，自动识别的不记）
 */
object ReaderSettings {

    private const val TAG = "ReaderSettings"
    private const val PREF = "nexttv_reader_prefs"

    private const val K_FONT = "font_size"
    private const val K_LINE = "line_height"
    private const val K_THEME = "theme"
    private const val K_COLUMNS = "columns"
    private const val K_CONTINUOUS = "continuous"
    private const val K_CHARSET = "txt_charset"
    private const val K_COMIC_CONTINUOUS = "comic_continuous"
    private const val K_COMIC_ZOOM = "comic_zoom"

    private const val FONT_MIN = 14
    private const val FONT_MAX = 30

    /** 正文字号 sp。 */
    var fontSize by mutableIntStateOf(19)
        private set

    /** 行距 sp（约 1.7 倍字号）。 */
    var lineHeight by mutableIntStateOf(32)
        private set

    /** 0=深色 1=米色 2=纯黑。 */
    var theme by mutableIntStateOf(0)
        private set

    /** 正文栏数：1 或 2。 */
    var columns by mutableIntStateOf(1)
        private set

    /**
     * 是否连续滚动阅读（跨章自动接续）。
     *
     * 默认开启：这是这一版的主功能，且"往下滑就一直读"比"一屏一停"更接近看书。
     * 关掉后回到原来的按屏翻页行为（长按方向键逐屏推进）。
     */
    var continuous by mutableStateOf(true)
        private set

    /**
     * 漫画阅读方式：true = 纵向连续滚动（条漫友好，默认），false = 横向整页翻页。
     *
     * 与小说的 [continuous] 分开存：小说的连续滚动是"跨章接正文"，
     * 漫画的连续滚动是"整话图片一条竖着排"，两者的手感与失败模式都不一样，
     * 共用一个开关会让用户改小说设置时意外改掉漫画。
     */
    var comicContinuous by mutableStateOf(true)
        private set

    /** 漫画翻页模式的缩放档位：0=适应屏幕，1=1.5 倍，2=2 倍。 */
    var comicZoom by mutableIntStateOf(0)
        private set

    /** 缩放档位 → 倍数。 */
    val comicZoomScale: Float
        get() = when (comicZoom) {
            1 -> 1.5f
            2 -> 2f
            else -> 1f
        }

    /** 档位的可读名字，工具栏直接显示。 */
    val comicZoomLabel: String
        get() = when (comicZoom) {
            1 -> "1.5×"
            2 -> "2×"
            else -> "适应"
        }

    @Volatile private var app: Context? = null

    /** location → 编码名（只记用户手动指定过的）。 */
    private var charsetMap: MutableMap<String, String> = HashMap()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

        fontSize = p.getInt(K_FONT, 19).coerceIn(FONT_MIN, FONT_MAX)
        lineHeight = p.getInt(K_LINE, 32).coerceIn(16, 64)
        theme = p.getInt(K_THEME, 0).coerceIn(0, 2)
        columns = p.getInt(K_COLUMNS, 1).takeIf { it == 2 } ?: 1
        continuous = p.getBoolean(K_CONTINUOUS, true)
        comicContinuous = p.getBoolean(K_COMIC_CONTINUOUS, true)
        comicZoom = p.getInt(K_COMIC_ZOOM, 0).coerceIn(0, 2)
        // 双栏是"按屏翻页"的版式，和连续滚动互斥。
        // 这条不变量放在这里统一维护：两个开关任意顺序点都不会落到
        // "显示双栏但内容单栏在滚"这种不一致状态（实测踩过）。
        if (columns == 2) continuous = false

        val raw = p.getString(K_CHARSET, null)
        charsetMap = if (raw.isNullOrBlank()) {
            HashMap()
        } else {
            runCatching {
                val o = JSONObject(raw)
                HashMap<String, String>().apply {
                    o.keys().forEach { k -> put(k, o.optString(k)) }
                }
            }.getOrElse {
                Log.w(TAG, "编码偏好解析失败：${it.message}")
                HashMap()
            }
        }
    }

    // ───────────────────── 排版 ─────────────────────

    /** 字号变化时行距跟着走，避免出现"字大了但挤在一起"。 */
    fun applyFontSize(value: Int) {
        val v = value.coerceIn(FONT_MIN, FONT_MAX)
        fontSize = v
        lineHeight = (v * 1.7f).toInt().coerceIn(16, 64)
        persist()
    }

    fun applyTheme(value: Int) {
        theme = value.coerceIn(0, 2)
        persist()
    }

    fun applyColumns(value: Int) {
        columns = if (value == 2) 2 else 1
        if (columns == 2) continuous = false
        persist()
    }

    fun applyContinuous(value: Boolean) {
        continuous = value
        if (value) columns = 1
        persist()
    }

    fun applyComicContinuous(value: Boolean) {
        comicContinuous = value
        // 切回连续滚动时缩放没有意义（条漫本身按宽度铺满），归零避免"看着没放大"
        if (value) comicZoom = 0
        persist()
    }

    fun applyComicZoom(value: Int) {
        comicZoom = value.coerceIn(0, 2)
        persist()
    }

    // ───────────────────── 编码 ─────────────────────

    /**
     * 这本书用户指定的编码；null = 自动识别。
     *
     * 用 location（文件路径/地址）而不是 bookId 当键：
     * 同一本书被导入两次时路径相同，编码选择也能跟着走。
     */
    fun txtCharset(location: String): String? =
        charsetMap[location]?.takeIf { it.isNotBlank() }

    /**
     * 记下用户的选择。传 null 或 [TextCodec.AUTO] 表示回到自动。
     *
     * 自动不写入：如果哪天文件换了（用户重新导入同名文件），
     * 残留的手动编码会把新文件解成乱码，反而更难排查。
     */
    fun setTxtCharset(location: String, choice: String?) {
        if (choice.isNullOrBlank() || choice == TextCodec.AUTO) {
            charsetMap.remove(location)
        } else {
            charsetMap[location] = TextCodec.canonical(choice)
        }
        persist()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt(K_FONT, fontSize)
                .putInt(K_LINE, lineHeight)
                .putInt(K_THEME, theme)
                .putInt(K_COLUMNS, columns)
                .putBoolean(K_CONTINUOUS, continuous)
                .putBoolean(K_COMIC_CONTINUOUS, comicContinuous)
                .putInt(K_COMIC_ZOOM, comicZoom)
                .putString(
                    K_CHARSET,
                    JSONObject().apply { charsetMap.forEach { (k, v) -> put(k, v) } }.toString(),
                )
                .apply()
        }.onFailure { Log.w(TAG, "保存阅读偏好失败：${it.message}") }
    }
}
