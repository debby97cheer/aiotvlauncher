package com.aiotvlauncher.feature.music

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlin.math.abs

object RadColors {
    val OnSurface = Color(0xFFE4DFED)
    val OnSurfaceVariant = Color(0xFFC7BFD5)
    val Outline = Color(0xFF948DA5)
    val Success = Color(0xFF4BCE97)
    val BadgeHiRes = Color(0xFFFFD479)
    val BadgeLossless = Color(0xFF7EE2C0)
    val BadgeHigh = Color(0xFF8EC7FF)
}

@Composable
fun TvSlider(
    value: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    step: Float = 0.02f,
    trackHeight: Dp = 6.dp,
    accent: Color = RadMusicPrefs.theme.primary,
    focusRequester: FocusRequester? = null,
    armToAdjust: Boolean = false,
    onFocusChange: (Boolean) -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }
    var adjusting by remember { mutableStateOf(false) }
    val pct by animateFloatAsState(
        targetValue = value.coerceIn(0f, 1f),
        animationSpec = tween(120),
        label = "sliderPct",
    )
    val fr = focusRequester ?: remember { FocusRequester() }
    val barHeight = if (focused) trackHeight + 2.dp else trackHeight
    val canAdjust = !armToAdjust || adjusting

    Box(
        modifier = modifier
            .focusRequester(fr)
            .onFocusChanged {
                if (focused != it.isFocused) {
                    focused = it.isFocused
                    if (!it.isFocused) adjusting = false
                    onFocusChange(it.isFocused)
                }
            }
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (armToAdjust) {
                            adjusting = !adjusting
                            true
                        } else false
                    }
                    Key.DirectionLeft -> if (canAdjust) {
                        onChange((value - step).coerceIn(0f, 1f)); true
                    } else false
                    Key.DirectionRight -> if (canAdjust) {
                        onChange((value + step).coerceIn(0f, 1f)); true
                    } else false
                    else -> false
                }
            }
            .focusable()
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(barHeight)
                .clip(CircleShape)
                .background(if (focused) Color(0x40FFFFFF) else Color(0x28FFFFFF))
                .then(
                    if (focused) {
                        val ringColor = if (adjusting) accent else Palette.FocusRing
                        Modifier.border(1.5.dp, ringColor, CircleShape)
                    } else Modifier
                ),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(pct)
                    .height(barHeight)
                    .clip(CircleShape)
                    .background(accent)
            )
        }
    }
}

@Composable
fun CircleButton(
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    primary: Boolean = false,
    fontSize: Int = 16,
    baseColor: Color? = null,
    corner: Dp? = null,
) {
    val theme = RadMusicPrefs.theme
    // rad-music 播放键用 MD3 Squircle 圆角方形（radius 16..24dp）
    val resolvedCorner = corner ?: if (primary) (size * 0.34f) else (size / 2)
    val bg = baseColor ?: if (primary) theme.primary else Color(0x16FFFFFF)
    val fg = if (primary) theme.onPrimary else RadColors.OnSurface
    FocusableTile(
        modifier = modifier.size(size),
        corner = resolvedCorner,
        focusedScale = 1.07f,
        baseColor = bg,
        focusedColor = if (primary) theme.primary else theme.surfaceHigh,
        borderColor = Color.Transparent,
        focusedBorderColor = Color.White,
        onClick = onClick,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                glyph,
                color = fg,
                fontSize = fontSize.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun MusicCover(
    url: String?,
    modifier: Modifier = Modifier,
    corner: Dp = 12.dp,
    fallbackText: String = "♪",
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(corner),
) {
    val theme = RadMusicPrefs.theme
    val coverFallback = remember(theme) {
        Brush.linearGradient(listOf(theme.primaryContainer, theme.surfaceCard))
    }
    Box(
        modifier
            .clip(shape)
            .background(coverFallback),
        contentAlignment = Alignment.Center,
    ) {
        if (!url.isNullOrBlank()) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                fallbackText.take(1),
                color = theme.onSecondaryContainer,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun SectionHeader(title: String, trailing: String? = null) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = RadColors.OnSurface,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (trailing != null) {
            Spacer(Modifier.width(10.dp))
            Text(trailing, color = RadColors.Outline, fontSize = 12.sp)
        }
    }
}

@Composable
fun MusicCaption(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = RadColors.OnSurfaceVariant,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        modifier = modifier.padding(vertical = 2.dp),
    )
}

@Composable
fun TinyTag(
    text: String,
    color: Color = RadColors.OnSurfaceVariant,
    bgColor: Color = color.copy(alpha = 0.14f),
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bgColor)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

/**
 * Rad Music MD3 曲目行（minHeight 64dp，8dp 封面圆角，高亮使用 `secondaryContainer`）。
 */
@Composable
fun TrackRow(
    track: MusicTrack,
    position: Int,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isFavorite: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val theme = RadMusicPrefs.theme
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = if (isCurrent) theme.secondaryContainer else Color.Transparent,
        focusedColor = theme.surfaceHigh,
        borderColor = if (isCurrent) theme.primary.copy(alpha = 0.45f) else Color.Transparent,
        focusedBorderColor = theme.primary,
        onClick = onClick,
        onLongClick = onLongClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(30.dp), contentAlignment = Alignment.CenterStart) {
                if (isCurrent) {
                    Text(
                        if (isPlaying) "❚❚" else "▶\uFE0E",
                        color = theme.primary,
                        fontSize = 11.sp,
                    )
                } else {
                    Text(
                        position.toString().padStart(2, '0'),
                        color = RadColors.Outline,
                        fontSize = 12.sp,
                    )
                }
            }
            MusicCover(
                url = track.cover,
                modifier = Modifier.size(46.dp),
                corner = 8.dp,
                fallbackText = track.title,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isFavorite) {
                        Text("★ ", color = RadColors.BadgeHiRes, fontSize = 11.sp)
                    }
                    Text(
                        track.title,
                        color = if (isCurrent) theme.onSecondaryContainer else RadColors.OnSurface,
                        fontSize = 14.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOfNotNull(track.artist, track.album).joinToString(" · ").ifBlank { "未知歌手" },
                        color = if (isCurrent) theme.onSecondaryContainer.copy(alpha = 0.85f) else RadColors.OnSurfaceVariant,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(8.dp))
                    TinyTag(
                        text = RadMusicPrefs.preferredQualityLabel,
                        color = RadColors.BadgeLossless,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            track.durationMs?.let {
                Text(formatDuration(it), color = RadColors.Outline, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun ChartCard(
    title: String,
    subtitle: String,
    cover: String?,
    onClick: () -> Unit,
    tint: Color = RadMusicPrefs.theme.primaryContainer,
) {
    val theme = RadMusicPrefs.theme
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        focusedScale = 1.03f,
        baseColor = theme.surfaceCard,
        focusedColor = theme.surfaceHigh,
        borderColor = theme.outlineVariant.copy(alpha = 0.5f),
        focusedBorderColor = theme.primary,
        onClick = onClick,
    ) {
        Column(Modifier.padding(10.dp)) {
            val tintBrush = remember(tint, theme) {
                Brush.linearGradient(listOf(tint, theme.primaryContainer, theme.surface))
            }
            val bottomScrim = remember {
                Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0x99000000))
            }
            Box(Modifier.fillMaxWidth().height(108.dp)) {
                if (cover.isNullOrBlank()) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(8.dp))
                            .background(tintBrush)
                    )
                } else {
                    MusicCover(
                        url = cover,
                        modifier = Modifier.fillMaxSize(),
                        corner = 8.dp,
                        fallbackText = title,
                    )
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(8.dp))
                        .background(bottomScrim)
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                title,
                color = RadColors.OnSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                color = RadColors.OnSurfaceVariant,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun EmptyHint(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxSize().padding(vertical = 60.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(text, color = RadColors.Outline, fontSize = 13.sp)
    }
}

@Composable
fun ChipRow(
    items: List<String>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    selected: String? = null,
) {
    val theme = RadMusicPrefs.theme
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { item ->
            val active = item == selected
            FocusableTile(
                corner = 999.dp,
                focusedScale = 1.03f,
                baseColor = if (active) theme.secondaryContainer else theme.surfaceCard,
                focusedColor = theme.surfaceHigh,
                borderColor = if (active) theme.primary else theme.outlineVariant.copy(alpha = 0.6f),
                focusedBorderColor = theme.primary,
                onClick = { onPick(item) },
            ) {
                Text(
                    item,
                    color = if (active) theme.onSecondaryContainer else RadColors.OnSurfaceVariant,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                )
            }
        }
    }
}

fun formatDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return "%d:%02d".format(m, s)
}

fun progressOf(position: Long, duration: Long): Float =
    if (duration <= 0) 0f else (position.toFloat() / duration).coerceIn(0f, 1f)

fun volumeLabel(v: Float): String = "${(v * 100).toInt()}%"

fun nearly(a: Float, b: Float): Boolean = abs(a - b) < 0.005f
