package com.lagradost.cloudstream3

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * CloudStream 宿主 ABI —— 按官方库的**字节码契约**逐项对齐。
 *
 * 判定依据：把 5 个官方 .cs3 反汇编（dexdump -d），统计它们引用的 `com.lagradost.*`
 * 类与方法，共 32 个类 / 60 个签名。这里只实现真正被引用的部分，但**签名必须一字不差**，
 * 否则扩展会在自己的 try/catch 里吞掉 `NoClassDefFoundError`，表现成"搜索返回 0 条"。
 *
 * 已经踩过的两个坑：
 * 1. `search` 的真实签名是 `search(query, page)`，编译后 3 个参数（含 Continuation）。
 *    只找 1 个参数的版本，会命中基类的默认实现，直接返回 null。
 * 2. `app` 不是 `com.lagradost.cloudstream3.app` 对象，而是 `MainActivityKt.getApp()`
 *    返回的 `com.lagradost.nicehttp.Requests`。
 */

// ── Jackson：扩展里 `getMapper().readValue(json, ...)` 用的就是这个 ──────────────

/** 对应上游 `MainAPIKt.getMapper()`。 */
val mapper: JsonMapper = JsonMapper.builder()
    .addModule(kotlinModule())
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    .build()

class ErrorLoadingException(message: String? = null) : Exception(message)

// ── 首页 ────────────────────────────────────────────────────────────────

data class MainPageRequest(
    val name: String,
    val data: String,
    val horizontalImages: Boolean = false,
)

data class MainPageData(
    val name: String,
    val url: String,
    val horizontalImages: Boolean = false,
) {
    /** 上游 MainPageData 同时有 `data` 和 `url` 两个可读属性（data 是老名字）。 */
    val data: String get() = url
}

fun mainPage(url: String, name: String, horizontalImages: Boolean = false) =
    MainPageData(name, url, horizontalImages)

fun mainPageOf(vararg elements: MainPageData): List<MainPageData> = elements.toList()

fun mainPageOf(vararg elements: Pair<String, String>): List<MainPageData> =
    elements.map { MainPageData(it.second, it.first) }

fun newHomePageResponse(list: List<HomePageList>, hasNext: Boolean? = null) =
    HomePageResponse(list, hasNext ?: false)

fun newHomePageResponse(list: HomePageList, hasNext: Boolean? = null) =
    HomePageResponse(listOf(list), hasNext ?: false)

fun newSearchResponseList(list: List<SearchResponse>, hasNext: Boolean? = null) =
    SearchResponseList(list, hasNext ?: false)

data class HomePageResponse(val items: List<HomePageList>, val hasNext: Boolean = false)

data class HomePageList(
    val name: String,
    var list: List<SearchResponse>,
    val isHorizontalImages: Boolean = false,
)

data class SearchResponseList(val items: List<SearchResponse>, val hasNext: Boolean = false)

/** 扩展里写 `results.toNewSearchResponseList()`（列表扩展函数）。 */
fun List<SearchResponse>.toNewSearchResponseList(hasNext: Boolean? = null): SearchResponseList =
    SearchResponseList(this, hasNext ?: false)

// ── 枚举与打分 ───────────────────────────────────────────────────────────

enum class TvType {
    Movie, AnimeMovie, TvSeries, Cartoon, Anime, OVA, Torrent, Documentary,
    AsianDrama, Live, NSFW, Others, Music, AudioBook, CustomMedia, Audio, Podcast, Video,
}

fun TvType?.isMovieType(): Boolean =
    this == TvType.Movie || this == TvType.AnimeMovie || this == TvType.Documentary

fun TvType?.isLiveStream(): Boolean = this == TvType.Live

/** 上游是 0..10000 的定点小数；扩展只做赋值与传递，这里保持同构即可。 */
class Score private constructor(val value: Int, val max: Int = 100) {
    fun toInt(max: Int): Int = if (this.max == max) value else value * max / this.max
    fun toDouble(max: Int): Double = toInt(max).toDouble() / max
    fun toOld(): Int = toInt(100)
    override fun toString(): String = "${toDouble(10)}"
    override fun equals(other: Any?): Boolean =
        other is Score && other.value == value && other.max == max
    override fun hashCode(): Int = value * 31 + max

    companion object {
        fun from(value: Int?, max: Int): Score? = value?.let { Score(it, max) }

        /** `Score.from(double, max)` —— 上游把 Double 和 Int 两版都留着了。 */
        fun from(value: Double?, max: Int): Score? = value?.let { Score((it * max).toInt(), max) }

        fun fromDouble(value: Double?, max: Int): Score? =
            value?.let { Score((it * max).toInt(), max) }

        fun fromOld(value: Int?): Score? = value?.let { Score(it * 100, 10000) }

        /** 0..10 的分数（AniList / MAL 那种）。 */
        fun from10(value: Double?): Score? = value?.let { Score((it * 1000).toInt(), 10000) }

        fun from10(value: Float?): Score? = from10(value?.toDouble())

        fun from10(value: String?): Score? = from10(value?.toDoubleOrNull())

        /** 0..100 的分数。 */
        fun from100(value: Int?): Score? = value?.let { Score(it * 100, 10000) }
    }
}

/**
 * 画质枚举。**大小写与别名都必须和上游一致**：扩展是直接读 `SearchQuality.HD`
 * 这种静态字段的，少一个名字就是 NoSuchFieldError（在类初始化阶段炸，很难查）。
 */
@Suppress("UNUSED_PARAMETER")
enum class SearchQuality {
    Cam, CamRip, HdCam, Ts, HdTs, Telesync, Workprint, Telecine, HdRip, Hdtv, Dvd, DvdRip,
    BluRay, WebRip, Hdcam, HdtvRip, WebDl, BluRayRip, Remux, Uhd, UhdRip,
    // 老版本 / 简写别名
    HD, SD, HQ, FourK, BlueRay, DVD,
}

fun getQualityFromString(string: String?): SearchQuality? = when (string?.lowercase()) {
    "cam" -> SearchQuality.Cam
    "camrip" -> SearchQuality.CamRip
    "hd cam", "hdcam" -> SearchQuality.HdCam
    "ts" -> SearchQuality.Ts
    "hdts", "hd ts" -> SearchQuality.HdTs
    "telesync" -> SearchQuality.Telesync
    "workprint" -> SearchQuality.Workprint
    "telecine" -> SearchQuality.Telecine
    "hdrip" -> SearchQuality.HdRip
    "hdtv" -> SearchQuality.Hdtv
    "dvd" -> SearchQuality.Dvd
    "dvdrip" -> SearchQuality.DvdRip
    "bluray", "blu ray", "blu-ray" -> SearchQuality.BluRay
    "webrip", "web rip" -> SearchQuality.WebRip
    "webdl", "web dl", "web-dl" -> SearchQuality.WebDl
    "remux" -> SearchQuality.Remux
    "uhd", "4k" -> SearchQuality.Uhd
    else -> null
}

// ── 搜索结果 ─────────────────────────────────────────────────────────────

interface SearchResponse {
    val name: String
    val url: String
    val apiName: String
    var type: TvType?
    var posterUrl: String?
    var posterHeaders: Map<String, String>?
    var id: Int?
    var quality: SearchQuality?
    var score: Score?
}

data class MovieSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Movie,
    override var posterUrl: String? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var score: Score? = null,
) : SearchResponse {
    /** 声明在类体里而不是构造参数里：`setYear` 要存在，但**不能**改动构造器描述符。 */
    var year: Int? = null
}

data class TvSeriesSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.TvSeries,
    override var posterUrl: String? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var score: Score? = null,
) : SearchResponse {
    var year: Int? = null
    var logoUrl: String? = null
}

/**
 * 直播搜索结果。
 *
 * 构造器顺序按上游：`(name, url, apiName, type, posterUrl, id, quality, posterHeaders, lang)`，
 * 少一个 `score` 位置（上游这个类是单独的、不带 score 的）。顺序错一位，
 * 扩展的合成构造器描述符就对不上。
 */
data class LiveSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Live,
    override var posterUrl: String? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    var lang: String? = null,
) : SearchResponse {
    override var score: Score? = null
}

data class AnimeSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Anime,
    override var posterUrl: String? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var score: Score? = null,
) : SearchResponse {
    var year: Int? = null
    var otherName: String? = null
    var dubStatus: DubStatus? = null
    var subStatus: DubStatus? = null

    /** `addDub(episode)` / `addSub(episode)` 写的就是这两个。 */
    var dubEpisode: Int? = null
    var subEpisode: Int? = null
}

fun SearchResponse.addQuality(quality: String) {
    this.quality = getQualityFromString(quality)
}

fun SearchResponse.addPoster(url: String?, headers: Map<String, String>? = null) {
    this.posterUrl = url
    this.posterHeaders = headers
}

// ── 演员 ────────────────────────────────────────────────────────────────

enum class ActorRole { Main, Supporting, Background }

data class Actor(val name: String, val image: String? = null)

data class ActorData(
    val actor: Actor,
    val role: ActorRole? = null,
    val roleString: String? = null,
    val voiceActor: Actor? = null,
)

// ── 详情 ────────────────────────────────────────────────────────────────

interface LoadResponse {
    var name: String
    var url: String
    var apiName: String
    var type: TvType
    var posterUrl: String?
    var year: Int?
    var plot: String?
    var score: Score?
    var tags: List<String>?
    var duration: Int?
    var recommendations: List<SearchResponse>?
    var actors: List<ActorData>?
    var comingSoon: Boolean
    var posterHeaders: Map<String, String>?
    var backgroundPosterUrl: String?

    /**
     * 0..100 的整数评分。和 [score] 是两套东西：score 是结构化评分，rating 是老接口，
     * 扩展写 `response.rating = toRatingInt(txt)` 时走的是这里。
     * 少这一个 setter 会报 `NoSuchMethodError: setRating(Integer)`。
     */
    var rating: Int?

    /**
     * `LoadResponse.addImdbId(...)` 这一批是**声明在 companion 里的扩展函数**：
     * 字节码里是 `LoadResponse$Companion.addImdbId(LoadResponse, String)`（invoke-virtual）。
     * 写成顶层函数会生成 `MainAPIKt.addImdbId`，扩展直接 NoSuchMethodError。
     */
    companion object {
        fun LoadResponse.addImdbId(id: String?) = Unit
        fun LoadResponse.addTMDbId(id: String?) = Unit
        fun LoadResponse.addMalId(id: Int?) = Unit
        fun LoadResponse.addAniListId(id: Int?) = Unit
        fun LoadResponse.addKitsuId(id: String?) = Unit
        fun LoadResponse.addSimklId(id: Int?) = Unit
        fun LoadResponse.addImdbUrl(url: String?) = Unit
        fun LoadResponse.addActorNames(names: List<String>) = Unit
        fun LoadResponse.addActorsRole(actors: List<ActorData>) = Unit

        /** 只登记演员名、不带角色（部分扩展的 load() 末尾会调它）。 */
        fun LoadResponse.addActorsOnly(actors: List<ActorData>) = Unit

        suspend fun LoadResponse.addTrailer(
            trailerUrl: String,
            name: String? = null,
            addToMeta: Boolean = true,
        ) = Unit

        suspend fun LoadResponse.addTrailer(
            trailerUrls: List<String>,
            name: String? = null,
            addToMeta: Boolean = true,
        ) = Unit
    }
}

data class MovieLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.Movie,
    var dataUrl: String,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
) : LoadResponse {
    var contentRating: String? = null
    var logoUrl: String? = null
    var showStatus: ShowStatus? = null
    override var rating: Int? = null
}

data class TvSeriesLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.TvSeries,
    var episodes: List<Episode>,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
) : LoadResponse {
    var contentRating: String? = null
    var logoUrl: String? = null
    var showStatus: ShowStatus? = null
    override var rating: Int? = null
}

/** `ShowStatus`：连载状态。扩展只做赋值，所以我们不需要枚举之外的东西。 */
enum class ShowStatus {
    Ongoing, Completed, Hiatus,
}

/**
 * `DubStatus`：字幕版 / 配音版。上游是密封类，扩展只把它当作 Map 的 key 传递，
 * 所以这里用**同一个类 + 两个常量**，既能比较相等，又不需要引用内部子类。
 *
 * **必须是 `@JvmField`**：扩展里写 `DubStatus.Subbed` 编译成 `sget-object`（读静态字段），
 * 普通 companion val 生成的是 private 字段 + `Companion.getSubbed()`，
 * 字段读不到就是 `IllegalAccessError: Field 'DubStatus.Subbed' is inaccessible`
 * （Anichi 的 `load()` 里就踩了这个）。同时保留 `getSub()` 这类方法，
 * 按 getter 调用的扩展也照旧能用。
 */
class DubStatus private constructor(val name: String) {
    override fun equals(other: Any?): Boolean = this === other || (other is DubStatus && other.name == name)
    override fun hashCode(): Int = name.hashCode()
    override fun toString(): String = name

    companion object {
        @JvmField val Sub = DubStatus("Sub")
        @JvmField val Subbed = Sub
        @JvmField val Dub = DubStatus("Dub")
        @JvmField val Dubbed = Dub

        fun getSub(): DubStatus = Sub
        fun getSubbed(): DubStatus = Subbed
        fun getDub(): DubStatus = Dub
        fun getDubbed(): DubStatus = Dubbed
    }
}

/** 动漫详情：episodes 是「按配音/字幕分组」的 Map，不是 List。 */
data class AnimeLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.Anime,
    var episodes: MutableMap<DubStatus, List<Episode>> = linkedMapOf(),
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
) : LoadResponse {
    var japName: String? = null
    var engName: String? = null
    var logoUrl: String? = null
    var contentRating: String? = null
    var showStatus: ShowStatus? = null
    override var rating: Int? = null
}

/** `MainAPI.Companion.settingsForProvider` 的返回类型，扩展只读 `enableAdult`。 */
class SettingsJson {
    var enableAdult: Boolean = false
}

data class LiveStreamLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.Live,
    var dataUrl: String,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
) : LoadResponse {
    override var rating: Int? = null

    /**
     * 老版直播站扩展直接 new 这个 18 参数的构造器（合成版带 mask + Marker）。
     * 参数顺序按扩展字节码里的描述符 1:1 声明，映射到现有字段；
     * 与主构造器（16 参数）的描述符不同，可以共存。
     */
    @Suppress("UNUSED_PARAMETER")
    constructor(
        name: String,
        url: String,
        apiName: String,
        dataUrl: String,
        poster: String?,
        year: Int?,
        plot: String?,
        type: TvType,
        duration: Int?,
        recommendations: List<*>?,
        rating: Int?,
        tags: List<*>?,
        actors: List<*>?,
        videos: List<*>?,
        comingSoon: Boolean,
        headers: Map<*, *>?,
        posterHeaders: Map<*, *>?,
        backgroundPosterUrl: String?,
        mask: Int,
        marker: kotlin.jvm.internal.DefaultConstructorMarker?,
    ) : this(
        name = name,
        url = url,
        apiName = apiName,
        type = type,
        dataUrl = dataUrl,
        posterUrl = poster,
        year = year,
        plot = plot,
        tags = tags?.filterIsInstance<String>(),
        duration = duration,
        recommendations = recommendations?.filterIsInstance<SearchResponse>(),
        actors = actors?.filterIsInstance<ActorData>(),
        comingSoon = comingSoon,
        posterHeaders = posterHeaders?.entries?.associate {
            it.key.toString() to it.value.toString()
        },
        backgroundPosterUrl = backgroundPosterUrl,
    ) {
        this.rating = rating
    }
}

/** 字幕。上游在包 com.lagradost.cloudstream3 下（不在 utils 里）。 */
data class SubtitleFile(
    var lang: String,
    var url: String,
    var headers: Map<String, String>? = null,
) {
    /**
     * 两参构造器：扩展普遍写 `SubtitleFile(lang, url)`。
     * data class 只会生成 (String,String,Map) 与 (String,String,Map,int,Marker)，
     * 少了这个 `(String,String)` 版本就是 NoSuchMethodError。
     */
    constructor(lang: String, url: String) : this(lang, url, null)

    fun copy(lang: String = this.lang, url: String = this.url): SubtitleFile =
        SubtitleFile(lang = lang, url = url, headers = this.headers)
}

suspend fun newSubtitleFile(
    lang: String,
    url: String,
    initializer: suspend SubtitleFile.() -> Unit = { },
): SubtitleFile {
    val builder = SubtitleFile(lang, url)
    builder.initializer()
    return builder
}

/**
 * 单集。
 *
 * 这里同时要满足**两代扩展**的字节码，两边对不上就是 NoSuchMethodError：
 *
 * - 新版扩展：`Episode(data, name, season, episode, posterUrl, score, description, date)`
 *   以及 `episode.copy(score = …)` → 合成 `copy$default(Episode, S, S, I, I, S, Score, S, Long, I, int, Object)`；
 * - 老版扩展：第 6 个参数是 `rating: Int?`（没有 score 位置），走
 *   合成构造器 `(S, S, I, I, S, Integer, S, Long, int, Marker)`。
 *
 * 主构造器按新版排（score 在第 6 位、runTime 在最后），老版那个合成构造器**手写**一个：
 * 两个描述符不同，可以共存。
 */
data class Episode(
    var data: String,
    var name: String? = null,
    var season: Int? = null,
    var episode: Int? = null,
    var posterUrl: String? = null,
    var score: Score? = null,
    var description: String? = null,
    var date: Long? = null,
    var runTime: Int? = null,
) {
    /** 老版扩展直接读写 `episode.rating`，这里用 score 换算，保证两种写法都能用。 */
    var rating: Int?
        get() = score?.toInt(100)
        set(value) {
            score = Score.from(value, 100)
        }

    /** 老版合成构造器：`(…, rating: Integer?, …, mask: int, marker: DefaultConstructorMarker)`。 */
    @Suppress("UNUSED_PARAMETER", "unused")
    constructor(
        data: String,
        name: String?,
        season: Int?,
        episode: Int?,
        posterUrl: String?,
        rating: Int?,
        description: String?,
        date: Long?,
        mask: Int,
        marker: kotlin.jvm.internal.DefaultConstructorMarker?,
    ) : this(
        data = data,
        name = name,
        season = season,
        episode = episode,
        posterUrl = posterUrl,
        score = Score.from(rating, 100),
        description = description,
        date = date,
    )
}

fun MainAPI.newEpisode(
    url: String,
    initializer: Episode.() -> Unit = { },
    fix: Boolean = true,
): Episode {
    val builder = Episode(data = if (fix) fixUrl(url) else url)
    builder.initializer()
    return builder
}

// ── 工厂函数（MainAPIKt.*，扩展实际调用的就是这些）─────────────────────────

fun MainAPI.newMovieSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Movie,
    fix: Boolean = true,
    initializer: MovieSearchResponse.() -> Unit = { },
): MovieSearchResponse {
    val builder = MovieSearchResponse(name, if (fix) fixUrl(url) else url, this.name, type)
    builder.initializer()
    return builder
}

fun MainAPI.newTvSeriesSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.TvSeries,
    fix: Boolean = true,
    initializer: TvSeriesSearchResponse.() -> Unit = { },
): TvSeriesSearchResponse {
    val builder = TvSeriesSearchResponse(name, if (fix) fixUrl(url) else url, this.name, type)
    builder.initializer()
    return builder
}

fun MainAPI.newLiveSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Live,
    fix: Boolean = true,
    initializer: LiveSearchResponse.() -> Unit = { },
): LiveSearchResponse {
    val builder = LiveSearchResponse(name, if (fix) fixUrl(url) else url, this.name, type)
    builder.initializer()
    return builder
}

suspend fun MainAPI.newMovieLoadResponse(
    name: String,
    url: String,
    type: TvType,
    dataUrl: String,
    initializer: suspend MovieLoadResponse.() -> Unit = { },
): MovieLoadResponse {
    val builder = MovieLoadResponse(
        name = name,
        url = url,
        apiName = this.name,
        type = type,
        dataUrl = dataUrl,
        comingSoon = dataUrl.isBlank(),
    )
    builder.initializer()
    return builder
}

suspend fun MainAPI.newTvSeriesLoadResponse(
    name: String,
    url: String,
    type: TvType,
    episodes: List<Episode>,
    initializer: suspend TvSeriesLoadResponse.() -> Unit = { },
): TvSeriesLoadResponse {
    val builder = TvSeriesLoadResponse(
        name = name,
        url = url,
        apiName = this.name,
        type = type,
        episodes = episodes,
        comingSoon = episodes.isEmpty(),
    )
    builder.initializer()
    return builder
}

suspend fun MainAPI.newLiveStreamLoadResponse(
    name: String,
    url: String,
    dataUrl: String,
    initializer: suspend LiveStreamLoadResponse.() -> Unit = { },
): LiveStreamLoadResponse {
    val builder = LiveStreamLoadResponse(
        name = name,
        url = url,
        apiName = this.name,
        dataUrl = dataUrl,
        comingSoon = dataUrl.isBlank(),
    )
    builder.initializer()
    return builder
}

// ── 动漫相关工厂（AniList / 动漫站扩展最常用的一批）────────────────────────

fun MainAPI.newAnimeSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Anime,
    fix: Boolean = true,
    initializer: AnimeSearchResponse.() -> Unit = { },
): AnimeSearchResponse {
    val builder = AnimeSearchResponse(name, if (fix) fixUrl(url) else url, this.name, type)
    builder.initializer()
    return builder
}

suspend fun MainAPI.newAnimeLoadResponse(
    name: String,
    url: String,
    type: TvType = TvType.Anime,
    fix: Boolean = true,
    initializer: suspend AnimeLoadResponse.() -> Unit = { },
): AnimeLoadResponse {
    val builder = AnimeLoadResponse(name, if (fix) fixUrl(url) else url, this.name, type)
    builder.initializer()
    return builder
}

/**
 * 有的扩展把 `dataUrl` 当 `Any` 传（List / Map / 数字 id）。
 * 上游这个重载是 `mapper.writeValueAsString(dataUrl)` —— **必须序列化成 JSON**：
 * 早先这里写 `dataUrl.toString()`，List 会变成 Kotlin 的 `[a, b]`，
 * 扩展在 loadLinks 里 `Json.decodeFromString<List<String>>(data)` 直接炸
 * （4KHDHub 就是「loadLinks 返回 false、0 条线路」的真凶）。
 */
suspend fun MainAPI.newMovieLoadResponse(
    name: String,
    url: String,
    type: TvType,
    dataUrl: Any,
    initializer: suspend MovieLoadResponse.() -> Unit = { },
): MovieLoadResponse {
    val text = if (dataUrl is String) dataUrl else runCatching {
        mapper.writeValueAsString(dataUrl)
    }.getOrDefault(dataUrl.toString())
    val builder = MovieLoadResponse(
        name = name,
        url = url,
        apiName = this.name,
        type = type,
        dataUrl = text,
        comingSoon = text.isBlank(),
    )
    builder.initializer()
    return builder
}

/** 老写法：`newHomePageResponse("分类名", list)`；上游同时有 List 版本。 */
fun newHomePageResponse(
    listName: String,
    list: List<SearchResponse>,
    hasNext: Boolean? = null,
): HomePageResponse = HomePageResponse(listOf(HomePageList(listName, list)), hasNext ?: false)

fun Episode.addDate(date: String?, format: String? = null) {
    if (date.isNullOrBlank()) return
    this.date = runCatching {
        val text = if (format != null) date else date
        java.text.SimpleDateFormat(format ?: "yyyy-MM-dd", java.util.Locale.US)
            .parse(text)?.time
    }.getOrNull()
}

fun AnimeSearchResponse.addDubStatus(
    isDub: Boolean,
    isSub: Boolean,
    dubEpisodes: Int? = null,
    subEpisodes: Int? = null,
) {
    if (isDub) {
        dubStatus = DubStatus.Dub
        this.dubEpisode = dubEpisodes
    }
    if (isSub) {
        subStatus = DubStatus.Sub
        this.subEpisode = subEpisodes
    }
}

fun AnimeSearchResponse.addDub(dubEpisodes: Int?) {
    dubStatus = DubStatus.Dub
    dubEpisode = dubEpisodes
}

fun AnimeSearchResponse.addSub(subEpisodes: Int?) {
    subStatus = DubStatus.Sub
    subEpisode = subEpisodes
}

fun AnimeLoadResponse.addEpisodes(status: DubStatus, episodes: List<Episode>) {
    this.episodes[status] = episodes
}

/**
 * `newEpisode(url: Any?)` —— 扩展有时传数字 id，有时直接传 `List<String>` 的多线路地址。
 * 非 String 一律 **JSON 序列化**（上游用 mapper），不能 `toString()`：
 * Kotlin 的 `List.toString()` 是 `[a, b]`，扩展在 loadLinks 里 `decodeFromString<List<String>>`
 * 会抛 `Unexpected JSON token ... ':' instead`，表现为「选集列出来了、点进去 0 条线路」。
 */
fun MainAPI.newEpisode(url: Any?, initializer: Episode.() -> Unit): Episode {
    val data = when (url) {
        is String -> fixUrl(url)
        null -> ""
        else -> runCatching { mapper.writeValueAsString(url) }.getOrDefault(url.toString())
    }
    val builder = Episode(data = data)
    builder.initializer()
    return builder
}

fun fixTitle(title: String): String = title
    .replace("&#39;", "'")
    .replace("&amp;", "&")
    .replace("&quot;", "\"")
    .trim()

fun imdbUrlToIdNullable(url: String?): String? =
    Regex("""(tt\d{5,})""").find(url.orEmpty())?.groupValues?.get(1)

/**
 * 把站点的评分文本（"8,5" / "8.5" / "85%"）归一成 0..100 的整数。
 *
 * 扩展在 `load()` 里普遍用它（HDrezka 就是 `toRatingInt(rating)`），
 * 少这一个顶层函数，整个详情页直接 `NoSuchMethodError` —— 注意它属于 `MainAPIKt`
 * 这个 facade 类，方法表里按类名扫是扫不到的，必须按顶层函数补。
 */
fun toRatingInt(rating: String?): Int? {
    val text = rating?.trim()?.replace(',', '.')?.removeSuffix("%") ?: return null
    val value = text.toFloatOrNull() ?: return null
    return if (text.contains("%") || value > 10f) value.toInt() else (value * 10).toInt()
}

/**
 * 从 "24 min" / "1h 32m" / "96" 这类文本里抠出分钟数。
 * 同样是 `MainAPIKt` 的顶层函数，扩展在 load() 里用它填 duration。
 */
fun getDurationFromString(text: String?): Int? {
    val s = text?.lowercase() ?: return null
    val h = Regex("""(\d+)\s*(?:h|hour|小时)""").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val m = Regex("""(\d+)\s*(?:m|min|分钟)""").find(s)?.groupValues?.get(1)?.toIntOrNull()
    if (m != null) return h * 60 + m
    if (h > 0) return h * 60
    return Regex("""\d+""").find(s)?.value?.toIntOrNull()
}

/** 扩展里 `getJson().decodeFromString(...)` 用的就是它（上游是顶层 val）。 */
val json: kotlinx.serialization.json.Json by lazy {
    kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
}

// ── fixUrl ──────────────────────────────────────────────────────────────

fun MainAPI.fixUrlNull(url: String?): String? {
    if (url.isNullOrEmpty()) return null
    return fixUrl(url)
}

fun MainAPI.fixUrl(url: String): String {
    if (url.startsWith("http") || url.startsWith("{\"") || url.startsWith("[")) return url
    if (url.isEmpty()) return ""
    if (url.startsWith("//")) return "https:$url"
    val base = mainUrl.trimEnd('/')
    return if (url.startsWith('/')) base + url else "$base/$url"
}

fun base64Decode(string: String): String {
    val bytes = android.util.Base64.decode(string, android.util.Base64.DEFAULT)
    return String(bytes, Charsets.ISO_8859_1)
}

fun base64DecodeArray(string: String): ByteArray =
    android.util.Base64.decode(string, android.util.Base64.DEFAULT)

fun base64Encode(array: ByteArray): String =
    android.util.Base64.encodeToString(array, android.util.Base64.NO_WRAP)

// ── 主类 ────────────────────────────────────────────────────────────────

abstract class MainAPI {
    open var name: String = "NONE"
    open var mainUrl: String = "NONE"
    open var lang: String = "en"
    open var supportedTypes: Set<TvType> = setOf(TvType.Movie)

    open val hasMainPage: Boolean = true
    open val hasQuickSearch: Boolean = false
    open val hasDownloadSupport: Boolean = true
    open val instantLinkLoading: Boolean = false
    open val usesWebView: Boolean = false

    /** 上游把首页分类声明成 `val mainPage`，getter 名是 `getMainPage()`（无参）。 */
    open val mainPage: List<MainPageRequest> by lazy {
        listOf(MainPageRequest(name = "Home", data = mainUrl, horizontalImages = true))
    }

    open suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? = null

    /**
     * 分页搜索。默认返回 null —— **不能**在这里反过来调 `search(query)`。
     *
     * 原因是反射侧按「参数个数」找方法：只要这个默认实现在，任何扩展都"有"一个
     * `search(String,int,Continuation)`，于是适配层永远命中它、永远拿到 null，
     * 真正 override 了单参数 `search(query)` 的扩展一次都不会被调用
     * （现象就是「搜索 1ms 返回 0 条，一个请求都没发」）。
     * 适配层现在还会校验 declaringClass，这里保持 null 只是第二道保险。
     */
    open suspend fun search(query: String, page: Int): SearchResponseList? = null

    open suspend fun search(query: String): List<SearchResponse>? {
        throw NotImplementedError()
    }

    open suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    open suspend fun load(url: String): LoadResponse? {
        throw NotImplementedError()
    }

    open suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        throw NotImplementedError()
    }

    open fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? = null

    companion object {
        /**
         * 扩展普遍写 `MainAPI.getSettingsForProvider().enableAdult`（不带 ?.），
         * 返回 null 会直接 NPE —— 所以这里给一个非空默认实例。
         */
        private val defaultSettings = SettingsJson()

        fun getSettingsForProvider(): SettingsJson = defaultSettings
    }
}
