package com.aiotvlauncher.feature.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.ui.theme.Palette

/**
 * 播放器 OSD（on-screen display）层：底部控件行 + 画面叠加文字 + 格式化工具。
 *
 * 从 `PlayerScreen` 拆出来的原因：主文件原先 1157 行同时管生命周期、播放状态、
 * 七种控件、四种浮层、OSD 三档、进度上报。加音乐/弹幕时会失控。
 * 这里只放「画什么」，状态与副作用仍留在 [PlayerScreen]。
 */

/** 一个底部按钮。遥控器高亮由外层索引控制，指针点击直接执行。 */
internal data class CtrlItem(val label: String, val onClick: () -> Unit)

/** 播放速度档位，倍速按钮循环切换。 */
internal val SPEEDS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)

/** 画面比例。mode 传给 PlayerView 的 resizeMode。保持 3 档——拆分阶段不改行为。 */
internal enum class ResizeMode(val label: String, val mode: Int) {
    FIT("适应", androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT),
    FILL("填充", androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL),
    ZOOM("裁剪", androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    ;

    companion object {
        fun of(label: String): ResizeMode = entries.firstOrNull { it.label == label } ?: FIT
    }
}

/**
 * 底部控制层：标题 / 线路·集数 / 简介 / 进度条 / 时间 / 按钮行。
 *
 * @param rowFocused 按钮行是否持有焦点（遥控器进入按钮行的标志）
 * @param focusedIndex 当前高亮的按钮下标
 */
@Composable
internal fun PlayerControls(
    modifier: Modifier = Modifier,
    title: String,
    overview: String?,
    lineName: String,
    kind: String,
    episodeName: String,
    position: Long,
    duration: Long,
    bufferedPosition: Long = 0L,
    prefetchCount: Int = 0,
    controls: List<CtrlItem>,
    rowFocused: Boolean,
    focusedIndex: Int,
    buffering: Boolean = false,
    previewMs: Long? = null,
    previewBitmap: ImageBitmap? = null,
    previewLoading: Boolean = false,
    onScrubPreview: (Long?) -> Unit = {},
    onRowClick: (Int) -> Unit,
    onSeek: (Float) -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0x00000000), Color(0xD9000000), Color(0xF2000000))
                )
            )
            // 左右留白 48→32dp：底部按钮最多 13 个，之前「媒体信息 / ✕ 返回」
            // 被挤出屏幕右边。每边省 16dp，连同下面的按钮自身收紧一起解决。
            .padding(start = 32.dp, end = 32.dp, bottom = 26.dp, top = 60.dp),
    ) {
        Text(
            title,
            color = Palette.TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        val bufferedAheadSec = ((bufferedPosition - position).coerceAtLeast(0L) / 1000L).toInt()
        Text(
            buildList {
                add(if (buffering) "缓冲中 · $kind" else "播放 · $kind")
                if (bufferedAheadSec > 0) add("已缓 ${bufferedAheadSec}s")
                if (prefetchCount > 1 && kind == "HLS") add("${prefetchCount}路预读")
                if (lineName.isNotBlank()) add(lineName)
                if (episodeName.isNotBlank()) add(episodeName)
            }.joinToString("  ·  "),
            color = if (buffering) Palette.Accent else Palette.TextSecondary,
            fontSize = 11.sp,
        )
        overview?.takeIf { it.length > 8 }?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                it,
                color = Palette.TextMuted,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 860.dp).fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(12.dp))

        // 进度条：细轨 + 已缓冲轨 + 白色进度 + 圆点，支持点按与拖动实时预览帧
        val displayPos = previewMs ?: position
        val fraction = if (duration > 0) (displayPos.toFloat() / duration).coerceIn(0f, 1f) else 0f
        val bufferedFraction = if (duration > 0) {
            (bufferedPosition.toFloat() / duration).coerceIn(fraction, 1f)
        } else 0f
        var draggingFrac by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Float?>(null) }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val barWidth = maxWidth
            val previewW = 176.dp
            val previewH = 100.dp

            Column(Modifier.fillMaxWidth()) {
                if (previewMs != null && duration > 0L) {
                    val thumbX = barWidth * fraction
                    when {
                        previewBitmap != null -> {
                            val cardOffsetX = (thumbX - previewW / 2).coerceIn(0.dp, (barWidth - previewW).coerceAtLeast(0.dp))
                            Box(
                                modifier = Modifier
                                    .offset(x = cardOffsetX)
                                    .size(width = previewW, height = previewH)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xEE121216))
                                    .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = previewBitmap,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 5.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xC0000000))
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        "${formatTime(previewMs)} / ${formatTime(duration)}",
                                        color = Palette.TextPrimary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        previewLoading -> {
                            val loadW = 148.dp
                            val cardOffsetX = (thumbX - loadW / 2).coerceIn(0.dp, (barWidth - loadW).coerceAtLeast(0.dp))
                            Column(
                                modifier = Modifier
                                    .offset(x = cardOffsetX)
                                    .width(loadW)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xE6181A20))
                                    .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    formatTime(previewMs),
                                    color = Palette.TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    "正在加载预览帧…",
                                    color = Palette.TextSecondary,
                                    fontSize = 10.sp,
                                )
                            }
                        }
                        else -> {
                            // 流格式不支持抽帧时折叠为紧凑时间胶囊，不残留空白黑框
                            val pillW = 134.dp
                            val cardOffsetX = (thumbX - pillW / 2).coerceIn(0.dp, (barWidth - pillW).coerceAtLeast(0.dp))
                            Box(
                                modifier = Modifier
                                    .offset(x = cardOffsetX)
                                    .width(pillW)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0xE6181A20))
                                    .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "${formatTime(previewMs)} / ${formatTime(duration)}",
                                    color = Palette.TextPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(18.dp)
                        .pointerInput(duration) {
                            detectTapGestures { offset ->
                                if (duration > 0) {
                                    val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                    onScrubPreview((duration * frac).toLong())
                                    onSeek(frac)
                                }
                            }
                        }
                        .pointerInput(duration) {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    if (duration > 0) {
                                        val frac = (offset.x / size.width).coerceIn(0f, 1f)
                                        draggingFrac = frac
                                        onScrubPreview((duration * frac).toLong())
                                    }
                                },
                                onHorizontalDrag = { change, _ ->
                                    if (duration > 0) {
                                        change.consume()
                                        val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                        draggingFrac = frac
                                        onScrubPreview((duration * frac).toLong())
                                    }
                                },
                                onDragEnd = {
                                    val target = draggingFrac
                                    draggingFrac = null
                                    if (target != null && duration > 0) {
                                        onSeek(target)
                                    }
                                    onScrubPreview(null)
                                },
                                onDragCancel = {
                                    draggingFrac = null
                                    onScrubPreview(null)
                                },
                            )
                        },
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x33FFFFFF))
                    )
                    if (bufferedFraction > fraction) {
                        Box(
                            Modifier
                                .align(Alignment.CenterStart)
                                .fillMaxWidth(bufferedFraction)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Color(0x6BFFFFFF))
                        )
                    }
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxWidth(fraction)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0xFFFFFFFF))
                    )
                    if (fraction > 0f) {
                        Box(
                            Modifier
                                .align(Alignment.CenterStart)
                                .offset(x = (barWidth * fraction) - 5.5.dp)
                                .size(11.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                        )
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(formatTime(displayPos), color = Palette.TextSecondary, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            Text(
                "-${formatTime((duration - displayPos).coerceAtLeast(0L))}",
                color = Palette.TextSecondary,
                fontSize = 11.sp,
            )
        }

        Spacer(Modifier.height(10.dp))

        // 间距 8→5dp：13 个按钮之间能再省 36dp。
        // 锁定行高与按钮高度为 28dp：避免「❚❚ 暂停」与「▶︎ 播放」两个 Unicode 符号
        // 落在不同回退字体时行高相差几像素，把底部贴边对齐的控制条整体往上顶。
        Row(
            modifier = Modifier.height(28.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            controls.forEachIndexed { index, item ->
                CtrlChip(
                    label = item.label,
                    focused = rowFocused && index == focusedIndex,
                    // 手势 key 用稳定的索引而不是 label：像「语音字幕 开/关」这种
                    // label 会随状态变化的按钮，用 label 当 key 会导致 pointerInput
                    // 协程重建并重放一次点击（toggle 被调用两次，开完立刻被关）。
                    gestureKey = index,
                    onClick = { onRowClick(index) },
                )
            }
        }
    }
}

@Composable
private fun CtrlChip(label: String, focused: Boolean, gestureKey: Any, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) Color(0xFFFFFFFF) else Color(0x2EFFFFFF))
            .pointerInput(gestureKey) { detectTapGestures { onClick() } },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (focused) Color(0xFF111114) else Palette.TextPrimary,
            // 12→11sp、左右内边距 15→9dp、固定容器高 28dp + 关 includeFontPadding：
            // 单个按钮紧凑不裁切，且任何文字/符号切换都不会引起控制条纵向跳动。
            fontSize = 11.sp,
            lineHeight = 14.sp,
            maxLines = 1,
            softWrap = false,
            style = TextStyle(
                platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
            ),
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 9.dp),
        )
    }
}

/** 视频画面上叠字，加一层阴影，浅色场景也压得住。 */
@Composable
internal fun OsdText(text: String) {
    Text(
        text,
        color = Color(0xD9FFFFFF),
        fontSize = 12.sp,
        style = TextStyle(shadow = Shadow(Color(0xCC000000), Offset(0f, 1f), 4f)),
    )
}

/** 三档显隐：关闭 / 常显 / 跟随控件。 */
internal fun osdVisible(mode: PlayerPrefs.Osd, withControls: Boolean): Boolean = when (mode) {
    PlayerPrefs.Osd.OFF -> false
    PlayerPrefs.Osd.ON -> true
    PlayerPrefs.Osd.AUTO -> withControls
}

internal fun formatNetSpeed(bytesPerSec: Long): String = when {
    bytesPerSec < 1024 -> "$bytesPerSec B/s"
    bytesPerSec < 1024 * 1024 -> "%.0f KB/s".format(bytesPerSec / 1024.0)
    else -> "%.1f MB/s".format(bytesPerSec / 1048576.0)
}

internal fun formatSpeed(speed: Float): String =
    if (speed == 1f) "1.0x" else "%.2fx".format(speed)

internal fun formatTime(ms: Long): String {
    if (ms <= 0) return "00:00"
    val totalSeconds = ms / 1000
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
