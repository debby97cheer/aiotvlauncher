package com.aiotvlauncher.feature.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tmdb.TmdbPerson
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.gridColumns
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * 演职员作品列表页：展示该演员 / 主创参演或执导的全部电影与剧集，
 * 支持按类型筛选与热度/年份排序，点击任意作品直接进入其详情页查看与播放。
 */
@Composable
fun PersonWorksScreen(
    person: CmsApi.Person,
    onBack: () -> Unit,
    onOpenItem: (CmsApi.Item) -> Unit,
) {
    val personKey = "${person.tmdbId ?: 0}:${person.name}"
    var profile by remember(personKey) { mutableStateOf(TmdbPerson.cached(person)) }
    var loading by remember(personKey) { mutableStateOf(profile == null) }
    var error by remember(personKey) { mutableStateOf<String?>(null) }
    var reloadTick by remember(personKey) { mutableIntStateOf(0) }
    var filter by remember(personKey) { mutableStateOf(TmdbPerson.WorkFilter.ALL) }
    var sortMode by remember(personKey) { mutableStateOf(TmdbPerson.SortMode.POPULAR) }
    val backFocus = remember(personKey) { FocusRequester() }
    val firstCardFocus = remember(personKey) { FocusRequester() }
    var initialFocused by remember(personKey) { mutableStateOf(false) }

    LaunchedEffect(personKey, reloadTick) {
        if (reloadTick == 0 && profile != null) {
            loading = false
            return@LaunchedEffect
        }
        if (!Tmdb.hasKey()) {
            loading = false
            error = "未配置 TMDB API Key，无法获取演员作品列表"
            return@LaunchedEffect
        }
        loading = true
        error = null
        runCatching { TmdbPerson.load(person) }
            .onSuccess { loaded ->
                if (loaded != null) {
                    profile = loaded
                } else {
                    error = "未找到「${person.name}」的作品记录"
                }
            }
            .onFailure {
                error = "加载失败：${it.message ?: "请检查网络或 TMDB 通路"}"
            }
        loading = false
    }

    val allWorks = profile?.works.orEmpty()
    val movieCount = remember(allWorks) { allWorks.count { !it.item.isTv } }
    val tvCount = remember(allWorks) { allWorks.count { it.item.isTv } }
    val displayed = remember(allWorks, filter, sortMode) {
        val byType = when (filter) {
            TmdbPerson.WorkFilter.ALL -> allWorks
            TmdbPerson.WorkFilter.MOVIE -> allWorks.filter { !it.item.isTv }
            TmdbPerson.WorkFilter.TV -> allWorks.filter { it.item.isTv }
        }
        TmdbPerson.sortWorks(byType, sortMode)
    }

    LaunchedEffect(loading, displayed.isNotEmpty()) {
        if (!loading && !initialFocused) {
            delay(80)
            val target = if (displayed.isNotEmpty()) firstCardFocus else backFocus
            runCatching { target.requestFocus() }
            initialFocused = true
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = Metrics.pagePad(), vertical = 16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PersonChip("‹ 返回", selected = false, focusRequester = backFocus) { onBack() }
            Spacer(Modifier.width(16.dp))
            Box(
                Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Palette.GlassStrong),
                contentAlignment = Alignment.Center,
            ) {
                val avatarUrl = profile?.avatar ?: person.avatar
                if (avatarUrl != null) {
                    AsyncImage(
                        model = avatarUrl,
                        contentDescription = person.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        person.name.take(1),
                        color = Palette.TextMuted,
                        fontSize = 20.sp,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        profile?.name?.ifBlank { person.name } ?: person.name,
                        color = Palette.TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    profile?.department?.let { dept ->
                        Spacer(Modifier.width(10.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x26FFFFFF))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(dept, color = Palette.TextSecondary, fontSize = 11.sp)
                        }
                    }
                    if (allWorks.isNotEmpty()) {
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "共 ${allWorks.size} 部作品",
                            color = Palette.TextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                val subtitle = if (loading) {
                    "正在加载全部作品…"
                } else {
                    listOfNotNull(
                        profile?.birthday?.takeIf { it.isNotBlank() },
                        profile?.placeOfBirth?.takeIf { it.isNotBlank() },
                        profile?.biography?.replace('\n', ' ')?.trim()?.takeIf { it.isNotBlank() },
                    ).joinToString(" · ").ifBlank {
                        person.role.takeIf { it.isNotBlank() }?.let { "当前角色：$it" }
                            ?: "选择任意作品进入详情查看并播放"
                    }
                }
                Text(
                    subtitle,
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (!loading && allWorks.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PersonChip("全部 (${allWorks.size})", selected = filter == TmdbPerson.WorkFilter.ALL) {
                    filter = TmdbPerson.WorkFilter.ALL
                }
                if (movieCount > 0) {
                    Spacer(Modifier.width(8.dp))
                    PersonChip("电影 ($movieCount)", selected = filter == TmdbPerson.WorkFilter.MOVIE) {
                        filter = TmdbPerson.WorkFilter.MOVIE
                    }
                }
                if (tvCount > 0) {
                    Spacer(Modifier.width(8.dp))
                    PersonChip("剧集 ($tvCount)", selected = filter == TmdbPerson.WorkFilter.TV) {
                        filter = TmdbPerson.WorkFilter.TV
                    }
                }
                Spacer(Modifier.weight(1f))
                PersonChip(
                    if (sortMode == TmdbPerson.SortMode.POPULAR) "排序：按热度" else "排序：按年份",
                    selected = false,
                ) {
                    sortMode = if (sortMode == TmdbPerson.SortMode.POPULAR) {
                        TmdbPerson.SortMode.NEWEST
                    } else {
                        TmdbPerson.SortMode.POPULAR
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "正在加载 ${person.name} 的全部作品…",
                    color = Palette.TextMuted,
                    fontSize = 14.sp,
                )
            }

            error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error!!, color = Palette.TextSecondary, fontSize = 14.sp)
                    Spacer(Modifier.height(16.dp))
                    PersonChip("重新加载", selected = false) { reloadTick++ }
                }
            }

            displayed.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无可展示的影视作品", color = Palette.TextMuted, fontSize = 14.sp)
            }

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(MediaKind.VIDEO.gridColumns()),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                contentPadding = PaddingValues(top = 6.dp, bottom = 28.dp),
            ) {
                itemsIndexed(displayed, key = { idx, c -> "$idx:${c.item.isTv}:${c.item.id}" }) { index, credit ->
                    Column(Modifier.fillMaxWidth()) {
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 10.dp,
                            focusedScale = 1.06f,
                            baseColor = Color.Transparent,
                            focusedColor = Color.Transparent,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            focusRequester = if (index == 0) firstCardFocus else null,
                            onClick = { onOpenItem(credit.item) },
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(2f / 3f)
                                    .background(Palette.Glass)
                            ) {
                                if (credit.item.pic != null) {
                                    AsyncImage(
                                        model = credit.item.pic,
                                        contentDescription = credit.item.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text(
                                            credit.item.name.take(1),
                                            color = Palette.TextMuted,
                                            fontSize = 22.sp,
                                        )
                                    }
                                }
                                val typeBadge = when {
                                    credit.item.isTv -> "剧集"
                                    credit.isCrew -> "导演"
                                    else -> null
                                }
                                typeBadge?.let { badge ->
                                    Box(
                                        Modifier
                                            .align(Alignment.TopStart)
                                            .padding(6.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color(0xB3000000))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(badge, color = Palette.TextSecondary, fontSize = 9.sp, maxLines = 1)
                                    }
                                }
                                credit.item.rating?.let { rating ->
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
                        Spacer(Modifier.height(7.dp))
                        Text(
                            credit.item.name,
                            color = Palette.TextPrimary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val roleText = when {
                            credit.isCrew -> credit.role
                            credit.role.isNotBlank() -> "饰 ${credit.role}"
                            else -> ""
                        }
                        val sub = listOfNotNull(
                            credit.item.year?.takeIf { it.isNotBlank() },
                            roleText.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        if (sub.isNotBlank()) {
                            Text(
                                sub,
                                color = Palette.TextMuted,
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

@Composable
private fun PersonChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 18.dp,
        focusRequester = focusRequester,
        focusedScale = 1.04f,
        baseColor = if (selected) Color(0xFFFFFFFF) else Color(0x1FFFFFFF),
        focusedColor = if (selected) Color(0xFFFFFFFF) else Color(0x3DFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Color(0xFF0A0A0C) else Palette.TextPrimary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}
