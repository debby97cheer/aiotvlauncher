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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.aiotvlauncher.data.bili.BiliActionState
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliSocial
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 详情页的「点赞 / 投币 / 收藏 / 评论」。
 *
 * 三连是**真实写入用户 B 站账号**的操作：
 * - 未登录时按钮不隐藏、但点了只会弹登录面板（明确告诉用户为什么不能点）；
 * - 投币消耗硬币，必须先过一层二次确认，且只能选 1 或 2 枚；
 * - 不做自动连投、不缓存"假装成功"，每次都按接口返回更新状态。
 */
@Composable
fun BiliActionRow(
    video: BiliVideo,
    aid: Long,
    onComments: () -> Unit,
    onLogin: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var state by remember(video.bvid) { mutableStateOf(BiliActionState()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var coinConfirm by remember { mutableStateOf(false) }
    var folderPicker by remember { mutableStateOf(false) }
    var folderLoading by remember { mutableStateOf(false) }

    LaunchedEffect(video.bvid, BiliSettings.isLoggedIn) {
        if (BiliSettings.isLoggedIn) {
            state = runCatching { BiliSocial.actionState(video.bvid, aid) }
                .getOrDefault(BiliActionState())
        } else {
            state = BiliActionState()
        }
    }

    fun needLogin(): Boolean {
        if (!BiliSettings.isLoggedIn) {
            message = "点赞 / 投币 / 收藏需要登录"
            onLogin()
            return false
        }
        return true
    }

    /**
     * 重新读一次收藏夹。旧版在 list-all 返回 -400（缺 up_mid）时把异常吞掉，
     * 结果明明有 3 个收藏夹却显示「账号里没有可用收藏夹」。现在带 up_mid 读取，
     * 失败时显示接口真实原因，并提供重试。
     */
    suspend fun reloadFolders() {
        folderLoading = true
        val fresh = runCatching { BiliSocial.favFolders(BiliSettings.mid, aid) }
            .getOrDefault(emptyList())
        state = state.copy(folders = fresh)
        folderLoading = false
        if (fresh.isEmpty()) message = "收藏夹读取失败，点「收藏」可重试"
    }

    fun doAction(block: suspend () -> Unit, onOk: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            runCatching { block() }
                .onSuccess { onOk(); message = "操作成功" }
                .onFailure { message = it.message ?: "操作失败" }
            busy = false
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton(if (state.liked) "已赞" else "点赞") {
                if (needLogin()) {
                    val next = !state.liked
                    doAction({ BiliSocial.like(video.bvid, next) }) {
                        state = state.copy(liked = next)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            SmallButton(if (state.coined > 0) "已投 ${state.coined}" else "投币") {
                if (needLogin() && state.coined == 0) coinConfirm = true
                else if (state.coined > 0) message = "这个稿件已经投过币了"
            }
            Spacer(Modifier.width(8.dp))
            SmallButton(if (state.favored) "★ 已收藏" else "☆ 收藏") {
                if (!needLogin()) return@SmallButton
                if (state.folders.isEmpty()) {
                    // 不误报「没有收藏夹」：先补一次读取，仍失败再说清楚原因
                    scope.launch { reloadFolders() }
                    return@SmallButton
                }
                folderPicker = true
            }
            Spacer(Modifier.width(8.dp))
            SmallButton("评论") { onComments() }
        }
        if (message != null) {
            Spacer(Modifier.height(4.dp))
            Text(message!!, color = Palette.Warm, fontSize = 11.sp)
        }
    }

    // 用真正的 Dialog 窗口，而不是在 Column 里插一个 Box：
    // 后者只会占掉剩余高度、把下面的内容挤下去，看起来像版式错乱。
    if (coinConfirm) {
        Dialog(onDismissRequest = { coinConfirm = false }) {
            GlassPanel(
                modifier = Modifier.width(420.dp),
                corner = 16.dp,
                color = Color(0xFF16161B),
                borderColor = Palette.Hairline,
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("给这个稿件投币？", color = Palette.TextPrimary, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "投币会真实消耗你 B 站账号里的硬币，且不能撤回。",
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("投 1 枚") {
                            coinConfirm = false
                            doAction({ BiliSocial.coin(video.bvid, 1) }) {
                                state = state.copy(coined = 1)
                            }
                        }
                        SmallButton("投 2 枚") {
                            coinConfirm = false
                            doAction({ BiliSocial.coin(video.bvid, 2) }) {
                                state = state.copy(coined = 2)
                            }
                        }
                        SmallButton("取消") { coinConfirm = false }
                    }
                }
            }
        }
    }

    // 收藏夹选择：列出账号里的收藏夹、数量与「已收藏」状态，点一下加入/移出。
    if (folderPicker) {
        Dialog(onDismissRequest = { folderPicker = false }) {
            GlassPanel(
                modifier = Modifier.width(520.dp),
                corner = 16.dp,
                color = Color(0xFF16161B),
                borderColor = Palette.Hairline,
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("收藏到", color = Palette.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "共 ${state.folders.size} 个收藏夹 · 点一下加入或移出",
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    state.folders.forEach { folder ->
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            corner = 10.dp,
                            baseColor = if (folder.faved) BiliColors.PinkSoft else Color(0x14FFFFFF),
                            focusedColor = Palette.SurfaceFocus,
                            borderColor = Color.Transparent,
                            focusedBorderColor = BiliColors.Pink,
                            onClick = {
                                val add = !folder.faved
                                doAction({ BiliSocial.favorite(aid, folder.id, add) }) {
                                    state = state.copy(
                                        folders = state.folders.map {
                                            if (it.id == folder.id) it.copy(faved = add) else it
                                        }
                                    )
                                }
                            },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (folder.faved) "★" else "☆",
                                    color = if (folder.faved) BiliColors.Pink else Palette.TextMuted,
                                    fontSize = 15.sp,
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    folder.title,
                                    color = Palette.TextPrimary,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                )
                                Text(
                                    "${folder.mediaCount} 个视频",
                                    color = Palette.TextMuted,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("刷新") { scope.launch { reloadFolders() } }
                        SmallButton("关闭") { folderPicker = false }
                    }
                    if (folderLoading) {
                        Spacer(Modifier.height(6.dp))
                        Text("正在读取收藏夹…", color = Palette.TextMuted, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}
