package com.lagradost.cloudstream3.ui.player

/**
 * 播放器侧的接口与事件类型。
 *
 * 扩展拿到 `IPlayer` 后一般只读 position / duration，或者 seekTo。
 * 我们的播放器是 media3 自己那套，没有实现这个接口 —— 但类型必须在，
 * 否则用到它的扩展连类加载都过不去。
 */

data class SubtitleData(
    val name: String? = null,
    val originalName: String? = null,
    val url: String? = null,
    val language: String? = null,
)

enum class PlayerEventSource {
    User, Sync, Internal, Other,
    // 兼容旧写法
    USER, INTERNAL, OTHER,
}

enum class CSPlayerEvent {
    Play, Pause, Seek, Completed, Buffering, Error,
    // 兼容旧写法
    PLAY, PAUSE, SEEK, COMPLETED, BUFFERING, ERROR,
}

interface IPlayer {
    val isPlaying: Boolean
    val position: Long?
    val duration: Long?
    val currentPreferredSubtitle: SubtitleData?

    fun isActive(): Boolean = true

    /** 属性名 isPlaying 的 getter 在字节码里叫 `isPlaying()`，但扩展调的是 `getIsPlaying()`。 */
    fun getIsPlaying(): Boolean = isPlaying
    fun seekTo(position: Long, source: PlayerEventSource) = Unit
    fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) = Unit
    fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean = false
}
