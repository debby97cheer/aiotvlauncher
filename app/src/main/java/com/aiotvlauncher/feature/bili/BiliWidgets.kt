package com.aiotvlauncher.feature.bili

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.bili.formatBiliDuration
import com.aiotvlauncher.data.bili.formatCount
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * BiliSail（晴湾）深色视觉规范色板：
 * 深岩蓝底（#141D27 / #1C2530 / #232F3D）搭配 BiliSail 玫瑰粉（#EF8399 / #442730）与推荐橙徽章（#FF7F50）。
 */
object BiliColors {
    val Canvas = Color(0xFF141D27)
    val Surface = Color(0xFF1C2530)
    val Panel = Color(0xFF232F3D)
    val Elevated = Color(0xFF2C3948)
    val Border = Color(0xFF384657)
    val Pink = Color(0xFFEF8399)
    val PinkSoft = Color(0xFF442730)
    val ReasonOrange = Color(0xFFFF7F50)
    val ReasonBg = Color(0x2EFF7F50)
    val CoverShade = Color(0xFF1A222C)
}

/**
 * BiliSail 视频卡片：支持 16:9 / 4:3 封面比例切换、右下时长 + 左下播放/弹幕量、
 * 历史观看进度条、固定两行标题及推荐理由橙色徽章。
 */
@Composable
fun BiliVideoCard(
    video: BiliVideo,
    showStats: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
) {
    val aspect = BiliSettings.coverRatio.ratio
    val bottomGrad = remember {
        Brush.verticalGradient(0.55f to Color.Transparent, 1f to Color(0xC8000000))
    }
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 8.dp,
        focusedScale = 1.03f,
        baseColor = BiliColors.Panel,
        focusedColor = BiliColors.Elevated,
        borderColor = BiliColors.Border,
        focusedBorderColor = BiliColors.Pink,
        onClick = onClick,
        onLongClick = onLongClick,
        focusRequester = focusRequester,
    ) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .background(BiliColors.CoverShade)
            ) {
                if (!video.cover.isNullOrBlank()) {
                    AsyncImage(
                        model = video.cover,
                        contentDescription = video.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(video.title.take(1), color = Palette.TextMuted, fontSize = 24.sp)
                    }
                }
                if (showStats) {
                    Box(Modifier.fillMaxSize().background(bottomGrad))
                    Row(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (video.views > 0) {
                            Text("▶\uFE0E ${formatCount(video.views)}", color = Color.White, fontSize = 10.sp)
                            Spacer(Modifier.width(8.dp))
                        }
                        if (video.danmaku > 0) {
                            Text("弹 ${formatCount(video.danmaku)}", color = Color.White, fontSize = 10.sp)
                        }
                    }
                    if (video.durationSec > 0) {
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(horizontal = 7.dp, vertical = 6.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0xA6000000))
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                        ) {
                            Text(
                                formatBiliDuration(video.durationSec),
                                color = Color.White,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }
                if (video.liveRoomId > 0L) {
                    Text(
                        "直播",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(BiliColors.Pink)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                } else if (video.seasonId > 0L && !video.region.isNullOrBlank()) {
                    Text(
                        video.region,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xCC9D4E08))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (video.watchProgress > 0f) {
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color(0x44FFFFFF))
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(video.watchProgress.coerceIn(0.02f, 1f))
                                .fillMaxHeight()
                                .background(BiliColors.Pink)
                        )
                    }
                }
            }

            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text(
                    video.title,
                    color = Color(0xFFE7E9EB),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    minLines = 2,
                    lineHeight = 18.sp,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!video.rcmdReason.isNullOrBlank()) {
                        Text(
                            text = video.rcmdReason,
                            color = BiliColors.ReasonOrange,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(3.dp))
                                .background(BiliColors.ReasonBg)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                    } else {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(3.dp))
                                .background(BiliColors.PinkSoft)
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text("UP", color = BiliColors.Pink, fontSize = 9.sp)
                        }
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        video.up ?: video.region ?: "哔哩哔哩",
                        color = Color(0xFFA2A7AE),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
fun BiliChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 10.dp,
        focusedScale = 1.03f,
        baseColor = if (selected) BiliColors.PinkSoft else BiliColors.Panel,
        focusedColor = if (selected) BiliColors.PinkSoft else BiliColors.Elevated,
        borderColor = if (selected) BiliColors.Pink else BiliColors.Border,
        focusedBorderColor = Color.White,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) BiliColors.Pink else Color(0xFFA2A7AE),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun BiliToggleChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 10.dp,
        focusedScale = 1.03f,
        baseColor = if (enabled) BiliColors.PinkSoft else BiliColors.Panel,
        focusedColor = BiliColors.Elevated,
        borderColor = if (enabled) BiliColors.Pink.copy(alpha = 0.7f) else BiliColors.Border,
        focusedBorderColor = Color.White,
        onClick = onClick,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (enabled) "✓" else "+",
                color = if (enabled) BiliColors.Pink else Color(0xFF757A81),
                fontSize = 11.sp,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                color = if (enabled) Color(0xFFE7E9EB) else Color(0xFF757A81),
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun BiliStat(text: String) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(BiliColors.Elevated)
            .border(1.dp, BiliColors.Border, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, color = Color(0xFFA2A7AE), fontSize = 12.sp)
    }
}

@Composable
fun BiliHint(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Color(0xFF757A81), fontSize = 13.sp)
    }
}

@Composable
fun BiliSectionTitle(text: String, trailing: String? = null) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(text, color = Color(0xFFE7E9EB), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        if (trailing != null) {
            Spacer(Modifier.width(10.dp))
            Text(trailing, color = Color(0xFF757A81), fontSize = 11.sp)
        }
    }
}

@Composable
fun BiliSettingRow(
    title: String,
    value: String,
    hint: String? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 10.dp,
        focusedScale = 1.01f,
        baseColor = BiliColors.Panel,
        focusedColor = BiliColors.Elevated,
        borderColor = BiliColors.Border,
        focusedBorderColor = BiliColors.Pink,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Color(0xFFE7E9EB), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (hint != null) {
                    Text(hint, color = Color(0xFF757A81), fontSize = 11.sp, lineHeight = 15.sp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(value, color = BiliColors.Pink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Spacer(Modifier.width(8.dp))
            Text("切换 ›", color = Color(0xFF757A81), fontSize = 11.sp)
        }
    }
}

@Composable
fun BiliSettingSection(text: String) {
    Text(
        text,
        color = BiliColors.Pink,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
    )
}

/**
 * 从视频播放页或稿件详情页返回海报墙网格时，保持原滚动位置并把遥控器焦点精准还给原视频卡片。
 * 仅在 [tick] 递增时消费一次，避免翻页加载更多数据时误把焦点拽回旧位置。
 */
@Composable
internal fun RestoreGridItemFocus(
    gridState: LazyGridState,
    keys: List<String>,
    targetKey: String?,
    tick: Int,
    focusRequester: FocusRequester,
) {
    var consumedTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick, targetKey, keys.isNotEmpty()) {
        if (tick <= 0 || tick == consumedTick || targetKey.isNullOrBlank() || keys.isEmpty()) {
            return@LaunchedEffect
        }
        val targetIdx = keys.indexOf(targetKey)
        consumedTick = tick
        if (targetIdx < 0) return@LaunchedEffect
        withFrameNanos { }
        val visible = gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIdx }
        if (!visible) {
            runCatching { gridState.scrollToItem(targetIdx) }
            withFrameNanos { }
        }
        for (attempt in 0 until 3) {
            delay(if (attempt == 0) 50L else 70L)
            if (runCatching { focusRequester.requestFocus(); true }.getOrDefault(false)) break
        }
    }
}

/**
 * 纵向列表版焦点与位置恢复（用于动态页返回）。
 */
@Composable
internal fun RestoreListItemFocus(
    listState: LazyListState,
    keys: List<String>,
    targetKey: String?,
    tick: Int,
    focusRequester: FocusRequester,
) {
    var consumedTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick, targetKey, keys.isNotEmpty()) {
        if (tick <= 0 || tick == consumedTick || targetKey.isNullOrBlank() || keys.isEmpty()) {
            return@LaunchedEffect
        }
        val targetIdx = keys.indexOf(targetKey)
        consumedTick = tick
        if (targetIdx < 0) return@LaunchedEffect
        withFrameNanos { }
        val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == targetIdx }
        if (!visible) {
            runCatching { listState.scrollToItem(targetIdx) }
            withFrameNanos { }
        }
        for (attempt in 0 until 3) {
            delay(if (attempt == 0) 50L else 70L)
            if (runCatching { focusRequester.requestFocus(); true }.getOrDefault(false)) break
        }
    }
}
