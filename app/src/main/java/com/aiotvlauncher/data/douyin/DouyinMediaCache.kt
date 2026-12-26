package com.aiotvlauncher.data.douyin

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tmdb.Images
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 抖音视频进程级磁盘缓存 + 滑动窗口预加载器（参考 `yangyu2004/myDV` `MediaCache` & `VideoPreloader`）：
 * - 播放器与预加载器共用同一个 [SimpleCache] 实例，规避多实例锁目录冲突；
 * - [normalizeCacheKey] 剥离抖音 CDN 临时签名参数，确保预加载的片头字节 100% 命中正式播放；
 * - 切视频时后台自动预取下 2 条 + 上 1 条视频的前 2.5 MiB，实现上下滑无缝秒开连播。
 */
@UnstableApi
object DouyinMediaCache {

    private const val TAG = "DouyinCache"
    private const val PRELOAD_BYTES = 2_621_440L // 2.5 MiB：足够覆盖前 4~8 秒流畅起播
    private const val COPY_BUF_SIZE = 64 * 1024

    private val cacheLock = Any()
    @Volatile
    private var simpleCache: SimpleCache? = null
    @Volatile
    private var dbProvider: StandaloneDatabaseProvider? = null

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "DouyinPreload").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val workerBuffer = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(COPY_BUF_SIZE)
    }

    private class PreloadTask(
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val writerRef: AtomicReference<CacheWriter?> = AtomicReference(null),
        @Volatile var future: Future<*>? = null,
    ) {
        fun cancel() {
            cancelled.set(true)
            runCatching { writerRef.get()?.cancel() }
            runCatching { future?.cancel(true) }
        }
    }

    private val taskLock = Any()
    private val pendingTasks = LinkedHashMap<String, PreloadTask>()

    private val cacheKeyFactory = CacheKeyFactory { spec ->
        spec.key ?: normalizeCacheKey(spec.uri.toString())
    }

    fun getCache(context: Context): SimpleCache {
        simpleCache?.let { return it }
        synchronized(cacheLock) {
            simpleCache?.let { return it }
            val appCtx = context.applicationContext
            val dir = File(appCtx.cacheDir, "douyin_video_cache")
            if (!dir.exists()) dir.mkdirs()
            val maxBytes = com.aiotvlauncher.data.prefs.DevicePerf.douyinCacheBytes(appCtx)
            val db = StandaloneDatabaseProvider(appCtx)
            val cache = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(maxBytes), db)
            dbProvider = db
            simpleCache = cache
            Log.i(TAG, "初始化抖音视频缓存：max=${maxBytes / (1024 * 1024)}MB dir=${dir.name}")
            return cache
        }
    }

    fun createCacheDataSourceFactory(
        context: Context,
        upstreamFactory: DataSource.Factory,
    ): CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(getCache(context))
        .setCacheKeyFactory(cacheKeyFactory)
        .setUpstreamDataSourceFactory(upstreamFactory)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /** 预加载滑动窗口：优先预取下 2 条视频，再顺带预取上 1 条，切视频零等待。 */
    fun preloadAround(
        context: Context,
        videos: List<DouyinVideo>,
        currentIndex: Int,
        quality: DouyinVideoQuality,
        decoderStrategy: DouyinDecoderStrategy,
        clientProvider: () -> OkHttpClient,
        cookieProvider: () -> String?,
    ) {
        if (videos.size <= 1) return
        val targets = LinkedHashMap<String, String>()
        // 低配盒子（如 N1）仅预加载下 1 条视频，避免边硬解边多路下载拖垮 CPU 与带宽
        val candidateIndices = if (com.aiotvlauncher.data.prefs.DevicePerf.isLowEnd(context)) {
            listOf(currentIndex + 1)
        } else {
            listOf(currentIndex + 1, currentIndex + 2, currentIndex - 1)
        }
        for (idx in candidateIndices) {
            val video = videos.getOrNull(idx) ?: continue
            val url = DouyinApi.selectVideoUrls(video, quality, decoderStrategy).firstOrNull() ?: continue
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            val key = normalizeCacheKey(url)
            if (key !in targets) targets[key] = url
        }
        if (targets.isEmpty()) return

        val cache = runCatching { getCache(context) }.getOrNull() ?: return
        synchronized(taskLock) {
            // 取消已经滑出窗口的旧任务，避免占满连接池与带宽
            val it = pendingTasks.entries.iterator()
            while (it.hasNext()) {
                val (k, task) = it.next()
                if (k !in targets) {
                    task.cancel()
                    it.remove()
                }
            }
            for ((key, url) in targets) {
                val existing = pendingTasks[key]
                if (existing != null && !existing.cancelled.get()) continue
                val alreadyCached = runCatching { cache.getCachedBytes(key, 0L, PRELOAD_BYTES) }.getOrDefault(0L)
                if (alreadyCached >= PRELOAD_BYTES / 2) continue

                val task = PreloadTask()
                pendingTasks[key] = task
                task.future = executor.submit {
                    if (task.cancelled.get()) return@submit
                    try {
                        val upstream = DouyinStreamDataSource.Factory(
                            clientProvider = clientProvider,
                            cookieProvider = cookieProvider,
                        )
                        val ds = CacheDataSource.Factory()
                            .setCache(cache)
                            .setCacheKeyFactory(cacheKeyFactory)
                            .setUpstreamDataSourceFactory(upstream)
                            .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE or CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                            .createDataSource()
                        val spec = DataSpec.Builder()
                            .setUri(Uri.parse(url))
                            .setKey(key)
                            .setPosition(0L)
                            .setLength(PRELOAD_BYTES)
                            .build()
                        val writer = CacheWriter(ds, spec, workerBuffer.get(), null)
                        task.writerRef.set(writer)
                        if (task.cancelled.get()) {
                            writer.cancel()
                            return@submit
                        }
                        writer.cache()
                    } catch (_: Throwable) {
                        // 预加载为尽力而为，静默忽略网络抖动或取消异常，绝不干扰前台播放
                    }
                }
            }
        }
    }

    fun cancelPreloads() {
        synchronized(taskLock) {
            pendingTasks.values.forEach { it.cancel() }
            pendingTasks.clear()
        }
    }

    private val PATH_SIGNED_PREFIX_REGEX = Regex("^/[0-9a-fA-F]{32}/[0-9a-fA-F]{8}(/video/.*)$")

    private val VOLATILE_QUERY_PARAMS = setOf(
        "x-expires",
        "x-signature",
        "x-tos-signature",
        "x-tos-expires",
        "x-tos-date",
        "x-tos-security-token",
        "sign",
        "signature",
        "_signature",
        "a_bogus",
        "x-bogus",
        "mstoken",
        "ts",
        "timestamp",
        "expires",
        "expire",
        "wssecret",
        "wstime",
        "txsecret",
        "txtime",
        "dy_q",
        "l",
        "req_id",
    )

    /** 归一化缓存 Key：剥离易过期签名参数与路径前缀，使同一视频的预加载与正式播放稳定命中缓存。 */
    fun normalizeCacheKey(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val hasVolatile = (0 until httpUrl.querySize).any { idx ->
            httpUrl.queryParameterName(idx).lowercase(Locale.ROOT) in VOLATILE_QUERY_PARAMS
        }
        val host = httpUrl.host.lowercase(Locale.ROOT)
        val isDouyin = DouyinStreamDataSource.isTrustedDouyinHost(host)
        if (!hasVolatile && !isDouyin) return url

        val defaultPort = HttpUrl.defaultPort(httpUrl.scheme)
        val portSuffix = if (httpUrl.port != defaultPort) ":${httpUrl.port}" else ""
        val rawPath = httpUrl.encodedPath
        val normPath = if (isDouyin) {
            PATH_SIGNED_PREFIX_REGEX.matchEntire(rawPath)?.groupValues?.getOrNull(1) ?: rawPath
        } else {
            rawPath
        }
        val stable = ArrayList<Pair<String, String?>>(httpUrl.querySize)
        for (i in 0 until httpUrl.querySize) {
            val name = httpUrl.queryParameterName(i)
            if (name.lowercase(Locale.ROOT) !in VOLATILE_QUERY_PARAMS) {
                stable += name to httpUrl.queryParameterValue(i)
            }
        }
        stable.sortWith(compareBy<Pair<String, String?>> { it.first }.thenBy { it.second.orEmpty() })
        val q = if (stable.isEmpty()) {
            ""
        } else {
            "?" + stable.joinToString("&") { (k, v) -> if (v == null) k else "$k=$v" }
        }
        return "dy-cache://$host$portSuffix$normPath$q"
    }
}
