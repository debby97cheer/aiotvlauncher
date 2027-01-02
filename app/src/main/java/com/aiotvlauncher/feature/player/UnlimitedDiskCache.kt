package com.aiotvlauncher.feature.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URI

/**
 * 播放器「无限缓冲」磁盘预缓存引擎：
 * - 使用 Media3 [SimpleCache]（上限 1.5 GB LRU）将播放流落盘，避免低配机内存 OOM；
 * - 开启「无限缓冲」后，即使玩家暂停播放，后台协程仍持续顺序拉取后续分片（HLS）或直链流（MP4）写入磁盘缓存；
 * - 自动清理三保险：
 *   1. 看完退出播放器（onDispose）自动清空；
 *   2. 切换电影 / 切换片源自动清空旧片缓存；
 *   3. 磁盘缓存超过 5 小时自动清理（冷启动与每次起播均校验 `.created_at`）。
 */
@OptIn(UnstableApi::class)
object UnlimitedDiskCache {

    private const val TAG = "UnlimitedCache"
    private const val DIR_NAME = "player_unlimited_cache"
    private const val STAMP_FILE = ".created_at"
    private const val MAX_BYTES = 1536L * 1024L * 1024L // 1.5 GB
    private const val EXPIRE_MS = 5L * 60L * 60L * 1000L // 5 小时自动清理

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var dbProvider: StandaloneDatabaseProvider? = null
    @Volatile private var preloadJob: Job? = null
    @Volatile private var activeUrl: String = ""
    @Volatile private var sessionGen: Long = 0L

    /** 每次进入播放器开启一个新会话代次，避免旧播放器 onDispose 异步清空新播放器的活跃缓存。 */
    fun beginSession(): Long = synchronized(lock) {
        sessionGen += 1L
        sessionGen
    }

    /** 当前已落盘字节数（供播放器 OSD 实时显示「无限缓冲 · 已缓 XX MB」）。 */
    var cachedBytes by mutableLongStateOf(0L)
        private set

    private fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, DIR_NAME)

    /** 若缓存目录创建时间超过 5 小时，在锁内同步清理（避免与紧随其后的 ensureCache 竞态释放活跃 SimpleCache）。 */
    fun purgeIfExpired(context: Context) {
        synchronized(lock) {
            val dir = cacheDir(context)
            if (!dir.exists()) return
            val stamp = File(dir, STAMP_FILE)
            val createdAt = runCatching { stamp.readText().trim().toLong() }.getOrNull()
                ?: dir.lastModified()
            if (System.currentTimeMillis() - createdAt >= EXPIRE_MS) {
                Log.i(TAG, "无限缓冲磁盘缓存已超过 5 小时，同步清理")
                stopPreload()
                cachedBytes = 0L
                runCatching { cache?.release() }
                cache = null
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun ensureCache(context: Context): SimpleCache = synchronized(lock) {
        cache?.let { return it }
        val app = context.applicationContext
        val dir = cacheDir(app).apply { mkdirs() }
        val stamp = File(dir, STAMP_FILE)
        if (!stamp.exists()) {
            runCatching { stamp.writeText(System.currentTimeMillis().toString()) }
        }
        val db = dbProvider ?: StandaloneDatabaseProvider(app).also { dbProvider = it }
        SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_BYTES), db).also { cache = it }
    }

    /** 用磁盘缓存包装上游 DataSource.Factory，播放器优先读已落盘字节，边播边存。 */
    fun wrapDataSourceFactory(context: Context, upstream: DataSource.Factory): DataSource.Factory {
        purgeIfExpired(context)
        val sc = ensureCache(context)
        return CacheDataSource.Factory()
            .setCache(sc)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * 动态包装 DataSource.Factory：即使起播时未开「无限缓冲」，播放中途切换开启后下一次请求分片即可无缝命中磁盘缓存。
     */
    fun wrapDynamicDataSourceFactory(
        context: Context,
        upstream: DataSource.Factory,
        isUnlimitedProvider: () -> Boolean,
    ): DataSource.Factory {
        val app = context.applicationContext
        return DataSource.Factory {
            if (isUnlimitedProvider()) {
                purgeIfExpired(app)
                val sc = ensureCache(app)
                CacheDataSource.Factory()
                    .setCache(sc)
                    .setUpstreamDataSourceFactory(upstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource()
            } else {
                upstream.createDataSource()
            }
        }
    }

    /**
     * 启动后台无限预缓存：
     * - HLS（.m3u8）：解析分片列表，按顺序把后续分片全部通过 [CacheWriter] 写入 [SimpleCache]；
     * - 直链（MP4/MKV 等）：直接用 [CacheWriter] 持续流式拉取写入 [SimpleCache]，暂停播放也不停。
     */
    fun startPreload(
        context: Context,
        url: String,
        headers: Map<String, String>,
        upstreamFactory: DataSource.Factory,
        client: OkHttpClient,
    ) {
        if (url.isBlank() || url.startsWith("file://") || url.startsWith("content://")) return
        if (url == activeUrl && preloadJob?.isActive == true) return
        stopPreload()
        activeUrl = url
        val app = context.applicationContext
        preloadJob = scope.launch {
            runCatching {
                val sc = ensureCache(app)
                val cacheDsFactory = CacheDataSource.Factory()
                    .setCache(sc)
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

                if (url.contains(".m3u8", ignoreCase = true)) {
                    preloadHls(sc, cacheDsFactory, url, headers, client)
                } else {
                    preloadDirect(sc, cacheDsFactory, url)
                }
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    Log.w(TAG, "无限缓冲预拉取中断：${err.message}")
                }
            }
        }
    }

    private suspend fun preloadDirect(
        sc: SimpleCache,
        cacheDsFactory: CacheDataSource.Factory,
        url: String,
    ) {
        val myJob = kotlin.coroutines.coroutineContext[Job]
        val ds = cacheDsFactory.createDataSource()
        val spec = DataSpec.Builder().setUri(Uri.parse(url)).build()
        val writer = CacheWriter(ds, spec, null) { _, _, _ ->
            cachedBytes = sc.cacheSpace
            if (!scope.isActive || myJob?.isActive != true) {
                throw InterruptedException("preload cancelled")
            }
        }
        writer.cache()
        cachedBytes = sc.cacheSpace
    }

    private suspend fun preloadHls(
        sc: SimpleCache,
        cacheDsFactory: CacheDataSource.Factory,
        m3u8Url: String,
        headers: Map<String, String>,
        client: OkHttpClient,
    ) {
        val myJob = kotlin.coroutines.coroutineContext[Job]
        val segments = fetchHlsSegments(m3u8Url, headers, client, depth = 0)
        if (segments.isEmpty()) return
        Log.i(TAG, "无限缓冲开始后台预缓存 HLS：共 ${segments.size} 个分片")
        val ds = cacheDsFactory.createDataSource()
        for (segUrl in segments) {
            if (!scope.isActive || myJob?.isActive != true) break
            if (sc.cacheSpace >= MAX_BYTES - 32L * 1024 * 1024) break
            runCatching {
                val spec = DataSpec.Builder().setUri(Uri.parse(segUrl)).build()
                CacheWriter(ds, spec, null) { _, _, _ ->
                    if (myJob?.isActive != true) throw InterruptedException("cancelled")
                }.cache()
                cachedBytes = sc.cacheSpace
            }
        }
    }

    private fun fetchHlsSegments(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient,
        depth: Int,
    ): List<String> {
        if (depth > 2) return emptyList()
        val rb = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
        val text = runCatching {
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
        }.getOrDefault("")
        if (text.isBlank()) return emptyList()
        val baseUri = runCatching { URI(url) }.getOrNull() ?: return emptyList()
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // 若是 Master Playlist，取第一条子流继续解析
        val variant = lines.firstOrNull { !it.startsWith("#") && it.contains(".m3u8", ignoreCase = true) }
        if (variant != null && text.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val childUrl = runCatching { baseUri.resolve(variant).toString() }.getOrNull() ?: return emptyList()
            return fetchHlsSegments(childUrl, headers, client, depth + 1)
        }
        return lines.filter { !it.startsWith("#") }.mapNotNull { seg ->
            runCatching { baseUri.resolve(seg).toString() }.getOrNull()
        }
    }

    fun stopPreload() {
        preloadJob?.cancel()
        preloadJob = null
        activeUrl = ""
    }

    /** 看完电影、切换电影或超 5 小时后彻底清空磁盘缓存；传入 [expectedGen] 时若已有新会话接管则跳过释放。 */
    fun clear(context: Context, expectedGen: Long? = null) {
        if (expectedGen != null && expectedGen != sessionGen) return
        stopPreload()
        cachedBytes = 0L
        val app = context.applicationContext
        scope.launch {
            synchronized(lock) {
                if (expectedGen != null && expectedGen != sessionGen) return@synchronized
                runCatching { cache?.release() }
                cache = null
                runCatching { cacheDir(app).deleteRecursively() }
            }
            Log.i(TAG, "无限缓冲磁盘缓存已清空")
        }
    }
}
