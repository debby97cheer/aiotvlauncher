package com.aiotvlauncher.feature.bili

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.bili.BiliDynamic
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliSocial
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/** 动态页跨路由缓存，进入详情页返回时不清空列表也不回到顶部。 */
class BiliDynamicStateHolder {
    var items by mutableStateOf<List<BiliDynamic>>(emptyList())
    var offset by mutableStateOf<String?>(null)
    var hasMore by mutableStateOf(false)
    var loaded by mutableStateOf(false)
}

/**
 * 「我的动态」：登录后拉 `feed/all`，把视频动态和纯文字动态统一成一张卡片。
 *
 * 这个接口未登录直接返回 -101，所以未登录时不做无谓请求，显示一句明确的提示
 * 和「扫码登录」入口，而不是空白页或一堆报错。
 */
@Composable
fun BiliDynamicPage(
    onBack: () -> Unit,
    onOpenVideo: (BiliVideo, String) -> Unit,
    onLogin: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
    stateHolder: BiliDynamicStateHolder = remember { BiliDynamicStateHolder() },
    restoreFocusKey: String? = null,
    restoreFocusTick: Int = 0,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    val anchorFocus = remember { FocusRequester() }

    fun load(more: Boolean = false) {
        if (loading) return
        loading = true
        error = null
        scope.launch {
            runCatching { BiliSocial.dynamicFeed(if (more) stateHolder.offset else null) }
                .onSuccess { p ->
                    stateHolder.items = if (more) (stateHolder.items + p.items).distinctBy { it.id } else p.items
                    stateHolder.offset = p.offset
                    stateHolder.hasMore = p.hasMore
                    stateHolder.loaded = true
                    if (p.items.isEmpty() && !more) error = "暂时没有新动态"
                }
                .onFailure { error = it.message ?: "动态加载失败" }
            loading = false
        }
    }

    LaunchedEffect(BiliSettings.isLoggedIn, reload) {
        if (!BiliSettings.isLoggedIn) {
            stateHolder.items = emptyList()
            stateHolder.offset = null
            stateHolder.hasMore = false
            stateHolder.loaded = false
            error = null
            return@LaunchedEffect
        }
        if (reload > 0 || !stateHolder.loaded) {
            if (reload > 0) {
                stateHolder.items = emptyList()
                stateHolder.offset = null
                stateHolder.hasMore = false
                runCatching { listState.scrollToItem(0) }
            }
            load()
        }
    }

    val items = stateHolder.items
    val hasMore = stateHolder.hasMore
    RestoreListItemFocus(
        listState = listState,
        keys = items.map { it.id },
        targetKey = restoreFocusKey,
        tick = restoreFocusTick,
        focusRequester = anchorFocus,
    )

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("‹ 返回") { onBack() }
            Spacer(Modifier.width(12.dp))
            Text("我的动态", color = Palette.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            SmallButton(if (loading) "刷新中…" else "刷新") { reload++ }
        }
        Spacer(Modifier.height(10.dp))

        if (!BiliSettings.isLoggedIn) {
            BiliHint("动态需要登录 B 站账号")
            Row(horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                SmallButton("扫码登录") { onLogin() }
            }
            return@Column
        }

        when {
            loading && items.isEmpty() -> BiliHint("正在加载动态…")
            error != null && items.isEmpty() -> {
                BiliHint(error!!)
                Row(horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                    SmallButton("重试") { reload++ }
                }
            }
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.id }) { d ->
                    BiliDynamicCard(
                        d = d,
                        focusRequester = if (d.id == restoreFocusKey) anchorFocus else null,
                        onOpenVideo = { video -> onOpenVideo(video, d.id) },
                    )
                }
                if (hasMore) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), Alignment.Center) {
                            SmallButton("加载更多") { load(more = true) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BiliDynamicCard(
    d: BiliDynamic,
    focusRequester: FocusRequester? = null,
    onOpenVideo: (BiliVideo) -> Unit,
) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 12.dp,
        baseColor = Color(0x0DFFFFFF),
        focusedColor = Palette.SurfaceFocus,
        borderColor = Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = { d.video?.let(onOpenVideo) },
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp)) {
            if (!d.face.isNullOrBlank()) {
                AsyncImage(
                    model = d.face,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(38.dp).clip(CircleShape),
                )
            } else {
                Box(Modifier.size(38.dp).clip(CircleShape).background(BiliColors.PinkSoft))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.author, color = BiliColors.Pink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                if (d.text.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        d.text,
                        color = Palette.TextPrimary,
                        fontSize = 13.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 18.sp,
                    )
                }
                d.video?.let { v ->
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x14FFFFFF))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .width(150.dp)
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(BiliColors.CoverShade)
                        ) {
                            if (!v.cover.isNullOrBlank()) {
                                AsyncImage(
                                    model = v.cover,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            v.title,
                            color = Palette.TextSecondary,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
