package com.aiotvlauncher.feature.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.NeteaseAuth
import com.aiotvlauncher.data.music.NeteaseStore
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.theme.Palette

/**
 * 音乐 Tab 的「网易云」分区：扫码登录 + 「我喜欢的音乐」（红心）歌单同步。
 *
 * 未登录：只显示登录入口，不发任何需要登录态的请求。
 * 已登录：拉一次用户歌单列表拿到红心歌单 id，再拉曲目；点歌直接交给全局播放队列，
 * 取流时走登录态 weapi（更高音质），失败自动回退公开外链。
 */
@Composable
fun NeteasePage(
    onPlay: (List<MusicTrack>, Int) -> Unit,
    onLogin: () -> Unit,
) {
    var tracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(NeteaseStore.isLoggedIn, reload) {
        if (!NeteaseStore.isLoggedIn) {
            tracks = emptyList()
            error = null
            return@LaunchedEffect
        }
        loading = true
        error = null
        runCatching { NeteaseAuth.likedTracks() }
            .onSuccess {
                tracks = it
                if (it.isEmpty()) error = "红心歌单是空的，或歌单接口暂时不可用"
            }
            .onFailure { error = "同步失败：${it.message ?: "网络错误"}" }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("网易云", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(12.dp))
            Text(
                if (NeteaseStore.isLoggedIn) {
                    "${NeteaseStore.nickname.ifBlank { "已登录" }}" +
                        if (NeteaseStore.vipType > 0) " · 黑胶 VIP" else ""
                } else "未登录",
                color = if (NeteaseStore.isLoggedIn) Palette.Accent else Palette.TextMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.weight(1f))
            if (NeteaseStore.isLoggedIn) {
                SmallButton("刷新红心") { reload++ }
                Spacer(Modifier.width(8.dp))
                SmallButton("切换账号") {
                    NeteaseStore.logout()
                    onLogin()
                }
            } else {
                SmallButton("扫码登录", onClick = onLogin)
            }
        }
        Spacer(Modifier.height(6.dp))
        MusicCaption(
            if (NeteaseStore.isLoggedIn)
                "已同步「我喜欢的音乐」${tracks.size} 首 · 登录态可提高取流音质"
            else
                "扫码登录后同步红心收藏。凭证只保存在本机，可随时退出登录。"
        )
        Spacer(Modifier.height(10.dp))

        when {
            !NeteaseStore.isLoggedIn -> EmptyHint("登录网易云后可在这里播放「我喜欢的音乐」")
            loading && tracks.isEmpty() -> EmptyHint("正在同步红心歌单…")
            error != null && tracks.isEmpty() -> {
                EmptyHint(error ?: "")
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
                    SmallButton("重试") { reload++ }
                }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader("我喜欢的音乐", "${tracks.size} 首")
                    Spacer(Modifier.weight(1f))
                    SmallButton("▶\uFE0E 播放全部") { if (tracks.isNotEmpty()) onPlay(tracks, 0) }
                }
                Spacer(Modifier.height(6.dp))
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(tracks) { i, t ->
                        TrackRow(
                            track = t,
                            position = i + 1,
                            isCurrent = MusicPlayer.current?.id == t.id,
                            isPlaying = MusicPlayer.playing,
                            isFavorite = MusicLibrary.isFavorite(t.id),
                            onClick = { onPlay(tracks, i) },
                        )
                    }
                }
            }
        }
    }
}
