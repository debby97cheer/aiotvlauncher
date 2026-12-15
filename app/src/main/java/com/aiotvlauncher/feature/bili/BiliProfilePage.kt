package com.aiotvlauncher.feature.bili

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import com.aiotvlauncher.data.bili.BiliFavFolder
import com.aiotvlauncher.data.bili.BiliProfile
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliSocial
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.bili.formatCount
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 个人空间主页。
 *
 * 顶栏点昵称进来（已登录时），不再重复弹扫码二维码。
 * 资料走 `x/web-interface/card` + `x/relation/stat` + `x/space/upstat`，
 * 任一接口失败都不影响其它字段；收藏夹直接从 `v3/fav/folder/created/list` 读。
 */
@Composable
fun BiliProfilePage(
    onBack: () -> Unit,
    onFavorites: (Long, String) -> Unit,
    onDynamic: () -> Unit,
    onSwitchAccount: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var profile by remember { mutableStateOf<BiliProfile?>(null) }
    var folders by remember { mutableStateOf<List<BiliFavFolder>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(BiliSettings.isLoggedIn, reload) {
        if (!BiliSettings.isLoggedIn) {
            loading = false
            error = "未登录"
            return@LaunchedEffect
        }
        loading = true
        error = null
        profile = runCatching { BiliSocial.profile() }.getOrNull()
        folders = runCatching { BiliSocial.favFolders() }.getOrDefault(emptyList())
        if (profile == null) error = "部分资料读取失败，已显示本地缓存的账号信息"
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") { onBack() }
            Spacer(Modifier.width(12.dp))
            Text("个人空间", color = Palette.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            SmallButton("我的动态", onClick = onDynamic)
            Spacer(Modifier.width(8.dp))
            SmallButton("切换账号") {
                BiliSettings.logout()
                onSwitchAccount()
            }
        }
        Spacer(Modifier.height(14.dp))

        if (!BiliSettings.isLoggedIn) {
            BiliHint("登录后才能查看个人空间")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                SmallButton("扫码登录", onClick = onSwitchAccount)
            }
            return@Column
        }

        val p = profile
        Row(Modifier.fillMaxWidth()) {
            // ── 头像 ──
            if (!p?.face.isNullOrBlank()) {
                AsyncImage(
                    model = p.face,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(88.dp).clip(CircleShape).background(BiliColors.CoverShade),
                )
            } else {
                Box(Modifier.size(88.dp).clip(CircleShape).background(BiliColors.PinkSoft))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        p?.name ?: BiliSettings.uname,
                        color = Palette.TextPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (p?.vip == true) {
                        Spacer(Modifier.width(8.dp))
                        Text("大会员", color = BiliColors.Pink, fontSize = 11.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        if ((p?.level ?: 0) > 0) "LV${p?.level}" else "UID ${BiliSettings.mid}",
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    p?.sign?.take(70)?.ifBlank { "这个人很懒，什么都没写" } ?: "这个人很懒，什么都没写",
                    color = Palette.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 2,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BiliStat("关注 ${formatCount((p?.following ?: 0).toLong())}")
                    BiliStat("粉丝 ${formatCount((p?.follower ?: 0).toLong())}")
                    BiliStat("获赞 ${formatCount((p?.likes ?: 0).toLong())}")
                    BiliStat("播放 ${formatCount((p?.views ?: 0).toLong())}")
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        BiliSectionTitle("我的收藏", "${folders.size} 个收藏夹")
        Spacer(Modifier.height(8.dp))

        when {
            loading -> BiliHint("正在读取账号资料…")
            folders.isEmpty() -> {
                BiliHint(error ?: "暂时读不到收藏夹")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    SmallButton("重新读取") { reload++ }
                }
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 2 else 4),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(folders, key = { it.id }) { f ->
                    FocusableTile(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(96.dp),
                        corner = 12.dp,
                        baseColor = Color(0x0DFFFFFF),
                        focusedColor = Palette.SurfaceFocus,
                        borderColor = Palette.Hairline,
                        focusedBorderColor = BiliColors.Pink,
                        onClick = { onFavorites(f.id, f.title) },
                    ) {
                        Row(Modifier.fillMaxSize().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!f.cover.isNullOrBlank()) {
                                AsyncImage(
                                    model = f.cover,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)),
                                )
                                Spacer(Modifier.width(10.dp))
                            }
                            Column {
                                Text(
                                    f.title,
                                    color = Palette.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text("${f.mediaCount} 个视频", color = Palette.TextMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 收藏夹跨路由缓存，避免进稿件详情返回后重新加载并跳回顶部。 */
class BiliFavoritesStateHolder {
    var folders by mutableStateOf<List<BiliFavFolder>>(emptyList())
    var selectedFolderId by mutableStateOf(0L)
    var videos by mutableStateOf<List<BiliVideo>>(emptyList())
    var page by mutableIntStateOf(1)
}

/**
 * 收藏夹内容。顶部横向切换收藏夹，下面是与首页一致的 16:9 视频网格，
 * 点卡片直接进稿件详情（可继续播放 / 三连 / 看评论）。
 */
@Composable
fun BiliFavoritesPage(
    folderId: Long,
    title: String,
    onBack: () -> Unit,
    onOpenVideo: (BiliVideo) -> Unit,
    onLogin: () -> Unit,
    gridState: LazyGridState = rememberLazyGridState(),
    stateHolder: BiliFavoritesStateHolder = remember { BiliFavoritesStateHolder() },
    restoreFocusKey: String? = null,
    restoreFocusTick: Int = 0,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val anchorFocus = remember { FocusRequester() }

    fun load(reset: Boolean = true) {
        if (loading) return
        loading = true
        error = null
        val target = if (reset) 1 else stateHolder.page + 1
        scope.launch {
            runCatching { BiliSocial.favMedias(stateHolder.selectedFolderId, target) }
                .onSuccess { list ->
                    stateHolder.videos = if (reset) list else (stateHolder.videos + list).distinctBy { it.bvid }
                    stateHolder.page = if (reset) 1 else target
                    if (list.isEmpty() && reset) error = "这个收藏夹暂时是空的"
                }
                .onFailure { error = it.message ?: "收藏夹读取失败" }
            loading = false
        }
    }

    LaunchedEffect(folderId, BiliSettings.isLoggedIn) {
        if (!BiliSettings.isLoggedIn) return@LaunchedEffect
        if (stateHolder.folders.isEmpty()) {
            stateHolder.folders = runCatching { BiliSocial.favFolders() }.getOrDefault(emptyList())
        }
        val desiredId = when {
            folderId > 0L -> folderId
            stateHolder.selectedFolderId > 0L -> stateHolder.selectedFolderId
            else -> stateHolder.folders.firstOrNull()?.id ?: 0L
        }
        val switchedFolder = desiredId != stateHolder.selectedFolderId
        if (switchedFolder) {
            stateHolder.selectedFolderId = desiredId
            stateHolder.videos = emptyList()
            stateHolder.page = 1
            runCatching { gridState.scrollToItem(0) }
        }
        if (stateHolder.selectedFolderId > 0L) {
            if (switchedFolder || stateHolder.videos.isEmpty()) load(reset = true)
        } else {
            error = "账号里还没有收藏夹"
        }
    }

    val folders = stateHolder.folders
    val selected = stateHolder.selectedFolderId
    val videos = stateHolder.videos

    RestoreGridItemFocus(
        gridState = gridState,
        keys = videos.map { it.bvid },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") { onBack() }
            Spacer(Modifier.width(12.dp))
            Text(
                folders.firstOrNull { it.id == selected }?.title ?: title,
                color = Palette.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            SmallButton(if (loading) "读取中…" else "刷新") {
                scope.launch { runCatching { gridState.scrollToItem(0) } }
                load(reset = true)
            }
        }
        Spacer(Modifier.height(8.dp))

        if (!BiliSettings.isLoggedIn) {
            BiliHint("登录 B 站后才能查看收藏")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                SmallButton("扫码登录", onClick = onLogin)
            }
            return@Column
        }

        if (folders.size > 1) {
            LazyRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                items(folders, key = { it.id }) { f ->
                    BiliChip(
                        label = "${f.title} (${f.mediaCount})",
                        selected = f.id == selected,
                    ) {
                        if (selected != f.id) {
                            stateHolder.selectedFolderId = f.id
                            stateHolder.videos = emptyList()
                            stateHolder.page = 1
                            error = null
                            scope.launch { runCatching { gridState.scrollToItem(0) } }
                            load(reset = true)
                        }
                    }
                }
            }
        }

        when {
            videos.isEmpty() -> BiliHint(error ?: if (loading) "正在读取收藏…" else "这里还没有内容")
            else -> LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(if (com.aiotvlauncher.ui.theme.Metrics.compact()) 2 else 4),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(videos, key = { it.bvid }) { v ->
                    BiliVideoCard(
                        video = v,
                        focusRequester = if (v.bvid == restoreFocusKey) anchorFocus else null,
                        onClick = { onOpenVideo(v) },
                    )
                }
            }
        }
    }
}
