package com.aiotvlauncher.feature.music

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.data.music.RadMusicPrefs.LockScreenStyle
import com.aiotvlauncher.data.music.RadMusicPrefs.VisualizerStyle
import com.aiotvlauncher.ui.components.FocusableTile
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 16 种净室原创锁屏播放样式（支持双击空白处循环切换样式、上滑解锁/返回退出、遥控器焦点友好）：
 * 经典歌词 / 大封面 / 沉浸歌词 / 分屏 / 彩胶唱片 / 巨型时钟 / 音乐月刊 / 磁带 /
 * 圆环 / 余晖 / 律动频谱 / 霓虹 / 极简 / 拍立得 / 终端 / 玻璃画布。
 */
@Composable
internal fun OlbyineLockScreenContent(
    onUnlock: () -> Unit,
) {
    val context = LocalContext.current
    val cfg = LocalConfiguration.current
    val isLandscape = cfg.screenWidthDp >= 640 && cfg.screenWidthDp >= cfg.screenHeightDp
    val track = MusicPlayer.current
    val style = RadMusicPrefs.lockScreenStyle

    var nowTime by remember { mutableStateOf("") }
    var nowDate by remember { mutableStateOf("") }
    var dragAccum by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
        val df = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)
        while (true) {
            val d = Date()
            nowTime = tf.format(d)
            nowDate = df.format(d)
            delay(15_000)
        }
    }

    val curLyric = remember(MusicPlayer.lyric, MusicPlayer.positionMs) {
        val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
        idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it] }
    }

    val spinInf = rememberInfiniteTransition(label = "lockSpin")
    val discAngle by spinInf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Restart),
        label = "discAngle",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B0F))
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        RadMusicPrefs.setLockScreenStyle(context, style.next())
                    }
                )
            }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragAccum < -140f) onUnlock()
                        dragAccum = 0f
                    },
                    onDragCancel = { dragAccum = 0f },
                    onVerticalDrag = { _, dy -> dragAccum += dy },
                )
            },
    ) {
        // 背景渲染按锁屏风格区分
        when (style) {
            LockScreenStyle.TERMINAL -> Box(Modifier.fillMaxSize().background(Color(0xFF050A06)))
            LockScreenStyle.MINIMAL -> Box(Modifier.fillMaxSize().background(Color(0xFF0B0C10)))
            LockScreenStyle.AFTERGLOW -> Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(listOf(Color(0xFF471C3A), Color(0xFF9C4A3B), Color(0xFF16131E)))
                )
            )
            LockScreenStyle.NEON -> Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(listOf(Color(0xFF0B1026), Color(0xFF280D3E), Color(0xFF061B2E)))
                )
            )
            LockScreenStyle.BIG_COVER -> {
                val cov = MusicPlayer.coverUrl ?: track?.cover
                if (!cov.isNullOrBlank()) {
                    AsyncImage(
                        model = cov,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color(0x55000000), Color(0x99000000), Color(0xE60A0B0F)))
                    )
                )
            }
            else -> {
                OlbyineFlowBackdrop(
                    seedKey = track?.id ?: style.name,
                    style = if (style == LockScreenStyle.SPECTRUM) RadMusicPrefs.BackdropStyle.RHYTHM else RadMusicPrefs.BackdropStyle.DYNAMIC,
                    playing = MusicPlayer.playing,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (isLandscape) 40.dp else 22.dp, vertical = if (isLandscape) 24.dp else 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 顶部小栏：当前锁屏样式提示 + 切样式 + 退出
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "锁屏 · ${style.label}（双击空白切样式）",
                    color = Color(0xAAFFFFFF),
                    fontSize = 11.5.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OlbyinePill("切样式 (${style.ordinal + 1}/16)") {
                        RadMusicPrefs.setLockScreenStyle(context, style.next())
                    }
                    OlbyinePill("解锁 / 退出", onClick = onUnlock)
                }
            }

            Spacer(Modifier.height(14.dp))

            // 中央主体按 16 种锁屏样式精细呈现
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when (style) {
                    LockScreenStyle.GIANT_CLOCK -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = if (isLandscape) 104.sp else 84.sp, fontWeight = FontWeight.Black)
                            Text(nowDate, color = OlbyinePalette.Pink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(18.dp))
                            Text(track?.title ?: "未播放", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let {
                                Spacer(Modifier.height(6.dp))
                                Text(it.text, color = OlbyinePalette.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
                            }
                        }
                    }

                    LockScreenStyle.VINYL -> {
                        // 彩胶唱片旋转盘
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color(0xCCFFFFFF), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(14.dp))
                            Box(
                                modifier = Modifier
                                    .size(216.dp)
                                    .graphicsLayer { rotationZ = if (MusicPlayer.playing) discAngle else 0f },
                                contentAlignment = Alignment.Center,
                            ) {
                                Canvas(Modifier.fillMaxSize()) {
                                    val r = size.minDimension / 2f
                                    drawCircle(
                                        brush = Brush.sweepGradient(listOf(Color(0xFF1F1C2E), Color(0xFF47294A), Color(0xFF1E2B42), Color(0xFF1F1C2E))),
                                        radius = r,
                                    )
                                    for (g in 1..5) {
                                        drawCircle(Color(0x28FFFFFF), r * (0.58f + g * 0.07f), style = Stroke(1.dp.toPx()))
                                    }
                                }
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(112.dp),
                                    corner = 56.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Box(Modifier.size(18.dp).clip(CircleShape).background(Color(0xFF0A0B0F)))
                            }
                            Spacer(Modifier.height(14.dp))
                            Text(track?.title ?: "彩胶模式", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let {
                                Spacer(Modifier.height(4.dp))
                                Text(it.text, color = OlbyinePalette.Pink, fontSize = 14.sp, textAlign = TextAlign.Center)
                            }
                        }
                    }

                    LockScreenStyle.CASSETTE -> {
                        // 复古双转轴磁带
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color(0xDDFFFFFF), fontSize = 30.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            Spacer(Modifier.height(14.dp))
                            Box(
                                modifier = Modifier
                                    .width(if (isLandscape) 340.dp else 296.dp)
                                    .height(186.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xFF222430))
                                    .border(2.dp, OlbyinePalette.Pink.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                                    .padding(16.dp),
                            ) {
                                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        text = "SIDE A · ${track?.title?.take(18) ?: "CASSETTE"}",
                                        color = Color(0xFFFFD166),
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        repeat(2) {
                                            Box(
                                                modifier = Modifier
                                                    .size(56.dp)
                                                    .graphicsLayer { rotationZ = if (MusicPlayer.playing) discAngle else 0f }
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF101118))
                                                    .border(3.dp, Color.White, CircleShape),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("✦", color = OlbyinePalette.Pink, fontSize = 18.sp)
                                            }
                                        }
                                    }
                                    Text(
                                        text = curLyric?.text ?: (track?.artist ?: "HI-FI STEREO TAPE"),
                                        color = Color.White,
                                        fontSize = 12.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    LockScreenStyle.TERMINAL -> {
                        // 极客黑底绿字终端样式
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF071109))
                                .border(1.dp, Color(0xFF22C55E), RoundedCornerShape(12.dp))
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("olbyine@lock:~$ status --time $nowTime", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                            Text("TRACK  : ${track?.title ?: "IDLE"}", color = Color(0xFF86EFAC), fontFamily = FontFamily.Monospace, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("ARTIST : ${track?.artist ?: "UNKNOWN"}", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                            Text("SOURCE : ${MusicPlayer.activeStreamLabel ?: "ACTIVE"}", color = Color(0xFF22C55E), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("> ${curLyric?.text ?: "waiting for lyric stream..."}", color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 16.sp)
                            curLyric?.translation?.let {
                                Text("  // $it", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                            }
                        }
                    }

                    LockScreenStyle.POLAROID -> {
                        // 拍立得复古相纸
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Light)
                            Spacer(Modifier.height(12.dp))
                            Column(
                                modifier = Modifier
                                    .width(236.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFFF6F4EE))
                                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(212.dp),
                                    corner = 2.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(track?.title ?: "Polaroid", color = Color(0xFF1A1A1F), fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(curLyric?.text ?: (track?.artist ?: ""), color = Color(0xFF555562), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    LockScreenStyle.MAGAZINE -> {
                        // 音乐月刊封面版式
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.5.dp, Color(0x66FFFFFF), RoundedCornerShape(8.dp))
                                .padding(20.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("MUSIC MONTHLY", color = OlbyinePalette.Pink, fontSize = 12.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Serif)
                                Text("$nowDate · $nowTime", color = Color(0xCCFFFFFF), fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(if (isLandscape) 150.dp else 112.dp),
                                    corner = 8.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(track?.title ?: "封面人物", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Serif, maxLines = 2)
                                    Spacer(Modifier.height(4.dp))
                                    Text(track?.artist ?: "", color = OlbyinePalette.Pink, fontSize = 13.sp, fontFamily = FontFamily.Serif)
                                    Spacer(Modifier.height(10.dp))
                                    Text(curLyric?.text ?: "沉浸聆听", color = Color(0xDDFFFFFF), fontSize = 15.sp, fontFamily = FontFamily.Serif, maxLines = 2)
                                }
                            }
                        }
                    }

                    LockScreenStyle.RING, LockScreenStyle.SPECTRUM -> {
                        // 圆环 / 律动频谱锁屏
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold)
                            Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            Box(Modifier.size(210.dp), contentAlignment = Alignment.Center) {
                                OlbyineMusicVisualizer(
                                    style = if (style == LockScreenStyle.RING) VisualizerStyle.RING else VisualizerStyle.MIRROR,
                                    playing = MusicPlayer.playing,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (style == LockScreenStyle.RING) {
                                    MusicCover(
                                        url = MusicPlayer.coverUrl ?: track?.cover,
                                        modifier = Modifier.size(116.dp),
                                        corner = 58.dp,
                                        fallbackText = track?.title ?: "♪",
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(track?.title ?: "", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let { Text(it.text, color = OlbyinePalette.Pink, fontSize = 14.sp, textAlign = TextAlign.Center) }
                        }
                    }

                    LockScreenStyle.SPLIT -> {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            Column(Modifier.weight(0.45f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(nowTime, color = Color.White, fontSize = 46.sp, fontWeight = FontWeight.Bold)
                                Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 12.sp)
                                Spacer(Modifier.height(12.dp))
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(150.dp),
                                    corner = 18.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                            }
                            Column(Modifier.weight(0.55f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(track?.title ?: "", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                Text(track?.artist ?: "", color = OlbyinePalette.Pink, fontSize = 14.sp)
                                Spacer(Modifier.height(8.dp))
                                Text(curLyric?.text ?: "暂无歌词", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                                curLyric?.translation?.let {
                                    Text(it, color = OlbyinePalette.TextSecondary, fontSize = 14.sp)
                                }
                            }
                        }
                    }

                    LockScreenStyle.IMMERSIVE_LYRIC -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("$nowTime · $nowDate", color = Color(0x99FFFFFF), fontSize = 14.sp)
                            Spacer(Modifier.height(22.dp))
                            Text(
                                text = curLyric?.text ?: (track?.title ?: "沉浸歌词"),
                                color = Color.White,
                                fontSize = if (isLandscape) 34.sp else 26.sp,
                                fontWeight = FontWeight.Black,
                                textAlign = TextAlign.Center,
                                lineHeight = 38.sp,
                            )
                            curLyric?.translation?.let {
                                Spacer(Modifier.height(10.dp))
                                Text(it, color = OlbyinePalette.Pink, fontSize = 17.sp, textAlign = TextAlign.Center)
                            }
                            Spacer(Modifier.height(20.dp))
                            Text("${track?.title ?: ""} — ${track?.artist ?: ""}", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                        }
                    }

                    else -> {
                        // 经典歌词 / 大封面 / 余晖 / 霓虹 / 极简 / 玻璃画布
                        val neonGlow = style == LockScreenStyle.NEON
                        val wrapCard = style == LockScreenStyle.GLASS_CANVAS
                        val inner: @Composable () -> Unit = {
                            Column(
                                modifier = Modifier.padding(if (wrapCard) 20.dp else 0.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = nowTime,
                                    color = if (neonGlow) Color(0xFF38BDF8) else Color.White,
                                    fontSize = if (isLandscape) 58.sp else 50.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                                if (style != LockScreenStyle.MINIMAL) {
                                    Spacer(Modifier.height(14.dp))
                                    MusicCover(
                                        url = MusicPlayer.coverUrl ?: track?.cover,
                                        modifier = Modifier.size(if (style == LockScreenStyle.BIG_COVER) 200.dp else 156.dp),
                                        corner = 20.dp,
                                        fallbackText = track?.title ?: "♪",
                                    )
                                }
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    text = track?.title ?: "未在播放",
                                    color = if (neonGlow) Color(0xFFF472B6) else Color.White,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(track?.artist ?: "", color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                                curLyric?.let {
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        text = it.text,
                                        color = if (neonGlow) Color(0xFF7DD3FC) else OlbyinePalette.Pink,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                        if (wrapCard) {
                            OlbyineGlassCard(corner = 26.dp, fillAlpha = 0.45f) { inner() }
                        } else {
                            inner()
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // 锁屏底部播控栏
            OlbyineGlassCard(corner = 22.dp, fillAlpha = 0.48f) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val liked = track != null && MusicLibrary.isFavorite(track.id)
                    OlbyinePill(if (liked) "♥ 已收藏" else "♡ 收藏") { track?.let { MusicLibrary.toggleFavorite(it) } }
                    OlbyinePill("⏮ 上一首") { MusicPlayer.prev() }
                    OlbyinePill(if (MusicPlayer.playing) "❚❚ 暂停" else "▶ 播放", accent = true) { MusicPlayer.toggle() }
                    OlbyinePill("⏭ 下一首") { MusicPlayer.next() }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("向上滑动或按返回键离开锁屏", color = Color(0x66FFFFFF), fontSize = 11.sp)
        }
    }
}

/**
 * 纯黑 OLED 息屏显示（AOD）界面（100% 净室原创）：
 * - 纯黑 `#000000` 背景，每 45 秒缓慢微移像素防烧屏；
 * - 展示极简大时钟、日期、系统电量、当前曲目、实时同步歌词与低亮播控；
 * - 点击/长按「队列」可微提亮快速切歌，双击空白处或按返回键退出。
 */
@Composable
internal fun OlbyineAodContent(
    onWake: () -> Unit,
    onPanelOpenChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val track = MusicPlayer.current
    var queueOpen by remember { mutableStateOf(false) }
    var nowTime by remember { mutableStateOf("") }
    var nowDate by remember { mutableStateOf("") }
    var batteryPct by remember { mutableIntStateOf(-1) }
    var burnInStep by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
        val df = SimpleDateFormat("M月d日 E", Locale.CHINA)
        while (true) {
            val d = Date()
            nowTime = tf.format(d)
            nowDate = df.format(d)
            val bm = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            if (bm != null) {
                val lv = bm.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val sc = bm.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                if (lv >= 0) batteryPct = (lv * 100) / sc
            }
            delay(15_000)
            burnInStep = (burnInStep + 1) % 12
        }
    }

    LaunchedEffect(queueOpen) {
        onPanelOpenChanged(queueOpen)
    }

    // 防烧屏缓慢偏移（±12dp 微移）
    val shiftX = ((burnInStep % 4) - 1.5f) * 6f
    val shiftY = ((burnInStep / 4) - 1f) * 8f

    val curLyric = remember(MusicPlayer.lyric, MusicPlayer.positionMs) {
        val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
        idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it] }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onWake() },
                    onLongPress = { queueOpen = !queueOpen },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .offset(x = shiftX.dp, y = shiftY.dp)
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = nowTime,
                color = Color(0xFFD8DAE6),
                fontSize = 72.sp,
                fontWeight = FontWeight.Thin,
            )
            val dateLine = buildString {
                append(nowDate)
                if (batteryPct >= 0) append("  ·  电量 $batteryPct%")
            }
            Text(dateLine, color = Color(0xFF7A7D8A), fontSize = 13.sp)

            Spacer(Modifier.height(34.dp))

            Text(
                text = track?.title ?: "未在播放",
                color = Color(0xFFE5E7F0),
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!track?.artist.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(track!!.artist!!, color = Color(0xFF808394), fontSize = 12.5.sp)
            }

            Spacer(Modifier.height(16.dp))

            Text(
                text = curLyric?.text ?: "♪",
                color = OlbyinePalette.Pink.copy(alpha = 0.85f),
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            curLyric?.translation?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Color(0xFF707384), fontSize = 12.5.sp, textAlign = TextAlign.Center, maxLines = 1)
            }

            Spacer(Modifier.height(30.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OlbyinePill("⏮") { MusicPlayer.prev() }
                OlbyinePill(if (MusicPlayer.playing) "❚❚" else "▶", selected = true) { MusicPlayer.toggle() }
                OlbyinePill("⏭") { MusicPlayer.next() }
                OlbyinePill("队列") { queueOpen = !queueOpen }
                OlbyinePill("唤醒", onClick = onWake)
            }

            Spacer(Modifier.height(14.dp))
            Text("双击空白或按返回键唤醒 · 长按展开队列", color = Color(0xFF454854), fontSize = 10.5.sp)
        }

        if (queueOpen) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xCC000000)),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(340.dp)
                        .background(Color(0xFF0E0F14))
                        .border(1.dp, OlbyinePalette.Border)
                        .padding(16.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("息屏队列 (${MusicPlayer.queue.size})", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        OlbyinePill("收起") { queueOpen = false }
                    }
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(MusicPlayer.queue, key = { idx, t -> "aod_${idx}_${t.id}" }) { idx, item ->
                            OlbyineTrackRow(
                                track = item,
                                index = idx,
                                active = idx == MusicPlayer.index,
                                onClick = {
                                    MusicPlayer.playAt(idx)
                                    queueOpen = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
