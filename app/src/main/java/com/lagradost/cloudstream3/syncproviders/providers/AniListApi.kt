package com.lagradost.cloudstream3.syncproviders.providers

import com.lagradost.cloudstream3.syncproviders.AuthUser
import com.lagradost.cloudstream3.syncproviders.SyncAPI

/**
 * AniList 的 GraphQL 响应模型。
 *
 * 动漫扩展会直接读 `media.coverImage.large` / `title.romaji` 这些字段，
 * 所以嵌套类名和属性名都必须和上游一致（`AniListApi$CoverImage` 这种二进制名是靠
 * **嵌套位置**决定的，放在别处就找不到）。
 */
object AniListApi : SyncAPI {

    data class CoverImage(
        val extraLarge: String? = null,
        val large: String? = null,
        val medium: String? = null,
    )

    data class MediaCoverImage(
        val large: String? = null,
        val extraLarge: String? = null,
        val color: String? = null,
    )

    data class Title(
        val romaji: String? = null,
        val english: String? = null,
        val native: String? = null,
        val userPreferred: String? = null,
    )

    data class MediaTitle(
        val romaji: String? = null,
        val english: String? = null,
        val native: String? = null,
        val userPreferred: String? = null,
    )

    data class RecommendedMedia(
        val id: Int? = null,
        val title: MediaTitle? = null,
        val coverImage: MediaCoverImage? = null,
        val type: String? = null,
        val format: String? = null,
    )

    data class Recommendation(
        val mediaRecommendation: RecommendedMedia? = null,
        val rating: Int? = null,
    )

    data class RecommendationEdge(
        val node: Recommendation? = null,
    )

    data class RecommendationConnection(
        val edges: List<RecommendationEdge>? = null,
        val pageInfo: LikePageInfo? = null,
    )

    data class SeasonNextAiringEpisode(
        val episode: Int? = null,
        val timeUntilAiring: Int? = null,
        val airingAt: Int? = null,
    )

    data class LikePageInfo(
        val hasNextPage: Boolean? = null,
        val total: Int? = null,
        val currentPage: Int? = null,
        val lastPage: Int? = null,
        val perPage: Int? = null,
    )

    fun authUser(): AuthUser? = null
}
