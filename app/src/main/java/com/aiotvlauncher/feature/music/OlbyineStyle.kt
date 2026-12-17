package com.aiotvlauncher.feature.music

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Olbyine Music TV / 宽屏设计令牌（100% 净室原创实现）：
 * 深邃暗底 `#0F1014` + 极简高对比卡片 `#1E1F26` + 标志性玫瑰粉 `#F2839E` / 柔紫 `#A89BCB`，
 * 电视焦点采用高反差亮白胶囊 `#F4F4F6` 配深墨字 `#111114`，低配电视零实时高斯模糊卡顿。
 */
internal object OlbyinePalette {
    val Bg = Color(0xFF0F1014)
    val Surface = Color(0xFF17181F)
    val Card = Color(0xFF21222A)
    val CardHover = Color(0xFF2C2E38)
    val Pill = Color(0x1EFFFFFF)
    val Border = Color(0x26FFFFFF)
    val TextPrimary = Color(0xFFF4F4F6)
    val TextSecondary = Color(0xFFA0A2AC)
    val TextMuted = Color(0xFF6E707A)
    val FocusBg = Color(0xFFF4F4F6)
    val FocusInk = Color(0xFF111114)
    val Pink = Color(0xFFF2839E)
    val PinkSoft = Color(0x33F2839E)
    val Purple = Color(0xFFA89BCB)
    val PurpleSoft = Color(0x2EA89BCB)
    val Mint = Color(0xFF4ADE80)
    val PanelDark = Color(0xEB111218)
}

/**
 * Olbyine 三态氛围沉浸背景（100% 净室原创，针对电视 60fps 与低配设备自适应优化）：
 * - [RadMusicPrefs.BackdropStyle.DYNAMIC]：三层暖色星云光晕慢速漫游旋转，切歌平滑变色；
 * - [RadMusicPrefs.BackdropStyle.RHYTHM]：动态流光 + 随播放态实时搏动的双声波呼吸光环 + 底部全宽多柱音频律动波形条；
 * - [RadMusicPrefs.BackdropStyle.MINIMAL]：极简克制单层渐变，零动画开销。
 */
@Composable
internal fun OlbyineFlowBackdrop(
    seedKey: String,
    style: RadMusicPrefs.BackdropStyle = RadMusicPrefs.BackdropStyle.RHYTHM,
    playing: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val wide = LocalConfiguration.current.screenWidthDp >= 720
    val targetPair = remember(seedKey, style) {
        when (style) {
            RadMusicPrefs.BackdropStyle.MONET -> Color(0xFF4F6F9C) to Color(0xFF9C768F)
            RadMusicPrefs.BackdropStyle.FADE -> Color(0xFF3E3B5C) to Color(0xFF1F2433)
            RadMusicPrefs.BackdropStyle.WANDER -> Color(0xFF284D7E) to Color(0xFF5D2F73)
            else -> {
                val presets = listOf(
                    Color(0xFF8A2E6A) to Color(0xFF284178),
                    Color(0xFF963458) to Color(0xFF452E7D),
                    Color(0xFF56327C) to Color(0xFF1E576D),
                    Color(0xFF8C413C) to Color(0xFF2D386E),
                    Color(0xFF2A587E) to Color(0xFF6E2F6A),
                    Color(0xFF70326E) to Color(0xFF2F4578),
                )
                val idx = (seedKey.hashCode().let { if (it < 0) -it else it }) % presets.size
                presets[idx]
            }
        }
    }
    val primaryGlow by animateColorAsState(targetPair.first, tween(900), label = "glow1")
    val secondaryGlow by animateColorAsState(targetPair.second, tween(900), label = "glow2")

    if (style == RadMusicPrefs.BackdropStyle.MINIMAL || (lowEnd && style == RadMusicPrefs.BackdropStyle.DYNAMIC)) {
        Box(
            modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(primaryGlow.copy(alpha = 0.52f), OlbyinePalette.Bg, secondaryGlow.copy(alpha = 0.44f)),
                    )
                )
        )
        return
    }

    val inf = rememberInfiniteTransition(label = "olbyineFlow")
    val flowPhase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (lowEnd) 26_000 else 18_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "olbyinePhase",
    )
    val beatPhase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "olbyineBeat",
    )
    val energy by animateFloatAsState(
        targetValue = if (playing) 1f else 0.08f,
        animationSpec = tween(420),
        label = "rhythmEnergy",
    )

    Box(
        modifier
            .fillMaxSize()
            .background(OlbyinePalette.Bg)
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val minDim = minOf(w, h).coerceAtLeast(1f)
            val pulseBoost = if (style == RadMusicPrefs.BackdropStyle.RHYTHM) {
                (0.5f + 0.5f * sin(beatPhase)) * energy
            } else {
                0f
            }

            // 星云 1
            val c1 = Offset(
                x = w * (0.28f + 0.16f * cos(flowPhase)),
                y = h * (0.26f + 0.14f * sin(flowPhase)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryGlow.copy(alpha = 0.62f + 0.14f * pulseBoost), Color.Transparent),
                    center = c1,
                    radius = minDim * (0.85f + 0.12f * pulseBoost),
                ),
                radius = minDim * (0.85f + 0.12f * pulseBoost),
                center = c1,
            )

            // 星云 2
            val c2 = Offset(
                x = w * (0.74f + 0.15f * sin(flowPhase * 0.85f)),
                y = h * (0.68f + 0.14f * cos(flowPhase * 0.85f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(secondaryGlow.copy(alpha = 0.60f + 0.12f * pulseBoost), Color.Transparent),
                    center = c2,
                    radius = minDim * (0.92f + 0.10f * pulseBoost),
                ),
                radius = minDim * (0.92f + 0.10f * pulseBoost),
                center = c2,
            )

            // 第三层柔粉高亮漂移光斑
            val c3 = Offset(
                x = w * (0.52f + 0.22f * cos(flowPhase * 1.3f + 1.1f)),
                y = h * (0.45f + 0.18f * sin(flowPhase * 1.1f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(OlbyinePalette.Pink.copy(alpha = 0.22f + 0.12f * pulseBoost), Color.Transparent),
                    center = c3,
                    radius = minDim * 0.68f,
                ),
                radius = minDim * 0.68f,
                center = c3,
            )

            // 律动模式：中央双声波呼吸光环 + 底部全宽律动音频柱状波形
            if (style == RadMusicPrefs.BackdropStyle.RHYTHM) {
                val center = Offset(w * 0.5f, h * 0.46f)
                val ring1R = minDim * (0.30f + 0.08f * pulseBoost)
                val ring2R = minDim * (0.44f + 0.11f * (1f - pulseBoost) * energy)
                drawCircle(
                    color = OlbyinePalette.Pink.copy(alpha = 0.12f * energy),
                    radius = ring1R,
                    center = center,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()),
                )
                drawCircle(
                    color = OlbyinePalette.Purple.copy(alpha = 0.09f * energy),
                    radius = ring2R,
                    center = center,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx()),
                )

                val bars = when {
                    lowEnd -> 16
                    wide -> 38
                    else -> 22
                }
                val gap = w / (bars + 2f)
                val barW = (gap * 0.46f).coerceIn(4f, 14f)
                val maxBarH = h * (if (wide) 0.19f else 0.13f)
                for (i in 0 until bars) {
                    val norm = (i.toFloat() / (bars - 1).coerceAtLeast(1))
                    val arch = sin(norm * PI).toFloat().coerceAtLeast(0.18f)
                    val wave1 = abs(sin(beatPhase * 1.5f + i * 0.55f))
                    val wave2 = abs(cos(beatPhase * 2.3f - i * 0.37f))
                    val hFrac = (0.12f + (0.62f * wave1 + 0.38f * wave2) * arch * energy).coerceIn(0.06f, 1f)
                    val bh = maxBarH * hFrac
                    val bx = gap * (i + 1.25f)
                    val by = h - bh
                    val barColor = if (i % 2 == 0) {
                        OlbyinePalette.Pink.copy(alpha = 0.24f * energy + 0.05f)
                    } else {
                        OlbyinePalette.Purple.copy(alpha = 0.22f * energy + 0.05f)
                    }
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset(bx, by),
                        size = Size(barW, bh),
                        cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                    )
                }
            }
        }
        // 柔和压暗蒙版保证前景色与双语歌词高可读性
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0x400A0B10), Color(0x52090A0E), Color(0x700A0B10))
                    )
                )
        )
    }
}

/**
 * Olbyine 玻璃拟态容器（用于玻璃封面播放卡片与底部玻璃播控坞）：
 * 半透明深色玻璃基底 + 对角线晶莹高光渐变边框，不依赖 Android 12+ RenderEffect，兼容 Android 5.0+ 全电视与手机。
 */
@Composable
internal fun OlbyineGlassCard(
    modifier: Modifier = Modifier,
    corner: Dp = 24.dp,
    fillAlpha: Float = 0.44f,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(corner)
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        Color(0xFF262838).copy(alpha = fillAlpha),
                        Color(0xFF151620).copy(alpha = (fillAlpha + 0.14f).coerceAtMost(0.86f)),
                    )
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color(0x66FFFFFF),
                        Color(0x16FFFFFF),
                        OlbyinePalette.Pink.copy(alpha = 0.34f),
                    )
                ),
                shape = shape,
            ),
        content = content,
    )
}

/** 小型封面内嵌 5 柱声纹律动指示条（播放态跳动，暂停静默）。 */
@Composable
internal fun OlbyineRhythmMiniBars(
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val inf = rememberInfiniteTransition(label = "miniBars")
    val phase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(1_100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "miniBarsPhase",
    )
    val energy by animateFloatAsState(if (playing) 1f else 0.15f, tween(280), label = "miniBarsEnergy")
    Canvas(modifier.size(width = 28.dp, height = 16.dp)) {
        val count = 5
        val gap = size.width / count
        val barW = gap * 0.55f
        for (i in 0 until count) {
            val v = (0.22f + 0.78f * abs(sin(phase + i * 0.9f)) * energy).coerceIn(0.18f, 1f)
            val bh = size.height * v
            drawRoundRect(
                color = if (i % 2 == 0) OlbyinePalette.Pink else OlbyinePalette.Purple,
                topLeft = Offset(i * gap + (gap - barW) / 2f, size.height - bh),
                size = Size(barW, bh),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}

/** Olbyine 极简胶囊按钮：常态柔灰半透，选中柔粉，电视焦点高反差白描边。 */
@Composable
internal fun OlbyinePill(
    label: String,
    selected: Boolean = false,
    accent: Boolean = false,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 18.dp,
        focusedScale = 1.04f,
        baseColor = when {
            accent -> OlbyinePalette.Pink
            selected -> OlbyinePalette.PinkSoft
            else -> OlbyinePalette.Pill
        },
        focusedColor = if (accent) OlbyinePalette.Pink else OlbyinePalette.CardHover,
        borderColor = when {
            accent -> Color.Transparent
            selected -> OlbyinePalette.Pink.copy(alpha = 0.8f)
            else -> Color.Transparent
        },
        focusedBorderColor = OlbyinePalette.FocusBg,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = when {
                accent -> OlbyinePalette.FocusInk
                selected -> OlbyinePalette.Pink
                else -> OlbyinePalette.TextPrimary
            },
            fontSize = 13.sp,
            fontWeight = if (selected || accent) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

/** Olbyine 方形封面架卡片（歌单 / 榜单通用，1:1 圆角封面 + 两行标题 + 副标题）。 */
@Composable
internal fun OlbyineSquareCard(
    title: String,
    subtitle: String? = null,
    coverUrl: String? = null,
    badge: String? = null,
    width: Dp? = 164.dp,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    val mod = if (width != null) Modifier.width(width) else Modifier.fillMaxWidth()
    FocusableTile(
        modifier = mod,
        corner = 14.dp,
        focusedScale = 1.05f,
        baseColor = OlbyinePalette.Card,
        focusedColor = OlbyinePalette.CardHover,
        borderColor = Color(0x18FFFFFF),
        focusedBorderColor = OlbyinePalette.FocusBg,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(OlbyinePalette.Surface),
                contentAlignment = Alignment.Center,
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = coverUrl,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    listOf(OlbyinePalette.PinkSoft, OlbyinePalette.PurpleSoft, OlbyinePalette.Card)
                                )
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = title.take(2),
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (!badge.isNullOrBlank()) {
                    Text(
                        text = badge,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xA6000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Column(Modifier.padding(horizontal = 10.dp, vertical = 9.dp)) {
                Text(
                    text = title,
                    color = OlbyinePalette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Olbyine 曲目行（序号 + 46dp 圆角封面 + 歌名/歌手·专辑 + 时长 + 收藏状态）。 */
@Composable
internal fun OlbyineTrackRow(
    track: MusicTrack,
    index: Int,
    active: Boolean = false,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val liked = MusicLibrary.isFavorite(track.id)
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.015f,
        baseColor = if (active) OlbyinePalette.PinkSoft else Color(0x10FFFFFF),
        focusedColor = OlbyinePalette.CardHover,
        borderColor = if (active) OlbyinePalette.Pink.copy(alpha = 0.65f) else Color.Transparent,
        focusedBorderColor = OlbyinePalette.FocusBg,
        focusRequester = focusRequester,
        onClick = onClick,
        onLongClick = onLongClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (active) "▶" else "%02d".format(index + 1),
                color = if (active) OlbyinePalette.Pink else OlbyinePalette.TextMuted,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier.width(28.dp),
            )
            MusicCover(
                url = track.cover,
                modifier = Modifier.size(44.dp),
                corner = 9.dp,
                fallbackText = track.title.ifBlank { "♪" },
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = if (active) OlbyinePalette.Pink else OlbyinePalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                val meta = listOfNotNull(
                    track.artist?.takeIf { it.isNotBlank() },
                    track.album?.takeIf { it.isNotBlank() },
                ).joinToString(" · ").ifBlank { "未知艺术家" }
                Text(
                    text = meta,
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (liked) {
                Text(
                    text = "♥",
                    color = OlbyinePalette.Pink,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            val dur = track.durationMs?.takeIf { it > 0L }?.let { formatDuration(it) }.orEmpty()
            if (dur.isNotEmpty()) {
                Text(
                    text = dur,
                    color = OlbyinePalette.TextMuted,
                    fontSize = 11.5.sp,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}

/** Olbyine 渐变氛围快捷卡（每日推荐 / 私人漫游 FM / 网易云 / 音源切换）。 */
@Composable
internal fun OlbyineHeroTile(
    glyph: String,
    title: String,
    subtitle: String,
    startColor: Color,
    endColor: Color,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 16.dp,
        focusedScale = 1.03f,
        baseColor = OlbyinePalette.Card,
        focusedColor = OlbyinePalette.CardHover,
        borderColor = Color(0x28FFFFFF),
        focusedBorderColor = OlbyinePalette.FocusBg,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(startColor, endColor)))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0x33FFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(glyph, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        color = Color(0xCCFFFFFF),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Olbyine 手机端悬浮毛玻璃底部 Dock。 */
@Composable
internal fun OlbyineMobileBottomBar(
    items: List<Triple<String, String, Boolean>>,
    onSelectIndex: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xF015161E))
            .border(1.dp, OlbyinePalette.Border, RoundedCornerShape(22.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { idx, (glyph, label, selected) ->
            FocusableTile(
                modifier = Modifier.weight(1f),
                corner = 16.dp,
                focusedScale = 1.03f,
                baseColor = if (selected) OlbyinePalette.PinkSoft else Color.Transparent,
                focusedColor = OlbyinePalette.CardHover,
                borderColor = if (selected) OlbyinePalette.Pink.copy(alpha = 0.65f) else Color.Transparent,
                focusedBorderColor = OlbyinePalette.FocusBg,
                onClick = { onSelectIndex(idx) },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = glyph,
                        color = if (selected) OlbyinePalette.Pink else OlbyinePalette.TextSecondary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        text = label,
                        color = if (selected) OlbyinePalette.Pink else OlbyinePalette.TextSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Olbyine 底部悬浮胶囊 MiniPlayer 条（自适应手机紧凑胶囊 + 电视完整主控条）。 */
@Composable
internal fun OlbyineMiniPlayerBar(
    onOpenFullscreen: () -> Unit,
    onOpenQueue: () -> Unit,
) {
    val cur = MusicPlayer.current ?: return
    val wide = LocalConfiguration.current.screenWidthDp >= 720
    val frac = progressOf(MusicPlayer.positionMs, MusicPlayer.durationMs)
    val liveLyric = remember(MusicPlayer.lyric, MusicPlayer.positionMs) {
        val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
        idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it].text }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xE61A1B23))
            .border(1.dp, OlbyinePalette.Border, RoundedCornerShape(18.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (wide) 12.dp else 8.dp, vertical = if (wide) 9.dp else 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FocusableTile(
                modifier = Modifier.weight(1f),
                corner = 12.dp,
                focusedScale = 1.01f,
                baseColor = Color.Transparent,
                focusedColor = OlbyinePalette.CardHover,
                focusedBorderColor = OlbyinePalette.FocusBg,
                onClick = onOpenFullscreen,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MusicCover(
                        url = MusicPlayer.coverUrl ?: cur.cover,
                        modifier = Modifier.size(if (wide) 44.dp else 40.dp),
                        corner = 10.dp,
                        fallbackText = cur.title.ifBlank { "♪" },
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = cur.title,
                            color = OlbyinePalette.TextPrimary,
                            fontSize = if (wide) 14.sp else 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        val sub = when {
                            MusicPlayer.loading -> "正在解析音源…"
                            !liveLyric.isNullOrBlank() && !wide -> liveLyric
                            else -> listOfNotNull(
                                cur.artist?.takeIf { it.isNotBlank() },
                                MusicPlayer.activeStreamLabel?.takeIf { it.isNotBlank() },
                            ).joinToString(" · ").ifBlank { "点击展开沉浸播放页" }
                        }
                        Text(
                            text = sub,
                            color = if (MusicPlayer.loading || (!liveLyric.isNullOrBlank() && !wide)) OlbyinePalette.Pink else OlbyinePalette.TextSecondary,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(if (wide) 8.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (wide) {
                    OlbyineMiniIconBtn("⏮", onClick = { MusicPlayer.prev() })
                }
                FocusableTile(
                    corner = 20.dp,
                    focusedScale = 1.06f,
                    baseColor = OlbyinePalette.Pink,
                    focusedColor = OlbyinePalette.FocusBg,
                    focusedBorderColor = OlbyinePalette.FocusBg,
                    onClick = { MusicPlayer.toggle() },
                ) {
                    Box(Modifier.size(if (wide) 40.dp else 36.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (MusicPlayer.playing) "❚❚" else "▶",
                            color = OlbyinePalette.FocusInk,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                OlbyineMiniIconBtn("⏭", onClick = { MusicPlayer.next() })
                if (wide) {
                    OlbyinePill("歌词 / 全屏", selected = false, onClick = onOpenFullscreen)
                    OlbyinePill("队列 ${MusicPlayer.queue.size}", selected = false, onClick = onOpenQueue)
                } else {
                    OlbyineMiniIconBtn("≡", onClick = onOpenQueue)
                }
            }
        }
        // 底部 2.5dp 细进度条
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .background(Color(0x22FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(frac.coerceIn(0f, 1f))
                    .height(2.5.dp)
                    .background(
                        Brush.horizontalGradient(listOf(OlbyinePalette.Pink, OlbyinePalette.Purple))
                    ),
            )
        }
    }
}

@Composable
private fun OlbyineMiniIconBtn(glyph: String, onClick: () -> Unit) {
    FocusableTile(
        corner = 18.dp,
        focusedScale = 1.06f,
        baseColor = OlbyinePalette.Pill,
        focusedColor = OlbyinePalette.CardHover,
        focusedBorderColor = OlbyinePalette.FocusBg,
        onClick = onClick,
    ) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            Text(glyph, color = OlbyinePalette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

internal fun formatPlayCount(cnt: Long): String = when {
    cnt >= 100_000_000L -> "%.1f亿".format(cnt / 100_000_000.0)
    cnt >= 10_000L -> "%.1f万".format(cnt / 10_000.0)
    cnt > 0L -> cnt.toString()
    else -> ""
}
