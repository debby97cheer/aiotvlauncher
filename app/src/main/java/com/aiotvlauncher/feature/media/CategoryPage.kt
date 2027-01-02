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
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.TvBoxSite
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/** 分类来源：0 = TMDB、1 = 订阅里的采集站、2 = 豆瓣榜单（无 key 兜底）。 */
private const val MODE_TMDB = 0
private const val MODE_CMS = 1
private const val MODE_DOUBAN = 2

internal data class Cat(
    val title: String,
    /** TMDB 用 path、采集站用分类 id、豆瓣用榜单 tag。 */
    val key: String,
    val tv: Boolean = false,
    val mode: Int = MODE_TMDB,
)

/**
 * 分类页浏览快照：从分类页第 N 页点进影片详情再返回时，
 * 0ms 还原原分类、原页码、原海报列表、原滚动位置与原海报焦点，不再重刷回第 1 页。
 */
internal object CategoryBrowseMemory {
    var envKey: String = ""
    var cats: List<Cat> = emptyList()
    var selected: Int = 0
    var page: Int = 1
    var totalPages: Int = 1
    var items: List<CmsApi.Item> = emptyList()
    var scrollIndex: Int = 0
    var scrollOffset: Int = 0
    var focusedIndex: Int = -1

    fun clear() {
        envKey = ""
        cats = emptyList()
        selected = 0
        page = 1
        totalPages = 1
        items = emptyList()
        scrollIndex = 0
        scrollOffset = 0
        focusedIndex = -1
    }
}

/** 没 key、又没有可直连采集站时的分类清单（豆瓣榜单自带海报）。 */
private fun doubanCats() = listOf(
    Cat("豆瓣热门电影", "热门", false, MODE_DOUBAN),
    Cat("豆瓣热门剧集", "热门", true, MODE_DOUBAN),
    Cat("豆瓣高分", "高分", false, MODE_DOUBAN),
    Cat("豆瓣最新", "最新", false, MODE_DOUBAN),
    Cat("豆瓣华语", "华语", false, MODE_DOUBAN),
    Cat("豆瓣欧美", "欧美", false, MODE_DOUBAN),
)

/**
 * 分类页：左边是分类导航，右边是海报网格 + 翻页。
 *
 * 有 TMDB Key 时走 TMDB 的 24 个分类；没 key 时优先用订阅里采集站自己的分类，
 * 连可直连站点都没有（订阅全是 jar/js）就用豆瓣榜单——三种来源都带海报，
 * 不会再出现「有分类项但右边一片黑」。
 */
@Composable
fun CategoryPage(
    onBack: () -> Unit,
    onOpenItem: (CmsApi.Item) -> Unit,
    /** 没有任何订阅时整页留空：连分类项、TMDB 默认数据、占位文字都不给。 */
    enabled: Boolean = true,
    /** 订阅里第一个可直连采集站，无 key 时的海报来源。 */
    site: TvBoxSite? = null,
) {
    // 必须在任何状态/LaunchedEffect 之前返回，否则仍会发一次 Tmdb.page() 网络请求，
    // 页面上虽然看不到内容，后台却已经在拉"默认数据"了。
    if (!enabled) {
        Box(Modifier.fillMaxSize())
        return
    }
    val scope = rememberCoroutineScope()
    val envKey = "${site?.key.orEmpty()}|${Tmdb.apiKey}"
    val restored = remember(envKey) {
        CategoryBrowseMemory.envKey == envKey && CategoryBrowseMemory.items.isNotEmpty()
    }
    var cats by remember(envKey) {
        mutableStateOf(
            if (restored && CategoryBrowseMemory.cats.isNotEmpty()) {
                CategoryBrowseMemory.cats
            } else if (Tmdb.hasKey()) {
                Tmdb.categories.map { Cat(it.title, it.path, it.isTv, MODE_TMDB) }
            } else if (site == null) doubanCats() else emptyList()
        )
    }
    var selected by remember(envKey) { mutableIntStateOf(if (restored) CategoryBrowseMemory.selected else 0) }
    var items by remember(envKey) { mutableStateOf(if (restored) CategoryBrowseMemory.items else emptyList()) }
    var page by remember(envKey) { mutableIntStateOf(if (restored) CategoryBrowseMemory.page else 1) }
    var totalPages by remember(envKey) { mutableIntStateOf(if (restored) CategoryBrowseMemory.totalPages else 1) }
    var loading by remember(envKey) { mutableStateOf(!restored) }
    var error by remember(envKey) { mutableStateOf<String?>(null) }
    var loadGen by remember(envKey) { mutableIntStateOf(0) }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (restored) CategoryBrowseMemory.scrollIndex else 0,
        initialFirstVisibleItemScrollOffset = if (restored) CategoryBrowseMemory.scrollOffset else 0,
    )
    val restoreItemIndex = remember(envKey) { if (restored) CategoryBrowseMemory.focusedIndex else -1 }
    val restoreFocusRequester = remember { FocusRequester() }

    fun syncMemory(focusIdx: Int = CategoryBrowseMemory.focusedIndex) {
        CategoryBrowseMemory.envKey = envKey
        CategoryBrowseMemory.cats = cats
        CategoryBrowseMemory.selected = selected
        CategoryBrowseMemory.page = page
        CategoryBrowseMemory.totalPages = totalPages
        CategoryBrowseMemory.items = items
        CategoryBrowseMemory.scrollIndex = gridState.firstVisibleItemIndex
        CategoryBrowseMemory.scrollOffset = gridState.firstVisibleItemScrollOffset
        CategoryBrowseMemory.focusedIndex = focusIdx
    }

    suspend fun load(index: Int, targetPage: Int) {
        val cat = cats.getOrNull(index) ?: return
        val reqGen = ++loadGen
        loading = true
        error = null
        val outcome = runCatching {
            when (cat.mode) {
                MODE_TMDB -> Tmdb.page(Tmdb.Category(cat.title, cat.key, cat.tv), targetPage)
                MODE_CMS -> {
                    val s = site ?: error("没有可直连采集站")
                    val p = CmsApi.list(s, cat.key, targetPage)
                    p.items.take(42) to p.pageCount.coerceAtLeast(1)
                }
                else -> Douban.chart(cat.key, tv = cat.tv, limit = 21) to 1
            }
        }
        if (reqGen != loadGen) return
        val pair = outcome.getOrNull()
        if (pair != null) {
            val (list, total) = pair
            // 订阅源/豆瓣条目若缺图，按片名用豆瓣补；TMDB 条目本来就带图
            val enriched = if (cat.mode == MODE_TMDB) list else Douban.enrichMissing(list, max = 6)
            if (reqGen != loadGen) return
            items = enriched
            totalPages = total
            page = targetPage
            runCatching { gridState.scrollToItem(0) }
            syncMemory(focusIdx = -1)
        } else {
            error = outcome.exceptionOrNull()?.message ?: "加载失败"
        }
        if (reqGen == loadGen) loading = false
    }

    LaunchedEffect(envKey) {
        if (restored) {
            if (restoreItemIndex in items.indices) {
                kotlinx.coroutines.delay(90)
                runCatching { restoreFocusRequester.requestFocus() }
            }
            return@LaunchedEffect
        }
        cats = if (Tmdb.hasKey()) {
            Tmdb.categories.map { Cat(it.title, it.path, it.isTv, MODE_TMDB) }
        } else if (site != null) {
            val cms = runCatching {
                CmsApi.categories(site).map { Cat(it.name, it.id, false, MODE_CMS) }
            }.getOrDefault(emptyList())
            cms.ifEmpty { doubanCats() }
        } else doubanCats()
        selected = 0
        load(0, 1)
    }

    Row(Modifier.fillMaxSize().padding(start = Metrics.pagePad(), end = Metrics.pagePad(), top = 8.dp)) {
        // 左：分类导航
        Column(Modifier.width(190.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SmallButton("‹ 返回") {
                    CategoryBrowseMemory.clear()
                    onBack()
                }
                Spacer(Modifier.width(12.dp))
                Text("分类", color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(14.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(cats.size) { index ->
                    val isSelected = index == selected
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 10.dp,
                        focusedScale = 1.0f,
                        baseColor = if (isSelected) Color(0x1FFFFFFF) else Color.Transparent,
                        focusedColor = Color(0x2BFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            selected = index
                            scope.launch { load(index, 1) }
                        },
                    ) {
                        Text(
                            cats[index].title,
                            color = if (isSelected) Palette.TextPrimary else Palette.TextSecondary,
                            fontSize = 14.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.width(28.dp))

        // 右：网格 + 翻页
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    cats.getOrNull(selected)?.title.orEmpty(),
                    color = Palette.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(14.dp))
                if (loading) Text("加载中…", color = Palette.TextMuted, fontSize = 12.sp)
                error?.let { Text(it, color = Palette.Warm, fontSize = 12.sp) }
                Spacer(Modifier.weight(1f))
                SmallButton("‹ 上一页") { if (page > 1) scope.launch { load(selected, page - 1) } }
                Spacer(Modifier.width(10.dp))
                Text("$page / $totalPages", color = Palette.TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.width(10.dp))
                SmallButton("下一页 ›") { if (page < totalPages) scope.launch { load(selected, page + 1) } }
            }

            Spacer(Modifier.height(16.dp))

            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 3 else 7),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // key 必须全局唯一：`id + name` 在同名同 id（或都为空）时会重复，
                // Compose 直接抛 "Key … was already used" 崩掉整个页面。带上下标最稳。
                itemsIndexed(items, key = { index, item -> "$index:${item.id}" }) { index, item ->
                    Column(Modifier.fillMaxWidth()) {
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 10.dp,
                            focusedScale = 1.07f,
                            baseColor = Color.Transparent,
                            focusedColor = Color.Transparent,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            focusRequester = if (index == restoreItemIndex) restoreFocusRequester else null,
                            onClick = {
                                syncMemory(focusIdx = index)
                                onOpenItem(item)
                            },
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(2f / 3f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Palette.Glass)
                            ) {
                                AsyncImage(
                                    model = item.pic,
                                    contentDescription = item.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                item.rating?.let { rating ->
                                    Box(
                                        Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(6.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color(0xB3000000))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text("%.1f".format(rating), color = Palette.Warm, fontSize = 10.sp)
                                    }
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
                        Text(
                            item.year ?: "",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}
