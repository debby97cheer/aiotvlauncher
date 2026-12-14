package com.aiotvlauncher.data.drama

/**
 * 短剧数据源契约：公开接口（openhongguo）与自定义接口都实现这套。
 *
 * 为什么先抽这一层，而不是直接调 SDK：
 * 用户要求「公开接口做默认，同时保留自定义接口能力，且能切换」。
 * 如果 Provider 里直接写死 SDK 调用，自定义接口就得再复制一份 Provider，
 * 两边的超时/错误处理会各自长歪。抽成接口后：
 * - `OpenHongguoSource`  走 SDK（默认）
 * - `CustomDramaSource`  走用户填的 HTTP 地址 + 参数 + 鉴权
 * - `DramaProvider`      只认 `DramaSource`，切换数据源不动 UI 一行
 *
 * 各方法统一约定：
 * - 抛 `DramaException` 表示可读的失败（网络/鉴权/格式化），调用方直接展示 message
 * - 返回空列表表示「确实没内容」，不代表出错
 */
interface DramaSource {

    /** 设置页展示用。 */
    val label: String

    /** 设置页「测试连接」；成功返回一句可展示的描述。 */
    suspend fun test(): Result<String>

    /** 频道/分类列表（推荐、找剧、漫剧…）。空表示该源没有分类概念。 */
    suspend fun channels(): List<DramaChannel>

    /** 浏览某个频道。 */
    suspend fun browse(channel: DramaChannel, page: Int, cursor: String? = null): DramaPage

    /** 搜索。 */
    suspend fun search(query: String, page: Int, filters: DramaFilters = DramaFilters()): DramaPage

    /** 短剧详情（简介、总集数、演员）。 */
    suspend fun detail(seriesId: String): DramaSeries

    /** 分集列表。 */
    suspend fun episodes(seriesId: String): List<DramaEpisode>

    /**
     * 解析某一集的播放地址。
     * 返回多清晰度；`DramaStream.playable` 为 false 表示加密/受限，照实标注不绕过。
     */
    suspend fun resolve(episodeId: String): List<DramaStream>

    /** 该数据源是否提供自带时间轴弹幕（红果短剧为 true，其余默认 false）。 */
    val supportsDanmaku: Boolean get() = false

    /** 拉取某一集的时间轴弹幕；不支持或暂无弹幕返回空列表。 */
    suspend fun danmaku(
        seriesId: String,
        episodeId: String,
        durationMs: Long = 0L,
    ): List<com.aiotvlauncher.feature.player.DanmakuItem> = emptyList()
}

/** 数据源种类，决定 `DramaProvider` 用哪个实现。 */
enum class DramaSourceKind(val label: String) {
    /** 公开接口（openhongguo SDK，匿名设备，无需配置）。 */
    OPEN_HONGGUO("红果公开接口（默认）"),

    /**
     * 苹果CMS v10 站点。只需填域名——接口路径、字段名、分集格式都是公开规范。
     *
     * 「韩小圈 / 青空 / 鬼片」这类站点没有统一私有 API，但其中不少跑的是苹果CMS，
     * 所以「扩到那类站点」落地成了「把苹果CMS 这套规范做对」，
     * 用户填一个域名就能接一个新站。
     */
    MACCMS("苹果CMS 站点"),

    /** 用户自填 HTTP 接口：地址 / 参数 / 鉴权 / 字段映射全部可配。 */
    CUSTOM("自定义接口"),

    /**
     * 「黄果（HGhub 线路）」：照搬开源项目 HGhub 的信封式接口实现（HuangguoEdgeSource）。
     *
     * 与 CUSTOM 的区别不是配置项多少，而是**协议形态不同**：
     * 它所有业务接口都塞进 `POST /api/edge/request` 一个信封里，
     * 线路（域名）可以在固定线路与发布页镜像之间切换。
     * 这套东西没法用「地址 + 字段映射」描述，所以必须是独立类型。
     */
    EDGE("黄果（HGhub 线路）"),

    /** 黄剧：`huangju.net`/`api.huangju.net`，目录分页 + 在线搜索（HuangjuSource）。 */
    HUANGJU("黄剧"),

    /** 黄豆：`tideember.cc`，目录分页 + VIP 标记过滤（HuangdouSource）。 */
    HUANGDOU("黄豆"),

    /** 蓝果：`languo.ai`，标准 HLS 无需签名（LanguoSource）。 */
    LANGUO("蓝果"),

    /** 黄果 AI：`huangguoai.com` 多镜像（HuangguoAiSource）。 */
    HUANGUO_AI("黄果 AI"),

    /** 黄果剧场：原「黄果视频」，`huangguoai.fit`（HuangguoVideoSource）。 */
    HUANGUO_VIDEO("黄果剧场"),

    /** 黄果旧版：`/api/app/...` AES 私有协议（HuangguoLegacySource）。 */
    HUANGUO_LEGACY("黄果旧版"),

    /** `quange-lab-dist` JS 运行时源模块（QuickJS 驱动，支持在线 SHA-256 热更新）。 */
    QUANGE_JS("真果鉴模块源"),
    ;

    companion object {
        fun of(raw: String?): DramaSourceKind =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OPEN_HONGGUO
    }
}

/**
 * 自定义接口的字段映射规则。
 *
 * 用户填的接口返回格式千差万别，硬编码某个字段名必然不适配。
 * 这里允许把「响应里的 JSON 路径」写成点号表达式（`data.list` / `result.items`），
 * 不填就用内置的一组常见字段名兜底（见 `CustomDramaSource`）。
 */
data class DramaFieldMap(
    /** 列表所在路径，空表示根就是数组。 */
    val listPath: String = "",
    val id: String = "id",
    val title: String = "title",
    val cover: String = "cover",
    val description: String = "description",
    val episodeCount: String = "episode_count",
    val author: String = "author",
    val category: String = "category",
    /** 分集列表所在路径。 */
    val episodeListPath: String = "",
    val episodeId: String = "id",
    val episodeTitle: String = "title",
    val episodeNumber: String = "number",
    /** 播放地址列表路径。 */
    val streamListPath: String = "",
    val streamUrl: String = "url",
    val streamQuality: String = "quality",
)

/** 一个频道/分类。 */
data class DramaChannel(
    val id: String,
    val name: String,
    /** 传给自定义接口的频道参数值；公开接口用不到。 */
    val param: String? = null,
)

/** 一页结果。`cursor` 给游标式接口用，页码式接口留空。 */
data class DramaPage(
    val items: List<DramaSummary>,
    val hasMore: Boolean = false,
    val cursor: String? = null,
    /** 页码式接口在「还有更多」但不知道总数时给个估算，避免 UI 无限翻。 */
    val total: Int? = null,
)

/** 列表里的短剧摘要。 */
data class DramaSummary(
    val id: String,
    val title: String,
    val cover: String? = null,
    val description: String? = null,
    val episodeCount: Int? = null,
    val author: String? = null,
    val category: String? = null,
    /** 来源标识，落库时区分。 */
    val sourceKey: String = "",
)

/** 详情。 */
data class DramaSeries(
    val id: String,
    val title: String,
    val cover: String? = null,
    val description: String? = null,
    val episodeCount: Int = 0,
    val author: String? = null,
    val category: String? = null,
    val status: String? = null,
    val sourceKey: String = "",
)

/** 分集。 */
data class DramaEpisode(
    val id: String,
    val seriesId: String,
    val number: Int,
    val title: String,
    /** false = 锁定/付费/下架，UI 上标灰并跳过，不做绕过。 */
    val playable: Boolean = true,
    val cover: String? = null,
    /** 本集时长（毫秒），0 表示未知；红果弹幕分页接口用它避免翻到片尾空窗。 */
    val durationMs: Long = 0L,
)

/** 一条播放地址。 */
data class DramaStream(
    val quality: String,
    val url: String,
    val codec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Long = 0,
    val hls: Boolean = false,
    /** 加密分集：地址本身可用，但需要内容密钥才能解码。 */
    val protected: Boolean = false,
    /**
     * CENC 内容密钥（hex，32 字符 = 16 字节）。
     *
     * 有它就能用 ClearKey DRM 会话让 ExoPlayer 直接解码 cenc-aes-ctr 内容；
     * 没有就只能靠播放器自己协商（多数情况会失败）。
     *
     * 这里只做「把源方给的密钥交给系统播放器」这一件事，不实现任何破解逻辑。
     */
    val drmKeyHex: String? = null,
    val note: String? = null,
    /**
     * 取流必须带的请求头。
     *
     * 有些站（CloudFront 签名、防盗链）先调 `/play` 拿地址，**同时下发 Cookie**，
     * 再去请求 m3u8/ts 才能过鉴权。播放器要拿到这份 header 才能起播，
     * 否则就是 403 MissingKey。
     */
    val headers: Map<String, String> = emptyMap(),
) {
    /**
     * 是否值得尝试播放。
     *
     * 注意：**不再因为 protected 就返回 false**。
     * 之前那版把 `!protected` 写进 playable，结果红果所有清晰度都标了加密，
     * 于是「全部不可播」→ 选择器里点了没反应（真实 bug，已修）。
     * 现在只要地址是 http(s) 就允许尝试，能播不能播由播放器给结论。
     */
    val playable: Boolean get() = url.startsWith("http", ignoreCase = true)
}

/** 搜索筛选（真人剧 / 漫剧等）。 */
data class DramaFilters(
    val contentType: String? = null,
    val category: String? = null,
)

/**
 * 数据源层的统一异常。
 *
 * 为什么要自己包一层：SDK 的 `OpenhongguoException` 有十几个错误码，
 * 自定义接口的失败形态更是五花八门。UI 只需要「能不能重试 + 给用户看什么」，
 * 所以统一收敛成这三类。
 */
class DramaException(
    message: String,
    /** 可重试：网络抖动、限流。UI 上给「重试」，不提示用户改配置。 */
    val retryable: Boolean = false,
    /** 配置类错误：地址/鉴权不对。UI 上直接引导去设置页。 */
    val configError: Boolean = false,
    /**
     * 历史字段：早期表示「匿名设备被限流，值得换设备再试」。
     *
     * 播放已改为凭证驱动（无凭证不发请求、被拒即作废凭证并提示登录），
     * **换设备重试逻辑已全部移除**，所以现在不会再有调用方把它置为 true。
     * 保留字段只为兼容旧的构造调用与数据解析，不参与任何分支判断。
     */
    val anonymousLimited: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)
