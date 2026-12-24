package com.aiotvlauncher.feature.hongguo

import android.content.Context
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.drama.DramaStreamProxy
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.EpisodeQueue
import com.aiotvlauncher.feature.player.MemoQueue
import com.aiotvlauncher.feature.player.PlaybackHub
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Detail
import com.hongguotv.core.MemoryCookies
import com.hongguotv.core.PlaybackShape
import com.hongguotv.core.PlaybackShapeMemory
import com.hongguotv.core.Series
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 红果短剧 Compose 版数据与播放桥接层（直接复用 `hongguo-core` v0.37.7 协议引擎 +
 * NextTV `DramaStreamProxy` 本地 Range 解密代理 + `PlaybackHub` 全屏 Media3 播放器）。
 */
object HongguoEngine {

    private val initialized = AtomicBoolean(false)
    val repo: ContentRepository by lazy {
        val client = TlsCompat.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .cookieJar(MemoryCookies())
            .build()
        ContentRepository(http = client)
    }

    /** 搜索历史（最多保留 12 条）。 */
    private const val PREF_SEARCH = "nexttv_hongguo_ui"
    private const val KEY_HISTORY = "search_history"
    private const val KEY_QUALITY = "preferred_quality"

    /** 详情轻缓存（5 分钟），避免进出同一部剧重复请求。 */
    private val detailCache = ConcurrentHashMap<String, Pair<Long, Detail>>()

    fun ensureInit(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val app = context.applicationContext
        runCatching {
            val shapePrefs = app.getSharedPreferences("playback-shape-v1", Context.MODE_PRIVATE)
            PlaybackShapeMemory.restore(PlaybackShape.parse(shapePrefs.getString("shape", null)))
            PlaybackShapeMemory.onChange = { shape ->
                shapePrefs.edit().apply {
                    if (shape == null) remove("shape") else putString("shape", shape.label)
                }.apply()
            }
        }
    }

    fun preferredQuality(context: Context): Int =
        context.getSharedPreferences(PREF_SEARCH, Context.MODE_PRIVATE).getInt(KEY_QUALITY, 1080)

    fun setPreferredQuality(context: Context, quality: Int) {
        context.getSharedPreferences(PREF_SEARCH, Context.MODE_PRIVATE)
            .edit().putInt(KEY_QUALITY, quality).apply()
    }

    fun loadSearchHistory(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREF_SEARCH, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, "").orEmpty()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }

    fun saveSearchKeyword(context: Context, keyword: String): List<String> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return loadSearchHistory(context)
        val next = (listOf(clean) + loadSearchHistory(context).filterNot { it == clean }).take(12)
        context.getSharedPreferences(PREF_SEARCH, Context.MODE_PRIVATE)
            .edit().putString(KEY_HISTORY, next.joinToString("\n")).apply()
        return next
    }

    fun clearSearchHistory(context: Context) {
        context.getSharedPreferences(PREF_SEARCH, Context.MODE_PRIVATE)
            .edit().remove(KEY_HISTORY).apply()
    }

    suspend fun loadDetail(series: Series, forceRefresh: Boolean = false): Detail = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            detailCache[series.id]?.let { (at, cached) ->
                if (now - at < 5 * 60_000L && cached.episodes.isNotEmpty()) return@withContext cached
            }
        }
        val fresh = repo.detail(series)
        if (fresh.episodes.isNotEmpty()) {
            if (detailCache.size > 48) detailCache.clear()
            detailCache[series.id] = now to fresh
        }
        fresh
    }

    fun libraryIdOf(seriesId: String): String = "hongguo:$seriesId"

    /**
     * 起播指定剧集的第 [episodeIndex] 集，接入 NextTV 全屏 Media3 播放器：
     * - 自动按需通过 [DramaStreamProxy] 边下边解密 CENC 流；
     * - 绑定 [MemoQueue] 实现播完自动连播下一集与提前预加载；
     * - 自动记录进度到 [LibraryStore]（同步到「我的」与桌面「继续观看」）。
     */
    suspend fun playEpisode(
        context: Context,
        detail: Detail,
        episodeIndex: Int,
        maxQuality: Int = preferredQuality(context),
        resumeMs: Long = 0L,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val idx = episodeIndex.coerceIn(0, (detail.episodes.size - 1).coerceAtLeast(0))
            val queue = MemoQueue(
                delegate = HongguoEpisodeQueue(
                    context = context.applicationContext,
                    seriesTitle = detail.series.title,
                    episodeIds = detail.episodes,
                    defaultMaxQuality = maxQuality,
                ),
                capacity = 3,
            )
            val lines = queue.load(idx, "${maxQuality}P")
            // 落盘红果剧集元数据，保证「我的」观看记录与桌面「继续观看」模块正常展示封面与剧名
            runCatching {
                LibraryStore.saveCms(
                    CmsApi.Item(
                        id = libraryIdOf(detail.series.id),
                        name = detail.series.title,
                        pic = detail.series.cover,
                        remarks = detail.series.badge.ifBlank { "共 ${detail.episodes.size} 集" },
                        year = null,
                        area = null,
                        typeName = "红果短剧",
                        desc = detail.series.description,
                        lines = emptyList(),
                    ),
                    kind = MediaKind.DRAMA,
                )
            }
            val req = PlaybackHub.Request(
                title = "${detail.series.title} · 第 ${idx + 1} 集",
                overview = detail.series.description.takeIf { it.isNotBlank() },
                backdrop = detail.series.cover.takeIf { it.isNotBlank() },
                lines = lines,
                lineIndex = 0,
                episodeIndex = 0,
                libraryId = libraryIdOf(detail.series.id),
                kind = MediaKind.DRAMA,
                resumeFromMs = resumeMs,
                queue = queue,
                startEpisodeIndex = idx,
            )
            withContext(Dispatchers.Main) {
                PlaybackHub.open(req)
            }
        }
    }

    /** 供「我的」与桌面「继续观看」点击 `hongguo:<seriesId>` 一键秒播续看。 */
    suspend fun playFromLibrary(
        context: Context,
        seriesId: String,
        title: String,
        cover: String?,
        episodeIndex: Int = 0,
        resumeMs: Long = 0L,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        ensureInit(context)
        runCatching {
            val detail = loadDetail(Series(id = seriesId, title = title, cover = cover.orEmpty()))
            if (detail.episodes.isEmpty()) throw IllegalStateException("该剧暂无可播分集")
            playEpisode(context, detail, episodeIndex, resumeMs = resumeMs).getOrThrow()
        }
    }
}

private class HongguoEpisodeQueue(
    private val context: Context,
    private val seriesTitle: String,
    private val episodeIds: List<String>,
    private val defaultMaxQuality: Int,
) : EpisodeQueue {

    override val count: Int get() = episodeIds.size

    override fun titleOf(index: Int): String = "$seriesTitle · 第 ${index + 1} 集"

    override suspend fun qualities(index: Int): List<String> = listOf("1080P", "720P", "480P")

    override suspend fun defaultQuality(index: Int): String = "${defaultMaxQuality}P"

    override suspend fun load(index: Int): List<CmsApi.Line> = load(index, "${defaultMaxQuality}P")

    override suspend fun load(index: Int, quality: String?): List<CmsApi.Line> = withContext(Dispatchers.IO) {
        val epId = episodeIds.getOrNull(index)
            ?: throw IllegalStateException("集数超出范围（第 ${index + 1} 集）")
        val maxQ = quality?.filter { it.isDigit() }?.toIntOrNull() ?: defaultMaxQuality
        val info = HongguoEngine.repo.stream(epId, maxQuality = maxQ)
        val playUrl = if (info.key != null && info.key!!.isNotEmpty()) {
            val keyHex = info.key!!.joinToString("") { "%02x".format(it) }
            DramaStreamProxy.prepare(context, info.url, keyHex).url
        } else {
            info.url
        }
        val label = info.quality.ifBlank { "${maxQ}P" }
        listOf(
            CmsApi.Line(
                name = "红果 · $label",
                episodes = listOf(CmsApi.Episode(name = "第 ${index + 1} 集", url = playUrl)),
            )
        )
    }
}
