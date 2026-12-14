package com.aiotvlauncher.feature.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/** 弹幕显示配置。由 B 站 / A 站设置页及播放器内弹幕参数面板提供，播放器实时按参数渲染。 */
data class DanmakuConfig(
    val lanes: Int = 8,
    val maxOnScreen: Int = 40,
    val durationMs: Float = 8_000f,
    val laneGapMs: Long = 2_500L,
    val fontScale: Float = 0.78f,
    val opacity: Float = 1f,
    val area: Float = 0.75f,
    val showTop: Boolean = true,
    val showBottom: Boolean = true,
    val blockColorful: Boolean = false,
)

/** 播放器层的弹幕条目。mode: 1..3 滚动、4 底部、5 顶部。 */
data class DanmakuItem(
    val timeMs: Long,
    val text: String,
    val color: Int,
    val fontSize: Int,
    val mode: Int = 1,
)

/**
 * 滚动弹幕叠加层。
 *
 * 播放器的进度状态每 500ms 才刷一次（`PlayerScreen` 的轮询），直接用它画弹幕会一顿一顿。
 * 所以这里用 `withFrameNanos` 自己推一个平滑时钟，每次播放器进度更新时再对齐一次，
 * 拖动进度条后不会产生累积漂移。
 *
 * 只画当前时刻前后 9 秒内的弹幕，最多 60 条、8 条轨道；
 * 早期把所有 500 条都塞进 Compose 树会让电视端掉帧。
 */
@Composable
fun DanmakuOverlay(
    items: List<DanmakuItem>,
    positionMs: Long,
    playing: Boolean,
    modifier: Modifier = Modifier,
    config: DanmakuConfig = DanmakuConfig(),
) {
    var smooth by remember { mutableFloatStateOf(positionMs.toFloat()) }

    // 播放器每 500ms 给一次精确位置，用它校准平滑时钟（含 seek）
    LaunchedEffect(positionMs) { smooth = positionMs.toFloat() }

    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        var last = System.nanoTime()
        while (isActive) {
            withFrameNanos { now ->
                val dt = (now - last) / 1_000_000f
                last = now
                if (dt in 0f..120f) smooth += dt
            }
        }
    }

    val textMeasurer = rememberTextMeasurer()

    // 排轨：同轨道两条弹幕至少隔开 laneGapMs，否则 500 条全挤在几行里会糊成一片。
    //
    // 关键：轨道**只按 items 分配一次**，绝不能把 smooth（每帧变化）放进 remember 的 key。
    // 之前的写法是 remember(items, smooth, config)，于是每帧都重排一次；当最早那条
    // 弹幕滑出显示窗口后，后面的弹幕会整体前移一条轨道 —— 表现出来就是
    // 「弹幕横着走一段，然后突然往上跳一格」（用户反馈的跳动问题）。
    val laneOf = remember(items, config) {
        val lanes = config.lanes.coerceIn(2, 16)
        val laneNext = LongArray(lanes) { 0L }
        val map = HashMap<DanmakuItem, Int>(items.size)
        items.sortedBy { it.timeMs }.forEach { item ->
            val lane = (0 until lanes).firstOrNull { laneNext[it] <= item.timeMs }
            if (lane != null) {
                laneNext[lane] = item.timeMs + config.laneGapMs
                map[item] = lane
            }
        }
        map
    }

    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val lanes = config.lanes.coerceIn(2, 16)
        val area = config.area.coerceIn(0.25f, 1.0f)
        val laneHeight = (h * area) / lanes
        var drawn = 0
        for (item in items) {
            if (drawn >= config.maxOnScreen) break
            if (item.mode == 5 && !config.showTop) continue
            if (item.mode == 4 && !config.showBottom) continue
            val t = (smooth - item.timeMs) / config.durationMs
            if (t < 0f || t > 1f) continue          // 不在显示时间窗内
            val lane = laneOf[item] ?: continue     // 没排到轨道的（挤不下）不画
            val base = if (config.blockColorful) Color.White else Color(item.color)
            val style = TextStyle(
                color = base.copy(alpha = base.alpha * config.opacity),
                fontSize = (item.fontSize.coerceIn(20, 34) * config.fontScale).sp,
                fontWeight = FontWeight.Medium,
            )
            val safeText = if (item.text.length > 80) item.text.take(80) else item.text
            if (safeText.isEmpty()) continue
            val layout = textMeasurer.measure(safeText, style)
            // 从右往左匀速移动：t=0 在右边缘外，t=1 完全移出左边缘
            val x = w - t * (w + layout.size.width)
            val y = 26f + lane * laneHeight
            if (x > -layout.size.width && x < w) {
                drawn++
                // 先描一层深色底再画正文，浅色画面上也能看清
                drawText(
                    textLayoutResult = layout,
                    color = Color(0xCC000000).copy(alpha = config.opacity),
                    topLeft = Offset(x + 1.5f, y + 1.5f),
                )
                drawText(textLayoutResult = layout, topLeft = Offset(x, y))
            }
        }
    }

}
