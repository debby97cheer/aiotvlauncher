package com.aiotvlauncher.feature.music

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RepeatMode
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Metrics

/**
 * Olbyine TV 沉浸式全屏音乐播放页（100% 净室原创）：
 * - 动态流光氛围背景；
 * - 宽屏 / TV 双栏：左 38% 呼吸缩放圆角封面 + 歌名/歌手/音质徽标，右 62% 大字号居中滚屏双语歌词；
 * - 窄屏手机：单击封面切换大字全屏歌词；
 * - 底部统一遥控/触屏双友好进度条与主控行 + 右侧滑出待播队列抽屉。
 */
@Composable
fun MusicPlayerPage(
    onClose: () -> Unit,
    onOpenSources: (() -> Unit)? = null,
) {
    val track = MusicPlayer.current
    val wide = LocalConfiguration.current.screenWidthDp >= 780
    var queueOpen by remember { mutableStateOf(false) }
    var mobileShowLyric by remember { mutableStateOf(false) }
    val playFocus = remember { FocusRequester() }

    BackHandler {
        if (queueOpen) {
            queueOpen = false
        } else {
            onClose()
        }
    }

    LaunchedEffect(Unit) {
        runCatching { playFocus.requestFocus() }
    }

    Box(Modifier.fillMaxSize()) {
        OlbyineFlowBackdrop(seedKey = track?.id ?: track?.title ?: "olbyine")

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (wide) 36.dp else 18.dp, vertical = if (wide) 22.dp else 14.dp),
        ) {
            // ── 顶部极简导航条 ───────────────────────────────────────────
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OlbyinePill("‹ 返回", onClick = onClose)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val qualityBadge = MusicPlayer.activeStreamLabel
                        ?: MusicSourceStore.active.name.take(10)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(OlbyinePalette.PinkSoft)
                            .border(1.dp, OlbyinePalette.Pink.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = if (MusicPlayer.loading) "正在解析音轨…" else qualityBadge,
                            color = OlbyinePalette.Pink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    if (onOpenSources != null) {
                        OlbyinePill("换源", onClick = {
                            onClose()
                            onOpenSources()
                        })
                    }
                    OlbyinePill("队列 ${MusicPlayer.queue.size}", selected = queueOpen) {
                        queueOpen = !queueOpen
                    }
                }
            }

            MusicPlayer.message?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = msg,
                    color = OlbyinePalette.Pink,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x88111218))
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            Spacer(Modifier.height(if (wide) 18.dp else 10.dp))

            // ── 中央双栏（TV/平板）或单栏（手机） ─────────────────────────
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (track == null) {
                    EmptyHint("当前播放队列为空")
                } else if (wide) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(36.dp),
                    ) {
                        // 左栏：呼吸封面 + 标题信息
                        Column(
                            modifier = Modifier.weight(0.40f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            OlbyinePlayerArtwork(
                                coverUrl = MusicPlayer.coverUrl ?: track.cover,
                                title = track.title,
                                playing = MusicPlayer.playing,
                                size = 252.dp,
                            )
                            Spacer(Modifier.height(22.dp))
                            Text(
                                text = track.title,
                                color = OlbyinePalette.TextPrimary,
                                fontSize = 23.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(6.dp))
                            val sub = listOfNotNull(
                                track.artist?.takeIf { it.isNotBlank() },
                                track.album?.takeIf { it.isNotBlank() },
                            ).joinToString(" · ").ifBlank { "未知艺术家" }
                            Text(
                                text = sub,
                                color = OlbyinePalette.TextSecondary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }

                        // 右栏：大字号滚动双语歌词
                        OlbyineLyricPane(
                            lines = MusicPlayer.lyric,
                            positionMs = MusicPlayer.positionMs,
                            modifier = Modifier.weight(0.60f).fillMaxHeight(),
                            onSeekTo = { MusicPlayer.seekTo(it) },
                        )
                    }
                } else {
                    if (mobileShowLyric) {
                        OlbyineLyricPane(
                            lines = MusicPlayer.lyric,
                            positionMs = MusicPlayer.positionMs,
                            modifier = Modifier.fillMaxSize(),
                            onSeekTo = { MusicPlayer.seekTo(it) },
                        )
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            FocusableTile(
                                corner = 24.dp,
                                focusedScale = 1.02f,
                                onClick = { mobileShowLyric = true },
                            ) {
                                OlbyinePlayerArtwork(
                                    coverUrl = MusicPlayer.coverUrl ?: track.cover,
                                    title = track.title,
                                    playing = MusicPlayer.playing,
                                    size = 210.dp,
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = track.title,
                                color = OlbyinePalette.TextPrimary,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = track.artist.orEmpty().ifBlank { "未知艺术家" },
                                color = OlbyinePalette.TextSecondary,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                            )
                            Spacer(Modifier.height(10.dp))
                            val curLine = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
                                .takeIf { it >= 0 }?.let { MusicPlayer.lyric[it].text }
                            Text(
                                text = curLine ?: "点击封面查看完整歌词",
                                color = OlbyinePalette.Pink,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // ── 底部进度条与主控按钮行 ───────────────────────────────────
            val pos = MusicPlayer.positionMs
            val dur = MusicPlayer.durationMs
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatDuration(pos),
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.width(46.dp),
                )
                TvSlider(
                    value = progressOf(pos, dur),
                    step = 0.04f,
                    onChange = { frac ->
                        if (dur > 0L) MusicPlayer.seekTo((dur * frac).toLong())
                    },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatDuration(dur),
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(46.dp),
                )
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val liked = track != null && MusicLibrary.isFavorite(track.id)
                OlbyinePill(
                    label = if (liked) "♥ 已收藏" else "♡ 收藏",
                    selected = liked,
                ) {
                    if (track != null) MusicLibrary.toggleFavorite(track)
                }
                Spacer(Modifier.width(12.dp))

                val modeLabel = when {
                    MusicPlayer.shuffle -> "随机播放"
                    MusicPlayer.repeatMode == RepeatMode.ONE -> "单曲循环"
                    MusicPlayer.repeatMode == RepeatMode.OFF -> "顺序播放"
                    else -> "列表循环"
                }
                OlbyinePill(modeLabel) {
                    if (MusicPlayer.shuffle) {
                        MusicPlayer.toggleShuffle()
                    } else if (MusicPlayer.repeatMode == RepeatMode.OFF) {
                        MusicPlayer.cycleRepeat()
                        MusicPlayer.toggleShuffle()
                    } else {
                        MusicPlayer.cycleRepeat()
                    }
                }
                Spacer(Modifier.width(18.dp))

                CircleButton("⏮", size = 48.dp, onClick = { MusicPlayer.prev() })
                Spacer(Modifier.width(16.dp))

                FocusableTile(
                    corner = 34.dp,
                    focusedScale = 1.07f,
                    baseColor = OlbyinePalette.FocusBg,
                    focusedColor = OlbyinePalette.Pink,
                    focusedBorderColor = OlbyinePalette.FocusBg,
                    focusRequester = playFocus,
                    onClick = { MusicPlayer.toggle() },
                ) {
                    Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (MusicPlayer.playing) "❚❚" else "▶",
                            color = OlbyinePalette.FocusInk,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.width(16.dp))

                CircleButton("⏭", size = 48.dp, onClick = { MusicPlayer.next() })
                if (wide) {
                    Spacer(Modifier.width(18.dp))
                    OlbyinePill("音量 -") { MusicPlayer.adjustVolume(-0.1f) }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = volumeLabel(MusicPlayer.volume),
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.width(38.dp),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.width(6.dp))
                    OlbyinePill("音量 +") { MusicPlayer.adjustVolume(+0.1f) }
                } else {
                    Spacer(Modifier.width(12.dp))
                    OlbyinePill(if (mobileShowLyric) "封面" else "歌词") {
                        mobileShowLyric = !mobileShowLyric
                    }
                }
            }
        }

        // ── 右侧滑出 Olbyine 待播队列面板 ────────────────────────────────
        if (queueOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66000000)),
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(if (wide) 420.dp else 320.dp)
                        .background(OlbyinePalette.PanelDark)
                        .border(1.dp, OlbyinePalette.Border)
                        .padding(18.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "待播清单（${MusicPlayer.queue.size}）",
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (MusicPlayer.queue.isNotEmpty()) {
                                OlbyinePill("清空") { MusicPlayer.clearQueue() }
                            }
                            OlbyinePill("关闭") { queueOpen = false }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        itemsIndexed(MusicPlayer.queue, key = { idx, t -> "q_${idx}_${t.id}" }) { idx, item ->
                            OlbyineTrackRow(
                                track = item,
                                index = idx,
                                active = idx == MusicPlayer.index,
                                onClick = { MusicPlayer.playAt(idx) },
                                onLongClick = { MusicPlayer.removeAt(idx) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OlbyinePlayerArtwork(
    coverUrl: String?,
    title: String,
    playing: Boolean,
    size: androidx.compose.ui.unit.Dp,
) {
    val scale by animateFloatAsState(
        targetValue = if (playing) 1.0f else 0.92f,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessLow),
        label = "olbyineArtworkScale",
    )
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(22.dp))
            .background(OlbyinePalette.Card)
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(22.dp)),
    ) {
        MusicCover(
            url = coverUrl,
            modifier = Modifier.size(size),
            corner = 22.dp,
            fallbackText = title.ifBlank { "♪" },
        )
    }
}

@Composable
private fun OlbyineLyricPane(
    lines: List<LyricLine>,
    positionMs: Long,
    modifier: Modifier = Modifier,
    onSeekTo: (Long) -> Unit,
) {
    if (lines.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("纯音乐或暂无同步歌词", color = OlbyinePalette.TextSecondary, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text("沉浸聆听当前音轨", color = OlbyinePalette.TextMuted, fontSize = 13.sp)
            }
        }
        return
    }
    val activeIdx = MusicLyric.activeIndex(lines, positionMs)
    val listState = rememberLazyListState()
    LaunchedEffect(activeIdx) {
        if (activeIdx >= 0) {
            val target = (activeIdx - 2).coerceAtLeast(0)
            runCatching { listState.animateScrollToItem(target) }
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 48.dp, horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        itemsIndexed(lines, key = { idx, l -> "lrc_${idx}_${l.timeMs}" }) { idx, line ->
            val isCurrent = idx == activeIdx
            val near = activeIdx >= 0 && kotlin.math.abs(idx - activeIdx) == 1
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 14.dp,
                focusedScale = 1.02f,
                baseColor = if (isCurrent) Color(0x16FFFFFF) else Color.Transparent,
                focusedColor = Color(0x28FFFFFF),
                focusedBorderColor = OlbyinePalette.Pink,
                onClick = { onSeekTo(line.timeMs) },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = line.text,
                        color = when {
                            isCurrent -> OlbyinePalette.TextPrimary
                            near -> Color(0x99F4F4F6)
                            else -> Color(0x55F4F4F6)
                        },
                        fontSize = if (isCurrent) 25.sp else 18.sp,
                        lineHeight = if (isCurrent) 34.sp else 26.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    )
                    if (!line.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = line.translation,
                            color = if (isCurrent) OlbyinePalette.Pink else Color(0x4DF2839E),
                            fontSize = if (isCurrent) 15.sp else 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}
