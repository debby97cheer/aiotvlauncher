package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.runtime.AntiBot
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeContext
import com.aiotvlauncher.data.providers.ProviderSearch
import com.aiotvlauncher.data.providers.SourceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 跨采集站 + 跨扩展源找片源。
 *
 * 详情页面对的是 TMDB 条目（只有元数据，没有播放地址），要拿片名去各站搜。
 *
 * ## 两路并起
 * 1. **采集站**：订阅配置里 `type == 0` 的站点，走苹果CMS `ac=videolist&wd=`；
 * 2. **扩展源**：Aniyomi / CloudStream / Stremio / spider / JS 这些 `SourceProvider`，
 *    走「搜索目录 → 条目 → 展开剧集 → 取流」。
 *
 * 以前只做第 1 路，所以「装了 200 个扩展却搜不到任何东西」——扩展源根本没被查过。
 *
 * ## 片名是最大的坑
 * TMDB 的标题常常带副标题：「生化危机：爆发夜」。采集站里存的往往只有主标题
 * 「生化危机」，用全名去搜就是 0 条。所以这里对每个站点按 [titleVariants]
 * 依次重试，命中一条能对上分就停，不会把变体全跑一遍。
 */
object SourceFinder {

    private const val TAG = "SourceFinder"

    private val STREAM_EXT = listOf(".mp4", ".m4v", ".flv", ".mkv", ".ts", ".mpd")

    /** 单站搜索的变体上限：全名、去括号、主标题…再多就是无脑重试了。 */
    private const val MAX_VARIANTS = 4

    /** 单个扩展源的总预算（搜索 + 展开 + 取流）。 */
    private const val PROVIDER_TIMEOUT_MS = 15_000L

    /** 一条可播线路。episodes 是这个线路下的全部分集。 */
    data class Row(
        val id: String,
        val siteName: String,
        val siteKey: String,
        val lineName: String,
        val episodes: List<CmsApi.Episode>,
        /** 扩展源给的线路类型标签（HLS / 直链 / 磁力…）；null 时按 URL 推断。 */
        val tagOverride: String? = null,
        /** 扩展源给的说明（"共 12 集，这里只解析第 1 集"这类）。 */
        val noteOverride: String? = null,
        /** 取流需要的请求头（Cookie / Referer / token）。空表示裸请求。 */
        val headers: Map<String, String> = emptyMap(),
    ) {
        val url: String get() = episodes.firstOrNull()?.url.orEmpty()
        val episodeCount: Int get() = episodes.size

        /**
         * 采集站经常把「网页播放页」也塞进 vod_play_url（形如 https://xxx.com/play/abc123），
         * 这种地址 ExoPlayer 是打不开的。真正能直接起播的是 .m3u8 / .mp4 这类媒体地址，
         * 提前分辨出来，界面按类型标注，播放器失败时也能优先换到真直链。
         */
        val isStream: Boolean
            get() {
                if (tagOverride != null) return tagOverride != "网页"
                val u = url.lowercase()
                if (u.isBlank()) return false
                return u.contains(".m3u8") || STREAM_EXT.any { u.substringBefore('?').endsWith(it) }
            }

        val kind: String
            get() = tagOverride ?: when {
                !isStream -> "网页"
                url.contains(".m3u8", ignoreCase = true) -> "HLS"
                else -> "直链"
            }

        val note: String
            get() = noteOverride ?: if (isStream) "采集直链 · 不写入媒体库，仅作为兜底播放源"
            else "网页播放页 · 可能无法直接播放，建议换一条"
    }

    /** 一个站点（或一个扩展源）一组的搜索结果。 */
    data class Group(
        val siteName: String,
        val rows: List<Row>,
    )

    /**
     * 并发搜索所有采集站 + 所有扩展源，每拿到一组就回调一次（在主线程）。
     * 返回时给出按线路数排序的完整结果。
     */
    suspend fun find(
        title: String,
        year: String?,
        maxConcurrency: Int = 10,
        onGroup: (Group) -> Unit,
    ): List<Group> = coroutineScope {
        if (title.isBlank()) return@coroutineScope emptyList()

        val collected = java.util.Collections.synchronizedList(ArrayList<Group>())
        val gate = Semaphore(maxConcurrency.coerceIn(2, 24))

        fun publish(group: Group?) {
            if (group == null || group.rows.isEmpty()) return
            collected += group
            onGroup(group)
        }

        // 采集站与扩展源统一并发搜索，并用 Semaphore 限制并发上限，避免低配 4 核盒子瞬间被几十路请求打满 CPU。
        val sites = TvBoxStore.playSites
        val providers = runCatching { ProviderSearch.providers() }.getOrDefault(emptyList())
        if (sites.isEmpty()) {
            Log.i(TAG, "没有可直连的采集站（订阅为空或全是需要运行时的站）")
        }
        val jobs = ArrayList<kotlinx.coroutines.Deferred<Unit>>(sites.size + providers.size)
        for (site in sites) {
            jobs += async(Dispatchers.IO) {
                val group = gate.withPermit {
                    withTimeoutOrNull(10_000L) {
                        runCatching { searchSite(site, title, year) }
                            .onFailure { Log.d(TAG, "${site.name} 搜索失败：${it.message}") }
                            .getOrNull()
                    }
                }
                if (group != null) withContext(Dispatchers.Main) { publish(group) }
            }
        }
        for (provider in providers) {
            jobs += async(Dispatchers.IO) {
                val group = gate.withPermit {
                    runCatching { searchProvider(provider, title, year) }
                        .onFailure { Log.d(TAG, "${provider.key} 取源失败：${it.message}") }
                        .getOrNull()
                }
                if (group != null) withContext(Dispatchers.Main) { publish(group) }
            }
        }
        jobs.awaitAll()

        Log.i(
            TAG,
            "「$title」→ ${collected.size} 组、${collected.sumOf { it.rows.size }} 条线路" +
                "（采集站 ${sites.size} 个 / 扩展源 ${providers.size} 个）",
        )
        collected.sortedByDescending { it.rows.size }
    }

    /**
     * 一条线路都没搜到时，给用户看的原因（UI 直接显示）。
     *
     * 三种情况必须分开说，否则用户会以为是「站点全挂了」：
     * 1. **未解锁 + 没有订阅**：我们按门控根本没有片源可用 —— 这是功能边界，不是故障；
     * 2. 有来源但全失败：站点接口失效 / 网络不通，建议换订阅或稍后重试；
     * 3. 有扩展源但没取到流：多半是扩展自身解析或站点反爬失败，去看日志。
     */
    fun emptyReason(): String {
        val unlocked = com.aiotvlauncher.data.gate.HiddenGate.unlocked
        val hasSubs = TvBoxStore.subs.isNotEmpty()
        val sites = TvBoxStore.playSites.size
        val providers = runCatching {
            com.aiotvlauncher.data.providers.ProviderSearch.providers().size
        }.getOrDefault(0)
        return when {
            sites == 0 && providers == 0 && !unlocked && !hasSubs ->
                "没有可用片源：未解锁高级模式，也还没有添加订阅源（设置 → 高级功能，或 影视 → 源设置 → 添加订阅）"
            sites == 0 && providers == 0 ->
                "没有可用片源：当前订阅里没有可直连的采集站，也没有可用的扩展源"
            providers > 0 && sites == 0 ->
                "只有扩展源可用，但都没取到线路。多为站点反爬或扩展解析失败，可换一个扩展或看日志"
            else ->
                "所有来源都没有返回可播线路（$sites 个采集站 / $providers 个扩展源）：接口可能已失效，换一条订阅或稍后重试"
        }
    }

    // ───────────────────── 采集站 ─────────────────────

    private suspend fun searchSite(site: TvBoxSite, title: String, year: String?): Group? {
        // 片名变体：全名搜不到时退到主标题。每次都先看这页有没有能对上分的条目，
        // 对上就停，不把 4 个变体全跑一遍（否则一个站要发 4 个请求）。
        var best: CmsApi.Item? = null
        var bestScore = 0
        for (variant in titleVariants(title)) {
            val page = runCatching { CmsApi.search(site, variant) }.getOrNull() ?: break
            val playable = page.items.filter { it.lines.isNotEmpty() }
            if (playable.isEmpty()) continue
            val candidate = playable.maxByOrNull { matchScore(title, year, it) } ?: continue
            val score = matchScore(title, year, candidate)
            if (score > bestScore) {
                best = candidate
                bestScore = score
            }
            // 80 分以上（含互相包含）就够好了，再换变体也很难更准
            if (bestScore >= 80) break
        }
        val picked = best ?: return null
        // 阈值从 40 降到 25：译名/副标题不同的同一部片（如「奥本海默」vs
        // 「Oppenheimer 奥本海默」）以前会被整站丢掉，宁可多给一条让用户自己挑。
        if (bestScore < 25) return null

        // 采集站的 m3u8 / mp4 常在 CDN 上按 Referer + UA 防盗链，裸请求会 403。
        // TVBox 的 playerContent 会返回 header，我们这条 type 0 链路以前什么都没带，
        // 于是「搜到线路但播放器打不开」。这里按站点接口域名派生一份默认头。
        // 5.7.4：走运行时上下文的统一反爬策略。默认仍只给同源 Referer + 浏览器 UA，
        // 与这里原有的取值完全一致；遇到拦截页时才会在别的链路上升级成完整浏览器头。
        val playHeaders = AntiBot.headersFor(site.api, emptyMap(), TvBoxRuntimeContext.current())
        val rows = picked.lines.mapIndexedNotNull { idx, line ->
            if (line.episodes.isEmpty()) null
            else Row(
                id = "${site.key}#$idx",
                siteName = site.name,
                siteKey = site.key,
                lineName = line.name,
                episodes = line.episodes,
                headers = playHeaders,
            )
        }
        if (rows.isEmpty()) return null
        return Group(site.name, rows.sortedByDescending { it.isStream })
    }

    // ───────────────────── 扩展源 ─────────────────────

    /**
     * 一个扩展源：搜 → 选最像的条目 → 展开剧集 → 取第 1 集的流。
     *
     * 为什么不把每一集都取一遍：取流是网络请求，一部 100 集的剧会打出 100 个请求，
     * 面板要等几十秒。这里只解析第一集，界面上如实标注「共 N 集，这里只解析第 1 集」，
     * 想看别的集去扩展页。
     */
    private suspend fun searchProvider(provider: SourceProvider, title: String, year: String?): Group? =
        withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
            val catalog = com.aiotvlauncher.data.providers.ProviderSearch.searchCatalogOf(provider)
                ?: return@withTimeoutOrNull null
            val keyword = titleVariants(title).first()
            val hits = provider.entries(catalog, 1, keyword).take(6)
            if (hits.isEmpty()) return@withTimeoutOrNull null

            val best = hits.maxByOrNull { nameScore(title, it.title) } ?: return@withTimeoutOrNull null
            if (nameScore(title, best.title) < 25) return@withTimeoutOrNull null

            val episodes = runCatching { provider.expand(best) }.getOrDefault(emptyList())
            val target = episodes.firstOrNull() ?: best
            val streams = runCatching { provider.streams(target) }
                .getOrElse {
                    Log.d(TAG, "${provider.key} 取流失败：${it.message}")
                    emptyList()
                }
                .filter { it.playable }
            if (streams.isEmpty()) return@withTimeoutOrNull null

            val epLabel = if (episodes.isEmpty()) "正片" else target.title.ifBlank { "第 1 集" }
            val note = when {
                episodes.size > 1 -> "扩展源 · 共 ${episodes.size} 集，这里只解析「$epLabel」；更多集数去扩展页"
                else -> "扩展源 · ${provider.label} · ${provider.key.substringBefore(':')}"
            }
            val rows = streams.mapIndexed { i, s ->
                Row(
                    id = "${provider.key}#$i",
                    siteName = provider.label,
                    siteKey = provider.key,
                    lineName = buildString {
                        append(epLabel)
                        if (s.name.isNotBlank()) append(" · ").append(s.name)
                        if (streams.size > 1 && s.name.isBlank()) append("线路 ").append(i + 1)
                    },
                    episodes = listOf(CmsApi.Episode(name = epLabel, url = s.url.orEmpty())),
                    tagOverride = s.tag,
                    noteOverride = note,
                    headers = s.headers,
                )
            }
            Log.i(TAG, "扩展 ${provider.key} 命中「${best.title}」→ ${rows.size} 条线路")
            Group("扩展 · ${provider.label}", rows)
        }

    // ───────────────────── 片名匹配 ─────────────────────

    /**
     * 片名变体。
     *
     * 「生化危机：爆发夜」在采集站里通常叫「生化危机」或「生化危机：爆发夜(2026)」，
     * 全名直搜经常 0 条 —— 这就是"以前能搜到、现在搜不到"的典型原因之一。
     */
    fun titleVariants(raw: String): List<String> {
        val t = raw.trim()
        if (t.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        out += t
        out += t.replace(Regex("""[（(【\[].*?[）)】\]]"""), "").trim()
        for (sep in listOf("：", ":", " - ", "—", "－", "·")) {
            val head = t.substringBefore(sep).trim()
            if (head.length >= 2) out += head
        }
        out += t.replace(Regex("第[一二三四五六七八九十0-9]+季"), "").trim()
        return out.filter { it.length >= 2 }.distinct().take(MAX_VARIANTS)
    }

    /**
     * 片名匹配分：完全同级 100，互相包含 80，其余按公共字符比例给分。
     * 年份差太多直接砍掉——同名不同片的坑很常见（《三体》剧版/动画版/电影版）。
     */
    private fun matchScore(query: String, year: String?, item: CmsApi.Item): Int {
        val score = nameScore(query, item.name)
        if (score == 0) return 0
        val diff = runCatching {
            kotlin.math.abs((year?.toIntOrNull() ?: 0) - (item.year?.toIntOrNull() ?: 0))
        }.getOrDefault(0)
        // 年份不符从扣 30 降到扣 15：扣太狠会让「同名不同版本」直接低于阈值而全丢
        return if (year != null && item.year != null && diff > 2) score - 15 else score
    }

    /** 只比片名，不看年份（扩展源返回里年份字段经常是空的）。 */
    fun nameScore(query: String, candidate: String): Int {
        val a = normalize(query)
        val b = normalize(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0
        return when {
            a == b -> 100
            a.contains(b) || b.contains(a) -> 80
            else -> {
                val common = a.filter { it in b }.length
                val ratio = common.toDouble() / maxOf(a.length, b.length)
                // 分级给分：近似译名/带副标题的片名以前一律 0 分被整组丢弃
                when {
                    ratio >= 0.75 -> 60
                    ratio >= 0.5 -> 40
                    else -> 0
                }
            }
        }
    }

    fun normalize(raw: String): String = raw
        .replace(Regex("""[（(【\[].*?[）)】\]]"""), "")
        .replace(Regex("(?i)\\b(4k|1080p|720p|hdr|web-?dl|bluray)\\b"), "")
        .replace(Regex("第[一二三四五六七八九十0-9]+季"), "")
        .replace(Regex("(国语|粤语|英语|日语|韩语|中字|双字|全集|完结)版?"), "")
        .replace(Regex("[\\s·:：\\-—]"), "")
        .lowercase()
        .trim()
}

/** 浏览器 UA 与 Referer 派生统一由 [AntiBot] 提供（API 请求仍走 [Http.UA]）。 */
