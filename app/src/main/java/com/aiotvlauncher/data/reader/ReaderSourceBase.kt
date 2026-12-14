package com.aiotvlauncher.data.reader

import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ReaderBook
import com.aiotvlauncher.data.providers.ReaderChapter
import com.aiotvlauncher.data.providers.ReaderContent
import com.aiotvlauncher.data.providers.ReaderSource
import com.aiotvlauncher.data.providers.ComicPages

/**
 * 阅读源的统一错误类型。
 *
 * 与 `DramaException` 同构：把"能重试"和"要改配置"分开，UI 才好给不同的出口。
 */
class ReaderException(
    message: String,
    val retryable: Boolean = false,
    val configError: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * P2 阶段的阅读源基类：把「同一本书的分章、正文、进度」这些共性收敛掉。
 *
 * ## 为什么不像视频那样只留一个接口
 * 视频源返回的是"播放地址"，播放器接了就行；阅读源返回的是**章节与正文**，
 * 中途可能遇到：VIP 章、图片章、编码错乱、超长章节需要分页。
 * 这些共性写在一个基类里，具体源只实现"怎么拿到原始文本/图片"。
 */
abstract class BaseReaderSource : ReaderSource {

    /** 当前源能提供的分类。默认给一个「全部」。 */
    override suspend fun catalogs(): List<ProviderCatalog> =
        listOf(ProviderCatalog(id = "all", name = "全部"))

    /** 搜索。默认不支持（本地 TXT 源就没法搜）。 */
    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = emptyList()

    override suspend fun test(): Result<String> = Result.success("$label 可用")

    // 小说源默认不出图；漫画源反转这两个方法的返回值即可
    override suspend fun content(chapter: ReaderChapter, book: ReaderBook): ReaderContent? = null
    override suspend fun images(chapter: ReaderChapter, book: ReaderBook): ComicPages? = null

    /** 判断这个源是不是漫画源（决定 UI 用文本排版还是图片翻页）。 */
    val isComic: Boolean get() = kind == MediaKind.COMIC
}
