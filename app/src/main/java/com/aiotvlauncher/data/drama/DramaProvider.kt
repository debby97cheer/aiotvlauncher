package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider

/**
 * 把短剧数据源桥接成现有的 [SourceProvider]。
 *
 * 这一层的存在意义就是「零改 UI 复用」：
 * `ProviderBrowseScreen` 认的是 SourceProvider，短剧只要实现它，
 * 目录胶囊、搜索、翻页、海报网格、选集浮层全部白拿。
 *
 * 关键映射：
 * - 频道 → [ProviderCatalog]（kind = DRAMA，UI 自动用 3:4 封面 + 5 列）
 * - 短剧 → [ProviderEntry]（`extra` 放 seriesId，取分集时要用）
 * - 分集 → 展开成子条目（`isEpisode = true`）
 * - 播放地址 → [ProviderStream]（一条清晰度一条线路，复用播放器的线路切换）
 */
class DramaProvider(
    private val source: DramaSource,
) : SourceProvider {

    override val key: String get() = "drama:${source.label}"

    override val label: String get() = source.label

    override suspend fun test(): Result<String> = source.test()

    override suspend fun catalogs(): List<ProviderCatalog> =
        source.channels().map { ch ->
            ProviderCatalog(
                id = ch.id,
                name = ch.name,
                type = "drama",
                kind = MediaKind.DRAMA,
                key = "$key:${ch.id}",
            )
        }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        val page0 = if (!query.isNullOrBlank()) {
            source.search(query, page)
        } else {
            source.browse(
                DramaChannel(catalog.id, catalog.name, catalog.id),
                page,
            )
        }
        return page0.items.map { it.toEntry() }
    }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        // 已展开过的分集不再展开，避免二次点击又拉一遍
        if (entry.isEpisode) return emptyList()
        val seriesId = entry.extra ?: entry.id
        return source.episodes(seriesId).map { ep ->
            ProviderEntry(
                id = ep.id,
                title = ep.title,
                subtitle = if (ep.playable) "第 ${ep.number} 集" else "第 ${ep.number} 集 · 不可播",
                poster = ep.cover ?: entry.poster,
                // isEpisode 让 UI 不画大图、直接列成行，选集体验才对
                isEpisode = true,
                kind = MediaKind.DRAMA,
                extra = ep.id,
                group = entry.title,
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val episodeId = entry.extra ?: entry.id
        val streams = source.resolve(episodeId)
        return streams.map { s ->
            ProviderStream(
                name = buildString {
                    append(s.quality)
                    if (s.height > 0) append(" · ${s.height}p")
                },
                url = s.url,
                tag = when {
                    s.protected -> "加密"
                    s.hls -> "HLS"
                    else -> "直链"
                },
                note = s.note ?: if (s.protected) "加密分集，暂不支持播放" else null,
                // 签名 Cookie / 防盗链 Referer 要一路带到播放器，否则起播 403
                headers = s.headers,
            )
        }
    }

    private fun DramaSummary.toEntry() = ProviderEntry(
        id = id,
        title = title,
        subtitle = episodeCount?.let { "$it 集" },
        poster = cover,
        desc = description,
        kind = MediaKind.DRAMA,
        author = author,
        chapterCount = episodeCount,
        extra = id,
        type = "drama",
    )
}
