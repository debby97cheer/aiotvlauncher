package com.lagradost.cloudstream3.syncproviders

/** 同步站点标识：`SyncIdName(AniListApi.idPrefix, "12345")` 这种用法。 */
data class SyncIdName(
    val id: Int,
    val name: String,
) {
    /**
     * 扩展读的是**静态字段**（`sget-object SyncIdName.Anilist`），
     * 所以必须用 `@JvmField` 暴露成真字段；写成普通 val 只有 getter，照样 NoSuchFieldError。
     */
    companion object {
        @JvmField val Anilist = SyncIdName(1, "AniList")
        @JvmField val MyAnimeList = SyncIdName(2, "MyAnimeList")
        @JvmField val Mal = MyAnimeList
        @JvmField val Trakt = SyncIdName(3, "Trakt")
        @JvmField val Kitsu = SyncIdName(4, "Kitsu")
        @JvmField val Simkl = SyncIdName(5, "Simkl")
    }
}
