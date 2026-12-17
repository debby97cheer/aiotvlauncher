package com.aiotvlauncher.feature.music

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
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
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import androidx.compose.ui.platform.LocalConfiguration
import kotlin.math.PI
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
 * Olbyine 低开销旋转流光背景（针对电视端做 60fps 性能优化，零实时模糊过绘）：
 * 根据歌曲标题哈希派生双层温暖氛围光晕，低内存设备自动降级为单层静态渐变。
 */
@Composable
internal fun OlbyineFlowBackdrop(
    seedKey: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    val pair = remember(seedKey) {
        val presets = listOf(
            Color(0xFF6B2D5C) to Color(0xFF293866),
            Color(0xFF7D3452) to Color(0xFF3E2D6B),
            Color(0xFF4B336B) to Color(0xFF20485C),
            Color(0xFF7A3F3B) to Color(0xFF2E355E),
            Color(0xFF2D4C6E) to Color(0xFF5A2F58),
            Color(0xFF5E315F) to Color(0xFF313C66),
        )
        val idx = (seedKey.hashCode().let { if (it < 0) -it else it }) % presets.size
        presets[idx]
    }
    if (lowEnd) {
        Box(
            modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(pair.first.copy(alpha = 0.55f), OlbyinePalette.Bg, pair.second.copy(alpha = 0.45f)),
                    )
                )
        )
        return
    }
    val inf = rememberInfiniteTransition(label = "olbyineFlow")
    val phase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 22_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "olbyinePhase",
    )
    val cx1 = 420f + cos(phase) * 220f
    val cy1 = 220f + sin(phase) * 140f
    val cx2 = 1320f + sin(phase * 0.8f) * 240f
    val cy2 = 660f + cos(phase * 0.8f) * 160f

    Box(
        modifier
            .fillMaxSize()
            .background(OlbyinePalette.Bg)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(pair.first.copy(alpha = 0.62f), Color.Transparent),
                        center = Offset(cx1, cy1),
                        radius = 900f,
                    )
                )
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(pair.second.copy(alpha = 0.58f), Color.Transparent),
                        center = Offset(cx2, cy2),
                        radius = 960f,
                    )
                )
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x52090A0E))
        )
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
