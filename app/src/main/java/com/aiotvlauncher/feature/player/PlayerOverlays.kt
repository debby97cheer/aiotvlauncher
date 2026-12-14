package com.aiotvlauncher.feature.player

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed as lazyRowItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.aiotvlauncher.data.drama.DramaAutoNext
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 选集浮层里集数网格的列数。 */
private const val PANEL_EPISODE_COLUMNS = 8

/**
 * 直播左侧频道列表抽屉（遥控器菜单键 / ← 键 / 底部「频道列表」打开）。
 *
 * - 紧凑宽度：按频道字数自适应收窄至 156~216dp，绝不占满屏幕；
 * - 透明无黑幕：不铺全屏暗色遮罩，左侧列表采用轻半透明渐变底 + 文字阴影，
 *   右侧点按空白区即可关闭，完全不影响正在播放的直播节目。
 */
@Composable
internal fun LiveChannelsOverlay(
    channels: List<com.aiotvlauncher.data.providers.LiveChannel>,
    currentIndex: Int,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    val safeIdx = currentIndex.coerceIn(0, (channels.size - 1).coerceAtLeast(0))
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (safeIdx - 4).coerceAtLeast(0),
    )
    LaunchedEffect(safeIdx, channels.size) {
        if (channels.isNotEmpty()) {
            runCatching { listState.scrollToItem((safeIdx - 4).coerceAtLeast(0)) }
        }
    }
    // 按频道字数估算刚好够用的紧凑宽度（全角计 2，半角计 1），控制在 156~216dp 之间
    val drawerWidth = remember(channels) {
        val maxUnits = channels.maxOfOrNull { ch ->
            ch.name.sumOf { c -> if (c.code > 127) 2 else 1 }
        }?.coerceIn(8, 20) ?: 12
        (68 + maxUnits * 7).coerceIn(156, 216).dp
    }
    val drawerBg = remember {
        Brush.horizontalGradient(
            listOf(Color(0x88080A0E), Color(0x52080A0E)),
        )
    }
    val textShadow = remember {
        TextStyle(
            shadow = Shadow(
                color = Color(0xCC000000),
                offset = Offset(0f, 1f),
                blurRadius = 4f,
            ),
        )
    }

    Row(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxHeight()
                .width(drawerWidth)
                .background(drawerBg)
                .pointerInput(Unit) { detectVerticalDragGestures { _, _ -> } }
                .padding(horizontal = 8.dp, vertical = 14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "频道",
                    color = Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = textShadow,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${safeIdx + 1}/${channels.size}",
                    color = Color(0xCCFFFFFF),
                    fontSize = 11.sp,
                    style = textShadow,
                )
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                lazyRowItemsIndexed(channels) { idx, ch ->
                    val active = idx == safeIdx
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 8.dp,
                        focusedScale = 1.02f,
                        baseColor = if (active) Color(0xCCFFFFFF) else Color.Transparent,
                        focusedColor = if (active) Color(0xE6FFFFFF) else Color(0x45FFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (idx == safeIdx) firstFocus else null,
                        onClick = { onPick(idx) },
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 7.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${idx + 1}",
                                color = if (active) Color(0xFF222228) else Color(0xB3FFFFFF),
                                fontSize = 10.sp,
                                style = if (active) TextStyle.Default else textShadow,
                                maxLines = 1,
                                modifier = Modifier.width(24.dp),
                            )
                            Text(
                                ch.name,
                                color = if (active) Color(0xFF111114) else if (ch.isCustom) Palette.FocusGreen else Palette.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                style = if (active) TextStyle.Default else textShadow,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        // 右侧完全透明：不遮挡直播画面，触屏点击空白处立即收起频道列表
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        )
    }
}

/**
 * 播放器浮层：选集（含线路切换）/ 音轨 / 字幕 / 媒体信息。
 *
 * 从 `PlayerScreen` 拆出来：主文件原先一个文件里塞了生命周期、播放状态、控件行、
 * 四种浮层、OSD、进度上报，1157 行。后续要加「弹幕设置」「音乐播放页」时，
 * 再把浮层混在主文件里就没法维护了。
 *
 * 拆分原则：浮层只接收「要显示的数据 + 回调」，不碰 player 实例。
 * 所有状态变更都通过回调交回 PlayerScreen——这样浮层可单独预览、单独测试。
 */

/** 选集 / 换源浮层：电影展示多列全源网格（支持一键无损切源），剧集展示可横向滚动源条 + 集数网格。 */
@OptIn(UnstableApi::class)
@Composable
internal fun EpisodeOverlay(
    title: String,
    lines: List<CmsApi.Line>,
    lineIndex: Int,
    episodeIndex: Int,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onLine: (Int) -> Unit,
    onEpisode: (Int) -> Unit,
    /**
     * 连播模式下的集名列表（队列给的）。
     *
     * 为什么需要外部传：连播时 `lines[lineIndex].episodes` 只有**当前这一集**，
     * 靠它渲染网格只会显示一个格子，用户没法跳集。
     * 传 null 则退回普通模式（线路内的集）。
     */
    episodeTitles: List<String>? = null,
) {
    val isMovieSourceMode = episodeTitles == null && lines.size > 1 && lines.all { it.episodes.size <= 1 }
    val titles: List<String> = episodeTitles
        ?: lines.getOrNull(lineIndex)?.episodes.orEmpty().map { it.name }
    val lineRowState = rememberLazyListState(
        initialFirstVisibleItemIndex = (lineIndex - 1).coerceAtLeast(0),
    )
    val movieGridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = (lineIndex - 3).coerceAtLeast(0),
    )
    val episodeGridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = (episodeIndex - PANEL_EPISODE_COLUMNS).coerceAtLeast(0),
    )
    LaunchedEffect(lineIndex, lines.size) {
        if (lineIndex in lines.indices) {
            runCatching { lineRowState.scrollToItem((lineIndex - 1).coerceAtLeast(0)) }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0xCC000000)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(28.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xF2161619))
                .padding(22.dp)
                .height(if (isMovieSourceMode) 300.dp else 340.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (isMovieSourceMode) "$title · 换源" else title,
                    color = Palette.TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    if (lines.size > 1) "共 ${lines.size} 条源 · 切源保留进度 · 返回键收起" else "返回键收起",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }

            if (isMovieSourceMode) {
                Spacer(Modifier.height(14.dp))
                LazyVerticalGrid(
                    state = movieGridState,
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(lines) { idx, line ->
                        val active = idx == lineIndex
                        val epTag = line.episodes.firstOrNull()?.name.orEmpty()
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 10.dp,
                            focusedScale = 1.03f,
                            baseColor = if (active) Color(0xFFFFFFFF) else Color(0xFF25252A),
                            focusedColor = if (active) Color(0xFFFFFFFF) else Color(0xFF34343D),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            focusRequester = if (idx == lineIndex.coerceIn(0, lines.lastIndex)) firstFocus else null,
                            onClick = { onLine(idx) },
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Text(
                                    "${idx + 1}. ${line.name}",
                                    color = if (active) Color(0xFF111114) else Palette.TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    buildList {
                                        if (active) add("当前播放")
                                        if (epTag.isNotBlank()) add(epTag)
                                    }.joinToString(" · ").ifBlank { "点击切换" },
                                    color = if (active) Color(0xFF33333A) else Palette.TextMuted,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            } else {
                if (lines.size > 1) {
                    Spacer(Modifier.height(12.dp))
                    LazyRow(
                        state = lineRowState,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        lazyRowItemsIndexed(lines) { idx, line ->
                            val active = idx == lineIndex
                            FocusableTile(
                                corner = 8.dp,
                                focusedScale = 1.04f,
                                baseColor = if (active) Color(0xFFFFFFFF) else Color(0x1FFFFFFF),
                                focusedColor = if (active) Color(0xFFFFFFFF) else Color(0x33FFFFFF),
                                borderColor = Color.Transparent,
                                focusedBorderColor = Palette.FocusRing,
                                focusRequester = if (titles.isEmpty() && idx == lineIndex.coerceIn(0, lines.lastIndex)) firstFocus else null,
                                onClick = { onLine(idx) },
                            ) {
                                Text(
                                    line.name,
                                    color = if (active) Color(0xFF111114) else Palette.TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                LazyVerticalGrid(
                    state = episodeGridState,
                    columns = GridCells.Fixed(PANEL_EPISODE_COLUMNS),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(titles) { index, name ->
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 8.dp,
                            focusedScale = 1.05f,
                            baseColor = if (index == episodeIndex) Color(0xFFFFFFFF) else Color(0xFF25252A),
                            focusedColor = if (index == episodeIndex) Color(0xFFFFFFFF) else Color(0xFF32323A),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            focusRequester = if (index == episodeIndex.coerceIn(0, (titles.size - 1).coerceAtLeast(0))) firstFocus else null,
                            onClick = { onEpisode(index) },
                        ) {
                            Text(
                                name,
                                color = if (index == episodeIndex) Color(0xFF111114) else Palette.TextPrimary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 一条可选轨道。由 PlayerScreen 从 ExoPlayer 的 currentTracks 里抽取，浮层只负责画。 */
internal data class TrackOption(
    val label: String,
    /** 选中这条时回传的原始索引，PlayerScreen 用它构造 TrackSelectionOverride。 */
    val groupIndex: Int,
    val trackIndex: Int,
)

/**
 * 音轨 / 字幕选择。
 *
 * 刻意不接收 ExoPlayer：拆分层时发现原实现直接读写 `player.trackSelectionParameters`，
 * 导致这个"纯 UI"组件跟播放器实例焊死，没法单独预览/测试。
 * 现在改为「选项列表 + 两个回调」，选轨道的副作用留在 PlayerScreen。
 */
@OptIn(UnstableApi::class)
@Composable
internal fun TrackOverlay(
    title: String,
    options: List<TrackOption>,
    /** 是否是字幕（字幕多一个「关闭字幕」出口）。 */
    isSubtitle: Boolean,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onDisable: () -> Unit,
    onPick: (TrackOption) -> Unit,
) {
    // 只有没有选项时才把 firstFocus 挂在「关闭」按钮上；否则由列表第一项独占，
    // 避免同一 FocusRequester 同时挂到两个节点导致遥控器方向键失效或乱跳。
    SmallOverlay(title, firstFocus, onDismiss, closeFocus = if (options.isEmpty()) firstFocus else null) {
        if (options.isEmpty()) {
            Text(
                "这条线路没有内嵌$title，换一条线路试试",
                color = Palette.TextMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // 外挂字幕默认选中第一条，得给一个「关掉」的出口
                if (isSubtitle) {
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        baseColor = Color(0xFF232327),
                        focusedColor = Color(0xFF2E2E34),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = firstFocus,
                        onClick = onDisable,
                    ) {
                        Text(
                            "关闭字幕",
                            color = Palette.TextPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                        )
                    }
                }
                options.forEachIndexed { index, option ->
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        baseColor = Color(0xFF232327),
                        focusedColor = Color(0xFF2E2E34),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (index == 0 && !isSubtitle) firstFocus else null,
                        onClick = { onPick(option) },
                    ) {
                        Text(
                            option.label,
                            color = Palette.TextPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 媒体信息所需的全部字段，由 PlayerScreen 采集后传入。 */
internal data class MediaInfo(
    val lineName: String,
    val kind: String,
    val videoWidth: Int,
    val videoHeight: Int,
    val videoCodec: String?,
    val frameRate: Float,
    val bitrate: Int,
    val audioCodec: String?,
    val channelCount: Int,
    val position: Long,
    val duration: Long,
    val bufferedPosition: Long,
    val speed: Float,
)

/** 媒体信息：排查卡顿/清晰度问题的第一手数据。不接收 player，只接收采集好的数据。 */
@Composable
internal fun MediaInfoOverlay(
    info: MediaInfo,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
) {
    SmallOverlay("媒体信息", firstFocus, onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            InfoRow("线路", "${info.lineName}（${info.kind}）")
            InfoRow("分辨率", if (info.videoWidth > 0) "${info.videoWidth}×${info.videoHeight}" else "未知")
            InfoRow("视频编码", info.videoCodec?.uppercase() ?: "未知")
            InfoRow("帧率", info.frameRate.takeIf { it > 0 }?.let { "%.2f fps".format(it) } ?: "未知")
            InfoRow("码率", info.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" } ?: "未知")
            InfoRow("音频编码", info.audioCodec?.uppercase() ?: "未知")
            InfoRow("声道", info.channelCount.takeIf { it > 0 }?.toString() ?: "未知")
            InfoRow("播放进度", "${formatTime(info.position)} / ${formatTime(info.duration)}")
            InfoRow("缓冲", "${info.bufferedPosition.coerceAtLeast(0) / 1000} 秒位置")
            InfoRow("播放速度", formatSpeed(info.speed))
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, color = Palette.TextMuted, fontSize = 12.sp, modifier = Modifier.width(88.dp))
        Text(value, color = Palette.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SmallOverlay(
    title: String,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    closeFocus: FocusRequester? = firstFocus,
    content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color(0xB3000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 520.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xF2161619))
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Palette.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                FocusableTile(
                    modifier = Modifier,
                    corner = 16.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x1FFFFFFF),
                    focusedColor = Color(0x3DFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    focusRequester = closeFocus,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}


/**
 * 清晰度浮层。
 *
 * 复用 [TrackOverlay] 那套「一列 FocusableTile」的形状，但语义不同：
 * 这里选的是这一集的画质档，不是音轨/字幕轨。
 * 单独写一个而不是给 TrackOverlay 加参数，是因为将来两者会分叉
 * （清晰度要显示码率/分辨率，音轨要显示语言/channel）。
 */
@Composable
internal fun QualityOverlay(
    current: String?,
    options: List<String>,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    SmallOverlay("清晰度", firstFocus, onDismiss, closeFocus = if (options.isEmpty()) firstFocus else null) {
        if (options.isEmpty()) {
            Text(
                "这一集只解析到一个档，暂时不能切",
                color = Palette.TextMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEachIndexed { index, q ->
                    val selected = q == current
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        // 当前档用白底黑字，和选集浮层里的"当前集"保持一致
                        baseColor = if (selected) Color(0xFFFFFFFF) else Color(0xFF232327),
                        focusedColor = if (selected) Color(0xFFFFFFFF) else Color(0xFF2E2E34),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (index == 0) firstFocus else null,
                        onClick = { if (!selected) onPick(q) },
                    ) {
                        Text(
                            q + if (selected) "   （当前）" else "",
                            color = if (selected) Color(0xFF111114) else Palette.TextPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 选季浮层：列出同名剧的各季，点任意一季直接换剧起播。
 *
 * 形状和「选集」一致（底部大面板 + 网格），这样从「选集」按钮旁边点进来时
 * 不用重新适应焦点位置。数据由 PlayerScreen 调 `DramaAutoNext` 取，
 * 这里只画 loading / 错误 / 列表 / 切换中四种状态，不碰播放器实例。
 */
@Composable
internal fun SeasonOverlay(
    currentTitle: String,
    options: List<DramaAutoNext.SeasonChoice>,
    loading: Boolean,
    error: String?,
    switching: String?,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onPick: (DramaAutoNext.SeasonChoice) -> Unit,
) {
    val firstSelectable = options.indexOfFirst { !it.isCurrent }.let { if (it >= 0) it else 0 }
    // 列表真正出现时，焦点才从「关闭」挪到第一个可选季。
    val listMode = !loading && error == null && options.isNotEmpty()

    Box(
        Modifier.fillMaxSize().background(Color(0xCC000000)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(28.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xF2161619))
                .padding(22.dp)
                .height(300.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "选季 · $currentTitle",
                    color = Palette.TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(16.dp))
                Text(
                    when {
                        switching != null -> switching
                        loading -> "正在查找同名剧…"
                        error != null -> error
                        options.size > 1 -> "同名剧共 ${options.size} 季 · 返回键收起"
                        else -> "只找到当前这一季 · 返回键收起"
                    },
                    color = if (error != null) Color(0xFFFF8A80) else Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.width(14.dp))
                FocusableTile(
                    modifier = if (listMode) Modifier else Modifier.focusRequester(firstFocus),
                    corner = 10.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x1FFFFFFF),
                    focusedColor = Color(0x3DFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextPrimary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            when {
                loading -> Text(
                    "正在搜索同名剧的其它季，请稍候…",
                    color = Palette.TextSecondary,
                    fontSize = 13.sp,
                )

                // 切换失败时列表必须留在屏幕上：错误只在顶部状态行标红，
                // 用户点同一季就能重试，不必关掉浮层重新搜一遍。
                options.isEmpty() -> Text(
                    error ?: "没有找到同名剧的其它季。播完这一部后会自动换剧。",
                    color = if (error != null) Color(0xFFFF8A80) else Palette.TextMuted,
                    fontSize = 13.sp,
                )

                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 2 else 4),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(options) { index, choice ->
                        val enabled = !choice.isCurrent && switching == null
                        FocusableTile(
                            modifier = Modifier
                                .fillMaxWidth()
                                .let {
                                    if (index == firstSelectable) it.focusRequester(firstFocus) else it
                                },
                            corner = 10.dp,
                            focusedScale = 1.04f,
                            baseColor = if (choice.isCurrent) Color(0xFFFFFFFF) else Color(0xFF25252A),
                            focusedColor = if (choice.isCurrent) Color(0xFFFFFFFF) else Color(0xFF32323A),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { if (enabled) onPick(choice) },
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
                            ) {
                                Text(
                                    "第 ${choice.number} 季" +
                                        if (choice.isCurrent) " · 正在播放" else "",
                                    color = if (choice.isCurrent) Color(0xFF111114) else Palette.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    choice.title,
                                    color = if (choice.isCurrent) Color(0xFF333338) else Palette.TextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 搜索是异步的：loading 阶段 firstFocus 挂在「关闭」上，列表出现后要重抢一次，
    // 否则焦点会一直停在关闭按钮，用户还得先按一下下键才能选季。
    LaunchedEffect(listMode, options.size) {
        if (listMode) {
            delay(80)
            runCatching { firstFocus.requestFocus() }
        }
    }
}

/**
 * 字幕外观设置浮层。
 * 每一项都是「点击轮换」，适配 TV 遥控器；顶部有一个实时预览，
 * 直接套用当前颜色/字号/背景/描边，所见即所得。
 * 所有改动由 SubtitleStylePrefs 落盘，播放器 SubtitleView 即时生效。
 */
@Composable
internal fun SubtitleStyleOverlay(
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = com.aiotvlauncher.data.prefs.SubtitleStylePrefs
    SmallOverlay(title = "字幕外观", firstFocus = firstFocus, onDismiss = onDismiss) {
        // 实时预览：一块深色舞台 + 按当前配置渲染的两行字幕
        val bgArgb = android.graphics.Color.argb(
            (prefs.bgAlpha * 255 / 100f).toInt().coerceIn(0, 255),
            android.graphics.Color.red(prefs.bgColor.argb),
            android.graphics.Color.green(prefs.bgColor.argb),
            android.graphics.Color.blue(prefs.bgColor.argb),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(90.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0B0B10)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "字幕效果实时预览\nSubtitle preview",
                color = Color(prefs.textColor.argb),
                fontSize = prefs.fontSize.sp.sp,
                fontFamily = when (prefs.font) {
                    com.aiotvlauncher.data.prefs.SubtitleStylePrefs.FontFamily.SERIF -> androidx.compose.ui.text.font.FontFamily.Serif
                    com.aiotvlauncher.data.prefs.SubtitleStylePrefs.FontFamily.CONDENSED -> androidx.compose.ui.text.font.FontFamily.Default
                    else -> androidx.compose.ui.text.font.FontFamily.Default
                },
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                lineHeight = (prefs.fontSize.sp * 1.1f).sp,
                modifier = Modifier
                    .background(
                        if (prefs.edge == com.aiotvlauncher.data.prefs.SubtitleStylePrefs.EdgeStyle.BACKGROUND) Color(bgArgb)
                        else Color.Transparent,
                        RoundedCornerShape(4.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .then(
                        if (prefs.edge == com.aiotvlauncher.data.prefs.SubtitleStylePrefs.EdgeStyle.SHADOW)
                            Modifier.shadow(4.dp, ambientColor = Color(0xFF000000), spotColor = Color(0xFF000000))
                        else Modifier
                    ),
            )
        }
        Spacer(Modifier.height(12.dp))

        fun row(label: String, value: String, onClick: () -> Unit): @Composable () -> Unit = {
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 12.dp,
                onClick = onClick,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, color = Palette.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(value, color = Palette.Accent, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        row("文字颜色", prefs.textColor.label) { prefs.setTextColor(context, prefs.textColor.next()) }()
        row("字体大小", prefs.fontSize.label) { prefs.setFontSize(context, prefs.fontSize.next()) }()
        row("字体", prefs.font.label) { prefs.setFont(context, prefs.font.next()) }()
        row("显示位置", prefs.position.label) { prefs.setPosition(context, prefs.position.next()) }()

        // 方向键微调：上下改高度、左右改水平、居中一键复位。
        // 语音字幕层实时跟随，改完立刻能看到。
        Spacer(Modifier.height(6.dp))
        Text("位置微调（字幕跟随）", color = Palette.TextSecondary, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FocusableTile(corner = 10.dp, onClick = { prefs.nudgeVertical(context, 0.02f) }) {
                Text("↑", color = Palette.TextPrimary, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp))
            }
            FocusableTile(corner = 10.dp, onClick = { prefs.nudgeVertical(context, -0.02f) }) {
                Text("↓", color = Palette.TextPrimary, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp))
            }
            FocusableTile(corner = 10.dp, onClick = { prefs.nudgeHorizontal(context, -0.05f) }) {
                Text("←", color = Palette.TextPrimary, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp))
            }
            FocusableTile(corner = 10.dp, onClick = { prefs.nudgeHorizontal(context, 0.05f) }) {
                Text("→", color = Palette.TextPrimary, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp))
            }
            FocusableTile(corner = 10.dp, onClick = { prefs.centerCaption(context) }) {
                Text("居中", color = Palette.TextPrimary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "也可以直接在画面上上下拖动字幕。左右位置按 ↑↓←→ 微调。",
            color = Palette.TextMuted, fontSize = 10.sp,
        )
        row("描边效果", prefs.edge.label) { prefs.setEdge(context, prefs.edge.next()) }()
        row("背景颜色", prefs.bgColor.label) { prefs.setBgColor(context, prefs.bgColor.next()) }()
        row("背景透明度", "${prefs.bgAlpha}%") {
            prefs.setBgAlpha(context, if (prefs.bgAlpha >= 100) 0 else prefs.bgAlpha + 20)
        }()
        row("恢复默认", "重置全部字幕设置") { prefs.reset(context) }()
    }
}

/**
 * B 站 / A 站播放器内弹幕参数设置浮层。
 * 调整后立即作用于画面中的 [DanmakuOverlay]，并同步持久化到对应平台偏好。
 */
@Composable
internal fun DanmakuSettingsOverlay(
    enabled: Boolean,
    config: DanmakuConfig,
    hasDanmaku: Boolean,
    isBili: Boolean,
    firstFocus: FocusRequester,
    onToggleEnabled: (Boolean) -> Unit,
    onConfigChange: (DanmakuConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val fontOptions = listOf(0.62f to "小", 0.78f to "标准", 0.96f to "大", 1.15f to "特大")
    val opacityOptions = listOf(0.50f to "50%", 0.75f to "75%", 0.90f to "90%", 1.00f to "100%")
    val speedOptions = listOf(12_000f to "慢 (12s)", 8_000f to "标准 (8s)", 6_000f to "快 (6s)", 4_500f to "极快 (4.5s)")
    val laneOptions = listOf(4 to "稀疏 (4轨)", 6 to "适中 (6轨)", 8 to "标准 (8轨)", 12 to "密集 (12轨)")
    val areaOptions = listOf(0.25f to "顶部 1/4 屏", 0.50f to "半屏 50%", 0.75f to "3/4 屏", 1.00f to "全屏 100%")

    fun <T> nextValue(options: List<Pair<T, String>>, current: T, match: (T, T) -> Boolean): T {
        val idx = options.indexOfFirst { match(it.first, current) }
        return options[(idx + 1).mod(options.size)].first
    }

    fun <T> labelOf(options: List<Pair<T, String>>, current: T, fallback: String, match: (T, T) -> Boolean): String =
        options.firstOrNull { match(it.first, current) }?.second ?: fallback

    SmallOverlay(title = "弹幕参数设置", firstFocus = firstFocus, onDismiss = onDismiss) {
        if (!hasDanmaku) {
            Text(
                "当前视频暂无弹幕数据，参数调整仍会保存供下个视频生效。",
                color = Palette.TextMuted,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))
        }

        fun row(label: String, value: String, onClick: () -> Unit): @Composable () -> Unit = {
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 12.dp,
                onClick = onClick,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, color = Palette.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(value, color = Palette.Accent, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        row("弹幕开关", if (enabled) "已开启" else "已关闭") {
            onToggleEnabled(!enabled)
        }()
        row(
            "弹幕字号",
            labelOf(fontOptions, config.fontScale, "${(config.fontScale * 100).toInt()}%") { a, b ->
                kotlin.math.abs(a - b) < 0.08f
            },
        ) {
            val next = nextValue(fontOptions, config.fontScale) { a, b -> kotlin.math.abs(a - b) < 0.08f }
            onConfigChange(config.copy(fontScale = next))
        }()
        row(
            "不透明度",
            labelOf(opacityOptions, config.opacity, "${(config.opacity * 100).toInt()}%") { a, b ->
                kotlin.math.abs(a - b) < 0.08f
            },
        ) {
            val next = nextValue(opacityOptions, config.opacity) { a, b -> kotlin.math.abs(a - b) < 0.08f }
            onConfigChange(config.copy(opacity = next))
        }()
        row(
            "滚动速度",
            labelOf(speedOptions, config.durationMs, "${(config.durationMs / 1000f).toInt()}s") { a, b ->
                kotlin.math.abs(a - b) < 600f
            },
        ) {
            val next = nextValue(speedOptions, config.durationMs) { a, b -> kotlin.math.abs(a - b) < 600f }
            onConfigChange(config.copy(durationMs = next, laneGapMs = (next / 3f).toLong().coerceAtLeast(1200L)))
        }()
        row(
            "同屏密度 / 轨道",
            labelOf(laneOptions, config.lanes, "${config.lanes} 轨") { a, b -> a == b },
        ) {
            val next = nextValue(laneOptions, config.lanes) { a, b -> a == b }
            onConfigChange(config.copy(lanes = next, maxOnScreen = next * 5))
        }()
        row(
            "显示区域",
            labelOf(areaOptions, config.area, "${(config.area * 100).toInt()}%") { a, b ->
                kotlin.math.abs(a - b) < 0.08f
            },
        ) {
            val next = nextValue(areaOptions, config.area) { a, b -> kotlin.math.abs(a - b) < 0.08f }
            onConfigChange(config.copy(area = next))
        }()
        row("彩色弹幕", if (config.blockColorful) "已屏蔽（纯白显示）" else "保留原色") {
            onConfigChange(config.copy(blockColorful = !config.blockColorful))
        }()
        if (isBili) {
            row("顶部弹幕", if (config.showTop) "显示" else "屏蔽") {
                onConfigChange(config.copy(showTop = !config.showTop))
            }()
            row("底部弹幕", if (config.showBottom) "显示" else "屏蔽") {
                onConfigChange(config.copy(showBottom = !config.showBottom))
            }()
        }
        row("恢复默认", "重置全部弹幕参数") {
            onToggleEnabled(true)
            onConfigChange(DanmakuConfig())
        }()
    }
}

/**
 * 实时语音字幕的画面叠加层：像外挂字幕一样直接叠在视频上，**不弹任何对话框**。
 *
 * - 样式（颜色/字号/字体/位置/背景色/透明度/描边）统一读 SubtitleStylePrefs，
 *   与播放器「字幕外观」里的设置共用同一套配置，改完立即生效。
 * - 位置可用手指上下拖动微调（电视遥控器仍可用「字幕外观」里的三档）。
 * - 显示模式按 TranslationPrefs.mode：原文 / 译文 / 双语。
 */
@Composable
internal fun LiveCaptionLayer(modifier: Modifier = Modifier) {
    val hub = com.aiotvlauncher.data.asr.LiveCaptionHub
    val prefs = com.aiotvlauncher.data.prefs.SubtitleStylePrefs
    val prefsTr = com.aiotvlauncher.data.translate.TranslationPrefs
    val ctx = androidx.compose.ui.platform.LocalContext.current

    val hasText = hub.original.isNotBlank() || hub.translated.isNotBlank()
    // 淡入快、淡出慢：出字要跟得上，消失要自然，不能"啪"一下没了
    val alpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (hub.visible && hasText) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(durationMillis = if (hub.visible) 120 else 420),
        label = "liveCaptionAlpha",
    )
    if (!hub.running && alpha <= 0.01f) return

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier.fillMaxSize().alpha(alpha),
    ) {
        val hPx = with(androidx.compose.ui.platform.LocalDensity.current) {
            maxHeight.toPx().coerceAtLeast(1f)
        }
        val showOriginal = prefsTr.mode != com.aiotvlauncher.data.translate.TranslationPrefs.Mode.TRANSLATED
        val showTranslated = prefsTr.mode != com.aiotvlauncher.data.translate.TranslationPrefs.Mode.ORIGINAL
        val bg = Color(prefs.bgColor.argb)
            .copy(alpha = (prefs.bgAlpha / 100f).coerceIn(0f, 1f))
        val shadow = when (prefs.edge) {
            com.aiotvlauncher.data.prefs.SubtitleStylePrefs.EdgeStyle.OUTLINE ->
                androidx.compose.ui.graphics.Shadow(
                    color = Color(0xFF000000), offset = androidx.compose.ui.geometry.Offset(2f, 2f), blurRadius = 0f,
                )
            com.aiotvlauncher.data.prefs.SubtitleStylePrefs.EdgeStyle.SHADOW ->
                androidx.compose.ui.graphics.Shadow(
                    color = Color(0xFF000000), offset = androidx.compose.ui.geometry.Offset(1f, 2f), blurRadius = 8f,
                )
            else -> null
        }

        androidx.compose.foundation.layout.Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    bottom = with(androidx.compose.ui.platform.LocalDensity.current) {
                        (hPx * prefs.bottomFraction()).toDp()
                    },
                )
                .padding(horizontal = 40.dp)
                // 水平位置：0=左 0.5=中 1=右，按父宽度的一半做平移，
                // 与「字幕外观」里的 ← → 箭头联动。
                .offset(
                    x = with(androidx.compose.ui.platform.LocalDensity.current) {
                        val w = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                        ((prefs.horizontalFraction() - 0.5f) * w).toDp()
                    },
                )
                // 上下拖动调位置；松手才落盘
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = {
                            prefs.setFreeBottomFraction(ctx, prefs.bottomFraction(), persistNow = true)
                        },
                    ) { _, dragAmount ->
                        // 向下拖 → 字幕下移 → 底部留白变小
                        prefs.setFreeBottomFraction(
                            ctx,
                            prefs.bottomFraction() - dragAmount / hPx,
                            persistNow = false,
                        )
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showOriginal && hub.original.isNotBlank()) {
                Text(
                    text = hub.original,
                    color = Color(prefs.textColor.argb).copy(alpha = 0.86f),
                    fontSize = prefs.fontSize.sp.sp,
                    fontFamily = prefs.composeFontFamily(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = androidx.compose.ui.text.TextStyle(shadow = shadow),
                    modifier = Modifier
                        .background(bg, RoundedCornerShape(4.dp))
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                )
            }
            if (showTranslated && hub.translated.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = hub.translated,
                    color = Color(prefs.textColor.argb),
                    fontSize = (prefs.fontSize.sp * 1.15f).sp,
                    fontFamily = prefs.composeFontFamily(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = androidx.compose.ui.text.TextStyle(shadow = shadow),
                    modifier = Modifier
                        .background(bg, RoundedCornerShape(4.dp))
                        .padding(horizontal = 12.dp, vertical = 3.dp),
                )
            }
            // 只有识别中但还没出字时给一个轻提示，不遮挡画面
            if (hub.running && !hasText) {
                Text(
                    text = "正在听…",
                    color = Color(0xFFCCCCCC).copy(alpha = 0.75f),
                    fontSize = 14.sp,
                )
            }
        }
    }
}

/** 把 SubtitleStylePrefs 的字体枚举映射成 Compose FontFamily。 */
private fun com.aiotvlauncher.data.prefs.SubtitleStylePrefs.composeFontFamily():
    androidx.compose.ui.text.font.FontFamily = when (font) {
    com.aiotvlauncher.data.prefs.SubtitleStylePrefs.FontFamily.SERIF ->
        androidx.compose.ui.text.font.FontFamily.Serif
    com.aiotvlauncher.data.prefs.SubtitleStylePrefs.FontFamily.CONDENSED ->
        androidx.compose.ui.text.font.FontFamily.Default
    else -> androidx.compose.ui.text.font.FontFamily.Default
}
