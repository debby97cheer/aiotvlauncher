package com.aiotvlauncher.feature.player

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.CmsApi
import java.util.concurrent.ConcurrentHashMap

/**
 * 连播队列：播放器在「快放完这一集」和「这一集放完了」时，向它要下一集。
 *
 * ## 为什么不直接把「整部剧的所有集」塞进 `Request.lines`
 * `lines` 的语义是「同一条片源的多个清晰度/线路，每条线路里有若干集」。
 * 短剧不一样：每集都要单独解析、单独解密，**集与集之间不是同一条线路的两集**，
 * 而是「同一个剧的第 N 集，各有自己的若干清晰度」。
 *
 * 硬塞进 `lines` 会变成：line = 清晰度，episodes = 全集，但每集的 URL
 * 需要提前全部解析完——1000 集的剧要发 1000 次请求 + 解密 1000 个文件才能开播，
 * 这不现实。
 *
 * 所以抽成 queue：**按需取**。播放器只知道「还有下一集吗、下一集叫什么、给我它的线路」，
 * 至于怎么解析、要不要解密、要不要走缓存，都是实现方（`DramaEpisodeQueue`）的事。
 *
 * ## 缓存约定
 * `load()` 必须可重复调用且结果一致（同一个 URL）。播放器会先预加载一次，
 * 真正切换时如果队列还能给同一份结果，就不必重新下载/解密。
 * [MemoQueue] 是这个约定的通用实现。
 */
interface EpisodeQueue {

    /** 总集数。播放器用它判断「有没有下一集」。 */
    val count: Int

    /**
     * 当前这一集取流需要的请求头（**实时**）。
     *
     * 起播时带进 `PlaybackHub.Request.headers` 的只是会话级快照，短剧每集重新取流时
     * CloudFront 签名 Cookie / Referer 都会变；DataSource 每次新建时读这里换集就能
     * 自动刷新，避免长时间连播后 403。默认空：普通队列没有鉴权头，实现方无需改动。
     */
    val headers: Map<String, String> get() = emptyMap()

    /** 第 [index] 集的显示名，用于 OSD 和进度落库。 */
    fun titleOf(index: Int): String

    /**
     * 这一集能否播放。false 时播放器会跳过它继续找下一集
     * （采集站里常有「第 37 集需付费」这种断点）。
     */
    fun playable(index: Int): Boolean = true

    /**
     * 加载第 [index] 集的线路列表。
     *
     * 允许耗时（解密一集要几秒）——播放器会放在后台协程里调，并显示「正在准备下一集」。
     * 失败时抛异常，播放器负责重试/跳过/提示。
     */
    suspend fun load(index: Int): List<CmsApi.Line>

    /**
     * 这一集可选的清晰度标签（如 "720p"、"1080p"）。
     *
     * 返回空表示"不支持切换清晰度"——普通影视走的是线路切换，
     * 短剧的线路在同一条里，清晰度才是它的维度。
     *
     * 为什么要问队列：只有它知道这一集到底解析出了哪些档。
     */
    suspend fun qualities(index: Int): List<String> = emptyList()

    /**
     * 指定清晰度加载。默认忽略参数，退回 [load]。
     *
     * `quality` 为 null 表示"按默认策略挑一档最高的"。
     */
    suspend fun load(index: Int, quality: String?): List<CmsApi.Line> = load(index)

    /** 当前这一集默认用的清晰度标签（用于播放器按钮显示）。 */
    suspend fun defaultQuality(index: Int): String? = null

    /** 该连播队列是否支持按集拉取自带弹幕（如红果短剧）。 */
    val supportsDanmaku: Boolean get() = false

    /** 按集拉取时间轴弹幕（毫秒级）；不支持或暂无弹幕返回空列表。 */
    suspend fun danmakuOf(index: Int, durationMs: Long = 0L): List<DanmakuItem> = emptyList()
}

/**
 * 带内存缓存的队列包装。
 *
 * 预加载和真正切换是两次 `load()` 调用：预加载把它塞进缓存，
 * 切换时直接命中，避免「预加载白做了、切过去又重新下载解密一遍」。
 *
 * 只缓存最近 [capacity] 集：一部剧上千集，全缓存住会吃掉几百 MB。
 * 预加载只会用到「当前+下一集」，2 集足够。
 */
class MemoQueue(
    private val delegate: EpisodeQueue,
    private val capacity: Int = 3,
) : EpisodeQueue {

    private val cache = ConcurrentHashMap<Int, List<CmsApi.Line>>()
    private val order = ArrayDeque<Int>()

    override val count: Int get() = delegate.count
    override val headers: Map<String, String> get() = delegate.headers
    override val supportsDanmaku: Boolean get() = delegate.supportsDanmaku
    override fun titleOf(index: Int): String = delegate.titleOf(index)
    override fun playable(index: Int): Boolean = delegate.playable(index)

    override suspend fun qualities(index: Int): List<String> = delegate.qualities(index)
    override suspend fun defaultQuality(index: Int): String? = delegate.defaultQuality(index)

    private val danmakuCache = ConcurrentHashMap<Int, List<DanmakuItem>>()

    override suspend fun danmakuOf(index: Int, durationMs: Long): List<DanmakuItem> {
        danmakuCache[index]?.let { return it }
        val items = delegate.danmakuOf(index, durationMs)
        if (items.isNotEmpty()) {
            if (danmakuCache.size > 12) danmakuCache.clear()
            danmakuCache[index] = items
        }
        return items
    }

    override suspend fun load(index: Int, quality: String?): List<CmsApi.Line> {
        // 换清晰度必须重新解析（缓存的是"那一档"的结果，不能混用）。
        //
        // 这里必须显式把 quality 传给 delegate ——
        // 之前写成 `invalidate(index); return load(index)`，
        // 而 load(index) 转手调的是 delegate.load(index)（不带 quality），
        // 于是 DramaEpisodeQueue.currentQuality 从来没被设置过：
        // 用户点 540p，实际仍在播原来的 1080p 流。
        // 表现就是「右上角分辨率不变、媒体信息也不变」——正是用户报的问题。
        if (quality == null) return load(index)
        invalidate(index)
        val lines = delegate.load(index, quality)
        synchronized(order) {
            cache[index] = lines
            order.addLast(index)
            while (order.size > capacity) {
                val evict = order.removeFirst()
                if (evict != index) cache.remove(evict)
            }
        }
        return lines
    }

    override suspend fun load(index: Int): List<CmsApi.Line> {
        cache[index]?.let {
            Log.i(TAG, "第 ${index + 1} 集命中预加载缓存")
            return it
        }
        val lines = delegate.load(index)
        synchronized(order) {
            cache[index] = lines
            order.addLast(index)
            while (order.size > capacity) {
                val evict = order.removeFirst()
                if (evict != index) cache.remove(evict)
            }
        }
        return lines
    }

    /** 手动清理某一集的缓存（例如解密失败后想重来）。 */
    fun invalidate(index: Int) {
        synchronized(order) {
            cache.remove(index)
            order.remove(index)
        }
    }

    fun clear() {
        synchronized(order) {
            cache.clear()
            order.clear()
        }
    }

    private companion object {
        const val TAG = "EpisodeQueue"
    }
}
