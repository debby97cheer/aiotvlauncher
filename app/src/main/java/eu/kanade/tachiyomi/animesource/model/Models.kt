package eu.kanade.tachiyomi.animesource.model

/**
 * Aniyomi / Mihon 扩展的数据模型。
 *
 * 这些类**不是**我们自己用的数据结构，而是扩展字节码直接引用的宿主类型：
 * 名字、属性名、`Companion.create()` 的形态都必须与上游一致，否则扩展一运行就
 * `NoSuchMethodError` / `NoSuchFieldError`。
 * 属性名（`thumbnail_url` / `date_upload` / `episode_number`）是上游的老命名，别改。
 */

/**
 * 上游这两个是**接口**，不是类。
 *
 * 判据来自扩展字节码：解析函数里 `setTitle/getUrl` 走的是 `invoke-interface`，
 * 类型被声明成 class 时 ART 直接抛
 * `IncompatibleClassChangeError: Found class SAnime, but interface was expected`。
 * 所以属性写成接口的 `var`，真正的字段放 `SAnimeImpl`，`SAnime.create()` 造实例。
 */
interface SAnime {
    var url: String
    var title: String
    var artist: String?
    var author: String?
    var description: String?
    var genre: String?

    /** 上游是 Int 常量：0 UNKNOWN / 1 ONGOING / 2 COMPLETED / 3 LICENSED / 4 PUBLISHING_FINISHED … */
    var status: Int

    var thumbnail_url: String?

    var initialized: Boolean

    /** 5.7.19：新版扩展的 `animeDetailsParse` 会写它，见 [AnimeUpdateStrategy]。 */
    var update_strategy: AnimeUpdateStrategy

    fun copyFrom(other: SAnime) {
        url = other.url
        title = other.title
        artist = other.artist
        author = other.author
        description = other.description
        genre = other.genre
        status = other.status
        thumbnail_url = other.thumbnail_url
        update_strategy = other.update_strategy
    }

    fun copyTo(other: SAnime) = other.copyFrom(this)

    companion object {
        /**
         * 状态常量。上游定义在 companion 里，扩展写 `status = SAnime.COMPLETED`，
         * 字节码是直接读 `SAnime.COMPLETED` 静态字段 —— 少一个就 NoSuchFieldError。
         */
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6

        /** 扩展写 `SAnime.create()`。 */
        @JvmStatic
        fun create(): SAnime = SAnimeImpl()
    }
}

class SAnimeImpl : SAnime {
    override var url: String = ""
    override var title: String = ""
    override var artist: String? = null
    override var author: String? = null
    override var description: String? = null
    override var genre: String? = null
    override var status: Int = 0
    override var thumbnail_url: String? = null
    override var initialized: Boolean = false
    override var update_strategy: AnimeUpdateStrategy = AnimeUpdateStrategy.ALWAYS_UPDATE

    override fun toString(): String = "SAnime($title, $url)"
}

interface SEpisode {
    var url: String
    var name: String
    var date_upload: Long
    var episode_number: Float
    var scanlator: String?
    var filler: Boolean

    fun copyFrom(other: SEpisode) {
        url = other.url
        name = other.name
        date_upload = other.date_upload
        episode_number = other.episode_number
        scanlator = other.scanlator
        filler = other.filler
    }

    companion object {
        @JvmStatic
        fun create(): SEpisode = SEpisodeImpl()
    }
}

class SEpisodeImpl : SEpisode {
    override var url: String = ""
    override var name: String = ""
    override var date_upload: Long = 0L
    override var episode_number: Float = 0f
    override var scanlator: String? = null
    override var filler: Boolean = false

    override fun toString(): String = "SEpisode($name, $url)"
}

/** 音轨/字幕轨。 */
open class Track(val name: String, val url: String)

/**
 * 一条可播放线路。
 *
 * 构造参数顺序按扩展的字节码描述符来：
 * `(String url, String quality, String videoUrl, Headers headers, List audioTracks, List subtitleTracks)`
 */
open class Video(
    urlParam: String? = null,
    qualityParam: String? = null,
    videoUrlParam: String? = null,
    headers: okhttp3.Headers? = null,
    audioTracks: List<Track>? = null,
    subtitleTracks: List<Track>? = null,
) {
    /**
     * 5.7.14 实测补上的 getter。
     *
     * 上游 Aniyomi 的 `Video` 是 `data class Video(url, quality, videoUrl, …)`，
     * 扩展在 `getVideoList` / `toHosterList` 里会直接读 `video.videoUrl`
     * （字节码上是 `getVideoUrl()`）。宿主这个存根以前把第三个构造参数吃掉就丢了，
     * 只暴露 `url/quality/headers/…`，于是 MissAV 一类扩展一进取流就
     * `NoSuchMethodError: No virtual method getVideoUrl()` —— 表现正是
     * 「搜得到、海报有、点进去没有播放地址」。
     *
     * 构造参数名不参与 JVM 描述符，改名不影响扩展按位置 new Video(…)。
     */
    open val videoUrl: String? = videoUrlParam

    /**
     * 同 [videoUrl]：新 ABI 的 `Video` 还有 `videoTitle`，扩展在整理线路标题时
     * 会读 `getVideoTitle()`（5.7.14 在 MissAV 上紧接着 getVideoUrl 又踩到一次）。
     * 宿主不产生标题，返回 null 即可，扩展自己有 `?:` 兜底。
     * 不写进构造参数 —— 那会改掉构造函数描述符，扩展按位置 new Video 就全崩了。
     */
    open var videoTitle: String? = null

    /**
     * 6.8.18：Ext lib 16 `Video` 的其余字段 getter。
     *
     * JavGG 一类新扩展在整理/排序线路时会读 `getResolution()` / `getPreferred()` /
     * `getInternalData()`，宿主缺任一个就是 `NoSuchMethodError: No virtual method …`。
     * 都放在类体里（不进主构造），不改 6 参数主构造的描述符；
     * 14 参数转发构造会把扩展传进来的值写回这些字段。
     */
    open var resolution: Int? = null
    open var bitrate: Int? = null
    open var preferred: Boolean = false
    open var timestamps: List<*> = emptyList<Any>()
    open var mpvArgs: List<*> = emptyList<Any>()
    open var ffmpegStreamArgs: List<*> = emptyList<Any>()
    open var ffmpegVideoArgs: List<*> = emptyList<Any>()
    open var internalData: String = ""
    open var initialized: Boolean = false

    // 上游 Kotlin 数据类的字段是可空的，扩展经常 new Video(url, null, …)。
    // 宿主参数写成非空 String / List 会在 <init> 里被 Kotlin 的
    // Intrinsics.checkNotNullParameter 直接抛 NPE（MissAV 实测）：
    // 「Parameter specified as non-null is null: parameter quality」。
    // 可空性只是 Kotlin 元数据，不改 JVM 描述符，扩展按位置调用完全不受影响。
    open val url: String = videoUrlParam ?: urlParam.orEmpty()

    open val quality: String = qualityParam.orEmpty()

    open val headers: okhttp3.Headers? = headers

    open val audioTracks: List<Track> = audioTracks.orEmpty()

    open val subtitleTracks: List<Track> = subtitleTracks.orEmpty()

    /**
     * 5.7.19：兼容上游 **Ext lib 16** 的 14 参数 `Video` 构造。
     *
     * Jable v14.3 的 `videoListParse` 用的是新版模型
     * `Video(videoUrl, videoTitle, resolution, bitrate, headers, preferred,
     * subtitleTracks, audioTracks, timestamps, mpvArgs, ffmpegStreamArgs,
     * ffmpegVideoArgs, internalData, initialized)`；因为带默认参数，
     * 编译后实际调用的是末尾多 `int mask` + `DefaultConstructorMarker` 的
     * 合成构造，报出来的错是：
     * ```
     * NoSuchMethodError: No direct method <init>(Ljava/lang/String;Ljava/lang/String;
     *   Ljava/lang/Integer;Ljava/lang/Integer;Lokhttp3/Headers;ZLjava/util/List;…)V
     * ```
     * 宿主只有 6 参数老构造时，扩展能搜到片、能进详情，就是出不了线路。
     *
     * 这里按**完全相同的 JVM 描述符**补一个转发构造：把第 1 个 String 当播放地址、
     * 第 2 个 String 当线路标题，其余字段宿主用不上，直接忽略。
     * 不改主构造（其它扩展仍按位置调用 6 参数版本）。
     */
    @Suppress("UNUSED_PARAMETER")
    constructor(
        videoUrl: String?,
        videoTitle: String?,
        resolution: Int?,
        bitrate: Int?,
        videoHeaders: okhttp3.Headers?,
        preferred: Boolean,
        subtitleTracks16: List<*>?,
        audioTracks16: List<*>?,
        timestamps: List<*>?,
        mpvArgs: List<*>?,
        ffmpegStreamArgs: List<*>?,
        ffmpegVideoArgs: List<*>?,
        internalData: String?,
        initialized: Boolean,
        mask: Int,
        marker: kotlin.jvm.internal.DefaultConstructorMarker?,
    ) : this(
        urlParam = null,
        qualityParam = videoTitle,
        videoUrlParam = videoUrl,
        headers = videoHeaders,
        audioTracks = null,
        subtitleTracks = null,
    ) {
        this.videoTitle = videoTitle
        this.resolution = resolution
        this.bitrate = bitrate
        this.preferred = preferred
        this.timestamps = timestamps.orEmpty()
        this.mpvArgs = mpvArgs.orEmpty()
        this.ffmpegStreamArgs = ffmpegStreamArgs.orEmpty()
        this.ffmpegVideoArgs = ffmpegVideoArgs.orEmpty()
        this.internalData = internalData.orEmpty()
        this.initialized = initialized
    }

    override fun toString(): String = "Video($quality, $url)"
}

/** 一页结果。扩展写 `AnimesPage(list, hasNextPage)`。 */
open class AnimesPage(val animes: List<SAnime>, val hasNextPage: Boolean)

/**
 * 筛选器基类，**逐条对齐上游 Aniyomi 的 `source-api/.../model/AnimeFilter.kt`**。
 *
 * 扩展字节码里直接写 `new AnimeFilter$Select(name, values, 0)` 这类构造，
 * 也可能写 `class MyFilter : AnimeFilter.Select<String>(…)` —— 两种都在用，
 * 所以每个子类必须同时满足「能被实例化」和「能被继承」：
 *
 * - 声明成 `final class`（Kotlin 默认）→ 继承它的扩展直接崩：
 *   `Superclass … AnimeFilter$Select of e is declared final`（jable 真机报的就是这个）；
 * - 声明成 `abstract class`（上游新版的写法）→ 直接 `new` 它的旧扩展崩 `InstantiationError`。
 *
 * 唯一两边都能过的是 **`open class`**。这不是"不够严谨"，是同时兼容新旧两代 ABI 的必需品。
 *
 * 另外上游还有 Header / Separator / TriState / Sort 四个子类，扩展的
 * `getFilterList()` 会用到（少一个就是 `NoClassDefFoundError`，整个源加载失败），
 * 这里一并补齐。
 */
open class AnimeFilter<T>(val name: String, var state: T) {

    /** 分组标题，纯展示。上游 `AnimeFilter<Any>(name, 0)`。 */
    open class Header(name: String) : AnimeFilter<Any>(name, 0)

    /** 分隔线。 */
    open class Separator @JvmOverloads constructor(name: String = "") : AnimeFilter<Any>(name, 0)

    open class CheckBox @JvmOverloads constructor(
        name: String,
        state: Boolean = false,
    ) : AnimeFilter<Boolean>(name, state)

    /**
     * 下拉选择。
     *
     * 上游是 `abstract class Select<V>(name, values: Array<V>, state)`；
     * `Array<V>` 擦除后就是 `Object[]`，所以这里的 `Array<Any>` 与被擦除的上游
     * 构造器描述符 `(String, Object[], int)` 完全一致 —— 扩展传 `String[]` 也能进
     * （JVM 数组协变）。
     */
    open class Select @JvmOverloads constructor(
        name: String,
        val values: Array<Any>,
        state: Int = 0,
    ) : AnimeFilter<Int>(name, state)

    open class Text @JvmOverloads constructor(
        name: String,
        state: String = "",
    ) : AnimeFilter<String>(name, state)

    /** 三态（忽略 / 包含 / 排除），上游带三个常量与判定方法。 */
    open class TriState @JvmOverloads constructor(
        name: String,
        state: Int = STATE_IGNORE,
    ) : AnimeFilter<Int>(name, state) {

        fun isIgnored() = state == STATE_IGNORE

        fun isIncluded() = state == STATE_INCLUDE

        fun isExcluded() = state == STATE_EXCLUDE

        companion object {
            const val STATE_IGNORE = 0
            const val STATE_INCLUDE = 1
            const val STATE_EXCLUDE = 2
        }
    }

    open class Group(name: String, val filters: List<AnimeFilter<*>>) :
        AnimeFilter<Any?>(name, null)

    /** 排序（字段 + 升降序）。扩展写 `AnimeFilter.Sort("标题", arrayOf("A","B"))`。 */
    open class Sort @JvmOverloads constructor(
        name: String,
        val values: Array<String>,
        state: Selection? = null,
    ) : AnimeFilter<Sort.Selection?>(name, state) {

        data class Selection(val index: Int, val ascending: Boolean)
    }
}

/**
 * 扩展里写 `AnimeFilterList()` 或 `AnimeFilterList(filters)`，然后下标/遍历访问。
 *
 * 上游新版把它做成了 `data class AnimeFilterList(val list: List<…>) : List<…> by list`
 * —— 也就是**有 `getList()`** 而且**不是 ArrayList**。我们继承 ArrayList
 * （旧版形态，扩展大量直接 `add()`/`get(i)`），同时补一个 `getList()`
 * 让按新版编译的扩展也能读到 `filters.list`。
 */
open class AnimeFilterList : ArrayList<AnimeFilter<*>> {
    constructor() : super()
    constructor(vararg filters: AnimeFilter<*>) : super(filters.toList())
    constructor(filters: List<AnimeFilter<*>>) : super(filters)

    /** 新版上游是 `data class AnimeFilterList(val list: List<…>)`，扩展会读 `filters.list`。 */
    fun getList(): List<AnimeFilter<*>> = this
}

/**
 * 一条"托管方"线路（Aniyomi 的 Hoster）。
 *
 * 扩展里常见写法：`with(Hoster.Companion) { videoList.toHosterList() }`，
 * 生成的是 `Hoster$Companion.toHosterList(List)`（成员扩展函数，不是 @JvmStatic）。
 */
open class Hoster(
    var hosterUrl: String = "",
    var hosterName: String = "",
    var videoList: List<Video>? = null,
    /**
     * 6.8.18：上游第 4 个参数是 `internalData: String`（不是 iconUrl）。
     * JavGG 在 `getHosterList` 里把服务器标识塞进这里，`getVideoList(hoster)` 时再读
     * `getInternalData()`；宿主没有这个 getter 就 NoSuchMethodError。
     * 声明成 String? 只是为了扩展传 null 时不在 <init> 里抛 NPE，JVM 描述符不变。
     */
    internalData: String? = "",
    var lazy: Boolean = false,
) {
    var internalData: String = internalData.orEmpty()
    var videoUrl: String? = videoList?.firstOrNull()?.videoUrl
    var quality: String? = videoList?.firstOrNull()?.quality
    var referer: String? = null

    /** 上游的懒加载状态，扩展会读写 `hoster.status`。 */
    @Volatile
    var status: State = State.IDLE

    enum class State { IDLE, LOADING, READY, ERROR }

    companion object {
        const val NO_HOSTER_LIST = "no_hoster_list"

        fun List<Video>.toHosterList(): List<Hoster> = map { v ->
            Hoster(
                hosterUrl = v.url,
                hosterName = v.quality,
                videoList = listOf(v),
            ).apply {
                videoUrl = v.url
                quality = v.quality
            }
        }

        @JvmStatic
        fun fromVideos(list: List<Video>): List<Hoster> = with(Hoster.Companion) { list.toHosterList() }
    }
}
