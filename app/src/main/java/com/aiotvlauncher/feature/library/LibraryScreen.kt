package com.aiotvlauncher.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import com.aiotvlauncher.feature.player.PlaybackHub
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaItemEntity
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.db.PlayHistoryEntity
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.GhostButton
import com.aiotvlauncher.ui.components.PosterCard
import com.aiotvlauncher.ui.components.gridColumns
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.aiotvlauncher.data.drama.DramaDownloader
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.feature.media.SmallButton
import kotlinx.coroutines.launch

/**
 * 「我的」页：收藏 / 继续观看 / 最近播放。
 *
 * 为什么要这一页：v1.3 之前收藏和历史都是空白——用户点了播放下次进来还得重新找。
 * 数据库补齐后必须有个入口，否则数据存了也看不见。
 *
 * 数据全部走 `LibraryStore`（Room），页面本身无状态：
 * 换模块（音乐/小说/漫画）时只改 kind 参数，结构不变。
 */
@Composable
fun LibraryScreen(
    modifier: Modifier = Modifier,
    onOpenItem: (CmsApi.Item) -> Unit,
    /**
     * 预留的外部打开回调。离线缓存入口已停用，下载页现在只读并用本地文件直接起播，
     * 不再需要跳回详情页补下集数。
     */
    onOpenSeries: ((String) -> Unit)? = null,
    /**
     * 点「漫画收藏」里的一本时跳到阅读 Tab 并直开详情。
     *
     * 漫画阅读器、章节、进度都在阅读模块里，这里只是入口；
     * 在本页再复制一套详情会和阅读页的收藏/进度逻辑两份真相。
     */
    onOpenBook: ((String) -> Unit)? = null,
    /**
     * 点「我的 → 收藏」里的扩展源 / 脚本源条目时，切到影视 Tab 并直开对应扩展源条目。
     */
    onOpenProviderEntry: ((String, com.aiotvlauncher.data.providers.ProviderEntry) -> Unit)? = null,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var shelf by remember { mutableStateOf<List<MediaItemEntity>>(emptyList()) }
    var history by remember { mutableStateOf<List<PlayHistoryEntity>>(emptyList()) }
    var unsupported by remember { mutableStateOf(!LibraryStore.ready()) }

    // 收藏与历史都是「表变了就要刷新」，直接订阅 Flow。
    // Flow 为 null 说明 DB 没起来，退化成空列表 + 一句提示，不崩。
    val shelfFlow = remember { LibraryStore.observeShelf(null) }
    val historyFlow = remember { LibraryStore.observeHistory(40) }
    val shelfState = shelfFlow?.collectAsState(initial = emptyList())
    val historyState = historyFlow?.collectAsState(initial = emptyList())
    LaunchedEffect(shelfState?.value) { shelfState?.value?.let { shelf = it } }
    LaunchedEffect(historyState?.value) { historyState?.value?.let { history = it } }

    Column(modifier.fillMaxSize().padding(start = Metrics.pagePad(), end = Metrics.pagePad())) {
        Text(
            "我的",
            color = Palette.TextPrimary,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
        )

        // 小说与漫画都在 ReaderHub.shelf 里，之前只筛 COMIC，导致小说收藏在「我的」里消失
        val readerShelf = ReaderHub.shelf
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TabChip("收藏 ${shelf.size}", tab == 0) { tab = 0 }
            // 漫画单独一页：它和影视收藏是两套内容（图片阅读器 vs 播放器），
            // 混在一格网格里点进去的路径也不一样。
            TabChip("小说/漫画 ${readerShelf.size}", tab == 1) { tab = 1 }
            TabChip("继续观看 ${history.count { !it.finished }}", tab == 2) { tab = 2 }
            TabChip("最近播放 ${history.size}", tab == 3) { tab = 3 }
            // 下载单独一页：它不是"记录"而是"资产"——用户可以听凭它占空间，
            // 所以必须能一眼看到占了多大、能一键清。
            val dl = com.aiotvlauncher.data.drama.DramaDownloader.tasks
            TabChip("下载 ${dl.size}", tab == 4) { tab = 4 }
        }

        Spacer(Modifier.height(18.dp))

        if (unsupported) {
            Text(
                "本地数据库未初始化，收藏与历史暂不可用。重启 App 或查看日志。",
                color = Palette.TextMuted,
                fontSize = 13.sp,
            )
            return@Column
        }

        when (tab) {
            0 -> if (shelf.isEmpty()) {
                EmptyHint("还没有收藏。在影视详情页点「☆ 收藏」，或在任意扩展源/脚本源海报上长按确认键即可收藏。")
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(MediaKind.VIDEO.gridColumns()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(shelf, key = { it.id }) { e ->
                        val provRef = remember(e.id, e.payload) { LibraryStore.toProviderRef(e) }
                        PosterCard(
                            item = e.toCmsItem(),
                            width = 150,
                            badge = if (provRef != null) "扩展源" else null,
                            favorited = true,
                            onToggleFavorite = {
                                scope.launch { LibraryStore.removeFromShelf(e.id) }
                            },
                            onClick = {
                                if (provRef != null && onOpenProviderEntry != null) {
                                    onOpenProviderEntry(provRef.first, provRef.second)
                                } else {
                                    onOpenItem(e.toCmsItem())
                                }
                            },
                        )
                    }
                }
            }

            1 -> ComicShelf(readerShelf) { id -> onOpenBook?.invoke(id) }

            2 -> if (history.none { !it.finished }) {
                EmptyHint("还没有看了一半的内容。播到一半退出，下次会在这里接着看。")
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(history.filter { !it.finished }, key = { it.itemId }) { h ->
                        ContinueCard(h) {
                            // 走原详情页：那里会读进度并给出「继续观看 xx:xx」
                            onOpenItem(h.toCmsItem())
                        }
                    }
                }
            }

            4 -> DownloadList(onOpenSeries = onOpenSeries)

            else -> if (history.isEmpty()) {
                EmptyHint("还没有播放记录。")
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    history.forEach { h ->
                        HistoryRow(h) { onOpenItem(h.toCmsItem()) }
                    }
                }
            }
        }
    }
}

/**
 * 下载列表。
 *
 * 按剧聚合而不是按集平铺：一部剧下 40 集，平铺就是 40 行，找东西很痛苦。
 * 每部剧一行，右侧给「继续 / 暂停 / 清理」。
 *
 * 与收藏、追剧的关系：
 * - 离线缓存创建入口已停用，这里只播放此前已下载好的本地文件
 * - 删除下载不动观看记录和追剧状态——清理空间不该丢"我在追这部剧"的事实
 */
/**
 * 播放一部已下载的短剧：只用**本地已完成的集**，按集号排队。
 *
 * 用户要求「点一下就开始放」，所以这里不经过详情页、也不再向站点取流——
 * 文件都在本地，起播不该有任何网络等待。返回 false 表示一集都没下完
 * （只有排队/失败的记录），交给调用方回落到详情页去补集。
 */
private fun playDownloadedSeries(
    context: android.content.Context,
    seriesId: String,
    list: List<DramaDownloader.Task>,
): Boolean {
    val eps = list.asSequence()
        .filter { it.state == DramaDownloader.State.DONE }
        .sortedBy { it.epIndex }
        .mapNotNull { t ->
            DramaDownloader.localFile(context, t.seriesId, t.epIndex)?.let { f ->
                // 历史缓存里可能躺着「m3u8 文本存成 mp4」的脏文件：直接交给播放器
                // 只会得到 3003 容器不支持。这里跳过，让它回落到详情页重新选线路。
                if (DramaDownloader.isPlaylist(f)) return@let null
                CmsApi.Episode(
                    name = t.epTitle.ifBlank { "第 ${t.epIndex + 1} 集" },
                    url = "file://" + f.absolutePath,
                )
            }
        }
        .toList()
    if (eps.isEmpty()) return false
    val first = list.first()
    PlaybackHub.open(
        PlaybackHub.Request(
            title = first.seriesTitle,
            overview = null,
            backdrop = first.cover,
            lines = listOf(CmsApi.Line("已下载", eps)),
            lineIndex = 0,
            episodeIndex = 0,
            libraryId = "drama:$seriesId",
            kind = com.aiotvlauncher.data.db.MediaKind.DRAMA,
        )
    )
    return true
}

@Composable
private fun DownloadList(onOpenSeries: ((String) -> Unit)? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val dramaTasks = DramaDownloader.tasks
    if (dramaTasks.isEmpty()) {
        EmptyHint("还没有下载内容。")
        return
    }

    Column(Modifier.fillMaxSize()) {
        val grouped = dramaTasks.groupBy { it.seriesId }
        val totalBytes = dramaTasks.filter { it.state == DramaDownloader.State.DONE }.sumOf { it.bytes }
        Text(
            "已下载 ${dramaTasks.size} 集 · 占用 ${fmtSize(totalBytes)} · 点击直接播放",
            color = Palette.TextMuted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(12.dp))

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            grouped.forEach { (seriesId, list) ->
                val first = list.first()
                val done = list.count { it.state == DramaDownloader.State.DONE }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { playDownloadedSeries(context, seriesId, list) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .width(46.dp)
                            .height(62.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF232327))
                    ) {
                        if (first.cover != null) {
                            AsyncImage(
                                model = first.cover,
                                contentDescription = first.seriesTitle,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            first.seriesTitle,
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "已缓存 $done 集 · 点击直接播放",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}

private fun fmtSize(bytes: Long): String = when {
    bytes <= 0 -> "0 MB"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
    else -> String.format("%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    com.aiotvlauncher.ui.components.FocusableTile(
        corner = 16.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
        focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/**
 * 漫画收藏：复用阅读书架的数据（`ReaderHub.shelf` 里 kind=COMIC 的那些）。
 *
 * 不做独立存储：收藏漫画 = 加书架，两处共用一条 [ReaderHub.ShelfBook]，
 * 阅读页的「★ 已在书架」状态才会跟这里一致。
 */
@Composable
private fun ComicShelf(list: List<ReaderHub.ShelfBook>, onOpen: (String) -> Unit) {
    if (list.isEmpty()) {
        EmptyHint("还没有收藏漫画。在漫画详情页点「☆ 加入书架」就会出现在这里。")
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 3 else 6),
        horizontalArrangement = Arrangement.spacedBy(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 8.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(list, key = { it.id }) { b ->
            PosterCard(
                title = b.title,
                cover = b.poster,
                width = 150,
                subtitle = b.author,
                badge = b.chapterCount.takeIf { it > 0 }?.let { "$it 话" },
                kind = MediaKind.COMIC,
                onClick = { onOpen(b.id) },
            )
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.TextMuted, fontSize = 13.sp)
    }
}

/** 「继续观看」卡片：封面 + 进度条 + 还剩多久。 */
@Composable
private fun ContinueCard(h: PlayHistoryEntity, onClick: () -> Unit) {
    val fraction = if (h.durationMs > 0) {
        (h.positionMs.toFloat() / h.durationMs).coerceIn(0f, 1f)
    } else 0f
    val remain = ((h.durationMs - h.positionMs) / 1000).coerceAtLeast(0)
    Column(Modifier.width(240.dp)) {
        com.aiotvlauncher.ui.components.FocusableTile(
            modifier = Modifier.fillMaxWidth(),
            corner = 10.dp,
            focusedScale = 1.05f,
            baseColor = Color.Transparent,
            focusedColor = Color.Transparent,
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusRing,
            onClick = onClick,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(135.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Glass)
            ) {
                if (h.poster != null) {
                    coil.compose.AsyncImage(
                        model = h.poster,
                        contentDescription = h.title,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                // 底部进度条：一眼看出看到哪了
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x66FFFFFF))
                )
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth(fraction)
                        .height(3.dp)
                        .background(Palette.Warm)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            h.title,
            color = Palette.TextPrimary,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            buildString {
                h.episodeName?.takeIf { it.isNotBlank() }?.let { append("$it · ") }
                append("还剩 ${remain / 60} 分钟")
            },
            color = Palette.TextMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 「最近播放」一行式。 */
@Composable
private fun HistoryRow(h: PlayHistoryEntity, onClick: () -> Unit) {
    com.aiotvlauncher.ui.components.FocusableTile(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        corner = 12.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0DFFFFFF),
        focusedColor = Color(0x26FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(h.title, color = Palette.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
            h.lineName?.let {
                Text(it, color = Palette.TextMuted, fontSize = 11.sp)
                Spacer(Modifier.width(12.dp))
            }
            Text(
                if (h.finished) "已看完" else "${h.positionMs / 60000} 分钟",
                color = if (h.finished) Palette.TextMuted else Palette.Warm,
                fontSize = 11.sp,
            )
        }
    }
}

/**
 * 数据库条目 → 影视页能直接用的 CmsApi.Item。
 *
 * `lines` 带上上次真正播成功的线路：影视页 autoPlay 看到非空线路就直接进播放器，
 * 不再拿标题去全网站源搜索（那条路径没有可用站源时会一直转圈）。
 * 缓存没有或已过期时为空，上层仍会回退到搜索 + 可返回的失败界面。
 */
private fun MediaItemEntity.toCmsItem() = CmsApi.Item(
    id = id.removePrefix("cms:"),
    name = title,
    pic = poster,
    remarks = subtitle,
    year = year,
    area = null,
    typeName = null,
    desc = description,
    lines = com.aiotvlauncher.data.db.PlayLinkCache.linesFor(id.removePrefix("cms:")),
    rating = rating,
    backdrop = backdrop,
)

private fun PlayHistoryEntity.toCmsItem() = CmsApi.Item(
    id = itemId.removePrefix("cms:"),
    name = title,
    pic = poster,
    remarks = episodeName,
    year = null,
    area = null,
    typeName = null,
    desc = null,
    lines = com.aiotvlauncher.data.db.PlayLinkCache.linesFor(itemId.removePrefix("cms:")),
    rating = null,
    backdrop = poster,
)
