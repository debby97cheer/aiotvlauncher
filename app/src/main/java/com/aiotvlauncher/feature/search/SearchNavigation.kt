package com.aiotvlauncher.feature.search

import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.drama.DramaSummary
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.reader.ReaderSearch
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.CmsSearch

/**
 * 系统级搜索的「返回栈」。
 *
 * 搜索页不是 Tab，而是盖在内容上的一层。点结果时会 `searchOpen=false` + 切到对应 Tab，
 * 详情按返回旧实现只回到那个 Tab 的首页 —— 用户想回的是**刚才那份搜索结果**。
 *
 * 这里用一个 App 级标记把两层串起来：
 * ```
 * 点结果      → arm(进入搜索前的 Tab, 目标 Tab)
 * 详情按返回  → consume() → 外壳重新打开搜索页（结果快照还在）
 * 搜索页返回  → close()  → 回到进入搜索前的 Tab
 * ```
 * 标记带 5 分钟 TTL：用户若中途自己切了 Tab，不会在别处按返回时莫名跳回搜索。
 */
object SearchReturnHub {
    var armed: Boolean = false
        private set
    var originTab: String = "APPS"
    var targetTab: String = ""
        private set
    private var armedAt: Long = 0L

    /** 详情页返回时由外壳设置：重新显示搜索页。 */
    var onReturnToSearch: (() -> Unit)? = null

    fun arm(fromTab: String, toTab: String) {
        armed = true
        originTab = fromTab
        targetTab = toTab
        armedAt = System.currentTimeMillis()
    }

    fun clear() {
        armed = false
    }

    /** true 表示这次返回应该回搜索结果页；同时触发外壳回调。 */
    fun consume(): Boolean {
        if (!armed || System.currentTimeMillis() - armedAt > 300_000L) {
            armed = false
            return false
        }
        armed = false
        onReturnToSearch?.invoke()
        return true
    }
}

/**
 * 搜索结果的进程内快照。
 *
 * `SearchScreen` 在 Crossfade 里被关闭后会离开 Composition，`remember` 状态全丢。
 * 与其把十几个状态提升到外壳，不如在搜索完成时存一份快照、重进时恢复：
 * 关键词、七路结果、提示文字、滚动位置都还在，不会重新发请求。
 */
object SearchSession {
    data class Snapshot(
        val keyword: String,
        val movies: List<CmsApi.Item>,
        val hits: List<CmsSearch.Hit>,
        val abbrMatches: List<CmsApi.Item>,
        val abbrQuery: String?,
        val abbrWord: String?,
        val abbrSuggest: List<String>,
        val books: List<ReaderSearch.Hit>,
        val localBooks: List<ReaderSearch.Hit>,
        val bookSources: Int,
        val bookHint: String?,
        val dramas: List<DramaSummary>,
        val dramaHint: String?,
        /**
         * 扩展源结果与提示。
         *
         * 6.x 之前这里漏了这两个字段：从详情按返回、或命中 60 秒缓存时，
         * 「扩展源」分区会整块消失（明明刚搜到过），用户会当成"搜索丢了结果"。
         */
        val providerHits: List<com.aiotvlauncher.data.providers.ProviderSearch.Hit>,
        val providerHint: String?,
        val musicTracks: List<MusicTrack>,
        val musicHint: String?,
        val biliVideos: List<BiliVideo>,
        val biliHint: String?,
        val acfunVideos: List<com.aiotvlauncher.data.acfun.AcFunVideo>,
        val acfunHint: String?,
    )

    var snapshot: Snapshot? = null
    var scrollIndex: Int = 0
    var scrollOffset: Int = 0

    fun clear() {
        snapshot = null
        scrollIndex = 0
        scrollOffset = 0
    }
}

/**
 * 相同关键词的**短时结果缓存**（60 秒 / 最多 6 条，LRU）。
 *
 * ## 为什么需要
 * 搜索一次要打几十个源（采集站 + 扩展 + 短剧 + 书源），即便已经并发 + 分阶段，
 * 用户「搜完 → 点进详情 → 按返回 → 再点一次搜索」「搜索历史里连点两个相近词再点回来」
 * 这些动作都会把整条链路重新打一遍，网络和电视盒子的连接池都被浪费。
 *
 * ## 规则
 * - key 为 `trim().lowercase()`：大小写/首尾空格不产生第二次请求；
 * - 只存**结果快照**（纯数据，不含 Compose 状态），命中后直接铺到界面上；
 * - 60 秒过期，且「重新搜索」按钮 / 下拉刷新会 [bypass] 强制重查——
 *   内容天天变，缓存只用来挡住「刚刚才搜过」这类重复，不做长期陈旧数据源。
 */
object SearchResultCache {

    private const val TTL_MS = 60_000L
    private const val CAPACITY = 6

    private val entries = object : LinkedHashMap<String, Pair<Long, SearchSession.Snapshot>>(
        CAPACITY, 0.75f, true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Pair<Long, SearchSession.Snapshot>>?,
        ): Boolean = size > CAPACITY
    }

    fun keyOf(query: String): String = query.trim().lowercase()

    @Synchronized
    fun get(query: String): SearchSession.Snapshot? {
        val k = keyOf(query)
        val hit = entries[k] ?: return null
        if (System.currentTimeMillis() - hit.first > TTL_MS) {
            entries.remove(k)
            return null
        }
        return hit.second
    }

    @Synchronized
    fun put(query: String, snapshot: SearchSession.Snapshot) {
        entries[keyOf(query)] = System.currentTimeMillis() to snapshot
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
