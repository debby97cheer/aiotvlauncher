package com.aiotvlauncher.feature.music

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 锁屏 / 息屏纯净遥控器操作轻提示总线（无突兀底部按钮栏，仅在按键瞬间轻柔浮现 1.8 秒）。 */
internal object LockAodHud {
    var message by mutableStateOf<String?>(null)
    var seq by mutableIntStateOf(0)

    fun show(text: String) {
        message = text
        seq++
    }
}

/**
 * 16 种净室原创纯净锁屏播放界面（无底部突兀控制按钮栏，全遥控器/触屏零遮挡沉浸操作）：
 * - 短按确认 / 单击屏幕：播放 / 暂停；
 * - 长按确认 / 长按屏幕：红心收藏 / 取消收藏；
 * - 方向键 ↑ / ↓：上一首 / 下一首；
 * - 方向键 ← / →：后退 10 秒 / 快进 10 秒；
 * - 菜单键 / 双击空白：切换 16 种锁屏样式；
 * - 返回键 / 上滑：解锁亮屏退出。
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
    var hintDimmed by remember { mutableStateOf(false) }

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

    LaunchedEffect(Unit) {
        delay(3_600)
        hintDimmed = true
    }

    LaunchedEffect(LockAodHud.seq) {
        if (LockAodHud.message != null) {
            delay(1_800)
            LockAodHud.message = null
        }
    }

    val curLyric = remember(MusicPlayer.lyric, MusicPlayer.positionMs) {
        val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
        idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it] }
    }
    val liked = track != null && MusicLibrary.isFavorite(track.id)

    val spinInf = rememberInfiniteTransition(label = "lockSpin")
    val discAngle by spinInf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Restart),
        label = "discAngle",
    )
    val hintAlpha by animateFloatAsState(if (hintDimmed) 0.24f else 0.72f, tween(800), label = "hintAlpha")

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B0F))
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        MusicPlayer.toggle()
                        LockAodHud.show(if (MusicPlayer.playing) "❚❚ 已暂停" else "▶ 继续播放")
                    },
                    onDoubleTap = {
                        val next = RadMusicPrefs.lockScreenStyle.next()
                        RadMusicPrefs.setLockScreenStyle(context, next)
                        LockAodHud.show("样式 · ${next.label} (${next.ordinal + 1}/16)")
                    },
                    onLongPress = {
                        MusicPlayer.current?.let { t ->
                            val nowLiked = MusicLibrary.toggleFavorite(t)
                            LockAodHud.show(if (nowLiked) "♥ 已红心收藏「${t.title}」" else "♡ 已取消收藏")
                        }
                    },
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
                .padding(horizontal = if (isLandscape) 48.dp else 24.dp, vertical = if (isLandscape) 26.dp else 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 极淡样式角标与收藏态点缀（无按钮边框，零视觉打扰）
            Row(
                modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = hintAlpha + 0.16f },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${style.label} · ${style.ordinal + 1}/16",
                    color = Color(0xCCFFFFFF),
                    fontSize = 11.5.sp,
                )
                Text(
                    text = buildString {
                        if (liked) append("♥ 已收藏  ")
                        append(if (MusicPlayer.playing) "▶ 播放中" else "❚❚ 已暂停")
                    },
                    color = if (liked) OlbyinePalette.Pink else Color(0xBBFFFFFF),
                    fontSize = 11.5.sp,
                )
            }

            // 中央纯净艺术舞台（全部 16 种锁屏样式完整保留，空间更舒展大气）
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when (style) {
                    LockScreenStyle.GIANT_CLOCK -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = if (isLandscape) 118.sp else 92.sp, fontWeight = FontWeight.Black)
                            Text(nowDate, color = OlbyinePalette.Pink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(22.dp))
                            Text(track?.title ?: "未播放", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let {
                                Spacer(Modifier.height(8.dp))
                                Text(it.text, color = OlbyinePalette.TextSecondary, fontSize = 16.sp, textAlign = TextAlign.Center)
                            }
                        }
                    }

                    LockScreenStyle.VINYL -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color(0xDDFFFFFF), fontSize = 32.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            Box(
                                modifier = Modifier
                                    .size(if (isLandscape) 246.dp else 224.dp)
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
                                    modifier = Modifier.size(if (isLandscape) 126.dp else 114.dp),
                                    corner = 64.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Box(Modifier.size(20.dp).clip(CircleShape).background(Color(0xFF0A0B0F)))
                            }
                            Spacer(Modifier.height(18.dp))
                            Text(track?.title ?: "彩胶模式", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let {
                                Spacer(Modifier.height(6.dp))
                                Text(it.text, color = OlbyinePalette.Pink, fontSize = 16.sp, textAlign = TextAlign.Center)
                            }
                        }
                    }

                    LockScreenStyle.CASSETTE -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color(0xDDFFFFFF), fontSize = 34.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            Spacer(Modifier.height(18.dp))
                            Box(
                                modifier = Modifier
                                    .width(if (isLandscape) 370.dp else 306.dp)
                                    .height(206.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xFF222430))
                                    .border(2.dp, OlbyinePalette.Pink.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                                    .padding(18.dp),
                            ) {
                                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        text = "SIDE A · ${track?.title?.take(20) ?: "CASSETTE"}",
                                        color = Color(0xFFFFD166),
                                        fontSize = 13.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 26.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        repeat(2) {
                                            Box(
                                                modifier = Modifier
                                                    .size(62.dp)
                                                    .graphicsLayer { rotationZ = if (MusicPlayer.playing) discAngle else 0f }
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF101118))
                                                    .border(3.dp, Color.White, CircleShape),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("✦", color = OlbyinePalette.Pink, fontSize = 20.sp)
                                            }
                                        }
                                    }
                                    Text(
                                        text = curLyric?.text ?: (track?.artist ?: "HI-FI STEREO TAPE"),
                                        color = Color.White,
                                        fontSize = 13.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    LockScreenStyle.TERMINAL -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF071109))
                                .border(1.dp, Color(0xFF22C55E), RoundedCornerShape(12.dp))
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Text("olbyine@lock:~$ status --time $nowTime", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 13.5.sp)
                            Text("TRACK  : ${track?.title ?: "IDLE"}", color = Color(0xFF86EFAC), fontFamily = FontFamily.Monospace, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Text("ARTIST : ${track?.artist ?: "UNKNOWN"}", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 13.5.sp)
                            Text("SOURCE : ${MusicPlayer.activeStreamLabel ?: "ACTIVE"}", color = Color(0xFF22C55E), fontFamily = FontFamily.Monospace, fontSize = 12.5.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("> ${curLyric?.text ?: "waiting for lyric stream..."}", color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 18.sp)
                            curLyric?.translation?.let {
                                Text("  // $it", color = Color(0xFF4ADE80), fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                            }
                        }
                    }

                    LockScreenStyle.POLAROID -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Light)
                            Spacer(Modifier.height(14.dp))
                            Column(
                                modifier = Modifier
                                    .width(256.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFFF6F4EE))
                                    .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(228.dp),
                                    corner = 2.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Spacer(Modifier.height(14.dp))
                                Text(track?.title ?: "Polaroid", color = Color(0xFF1A1A1F), fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(curLyric?.text ?: (track?.artist ?: ""), color = Color(0xFF555562), fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    LockScreenStyle.MAGAZINE -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.5.dp, Color(0x66FFFFFF), RoundedCornerShape(8.dp))
                                .padding(24.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("MUSIC MONTHLY", color = OlbyinePalette.Pink, fontSize = 13.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Serif)
                                Text("$nowDate · $nowTime", color = Color(0xCCFFFFFF), fontSize = 12.5.sp)
                            }
                            Spacer(Modifier.height(16.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(if (isLandscape) 176.dp else 120.dp),
                                    corner = 8.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(track?.title ?: "封面人物", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Serif, maxLines = 2)
                                    Spacer(Modifier.height(6.dp))
                                    Text(track?.artist ?: "", color = OlbyinePalette.Pink, fontSize = 14.sp, fontFamily = FontFamily.Serif)
                                    Spacer(Modifier.height(12.dp))
                                    Text(curLyric?.text ?: "沉浸聆听", color = Color(0xEEFFFFFF), fontSize = 17.sp, fontFamily = FontFamily.Serif, maxLines = 2)
                                }
                            }
                        }
                    }

                    LockScreenStyle.RING, LockScreenStyle.SPECTRUM -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(nowTime, color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold)
                            Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                            Spacer(Modifier.height(12.dp))
                            Box(Modifier.size(236.dp), contentAlignment = Alignment.Center) {
                                OlbyineMusicVisualizer(
                                    style = if (style == LockScreenStyle.RING) VisualizerStyle.RING else VisualizerStyle.MIRROR,
                                    playing = MusicPlayer.playing,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (style == LockScreenStyle.RING) {
                                    MusicCover(
                                        url = MusicPlayer.coverUrl ?: track?.cover,
                                        modifier = Modifier.size(132.dp),
                                        corner = 66.dp,
                                        fallbackText = track?.title ?: "♪",
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(track?.title ?: "", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            curLyric?.let { Text(it.text, color = OlbyinePalette.Pink, fontSize = 16.sp, textAlign = TextAlign.Center) }
                        }
                    }

                    LockScreenStyle.SPLIT -> {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            Column(Modifier.weight(0.45f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(nowTime, color = Color.White, fontSize = 54.sp, fontWeight = FontWeight.Bold)
                                Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 13.sp)
                                Spacer(Modifier.height(14.dp))
                                MusicCover(
                                    url = MusicPlayer.coverUrl ?: track?.cover,
                                    modifier = Modifier.size(176.dp),
                                    corner = 20.dp,
                                    fallbackText = track?.title ?: "♪",
                                )
                            }
                            Column(Modifier.weight(0.55f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(track?.title ?: "", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                                Text(track?.artist ?: "", color = OlbyinePalette.Pink, fontSize = 15.sp)
                                Spacer(Modifier.height(10.dp))
                                Text(curLyric?.text ?: "暂无歌词", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                curLyric?.translation?.let {
                                    Text(it, color = OlbyinePalette.TextSecondary, fontSize = 15.sp)
                                }
                            }
                        }
                    }

                    LockScreenStyle.IMMERSIVE_LYRIC -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("$nowTime · $nowDate", color = Color(0x99FFFFFF), fontSize = 15.sp)
                            Spacer(Modifier.height(26.dp))
                            Text(
                                text = curLyric?.text ?: (track?.title ?: "沉浸歌词"),
                                color = Color.White,
                                fontSize = if (isLandscape) 38.sp else 28.sp,
                                fontWeight = FontWeight.Black,
                                textAlign = TextAlign.Center,
                                lineHeight = 44.sp,
                            )
                            curLyric?.translation?.let {
                                Spacer(Modifier.height(12.dp))
                                Text(it, color = OlbyinePalette.Pink, fontSize = 19.sp, textAlign = TextAlign.Center)
                            }
                            Spacer(Modifier.height(22.dp))
                            Text("${track?.title ?: ""} — ${track?.artist ?: ""}", color = OlbyinePalette.TextSecondary, fontSize = 14.sp)
                        }
                    }

                    else -> {
                        val neonGlow = style == LockScreenStyle.NEON
                        val wrapCard = style == LockScreenStyle.GLASS_CANVAS
                        val inner: @Composable () -> Unit = {
                            Column(
                                modifier = Modifier.padding(if (wrapCard) 24.dp else 0.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = nowTime,
                                    color = if (neonGlow) Color(0xFF38BDF8) else Color.White,
                                    fontSize = if (isLandscape) 66.sp else 54.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(nowDate, color = OlbyinePalette.TextSecondary, fontSize = 13.5.sp)
                                if (style != LockScreenStyle.MINIMAL) {
                                    Spacer(Modifier.height(18.dp))
                                    MusicCover(
                                        url = MusicPlayer.coverUrl ?: track?.cover,
                                        modifier = Modifier.size(if (style == LockScreenStyle.BIG_COVER) 224.dp else 178.dp),
                                        corner = 22.dp,
                                        fallbackText = track?.title ?: "♪",
                                    )
                                }
                                Spacer(Modifier.height(18.dp))
                                Text(
                                    text = track?.title ?: "未在播放",
                                    color = if (neonGlow) Color(0xFFF472B6) else Color.White,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(track?.artist ?: "", color = OlbyinePalette.TextSecondary, fontSize = 14.sp)
                                curLyric?.let {
                                    Spacer(Modifier.height(12.dp))
                                    Text(
                                        text = it.text,
                                        color = if (neonGlow) Color(0xFF7DD3FC) else OlbyinePalette.Pink,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                        if (wrapCard) {
                            OlbyineGlassCard(corner = 28.dp, fillAlpha = 0.45f) { inner() }
                        } else {
                            inner()
                        }
                    }
                }
            }

            // 极克制底部无边框微字遥控提示（3.6s 后自然淡化，彻底告别突兀按钮条）
            Text(
                text = "确认 播放/暂停 · 长按确认 收藏 · 上下 切歌 · 左右 快进退 · 菜单/双击 换样式 · 返回 解锁",
                color = Color.White.copy(alpha = hintAlpha),
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 按键瞬间浮现的轻柔胶囊 HUD（1.8s 后自动淡出）
        AnimatedVisibility(
            visible = LockAodHud.message != null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 54.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xCC14151E))
                    .border(1.dp, OlbyinePalette.Pink.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            ) {
                Text(
                    text = LockAodHud.message.orEmpty(),
                    color = Color.White,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * 纯黑 OLED 息屏显示（AOD）界面（100% 净室原创，无底部按钮栏，全遥控器按键/触屏操作）：
 * - 纯黑 `#000000` 背景，每 45 秒缓慢微移像素防烧屏；
 * - 遥控器与锁屏完全一致：短按确认暂停/播放、长按确认收藏、上下切歌、左右快进退、返回退出。
 */
@Composable
internal fun OlbyineAodContent(
    onWake: () -> Unit,
) {
    val context = LocalContext.current
    val track = MusicPlayer.current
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

    LaunchedEffect(LockAodHud.seq) {
        if (LockAodHud.message != null) {
            delay(1_800)
            LockAodHud.message = null
        }
    }

    val shiftX = ((burnInStep % 4) - 1.5f) * 6f
    val shiftY = ((burnInStep / 4) - 1f) * 8f

    val curLyric = remember(MusicPlayer.lyric, MusicPlayer.positionMs) {
        val idx = MusicLyric.activeIndex(MusicPlayer.lyric, MusicPlayer.positionMs)
        idx.takeIf { it >= 0 }?.let { MusicPlayer.lyric[it] }
    }
    val liked = track != null && MusicLibrary.isFavorite(track.id)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        MusicPlayer.toggle()
                        LockAodHud.show(if (MusicPlayer.playing) "❚❚ 已暂停" else "▶ 继续播放")
                    },
                    onDoubleTap = { onWake() },
                    onLongPress = {
                        MusicPlayer.current?.let { t ->
                            val nowLiked = MusicLibrary.toggleFavorite(t)
                            LockAodHud.show(if (nowLiked) "♥ 已红心收藏" else "♡ 已取消收藏")
                        }
                    },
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
                fontSize = 80.sp,
                fontWeight = FontWeight.Thin,
            )
            val dateLine = buildString {
                append(nowDate)
                if (batteryPct >= 0) append("  ·  电量 $batteryPct%")
                if (liked) append("  ·  ♥")
            }
            Text(dateLine, color = Color(0xFF7A7D8A), fontSize = 13.5.sp)

            Spacer(Modifier.height(38.dp))

            Text(
                text = track?.title ?: "未在播放",
                color = Color(0xFFE5E7F0),
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!track?.artist.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(track!!.artist!!, color = Color(0xFF808394), fontSize = 13.sp)
            }

            Spacer(Modifier.height(18.dp))

            Text(
                text = curLyric?.text ?: "♪",
                color = OlbyinePalette.Pink.copy(alpha = 0.85f),
                fontSize = 17.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            curLyric?.translation?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Color(0xFF707384), fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 1)
            }

            Spacer(Modifier.height(34.dp))
            Text(
                text = "确认 播放/暂停 · 长按 收藏 · 上下 切歌 · 左右 快进退 · 返回/双击 唤醒",
                color = Color(0xFF3A3D4A),
                fontSize = 10.5.sp,
                textAlign = TextAlign.Center,
            )
        }

        AnimatedVisibility(
            visible = LockAodHud.message != null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 44.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xCC12131A))
                    .border(1.dp, OlbyinePalette.Pink.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(LockAodHud.message.orEmpty(), color = Color(0xFFE2E4EE), fontSize = 13.sp)
            }
        }
    }
}
