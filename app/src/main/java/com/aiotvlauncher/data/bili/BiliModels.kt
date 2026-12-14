package com.aiotvlauncher.data.bili

/**
 * B 站模块的数据模型。
 *
 * 参考的第三方开源客户端（PiliPala / biliyou / BiliYou / BilibiliTV）都把
 * "稿件"抽象成 bvid + cid 两级：bvid 是稿件、cid 是分 P/视频流。
 * 我们的列表只用 bvid，点进详情再取 pages[]，避免列表页就为每个稿件打详情接口。
 */
data class BiliVideo(
    val bvid: String,
    /** 稿件 avid：评论区 / 收藏接口用 oid=aid，不能用 bvid。 */
    val aid: Long = 0,
    val title: String,
    val cover: String?,
    val up: String? = null,
    val face: String? = null,
    /** 时长（秒）。列表里用作封面右下角标。 */
    val durationSec: Long = 0,
    val views: Long = 0,
    val danmaku: Long = 0,
    val likes: Long = 0,
    val desc: String? = null,
    val pubDate: Long = 0,
    val region: String? = null,
    /** 列表接口偶尔会带上 cid，有就能省一次详情请求。 */
    val cid: Long = 0,
    /** BiliSail 推荐理由或状态标签（如 "万点赞" / "已关注"）。 */
    val rcmdReason: String? = null,
    /** PGC / 番剧 / 电影跳转季 id（>0 时直接解析 PGC 分集）。 */
    val seasonId: Long = 0L,
    /** 直播间 room_id（>0 时走直播流起播）。 */
    val liveRoomId: Long = 0L,
    /** 历史记录观看进度（0..1，-1 表示已看完）。 */
    val watchProgress: Float = 0f,
)

/** 稿件详情（含分 P）。 */
data class BiliDetail(
    val video: BiliVideo,
    val cid: Long,
    val desc: String?,
    val pages: List<BiliPage>,
)

/** 一个分 P。 */
data class BiliPage(
    val cid: Long,
    val number: Int,
    val title: String,
    val durationSec: Long,
)

/** 顶部导航项：推荐/排行榜是特殊项，其余是官方分区。 */
data class BiliRegion(
    val id: Int,
    val name: String,
    /** true = 排行榜；false = 分区最新投稿。 */
    val ranking: Boolean = false,
) {
    val key: String get() = if (ranking) "rank:$id" else "region:$id"
}

object BiliRegions {
    /** 推荐（热门视频）单独一个固定项，不参与用户显隐配置。 */
    const val POPULAR_ID = -1

    val recommended: List<BiliRegion> = listOf(
        BiliRegion(0, "全站排行", ranking = true),
        BiliRegion(1, "动画"),
        BiliRegion(3, "音乐"),
        BiliRegion(4, "游戏"),
        BiliRegion(36, "知识"),
        BiliRegion(188, "数码"),
        BiliRegion(5, "娱乐"),
        BiliRegion(181, "影视"),
        BiliRegion(177, "纪录片"),
        BiliRegion(23, "电影"),
        BiliRegion(11, "电视剧"),
        BiliRegion(129, "舞蹈"),
        BiliRegion(119, "鬼畜"),
        BiliRegion(124, "运动"),
        BiliRegion(160, "生活"),
        BiliRegion(211, "美食"),
    )

    fun byKey(key: String): BiliRegion? = recommended.firstOrNull { it.key == key }
}

/**
 * 清晰度档位（qn）。
 *
 * 不登录时 B 站通常只给 360P/480P/720P（取决于稿件），
 * 1080P+ 需要 SESSDATA。这里只是"请求档位"，实际返回什么由 accept_quality 决定，
 * 所以设置里明确写了"以接口实际返回为准"，不假装选了 1080P 就能看 1080P。
 */
enum class BiliQuality(val label: String, val qn: Int) {
    Q360("流畅 360P", 16),
    Q480("清晰 480P", 32),
    Q720("高清 720P", 64),
    Q1080("高清 1080P（需登录）", 80),
    Q720_60("高清 720P60", 74),
    Q1080_PLUS("1080P+ 高码率（需大会员）", 112),
    Q1080_60("1080P60 高码率（需大会员）", 116),
    Q4K("4K 超清（需大会员）", 120),
    Q_DOLBY("杜比视界（需大会员/设备支持）", 125),
    Q8K("8K（需大会员/设备支持）", 126),
    ;

    companion object {
        fun of(qn: Int): BiliQuality = entries.firstOrNull { it.qn == qn } ?: Q720
    }
}

/** 数字缩写：B 站的播放量/弹幕数不格式化会溢出卡片。 */
fun formatCount(n: Long): String = when {
    n >= 100_000_000 -> "%.1f亿".format(n / 100_000_000.0)
    n >= 10_000 -> "%.1f万".format(n / 10_000.0)
    else -> n.toString()
}

/** 秒 → mm:ss 或 h:mm:ss。搜索接口给的是 "419:2" 这种字符串，见 BiliApi 的解析。 */
fun formatBiliDuration(sec: Long): String {
    val s = sec.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val ss = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, ss) else "%d:%02d".format(m, ss)
}
