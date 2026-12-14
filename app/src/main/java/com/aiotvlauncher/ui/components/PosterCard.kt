package com.aiotvlauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.ui.theme.Palette

/**
 * 各内容种类的封面比例。
 *
 * - 影视/短剧/小说/漫画 都用竖版（短剧偏 3:4，其余 2:3）
 * - 音乐是方形专辑封面
 * - B站封面是 16:9 横版
 */
private fun MediaKind.aspect(): Float = when (this) {
    MediaKind.MUSIC -> 1f
    MediaKind.BILI -> 16f / 9f
    MediaKind.DRAMA -> 3f / 4f
    else -> 2f / 3f
}

/**
 * 该种类在网格里更适合几列。影视 7 列，阅读类封面更大用 6 列，B站横版用 4 列。
 *
 * 5.7.14 起按屏宽分档：**电视沿用原列数**（一屏铺满、颗粒细），
 * 手机竖屏（<600dp）收到 2–3 列 —— 360dp 宽度下再排 7 列，每张封面只剩 40dp，
 * 标题一个汉字都放不下，触摸热区也远远不够。
 *
 * 这也是本轮"手机适配"里杠杆最大的一处：首页横轨之外的
 * 分类页 / 搜索页 / 收藏页 / 短剧页 / 阅读页 / 扩展浏览页都共用这个函数取列数，
 * 改这一处，所有海报墙一起生效，不需要逐页改 `GridCells.Fixed`。
 */
@Composable
fun MediaKind.gridColumns(): Int {
    val compact = com.aiotvlauncher.ui.theme.Metrics.compact()
    return when (this) {
        MediaKind.BILI -> if (compact) 2 else 4
        MediaKind.MUSIC -> if (compact) 3 else 6
        MediaKind.NOVEL, MediaKind.COMIC -> if (compact) 3 else 6
        MediaKind.DRAMA -> if (compact) 3 else 5
        else -> if (compact) 3 else 7
    }
}

/**
 * 海报卡片：封面 + 评分角标 + 标题 + 副标题。
 * 首页横轨、分类网格、搜索结果共用一套，尺寸由外部 width 决定。
 *
 * v1.4 起支持 [kind]：不同种类封面比例不同（音乐方形、B站横版、短剧 3:4），
 * 这样同一套浏览页能同时服务影视/短剧/音乐/小说/漫画/B站。
 */
@Composable
fun PosterCard(
    item: CmsApi.Item,
    modifier: Modifier = Modifier,
    width: Int = 128,
    subtitle: String? = null,
    badge: String? = null,
    kind: MediaKind = MediaKind.VIDEO,
    /** 已在「我的收藏」里：右上角星标点亮。 */
    favorited: Boolean = false,
    /** 非 null 才允许收藏：长按 OK 切换，右上角同时出现星标。 */
    onToggleFavorite: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    CoverCard(
        title = item.name,
        cover = item.pic,
        ratingText = item.rating?.let { "%.1f".format(it) },
        badge = badge,
        subtitle = subtitle ?: item.year,
        kind = kind,
        width = width,
        modifier = modifier,
        favorited = favorited,
        onToggleFavorite = onToggleFavorite,
        onClick = onClick,
    )
}

/** 外部片源条目同样复用一套卡片。 */
@Composable
fun PosterCard(
    entry: ProviderEntry,
    modifier: Modifier = Modifier,
    width: Int = 128,
    subtitle: String? = null,
    badge: String? = null,
    favorited: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    CoverCard(
        title = entry.title,
        cover = entry.poster,
        ratingText = entry.rating?.let { "%.1f".format(it) },
        badge = badge ?: entry.chapterCount?.let { "$it 章" },
        subtitle = subtitle ?: entry.author ?: entry.subtitle ?: entry.year,
        kind = entry.kind,
        width = width,
        modifier = modifier,
        favorited = favorited,
        onToggleFavorite = onToggleFavorite,
        onClick = onClick,
    )
}

@Composable
private fun CoverCard(
    title: String,
    cover: String?,
    /** 已格式化的评分文本；null 不显示角标。 */
    ratingText: String?,
    badge: String?,
    subtitle: String?,
    kind: MediaKind,
    width: Int,
    modifier: Modifier = Modifier,
    favorited: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(modifier.width(width.dp)) {
        FocusableTile(
            modifier = Modifier.fillMaxWidth(),
            corner = 10.dp,
            focusedScale = 1.07f,
            baseColor = Color.Transparent,
            focusedColor = Color.Transparent,
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusRing,
            onClick = onClick,
            // 长按 OK = 收藏/取消收藏。电视上没有右键菜单的入口，
            // 长按是唯一不打扰「点开看详情」的手势（与桌面长按应用管理一致）。
            onLongClick = onToggleFavorite,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(kind.aspect())
                    .background(Palette.Glass)
            ) {
                if (cover != null) {
                    AsyncImage(
                        model = cover,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    // 无封面时显示首字，避免大片空白方块
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            title.take(1),
                            color = Palette.TextMuted,
                            fontSize = 22.sp,
                        )
                    }
                }
                ratingText?.let { r ->
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(r, color = Palette.Warm, fontSize = 10.sp)
                    }
                }
                badge?.let {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(it, color = Palette.TextSecondary, fontSize = 9.sp, maxLines = 1)
                    }
                }
                // 收藏星标：只有在「能收藏」的卡片上出现，避免详情页海报也挂个看不懂的符号。
                // 空心 ☆ 表示可收藏但未收藏，实心 ★ 表示已在「我的收藏」里。
                if (onToggleFavorite != null) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 1.dp)
                    ) {
                        Text(
                            if (favorited) "★" else "☆",
                            color = if (favorited) Palette.Warm else Palette.TextSecondary,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            title,
            color = Palette.TextPrimary,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle ?: "",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 最通用的重载：直接给字段，不依赖 CmsApi.Item / ProviderEntry。
 *
 * 新模块（短剧/音乐/小说/漫画）的数据模型各不相同，为了画一张卡就把它们都转成
 * CmsApi.Item 属于自找麻烦。这个重载让调用方只关心「我要显示什么」。
 */
@Composable
fun PosterCard(
    title: String,
    cover: String?,
    modifier: Modifier = Modifier,
    width: Int = 128,
    subtitle: String? = null,
    badge: String? = null,
    /** 评分文字（已格式化好，如 "7.4"）；null 不显示角标。 */
    ratingText: String? = null,
    kind: MediaKind = MediaKind.VIDEO,
    favorited: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    CoverCard(
        title = title,
        cover = cover,
        ratingText = ratingText,
        badge = badge,
        subtitle = subtitle,
        kind = kind,
        width = width,
        modifier = modifier,
        favorited = favorited,
        onToggleFavorite = onToggleFavorite,
        onClick = onClick,
    )
}
