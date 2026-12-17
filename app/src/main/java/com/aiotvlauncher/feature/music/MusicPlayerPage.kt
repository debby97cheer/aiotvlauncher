package com.aiotvlauncher.feature.music

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.music.RadMusicPrefs.BackdropStyle
import com.aiotvlauncher.data.music.RadMusicPrefs.LockScreenStyle
import com.aiotvlauncher.data.music.RadMusicPrefs.MvLyricStyle
import com.aiotvlauncher.data.music.RadMusicPrefs.PlayerStageTab
import com.aiotvlauncher.data.music.RadMusicPrefs.VisualizerStyle
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile

private enum class PlayerDrawer {
    NONE,
    QUEUE,
    SOURCE_QUALITY,
    MV_CONTROL,
    LOCK_AOD,
    TOOLS,
}

/**
 * Olbyine 1.5 全端自适应沉浸播放页（100% 净室原创，TV / 手机横竖屏自动装备）：
 * - 四态沉浸舞台：玻璃封面（含 5 种音乐可视化）/ 全屏封面（平滑渐隐无缝融合）/ MV 歌词（18 种动画 + 逐字扫光 + 间奏三点 + 长按摘录）/ 详情与换源；
 * - 6 种氛围背景（律动脉冲 / 动态流光 / 莫奈 / 隐现 / 漫游 / 极简纯暗）+ 智能动感；
 * - 锁屏与息屏控制中心（16 种锁屏样式 + OLED 防烧屏 AOD 息屏时钟 + 一键预览）；
 * - 封面原图预览、固定随机播放队列顺序、睡眠定时、倍速播放与播中一键换源。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicPlayerPage(
    onClose: () -> Unit,
    onOpenSources: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val track = MusicPlayer.current
    val cfg = LocalConfiguration.current
    val isLandscape = cfg.screenWidthDp >= 640 && cfg.screenWidthDp >= cfg.screenHeightDp

    val stageTab = RadMusicPrefs.playerStageTab
    val backdropStyle = RadMusicPrefs.backdropStyle
    val mvLyricStyle = RadMusicPrefs.mvLyricStyle
    val vizStyle = RadMusicPrefs.visualizerStyle
    val wordByWord = RadMusicPrefs.wordByWordLyric
    val smartMotion = RadMusicPrefs.smartMotion

    var drawer by remember { mutableStateOf(PlayerDrawer.NONE) }
    var showTranslation by remember { mutableStateOf(true) }
    var largeLyricFont by remember { mutableStateOf(isLandscape) }
    var coverPreviewOpen by remember { mutableStateOf(false) }
    var mvPureHiddenChrome by remember { mutableStateOf(false) }
    var excerptMode by remember { mutableStateOf(false) }
    var excerptSelected by remember { mutableStateOf<Set<Int>>(emptySet()) }
    val playFocus = remember { FocusRequester() }
    val sheetFirstFocus = remember { FocusRequester() }
    val previewCloseFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        RadMusicPrefs.init(context)
        MusicScreenGuard.ensureRegistered(context)
        runCatching { playFocus.requestFocus() }
    }

    LaunchedEffect(drawer) {
        if (drawer != PlayerDrawer.NONE) {
            kotlinx.coroutines.delay(70)
            runCatching { sheetFirstFocus.requestFocus() }
        } else {
            kotlinx.coroutines.delay(50)
            runCatching { playFocus.requestFocus() }
        }
    }

    LaunchedEffect(coverPreviewOpen) {
        if (coverPreviewOpen) {
            kotlinx.coroutines.delay(60)
            runCatching { previewCloseFocus.requestFocus() }
        }
    }

    LaunchedEffect(track?.id) {
        excerptMode = false
        excerptSelected = emptySet()
    }

    BackHandler {
        when {
            coverPreviewOpen -> coverPreviewOpen = false
            excerptMode -> {
                excerptMode = false
                excerptSelected = emptySet()
            }
            mvPureHiddenChrome -> mvPureHiddenChrome = false
            drawer != PlayerDrawer.NONE -> drawer = PlayerDrawer.NONE
            else -> onClose()
        }
    }

    fun copyExcerptToClipboard() {
        val t = track ?: return
        val lines = MusicPlayer.lyric
        val chosen = excerptSelected.sorted().mapNotNull { lines.getOrNull(it) }
        if (chosen.isEmpty()) return
        val content = buildString {
            chosen.forEach { l ->
                append(l.text)
                if (showTranslation && !l.translation.isNullOrBlank()) {
                    append('\n').append(l.translation)
                }
                append('\n')
            }
            append("—— ").append(t.title)
            if (!t.artist.isNullOrBlank()) append(" · ").append(t.artist)
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Olbyine 歌词摘录", content))
        Toast.makeText(context, "已复制 ${chosen.size} 句歌词摘录（含出处）", Toast.LENGTH_SHORT).show()
        excerptMode = false
        excerptSelected = emptySet()
    }

    Box(Modifier.fillMaxSize()) {
        // ── 6 种氛围背景（全屏封面态在舞台内自行铺封面渐隐底，静止 MV 态关闭背景动画省电）──
        if (stageTab != PlayerStageTab.FULL_COVER) {
            OlbyineFlowBackdrop(
                seedKey = track?.id ?: track?.title ?: "olbyine",
                style = if (stageTab == PlayerStageTab.LYRIC && mvLyricStyle == MvLyricStyle.STILL) {
                    BackdropStyle.MINIMAL
                } else {
                    backdropStyle
                },
                playing = MusicPlayer.playing,
            )
        } else {
            Box(Modifier.fillMaxSize().background(Color(0xFF0C0D14)))
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .focusProperties { canFocus = (drawer == PlayerDrawer.NONE && !coverPreviewOpen) }
                .padding(
                    horizontal = if (isLandscape) 28.dp else 14.dp,
                    vertical = if (isLandscape) 14.dp else 10.dp,
                ),
        ) {
            // ── 顶部四态切换栏 + 动效/锁屏直达（MV 纯净态可点击收起）──────────
            AnimatedVisibility(visible = !mvPureHiddenChrome || stageTab != PlayerStageTab.LYRIC) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OlbyinePill("‹ 返回", onClick = onClose)

                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items(PlayerStageTab.entries, key = { it.name }) { tab ->
                            OlbyinePill(
                                label = tab.label,
                                selected = stageTab == tab,
                                onClick = {
                                    RadMusicPrefs.setPlayerStageTab(context, tab)
                                    mvPureHiddenChrome = false
                                },
                            )
                        }
                        item(key = "top_mv_ctrl") {
                            OlbyinePill(
                                label = "MV·${mvLyricStyle.label}",
                                selected = drawer == PlayerDrawer.MV_CONTROL,
                                onClick = { drawer = PlayerDrawer.MV_CONTROL },
                            )
                        }
                        item(key = "top_bg") {
                            OlbyinePill(
                                label = "背景·${backdropStyle.shortLabel}",
                                onClick = { RadMusicPrefs.setBackdropStyle(context, backdropStyle.next()) },
                            )
                        }
                        item(key = "top_lock_aod") {
                            OlbyinePill(
                                label = "锁屏/息屏",
                                selected = RadMusicPrefs.lockScreenEnabled || RadMusicPrefs.aodEnabled,
                                onClick = { drawer = PlayerDrawer.LOCK_AOD },
                            )
                        }
                        val sleepText = formatSleepBadge(MusicPlayer.sleepRemainingSec, MusicPlayer.sleepAfterCurrent)
                        if (sleepText != null) {
                            item(key = "top_sleep") {
                                OlbyinePill("定时 $sleepText", selected = true) { drawer = PlayerDrawer.TOOLS }
                            }
                        }
                        item(key = "top_src") {
                            val badge = MusicPlayer.activeStreamLabel ?: MusicSourceStore.active.name.take(9)
                            OlbyinePill(if (MusicPlayer.loading) "解析中…" else badge) {
                                drawer = PlayerDrawer.SOURCE_QUALITY
                            }
                        }
                        if (isLandscape && onOpenSources != null) {
                            item(key = "top_src_mgr") {
                                OlbyinePill("音源管理", onClick = onOpenSources)
                            }
                        }
                    }
                }
            }

            MusicPlayer.message?.let { msg ->
                Spacer(Modifier.height(5.dp))
                Text(
                    text = msg,
                    color = OlbyinePalette.Pink,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }

            // 歌词摘录操作条
            if (excerptMode) {
                Spacer(Modifier.height(6.dp))
                OlbyineGlassCard(corner = 14.dp, fillAlpha = 0.56f) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "歌词摘录模式 · 已选 ${excerptSelected.size} 句（自动排除词曲制作行）",
                            color = OlbyinePalette.Pink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OlbyinePill("复制摘录", accent = true) { copyExcerptToClipboard() }
                            OlbyinePill("取消") {
                                excerptMode = false
                                excerptSelected = emptySet()
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(if (isLandscape) 10.dp else 8.dp))

            // ── 中央四态沉浸舞台（横竖屏自动装备）──────────────────────────
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (track == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("当前没有正在播放的歌曲", color = OlbyinePalette.TextSecondary, fontSize = 16.sp)
                    }
                } else {
                    AnimatedContent(
                        targetState = stageTab,
                        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
                        label = "playerStageTab",
                    ) { tab ->
                        when (tab) {
                            PlayerStageTab.COVER -> OlbyineGlassCoverStage(
                                track = track,
                                isLandscape = isLandscape,
                                vizStyle = vizStyle,
                                mvStyle = mvLyricStyle,
                                showTranslation = showTranslation,
                                wordByWord = wordByWord,
                                largeFont = largeLyricFont,
                                excerptMode = excerptMode,
                                excerptSelected = excerptSelected,
                                onPreviewCover = { coverPreviewOpen = true },
                                onEnterFullLyric = { RadMusicPrefs.setPlayerStageTab(context, PlayerStageTab.LYRIC) },
                                onOpenMvControl = { drawer = PlayerDrawer.MV_CONTROL },
                                onCycleViz = { RadMusicPrefs.setVisualizerStyle(context, vizStyle.next()) },
                                onToggleExcerpt = { idx ->
                                    excerptSelected = if (idx in excerptSelected) excerptSelected - idx else excerptSelected + idx
                                },
                                onLongPressExcerpt = { idx ->
                                    excerptMode = true
                                    excerptSelected = excerptSelected + idx
                                },
                                onSeekTo = { MusicPlayer.seekTo(it) },
                            )

                            PlayerStageTab.FULL_COVER -> OlbyineFullCoverStage(
                                track = track,
                                isLandscape = isLandscape,
                                vizStyle = vizStyle,
                                showTranslation = showTranslation,
                                wordByWord = wordByWord,
                                onPreviewCover = { coverPreviewOpen = true },
                                onEnterMvLyric = { RadMusicPrefs.setPlayerStageTab(context, PlayerStageTab.LYRIC) },
                            )

                            PlayerStageTab.LYRIC -> Column(Modifier.fillMaxSize()) {
                                if (!mvPureHiddenChrome) {
                                    OlbyineGlassCard(
                                        modifier = Modifier.fillMaxWidth(),
                                        corner = 14.dp,
                                        fillAlpha = 0.36f,
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            MusicCover(
                                                url = MusicPlayer.coverUrl ?: track.cover,
                                                modifier = Modifier.size(34.dp),
                                                corner = 8.dp,
                                                fallbackText = track.title.ifBlank { "♪" },
                                            )
                                            Column(Modifier.width(if (isLandscape) 180.dp else 96.dp)) {
                                                Text(track.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${mvLyricStyle.label} · ${track.artist.orEmpty()}", color = OlbyinePalette.Pink, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            OlbyineRhythmMiniBars(playing = MusicPlayer.playing)
                                            Spacer(Modifier.weight(1f))
                                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                item(key = "mv_prev_next") {
                                                    OlbyinePill("18种风格 (${mvLyricStyle.ordinal + 1}/18)", selected = true) {
                                                        drawer = PlayerDrawer.MV_CONTROL
                                                    }
                                                }
                                                item(key = "mv_next_fast") {
                                                    OlbyinePill("换一种") {
                                                        RadMusicPrefs.setMvLyricStyle(context, mvLyricStyle.next())
                                                    }
                                                }
                                                item(key = "mv_excerpt") {
                                                    OlbyinePill(if (excerptMode) "退出摘录" else "摘录", selected = excerptMode) {
                                                        excerptMode = !excerptMode
                                                        if (!excerptMode) excerptSelected = emptySet()
                                                    }
                                                }
                                                if (isLandscape) {
                                                    item(key = "mv_pure") {
                                                        OlbyinePill("纯净满屏") { mvPureHiddenChrome = true }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))
                                }

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .pointerInput(mvPureHiddenChrome) {
                                            if (mvPureHiddenChrome) {
                                                detectTapGestures(onTap = { mvPureHiddenChrome = false })
                                            }
                                        },
                                ) {
                                    OlbyineMv18Stage(
                                        track = track,
                                        lines = MusicPlayer.lyric,
                                        positionMs = MusicPlayer.positionMs,
                                        durationMs = MusicPlayer.durationMs,
                                        playing = MusicPlayer.playing,
                                        style = mvLyricStyle,
                                        showTranslation = showTranslation,
                                        wordByWord = wordByWord,
                                        smartMotion = smartMotion,
                                        largeFont = largeLyricFont,
                                        isLandscape = isLandscape,
                                        excerptMode = excerptMode,
                                        selectedExcerptIndices = excerptSelected,
                                        modifier = Modifier.fillMaxSize(),
                                        onToggleExcerptIndex = { idx ->
                                            excerptSelected = if (idx in excerptSelected) excerptSelected - idx else excerptSelected + idx
                                        },
                                        onLongPressExcerpt = { idx ->
                                            excerptMode = true
                                            excerptSelected = excerptSelected + idx
                                        },
                                        onSeekTo = { MusicPlayer.seekTo(it) },
                                    )
                                    if (mvPureHiddenChrome) {
                                        OlbyinePill(
                                            label = "显示播控",
                                            onClick = { mvPureHiddenChrome = false },
                                        )
                                    }
                                }
                            }

                            PlayerStageTab.INFO -> OlbyineInfoStage(
                                track = track,
                                isLandscape = isLandscape,
                                onSelectSource = { MusicPlayer.replayWithSource(it) },
                            )
                        }
                    }
                }
            }

            // ── 底部玻璃拟态播控坞 ──────────────────────────────────────────
            AnimatedVisibility(visible = !mvPureHiddenChrome || stageTab != PlayerStageTab.LYRIC) {
                Column {
                    Spacer(Modifier.height(if (isLandscape) 10.dp else 8.dp))
                    OlbyineGlassControlDeck(
                        track = track,
                        isLandscape = isLandscape,
                        playFocus = playFocus,
                        onOpenQueue = { drawer = PlayerDrawer.QUEUE },
                        onOpenSourceQuality = { drawer = PlayerDrawer.SOURCE_QUALITY },
                        onOpenMvControl = { drawer = PlayerDrawer.MV_CONTROL },
                        onOpenTools = { drawer = PlayerDrawer.TOOLS },
                    )
                }
            }
        }

        // ── 封面无裁切原图预览浮层 ────────────────────────────────────────
        if (coverPreviewOpen && track != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE606070B))
                    .pointerInput(Unit) { detectTapGestures(onTap = { coverPreviewOpen = false }) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MusicCover(
                        url = MusicPlayer.coverUrl ?: track.cover,
                        modifier = Modifier.size(if (isLandscape) 380.dp else 310.dp),
                        corner = 20.dp,
                        fallbackText = track.title.ifBlank { "♪" },
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(track.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(track.artist ?: "", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    OlbyinePill("关闭封面预览", accent = true, focusRequester = previewCloseFocus) { coverPreviewOpen = false }
                }
            }
        }

        // ── 侧边抽屉面板 ──────────────────────────────────────────────────
        when (drawer) {
            PlayerDrawer.NONE -> Unit

            PlayerDrawer.QUEUE -> OlbyinePlayerSideSheet(
                title = if (MusicPlayer.shuffle) "真实随机队列 (${MusicPlayer.queue.size})" else "待播队列 (${MusicPlayer.queue.size})",
                closeFocus = if (MusicPlayer.queue.isEmpty()) sheetFirstFocus else null,
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                val queue = MusicPlayer.queue
                val order = MusicPlayer.displayQueueOrder()
                val curIdx = MusicPlayer.index
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(order, key = { pos, origIdx -> "pq_${pos}_${origIdx}_${queue.getOrNull(origIdx)?.id}" }) { pos, origIdx ->
                        val item = queue.getOrNull(origIdx) ?: return@itemsIndexed
                        OlbyineTrackRow(
                            track = item,
                            index = pos,
                            active = origIdx == curIdx,
                            focusRequester = if (pos == 0) sheetFirstFocus else null,
                            onClick = {
                                MusicPlayer.playAt(origIdx)
                                drawer = PlayerDrawer.NONE
                            },
                        )
                    }
                }
            }

            PlayerDrawer.MV_CONTROL -> OlbyinePlayerSideSheet(
                title = "MV 18 种风格 · 背景 · 可视化",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item(key = "mv18_grid") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("MV 歌词动画（18 种风格 · 当前：${mvLyricStyle.label}）", color = OlbyinePalette.Pink, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                            Text(mvLyricStyle.desc, color = OlbyinePalette.TextMuted, fontSize = 11.5.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MvLyricStyle.entries.forEachIndexed { idx, st ->
                                    OlbyinePill(
                                        label = st.label,
                                        selected = mvLyricStyle == st,
                                        focusRequester = if (idx == 0) sheetFirstFocus else null,
                                    ) {
                                        RadMusicPrefs.setMvLyricStyle(context, st)
                                        RadMusicPrefs.setPlayerStageTab(context, PlayerStageTab.LYRIC)
                                    }
                                }
                            }
                        }
                    }
                    item(key = "bg6_grid") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("6 种氛围背景", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                BackdropStyle.entries.forEach { st ->
                                    OlbyinePill(st.label, selected = backdropStyle == st) {
                                        RadMusicPrefs.setBackdropStyle(context, st)
                                    }
                                }
                            }
                        }
                    }
                    item(key = "viz5_grid") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("音乐可视化波形（5 种形态）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                VisualizerStyle.entries.forEach { st ->
                                    OlbyinePill(st.label, selected = vizStyle == st) {
                                        RadMusicPrefs.setVisualizerStyle(context, st)
                                    }
                                }
                            }
                        }
                    }
                    item(key = "mv_toggles") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("歌词与动效参数", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OlbyinePill(if (wordByWord) "逐字扫光：开" else "逐字扫光：关", selected = wordByWord) {
                                    RadMusicPrefs.setWordByWordLyric(context, !wordByWord)
                                }
                                OlbyinePill(if (smartMotion) "智能动感：开" else "智能动感：关", selected = smartMotion) {
                                    RadMusicPrefs.setSmartMotion(context, !smartMotion)
                                }
                                OlbyinePill(if (showTranslation) "双语翻译：开" else "双语翻译：关", selected = showTranslation) {
                                    showTranslation = !showTranslation
                                }
                                OlbyinePill(if (largeLyricFont) "字号：超大" else "字号：标准", selected = largeLyricFont) {
                                    largeLyricFont = !largeLyricFont
                                }
                            }
                        }
                    }
                }
            }

            PlayerDrawer.LOCK_AOD -> OlbyinePlayerSideSheet(
                title = "锁屏播放（16 种样式）与息屏 AOD",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item(key = "la_actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("快捷体验（电视端可作音乐屏保与纯黑息屏时钟）", color = OlbyinePalette.Pink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OlbyinePill("立即预览锁屏 / 屏保", accent = true, focusRequester = sheetFirstFocus) {
                                    drawer = PlayerDrawer.NONE
                                    MusicLockScreenActivity.launch(context)
                                }
                                OlbyinePill("进入纯黑息屏 AOD", selected = true) {
                                    drawer = PlayerDrawer.NONE
                                    MusicAodActivity.launch(context)
                                }
                            }
                        }
                    }
                    item(key = "la_switches") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("自动触发开关", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OlbyinePill(
                                    label = if (RadMusicPrefs.lockScreenEnabled) "锁屏播放：已开启" else "锁屏播放：已关闭",
                                    selected = RadMusicPrefs.lockScreenEnabled,
                                ) {
                                    RadMusicPrefs.setLockScreenEnabled(context, !RadMusicPrefs.lockScreenEnabled)
                                    MusicScreenGuard.ensureRegistered(context)
                                }
                                OlbyinePill(
                                    label = if (RadMusicPrefs.aodEnabled) "熄屏显示 AOD：已开启" else "熄屏显示 AOD：已关闭",
                                    selected = RadMusicPrefs.aodEnabled,
                                ) {
                                    RadMusicPrefs.setAodEnabled(context, !RadMusicPrefs.aodEnabled)
                                    MusicScreenGuard.ensureRegistered(context)
                                }
                            }
                        }
                    }
                    item(key = "la_styles") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("16 种锁屏样式（当前：${RadMusicPrefs.lockScreenStyle.label}）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                LockScreenStyle.entries.forEach { st ->
                                    OlbyinePill(st.label, selected = RadMusicPrefs.lockScreenStyle == st) {
                                        RadMusicPrefs.setLockScreenStyle(context, st)
                                    }
                                }
                            }
                        }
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
                    listOf("自动最高", "无损 FLAC", "极高 320K", "标准 128K").forEachIndexed { idx, q ->
                        val sel = RadMusicPrefs.preferredQualityLabel == q
                        OlbyinePill(q, selected = sel, focusRequester = if (idx == 0) sheetFirstFocus else null) {
                            RadMusicPrefs.setPreferredQuality(context, q)
                            MusicPlayer.replayWithSource(MusicSourceStore.activeKey)
                            drawer = PlayerDrawer.NONE
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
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
                                Text(if (act) "当前" else def.kind.label, color = OlbyinePalette.TextSecondary, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            PlayerDrawer.TOOLS -> OlbyinePlayerSideSheet(
                title = "睡眠定时 · 倍速 · 播放偏好",
                onDismiss = { drawer = PlayerDrawer.NONE },
            ) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    item(key = "tool_sleep") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("睡眠定时（到点自动暂停）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val curSec = MusicPlayer.sleepRemainingSec
                                val afterCur = MusicPlayer.sleepAfterCurrent
                                OlbyinePill("关闭", selected = curSec == 0 && !afterCur, focusRequester = sheetFirstFocus) { MusicPlayer.setSleepTimerMinutes(0) }
                                listOf(15, 30, 45, 60).forEach { min ->
                                    OlbyinePill("${min} 分钟", selected = curSec in ((min - 1) * 60 + 1)..(min * 60)) {
                                        MusicPlayer.setSleepTimerMinutes(min)
                                    }
                                }
                                OlbyinePill("播完本首", selected = afterCur) { MusicPlayer.setSleepAfterCurrentTrack() }
                            }
                        }
                    }
                    item(key = "tool_speed") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("播放倍速（当前 ${MusicPlayer.playbackSpeed}x）", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0.75f, 1.0f, 1.25f, 1.5f).forEach { spd ->
                                    OlbyinePill("${spd}x", selected = kotlin.math.abs(MusicPlayer.playbackSpeed - spd) < 0.01f) {
                                        MusicPlayer.applyPlaybackSpeed(spd)
                                    }
                                }
                            }
                        }
                    }
                    item(key = "tool_click") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("交互偏好", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            OlbyinePill(
                                label = if (RadMusicPrefs.openPlayerOnTrackClick) "点歌直进播放页：开" else "点歌直进播放页：关",
                                selected = RadMusicPrefs.openPlayerOnTrackClick,
                            ) {
                                RadMusicPrefs.setOpenPlayerOnTrackClick(context, !RadMusicPrefs.openPlayerOnTrackClick)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ────────────────────────── 态 1：玻璃封面舞台（含 5 种音乐可视化） ──────────────────────────

@Composable
private fun OlbyineGlassCoverStage(
    track: MusicTrack,
    isLandscape: Boolean,
    vizStyle: VisualizerStyle,
    mvStyle: MvLyricStyle,
    showTranslation: Boolean,
    wordByWord: Boolean,
    largeFont: Boolean,
    excerptMode: Boolean,
    excerptSelected: Set<Int>,
    onPreviewCover: () -> Unit,
    onEnterFullLyric: () -> Unit,
    onOpenMvControl: () -> Unit,
    onCycleViz: () -> Unit,
    onToggleExcerpt: (Int) -> Unit,
    onLongPressExcerpt: (Int) -> Unit,
    onSeekTo: (Long) -> Unit,
) {
    val activeIdx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
    val lineProg = currentLineProgress(MusicPlayer.lyric, activeIdx, MusicPlayer.positionMs, MusicPlayer.durationMs)

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            OlbyineGlassCard(
                modifier = Modifier.weight(0.44f).fillMaxHeight(),
                corner = 26.dp,
                fillAlpha = 0.42f,
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.size(236.dp), contentAlignment = Alignment.Center) {
                        if (vizStyle == VisualizerStyle.RING) {
                            OlbyineMusicVisualizer(
                                style = VisualizerStyle.RING,
                                playing = MusicPlayer.playing,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        FocusableTile(
                            corner = 24.dp,
                            focusedScale = 1.03f,
                            baseColor = Color.Transparent,
                            focusedColor = Color.Transparent,
                            focusedBorderColor = OlbyinePalette.FocusBg,
                            onClick = onPreviewCover,
                        ) {
                            OlbyineBreathingCover(
                                coverUrl = MusicPlayer.coverUrl ?: track.cover,
                                title = track.title,
                                playing = MusicPlayer.playing,
                                size = if (vizStyle == VisualizerStyle.RING) 166.dp else 208.dp,
                            )
                        }
                    }
                    if (vizStyle != VisualizerStyle.OFF && vizStyle != VisualizerStyle.RING) {
                        Spacer(Modifier.height(6.dp))
                        OlbyineMusicVisualizer(
                            style = vizStyle,
                            playing = MusicPlayer.playing,
                            modifier = Modifier.fillMaxWidth().height(30.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyineRhythmMiniBars(playing = MusicPlayer.playing)
                        Text(
                            text = track.title,
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = listOfNotNull(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "未知艺术家" },
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyinePill("可视化·${vizStyle.label}", onClick = onCycleViz)
                        OlbyinePill("18种 MV 歌词", selected = true, onClick = onEnterFullLyric)
                    }
                }
            }

            Column(Modifier.weight(0.56f).fillMaxHeight()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "同步歌词 · 逐字扫光 ${if (wordByWord) "开" else "关"}（长按任意行可摘录）",
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 11.5.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OlbyinePill("控制面板", onClick = onOpenMvControl)
                        OlbyinePill("全屏 MV", selected = true, onClick = onEnterFullLyric)
                    }
                }
                OlbyineScrollingLyricView(
                    lines = MusicPlayer.lyric,
                    activeIdx = activeIdx,
                    lineProgress = lineProg,
                    playing = MusicPlayer.playing,
                    style = if (mvStyle == MvLyricStyle.TILT || mvStyle == MvLyricStyle.STILL) mvStyle else MvLyricStyle.FUME,
                    showTranslation = showTranslation,
                    wordByWord = wordByWord,
                    largeFont = largeFont,
                    excerptMode = excerptMode,
                    selectedIndices = excerptSelected,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onToggleExcerptIndex = onToggleExcerpt,
                    onLongPressExcerpt = onLongPressExcerpt,
                    onSeekTo = onSeekTo,
                )
            }
        }
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            OlbyineGlassCard(
                modifier = Modifier.fillMaxWidth(),
                corner = 26.dp,
                fillAlpha = 0.42f,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.size(236.dp), contentAlignment = Alignment.Center) {
                        if (vizStyle == VisualizerStyle.RING) {
                            OlbyineMusicVisualizer(
                                style = VisualizerStyle.RING,
                                playing = MusicPlayer.playing,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        FocusableTile(
                            corner = 24.dp,
                            focusedScale = 1.02f,
                            baseColor = Color.Transparent,
                            focusedColor = Color.Transparent,
                            focusedBorderColor = OlbyinePalette.FocusBg,
                            onClick = onPreviewCover,
                        ) {
                            OlbyineBreathingCover(
                                coverUrl = MusicPlayer.coverUrl ?: track.cover,
                                title = track.title,
                                playing = MusicPlayer.playing,
                                size = if (vizStyle == VisualizerStyle.RING) 166.dp else 214.dp,
                            )
                        }
                    }
                    if (vizStyle != VisualizerStyle.OFF && vizStyle != VisualizerStyle.RING) {
                        Spacer(Modifier.height(6.dp))
                        OlbyineMusicVisualizer(
                            style = vizStyle,
                            playing = MusicPlayer.playing,
                            modifier = Modifier.fillMaxWidth().height(28.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyineRhythmMiniBars(playing = MusicPlayer.playing)
                        Text(
                            text = track.title,
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Text(
                        text = listOfNotNull(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "未知艺术家" },
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(10.dp))
                    val curLine = activeIdx.takeIf { it >= 0 }?.let { MusicPlayer.lyric.getOrNull(it) }
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 14.dp,
                        focusedScale = 1.015f,
                        baseColor = Color(0x26FFFFFF),
                        focusedColor = Color(0x38FFFFFF),
                        focusedBorderColor = OlbyinePalette.FocusBg,
                        onClick = onEnterFullLyric,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (curLine != null) {
                                SweepLyricText(
                                    text = curLine.text,
                                    progress = lineProg,
                                    wordByWord = wordByWord,
                                    fontSize = 14.5.sp,
                                    textAlign = TextAlign.Center,
                                )
                                if (showTranslation && !curLine.translation.isNullOrBlank()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(curLine.translation!!, color = OlbyinePalette.Pink, fontSize = 11.5.sp, maxLines = 1)
                                }
                            } else {
                                Text("点击进入 18 种全屏 MV 歌词", color = OlbyinePalette.Pink, fontSize = 13.5.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyinePill("可视化·${vizStyle.label}", onClick = onCycleViz)
                        OlbyinePill("18种 MV", selected = true, onClick = onOpenMvControl)
                    }
                }
            }
        }
    }
}

// ────────────────────────── 态 2：全屏封面沉浸态（Apple Music / 网易云式无边界渐隐） ──────────────────────────

@Composable
private fun OlbyineFullCoverStage(
    track: MusicTrack,
    isLandscape: Boolean,
    vizStyle: VisualizerStyle,
    showTranslation: Boolean,
    wordByWord: Boolean,
    onPreviewCover: () -> Unit,
    onEnterMvLyric: () -> Unit,
) {
    val coverUrl = MusicPlayer.coverUrl ?: track.cover
    val activeIdx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
    val curLine = activeIdx.takeIf { it >= 0 }?.let { MusicPlayer.lyric.getOrNull(it) }
    val lineProg = currentLineProgress(MusicPlayer.lyric, activeIdx, MusicPlayer.positionMs, MusicPlayer.durationMs)

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).background(Color(0xFF0E1018)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(0.50f)
                    .fillMaxHeight()
                    .pointerInput(Unit) { detectTapGestures(onTap = { onPreviewCover() }) },
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = coverUrl,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.horizontalGradient(listOf(Color.Transparent, Color(0x660E1018), Color(0xFF0E1018)))
                    )
                )
            }
            Column(
                modifier = Modifier.weight(0.50f).fillMaxHeight().padding(28.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(track.title, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Black, maxLines = 2)
                Spacer(Modifier.height(6.dp))
                Text(
                    listOfNotNull(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "),
                    color = OlbyinePalette.Pink,
                    fontSize = 15.sp,
                )
                Spacer(Modifier.height(18.dp))
                if (curLine != null) {
                    SweepLyricText(
                        text = curLine.text,
                        progress = lineProg,
                        wordByWord = wordByWord,
                        fontSize = 21.sp,
                        textAlign = TextAlign.Start,
                    )
                    if (showTranslation && !curLine.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(curLine.translation!!, color = OlbyinePalette.TextSecondary, fontSize = 14.sp)
                    }
                }
                if (vizStyle != VisualizerStyle.OFF) {
                    Spacer(Modifier.height(18.dp))
                    OlbyineMusicVisualizer(
                        style = if (vizStyle == VisualizerStyle.RING) VisualizerStyle.WAVE else vizStyle,
                        playing = MusicPlayer.playing,
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                OlbyinePill("切换全屏 MV 歌词", selected = true, onClick = onEnterMvLyric)
            }
        }
    } else {
        // 竖屏：封面铺满上半屏，下缘平滑曲线渐隐无缝融合压暗底色
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF0E1018)),
        ) {
            if (!coverUrl.isNullOrBlank()) {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.70f)
                        .pointerInput(Unit) { detectTapGestures(onTap = { onPreviewCover() }) },
                )
            }
            // 下缘平滑渐隐蒙版（无生硬边界线）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0x18000000),
                            0.42f to Color(0x10000000),
                            0.64f to Color(0xCC0E1018),
                            0.82f to Color(0xFF0E1018),
                            1.0f to Color(0xFF0E1018),
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
            ) {
                Text(track.title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Black, maxLines = 2)
                Spacer(Modifier.height(4.dp))
                Text(track.artist ?: "未知艺术家", color = OlbyinePalette.Pink, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                if (curLine != null) {
                    SweepLyricText(
                        text = curLine.text,
                        progress = lineProg,
                        wordByWord = wordByWord,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Start,
                    )
                    if (showTranslation && !curLine.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(curLine.translation!!, color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp, maxLines = 1)
                    }
                }
                if (vizStyle != VisualizerStyle.OFF) {
                    Spacer(Modifier.height(10.dp))
                    OlbyineMusicVisualizer(
                        style = if (vizStyle == VisualizerStyle.RING) VisualizerStyle.WAVE else vizStyle,
                        playing = MusicPlayer.playing,
                        modifier = Modifier.fillMaxWidth().height(30.dp),
                    )
                }
            }
        }
    }
}

// ────────────────────────── 态 4：曲目详情与无缝换源舞台 ──────────────────────────

@Composable
private fun OlbyineInfoStage(
    track: MusicTrack,
    isLandscape: Boolean,
    onSelectSource: (String) -> Unit,
) {
    val enabledSources = MusicSourceStore.defs.filter { it.enabled }

    @Composable
    fun MetadataGlassCard(modifier: Modifier = Modifier) {
        OlbyineGlassCard(modifier = modifier, corner = 22.dp, fillAlpha = 0.44f) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MusicCover(
                        url = MusicPlayer.coverUrl ?: track.cover,
                        modifier = Modifier.size(62.dp),
                        corner = 14.dp,
                        fallbackText = track.title.ifBlank { "♪" },
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(track.title, color = OlbyinePalette.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                        Text(track.artist ?: "未知艺术家", color = OlbyinePalette.Pink, fontSize = 13.sp, maxLines = 1)
                    }
                }
                Text("专辑：${track.album ?: "未知"}", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                Text("当前线路：${MusicPlayer.activeStreamLabel ?: MusicSourceStore.active.name}", color = OlbyinePalette.Mint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text("优先音质：${RadMusicPrefs.preferredQualityLabel} · 倍速：${MusicPlayer.playbackSpeed}x", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp)
                Text("MV 风格：${RadMusicPrefs.mvLyricStyle.label} · 锁屏样式：${RadMusicPrefs.lockScreenStyle.label}", color = OlbyinePalette.TextSecondary, fontSize = 12.5.sp)
                Text("曲目主键：${track.id}", color = OlbyinePalette.TextMuted, fontSize = 11.sp)
            }
        }
    }

    @Composable
    fun SourceListColumn(modifier: Modifier = Modifier) {
        Column(modifier = modifier) {
            Text(
                text = "一键切换音源无缝重播（保留当前进度 · ${enabledSources.size} 个可用源）",
                color = OlbyinePalette.TextSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(enabledSources, key = { "info_src_${it.key}" }) { def ->
                    val act = def.key == MusicSourceStore.activeKey
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 14.dp,
                        focusedScale = 1.02f,
                        baseColor = if (act) OlbyinePalette.PinkSoft else Color(0x301B1D28),
                        focusedColor = OlbyinePalette.CardHover,
                        borderColor = if (act) OlbyinePalette.Pink else OlbyinePalette.Border,
                        focusedBorderColor = OlbyinePalette.FocusBg,
                        onClick = { onSelectSource(def.key) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = def.name,
                                color = if (act) OlbyinePalette.Pink else OlbyinePalette.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(if (act) "● 当前" else def.kind.label, color = if (act) OlbyinePalette.Mint else OlbyinePalette.TextSecondary, fontSize = 11.5.sp)
                        }
                    }
                }
            }
        }
    }

    if (isLandscape) {
        Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            MetadataGlassCard(Modifier.weight(0.42f))
            SourceListColumn(Modifier.weight(0.58f).fillMaxHeight())
        }
    } else {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            MetadataGlassCard(Modifier.fillMaxWidth())
            SourceListColumn(Modifier.weight(1f).fillMaxWidth())
        }
    }
}

// ────────────────────────── 底部玻璃播控坞 ──────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OlbyineGlassControlDeck(
    track: MusicTrack?,
    isLandscape: Boolean,
    playFocus: FocusRequester,
    onOpenQueue: () -> Unit,
    onOpenSourceQuality: () -> Unit,
    onOpenMvControl: () -> Unit,
    onOpenTools: () -> Unit,
) {
    val frac = progressOf(MusicPlayer.positionMs, MusicPlayer.durationMs)
    val liked = track != null && MusicLibrary.isFavorite(track.id)

    OlbyineGlassCard(
        modifier = Modifier.fillMaxWidth(),
        corner = 22.dp,
        fillAlpha = 0.52f,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (isLandscape) 18.dp else 14.dp, vertical = if (isLandscape) 10.dp else 9.dp),
        ) {
            TvSlider(
                value = frac,
                onChange = { f -> MusicPlayer.seekTo((MusicPlayer.durationMs * f).toLong()) },
                step = 0.04f,
            )
            Spacer(Modifier.height(2.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatDuration(MusicPlayer.positionMs), color = OlbyinePalette.TextSecondary, fontSize = 11.sp)
                Text(formatDuration(MusicPlayer.durationMs), color = OlbyinePalette.TextSecondary, fontSize = 11.sp)
            }

            Spacer(Modifier.height(6.dp))

            if (isLandscape) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyinePill(MusicPlayer.repeatMode.label, onClick = { MusicPlayer.cycleRepeat() })
                        OlbyinePill(if (MusicPlayer.shuffle) "随机：开" else "随机：关", selected = MusicPlayer.shuffle) {
                            MusicPlayer.toggleShuffle()
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OlbyineControlBtn(if (liked) "♥" else "♡", tint = if (liked) OlbyinePalette.Pink else OlbyinePalette.TextPrimary) {
                            track?.let { MusicLibrary.toggleFavorite(it) }
                        }
                        OlbyineControlBtn("⏮") { MusicPlayer.prev() }
                        FocusableTile(
                            corner = 25.dp,
                            focusedScale = 1.07f,
                            baseColor = OlbyinePalette.Pink,
                            focusedColor = OlbyinePalette.FocusBg,
                            focusedBorderColor = OlbyinePalette.FocusBg,
                            focusRequester = playFocus,
                            onClick = { MusicPlayer.toggle() },
                        ) {
                            Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
                                Text(if (MusicPlayer.playing) "❚❚" else "▶", color = OlbyinePalette.FocusInk, fontSize = 18.sp, fontWeight = FontWeight.Black)
                            }
                        }
                        OlbyineControlBtn("⏭") { MusicPlayer.next() }
                        OlbyineControlBtn("≡", onClick = onOpenQueue)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OlbyinePill("MV控制", onClick = onOpenMvControl)
                        OlbyinePill("换源/音质", onClick = onOpenSourceQuality)
                        val toolsLabel = if (MusicPlayer.playbackSpeed == 1.0f) "定时/倍速" else "${MusicPlayer.playbackSpeed}x·定时"
                        OlbyinePill(
                            label = toolsLabel,
                            selected = MusicPlayer.sleepRemainingSec > 0 || MusicPlayer.sleepAfterCurrent || MusicPlayer.playbackSpeed != 1.0f,
                            onClick = onOpenTools,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    OlbyineControlBtn(if (liked) "♥" else "♡", tint = if (liked) OlbyinePalette.Pink else OlbyinePalette.TextPrimary) {
                        track?.let { MusicLibrary.toggleFavorite(it) }
                    }
                    OlbyineControlBtn("⏮") { MusicPlayer.prev() }
                    FocusableTile(
                        corner = 26.dp,
                        focusedScale = 1.07f,
                        baseColor = OlbyinePalette.Pink,
                        focusedColor = OlbyinePalette.FocusBg,
                        focusedBorderColor = OlbyinePalette.FocusBg,
                        focusRequester = playFocus,
                        onClick = { MusicPlayer.toggle() },
                    ) {
                        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                            Text(if (MusicPlayer.playing) "❚❚" else "▶", color = OlbyinePalette.FocusInk, fontSize = 18.sp, fontWeight = FontWeight.Black)
                        }
                    }
                    OlbyineControlBtn("⏭") { MusicPlayer.next() }
                    OlbyineControlBtn("≡", onClick = onOpenQueue)
                }
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OlbyinePill(MusicPlayer.repeatMode.label) { MusicPlayer.cycleRepeat() }
                    OlbyinePill(if (MusicPlayer.shuffle) "随机" else "顺序", selected = MusicPlayer.shuffle) { MusicPlayer.toggleShuffle() }
                    OlbyinePill("MV控制", onClick = onOpenMvControl)
                    OlbyinePill("换源", onClick = onOpenSourceQuality)
                    OlbyinePill(
                        label = if (MusicPlayer.playbackSpeed == 1.0f) "定时" else "${MusicPlayer.playbackSpeed}x",
                        selected = MusicPlayer.sleepRemainingSec > 0 || MusicPlayer.sleepAfterCurrent || MusicPlayer.playbackSpeed != 1.0f,
                        onClick = onOpenTools,
                    )
                }
            }
        }
    }
}

@Composable
private fun OlbyinePlayerSideSheet(
    title: String,
    closeFocus: FocusRequester? = null,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0x99000000)),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .width(370.dp)
                .background(OlbyinePalette.PanelDark)
                .border(1.dp, OlbyinePalette.Border)
                .padding(18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, color = OlbyinePalette.TextPrimary, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                OlbyinePill("关闭", focusRequester = closeFocus, onClick = onDismiss)
            }
            Spacer(Modifier.height(12.dp))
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
        corner = 20.dp,
        focusedScale = 1.07f,
        baseColor = OlbyinePalette.Pill,
        focusedColor = OlbyinePalette.CardHover,
        focusedBorderColor = OlbyinePalette.FocusBg,
        onClick = onClick,
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Text(glyph, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun OlbyineBreathingCover(
    coverUrl: String?,
    title: String,
    playing: Boolean,
    size: Dp,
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
            .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(22.dp)),
    ) {
        MusicCover(
            url = coverUrl,
            modifier = Modifier.size(size),
            corner = 22.dp,
            fallbackText = title.ifBlank { "♪" },
        )
    }
}

private fun formatSleepBadge(remainingSec: Int, afterCurrent: Boolean): String? = when {
    afterCurrent -> "播完本首"
    remainingSec > 0 -> "%d:%02d".format(remainingSec / 60, remainingSec % 60)
    else -> null
}
