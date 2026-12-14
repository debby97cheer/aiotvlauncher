package com.aiotvlauncher.data.desktop

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.providers.LyricLine

/**
 * 应用页「桌面音乐模块」的显示与位置偏好。
 *
 * 与 [DesktopPrefs] 共用 `nexttv_prefs` 文件（key 前缀 `desk_music_`），
 * 变更立即触发 Compose 重组并异步落盘，支持：
 * - 随时显示 / 隐藏（默认显示在时钟模块旁边）；
 * - 基准位置预设（时钟旁 / 四角）+ 步长 + 遥控器方向微调 / 触屏拖拽自由移动。
 */
object DesktopMusicPrefs {

    enum class WidgetPos(val key: String, val label: String) {
        BESIDE_CLOCK("beside_clock", "时钟旁"),
        TOP_LEFT("top_left", "左上"),
        TOP_RIGHT("top_right", "右上"),
        BOTTOM_LEFT("bottom_left", "左下"),
        BOTTOM_RIGHT("bottom_right", "右下");

        companion object {
            fun of(key: String?): WidgetPos =
                entries.firstOrNull { it.key == key } ?: BESIDE_CLOCK
        }
    }

    private const val PREF = "nexttv_prefs"
    private const val K_VISIBLE = "desk_music_visible"
    private const val K_POS = "desk_music_pos"
    private const val K_OFF_X = "desk_music_off_x"
    private const val K_OFF_Y = "desk_music_off_y"
    private const val K_STEP = "desk_music_step"

    val STEPS = listOf(8, 16, 32, 48)
    private const val STEP_DEFAULT = 16
    internal const val OFFSET_MAX_X = 560f
    internal const val OFFSET_MAX_Y = 360f

    @Volatile
    private var app: Context? = null

    @Volatile
    private var initialized = false

    /** 是否在应用页显示桌面音乐模块（默认开启，可随时隐藏/恢复）。 */
    var visible by mutableStateOf(true)
        private set

    /** 基准位置（默认停靠在时间模块旁）。 */
    var pos by mutableStateOf(WidgetPos.BESIDE_CLOCK)
        private set

    /** 相对基准位置的自由平移量（dp，正数向右/向下）。 */
    var offsetX by mutableStateOf(0f)
        private set
    var offsetY by mutableStateOf(0f)
        private set

    /** 每次按方向微调移动的距离（dp）。 */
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

    /** 按当前步长微调一格（dx/dy ∈ {-1, 0, 1}）。 */
    fun nudge(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val (cx, cy) = clampOffset(offsetX + dx * step, offsetY + dy * step)
        offsetX = cx
        offsetY = cy
        persist()
    }

    /** 触屏拖拽时实时更新偏移（松手后调 [commitDrag] 落盘，避免每帧写盘）。 */
    fun dragBy(dxDp: Float, dyDp: Float) {
        val (cx, cy) = clampOffset(offsetX + dxDp, offsetY + dyDp)
        offsetX = cx
        offsetY = cy
    }

    fun commitDrag() {
        persist()
    }

    /** 遥控器原地移动模式按返回撤销时恢复原位。 */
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

    /** 限制平移范围，避免误操作把音乐模块挪出可视区找不回来。 */
    internal fun clampOffset(x: Float, y: Float): Pair<Float, Float> {
        val safeX = if (x.isFinite()) x.coerceIn(-OFFSET_MAX_X, OFFSET_MAX_X) else 0f
        val safeY = if (y.isFinite()) y.coerceIn(-OFFSET_MAX_Y, OFFSET_MAX_Y) else 0f
        return safeX to safeY
    }

    /** 计算当前播放进度对应的实时歌词行下标；无歌词返回 -1。 */
    internal fun activeLyricIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        val idx = lines.indexOfLast { it.timeMs <= positionMs }
        return if (idx < 0) 0 else idx
    }

    /** 将毫秒格式化为 `mm:ss`（供迷你进度条时间显示）。 */
    internal fun formatTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return "%d:%02d".format(m, s)
    }
}
