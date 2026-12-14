package com.aiotvlauncher.data.desktop

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 应用页「桌面继续观看模块」（聚合影视 / 动漫 / 短剧 / 红果）的显示与位置偏好。
 *
 * 与 [DesktopMusicPrefs] 一致，共用 `nexttv_prefs`（key 前缀 `desk_continue_`），
 * 支持显隐开关、基准位置预设、步长与自由移动微调。
 */
object DesktopContinuePrefs {

    enum class WidgetPos(val key: String, val label: String) {
        HEADER_RIGHT("header_right", "头部右侧"),
        BESIDE_CLOCK("beside_clock", "时钟旁"),
        TOP_LEFT("top_left", "左上"),
        TOP_RIGHT("top_right", "右上"),
        BOTTOM_LEFT("bottom_left", "左下"),
        BOTTOM_RIGHT("bottom_right", "右下");

        companion object {
            fun of(key: String?): WidgetPos =
                entries.firstOrNull { it.key == key } ?: HEADER_RIGHT
        }
    }

    private const val PREF = "nexttv_prefs"
    private const val K_VISIBLE = "desk_continue_visible"
    private const val K_POS = "desk_continue_pos"
    private const val K_OFF_X = "desk_continue_off_x"
    private const val K_OFF_Y = "desk_continue_off_y"
    private const val K_STEP = "desk_continue_step"

    val STEPS = listOf(8, 16, 32, 48)
    private const val STEP_DEFAULT = 16
    internal const val OFFSET_MAX_X = 560f
    internal const val OFFSET_MAX_Y = 360f

    @Volatile
    private var app: Context? = null

    @Volatile
    private var initialized = false

    /** 是否在应用页显示「继续观看」模块（默认开启，可随时隐藏/恢复）。 */
    var visible by mutableStateOf(true)
        private set

    var pos by mutableStateOf(WidgetPos.HEADER_RIGHT)
        private set

    var offsetX by mutableStateOf(0f)
        private set
    var offsetY by mutableStateOf(0f)
        private set

    var step by mutableStateOf(STEP_DEFAULT)
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            app = context.applicationContext
            val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            visible = p.getBoolean(K_VISIBLE, true)
            pos = WidgetPos.of(p.getString(K_POS, null))
            val (cx, cy) = clampOffset(p.getFloat(K_OFF_X, 0f), p.getFloat(K_OFF_Y, 0f))
            offsetX = cx
            offsetY = cy
            step = p.getInt(K_STEP, STEP_DEFAULT).takeIf { it in STEPS } ?: STEP_DEFAULT
            initialized = true
        }
    }

    fun chooseVisible(on: Boolean) {
        visible = on
        persist()
    }

    fun choosePos(next: WidgetPos) {
        pos = next
        offsetX = 0f
        offsetY = 0f
        persist()
    }

    fun chooseStep(next: Int) {
        if (next !in STEPS) return
        step = next
        persist()
    }

    fun nudge(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val (cx, cy) = clampOffset(offsetX + dx * step, offsetY + dy * step)
        offsetX = cx
        offsetY = cy
        persist()
    }

    fun dragBy(dxDp: Float, dyDp: Float) {
        val (cx, cy) = clampOffset(offsetX + dxDp, offsetY + dyDp)
        offsetX = cx
        offsetY = cy
    }

    fun commitDrag() {
        persist()
    }

    fun restoreOffset(x: Float, y: Float) {
        val (cx, cy) = clampOffset(x, y)
        offsetX = cx
        offsetY = cy
        persist()
    }

    fun resetOffset() {
        offsetX = 0f
        offsetY = 0f
        persist()
    }

    private fun persist() {
        val p = app?.getSharedPreferences(PREF, Context.MODE_PRIVATE) ?: return
        p.edit()
            .putBoolean(K_VISIBLE, visible)
            .putString(K_POS, pos.key)
            .putFloat(K_OFF_X, offsetX)
            .putFloat(K_OFF_Y, offsetY)
            .putInt(K_STEP, step)
            .apply()
    }

    internal fun clampOffset(x: Float, y: Float): Pair<Float, Float> {
        val safeX = if (x.isFinite()) x.coerceIn(-OFFSET_MAX_X, OFFSET_MAX_X) else 0f
        val safeY = if (y.isFinite()) y.coerceIn(-OFFSET_MAX_Y, OFFSET_MAX_Y) else 0f
        return safeX to safeY
    }
}
