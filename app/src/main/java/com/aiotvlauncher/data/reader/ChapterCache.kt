package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ReaderContent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 章节正文缓存（内存 LRU + 磁盘 JSON）。
 *
 * 解决两件事：
 * 1. **点「下一章」不用等**：阅读当前章时后台预取后 3 章正文，翻章时先命中这里；
 * 2. **冷启动也能秒开**：最近读过的章节落盘（`cacheDir/reader_chapters`），
 *    重进 App 读同一章不必重新请求。
 *
 * 只缓存**正文**，不碰阅读进度 / 书签 / 收藏这些用户数据。
 * 「设置 → 缓存管理 → 阅读」清的就是这里，删掉不会丢进度。
 */
object ChapterCache {

    private const val TAG = "ChapterCache"
    private const val MAX_MEMORY = 24
    private const val MAX_DISK_FILES = 120
    private const val DIR_NAME = "reader_chapters"

    private var app: Context? = null

    /** accessOrder = true：访问过的排到队尾，淘汰最久没读的。 */
    private val memory = object : LinkedHashMap<String, ReaderContent>(MAX_MEMORY, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ReaderContent>?,
        ): Boolean = size > MAX_MEMORY
    }

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun key(sourceKey: String, chapterId: String): String = "$sourceKey#$chapterId"

    /** 内存 → 磁盘 → null。 */
    fun get(sourceKey: String, chapterId: String): ReaderContent? {
        val k = key(sourceKey, chapterId)
        synchronized(memory) { memory[k] }?.let { return it }
        val fromDisk = runCatching { readFile(fileFor(k)) }.getOrNull() ?: return null
        synchronized(memory) { memory[k] = fromDisk }
        return fromDisk
    }

    fun put(sourceKey: String, content: ReaderContent) {
        val k = key(sourceKey, content.chapterId)
        synchronized(memory) { memory[k] = content }
        runCatching { writeFile(fileFor(k), content); trimDisk() }
            .onFailure { Log.w(TAG, "写章节缓存失败：${it.message}") }
    }

    fun contains(sourceKey: String, chapterId: String): Boolean {
        val k = key(sourceKey, chapterId)
        synchronized(memory) { if (memory.containsKey(k)) return true }
        return fileFor(k)?.exists() == true
    }

    /** 只丢内存里的章节正文，磁盘缓存保留：系统低内存回调时用，不丢用户数据。 */
    fun clearMemory() {
        synchronized(memory) { memory.clear() }
    }

    fun clear() {
        synchronized(memory) { memory.clear() }
        runCatching { dir()?.listFiles()?.forEach { it.delete() } }
            .onFailure { Log.w(TAG, "清章节缓存失败：${it.message}") }
    }

    fun memoryCount(): Int = synchronized(memory) { memory.size }

    fun diskBytes(): Long = runCatching {
        dir()?.listFiles()?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    fun diskFiles(): Int = runCatching { dir()?.listFiles()?.size ?: 0 }.getOrDefault(0)

    // ───────────────────── 磁盘 ─────────────────────

    private fun dir(): File? {
        val ctx = app ?: return null
        return File(ctx.cacheDir, DIR_NAME).apply { if (!exists()) mkdirs() }
    }

    /** 用 key 的 hash 做文件名，避免书源 key 里的 `/`、`#` 变成路径。 */
    private fun fileFor(key: String): File? {
        val d = dir() ?: return null
        return File(d, "${key.hashCode().toUInt().toString(16)}.json")
    }

    private fun writeFile(file: File?, content: ReaderContent) {
        file ?: return
        val o = JSONObject().apply {
            put("id", content.chapterId)
            put("title", content.title)
            put("paragraphs", JSONArray(content.paragraphs))
            put("next", content.nextChapterId.orEmpty())
            put("prev", content.prevChapterId.orEmpty())
        }
        file.writeText(o.toString())
    }

    private fun readFile(file: File?): ReaderContent? {
        if (file == null || !file.exists()) return null
        val o = JSONObject(file.readText())
        val arr = o.optJSONArray("paragraphs") ?: JSONArray()
        return ReaderContent(
            chapterId = o.optString("id"),
            title = o.optString("title"),
            paragraphs = (0 until arr.length()).map { arr.optString(it) },
            nextChapterId = o.optString("next").ifBlank { null },
            prevChapterId = o.optString("prev").ifBlank { null },
        )
    }

    /** 超过上限按最后修改时间删最旧的，避免缓存无限长。 */
    private fun trimDisk() {
        val files = dir()?.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_DISK_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_FILES)
            .forEach { it.delete() }
    }
}

/**
 * 发现页目录 / 首页条目的进程内缓存（按书源 key）。
 *
 * 换源慢的一大半来自「切过去要先拉目录再拉首页条目」。
 * 已经看过的源直接命中这里，切回来是瞬时的；没看过的才发请求。
 */
object ReaderBrowseCache {
    private val map = HashMap<String, Pair<List<com.aiotvlauncher.data.providers.ProviderCatalog>, List<com.aiotvlauncher.data.providers.ProviderEntry>>>()

    fun get(key: String): Pair<List<com.aiotvlauncher.data.providers.ProviderCatalog>, List<com.aiotvlauncher.data.providers.ProviderEntry>>? =
        synchronized(map) { map[key] }

    fun put(
        key: String,
        catalogs: List<com.aiotvlauncher.data.providers.ProviderCatalog>,
        entries: List<com.aiotvlauncher.data.providers.ProviderEntry>,
    ) {
        if (catalogs.isEmpty()) return
        synchronized(map) { map[key] = catalogs to entries }
    }

    fun clear() {
        synchronized(map) { map.clear() }
    }
}
