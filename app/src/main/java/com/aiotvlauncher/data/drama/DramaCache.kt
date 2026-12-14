package com.aiotvlauncher.data.drama

import java.util.concurrent.ConcurrentHashMap

/**
 * 短剧列表的进程内快照。
 *
 * 切 Tab 时 `DramaScreen` 会离开 Composition，`remember` 状态全丢，
 * 旧实现每次回来都重新拉频道 + 首页，导致「切一次等几秒」。
 * 这里按「源 + 配置版本」缓存当前频道与已加载的页，回来先秒显缓存，
 * 只有用户点「刷新」或改了数据源才会重新请求。
 *
 * 只放内存：列表本身可以由接口重新拉，没必要占磁盘；
 * 缓存占用在「设置 → 缓存管理」里按条目数与估算大小展示，可单独清理。
 */
object DramaCache {

    data class Snapshot(
        val channels: List<Pair<String, String>> = emptyList(),
        val channelIndex: Int = 0,
        val items: List<DramaSummary> = emptyList(),
        val page: Int = 1,
        val hasMore: Boolean = false,
        val cursor: String? = null,
    )

    private val map = ConcurrentHashMap<String, Snapshot>()

    fun key(activeId: String, revision: Int): String = "$activeId#$revision"

    fun get(key: String): Snapshot? = map[key]

    fun put(key: String, snapshot: Snapshot) {
        map[key] = snapshot
    }

    fun clear(key: String) {
        map.remove(key)
    }

    fun clearAll() {
        map.clear()
    }

    /** 分类缓存占用的粗略展示用：条目数与估算大小（每条按 1KB 估）。 */
    val entryCount: Int get() = map.values.sumOf { it.items.size }

    fun estimatedBytes(): Long = map.values.sumOf { s ->
        s.items.size * 1024L
    }
}
