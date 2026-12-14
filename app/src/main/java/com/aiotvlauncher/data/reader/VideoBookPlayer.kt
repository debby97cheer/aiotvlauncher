package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.reader.legado.LegadoReaderSource
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.EpisodeQueue
import com.aiotvlauncher.feature.player.PlaybackHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 视频类 Legado 书源（如「荔枝短剧」）的起播桥。
 *
 * ## 为什么需要它
 * 这类源的 `bookSourceType=4`：它借用了书源的壳，其实「章节」是分集、
 * 「正文」是播放页抠出来的直链。以前 [BookSource] 把 4 一律降级成文本源，
 * 阅读页照着「详情 → 目录 → 正文排版」走，于是用户看到的是
 * 「目录规则没取到章节（规则可能过期）」——错误本身把问题指向了阅读规则，
 * 而真正该发生的是直接起播。
 *
 * 这里复用书源自带的规则解析（不重写一套 HTTP 客户端），把分集包装成
 * [EpisodeQueue]：点一张卡片直接进播放器，播完还能自动接下一集。
 */
object VideoBookPlayer {

    private const val TAG = "VideoBookPlayer"

    suspend fun play(
        context: Context,
        src: LegadoReaderSource,
        entry: ProviderEntry,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val book = src.detail(entry)
                ?: error("「${entry.title}」没有取到详情")

            val chapters = runCatching { src.chapters(book) }.getOrElse {
                Log.w(TAG, "分集解析失败：${it.message}")
                // 不再抛「目录规则没取到章节」这种阅读术语：这是分集接口没返回。
                error("「${book.title}」的分集暂时取不到（站点接口未返回），请稍后重试")
            }
            if (chapters.isEmpty()) {
                error("「${book.title}」的分集暂时取不到（站点接口未返回），请稍后重试")
            }

            val q = VideoBookQueue(src, book, chapters)
            val firstLines = q.load(0)
            PlaybackHub.open(
                PlaybackHub.Request(
                    title = book.title,
                    overview = book.desc,
                    backdrop = book.poster ?: entry.poster,
                    lines = firstLines,
                    lineIndex = 0,
                    episodeIndex = 0,
                    libraryId = "videobook:${src.key}#${book.id}",
                    kind = MediaKind.DRAMA,
                    queue = q,
                    startEpisodeIndex = 0,
                )
            )
            Log.i(TAG, "视频书源起播：${book.title} · ${chapters.size} 集")
            Unit
        }
    }
}

/**
 * 把书源的「章节」映射成播放器的「集」。
 *
 * `content()` 对视频源返回的不是小说正文，而是正文规则抠出的单个播放地址；
 * [com.aiotvlauncher.data.reader.legado.RuleEngine.htmlToParagraphs] 会把它
 * 保留成一个段落，这里取出第一个 http 地址即可。
 */
private class VideoBookQueue(
    private val src: LegadoReaderSource,
    private val book: ReaderBook,
    private val chapters: List<ReaderChapter>,
) : EpisodeQueue {

    override val count: Int get() = chapters.size

    override fun titleOf(index: Int): String =
        chapters.getOrNull(index)?.title ?: "第 ${index + 1} 集"

    override fun playable(index: Int): Boolean =
        chapters.getOrNull(index)?.locked != true

    override suspend fun load(index: Int): List<CmsApi.Line> {
        val ch = chapters.getOrNull(index)
            ?: throw ReaderException("第 ${index + 1} 集不存在", retryable = false)
        val content = src.content(ch, book)
            ?: throw ReaderException("第 ${index + 1} 集没取到播放地址", retryable = true)
        val url = content.paragraphs.asSequence()
            .map { it.trim().replace("&amp;", "&") }
            .firstOrNull { it.startsWith("http", ignoreCase = true) }
            ?: throw ReaderException(
                "第 ${index + 1} 集返回的不是播放地址（可能是未解锁分集）",
                retryable = true,
            )
        return listOf(
            CmsApi.Line("播放", listOf(CmsApi.Episode(ch.title, url)))
        )
    }
}
