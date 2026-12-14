package com.aiotvlauncher.feature.desktop

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.HomeViewModel
import app.orchard.tv.Overlay
import app.orchard.tv.settings.AerialSettings
import coil.compose.AsyncImage
import com.aiotvlauncher.data.desktop.DesktopMusicPrefs
import com.aiotvlauncher.data.desktop.DesktopMusicPrefs.WidgetPos
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicPlayerUi
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.shell.HomeTab
import com.aiotvlauncher.ui.theme.Palette
import kotlin.math.roundToInt

/**
 * 应用页（Aerial 桌面）时间模块旁的「桌面音乐模块」（完全透明 + 随应用滚动与时钟同步隐藏）。
 *
 * ## 功能特性
 * - **完全透明融于壁纸**：无实色卡片底框与描边，靠柔和文字阴影保证亮/暗壁纸下的清晰可读性；
 * - **随应用列表滚动自动隐藏**：实时跟随 `vm.headerAlpha` 与 `vm.headerScrollPx`，
 *   下翻查看更多 App 时与时钟一起上移淡出并在收起后卸载，绝不悬浮遮挡或抢焦点；
 * - **无缝衔接音乐 Tab**：订阅全局 [MusicPlayer] 与 [MusicLibrary]，展示专辑封面、歌名、歌手与实时同步歌词，
 *   支持上一曲 / 播放暂停 / 下一曲与点击封面直达音乐全屏页；
 * - **自由移动与显隐**：遥控器点「移」原地方向键拖动、触屏直接拖拽、点「×」隐藏或设置页恢复。
 */
@Composable
fun BoxScope.DesktopMusicWidget(vm: HomeViewModel) {
    if (!DesktopMusicPrefs.visible) return
    if (vm.screensaverVisible || vm.overlay != Overlay.None) return

    var moveMode by remember { mutableStateOf(false) }
    // 应用页上滑查看下方更多 App 时与时钟同步隐藏，并直接卸载避免遮挡或抢夺焦点
    if (!moveMode && vm.headerAlpha <= 0.02f) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val isPortrait = config.screenHeightDp > config.screenWidthDp

    LaunchedEffect(Unit) {
        DesktopMusicPrefs.init(context)
        MusicPlayer.init(context)
        MusicLibrary.init(context)
    }

    var originX by remember { mutableStateOf(0f) }
    var originY by remember { mutableStateOf(0f) }
    val moveFocus = remember { FocusRequester() }

    LaunchedEffect(moveMode) {
        if (moveMode) {
            runCatching { moveFocus.requestFocus() }
        }
    }

    BackHandler(enabled = moveMode) {
        DesktopMusicPrefs.restoreOffset(originX, originY)
        moveMode = false
    }

    val clockPos = AerialSettings.clockPos
    val clockRight = clockPos.atEnd
    val clockBottom = clockPos.atBottom

    val baseAlignment = when (DesktopMusicPrefs.pos) {
        WidgetPos.BESIDE_CLOCK -> when {
            isPortrait -> Alignment.TopCenter
            clockRight && clockBottom -> Alignment.BottomEnd
            clockRight -> Alignment.TopEnd
            clockBottom -> Alignment.BottomStart
            else -> Alignment.TopStart
        }
        WidgetPos.TOP_LEFT -> Alignment.TopStart
        WidgetPos.TOP_RIGHT -> Alignment.TopEnd
        WidgetPos.BOTTOM_LEFT -> Alignment.BottomStart
        WidgetPos.BOTTOM_RIGHT -> Alignment.BottomEnd
    }

    val basePadding = when (DesktopMusicPrefs.pos) {
        WidgetPos.BESIDE_CLOCK -> when {
            isPortrait -> Modifier.padding(top = 148.dp, start = 14.dp, end = 14.dp)
            clockRight && clockBottom -> Modifier.padding(end = 312.dp, bottom = 200.dp)
            clockRight -> Modifier.padding(end = 312.dp, top = 88.dp)
            clockBottom -> Modifier.padding(start = 312.dp, bottom = 200.dp)
            else -> Modifier.padding(start = 312.dp, top = 88.dp)
        }
        WidgetPos.TOP_LEFT -> Modifier.padding(start = 32.dp, top = 82.dp)
        WidgetPos.TOP_RIGHT -> Modifier.padding(end = 32.dp, top = 82.dp)
        WidgetPos.BOTTOM_LEFT -> Modifier.padding(start = 32.dp, bottom = 36.dp)
        WidgetPos.BOTTOM_RIGHT -> Modifier.padding(end = 32.dp, bottom = 36.dp)
    }

    val currentTrack = MusicPlayer.current
    val fallbackList = remember(MusicLibrary.recent, MusicLibrary.favorites, MusicLibrary.localTracks) {
        MusicLibrary.recent.ifEmpty { MusicLibrary.favorites }.ifEmpty { MusicLibrary.localTracks }
    }
    val previewTrack: MusicTrack? = currentTrack ?: fallbackList.firstOrNull()
    val coverUrl = if (currentTrack != null) {
        MusicPlayer.coverUrl ?: currentTrack.cover
    } else {
        previewTrack?.cover
    }

    val lyric = MusicPlayer.lyric
    val activeLyricIdx = DesktopMusicPrefs.activeLyricIndex(lyric, MusicPlayer.positionMs)
    val activeLyric = if (currentTrack != null) lyric.getOrNull(activeLyricIdx) else null

    val lyricLineText = when {
        currentTrack == null && previewTrack != null ->
            "最近曲目 · 点播放续播或点封面进音乐页"
        currentTrack == null ->
            "点击打开「音乐」页搜歌 / 听榜单"
        MusicPlayer.message != null ->
            MusicPlayer.message.orEmpty()
        MusicPlayer.loading ->
            "正在加载音频与歌词…"
        activeLyric != null && activeLyric.text.isNotBlank() ->
            activeLyric.text
        else ->
            "暂无歌词 · 点封面打开全屏播放"
    }

    fun openMusicTab() {
        MusicPlayerUi.fullscreen = MusicPlayer.current != null
        AppNav.pendingTab = HomeTab.MUSIC
    }

    fun playOrToggle() {
        if (MusicPlayer.current != null) {
            MusicPlayer.toggle()
        } else if (fallbackList.isNotEmpty()) {
            MusicPlayer.play(fallbackList, 0)
        } else {
            openMusicTab()
        }
    }

    fun skipPrev() {
        if (MusicPlayer.current != null) {
            MusicPlayer.prev()
        } else if (fallbackList.isNotEmpty()) {
            MusicPlayer.play(fallbackList, fallbackList.lastIndex)
        } else {
            openMusicTab()
        }
    }

    fun skipNext() {
        if (MusicPlayer.current != null) {
            MusicPlayer.next()
        } else if (fallbackList.isNotEmpty()) {
            MusicPlayer.play(fallbackList, if (fallbackList.size > 1) 1 else 0)
        } else {
            openMusicTab()
        }
    }

    val shape = RoundedCornerShape(16.dp)
    val textShadow = remember {
        Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 6f)
    }

    Box(
        modifier = Modifier
            .align(baseAlignment)
            .then(basePadding)
            .offset {
                IntOffset(
                    x = with(density) { DesktopMusicPrefs.offsetX.dp.roundToPx() },
                    y = with(density) { DesktopMusicPrefs.offsetY.dp.roundToPx() } -
                        if (moveMode) 0 else vm.headerScrollPx.roundToInt(),
                )
            }
            .graphicsLayer {
                alpha = if (moveMode) 1f else vm.headerAlpha
            }
            .then(
                if (isPortrait) Modifier.fillMaxWidth().widthIn(max = 312.dp)
                else Modifier.width(292.dp)
            )
            // 完全透明且不做外层 clip，避免圆形焦点框放大时边缘被裁切变形；仅原地移动模式亮起绿框
            .background(Color.Transparent)
            .then(
                if (moveMode) Modifier.border(2.dp, Palette.FocusGreen, shape) else Modifier
            )
            .pointerInput(density) {
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        DesktopMusicPrefs.dragBy(
                            dxDp = dragAmount.x / density.density,
                            dyDp = dragAmount.y / density.density,
                        )
                    },
                    onDragEnd = { DesktopMusicPrefs.commitDrag() },
                    onDragCancel = { DesktopMusicPrefs.commitDrag() },
                )
            }
            .padding(horizontal = 6.dp, vertical = 6.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                FocusableTile(
                    modifier = Modifier.weight(1f),
                    corner = 10.dp,
                    focusedScale = 1.02f,
                    baseColor = Color.Transparent,
                    focusedColor = Color(0x22FFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusGreen,
                    onClick = { openMusicTab() },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 3.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 专辑封面
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x24FFFFFF))
                                .border(
                                    width = 1.dp,
                                    color = if (MusicPlayer.playing) Palette.FocusGreen.copy(alpha = 0.75f) else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(10.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (!coverUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = coverUrl,
                                    contentDescription = previewTrack?.title ?: "专辑封面",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.matchParentSize(),
                                )
                            } else {
                                Text(
                                    text = "♪",
                                    color = Color.White,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    style = TextStyle(shadow = textShadow),
                                )
                            }
                        }

                        Spacer(Modifier.width(9.dp))

                        // 歌名 + 歌手 + 实时歌词
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = previewTrack?.title ?: "桌面音乐",
                                color = Color.White,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = TextStyle(shadow = textShadow),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(1.dp))
                            Text(
                                text = listOfNotNull(
                                    previewTrack?.artist?.takeIf { it.isNotBlank() },
                                    MusicPlayer.activeStreamLabel?.takeIf { currentTrack != null && it.isNotBlank() },
                                ).joinToString(" · ").ifBlank {
                                    if (currentTrack != null) "正在播放" else "无缝同步音乐页"
                                },
                                color = Color(0xD9FFFFFF),
                                fontSize = 10.sp,
                                style = TextStyle(shadow = textShadow),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = lyricLineText,
                                color = if (activeLyric != null) Color.White else Color(0xCCFFFFFF),
                                fontSize = 10.5.sp,
                                fontWeight = if (activeLyric != null) FontWeight.Medium else FontWeight.Normal,
                                style = TextStyle(shadow = textShadow),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Spacer(Modifier.width(4.dp))

                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DesktopCircleIconButton(
                        description = if (moveMode) "保存位置" else "移动音乐模块",
                        buttonSize = 24.dp,
                        active = moveMode,
                        modifier = Modifier
                            .focusRequester(moveFocus)
                            .onPreviewKeyEvent { ev ->
                                if (!moveMode || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionLeft -> { DesktopMusicPrefs.nudge(-1, 0); true }
                                    Key.DirectionRight -> { DesktopMusicPrefs.nudge(1, 0); true }
                                    Key.DirectionUp -> { DesktopMusicPrefs.nudge(0, -1); true }
                                    Key.DirectionDown -> { DesktopMusicPrefs.nudge(0, 1); true }
                                    Key.Enter, Key.DirectionCenter, Key.NumPadEnter -> {
                                        moveMode = false
                                        true
                                    }
                                    Key.Back, Key.Escape -> {
                                        DesktopMusicPrefs.restoreOffset(originX, originY)
                                        moveMode = false
                                        true
                                    }
                                    else -> false
                                }
                            },
                        onClick = {
                            if (!moveMode) {
                                originX = DesktopMusicPrefs.offsetX
                                originY = DesktopMusicPrefs.offsetY
                                moveMode = true
                            } else {
                                moveMode = false
                            }
                        },
                    ) {
                        DesktopMoveSymbol(confirming = moveMode)
                    }

                    DesktopCircleIconButton(
                        description = "隐藏音乐模块",
                        buttonSize = 24.dp,
                        onClick = {
                            moveMode = false
                            DesktopMusicPrefs.chooseVisible(false)
                            Toast.makeText(
                                context,
                                "已隐藏桌面音乐，可在「设置 → 顶部导航」重新显示",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        DesktopCloseSymbol()
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            if (moveMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Palette.FocusGreenSoft)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "方向键移动 · 确认保存 · 返回取消",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${DesktopMusicPrefs.offsetX.roundToInt()},${DesktopMusicPrefs.offsetY.roundToInt()}",
                        color = Color(0xE6FFFFFF),
                        fontSize = 9.5.sp,
                    )
                }
            } else {
                val duration = MusicPlayer.durationMs.coerceAtLeast(0L)
                val position = MusicPlayer.positionMs.coerceIn(0L, duration.coerceAtLeast(1L))
                val fraction = if (duration > 0L) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DesktopCircleIconButton(
                        description = "上一曲",
                        buttonSize = 28.dp,
                        onClick = { skipPrev() },
                    ) {
                        DesktopPlaySymbol(DesktopPlayGlyph.PREV, modifier = Modifier.size(13.dp))
                    }
                    DesktopCircleIconButton(
                        description = if (MusicPlayer.playing) "暂停" else "播放",
                        buttonSize = 32.dp,
                        onClick = { playOrToggle() },
                    ) {
                        DesktopPlaySymbol(
                            glyph = when {
                                MusicPlayer.loading || MusicPlayer.buffering -> DesktopPlayGlyph.LOADING
                                MusicPlayer.playing -> DesktopPlayGlyph.PAUSE
                                else -> DesktopPlayGlyph.PLAY
                            },
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    DesktopCircleIconButton(
                        description = "下一曲",
                        buttonSize = 28.dp,
                        onClick = { skipNext() },
                    ) {
                        DesktopPlaySymbol(DesktopPlayGlyph.NEXT, modifier = Modifier.size(13.dp))
                    }

                    Spacer(Modifier.width(4.dp))

                    Column(Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Color(0x40FFFFFF)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction)
                                    .height(2.5.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(Color.White),
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (currentTrack != null) DesktopMusicPrefs.formatTime(position) else "音乐",
                                color = Color(0xCCFFFFFF),
                                fontSize = 9.sp,
                                style = TextStyle(shadow = textShadow),
                            )
                            Text(
                                text = if (duration > 0L) DesktopMusicPrefs.formatTime(duration) else "${fallbackList.size} 首",
                                color = Color(0xB3FFFFFF),
                                fontSize = 9.sp,
                                style = TextStyle(shadow = textShadow),
                            )
                        }
                    }
                }
            }
        }
    }
}
