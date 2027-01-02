package com.aiotvlauncher.feature.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.TvBoxSite
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

internal data class SiteBrowseSnapshot(
    val categories: List<CmsApi.Category>,
    val selected: String?,
    val page: Int,
    val pageCount: Int,
    val items: List<CmsApi.Item>,
    val scrollIndex: Int,
    val scrollOffset: Int,
    val focusedIndex: Int,
)

internal object SiteBrowseMemory {
    private val map = LinkedHashMap<String, SiteBrowseSnapshot>()
    fun get(key: String): SiteBrowseSnapshot? = map[key]
    fun put(key: String, snap: SiteBrowseSnapshot) {
        if (map.size > 16) map.remove(map.keys.first())
        map[key] = snap
    }
    fun remove(key: String) { map.remove(key) }
}

/** 站点内容页：分类横向切换 + 海报网格 + 翻页（从详情页返回保留原页码、滚动位置与焦点）。 */
@Composable
fun SiteBrowseScreen(
    site: TvBoxSite,
    onBack: () -> Unit,
    onOpenItem: (CmsApi.Item) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val saved = remember(site.key) { SiteBrowseMemory.get(site.key) }
    val restored = saved != null && saved.items.isNotEmpty()
    var categories by remember(site.key) { mutableStateOf(saved?.categories ?: emptyList()) }
    var selected by remember(site.key) { mutableStateOf(saved?.selected) }
    var page by remember(site.key) { mutableStateOf(saved?.page ?: 1) }
    var pageCount by remember(site.key) { mutableStateOf(saved?.pageCount ?: 1) }
    var items by remember(site.key) { mutableStateOf(saved?.items ?: emptyList()) }
    var loading by remember(site.key) { mutableStateOf(!restored) }
    var error by remember(site.key) { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (restored) saved!!.scrollIndex else 0,
        initialFirstVisibleItemScrollOffset = if (restored) saved!!.scrollOffset else 0,
    )
    val restoreItemIndex = remember(site.key) { if (restored) saved!!.focusedIndex else -1 }
    val restoreFocusRequester = remember { FocusRequester() }
    var loadGen by remember(site.key) { mutableStateOf(0) }

    fun syncMemory(focusIdx: Int = -1) {
        SiteBrowseMemory.put(
            site.key,
            SiteBrowseSnapshot(
                categories = categories,
                selected = selected,
                page = page,
                pageCount = pageCount,
                items = items,
                scrollIndex = gridState.firstVisibleItemIndex,
                scrollOffset = gridState.firstVisibleItemScrollOffset,
                focusedIndex = focusIdx,
            )
        )
    }

    suspend fun load(typeId: String?, p: Int) {
        val reqGen = ++loadGen
        loading = true
        error = null
        runCatching { CmsApi.list(site, typeId, p) }
            .onSuccess {
                if (reqGen != loadGen) return
                items = it.items
                pageCount = if (it.pageCount > 0) it.pageCount else 1
                page = p
                runCatching { gridState.scrollToItem(0) }
                syncMemory(focusIdx = -1)
            }
            .onFailure {
                if (reqGen != loadGen) return
                error = it.message ?: "加载失败"
            }
        if (reqGen == loadGen) loading = false
    }

    LaunchedEffect(site.key) {
        if (restored) {
            if (restoreItemIndex in items.indices) {
                kotlinx.coroutines.delay(90)
                runCatching { restoreFocusRequester.requestFocus() }
            }
            return@LaunchedEffect
        }
        categories = runCatching { CmsApi.categories(site) }.getOrDefault(emptyList())
        load(null, 1)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = Metrics.pagePad(), vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") {
                SiteBrowseMemory.remove(site.key)
                onBack()
            }
            Spacer(Modifier.width(16.dp))
            Text(site.name, color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(14.dp))
            if (loading) Text("加载中…", color = Palette.TextMuted, fontSize = 12.sp)
            error?.let { Text(it, color = Palette.Warm, fontSize = 12.sp) }
            Spacer(Modifier.weight(1f))
            SmallButton("‹ 上一页") {
                if (page > 1) scope.launch { load(selected, page - 1) }
            }
            Spacer(Modifier.width(8.dp))
            Text("$page / $pageCount", color = Palette.TextSecondary, fontSize = 13.sp)
            Spacer(Modifier.width(8.dp))
            SmallButton("下一页 ›") {
                if (page < pageCount) scope.launch { load(selected, page + 1) }
            }
        }

        Spacer(Modifier.height(14.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                CategoryChip("全部", selected == null) {
                    selected = null
                    scope.launch { load(null, 1) }
                }
            }
            items(categories) { c ->
                CategoryChip(c.name, selected == c.id) {
                    selected = c.id
                    scope.launch { load(c.id, 1) }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 3 else 6),
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 8.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 同 CategoryPage：id 为空时退化成 name，重名条目会撞 key 直接崩，加下标兜住。
            itemsIndexed(items, key = { index, item -> "$index:${item.id.ifBlank { item.name }}" }) { index, item ->
                FocusableTile(
                    modifier = Modifier.fillMaxWidth(),
                    corner = 14.dp,
                    focusedScale = 1.06f,
                    baseColor = Palette.Glass,
                    focusedColor = Palette.GlassStrong,
                    borderColor = Palette.Hairline,
                    focusedBorderColor = Palette.FocusRing,
                    focusRequester = if (index == restoreItemIndex) restoreFocusRequester else null,
                    onClick = {
                        syncMemory(focusIdx = index)
                        onOpenItem(item)
                    },
                ) {
                    Column(Modifier.fillMaxWidth().padding(8.dp)) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(2f / 3f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.GlassStrong)
                        ) {
                            AsyncImage(
                                model = item.pic,
                                contentDescription = item.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            item.remarks?.let { r ->
                                Box(
                                    Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(6.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Palette.Ink.copy(alpha = 0.72f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(r, color = Palette.TextPrimary, fontSize = 10.sp, maxLines = 1)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            item.name,
                            color = Palette.TextPrimary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            listOfNotNull(item.year, item.typeName).joinToString(" · "),
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 9.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Palette.Glass,
        focusedColor = if (selected) Palette.TextPrimary else Palette.GlassStrong,
        borderColor = Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
        )
    }
}
