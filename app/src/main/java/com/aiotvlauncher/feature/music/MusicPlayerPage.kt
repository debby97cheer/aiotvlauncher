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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.ui.components.FocusableTile

private enum class MobilePlayerView(val label: String) {
    COVER("封面"),
    LYRIC("歌词"),
    INFO("详情"),
}

private enum class PlayerDrawer {
    NONE,
    QUEUE,
    SOURCE_QUALITY,
    TOOLS,
}

/**
 * Olbyine 全端自适应沉浸播放页（100% 净室原创）：
 * - 宽屏 / 电视：左 38% 呼吸缩放圆角封面 + 歌名/歌手/音质徽标，右 62% 大字居中滚屏双语歌词（点击歌词即跳转进度）；
 * - 手机竖屏：顶部三态切换（封面 / 全屏大字歌词 / 详情与音源），封面下方实时双行歌词预览，点封面无缝切歌词；
 * - 全端丰富工具：播中一键换源重播、音质直切、睡眠定时（15/30/45/60 分/播完本首）、倍速（0.75x~1.5x）、歌词翻译/字号切换、待播队列抽屉。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicPlayerPage(
    onClose: () -> Unit,
    onOpenSources: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val track = MusicPlayer.current
    val wide = LocalConfiguration.current.screenWidthDp >= 780
    var drawer by remember { mutableStateOf(PlayerDrawer.NONE) }
    var mobileView by remember { mutableStateOf(MobilePlayerView.COVER) }
    var showTranslation by remember { mutableStateOf(true) }
    var largeLyricFont by remember { mutableStateOf(wide) }
    val playFocus = remember { FocusRequester() }

    BackHandler {
        if (drawer != PlayerDrawer.NONE) {
            drawer = PlayerDrawer.NONE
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
                .padding(horizontal = if (wide) 36.dp else 16.dp, vertical = if (wide) 20.dp else 12.dp),
        ) {
            // ── 顶部导航条 ────────────────────────────────────────────────
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OlbyinePill("‹ 返回", onClick = onClose)

                if (!wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MobilePlayerView.entries.forEach { v ->
                            OlbyinePill(
                                label = v.label,
                                selected = mobileView == v,
                                onClick = { mobileView = v },
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val sleepText = formatSleepBadge(MusicPlayer.sleepRemainingSec, MusicPlayer.sleepAfterCurrent)
                    if (sleepText != null) {
                        OlbyinePill(
                            label = "定时 $sleepText",
                            selected = true,
                            onClick = { drawer = PlayerDrawer.TOOLS },
                        )
                    }
                    val qualityBadge = MusicPlayer.activeStreamLabel
                        ?: MusicSourceStore.active.name.take(10)
                    OlbyinePill(
                        label = if (MusicPlayer.loading) "解析中…" else qualityBadge,
                        selected = true,
                        onClick = { drawer = PlayerDrawer.SOURCE_QUALITY },
                    )
                    if (wide && onOpenSources != null) {
                        OlbyinePill("音源管理", onClick = onOpenSources)
                    }
                }
            }

            MusicPlayer.message?.let { msg ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = msg,
                    color = OlbyinePalette.Pink,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }

            Spacer(Modifier.height(if (wide) 16.dp else 10.dp))

            // ── 主体区：TV/宽屏双栏 vs 手机三态沉浸视图 ──────────────────
            if (track == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("当前没有正在播放的歌曲", color = OlbyinePalette.TextSecondary, fontSize = 16.sp)
                }
            } else if (wide) {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(0.40f).fillMaxHeight(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        OlbyineBreathingCover(
                            coverUrl = MusicPlayer.coverUrl ?: track.cover,
                            title = track.title,
                            playing = MusicPlayer.playing,
                            size = 252.dp,
                        )
                        Spacer(Modifier.height(20.dp))
                        Text(
                            text = track.title,
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        Spacer(Modifier.height(6.dp))
                        val meta = listOfNotNull(
                            track.artist?.takeIf { it.isNotBlank() },
                            track.album?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        Text(
                            text = meta.ifBlank { "未知艺术家" },
                            color = OlbyinePalette.TextSecondary,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(0.60f).fillMaxHeight()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            OlbyinePill(
                                label = if (showTranslation) "译文：开" else "译文：关",
                                selected = showTranslation,
                                onClick = { showTranslation = !showTranslation },
                            )
                            Spacer(Modifier.width(8.dp))
                            OlbyinePill(
                                label = if (largeLyricFont) "大字歌词" else "标准歌词",
                                selected = largeLyricFont,
                                onClick = { largeLyricFont = !largeLyricFont },
                            )
                        }
                        OlbyineLyricPane(
                            lines = MusicPlayer.lyric,
                            positionMs = MusicPlayer.positionMs,
                            showTranslation = showTranslation,
                            largeFont = largeLyricFont,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            onSeekTo = { MusicPlayer.seekTo(it) },
                        )
                    }
                }
            } else {
                // 手机竖屏三态沉浸视图
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when (mobileView) {
                        MobilePlayerView.COVER -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                FocusableTile(
                                    corner = 24.dp,
                                    focusedScale = 1.02f,
                                    baseColor = Color.Transparent,
                                    focusedColor = Color.Transparent,
                                    focusedBorderColor = OlbyinePalette.FocusBg,
                                    onClick = { mobileView = MobilePlayerView.LYRIC },
                                ) {
                                    OlbyineBreathingCover(
                                        coverUrl = MusicPlayer.coverUrl ?: track.cover,
                                        title = track.title,
                                        playing = MusicPlayer.playing,
                                        size = 246.dp,
                                    )
                                }
                                Spacer(Modifier.height(20.dp))
                                Text(
                                    text = track.title,
                                    color = OlbyinePalette.TextPrimary,
                                    fontSize = 21.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = listOfNotNull(
                                        track.artist?.takeIf { it.isNotBlank() },
                                        track.album?.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ").ifBlank { "未知艺术家" },
                                    color = OlbyinePalette.TextSecondary,
                                    fontSize = 13.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(14.dp))
                                val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
                                val curLine = idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it] }
                                val nextLine = idx.takeIf { it >= 0 && it + 1 < MusicPlayer.lyric.size }
                                    ?.let { MusicPlayer.lyric[it + 1] }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0x22FFFFFF))
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        text = curLine?.text ?: "点击封面查看完整同步歌词",
                                        color = OlbyinePalette.Pink,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!curLine?.translation.isNullOrBlank() && showTranslation) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = curLine!!.translation!!,
                                            color = OlbyinePalette.TextSecondary,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    } else if (nextLine != null) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = nextLine.text,
                                            color = OlbyinePalette.TextMuted,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }

                        MobilePlayerView.LYRIC -> {
                            Column(Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            track.title,
                                            color = OlbyinePalette.TextPrimary,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            track.artist.orEmpty(),
                                            color = OlbyinePalette.TextSecondary,
                                            fontSize = 11.5.sp,
                                            maxLines = 1,
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OlbyinePill(
                                            label = if (showTranslation) "译" else "无译",
                                            selected = showTranslation,
                                            onClick = { showTranslation = !showTranslation },
                                        )
                                        OlbyinePill(
                                            label = if (largeLyricFont) "大字" else "标准",
                                            selected = largeLyricFont,
                                            onClick = { largeLyricFont = !largeLyricFont },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                OlbyineLyricPane(
                                    lines = MusicPlayer.lyric,
                                    positionMs = MusicPlayer.positionMs,
                                    showTranslation = showTranslation,
                                    largeFont = largeLyricFont,
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                    onSeekTo = { MusicPlayer.seekTo(it) },
                                )
                            }
                        }

                        MobilePlayerView.INFO -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(vertical = 8.dp),
                            ) {
                                item(key = "info_card") {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(OlbyinePalette.Card)
                                            .border(1.dp, OlbyinePalette.Border, RoundedCornerShape(16.dp))
                                            .padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text("曲目信息", color = OlbyinePalette.Pink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                        Text("歌名：${track.title}", color = OlbyinePalette.TextPrimary, fontSize = 14.sp)
                                        Text("歌手：${track.artist ?: "未知"}", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                                        Text("专辑：${track.album ?: "未知"}", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                                        Text(
                                            "当前播放线路：${MusicPlayer.activeStreamLabel ?: MusicSourceStore.active.name}",
                                            color = OlbyinePalette.Mint,
                                            fontSize = 13.sp,
                                        )
                                        Text("曲目主键：${track.id}", color = OlbyinePalette.TextMuted, fontSize = 11.5.sp)
                                    }
                                }
                                item(key = "quick_switch_hdr") {
                                    Text("快速切换音源重播当前曲目", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                                items(MusicSourceStore.defs.filter { it.enabled }, key = { "qs_${it.key}" }) { def ->
                                    val act = def.key == MusicSourceStore.activeKey
                                    OlbyinePill(
                                        label = if (act) "● ${def.name}（当前）" else def.name,
                                        selected = act,
                                        onClick = { MusicPlayer.replayWithSource(def.key) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // ── 底部进度条与主控区 ────────────────────────────────────────
            val frac = progressOf(MusicPlayer.positionMs, MusicPlayer.durationMs)
            Column(Modifier.fillMaxWidth()) {
                TvSlider(
                    value = frac,
                    onChange = { f ->
                        val target = (MusicPlayer.durationMs * f).toLong()
                        MusicPlayer.seekTo(target)
                    },
                    step = 0.04f,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatDuration(MusicPlayer.positionMs), color = OlbyinePalette.TextSecondary, fontSize = 11.5.sp)
                    Text(formatDuration(MusicPlayer.durationMs), color = OlbyinePalette.TextSecondary, fontSize = 11.5.sp)
                }

                Spacer(Modifier.height(10.dp))

                // 主播控按钮行（上一曲 / 播放暂停 / 下一曲）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    val liked = track != null && MusicLibrary.isFavorite(track.id)
                    OlbyineControlBtn(
                        glyph = if (liked) "♥" else "♡",
                        tint = if (liked) OlbyinePalette.Pink else OlbyinePalette.TextPrimary,
                        onClick = { track?.let { MusicLibrary.toggleFavorite(it) } },
                    )
                    Spacer(Modifier.width(if (wide) 18.dp else 12.dp))
                    OlbyineControlBtn("⏮", onClick = { MusicPlayer.prev() })
                    Spacer(Modifier.width(if (wide) 18.dp else 14.dp))
                    FocusableTile(
                        corner = 28.dp,
                        focusedScale = 1.07f,
                        baseColor = OlbyinePalette.Pink,
                        focusedColor = OlbyinePalette.FocusBg,
                        focusedBorderColor = OlbyinePalette.FocusBg,
                        focusRequester = playFocus,
                        onClick = { MusicPlayer.toggle() },
                    ) {
                        Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (MusicPlayer.playing) "❚❚" else "▶",
                                color = OlbyinePalette.FocusInk,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Black,
                            )
                        }
                    }
                    Spacer(Modifier.width(if (wide) 18.dp else 14.dp))
                    OlbyineControlBtn("⏭", onClick = { MusicPlayer.next() })
                    Spacer(Modifier.width(if (wide) 18.dp else 12.dp))
                    OlbyineControlBtn(
                        glyph = "≡",
                        onClick = { drawer = PlayerDrawer.QUEUE },
                    )
                }

                Spacer(Modifier.height(10.dp))

                // 底部丰富扩展功能胶囊行（循环 / 随机 / 换源音质 / 倍速·定时 / 音量）
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OlbyinePill(MusicPlayer.repeatMode.label, onClick = { MusicPlayer.cycleRepeat() })
                    OlbyinePill(
                        label = if (MusicPlayer.shuffle) "随机：开" else "随机：关",
                        selected = MusicPlayer.shuffle,
                        onClick = { MusicPlayer.toggleShuffle() },
                    )
                    OlbyinePill(
                        label = "换源 / 音质",
                        onClick = { drawer = PlayerDrawer.SOURCE_QUALITY },
                    )
                    val speedLabel = if (MusicPlayer.playbackSpeed == 1.0f) "定时 / 倍速" else "${MusicPlayer.playbackSpeed}x · 定时"
                    OlbyinePill(
                        label = speedLabel,
                        selected = MusicPlayer.sleepRemainingSec > 0 || MusicPlayer.sleepAfterCurrent || MusicPlayer.playbackSpeed != 1.0f,
                        onClick = { drawer = PlayerDrawer.TOOLS },
                    )
                    if (wide) {
                        OlbyinePill("音量 -", onClick = { MusicPlayer.adjustVolume(-0.1f) })
                        OlbyinePill("音量 ${volumeLabel(MusicPlayer.volume)}", onClick = { MusicPlayer.adjustVolume(0.1f) })
                    }
                    OlbyinePill("队列 ${MusicPlayer.queue.size}", onClick = { drawer = PlayerDrawer.QUEUE })
                }
            }
        }

        // ── 侧边抽屉 / 弹出面板 ───────────────────────────────────────────
        when (drawer) {
            PlayerDrawer.NONE -> Unit
            PlayerDrawer.QUEUE -> OlbyinePlayerSideSheet(
                title = "待播队列 (${MusicPlayer.queue.size})",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                val queue = MusicPlayer.queue
                val curIdx = MusicPlayer.index
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(queue, key = { idx, t -> "pq_${idx}_${t.id}" }) { idx, item ->
                        OlbyineTrackRow(
                            track = item,
                            index = idx,
                            active = idx == curIdx,
                            onClick = {
                                MusicPlayer.playAt(idx)
                                drawer = PlayerDrawer.NONE
                            },
                        )
                    }
                }
            }

            PlayerDrawer.SOURCE_QUALITY -> OlbyinePlayerSideSheet(
                title = "换源重播与音质选择",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                Text("优先音质（切换后立即按当前进度重播）", color = OlbyinePalette.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("自动最高", "无损 FLAC", "极高 320K", "标准 128K").forEach { q ->
                        val sel = RadMusicPrefs.preferredQualityLabel == q
                        OlbyinePill(q, selected = sel) {
                            RadMusicPrefs.setPreferredQuality(context, q)
                            MusicPlayer.replayWithSource(MusicSourceStore.activeKey)
                            drawer = PlayerDrawer.NONE
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text("切换音源并无缝重播当前歌曲", color = OlbyinePalette.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(MusicSourceStore.defs.filter { it.enabled }, key = { "sw_${it.key}" }) { def ->
                        val act = def.key == MusicSourceStore.activeKey
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 12.dp,
                            focusedScale = 1.02f,
                            baseColor = if (act) OlbyinePalette.PinkSoft else OlbyinePalette.Card,
                            focusedColor = OlbyinePalette.CardHover,
                            borderColor = if (act) OlbyinePalette.Pink else OlbyinePalette.Border,
                            focusedBorderColor = OlbyinePalette.FocusBg,
                            onClick = {
                                MusicPlayer.replayWithSource(def.key)
                                drawer = PlayerDrawer.NONE
                            },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = def.name,
                                    color = if (act) OlbyinePalette.Pink else OlbyinePalette.TextPrimary,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (act) "当前" else def.kind.label,
                                    color = OlbyinePalette.TextSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
            }

            PlayerDrawer.TOOLS -> OlbyinePlayerSideSheet(
                title = "睡眠定时与播放速度",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                Text("睡眠定时（到点自动暂停播放）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val curSec = MusicPlayer.sleepRemainingSec
                    val afterCur = MusicPlayer.sleepAfterCurrent
                    OlbyinePill("关闭", selected = curSec == 0 && !afterCur) {
                        MusicPlayer.setSleepTimerMinutes(0)
                    }
                    listOf(15, 30, 45, 60).forEach { min ->
                        OlbyinePill("${min} 分钟", selected = curSec in ((min - 1) * 60 + 1)..(min * 60)) {
                            MusicPlayer.setSleepTimerMinutes(min)
                        }
                    }
                    OlbyinePill("播完本首", selected = afterCur) {
                        MusicPlayer.setSleepAfterCurrentTrack()
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text("播放倍速（当前 ${MusicPlayer.playbackSpeed}x）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(0.75f, 1.0f, 1.25f, 1.5f).forEach { spd ->
                        OlbyinePill(
                            label = "${spd}x",
                            selected = kotlin.math.abs(MusicPlayer.playbackSpeed - spd) < 0.01f,
                        ) {
                            MusicPlayer.applyPlaybackSpeed(spd)
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text("歌词显示", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OlbyinePill(
                        label = if (showTranslation) "双语翻译：开" else "双语翻译：关",
                        selected = showTranslation,
                    ) { showTranslation = !showTranslation }
                    OlbyinePill(
                        label = if (largeLyricFont) "歌词字号：大" else "歌词字号：标准",
                        selected = largeLyricFont,
                    ) { largeLyricFont = !largeLyricFont }
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun OlbyinePlayerSideSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000)),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .width(360.dp)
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
                    text = title,
                    color = OlbyinePalette.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                OlbyinePill("关闭", onClick = onDismiss)
            }
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun OlbyineControlBtn(
    glyph: String,
    tint: Color = OlbyinePalette.TextPrimary,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 22.dp,
        focusedScale = 1.07f,
        baseColor = OlbyinePalette.Pill,
        focusedColor = OlbyinePalette.CardHover,
        focusedBorderColor = OlbyinePalette.FocusBg,
        onClick = onClick,
    ) {
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            Text(glyph, color = tint, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun OlbyineBreathingCover(
    coverUrl: String?,
    title: String,
    playing: Boolean,
    size: androidx.compose.ui.unit.Dp,
) {
    val scale by animateFloatAsState(
        targetValue = if (playing) 1.0f else 0.92f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessLow),
        label = "olbyineCoverScale",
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
    showTranslation: Boolean,
    largeFont: Boolean,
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
        contentPadding = PaddingValues(vertical = 44.dp, horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (largeFont) 18.dp else 13.dp),
    ) {
        itemsIndexed(lines, key = { idx, l -> "lrc_${idx}_${l.timeMs}" }) { idx, line ->
            val isCurrent = idx == activeIdx
            val activeSize = if (largeFont) 22.sp else 18.sp
            val normalSize = if (largeFont) 16.sp else 14.sp
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 12.dp,
                focusedScale = 1.015f,
                baseColor = if (isCurrent) Color(0x1EFFFFFF) else Color.Transparent,
                focusedColor = Color(0x2EFFFFFF),
                focusedBorderColor = OlbyinePalette.FocusBg,
                onClick = { onSeekTo(line.timeMs) },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = line.text,
                        color = if (isCurrent) OlbyinePalette.TextPrimary else OlbyinePalette.TextSecondary.copy(alpha = 0.65f),
                        fontSize = if (isCurrent) activeSize else normalSize,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                        lineHeight = if (isCurrent) (activeSize.value + 8).sp else (normalSize.value + 6).sp,
                    )
                    if (showTranslation && !line.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = line.translation!!,
                            color = if (isCurrent) OlbyinePalette.Pink else OlbyinePalette.TextMuted,
                            fontSize = if (isCurrent) 14.5.sp else 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}

private fun formatSleepBadge(remainingSec: Int, afterCurrent: Boolean): String? = when {
    afterCurrent -> "播完本首"
    remainingSec > 0 -> "%d:%02d".format(remainingSec / 60, remainingSec % 60)
    else -> null
}
