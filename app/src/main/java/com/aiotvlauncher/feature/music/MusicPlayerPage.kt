package com.aiotvlauncher.feature.music

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.music.RadMusicPrefs.RadPlayerMode
import com.aiotvlauncher.data.music.RepeatMode
import kotlinx.coroutines.delay

/**
 * Rad Music 全屏双模式播放页（移植 `zbl201054/rad-music` `.player-page`）：
 * 1. **壁纸沉浸模式（`COVER_WALLPAPER`，默认）**：全屏高清封面衬底 + 4 段纵向暗角遮罩 +
 *    底部居中歌名/单行高亮动态歌词 + 纯白进度条 + 白色 Squircle 主播放键 + 透明玻璃控制胶囊；
 * 2. **歌词分栏模式（`LYRIC_SPLIT`）**：左栏大封面 + 音质胶囊 + 控制区，右栏主题主色高亮实时滚动歌词。
 */
@Composable
fun MusicPlayerPage(
    showPlaylist: Boolean,
    onTogglePlaylist: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val track = MusicPlayer.current
    val lyric = MusicPlayer.lyric
    val theme = RadMusicPrefs.theme
    var mode by remember { mutableStateOf(RadMusicPrefs.playerMode) }
    var currentLine by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()

    LaunchedEffect(lyric, MusicPlayer.positionMs) {
        if (lyric.isNotEmpty()) {
            val idx = lyric.indexOfLast { it.timeMs <= MusicPlayer.positionMs }
            currentLine = if (idx < 0) 0 else idx
        }
    }
    LaunchedEffect(currentLine, mode) {
        if (mode == RadPlayerMode.LYRIC_SPLIT && lyric.isNotEmpty()) {
            runCatching {
                listState.animateScrollToItem((currentLine - 2).coerceAtLeast(0))
            }
        }
    }

    LaunchedEffect(MusicPlayer.message) {
        if (MusicPlayer.message != null) {
            delay(3200)
            MusicPlayer.clearMessage()
        }
    }

    if (track == null) {
        Box(
            Modifier.fillMaxSize().background(theme.surface),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("还没有正在播放的歌曲", color = RadColors.OnSurfaceVariant, fontSize = 16.sp)
                Spacer(Modifier.height(14.dp))
                com.aiotvlauncher.feature.media.SmallButton("返回", onClick = onClose)
            }
        }
        return
    }

    val coverUrl = MusicPlayer.coverUrl ?: track.cover
    val sourceName = MusicSourceStore.byKey(track.sourceKey ?: "")?.name ?: MusicSourceStore.active.name

    Box(Modifier.fillMaxSize().background(theme.surface)) {
        if (mode == RadPlayerMode.COVER_WALLPAPER) {
            // ── 模式 A：壁纸沉浸模式 ──────────────────────────────────────
            if (!coverUrl.isNullOrBlank()) {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            val wallScrim = remember {
                Brush.verticalGradient(
                    0f to Color(0x75000000),
                    0.28f to Color(0x26000000),
                    0.62f to Color(0x6B000000),
                    1f to Color(0xDE000000),
                )
            }
            Box(Modifier.fillMaxSize().background(wallScrim))

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 48.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // 顶部：关闭 / 正在播放 / 队列
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    com.aiotvlauncher.feature.media.SmallButton("‹ 收起", onClick = onClose)
                    Text(
                        "正在播放 · $sourceName · ${RadMusicPrefs.preferredQualityLabel}",
                        color = Color(0xCCFFFFFF),
                        fontSize = 12.sp,
                        letterSpacing = 1.sp,
                    )
                    com.aiotvlauncher.feature.media.SmallButton("队列 ${MusicPlayer.queue.size}", onClick = onTogglePlaylist)
                }

                // 底部居中：歌名 + 单行高对比动态歌词 + 纯白进度条 + 白色 Squircle 主播放键
                Column(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        track.title,
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        listOfNotNull(track.artist, track.album).joinToString(" · ").ifBlank { "未知歌手" },
                        color = Color(0xBFFFFFFF),
                        fontSize = 13.sp,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(14.dp))

                    val activeLyric = lyric.getOrNull(currentLine)
                    Text(
                        text = activeLyric?.text ?: if (MusicPlayer.loading) "正在获取歌词…" else "纯音乐或暂无歌词",
                        color = Color.White,
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    activeLyric?.translation?.takeIf { it.isNotBlank() }?.let { tr ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = tr,
                            color = Color(0xC0FFFFFF),
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    RadControlsStrip(
                        accent = Color.White,
                        whitePrimaryFab = true,
                        mode = mode,
                        onToggleMode = {
                            val next = mode.toggle()
                            mode = next
                            RadMusicPrefs.setPlayerMode(context, next)
                        },
                        onTogglePlaylist = onTogglePlaylist,
                    )
                }
            }
        } else {
            // ── 模式 B：歌词分栏模式 ──────────────────────────────────────
            Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "正在播放 · $sourceName",
                        color = theme.primary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    com.aiotvlauncher.feature.media.SmallButton("✕ 收起", onClick = onClose)
                }

                Spacer(Modifier.height(12.dp))

                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                    MusicCover(
                        url = coverUrl,
                        modifier = Modifier.fillMaxHeight().aspectRatio(1f),
                        corner = 26.dp,
                        fallbackText = track.title,
                    )

                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Text(
                            track.title,
                            color = RadColors.OnSurface,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                listOfNotNull(track.artist, track.album).joinToString(" · ").ifBlank { "未知歌手" },
                                color = RadColors.OnSurfaceVariant,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(Modifier.width(10.dp))
                            TinyTag(RadMusicPrefs.preferredQualityLabel, RadColors.BadgeLossless)
                        }
                        Spacer(Modifier.height(14.dp))
                        if (lyric.isEmpty()) {
                            Text(
                                if (MusicPlayer.loading) "正在加载歌词…" else "暂无同步歌词",
                                color = RadColors.Outline,
                                fontSize = 14.sp,
                            )
                        } else {
                            LazyColumn(Modifier.weight(1f), state = listState) {
                                itemsIndexed(lyric) { i, line ->
                                    val active = i == currentLine
                                    Column(Modifier.padding(vertical = 5.dp)) {
                                        Text(
                                            line.text,
                                            color = if (active) theme.primary else RadColors.OnSurfaceVariant.copy(alpha = 0.65f),
                                            fontSize = if (active) 19.sp else 15.sp,
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                            lineHeight = 26.sp,
                                        )
                                        line.translation?.let { tr ->
                                            Text(
                                                tr,
                                                color = if (active) theme.onSecondaryContainer else RadColors.Outline,
                                                fontSize = if (active) 13.sp else 12.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                RadControlsStrip(
                    accent = theme.primary,
                    whitePrimaryFab = false,
                    mode = mode,
                    onToggleMode = {
                        val next = mode.toggle()
                        mode = next
                        RadMusicPrefs.setPlayerMode(context, next)
                    },
                    onTogglePlaylist = onTogglePlaylist,
                )
            }
        }

        MusicPlayer.message?.let {
            Text(
                it,
                color = RadColors.BadgeHiRes,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xB3000000))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }

        AnimatedVisibility(
            visible = showPlaylist,
            enter = fadeIn() + slideInHorizontally { it / 2 },
            exit = fadeOut() + slideOutHorizontally { it / 2 },
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            QueuePanel(onClose = onTogglePlaylist)
        }
    }
}

@Composable
private fun RadControlsStrip(
    accent: Color,
    whitePrimaryFab: Boolean,
    mode: RadPlayerMode,
    onToggleMode: () -> Unit,
    onTogglePlaylist: () -> Unit,
) {
    val track = MusicPlayer.current ?: return
    val theme = RadMusicPrefs.theme
    val dur = MusicPlayer.durationMs
    var volumeFocused by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatDuration(MusicPlayer.positionMs), color = RadColors.OnSurfaceVariant, fontSize = 12.sp)
            Spacer(Modifier.width(14.dp))
            TvSlider(
                value = progressOf(MusicPlayer.positionMs, dur),
                onChange = { pct -> if (dur > 0) MusicPlayer.seekTo((pct * dur).toLong()) },
                step = 0.01f,
                accent = accent,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(14.dp))
            Text(formatDuration(dur), color = RadColors.OnSurfaceVariant, fontSize = 12.sp)
        }

        Spacer(Modifier.height(6.dp))

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircleButton(
                    glyph = "⇄",
                    onClick = { MusicPlayer.toggleShuffle() },
                    size = 38.dp,
                    fontSize = 14,
                    baseColor = if (MusicPlayer.shuffle) theme.secondaryContainer else Color(0x18FFFFFF),
                )
                CircleButton(
                    glyph = when (MusicPlayer.repeatMode) {
                        RepeatMode.ALL -> "↻"
                        RepeatMode.ONE -> "↻1"
                        RepeatMode.OFF -> "→"
                    },
                    onClick = { MusicPlayer.cycleRepeat() },
                    size = 38.dp,
                    fontSize = 12,
                    baseColor = if (MusicPlayer.repeatMode != RepeatMode.OFF) theme.secondaryContainer else Color(0x18FFFFFF),
                )
                com.aiotvlauncher.feature.media.SmallButton(
                    if (mode == RadPlayerMode.COVER_WALLPAPER) "切到歌词分栏" else "切到壁纸沉浸",
                    onClick = onToggleMode,
                )
            }

            Spacer(Modifier.weight(1f))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                CircleButton("|‹", onClick = { MusicPlayer.prev() }, size = 44.dp, fontSize = 16)
                CircleButton(
                    glyph = when {
                        MusicPlayer.loading -> "…"
                        MusicPlayer.playing -> "❚❚"
                        else -> "▶\uFE0E"
                    },
                    onClick = { MusicPlayer.toggle() },
                    size = 62.dp,
                    primary = !whitePrimaryFab,
                    fontSize = 20,
                    baseColor = if (whitePrimaryFab) Color(0xF2FFFFFF) else theme.primary,
                    corner = 20.dp,
                )
                CircleButton("›|", onClick = { MusicPlayer.next() }, size = 44.dp, fontSize = 16)
            }

            Spacer(Modifier.weight(1f))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircleButton(
                    glyph = if (MusicLibrary.isFavorite(track.id)) "★" else "☆",
                    onClick = { MusicLibrary.toggleFavorite(track) },
                    size = 38.dp,
                    fontSize = 16,
                    baseColor = if (MusicLibrary.isFavorite(track.id)) theme.primaryContainer else Color(0x18FFFFFF),
                )
                Text(
                    if (volumeFocused) "OK调节" else "音量",
                    color = if (volumeFocused) accent else RadColors.Outline,
                    fontSize = 11.sp,
                )
                TvSlider(
                    value = MusicPlayer.volume,
                    onChange = { MusicPlayer.applyVolume(it) },
                    step = 0.05f,
                    accent = accent,
                    modifier = Modifier.width(96.dp),
                    armToAdjust = true,
                    onFocusChange = { volumeFocused = it },
                )
                com.aiotvlauncher.feature.media.SmallButton("队列 ${MusicPlayer.queue.size}", onClick = onTogglePlaylist)
            }
        }
    }
}

@Composable
private fun QueuePanel(onClose: () -> Unit) {
    val theme = RadMusicPrefs.theme
    Box(
        Modifier
            .width(430.dp)
            .fillMaxHeight()
            .padding(top = 68.dp, bottom = 114.dp)
            .clip(RoundedCornerShape(24.dp, 0.dp, 0.dp, 24.dp))
            .background(theme.surfaceHigh)
            .border(1.dp, theme.outlineVariant, RoundedCornerShape(24.dp, 0.dp, 0.dp, 24.dp))
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "播放队列（${MusicPlayer.queue.size}）",
                    color = RadColors.OnSurface,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                com.aiotvlauncher.feature.media.SmallButton("收起", onClick = onClose)
            }
            Spacer(Modifier.height(8.dp))
            if (MusicPlayer.queue.isEmpty()) {
                EmptyHint("队列是空的")
            } else {
                LazyColumn(Modifier.weight(1f)) {
                    itemsIndexed(MusicPlayer.queue) { i, t ->
                        TrackRow(
                            track = t,
                            position = i + 1,
                            isCurrent = i == MusicPlayer.index,
                            isPlaying = MusicPlayer.playing,
                            isFavorite = MusicLibrary.isFavorite(t.id),
                            onClick = { MusicPlayer.playAt(i) },
                            onLongClick = { MusicPlayer.removeAt(i) },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.aiotvlauncher.feature.media.SmallButton("清空队列") { MusicPlayer.clearQueue() }
                    com.aiotvlauncher.feature.media.SmallButton("关闭", onClick = onClose)
                }
            }
        }
    }
}
