package com.aiotvlauncher.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 与系统 ViewConfiguration.getLongPressTimeout() 对齐，遥控器手感才一致。 */
private const val LONG_PRESS_MS = 500L

/**
 * 电视端统一的"焦点卡片"：获得焦点时放大 + 描边 + 提亮。
 * 遥控器只在有 focus 的组件之间移动，所以每个可点区域都必须走这里。
 * 单击/长按在这里自己处理：Compose 没有 KeyLongPress 事件，
 * 长按必须靠"按下 -> 计时 -> 抬起"自己判定。
 */
@Composable
fun FocusableTile(
    modifier: Modifier = Modifier,
    corner: Dp = 18.dp,
    focusedScale: Float = 1.06f,
    baseColor: Color = Color.Transparent,
    focusedColor: Color = Palette.SurfaceFocus,
    borderColor: Color = Color.Transparent,
    focusedBorderColor: Color = Palette.FocusRing,
    onFocused: (Boolean) -> Unit = {},
    onClick: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    clipContent: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var longPressFired by remember { mutableStateOf(false) }
    var longPressJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val fallbackFocus = remember { FocusRequester() }
    val selfFocus = focusRequester ?: fallbackFocus

    val context = LocalContext.current
    val perfTier = remember(context, com.aiotvlauncher.data.prefs.DevicePerf.mode) {
        com.aiotvlauncher.data.prefs.DevicePerf.effectiveTier(context)
    }
    val lowEnd = perfTier == com.aiotvlauncher.data.prefs.PerfTier.LOW
    val highEnd = perfTier == com.aiotvlauncher.data.prefs.PerfTier.HIGH

    // ★ 不要把动画 State 用 by 解构到组合作用域，全部在 graphicsLayer / drawWithContent 绘制阶段读 `.value`，
    // 保证每帧 0 重组、高配设备 120fps 丝滑。
    val scale = when (perfTier) {
        com.aiotvlauncher.data.prefs.PerfTier.LOW -> null
        com.aiotvlauncher.data.prefs.PerfTier.BALANCED -> animateFloatAsState(
            targetValue = if (focused) focusedScale else 1f,
            animationSpec = tween(durationMillis = 140),
            label = "tileScale",
        )
        com.aiotvlauncher.data.prefs.PerfTier.HIGH -> animateFloatAsState(
            targetValue = if (focused) focusedScale else 1f,
            animationSpec = spring(
                dampingRatio = 0.68f,
                stiffness = 380f,
            ),
            label = "tileScaleHigh",
        )
    }
    val focusProgress = if (highEnd) {
        animateFloatAsState(
            targetValue = if (focused) 1f else 0f,
            animationSpec = tween(durationMillis = 240),
            label = "tileGlowProgress",
        )
    } else null
    val shape = remember(corner) { RoundedCornerShape(corner) }

    fun isConfirm(key: Key): Boolean =
        key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

    Box(
        modifier = modifier
            .then(if (highEnd && focused) Modifier.zIndex(1f) else Modifier)
            .then(
                if (scale != null) Modifier.graphicsLayer {
                    val s = scale.value
                    scaleX = s
                    scaleY = s
                    if (focusProgress != null) {
                        val p = focusProgress.value
                        translationY = -2.5.dp.toPx() * p
                        if (p > 0.01f) {
                            shadowElevation = 14.dp.toPx() * p
                            this.shape = shape
                            ambientShadowColor = focusedBorderColor.copy(alpha = 0.45f * p)
                            spotShadowColor = focusedBorderColor.copy(alpha = 0.55f * p)
                        }
                    }
                } else Modifier
            )
            .focusRequester(selfFocus)
            .onFocusChanged {
                if (focused != it.isFocused) {
                    focused = it.isFocused
                    onFocused(it.isFocused)
                    if (!it.isFocused) {
                        longPressJob?.cancel()
                        longPressJob = null
                    }
                }
            }
            .onKeyEvent { event ->
                when {
                    event.type == KeyEventType.KeyDown && isConfirm(event.key) -> {
                        if (onLongClick != null) {
                            longPressFired = false
                            longPressJob?.cancel()
                            longPressJob = scope.launch {
                                delay(LONG_PRESS_MS)
                                longPressFired = true
                                onLongClick.invoke()
                            }
                        }
                        true
                    }

                    event.type == KeyEventType.KeyUp && isConfirm(event.key) -> {
                        longPressJob?.cancel()
                        longPressJob = null
                        if (!longPressFired) onClick()
                        longPressFired = false
                        true
                    }

                    event.type == KeyEventType.KeyDown && event.key == Key.Menu && onLongClick != null -> {
                        onLongClick.invoke()
                        true
                    }

                    else -> false
                }
            }
            .focusable()
            // 鼠标/触屏：模拟器上没遥控器，点击和长按要能用。
            // 点击同时把焦点挪过来——否则输入法弹着的时候点别处，键盘不会收。
            .pointerInput(onClick, onLongClick) {
                detectTapGestures(
                    onTap = {
                        runCatching { selfFocus.requestFocus() }
                        onClick()
                    },
                    onLongPress = {
                        runCatching { selfFocus.requestFocus() }
                        onLongClick?.invoke()
                    },
                )
            }
            .then(if (clipContent) Modifier.clip(shape) else Modifier)
            // 底色在内容之下、描边盖在内容之上（drawWithContent）：
            // 海报卡片内部的 AsyncImage 是铺满整卡的不透明位图，用 drawBehind 时白框全被封面挡住，
            // 在低配机关闭缩放动画后就完全看不出选中了哪部电影。
            // 放到 drawContent() 之后绘制即可稳稳显露在封面最上层，且只在绘制阶段读 focused，不触发重组。
            .drawWithContent {
                val radiusPx = corner.toPx()
                val cr = androidx.compose.ui.geometry.CornerRadius(radiusPx, radiusPx)
                val bg = if (focused) focusedColor else baseColor
                if (bg != Color.Transparent) drawRoundRect(color = bg, cornerRadius = cr)
                drawContent()
                // 高配档位专属：聚焦瞬间斜向镜面掠光 + 极克制的顶部柔光反射（纯绘制阶段，零重组）
                if (focusProgress != null) {
                    val p = focusProgress.value
                    if (p > 0.02f) {
                        val sheenSweep = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.16f * (1f - kotlin.math.abs(p * 2f - 1f)).coerceAtLeast(0f)),
                                Color.Transparent,
                            ),
                            start = Offset(size.width * (p * 1.4f - 0.4f), 0f),
                            end = Offset(size.width * (p * 1.4f + 0.25f), size.height),
                        )
                        drawRoundRect(brush = sheenSweep, cornerRadius = cr)
                        val topRim = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.12f * p),
                                Color.Transparent,
                            ),
                            startY = 0f,
                            endY = size.height * 0.35f,
                        )
                        drawRoundRect(brush = topRim, cornerRadius = cr)
                    }
                }
                val stroke = (if (focused) (if (lowEnd) 3.dp else 2.5.dp) else 1.dp).toPx()
                val line = if (focused) focusedBorderColor else borderColor
                if (line != Color.Transparent) {
                    if (focused && line.alpha > 0.7f) {
                        val innerStroke = 1.dp.toPx()
                        val innerInset = stroke + innerStroke / 2f
                        drawRoundRect(
                            color = Color(0x80000000),
                            topLeft = Offset(innerInset, innerInset),
                            size = androidx.compose.ui.geometry.Size(
                                (size.width - stroke * 2f - innerStroke).coerceAtLeast(0f),
                                (size.height - stroke * 2f - innerStroke).coerceAtLeast(0f),
                            ),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                                (radiusPx - innerInset).coerceAtLeast(0f),
                            ),
                            style = Stroke(width = innerStroke),
                        )
                    }
                    // 描边**内缩半个线宽**再画：
                    // Stroke 默认以路径为中心，一半落在组件外被 clip 裁掉，
                    // 只剩半条线 —— 圆角处表现为"上下各一道很亮的白弧、左右几乎没有"。
                    // 内缩之后线宽完整落在可视区内，四边粗细一致。
                    val inset = stroke / 2f
                    drawRoundRect(
                        color = line,
                        topLeft = Offset(inset, inset),
                        size = androidx.compose.ui.geometry.Size(
                            (size.width - stroke).coerceAtLeast(0f),
                            (size.height - stroke).coerceAtLeast(0f),
                        ),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                            (radiusPx - inset).coerceAtLeast(0f),
                        ),
                        style = Stroke(width = stroke),
                    )
                }
            },
        content = content,
    )
}

/** 半透明玻璃底板。 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    color: Color = Palette.Glass,
    borderColor: Color = Palette.Hairline,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(corner)
    Box(
        modifier = modifier
            .clip(shape)
            .background(color, shape)
            .border(1.dp, borderColor, shape),
        content = content,
    )
}
