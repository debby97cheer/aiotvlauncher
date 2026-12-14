package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.PlaybackHub

/**
 * 片源接入的统一模型。
 *
 * README 里写的「SourceProvider → Catalog / Detail / Episode / Stream」在这里落地：
 * 采集站、Stremio、飞牛、直播最终都收敛到同一组类型，UI 只认这层，不关心协议。
 * 后续接 CloudStream / Aniyomi / Mihon / LNReader 扩展时，实现的也是同一个接口。
 *
 * v1.4 起加了 [MediaKind]：同一个接口要同时服务影视、短剧、音乐、小说、漫画、B站。
 * 视频类（影视/短剧/B站）用 `streams()`；阅读类（小说/漫画）另有 [ReaderSource]；
 * 音乐另有 [MusicSource]。这样 UI 的「目录→条目→详情」可以复用，
 * 而「取流 / 取章节 / 取音频」各自走对应的出口。
 */
data class ProviderCatalog(
    val id: String,
    val name: String,
    val type: String = "movie",
    val searchable: Boolean = true,
    /** 这个目录属于哪一类内容；默认 VIDEO 保持既有调用点不变。 */
    val kind: MediaKind = MediaKind.VIDEO,
    /** UI 选中态用的唯一键：Stremio 的 movie/series 目录 id 可能相同（都叫 top）。 */
    val key: String = id,
)

data class ProviderEntry(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val desc: String? = null,
    val rating: Double? = null,
    val year: String? = null,
    val group: String? = null,
    /** Stremio 的 movie / series；飞牛用 movie / show。 */
    val type: String = "movie",
    /** 剧集 id、item_id 之类的透传字段，取流时要用。 */
    val extra: String? = null,
    /** 展开出来的剧集不再是目录项，UI 上不显示海报大图。 */
    val isEpisode: Boolean = false,
    /** 内容种类：决定网格列数、卡片比例、以及「点击后去取流还是去阅读」。 */
    val kind: MediaKind = MediaKind.VIDEO,
    /** 音乐：歌手 / 小说：作者 / 漫画：作者。列表里第二行显示。 */
    val author: String? = null,
    /** 章节数（小说/漫画），列表角标用。 */
    val chapterCount: Int? = null,
)

/** 外挂字幕（Stremio 的 subtitles 资源）。 */
data class ProviderSubtitle(
    val label: String,
    val url: String,
    val lang: String? = null,
)

/** 播放进度上报：飞牛 /play/record 这类「观看记录」接口。 */
data class PlaybackReport(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val itemId: String,
    val episodeId: String? = null,
    val mediaGuid: String? = null,
    val videoGuid: String? = null,
    val audioGuid: String? = null,
    val subtitleGuid: String? = null,
    /** 非空时按飞牛协议拼装 JSON 并实时计算 authx 签名头。 */
    val fnosSignPath: String? = null,
)

data class ProviderStream(
    val name: String,
    val url: String?,
    /** HLS / 直链 / 磁力 / YouTube / 网页 / 未支持 */
    val tag: String,
    val note: String? = null,
    /** 需要带进播放器的请求头，例如飞牛的 token。 */
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<ProviderSubtitle> = emptyList(),
    val report: PlaybackReport? = null,
    /** 服务端记录的断点续播位置（毫秒），如飞牛 /play/info 返回的 ts。 */
    val resumeFromMs: Long = 0L,
    /** 本地继续观看/历史记录用的唯一标识（如 fnos:<guid>）。 */
    val libraryId: String? = null,
) {
    val playable: Boolean get() = url?.startsWith("http", ignoreCase = true) == true
}

interface SourceProvider {
    val key: String
    val label: String

    /** 设置页的「测试连接」。 */
    suspend fun test(): Result<String>

    suspend fun catalogs(): List<ProviderCatalog>

    /** query 非空时走搜索；page 从 1 开始。 */
    suspend fun entries(catalog: ProviderCatalog, page: Int, query: String?): List<ProviderEntry>

    /** 剧集类条目先展开成子条目；返回空表示这是可直接取流的片子。 */
    suspend fun expand(entry: ProviderEntry): List<ProviderEntry> = emptyList()

    suspend fun streams(entry: ProviderEntry): List<ProviderStream>

    /**
     * 列表页为空时的原因诊断（可选）。
     *
     * 只有能解释「为什么空」的来源才实现它：spider 站点会去探一次站点的分类接口，
     * 分出「WAF 拦截 / 域名挂了 / 站点改版 / 真的没内容」四种。
     * 返回 null 表示没有更多信息，界面用通用文案。
     */
    suspend fun diagnose(): String? = null

    /**
     * 这个源的条目是「配置动作」而不是影片（典型：订阅里的「配置中心」，
     * 夸克 / UC / 百度 / 迅雷 / 光鸭 / 天翼 / 123 / 阿里网盘的扫码登录与 Cookie 设置）。
     *
     * 这类 spider 的 `detailContent` **故意返回空字符串**：它只是借这次调用
     * 弹出自己的原生扫码/输入对话框。走播放通道必然报「没有播放地址」，
     * 这正是其他 TVBox 能加账号、本应用不能加账号的根因。
     */
    val isActionPanel: Boolean get() = false

    /**
     * 执行一个配置动作，返回给界面的一句话提示。
     * 只有 [isActionPanel] 为 true 的实现才会被界面调用。
     */
    suspend fun performAction(entry: ProviderEntry): Result<String> =
        Result.failure(UnsupportedOperationException("不是配置面板"))
}

/**
 * 把外部片源的流列表送进现有播放器。
 *
 * 每个流做成一条「线路」、线路里只有一集——播放器的选集浮层顶部正好是线路切换，
 * 失败自动换线路的逻辑也能直接复用，不用为外部源另写一套播放器。
 */
object ProviderPlayback {
    fun open(
        title: String,
        backdrop: String?,
        streams: List<ProviderStream>,
        live: List<LiveChannel> = emptyList(),
        liveIndex: Int = 0,
    ): Int {
        val playable = streams.filter { it.playable }
        if (playable.isEmpty()) return 0
        val lines = playable.map { stream ->
            CmsApi.Line(
                name = stream.name.ifBlank { "线路" },
                episodes = listOf(CmsApi.Episode(name = stream.tag, url = stream.url.orEmpty())),
                headers = stream.headers,
            )
        }
        val first = playable.firstOrNull()
        PlaybackHub.open(
            PlaybackHub.Request(
                title = title,
                overview = null,
                backdrop = backdrop,
                lines = lines,
                lineIndex = 0,
                episodeIndex = 0,
                subtitles = playable.flatMap { it.subtitles }.distinctBy { it.url },
                headers = first?.headers.orEmpty(),
                report = playable.mapNotNull { it.report }.firstOrNull(),
                parseTargets = playable.filter { it.tag == "网页" }
                    .mapNotNull { it.url }.toSet(),
                live = live,
                liveIndex = liveIndex,
                libraryId = playable.firstNotNullOfOrNull { it.libraryId },
                resumeFromMs = first?.resumeFromMs ?: 0L,
            )
        )
        return playable.size
    }
}

// ─────────────────────────────────────────────────────────────────
// 阅读类抽象（小说 / 漫画共用）
// ─────────────────────────────────────────────────────────────────

/** 章节：小说一章，或漫画一话。 */
data class ReaderChapter(
    val id: String,
    val title: String,
    val index: Int = 0,
    /** 小说：这一章的字数；漫画：页数。UI 上用来估阅读时长。 */
    val sizeHint: Int? = null,
    /** 需要登录/购买才能看的章节，照实标注，不做绕过。 */
    val locked: Boolean = false,
    val url: String? = null,
)

/** 一本书/一部漫画的详情。 */
data class ReaderBook(
    val id: String,
    val title: String,
    val author: String? = null,
    val poster: String? = null,
    val desc: String? = null,
    val kind: MediaKind = MediaKind.NOVEL,
    val status: String? = null,
    val wordCount: Long? = null,
    val chapterCount: Int? = null,
    val sourceKey: String? = null,
    val extra: String? = null,
)

/** 小说一章的正文（纯文本，已分段）。 */
data class ReaderContent(
    val chapterId: String,
    val title: String,
    /** 段落列表：保留分段信息，交给排版引擎处理缩进/空行。 */
    val paragraphs: List<String>,
    val nextChapterId: String? = null,
    val prevChapterId: String? = null,
)

/** 漫画一话的图片页。 */
data class ComicPages(
    val chapterId: String,
    val title: String,
    val images: List<String>,
    val nextChapterId: String? = null,
    val prevChapterId: String? = null,
)

/**
 * 阅读源：小说与漫画的统一出口。
 *
 * 与 [SourceProvider] 的区别在于「取到条目之后怎么办」：
 * 视频是 `streams()` 拿播放地址，阅读是 `chapters()` → `content()`/`images()` 拿正文与图页。
 * 目录与条目仍复用 [ProviderCatalog] / [ProviderEntry]，这样书架、搜索、详情页的 UI 不用写两套。
 */
interface ReaderSource {
    val key: String
    val label: String
    val kind: MediaKind

    /**
     * 这个源是否支持站内搜索。
     *
     * 默认 true（苹果CMS 之类有 `wd` 参数的源都能搜）；
     * 本地 TXT、以及站方搜索接口已失效的内置源要显式返回 false ——
     * 全局搜索据此决定"要不要把这个源算进去"，而不是让用户点了才发现没结果。
     */
    val canSearch: Boolean get() = true

    suspend fun test(): Result<String>

    suspend fun catalogs(): List<ProviderCatalog>

    suspend fun entries(catalog: ProviderCatalog, page: Int, query: String?): List<ProviderEntry>

    /** 条目 → 书籍详情（作者、简介、章节数）。 */
    suspend fun detail(entry: ProviderEntry): ReaderBook?

    /** 目录：章节目录。 */
    suspend fun chapters(book: ReaderBook): List<ReaderChapter>

    /** 小说正文；漫画源返回 null。 */
    suspend fun content(chapter: ReaderChapter, book: ReaderBook): ReaderContent? = null

    /** 漫画图页；小说源返回 null。 */
    suspend fun images(chapter: ReaderChapter, book: ReaderBook): ComicPages? = null
}

// ─────────────────────────────────────────────────────────────────
// 音乐抽象
// ─────────────────────────────────────────────────────────────────

/** 一首歌。 */
data class MusicTrack(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    val cover: String? = null,
    /** 播放地址可能有时效，取流时再解析；这里留空表示「需要 resolve」。 */
    val url: String? = null,
    val sourceKey: String? = null,
    val extra: String? = null,
)

/** 歌单 / 专辑。 */
data class MusicCollection(
    val id: String,
    val title: String,
    val cover: String? = null,
    val desc: String? = null,
    val author: String? = null,
    val trackCount: Int? = null,
    val sourceKey: String? = null,
)

/** 歌词行（LRC 解析后）。 */
data class LyricLine(
    val timeMs: Long,
    val text: String,
    /** 翻译行，可能为空。 */
    val translation: String? = null,
)

/** 真实音频流信息：除了播放地址外，B 站等源必须携带 Referer / Cookie 才能通过 CDN 校验。 */
data class ResolvedMusicStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val qualityLabel: String? = null,
)

/**
 * 音乐源：插件（MusicFree 协议）与登录态平台（网易云/QQ）与 B 站音频都实现这个接口。
 *
 * 刻意与 [SourceProvider] 分开：音乐没有「海报网格 + 剧集选集」，
 * 它是「搜歌 → 歌单 → 播放队列」，混在一个接口里会让两边都别扭。
 */
interface MusicSource {
    val key: String
    val label: String
    /** 这个源是否需要登录态（网易云/QQ 为 true，插件源通常 false）。 */
    val needsLogin: Boolean get() = false

    suspend fun test(): Result<String>

    suspend fun search(query: String, page: Int = 1, type: String = "song"): List<MusicTrack>

    suspend fun collections(): List<MusicCollection>

    suspend fun tracks(collection: MusicCollection): List<MusicTrack>

    /** 解析真实播放地址（插件源的 url 常有时效，必须现取）。 */
    suspend fun resolve(track: MusicTrack): String?

    /** 带 HTTP 请求头与音质标签的取流结果，供播放器按源注入 Referer / Cookie。 */
    suspend fun resolveStream(track: MusicTrack): ResolvedMusicStream? =
        resolve(track)?.takeIf { it.isNotBlank() }?.let { ResolvedMusicStream(it) }

    /**
     * 封面地址。很多源（洛雪在线 API 的 search）只给 pic_id 不给 URL，
     * 必须再打一次图片接口才能换出真地址，所以做成可延迟加载：
     * 列表里用文字色块占位，只有"正在播放"才去取一张大图。
     */
    suspend fun cover(track: MusicTrack): String? = track.cover

    suspend fun lyric(track: MusicTrack): List<LyricLine> = emptyList()
}
