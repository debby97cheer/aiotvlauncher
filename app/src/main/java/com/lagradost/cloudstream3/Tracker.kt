package com.lagradost.cloudstream3

/**
 * 追踪站点标识（`Tracker` 的 type 字段）。
 *
 * 和 [DubStatus] 一样用「同一个类 + 若干常量」，因为扩展只会把它当值传递/比较，
 * 从来不引用内部子类。
 */
class TrackerType private constructor(val name: String) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TrackerType && other.name == name)

    override fun hashCode(): Int = name.hashCode()
    override fun toString(): String = name

    companion object {
        val MAL = TrackerType("MAL")
        val AniList = TrackerType("AniList")
        val Kitsu = TrackerType("Kitsu")
        val Simkl = TrackerType("Simkl")
        val Trakt = TrackerType("Trakt")

        /**
         * 某个内容类型支持的追踪站。扩展拿它在设置页列"可同步的站"，
         * 少数还会用 `isEmpty()` 决定要不要显示同步入口 —— 返回空集会静默隐藏功能。
         */
        fun getTypes(type: TvType): Set<TrackerType> = when (type) {
            TvType.Anime, TvType.AnimeMovie -> setOf(MAL, AniList, Kitsu, Simkl)
            TvType.Movie, TvType.TvSeries -> setOf(Trakt, Simkl)
            else -> emptySet()
        }
    }
}

/** 扩展在 load() 里挂的"在 MAL/AniList 上对应哪一集"。 */
data class Tracker(
    val id: Int,
    val type: TrackerType,
    val season: Int? = null,
    val episode: Int? = null,
    val url: String? = null,
) {
    /**
     * 老接口：追踪站 id 在不同站里分别是 Int / String，两种 getter 都有扩展在用。
     * 类型必须是 `Int?` —— 写成 `Int` 生成的是 `getMalId()I`，扩展要的是
     * `getMalId()Ljava/lang/Integer;`，差一个装箱就是 NoSuchMethodError。
     */
    val malId: Int? get() = id
    val aniId: String get() = id.toString()
    val cover: String? get() = url
    val image: String? get() = url
}
