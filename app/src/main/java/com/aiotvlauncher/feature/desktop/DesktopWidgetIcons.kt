package com.aiotvlauncher.feature.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette

internal enum class DesktopPlayGlyph { PREV, PLAY, PAUSE, NEXT, LOADING }

private val IconShadowColor = Color(0x88000000)

/**
 * 桌面小组件统一等比圆形符号按钮：
 * 固定 1:1 正圆（`corner = buttonSize / 2`）+ 克制 `1.06f` 等比缩放，
 * 避免非正方形矩形按钮在遥控器聚焦放大时出现拉伸变形或被父容器裁边。
 */
@Composable
internal fun DesktopCircleIconButton(
    description: String,
    buttonSize: Dp,
    active: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    FocusableTile(
        modifier = modifier
            .size(buttonSize)
            .semantics { contentDescription = description },
        corner = buttonSize / 2,
        focusedScale = 1.06f,
        baseColor = if (active) Palette.FocusGreen else Color.Transparent,
        focusedColor = if (active) Palette.FocusGreen else Color(0x36FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Box(
            modifier = Modifier.size(buttonSize),
            contentAlignment = Alignment.Center,
        ) {
            icon()
        }
    }
}

/** 移动符号（四向箭头十字） / 确认符号（勾选 ✓）。 */
@Composable
internal fun DesktopMoveSymbol(
    confirming: Boolean,
    modifier: Modifier = Modifier.size(13.dp),
    tint: Color = Color(0xEBFFFFFF),
) {
    Canvas(modifier) {
        val strokePx = (size.minDimension * 0.125f).coerceAtLeast(1.4f)
        val shadowShift = Offset(0f, size.minDimension * 0.06f)
        if (confirming) {
            fun DrawScope.drawCheck(color: Color, offset: Offset) {
                val p = Path().apply {
                    moveTo(size.width * 0.18f + offset.x, size.height * 0.54f + offset.y)
                    lineTo(size.width * 0.42f + offset.x, size.height * 0.78f + offset.y)
                    lineTo(size.width * 0.84f + offset.x, size.height * 0.26f + offset.y)
                }
                drawPath(
                    path = p,
                    color = color,
                    style = Stroke(width = strokePx * 1.15f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            drawCheck(IconShadowColor, shadowShift)
            drawCheck(tint, Offset.Zero)
        } else {
            fun DrawScope.drawArrows(color: Color, offset: Offset) {
                val cx = size.width * 0.5f + offset.x
                val cy = size.height * 0.5f + offset.y
                val m = size.minDimension * 0.12f
                val tip = size.minDimension * 0.21f
                // 十字主轴
                drawLine(color, Offset(cx, m + offset.y), Offset(cx, size.height - m + offset.y), strokePx, StrokeCap.Round)
                drawLine(color, Offset(m + offset.x, cy), Offset(size.width - m + offset.x, cy), strokePx, StrokeCap.Round)
                // 上箭头
                drawLine(color, Offset(cx, m + offset.y), Offset(cx - tip * 0.7f, m + tip * 0.75f + offset.y), strokePx, StrokeCap.Round)
                drawLine(color, Offset(cx, m + offset.y), Offset(cx + tip * 0.7f, m + tip * 0.75f + offset.y), strokePx, StrokeCap.Round)
                // 下箭头
                drawLine(color, Offset(cx, size.height - m + offset.y), Offset(cx - tip * 0.7f, size.height - m - tip * 0.75f + offset.y), strokePx, StrokeCap.Round)
                drawLine(color, Offset(cx, size.height - m + offset.y), Offset(cx + tip * 0.7f, size.height - m - tip * 0.75f + offset.y), strokePx, StrokeCap.Round)
                // 左箭头
                drawLine(color, Offset(m + offset.x, cy), Offset(m + tip * 0.75f + offset.x, cy - tip * 0.7f), strokePx, StrokeCap.Round)
                drawLine(color, Offset(m + offset.x, cy), Offset(m + tip * 0.75f + offset.x, cy + tip * 0.7f), strokePx, StrokeCap.Round)
                // 右箭头
                drawLine(color, Offset(size.width - m + offset.x, cy), Offset(size.width - m - tip * 0.75f + offset.x, cy - tip * 0.7f), strokePx, StrokeCap.Round)
                drawLine(color, Offset(size.width - m + offset.x, cy), Offset(size.width - m - tip * 0.75f + offset.x, cy + tip * 0.7f), strokePx, StrokeCap.Round)
            }
            drawArrows(IconShadowColor, shadowShift)
            drawArrows(tint, Offset.Zero)
        }
    }
}

/** 关闭 / 隐藏符号（对称几何 ×）。 */
@Composable
internal fun DesktopCloseSymbol(
    modifier: Modifier = Modifier.size(11.dp),
    tint: Color = Color(0xE0FFFFFF),
) {
    Canvas(modifier) {
        val strokePx = (size.minDimension * 0.145f).coerceAtLeast(1.5f)
        val pad = size.minDimension * 0.18f
        val shift = Offset(0f, size.minDimension * 0.07f)
        fun DrawScope.drawCross(color: Color, offset: Offset) {
            drawLine(color, Offset(pad + offset.x, pad + offset.y), Offset(size.width - pad + offset.x, size.height - pad + offset.y), strokePx, StrokeCap.Round)
            drawLine(color, Offset(size.width - pad + offset.x, pad + offset.y), Offset(pad + offset.x, size.height - pad + offset.y), strokePx, StrokeCap.Round)
        }
        drawCross(IconShadowColor, shift)
        drawCross(tint, Offset.Zero)
    }
}

/** 播放控制矢量符号（上一曲 / 播放 / 暂停 / 下一曲 / 加载中），像素级居中不依赖系统字体。 */
@Composable
internal fun DesktopPlaySymbol(
    glyph: DesktopPlayGlyph,
    modifier: Modifier = Modifier.size(14.dp),
    tint: Color = Color.White,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val shift = Offset(0f, h * 0.06f)

        fun DrawScope.drawGlyph(color: Color, offset: Offset) {
            when (glyph) {
                DesktopPlayGlyph.PLAY -> {
                    // 视觉重心微右偏 6%，三角形在圆框内绝对居中不变形
                    val p = Path().apply {
                        moveTo(w * 0.28f + offset.x, h * 0.16f + offset.y)
                        lineTo(w * 0.84f + offset.x, h * 0.50f + offset.y)
                        lineTo(w * 0.28f + offset.x, h * 0.84f + offset.y)
                        close()
                    }
                    drawPath(p, color = color)
                }
                DesktopPlayGlyph.PAUSE -> {
                    val barW = w * 0.22f
                    val barH = h * 0.66f
                    val top = h * 0.17f + offset.y
                    val r = CornerRadius(barW * 0.35f, barW * 0.35f)
                    drawRoundRect(color, topLeft = Offset(w * 0.22f + offset.x, top), size = Size(barW, barH), cornerRadius = r)
                    drawRoundRect(color, topLeft = Offset(w * 0.56f + offset.x, top), size = Size(barW, barH), cornerRadius = r)
                }
                DesktopPlayGlyph.PREV -> {
                    val barW = w * 0.13f
                    val barH = h * 0.60f
                    val top = h * 0.20f + offset.y
                    val r = CornerRadius(barW * 0.4f, barW * 0.4f)
                    drawRoundRect(color, topLeft = Offset(w * 0.16f + offset.x, top), size = Size(barW, barH), cornerRadius = r)
                    val p = Path().apply {
                        moveTo(w * 0.82f + offset.x, h * 0.20f + offset.y)
                        lineTo(w * 0.34f + offset.x, h * 0.50f + offset.y)
                        lineTo(w * 0.82f + offset.x, h * 0.80f + offset.y)
                        close()
                    }
                    drawPath(p, color = color)
                }
                DesktopPlayGlyph.NEXT -> {
                    val p = Path().apply {
                        moveTo(w * 0.18f + offset.x, h * 0.20f + offset.y)
                        lineTo(w * 0.66f + offset.x, h * 0.50f + offset.y)
                        lineTo(w * 0.18f + offset.x, h * 0.80f + offset.y)
                        close()
                    }
                    drawPath(p, color = color)
                    val barW = w * 0.13f
                    val barH = h * 0.60f
                    val top = h * 0.20f + offset.y
                    val r = CornerRadius(barW * 0.4f, barW * 0.4f)
                    drawRoundRect(color, topLeft = Offset(w * 0.71f + offset.x, top), size = Size(barW, barH), cornerRadius = r)
                }
                DesktopPlayGlyph.LOADING -> {
                    val radius = w * 0.09f
                    val cy = h * 0.50f + offset.y
                    drawCircle(color, radius = radius, center = Offset(w * 0.24f + offset.x, cy))
                    drawCircle(color, radius = radius, center = Offset(w * 0.50f + offset.x, cy))
                    drawCircle(color, radius = radius, center = Offset(w * 0.76f + offset.x, cy))
                }
            }
        }

        drawGlyph(IconShadowColor, shift)
        drawGlyph(tint, Offset.Zero)
    }
}
