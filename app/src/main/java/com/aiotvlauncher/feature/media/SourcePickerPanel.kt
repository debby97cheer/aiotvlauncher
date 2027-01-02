package com.aiotvlauncher.feature.media

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.aiotvlauncher.ui.theme.Metrics
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed as lazyItemsIndexed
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.SourceFinder
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

private val PANEL_WIDTH = 660.dp

/**
 * 「选择片源」抽屉。
 *
 * 参照原版：右侧滑出一块面板，按站点分组，每组展开就是一条条可播线路；
 * 点一条线路，如果它有多集就再进一层选集，只有一集就直接起播。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SourcePickerPanel(
    title: String,
    groups: List<SourceFinder.Group>,
    searching: Boolean,
    preferredEpisodeNumber: Int? = null,
    preferredEpisodeLabel: String? = null,
    speedBadges: Map<String, String> = emptyMap(),
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onPick: (SourceFinder.Group, SourceFinder.Row, Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var episodeTarget by remember { mutableStateOf<Pair<SourceFinder.Group, SourceFinder.Row>?>(null) }
    val closeFocus = remember { FocusRequester() }
    val firstFocus = remember { FocusRequester() }
    val refreshFocus = remember { FocusRequester() }
    val episodeFocus = remember { FocusRequester() }

    // 默认展开第一个分组，免得用户还得先点一下才看得到线路
    LaunchedEffect(groups.size) {
        if (groups.isNotEmpty() && expanded.isEmpty()) expanded = setOf(groups.first().siteName)
    }

    BackHandler {
        if (episodeTarget != null) episodeTarget = null else onDismiss()
    }

    // 用 Dialog 而不是普通 overlay：overlay 里的面板不"关"焦点，按 ↓ 会漏到后面的详情页
    // （实体表现就是：面板还开着，焦点已经跑到背后的「返回」上，一按 OK 整页退出去）。
    // Dialog 自带独立窗口，焦点天然被限制在面板内，Back 也由 onDismissRequest 统一处理。
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { if (episodeTarget != null) episodeTarget = null else onDismiss() },
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // 必须在 Dialog 窗口内部等 isWindowFocused 再抢焦：
        // 此前写在 Dialog 外面导致搜索期间（列表为空）弹窗始终未获焦，遥控器无法在「关闭/全部/重新搜索」间移动。
        val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
        LaunchedEffect(windowInfo.isWindowFocused, episodeTarget) {
            if (!windowInfo.isWindowFocused) return@LaunchedEffect
            if (episodeTarget != null) settleFocus(episodeFocus) else settleFocus(firstFocus)
        }
    Box(Modifier.fillMaxSize().background(Color(0x99000000))) {
        val compact = Metrics.compact()
        val epTarget = episodeTarget
        if (epTarget == null) {
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .let { if (compact) it.fillMaxWidth(0.95f) else it.width(PANEL_WIDTH) }
                .fillMaxHeight()
                .clip(RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp))
                .background(Color(0xF2161619))
                .padding(horizontal = if (compact) 16.dp else 26.dp, vertical = if (compact) 18.dp else 24.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "选择片源",
                        color = Palette.TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (!preferredEpisodeLabel.isNullOrBlank()) "$title · 准备播放 $preferredEpisodeLabel" else title,
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FocusableTile(
                    modifier = Modifier.focusProperties { down = firstFocus },
                    focusRequester = closeFocus,
                    corner = 18.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x1FFFFFFF),
                    focusedColor = Palette.FocusGreenSoft,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusGreen,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            Spacer(Modifier.height(18.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    label = "全部",
                    selected = true,
                    firstFocus = firstFocus,
                    modifier = Modifier.focusProperties {
                        up = closeFocus
                        right = refreshFocus
                    },
                ) {}
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    label = "重新搜索",
                    firstFocus = refreshFocus,
                    modifier = Modifier.focusProperties {
                        up = closeFocus
                        left = firstFocus
                    },
                    onClick = onRefresh,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (searching) "正在搜索…" else "已找到 ${groups.sumOf { it.rows.size }} 条资源",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
            }

            Spacer(Modifier.height(20.dp))

            Text(
                if (groups.isEmpty() && !searching) {
                    "没有找到可播资源：采集站和扩展源都没匹配到这部片子。" +
                        "可以换个片名、去「源设置」加站点，或在扩展页里直接搜。"
                } else "已确认播放源",
                color = Palette.TextMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                lazyItemsIndexed(groups, key = { idx, g -> "$idx:${g.siteName}" }) { _, group ->
                    val isOpen = group.siteName in expanded
                    GroupCard(
                        group = group,
                        expanded = isOpen,
                        speedBadges = speedBadges,
                        onToggle = {
                            expanded = if (isOpen) expanded - group.siteName else expanded + group.siteName
                        },
                        onRowClick = { row ->
                            if (preferredEpisodeNumber != null && row.episodes.isNotEmpty()) {
                                onPick(group, row, matchEpisodeIndex(row.episodes, preferredEpisodeNumber))
                            } else if (row.episodes.size > 1) {
                                episodeTarget = group to row
                            } else {
                                onPick(group, row, 0)
                            }
                        },
                    )
                }
            }
        }
        } else {
            val (group, row) = epTarget
            EpisodePickerOverlay(
                group = group,
                row = row,
                firstFocus = episodeFocus,
                onDismiss = { episodeTarget = null },
                onPick = { index -> onPick(group, row, index) },
            )
        }
    }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun GroupCard(
    group: SourceFinder.Group,
    expanded: Boolean,
    speedBadges: Map<String, String> = emptyMap(),
    onToggle: () -> Unit,
    onRowClick: (SourceFinder.Row) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1D1D21)),
    ) {
        FocusableTile(
            modifier = Modifier.fillMaxWidth(),
            corner = 12.dp,
            focusedScale = 1.0f,
            baseColor = Color.Transparent,
            focusedColor = Color(0x1FFFFFFF),
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusRing,
            onClick = onToggle,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        group.siteName,
                        color = Palette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        (if (group.siteName.startsWith("扩展")) "扩展源分组 · " else "采集源分组 · ") +
                            "${group.rows.size} 条线路 · " +
                            "直链 ${group.rows.count { it.isStream }}",
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                    )
                }
                Text(
                    if (expanded) "收起" else "展开",
                    color = Palette.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }

        if (expanded) {
            Column(
                Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                group.rows.forEachIndexed { index, row ->
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth()
                            .focusProperties {
                                left = FocusRequester.Cancel
                                right = FocusRequester.Cancel
                            },
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        baseColor = Color(0xFF232327),
                        focusedColor = Color(0xFF2E2E34),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = { onRowClick(row) },
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${row.siteName} · ${row.lineName}",
                                    color = Palette.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (row.episodeCount > 1) {
                                    Text(
                                        "${row.episodeCount} 集",
                                        color = Palette.TextMuted,
                                        fontSize = 11.sp,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                speedBadges[row.url]?.takeIf { it.isNotBlank() }?.let { spd ->
                                    Text(
                                        spd,
                                        color = Palette.Accent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                Badge(row.kind)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                row.url,
                                color = Palette.TextMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                row.note,
                                color = Color(0xFF4E4E58),
                                fontSize = 10.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodePickerOverlay(
    group: SourceFinder.Group,
    row: SourceFinder.Row,
    firstFocus: FocusRequester,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    val compact = Metrics.compact()
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .padding(
                start = if (compact) 16.dp else 120.dp,
                end = if (compact) 16.dp else 120.dp,
                top = if (compact) 32.dp else 90.dp,
                bottom = if (compact) 24.dp else 70.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF1A1A1E))
                .padding(if (compact) 16.dp else 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "选集",
                        color = Palette.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "${group.siteName} · ${row.lineName} · 共 ${row.episodes.size} 集",
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FilterChip("返回") { onDismiss() }
            }
            Spacer(Modifier.height(16.dp))
            LazyVerticalGrid(
                columns = GridCells.Fixed(if (compact) 4 else 8),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(row.episodes) { index, ep ->
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 8.dp,
                        focusedScale = 1.04f,
                        baseColor = Color(0xFF25252A),
                        focusedColor = Color(0xFF32323A),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (index == 0) firstFocus else null,
                        onClick = { onPick(index) },
                    ) {
                        Text(
                            ep.name,
                            color = Palette.TextPrimary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChip(
    label: String,
    selected: Boolean = false,
    firstFocus: FocusRequester? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 16.dp,
        focusedScale = 1.05f,
        baseColor = if (selected) Color(0xFF3A3A42) else Color(0x1FFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        focusRequester = firstFocus,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.TextPrimary else Palette.TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 15.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun Badge(text: String) {
    Box(
        Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(Color(0x1FFFFFFF))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(text, color = Palette.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}

/**
 * 在面板刚进入组合时把焦点落到第一个可聚焦元素上。
 *
 * 只 request 一次不够：`FocusRequester.requestFocus()` 在目标节点还没 attach 时是空操作
 * （甚至抛 IllegalStateException，被 runCatching 吞掉），于是焦点留在被盖住的页面上。
 * 重试 4 次（60/80/80/80ms）足够覆盖一次面板滑出的布局时间。
 */
private suspend fun settleFocus(requester: FocusRequester, attempts: Int = 4) {
    repeat(attempts) { i ->
        kotlinx.coroutines.delay(if (i == 0) 60L else 80L)
        runCatching { requester.requestFocus() }
    }
}

internal fun matchEpisodeIndex(episodes: List<CmsApi.Episode>, targetEpNum: Int): Int {
    if (episodes.isEmpty()) return 0
    val target = targetEpNum.coerceAtLeast(1)
    val exactPatterns = listOf(
        Regex("""第\s*0*$target\s*[集话期]"""),
        Regex("""(?i)(?:^|[^a-z0-9])(?:ep?|s\d+e)\s*0*$target(?:$|[^0-9])"""),
        Regex("""^\s*0*$target\s*$"""),
    )
    for (pattern in exactPatterns) {
        val hit = episodes.indexOfFirst { pattern.containsMatchIn(it.name) }
        if (hit >= 0) return hit
    }
    return (target - 1).coerceIn(0, episodes.lastIndex)
}
