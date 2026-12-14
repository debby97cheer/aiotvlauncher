package com.aiotvlauncher.feature.bili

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.bili.BiliReply
import com.aiotvlauncher.data.bili.BiliSocial
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 评论区浮层。
 *
 * 评论接口 `x/v2/reply` 是公开可读的，**不登录也能看**；
 * 电视上不做输入键盘（发评论需要登录 + 风控），所以这里只做浏览：
 * 热评/最新切换、翻页、楼中楼预览。如实说明，不摆一个点了没反应的输入框。
 */
@Composable
fun BiliCommentsPanel(
    aid: Long,
    title: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var sort by remember { mutableIntStateOf(2) } // 2 热评 / 0 最新
    var page by remember { mutableIntStateOf(1) }
    var replies by remember { mutableStateOf<List<BiliReply>>(emptyList()) }
    var total by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun load(target: Int) {
        loading = true
        error = null
        scope.launch {
            runCatching { BiliSocial.replies(aid, target, sort) }
                .onSuccess { (list, count) ->
                    replies = list
                    total = count
                    if (list.isEmpty() && target == 1) error = "这个稿件暂时没有评论"
                }
                .onFailure { error = "评论加载失败：${it.message ?: "网络错误"}" }
            loading = false
        }
    }

    LaunchedEffect(aid, sort, page) { load(page) }

    // 面板自己吃掉返回键：它是覆盖在详情页上的一层，返回只该关这一层。
    // 之前没人接这个键，事件冒泡到页面级的「返回首页」，于是关评论 = 退出视频页。
    androidx.activity.compose.BackHandler { onDismiss() }

    Box(
        Modifier.fillMaxSize().background(Color(0xDD000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxSize().padding(48.dp),
            corner = 18.dp,
            color = Color(0xFF141418),
            borderColor = Palette.Hairline,
        ) {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("评论", color = Palette.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        title,
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    SmallButton(if (sort == 2) "按热度 ↓" else "按时间 ↓") {
                        sort = if (sort == 2) 0 else 2
                        page = 1
                    }
                    Spacer(Modifier.width(8.dp))
                    SmallButton("关闭", onClick = onDismiss)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "共 $total 条 · 第 $page 页 · 评论为公开接口，无需登录即可浏览",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(10.dp))

                when {
                    loading && replies.isEmpty() -> BiliHint("正在加载评论…")
                    error != null && replies.isEmpty() -> BiliHint(error!!)
                    else -> LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(replies, key = { it.id }) { r -> BiliReplyRow(r) }
                        item {
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                if (page > 1) {
                                    SmallButton("上一页") { page -= 1 }
                                    Spacer(Modifier.width(10.dp))
                                }
                                if (replies.size >= 20) {
                                    SmallButton("下一页") { page += 1 }
                                } else {
                                    Text("没有更多了", color = Palette.TextMuted, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BiliReplyRow(r: BiliReply, nested: Boolean = false) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (nested) Color(0x08FFFFFF) else Color(0x12FFFFFF))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        if (!nested) {
            if (!r.avatar.isNullOrBlank()) {
                AsyncImage(
                    model = r.avatar,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(34.dp).clip(CircleShape),
                )
            } else {
                Box(Modifier.size(34.dp).clip(CircleShape).background(BiliColors.PinkSoft))
            }
            Spacer(Modifier.width(10.dp))
        } else {
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    r.uname,
                    color = if (nested) Palette.TextSecondary else BiliColors.Pink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.width(10.dp))
                Text("赞 ${r.likes}", color = Palette.TextMuted, fontSize = 10.sp)
                if (r.replyCount > 0) {
                    Spacer(Modifier.width(10.dp))
                    Text("${r.replyCount} 条回复", color = Palette.TextMuted, fontSize = 10.sp)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                r.content,
                color = Palette.TextPrimary,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            if (!nested) r.sub.forEach { sub -> BiliReplyRow(sub, nested = true) }
        }
    }
}
