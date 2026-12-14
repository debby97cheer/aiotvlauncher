package com.aiotvlauncher.data.acfun

/** A站（AcFun）视频条目。aid 是 ac 号，cid 是实际视频 id（弹幕/取流按它索引）。 */
data class AcFunVideo(
    val aid: Long,
    val title: String,
    val cover: String = "",
    val author: String = "",
    val authorId: Long = 0,
    val viewCount: Long = 0,
    val danmakuCount: Long = 0,
    val durationMs: Long = 0,
    val channelId: Int = 0,
    val channelName: String = "",
) {
    val shareUrl: String get() = "https://www.acfun.cn/v/ac$aid"
}

/** 分 P。AcFun 的多 P 在详情页 `videoList[]` 里。 */
data class AcFunPage(val cid: Long, val title: String)

/** 一个清晰度档位。qualityType 如 1080p+ / 1080p / 720p。 */
data class AcFunStream(
    val quality: String,
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
    val id: Int = 0,
)

/** 详情 + 可播地址。播放地址来自详情页内嵌的 ksPlayJson（m3u8 直链）。 */
data class AcFunDetail(
    val video: AcFunVideo,
    val desc: String,
    val pages: List<AcFunPage>,
    val streamUrl: String,
    val streams: List<AcFunStream> = emptyList(),
    val likeCount: Long = 0,
    val bananaCount: Long = 0,
    val liked: Boolean = false,
)

/** 播放器中用的弹幕项。 */
data class AcFunDanmaku(
    val timeMs: Long,
    val text: String,
    val color: Int = -1,
    val mode: Int = 1,
    val size: Int = 25,
)

/** 评论。 */
data class AcFunComment(
    val id: Long,
    val floor: Int = 0,
    val user: String = "",
    val avatar: String = "",
    val content: String = "",
    val timeText: String = "",
    val likeCount: Long = 0,
)

/** 分区胶囊。channelId 0 表示全站排行。 */
data class AcFunRegion(val id: Int, val name: String)

object AcFunRegions {
    val ALL = AcFunRegion(0, "全站排行")
    val list = listOf(
        ALL,
        AcFunRegion(1, "动画"),
        AcFunRegion(2, "番剧"),
        AcFunRegion(3, "国创"),
        AcFunRegion(4, "音乐"),
        AcFunRegion(5, "舞蹈"),
        AcFunRegion(6, "游戏"),
        AcFunRegion(7, "知识"),
        AcFunRegion(11, "生活"),
        AcFunRegion(13, "动物圈"),
        AcFunRegion(121, "影视"),
        AcFunRegion(127, "手工绘画"),
    )
}

fun acCount(n: Long): String = when {
    n >= 100_000_000 -> "%.1f亿".format(n / 100_000_000f)
    n >= 10_000 -> "%.1f万".format(n / 10_000f)
    else -> n.toString()
}

fun acDuration(ms: Long): String {
    if (ms <= 0) return ""
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
