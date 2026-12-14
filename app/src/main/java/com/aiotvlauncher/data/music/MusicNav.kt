package com.aiotvlauncher.data.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.providers.MusicTrack

/**
 * 跨 Tab 跳转：全局搜索点中一首歌 → 切到音乐 Tab → 起播并打开全屏播放页。
 *
 * 和 [com.aiotvlauncher.data.reader.ReaderSearchHub] 是同一套「待处理项」模式：
 * 搜索页写、音乐页消费后立刻清空，两边不互相持有引用。
 */
object MusicSearchHub {

    data class Pending(val tracks: List<MusicTrack>, val index: Int)

    var pending by mutableStateOf<Pending?>(null)
        private set

    fun open(tracks: List<MusicTrack>, index: Int) {
        pending = Pending(tracks, index)
    }

    fun consume(): Pending? {
        val value = pending
        pending = null
        return value
    }
}

/**
 * 全屏播放页的显隐。
 *
 * 放在全局而不是 MusicScreen 的局部变量，是因为顶栏由 [com.aiotvlauncher.ui.shell.NextTvApp]
 * 统一控制：播放页打开时要连顶栏一起收起来（真正的沉浸式全屏），
 * 点「✕ 关闭」或按返回才把顶栏放回来。
 */
object MusicPlayerUi {
    var fullscreen by mutableStateOf(false)
}
