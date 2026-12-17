package com.aiotvlauncher.feature.music

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MusicLyric
import com.aiotvlauncher.data.music.RadMusicPrefs.MvLyricStyle
import com.aiotvlauncher.data.music.RadMusicPrefs.VisualizerStyle
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.ui.components.FocusableTile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 中英文混排自动补轻空格，提升可读性。 */
internal fun formatCjkLatinSpacing(raw: String): String {
    if (raw.length < 2) return raw
    val sb = StringBuilder(raw.length + 6)
    for (i in raw.indices) {
        val c = raw[i]
        sb.append(c)
        if (i + 1 < raw.length) {
            val n = raw[i + 1]
            val cCjk = c.code in 0x4E00..0x9FFF
            val nCjk = n.code in 0x4E00..0x9FFF
            val cLat = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'
            val nLat = n in 'A'..'Z' || n in 'a'..'z' || n in '0'..'9'
            if ((cCjk && nLat) || (cLat && nCjk)) sb.append(' ')
        }
    }
    return sb.toString()
}

/** 识别制作人员元信息行（作词/作曲/编曲等），摘录时自动过滤。 */
internal fun isCreditLyricLine(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty()) return true
    val prefixes = listOf(
        "作词", "作曲", "编曲", "制作人", "混音", "母带", "录音", "监制",
        "和声", "吉他", "钢琴", "贝斯", "鼓", "弦乐", "出品", "发行",
        "词：", "曲：", "词:", "曲:", "OP", "SP", "Arranger", "Producer",
    )
    return prefixes.any { p -> t.startsWith(p, ignoreCase = true) }
}

/** 计算当前歌词行播放进度 (0f..1f)，用于逐字扫光与动画驱动。 */
internal fun currentLineProgress(lines: List<LyricLine>, activeIdx: Int, positionMs: Long, totalMs: Long): Float {
    if (activeIdx !in lines.indices) return 0f
    val start = lines[activeIdx].timeMs
    val end = lines.getOrNull(activeIdx + 1)?.timeMs
        ?: totalMs.takeIf { it > start }
        ?: (start + 4_500L)
    val span = (end - start).coerceAtLeast(800L)
    return ((positionMs - start).toFloat() / span.toFloat()).coerceIn(0f, 1f)
}

/** 逐字扫光高亮文本（开启逐字模式按当前句进度逐字点亮，关闭则整体高亮）。 */
@Composable
internal fun SweepLyricText(
    text: String,
    progress: Float,
    wordByWord: Boolean,
    fontSize: TextUnit,
    textAlign: TextAlign = TextAlign.Center,
    fontStyle: FontStyle = FontStyle.Normal,
    fontFamily: FontFamily = FontFamily.Default,
    highlightColor: Color = Color.White,
    accentColor: Color = OlbyinePalette.Pink,
    dimColor: Color = Color(0x8CFFFFFF),
    modifier: Modifier = Modifier,
) {
    val formatted = remember(text) { formatCjkLatinSpacing(text) }
    if (!wordByWord || formatted.length <= 1) {
        Text(
            text = formatted,
            color = highlightColor,
            fontSize = fontSize,
            fontWeight = FontWeight.Bold,
            fontStyle = fontStyle,
            fontFamily = fontFamily,
            lineHeight = (fontSize.value + 9).sp,
            textAlign = textAlign,
            modifier = modifier,
        )
        return
    }
    val litCount = (formatted.length * progress.coerceIn(0f, 1f)).toInt().coerceIn(0, formatted.length)
    val annotated = remember(formatted, litCount, highlightColor, accentColor, dimColor) {
        buildAnnotatedString {
            if (litCount > 0) {
                withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.Bold)) {
                    append(formatted.substring(0, litCount))
                }
            }
            if (litCount < formatted.length) {
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append(formatted[litCount])
                }
                if (litCount + 1 < formatted.length) {
                    withStyle(SpanStyle(color = dimColor, fontWeight = FontWeight.SemiBold)) {
                        append(formatted.substring(litCount + 1))
                    }
                }
            }
        }
    }
    Text(
        text = annotated,
        fontSize = fontSize,
        fontStyle = fontStyle,
        fontFamily = fontFamily,
        lineHeight = (fontSize.value + 9).sp,
        textAlign = textAlign,
        modifier = modifier,
    )
}

/** 间奏三点呼吸动画（前奏或行间留白 > 3.5s 自动显现）。 */
@Composable
internal fun InterludeBreathDots(
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val inf = rememberInfiniteTransition(label = "interlude")
    val p by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1_800, easing = LinearEasing), RepeatMode.Restart),
        label = "interludePhase",
    )
    val energy by animateFloatAsState(if (playing) 1f else 0.25f, tween(300), label = "interludeE")
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until 3) {
            val wave = (0.35f + 0.65f * abs(sin(p + i * 0.9f))) * energy
            Box(
                modifier = Modifier
                    .size((8 + 4 * wave).dp)
                    .clip(CircleShape)
                    .background(OlbyinePalette.Pink.copy(alpha = (0.35f + 0.65f * wave).coerceIn(0.2f, 1f)))
            )
        }
    }
}

/**
 * 5 种 Avee / Vizzy 风格音乐可视化 Canvas（100% 净室原创，60fps 轻量化绘制）：
 * 环形 / 条形 / 镜像 / 波形 / 点阵。
 */
@Composable
internal fun OlbyineMusicVisualizer(
    style: VisualizerStyle,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    if (style == VisualizerStyle.OFF) return
    val inf = rememberInfiniteTransition(label = "viz")
    val phase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(2_200, easing = LinearEasing), RepeatMode.Restart),
        label = "vizPhase",
    )
    val energy by animateFloatAsState(if (playing) 1f else 0.08f, tween(360), label = "vizEnergy")

    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        when (style) {
            VisualizerStyle.RING -> {
                val baseR = minOf(w, h) * 0.36f
                val bars = 48
                for (i in 0 until bars) {
                    val ang = (i.toFloat() / bars) * (2.0 * PI).toFloat()
                    val amp = (0.18f + 0.82f * abs(sin(phase * 2f + i * 0.42f)) * abs(cos(phase - i * 0.19f))) * energy
                    val len = baseR * (0.12f + 0.34f * amp)
                    val sx = cx + cos(ang) * baseR
                    val sy = cy + sin(ang) * baseR
                    val ex = cx + cos(ang) * (baseR + len)
                    val ey = cy + sin(ang) * (baseR + len)
                    drawLine(
                        color = if (i % 2 == 0) OlbyinePalette.Pink.copy(alpha = 0.72f) else OlbyinePalette.Purple.copy(alpha = 0.68f),
                        start = Offset(sx, sy),
                        end = Offset(ex, ey),
                        strokeWidth = 3.dp.toPx(),
                    )
                }
            }
            VisualizerStyle.BARS -> {
                val count = 32
                val gap = w / (count + 1f)
                val bw = (gap * 0.56f).coerceIn(3f, 12f)
                for (i in 0 until count) {
                    val v = (0.10f + 0.85f * abs(sin(phase * 1.8f + i * 0.45f)) * energy).coerceIn(0.08f, 1f)
                    val bh = h * v
                    drawRoundRect(
                        brush = Brush.verticalGradient(listOf(OlbyinePalette.Pink, OlbyinePalette.Purple)),
                        topLeft = Offset(gap * (i + 0.7f), h - bh),
                        size = Size(bw, bh),
                        cornerRadius = CornerRadius(bw / 2f, bw / 2f),
                    )
                }
            }
            VisualizerStyle.MIRROR -> {
                val count = 36
                val gap = w / (count + 1f)
                val bw = (gap * 0.52f).coerceIn(3f, 10f)
                for (i in 0 until count) {
                    val v = (0.10f + 0.85f * abs(sin(phase * 2.1f + i * 0.38f)) * energy).coerceIn(0.06f, 1f)
                    val half = (h * 0.44f) * v
                    drawRoundRect(
                        color = if (i % 2 == 0) OlbyinePalette.Pink.copy(alpha = 0.78f) else OlbyinePalette.Purple.copy(alpha = 0.72f),
                        topLeft = Offset(gap * (i + 0.7f), cy - half),
                        size = Size(bw, half * 2f),
                        cornerRadius = CornerRadius(bw / 2f, bw / 2f),
                    )
                }
            }
            VisualizerStyle.WAVE -> {
                val path = Path()
                val steps = 64
                for (i in 0..steps) {
                    val t = i.toFloat() / steps
                    val x = t * w
                    val env = sin(t * PI).toFloat()
                    val y = cy + (sin(t * 14f + phase * 2f) * 0.6f + cos(t * 23f - phase * 3f) * 0.4f) * (h * 0.36f) * env * energy
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(listOf(OlbyinePalette.Purple, OlbyinePalette.Pink, OlbyinePalette.Mint)),
                    style = Stroke(width = 3.dp.toPx()),
                )
            }
            VisualizerStyle.DOTS -> {
                val cols = 28
                val rows = 6
                val cw = w / cols
                val rh = h / rows
                for (c in 0 until cols) {
                    val level = ((0.18f + 0.82f * abs(sin(phase * 2f + c * 0.48f)) * energy) * rows).toInt().coerceIn(1, rows)
                    for (r in 0 until level) {
                        val y = h - (r + 0.5f) * rh
                        drawCircle(
                            color = if (r >= rows - 2) OlbyinePalette.Pink else OlbyinePalette.Purple.copy(alpha = 0.75f),
                            radius = minOf(cw, rh) * 0.24f,
                            center = Offset((c + 0.5f) * cw, y),
                        )
                    }
                }
            }
            VisualizerStyle.OFF -> Unit
        }
    }
}

/**
 * 18 种 MV 歌词动画主渲染舞台（100% 净室原创，横竖屏自适应）：
 * - 艺术画布类（花火/隐喻/雾笺/镜台/町景/绘光/商籁/凝彩/时计/莫奈/心象/回环/云阶/群唱/流光）采用原生 Canvas + 动态排版沉浸呈现；
 * - 滚动精排类（倾诉/浮名/静止 及 摘录选择态）提供可点击跳转 + 长按摘录的滚屏双语歌词。
 */
@Composable
internal fun OlbyineMv18Stage(
    track: MusicTrack,
    lines: List<LyricLine>,
    positionMs: Long,
    durationMs: Long,
    playing: Boolean,
    style: MvLyricStyle,
    showTranslation: Boolean,
    wordByWord: Boolean,
    smartMotion: Boolean,
    largeFont: Boolean,
    isLandscape: Boolean,
    excerptMode: Boolean,
    selectedExcerptIndices: Set<Int>,
    modifier: Modifier = Modifier,
    onToggleExcerptIndex: (Int) -> Unit,
    onLongPressExcerpt: (Int) -> Unit,
    onSeekTo: (Long) -> Unit,
) {
    if (lines.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                InterludeBreathDots(playing = playing)
                Spacer(Modifier.height(14.dp))
                Text("纯音乐或暂无同步歌词", color = OlbyinePalette.TextSecondary, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text("当前样式：${style.label} · ${style.desc}", color = OlbyinePalette.TextMuted, fontSize = 12.5.sp)
            }
        }
        return
    }

    val activeIdx = MusicLyric.activeIndex(lines, positionMs)
    val lineProg = currentLineProgress(lines, activeIdx, positionMs, durationMs)
    val isInterlude = activeIdx < 0 || (
        activeIdx in lines.indices &&
            (lines.getOrNull(activeIdx + 1)?.timeMs ?: durationMs) - lines[activeIdx].timeMs > 8_000L &&
            lineProg > 0.72f
        )

    // 摘录模式或滚动精排样式（倾诉 / 浮名 / 静止）使用可交互滚屏引擎
    if (excerptMode || style == MvLyricStyle.TILT || style == MvLyricStyle.FUME || style == MvLyricStyle.STILL) {
        OlbyineScrollingLyricView(
            lines = lines,
            activeIdx = activeIdx,
            lineProgress = lineProg,
            playing = playing,
            style = style,
            showTranslation = showTranslation,
            wordByWord = wordByWord,
            largeFont = largeFont,
            excerptMode = excerptMode,
            selectedIndices = selectedExcerptIndices,
            modifier = modifier,
            onToggleExcerptIndex = onToggleExcerptIndex,
            onLongPressExcerpt = onLongPressExcerpt,
            onSeekTo = onSeekTo,
        )
        return
    }

    // 其余 15 种艺术 MV 舞台（Canvas 特效层 + 定制歌词动效层，智能动感随节拍微推镜头）
    val inf = rememberInfiniteTransition(label = "mv18")
    val animPhase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(8_000, easing = LinearEasing), RepeatMode.Restart),
        label = "mv18Phase",
    )
    val beatScale = if (smartMotion && playing) 1f + 0.018f * abs(sin(animPhase * 4f)) else 1f
    val curLine = lines.getOrNull(activeIdx.coerceAtLeast(0)) ?: lines.first()
    val prevLine = lines.getOrNull(activeIdx - 1)
    val nextLine = lines.getOrNull(activeIdx + 1)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .graphicsLayer {
                scaleX = beatScale
                scaleY = beatScale
            },
    ) {
        // 1) 专属风格 Canvas 视觉舞台层
        Mv18CanvasBackdrop(
            style = style,
            phase = animPhase,
            activeIdx = activeIdx,
            lineProgress = lineProg,
            playing = playing,
            modifier = Modifier.fillMaxSize(),
        )

        // 2) 专属风格歌词布局与交互层（点击跳下一句，长按进摘录）
        when (style) {
            MvLyricStyle.CLASSIC -> {
                // 流光：单行大字居中，逐字旋转扫光，整行随呼吸轻浮
                val floatY = if (playing) sin(animPhase * 2f) * 8f else 0f
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = if (isLandscape) 48.dp else 20.dp)
                        .graphicsLayer { translationY = floatY },
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (prevLine != null) {
                        Text(
                            formatCjkLatinSpacing(prevLine.text),
                            color = Color(0x55FFFFFF),
                            fontSize = if (largeFont) 17.sp else 14.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(18.dp))
                    }
                    AnimatedContent(
                        targetState = curLine,
                        transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(180)) },
                        label = "classicLine",
                    ) { line ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            SweepLyricText(
                                text = line.text,
                                progress = lineProg,
                                wordByWord = wordByWord,
                                fontSize = if (largeFont) 32.sp else 25.sp,
                                textAlign = TextAlign.Center,
                            )
                            if (showTranslation && !line.translation.isNullOrBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    line.translation!!,
                                    color = OlbyinePalette.Pink,
                                    fontSize = if (largeFont) 17.sp else 14.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                    if (isInterlude) {
                        Spacer(Modifier.height(16.dp))
                        InterludeBreathDots(playing = playing)
                    } else if (nextLine != null) {
                        Spacer(Modifier.height(18.dp))
                        Text(
                            formatCjkLatinSpacing(nextLine.text),
                            color = Color(0x55FFFFFF),
                            fontSize = if (largeFont) 17.sp else 14.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            MvLyricStyle.CADENZA -> {
                // 心象：整句拆成单字按黄金角度散落浮现并缓缓聚拢
                val chars = remember(curLine.text) { curLine.text.trim().toList().take(24) }
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    val gather = (1f - (lineProg * 1.4f).coerceIn(0f, 1f))
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            chars.forEachIndexed { idx, ch ->
                                val angle = idx * 2.39996f + animPhase * 0.5f
                                val spread = gather * (if (isLandscape) 54f else 32f)
                                val lit = idx <= (chars.size * lineProg).toInt()
                                Text(
                                    text = ch.toString(),
                                    color = if (lit) Color.White else OlbyinePalette.Pink.copy(alpha = 0.65f),
                                    fontSize = if (largeFont) 30.sp else 23.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.graphicsLayer {
                                        translationX = cos(angle) * spread
                                        translationY = sin(angle) * spread
                                        rotationZ = (idx % 5 - 2) * 4f * gather
                                    },
                                )
                            }
                        }
                        if (showTranslation && !curLine.translation.isNullOrBlank()) {
                            Spacer(Modifier.height(16.dp))
                            Text(curLine.translation!!, color = OlbyinePalette.Pink, fontSize = 15.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }

            MvLyricStyle.PARTITA -> {
                // 云阶：歌词沿斜向引导线逐块错落拾级而下
                val window = (-2..2).mapNotNull { delta ->
                    lines.getOrNull(activeIdx + delta)?.let { delta to it }
                }
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.SpaceEvenly,
                ) {
                    window.forEach { (delta, line) ->
                        val cur = delta == 0
                        val indent = ((delta + 2) * (if (isLandscape) 42 else 18)).dp
                        FocusableTile(
                            modifier = Modifier.padding(start = indent),
                            corner = 14.dp,
                            focusedScale = 1.02f,
                            baseColor = if (cur) Color(0x32F2839E) else Color(0x18FFFFFF),
                            focusedColor = Color(0x38FFFFFF),
                            focusedBorderColor = OlbyinePalette.FocusBg,
                            onClick = { onSeekTo(line.timeMs) },
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                                SweepLyricText(
                                    text = line.text,
                                    progress = if (cur) lineProg else 0f,
                                    wordByWord = cur && wordByWord,
                                    fontSize = if (cur) (if (largeFont) 24.sp else 20.sp) else 15.sp,
                                    highlightColor = if (cur) Color.White else Color(0x99FFFFFF),
                                    textAlign = TextAlign.Start,
                                )
                                if (cur && showTranslation && !line.translation.isNullOrBlank()) {
                                    Text(line.translation!!, color = OlbyinePalette.Pink, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }

            MvLyricStyle.PENDOLO -> {
                // 回环：歌词沿倾斜椭圆轨道循环推进，近大远小纵深
                val window = (-2..2).mapNotNull { delta ->
                    lines.getOrNull(activeIdx + delta)?.let { delta to it }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    window.forEach { (delta, line) ->
                        val cur = delta == 0
                        val theta = delta * 0.55f + (lineProg - 0.5f) * 0.25f
                        val ox = sin(theta) * (if (isLandscape) 120f else 56f)
                        val oy = delta * (if (isLandscape) 66f else 54f)
                        val sc = (1.06f - abs(delta) * 0.16f).coerceAtLeast(0.68f)
                        Column(
                            modifier = Modifier
                                .graphicsLayer {
                                    translationX = ox
                                    translationY = oy
                                    scaleX = sc
                                    scaleY = sc
                                    alpha = (1f - abs(delta) * 0.26f).coerceAtLeast(0.25f)
                                    rotationZ = delta * -2.2f
                                }
                                .padding(horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            SweepLyricText(
                                text = line.text,
                                progress = if (cur) lineProg else 0f,
                                wordByWord = cur && wordByWord,
                                fontSize = if (cur) 26.sp else 17.sp,
                                highlightColor = if (cur) Color.White else Color(0xB3FFFFFF),
                            )
                            if (cur && showTranslation && !line.translation.isNullOrBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(line.translation!!, color = OlbyinePalette.Pink, fontSize = 13.5.sp)
                            }
                        }
                    }
                }
            }

            MvLyricStyle.CLADDAGH -> {
                // 群唱：聊天气泡左右轮流发言，间奏飘出音符气泡
                val recent = ((activeIdx - 3).coerceAtLeast(0)..(activeIdx + 1).coerceAtMost(lines.lastIndex))
                    .map { it to lines[it] }
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                ) {
                    recent.forEach { (idx, line) ->
                        val cur = idx == activeIdx
                        val rightSide = idx % 2 == 1
                        val sender = if (rightSide) (track.artist?.take(6) ?: "主唱") else "听友"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (rightSide) Arrangement.End else Arrangement.Start,
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            if (!rightSide) {
                                Box(
                                    Modifier.size(30.dp).clip(CircleShape).background(OlbyinePalette.PurpleSoft),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(sender.take(1), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (cur) OlbyinePalette.PinkSoft else Color(0x28FFFFFF))
                                    .border(
                                        1.dp,
                                        if (cur) OlbyinePalette.Pink.copy(alpha = 0.7f) else Color(0x22FFFFFF),
                                        RoundedCornerShape(16.dp),
                                    )
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                            ) {
                                Text(sender, color = OlbyinePalette.TextSecondary, fontSize = 10.sp)
                                Spacer(Modifier.height(2.dp))
                                SweepLyricText(
                                    text = line.text,
                                    progress = if (cur) lineProg else 0f,
                                    wordByWord = cur && wordByWord,
                                    fontSize = if (cur) 18.sp else 14.sp,
                                    highlightColor = if (cur) Color.White else Color(0xAAFFFFFF),
                                    textAlign = TextAlign.Start,
                                )
                                if (showTranslation && !line.translation.isNullOrBlank()) {
                                    Text(line.translation!!, color = OlbyinePalette.Pink, fontSize = 12.sp)
                                }
                            }
                            if (rightSide) {
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    Modifier.size(30.dp).clip(CircleShape).background(OlbyinePalette.PinkSoft),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("♪", color = OlbyinePalette.Pink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    if (isInterlude) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            InterludeBreathDots(playing = playing)
                        }
                    }
                }
            }

            MvLyricStyle.MONET -> {
                // 莫奈：海报式双栏版面——左侧诗意歌词轨、右侧肖像封面、底部频谱
                Column(Modifier.fillMaxSize().padding(18.dp)) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(0.58f),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("MONET POSTER · ${track.title}", color = OlbyinePalette.Pink, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            if (prevLine != null) {
                                Text(prevLine.text, color = Color(0x66FFFFFF), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            SweepLyricText(
                                text = curLine.text,
                                progress = lineProg,
                                wordByWord = wordByWord,
                                fontSize = if (isLandscape) 26.sp else 20.sp,
                                textAlign = TextAlign.Start,
                            )
                            if (showTranslation && !curLine.translation.isNullOrBlank()) {
                                Text(curLine.translation!!, color = OlbyinePalette.Pink, fontSize = 14.sp)
                            }
                            if (nextLine != null) {
                                Text(nextLine.text, color = Color(0x66FFFFFF), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Box(
                            modifier = Modifier.weight(0.42f),
                            contentAlignment = Alignment.Center,
                        ) {
                            OlbyineGlassCard(corner = 20.dp, fillAlpha = 0.32f) {
                                MusicCover(
                                    url = track.cover,
                                    modifier = Modifier.padding(10.dp).size(if (isLandscape) 186.dp else 116.dp),
                                    corner = 14.dp,
                                    fallbackText = track.title.ifBlank { "♪" },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OlbyineMusicVisualizer(
                        style = VisualizerStyle.BARS,
                        playing = playing,
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                    )
                }
            }

            MvLyricStyle.CAPPELLA -> {
                // 时计：封面嵌进精密钟表盘，歌词沿下方弧线随擒纵推进
                Column(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier.size(if (isLandscape) 188.dp else 156.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            val r = size.minDimension / 2f
                            val c = Offset(size.width / 2f, size.height / 2f)
                            drawCircle(Color(0x55FFFFFF), r, c, style = Stroke(2.dp.toPx()))
                            for (tick in 0 until 60) {
                                val ang = (tick / 60f) * 2f * PI.toFloat() - PI.toFloat() / 2f
                                val major = tick % 5 == 0
                                val inner = r * (if (major) 0.84f else 0.91f)
                                drawLine(
                                    color = if (major) OlbyinePalette.Pink else Color(0x55FFFFFF),
                                    start = Offset(c.x + cos(ang) * inner, c.y + sin(ang) * inner),
                                    end = Offset(c.x + cos(ang) * r, c.y + sin(ang) * r),
                                    strokeWidth = if (major) 2.dp.toPx() else 1.dp.toPx(),
                                )
                            }
                            val handAng = (positionMs / 1000f % 60f) / 60f * 2f * PI.toFloat() - PI.toFloat() / 2f
                            drawLine(
                                color = OlbyinePalette.Pink,
                                start = c,
                                end = Offset(c.x + cos(handAng) * r * 0.88f, c.y + sin(handAng) * r * 0.88f),
                                strokeWidth = 2.5.dp.toPx(),
                            )
                        }
                        MusicCover(
                            url = track.cover,
                            modifier = Modifier.size(if (isLandscape) 116.dp else 94.dp),
                            corner = 60.dp,
                            fallbackText = track.title.ifBlank { "♪" },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    SweepLyricText(
                        text = curLine.text,
                        progress = lineProg,
                        wordByWord = wordByWord,
                        fontSize = if (largeFont) 25.sp else 20.sp,
                        textAlign = TextAlign.Center,
                    )
                    if (showTranslation && !curLine.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(5.dp))
                        Text(curLine.translation!!, color = OlbyinePalette.Pink, fontSize = 14.sp, textAlign = TextAlign.Center)
                    }
                }
            }

            MvLyricStyle.TEMPERA -> {
                // 商籁：杂志诗稿边框 + 页码 + 镂空巨字水印 + 优雅诗行
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(12.dp))
                        .padding(20.dp),
                ) {
                    Text(
                        text = "%02d".format((activeIdx + 1).coerceAtLeast(1)),
                        color = Color(0x20FFFFFF),
                        fontSize = if (isLandscape) 128.sp else 86.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Serif,
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                    Text(
                        text = "SONNET · ${track.title.take(16)}",
                        color = OlbyinePalette.Pink,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Serif,
                        modifier = Modifier.align(Alignment.TopStart),
                    )
                    Column(
                        modifier = Modifier.align(Alignment.CenterStart).fillMaxWidth(0.86f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SweepLyricText(
                            text = curLine.text,
                            progress = lineProg,
                            wordByWord = wordByWord,
                            fontSize = if (largeFont) 28.sp else 22.sp,
                            fontFamily = FontFamily.Serif,
                            textAlign = TextAlign.Start,
                        )
                        if (showTranslation && !curLine.translation.isNullOrBlank()) {
                            Text(
                                text = curLine.translation!!,
                                color = OlbyinePalette.Pink,
                                fontSize = 15.sp,
                                fontFamily = FontFamily.Serif,
                            )
                        }
                        if (nextLine != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "— ${nextLine.text}",
                                color = Color(0x70FFFFFF),
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Serif,
                            )
                        }
                    }
                    Text(
                        text = track.artist.orEmpty(),
                        color = OlbyinePalette.TextMuted,
                        fontSize = 11.sp,
                        modifier = Modifier.align(Alignment.BottomEnd),
                    )
                }
            }

            else -> {
                // 花火 / 隐喻 / 雾笺 / 镜台 / 町景 / 绘光 / 凝彩：专属艺术 Canvas + 高反差 MV 电影字幕排版
                val subtitleFont = when (style) {
                    MvLyricStyle.DIORAMA, MvLyricStyle.MACHI -> FontFamily.Monospace
                    MvLyricStyle.LUMIERE, MvLyricStyle.NEBBIA -> FontFamily.Serif
                    else -> FontFamily.Default
                }
                val accent = when (style) {
                    MvLyricStyle.HANABI -> Color(0xFFFFD166)
                    MvLyricStyle.MACHI -> Color(0xFF38BDF8)
                    MvLyricStyle.DIORAMA -> Color(0xFF4ADE80)
                    MvLyricStyle.LUMIERE -> Color(0xFFFDE68A)
                    MvLyricStyle.SONNET -> Color(0xFFFB7185)
                    else -> OlbyinePalette.Pink
                }
                Box(
                    modifier = Modifier.fillMaxSize().padding(horizontal = if (isLandscape) 44.dp else 20.dp, vertical = 22.dp),
                ) {
                    Text(
                        text = "MV · ${style.label}",
                        color = accent.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x55000000))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (prevLine != null) {
                            Text(
                                formatCjkLatinSpacing(prevLine.text),
                                color = Color(0x66FFFFFF),
                                fontSize = 15.sp,
                                fontFamily = subtitleFont,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(14.dp))
                        }
                        SweepLyricText(
                            text = curLine.text,
                            progress = lineProg,
                            wordByWord = wordByWord,
                            fontSize = if (largeFont) 30.sp else 23.sp,
                            fontFamily = subtitleFont,
                            accentColor = accent,
                            textAlign = TextAlign.Center,
                        )
                        if (showTranslation && !curLine.translation.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = curLine.translation!!,
                                color = accent,
                                fontSize = if (largeFont) 16.sp else 13.5.sp,
                                fontFamily = subtitleFont,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (isInterlude) {
                            Spacer(Modifier.height(14.dp))
                            InterludeBreathDots(playing = playing)
                        }
                    }
                    if (nextLine != null) {
                        Text(
                            text = "下一句 · ${nextLine.text}",
                            color = Color(0x70FFFFFF),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }
    }
}

/** 18 种 MV 风格的专属原生 Canvas 舞台背景绘制器。 */
@Composable
private fun Mv18CanvasBackdrop(
    style: MvLyricStyle,
    phase: Float,
    activeIdx: Int,
    lineProgress: Float,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        when (style) {
            MvLyricStyle.HANABI -> {
                // 花火：每次切句绽放彩色烟花粒子束与扩散光环
                val burstR = minOf(w, h) * (0.14f + 0.36f * lineProgress)
                val sparks = 24
                val bx = w * (0.25f + ((activeIdx * 37) % 50) / 100f)
                val by = h * (0.28f + ((activeIdx * 23) % 30) / 100f)
                val alpha = (1f - lineProgress * 0.85f).coerceIn(0.08f, 0.9f)
                val palette = listOf(Color(0xFFFF6B9D), Color(0xFFFFD166), Color(0xFF7DD3FC), Color(0xFFC084FC))
                for (i in 0 until sparks) {
                    val ang = (i.toFloat() / sparks) * 2f * PI.toFloat() + phase * 0.2f
                    val col = palette[(i + activeIdx) % palette.size].copy(alpha = alpha)
                    drawLine(
                        color = col,
                        start = Offset(bx + cos(ang) * burstR * 0.55f, by + sin(ang) * burstR * 0.55f),
                        end = Offset(bx + cos(ang) * burstR, by + sin(ang) * burstR),
                        strokeWidth = 3.dp.toPx(),
                    )
                    drawCircle(col, 3.5.dp.toPx(), Offset(bx + cos(ang) * burstR, by + sin(ang) * burstR))
                }
                drawCircle(
                    color = Color(0xFFFFD166).copy(alpha = alpha * 0.35f),
                    radius = burstR * 1.05f,
                    center = Offset(bx, by),
                    style = Stroke(1.5.dp.toPx()),
                )
            }

            MvLyricStyle.METAPHOR -> {
                // 隐喻：半调网点印刷 + 流动融球
                val step = 22.dp.toPx()
                val m1 = Offset(w * (0.35f + 0.18f * cos(phase)), h * (0.45f + 0.15f * sin(phase)))
                val m2 = Offset(w * (0.68f + 0.16f * sin(phase)), h * (0.52f + 0.18f * cos(phase)))
                var y = step / 2f
                while (y < h) {
                    var x = step / 2f
                    while (x < w) {
                        val d1 = hypotCompat(x - m1.x, y - m1.y)
                        val d2 = hypotCompat(x - m2.x, y - m2.y)
                        val field = (140f / (d1 + 24f)) + (140f / (d2 + 24f))
                        if (field > 0.55f) {
                            drawCircle(
                                color = OlbyinePalette.Pink.copy(alpha = (field * 0.18f).coerceAtMost(0.45f)),
                                radius = (field * 3.2f).coerceIn(1.5f, 7.5f),
                                center = Offset(x, y),
                            )
                        }
                        x += step
                    }
                    y += step
                }
            }

            MvLyricStyle.NEBBIA -> {
                // 雾笺：雨夜车窗雾气 + 滑落水珠 + 窗外霓虹散景
                drawRect(Color(0x36A5B4FC))
                for (i in 0 until 7) {
                    val bx = w * ((i * 19 + 11) % 88 + 6) / 100f
                    val by = h * ((i * 29 + 15) % 68 + 12) / 100f
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(if (i % 2 == 0) Color(0x44FDE68A) else Color(0x44F2839E), Color.Transparent),
                            center = Offset(bx, by),
                            radius = 72.dp.toPx(),
                        ),
                        radius = 72.dp.toPx(),
                        center = Offset(bx, by),
                    )
                }
                for (d in 0 until 22) {
                    val dx = w * ((d * 31 + 7) % 96 + 2) / 100f
                    val dy = ((d * 83f + phase * 120f) % h)
                    drawLine(
                        color = Color(0x55E0F2FE),
                        start = Offset(dx, dy - 18f),
                        end = Offset(dx, dy),
                        strokeWidth = 2.dp.toPx(),
                    )
                    drawCircle(Color(0x88E0F2FE), 2.5.dp.toPx(), Offset(dx, dy))
                }
            }

            MvLyricStyle.DIORAMA -> {
                // 镜台：3D 透视网格空间
                val horizon = h * 0.44f
                for (i in -8..8) {
                    drawLine(
                        color = Color(0x284ADE80),
                        start = Offset(cx + i * 28f, horizon),
                        end = Offset(cx + i * 165f, h),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
                for (row in 1..8) {
                    val t = ((row / 8f) + (phase / (2f * PI.toFloat())) * 0.25f) % 1f
                    val y = horizon + (h - horizon) * (t * t)
                    drawLine(
                        color = Color(0x304ADE80),
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }

            MvLyricStyle.MACHI -> {
                // 町景：微缩赛博霓虹街景剪影 + 闪烁灯牌 + 地面霓虹倒影
                val baseH = h * 0.78f
                drawRect(Color(0x55080A14), topLeft = Offset(0f, baseH), size = Size(w, h - baseH))
                val buildings = 12
                val bw = w / buildings
                for (i in 0 until buildings) {
                    val bh = h * (0.20f + ((i * 17 + 7) % 28) / 100f)
                    val bx = i * bw
                    drawRect(Color(0x88111422), Offset(bx + 2f, baseH - bh), Size(bw - 4f, bh))
                    val neon = if (i % 3 == 0) Color(0x9938BDF8) else if (i % 3 == 1) Color(0x99F2839E) else Color(0x99FDE047)
                    val flicker = if ((i + (phase * 3).toInt()) % 5 == 0) 0.4f else 1f
                    drawRect(
                        color = neon.copy(alpha = 0.65f * flicker),
                        topLeft = Offset(bx + bw * 0.22f, baseH - bh + 12.dp.toPx()),
                        size = Size(bw * 0.56f, 6.dp.toPx()),
                    )
                    // 地面雨夜倒影
                    drawRect(
                        color = neon.copy(alpha = 0.16f * flicker),
                        topLeft = Offset(bx + bw * 0.26f, baseH + 8.dp.toPx()),
                        size = Size(bw * 0.48f, (h - baseH) * 0.55f),
                    )
                }
            }

            MvLyricStyle.LUMIERE -> {
                // 绘光：斜向体积光束 + 飘动浮尘粒子
                for (b in 0 until 3) {
                    val shift = sin(phase + b * 1.4f) * 60f
                    val path = Path().apply {
                        moveTo(w * (0.15f + b * 0.28f) + shift, 0f)
                        lineTo(w * (0.30f + b * 0.28f) + shift, 0f)
                        lineTo(w * (0.55f + b * 0.24f) + shift, h)
                        lineTo(w * (0.28f + b * 0.24f) + shift, h)
                        close()
                    }
                    drawPath(
                        path = path,
                        brush = Brush.verticalGradient(listOf(Color(0x2EFDE68A), Color.Transparent)),
                    )
                }
                for (p in 0 until 26) {
                    val px = ((p * 73f + phase * 36f) % w)
                    val py = ((p * 47f + sin(phase + p) * 28f + h) % h)
                    drawCircle(Color(0x77FEF3C7), (1.5f + (p % 3)).dp.toPx(), Offset(px, py))
                }
            }

            MvLyricStyle.SONNET -> {
                // 凝彩：大块几何撞色块缓缓重组
                val dx = cos(phase) * 36f
                val dy = sin(phase) * 24f
                drawRoundRect(
                    color = Color(0x38FB7185),
                    topLeft = Offset(w * 0.08f + dx, h * 0.14f + dy),
                    size = Size(w * 0.42f, h * 0.52f),
                    cornerRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx()),
                )
                drawRoundRect(
                    color = Color(0x3438BDF8),
                    topLeft = Offset(w * 0.50f - dx, h * 0.34f - dy),
                    size = Size(w * 0.40f, h * 0.48f),
                    cornerRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx()),
                )
            }

            MvLyricStyle.PENDOLO -> {
                // 回环轨道参考线
                drawOval(
                    color = Color(0x22FFFFFF),
                    topLeft = Offset(w * 0.12f, h * 0.14f),
                    size = Size(w * 0.76f, h * 0.72f),
                    style = Stroke(1.5.dp.toPx()),
                )
            }

            MvLyricStyle.PARTITA -> {
                // 云阶斜向引导线
                drawLine(
                    color = Color(0x2AF2839E),
                    start = Offset(w * 0.08f, h * 0.12f),
                    end = Offset(w * 0.88f, h * 0.88f),
                    strokeWidth = 2.dp.toPx(),
                )
            }

            else -> {
                if (playing) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(OlbyinePalette.Pink.copy(alpha = 0.14f), Color.Transparent),
                            center = Offset(cx, cy),
                            radius = minOf(w, h) * 0.55f,
                        ),
                        radius = minOf(w, h) * 0.55f,
                        center = Offset(cx, cy),
                    )
                }
            }
        }
    }
}

private fun hypotCompat(x: Float, y: Float): Float =
    kotlin.math.sqrt(x * x + y * y)

/** 滚屏双语歌词视图（支持倾诉倾斜动画、浮名层叠、静止清晰排布，以及长按摘录多选）。 */
@Composable
internal fun OlbyineScrollingLyricView(
    lines: List<LyricLine>,
    activeIdx: Int,
    lineProgress: Float,
    playing: Boolean,
    style: MvLyricStyle,
    showTranslation: Boolean,
    wordByWord: Boolean,
    largeFont: Boolean,
    excerptMode: Boolean,
    selectedIndices: Set<Int>,
    modifier: Modifier = Modifier,
    onToggleExcerptIndex: (Int) -> Unit,
    onLongPressExcerpt: (Int) -> Unit,
    onSeekTo: (Long) -> Unit,
) {
    val listState = rememberLazyListState()
    val density = LocalDensity.current.density

    LaunchedEffect(activeIdx, excerptMode) {
        if (!excerptMode && activeIdx >= 0) {
            val target = (activeIdx - 2).coerceAtLeast(0)
            runCatching { listState.animateScrollToItem(target) }
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 36.dp, horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(if (largeFont) 16.dp else 12.dp),
    ) {
        itemsIndexed(lines, key = { idx, l -> "sc_${idx}_${l.timeMs}" }) { idx, line ->
            val isCurrent = idx == activeIdx
            val rel = if (activeIdx < 0) 1 else idx - activeIdx
            val isSelected = idx in selectedIndices
            val isCredit = isCreditLyricLine(line.text)

            val scale by animateFloatAsState(
                targetValue = when {
                    excerptMode -> 1f
                    style == MvLyricStyle.STILL -> 1f
                    isCurrent -> if (style == MvLyricStyle.FUME) 1.09f else 1.05f
                    else -> 0.95f
                },
                animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow),
                label = "scScale",
            )
            val rotZ by animateFloatAsState(
                targetValue = if (!excerptMode && style == MvLyricStyle.TILT) {
                    when {
                        isCurrent -> 0f
                        rel < 0 -> -1.8f
                        else -> 1.8f
                    }
                } else 0f,
                animationSpec = spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessLow),
                label = "scRot",
            )
            val alpha by animateFloatAsState(
                targetValue = when {
                    excerptMode -> if (isCredit) 0.4f else 1f
                    isCurrent -> 1f
                    abs(rel) == 1 -> 0.72f
                    abs(rel) == 2 -> 0.48f
                    else -> 0.30f
                },
                animationSpec = tween(240),
                label = "scAlpha",
            )

            FocusableTile(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        rotationZ = rotZ
                        this.alpha = alpha
                        cameraDistance = 12f * density
                        transformOrigin = TransformOrigin.Center
                    },
                corner = 14.dp,
                focusedScale = 1.015f,
                baseColor = when {
                    excerptMode && isSelected -> OlbyinePalette.PinkSoft
                    isCurrent && !excerptMode -> Color(0x22FFFFFF)
                    else -> Color.Transparent
                },
                focusedColor = Color(0x32FFFFFF),
                borderColor = when {
                    excerptMode && isSelected -> OlbyinePalette.Pink
                    else -> Color.Transparent
                },
                focusedBorderColor = OlbyinePalette.FocusBg,
                onClick = {
                    if (excerptMode) {
                        if (!isCredit) onToggleExcerptIndex(idx)
                    } else {
                        onSeekTo(line.timeMs)
                    }
                },
                onLongClick = {
                    if (!isCredit) onLongPressExcerpt(idx)
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (excerptMode && !isCredit) {
                        Text(
                            text = if (isSelected) "☑" else "☐",
                            color = if (isSelected) OlbyinePalette.Pink else OlbyinePalette.TextSecondary,
                            fontSize = 16.sp,
                            modifier = Modifier.padding(end = 10.dp),
                        )
                    } else if (style == MvLyricStyle.STILL && isCurrent) {
                        Box(
                            modifier = Modifier
                                .width(4.dp)
                                .height(if (showTranslation && !line.translation.isNullOrBlank()) 42.dp else 26.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Brush.verticalGradient(listOf(OlbyinePalette.Pink, OlbyinePalette.Purple)))
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = if (excerptMode) Alignment.Start else Alignment.CenterHorizontally,
                    ) {
                        val mainSp = if (isCurrent && !excerptMode) {
                            if (largeFont) 26.sp else 21.sp
                        } else {
                            if (largeFont) 17.sp else 14.5.sp
                        }
                        if (isCurrent && !excerptMode) {
                            SweepLyricText(
                                text = line.text,
                                progress = lineProgress,
                                wordByWord = wordByWord,
                                fontSize = mainSp,
                                fontStyle = if (style == MvLyricStyle.TILT) FontStyle.Italic else FontStyle.Normal,
                                textAlign = TextAlign.Center,
                            )
                        } else {
                            Text(
                                text = formatCjkLatinSpacing(line.text),
                                color = if (isSelected) Color.White else OlbyinePalette.TextSecondary,
                                fontSize = mainSp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                textAlign = if (excerptMode) TextAlign.Start else TextAlign.Center,
                            )
                        }
                        if (showTranslation && !line.translation.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = line.translation!!,
                                color = if (isCurrent || isSelected) OlbyinePalette.Pink else OlbyinePalette.TextMuted,
                                fontSize = if (isCurrent && !excerptMode) 15.sp else 12.5.sp,
                                textAlign = if (excerptMode) TextAlign.Start else TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}
