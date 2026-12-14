package com.aiotvlauncher.data.cache

import android.content.Context
import coil.imageLoader
import com.aiotvlauncher.data.drama.DramaCache
import com.aiotvlauncher.data.reader.ChapterCache
import com.aiotvlauncher.data.reader.ReaderBrowseCache
import com.aiotvlauncher.data.tmdb.Tmdb
import java.io.File

/**
 * 缓存统计与清理。
 *
 * ## 安全边界（非常重要）
 * 这里**只删缓存**，不碰任何用户数据：
 * - 不删 `files/books/`（导入的书）、`files/drama/`（下载的剧集）；
 * - 不删 Room 数据库（书架、收藏、播放记录、阅读进度、书签）；
 * - 不删 SharedPreferences（登录态、各项设置）。
 *
 * 删除目标只有：`cacheDir/reader_chapters`（章节正文）、`cacheDir/tvbox`（订阅配置快照）、
 * Coil 的图片缓存，以及几个纯内存的映射表。客户端的缓存目录本来就是系统可随时回收的，
 * 清掉后下次打开会重新拉。
 */
data class CacheBucket(
    val key: String,
    val label: String,
    val bytes: Long,
    /** 明细文案，比如「章节 42 章 · 3.1 MB」。 */
    val detail: String,
    /** 该分类是否有可清理内容。 */
    val hasContent: Boolean,
    val clear: () -> Unit,
)

object CacheManager {

    /** 五个内容分类 + 公共图片缓存。图片缓存跨模块共用，单独列出来更诚实。 */
    fun scan(context: Context): List<CacheBucket> = listOf(
        movie(context),
        music(),
        drama(),
        bili(),
        reader(),
        images(context),
    )

    private fun movie(context: Context): CacheBucket {
        val tvboxDir = File(context.cacheDir, "tvbox")
        val dirBytes = dirSize(tvboxDir)
        val tmdbCount = Tmdb.cacheSize()
        val bytes = dirBytes + tmdbCount * 2_048L
        return CacheBucket(
            key = "movie",
            label = "影视",
            bytes = bytes,
            detail = when {
                tmdbCount > 0 -> "TMDB 元数据 $tmdbCount 条 · 订阅配置 ${fmt(dirBytes)}"
                dirBytes > 0 -> "订阅配置 ${fmt(dirBytes)}"
                else -> "接口直连，暂无可清理缓存"
            },
            hasContent = bytes > 0,
        ) {
            runCatching { Tmdb.clearCache() }
            runCatching { tvboxDir.deleteRecursively() }
        }
    }

    private fun music(): CacheBucket = CacheBucket(
        key = "music",
        label = "音乐",
        bytes = 0L,
        detail = "音频与歌词直连取用、不落盘；封面由下方图片缓存承担",
        hasContent = false,
        clear = { },
    )

    private fun drama(): CacheBucket {
        val items = DramaCache.entryCount
        val bytes = DramaCache.estimatedBytes()
        return CacheBucket(
            key = "drama",
            label = "短剧",
            bytes = bytes,
            detail = if (items > 0) "列表快照 $items 条（内存）· 下载的剧集不会被清理" else "暂无列表缓存",
            hasContent = items > 0,
        ) {
            DramaCache.clearAll()
        }
    }

    private fun bili(): CacheBucket = CacheBucket(
        key = "bili",
        label = "B站",
        bytes = 0L,
        detail = "视频与评论接口直连；封面由下方图片缓存承担",
        hasContent = false,
        clear = { },
    )

    private fun reader(): CacheBucket {
        val files = ChapterCache.diskFiles()
        val disk = ChapterCache.diskBytes()
        val mem = ChapterCache.memoryCount()
        val bytes = disk + mem * 4_096L
        return CacheBucket(
            key = "reader",
            label = "阅读",
            bytes = bytes,
            detail = when {
                disk > 0 || mem > 0 -> "章节正文 $files 章 · ${fmt(disk)}（另有 $mem 章在内存）· 不影响阅读进度与书签"
                else -> "还没读过需要缓存的章节"
            },
            hasContent = bytes > 0,
        ) {
            ChapterCache.clear()
            ReaderBrowseCache.clear()
        }
    }

    private fun images(context: Context): CacheBucket {
        val loader = context.imageLoader
        val disk = runCatching { loader.diskCache?.size ?: 0L }.getOrDefault(0L)
        val memCount = runCatching { loader.memoryCache?.size ?: 0 }.getOrDefault(0)
        return CacheBucket(
            key = "image",
            label = "图片缓存（公共）",
            bytes = disk,
            detail = if (disk > 0 || memCount > 0)
                "影视海报 / 漫画页 / B站封面共用 · 磁盘 ${fmt(disk)} · 内存 $memCount 张"
            else "暂无图片缓存",
            hasContent = disk > 0 || memCount > 0,
        ) {
            runCatching { loader.memoryCache?.clear() }
            runCatching { loader.diskCache?.clear() }
        }
    }

    fun totalBytes(context: Context): Long = scan(context).sumOf { it.bytes }

    fun clearAll(context: Context) {
        scan(context).forEach { runCatching { it.clear() } }
    }

    private fun dirSize(dir: File): Long = runCatching {
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    fun fmt(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
