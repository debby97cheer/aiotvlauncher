package com.aiotvlauncher.feature.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.CmsApi

/** 首页的一条横滑海报轨。 */
internal data class HomeRail(val title: String, val items: List<CmsApi.Item>)

/**
 * 影视首页的内容快照（进程内只存一份）。
 *
 * ## 为什么需要它
 *
 * 首页的 hero + 海报轨原来只活在 `HomeScreen` 的 `remember` 里。而首页会在两种
 * 很普通的操作下**整页重建**：
 *
 *  · 进详情页 / 分类页 / 站点页 —— 路由切换后 `HomeScreen` 离开组合；
 *  · 切到别的 Tab 再切回来 —— 外壳是 `Crossfade(selected to searchOpen)`，
 *    旧的 Tab 内容在动画结束后被销毁。
 *
 * 重建之后 `LaunchedEffect(site?.key, Tmdb.apiKey)` 会重新跑一遍：8 个分类并行请求、
 * 采集站慢的时候要等十几秒，屏幕上一直是「正在加载首页…」。可数据其实一秒钟前
 * 才刚刚拿到，站点一行没变。这就是「每次返回都重新加载首页」的直接原因。
 *
 * 现在把这份结果存在 App 级对象里，回来时**先用快照出图**，网络请求整段跳过。
 * 只有四种情况会真的重新取数：
 *
 *  1. 换了默认站点（siteKey 不同）；
 *  2. 快照里没有内容（第一次进来）；
 *  3. 有人显式调了 [invalidate]（刷新订阅、切换内置源）；
 *  4. 取数来源变了：填/清 TMDB API Key 后 [Tmdb.hasKey] 与快照记录不一致
 *     —— 否则会拿旧的豆瓣海报当成 TMDB 结果一直复用。
 *
 * ## 为什么用 revision 而不是布尔脏标记
 *
 * [invalidate] 必须能让**已经组合好的** `HomeScreen` 感知到（比如用户在首页右上角
 * 「源设置 → 刷新订阅」，此时首页并没有离开组合）。revision 是 Compose 状态，
 * 被 `remember` / `LaunchedEffect` 当 key 用；快照本身不是状态（写入不触发重组，
 * 避免「写入 → 重组 → 再写入」的循环）。
 */
internal object MediaHomeCache {

    /** TMDB 模式首页海报墙与采集站点无关，统一用固定键缓存，切内置源/订阅不会抹掉分类轨。 */
    const val TMDB_CACHE_KEY = "__tmdb__"

    data class Snapshot(
        val siteKey: String,
        val hero: CmsApi.Item,
        val rails: List<HomeRail>,
        /** 取这份快照时 TMDB 是否启用；与当前 [Tmdb.hasKey] 不一致就作废。 */
        val tmdbEnabled: Boolean,
        /** 今日推荐轮换列表（来自 TMDB `/trending/movie/day`）。 */
        val dailyPicks: List<CmsApi.Item> = emptyList(),
        /** 快照写入时的日期（`yyyy-MM-dd`），跨天自动失效刷新今日推荐。 */
        val dayKey: String = Tmdb.todayIso(),
        /** 是否已完成全部目标分类轨的拉取；false 表示首屏中途快照，下次进入可复用已有轨并补齐其余分类。 */
        val complete: Boolean = true,
    )

    /** 失效计数器。外部主动作废时 +1；`HomeScreen` 把它作为重新取数的 key 之一。 */
    var revision by mutableIntStateOf(0)
        private set

    private var snapshot: Snapshot? = null

    /** 快照写入时刻：超过 [TTL_MS] 就当作过期，重新取数。 */
    private var savedAt = 0L

    /** 快照是在哪个 revision 下写入的：与当前 revision 不一致就说明它已经被作废。 */
    private var revisionAtSave = -1

    /**
     * 快照有效期。
     *
     * 首页是一条「最近更新」的货架，放一整天不刷新就名不副实了。盒子常年不关机，
     * 进程可能活好几天，所以给一个上限；6 小时内的来回切换仍然是零等待。
     */
    private const val TTL_MS = 6 * 60 * 60 * 1000L

    /** 取一份可用于当前站点、且取数来源一致的快照；不匹配/来源变了/已作废/已过期都返回 null。 */
    fun take(siteKey: String?): Snapshot? {
        val key = siteKey ?: return null
        val saved = snapshot ?: return null
        if (saved.siteKey != key) return null
        if (saved.tmdbEnabled != Tmdb.hasKey()) return null
        if (saved.dayKey != Tmdb.todayIso()) return null
        if (saved.rails.isEmpty()) return null
        if (revisionAtSave != revision) return null
        if (System.currentTimeMillis() - savedAt > TTL_MS) return null
        return saved
    }

    /** 取数有结果就写回。空结果不覆盖旧快照：宁可停在旧海报上，也不要回退成空白。 */
    fun put(
        siteKey: String?,
        hero: CmsApi.Item?,
        rails: List<HomeRail>,
        dailyPicks: List<CmsApi.Item> = emptyList(),
        complete: Boolean = true,
    ) {
        val key = siteKey ?: return
        if (hero == null || rails.isEmpty()) return
        val prev = snapshot
        // 不要用更少分类的未完成中间态覆盖同一份已完成快照
        if (prev != null &&
            revisionAtSave == revision &&
            prev.siteKey == key &&
            prev.tmdbEnabled == Tmdb.hasKey() &&
            prev.dayKey == Tmdb.todayIso() &&
            prev.complete &&
            !complete &&
            rails.size < prev.rails.size
        ) {
            return
        }
        snapshot = Snapshot(key, hero, rails, Tmdb.hasKey(), dailyPicks, Tmdb.todayIso(), complete)
        savedAt = System.currentTimeMillis()
        revisionAtSave = revision
    }

    /** 主动作废：下次进入首页重新取数。 */
    fun invalidate() {
        snapshot = null
        savedAt = 0L
        revision++
    }
}

/**
 * 首页的「离开组合后仍要保留」的滚动位置。
 *
 * `LazyListState` 本身不能提到 App 级：切 Tab 的 Crossfade 期间新旧两份内容会同时
 * 存在，同一个 `LazyListState` 被两个列表同时持有会互相打架。所以只存两个数字，
 * 每次组合时用它们初始化一个新的 state。
 */
internal object MediaHomeUi {
    var scrollIndex: Int = 0
    var scrollOffset: Int = 0

    fun rememberPosition(index: Int, offset: Int) {
        scrollIndex = index
        scrollOffset = offset
    }
}
