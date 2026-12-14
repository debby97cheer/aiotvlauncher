package com.aiotvlauncher.data.drama

import android.content.Context
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.hongguo.HgWebCatalog
import com.aiotvlauncher.feature.player.PlaybackHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一部短剧看完后的「下一部」决策：优先同名下一季，找不到就随机换一部。
 *
 * ## 季数匹配参考
 * 参考 GitHub `owen800q/samsung-hongguo-drama` 的「查找下一季」与
 * `yangbin1322/hongguo-player` 的「看完自动下一季」思路，按协议自研：
 * - 比较标题时忽略全角半角、大小写、空格与标点；
 * - 季数认「第二季 / 第2季 / 2季 / 二部 / (第二季) / season 2 / S2」；
 * - 括号里的纯年份（2024）不算季数；
 * - 只接受**剧名相同且季号更高**的结果，按季号升序取最近的一季；
 * - 搜索剧名时若结果里已有某一季，再补搜一次最小缺失季。
 *
 * 这里不复用它任何源码，只采用上述公开的行为约定。
 *
 * ## 为什么放在播放器外面
 * 播放器只认识 [com.aiotvlauncher.feature.player.EpisodeQueue]，不认识站源。
 * 换剧要重新 `detail → episodes → 队列首集取流`，这是数据层的活；
 * 本类产出一个全新的 [PlaybackHub.Request]，播放壳按 request 重建即可无缝接上。
 */
object DramaAutoNext {

    private const val TAG = "DramaAutoNext"
    private const val SEARCH_BUDGET_MS = 9_000L
    private const val BUILD_BUDGET_MS = 14_000L
    /** 「选季」浮层列举各季的搜索总预算（含并发补搜缺失季号）。 */
    private const val SEASON_LIST_BUDGET_MS = 15_000L
    /** 同一部剧的季列表缓存 5 分钟，反复开关浮层不重复打搜索接口。 */
    private const val SEASON_CACHE_TTL_MS = 5 * 60_000L

    @Volatile private var app: Context? = null

    /** 选季浮层里的一季。 */
    data class SeasonChoice(
        val id: String,
        val title: String,
        val number: Int,
        val cover: String? = null,
        /** 当前正在播的这一季，浮层里标出来且不可再点。 */
        val isCurrent: Boolean = false,
    )

    @Volatile private var seasonCacheKey = ""
    @Volatile private var seasonCacheAt = 0L
    @Volatile private var seasonCache: List<SeasonChoice> = emptyList()

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** 解析出的剧名与季号；无季标记视为第 1 季。 */
    data class Season(val baseRaw: String, val base: String, val number: Int)

    private val CN_DIGIT = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )

    /** 只匹配带「季/部」的写法，纯数字括号（年份）不会被误判成季。 */
    private val SEASON_PATTERNS = listOf(
        Regex("""[（(]?\s*第\s*([0-9一二三四五六七八九十两]+)\s*[季部]\s*[）)]?"""),
        Regex("""[（(]\s*([0-9一二三四五六七八九十两]+)\s*季\s*[）)]"""),
        Regex("""\b(?:season|s)\s*([0-9]{1,2})\b""", RegexOption.IGNORE_CASE),
        Regex("""([0-9一二三四五六七八九十两]+)\s*季"""),
    )

    private val TRAILING_SEASON = Regex("""[\s(（]*(?:Ⅱ|Ⅱ|III|IV|[2-9])\s*[)）]?\s*$""")

    fun parseSeason(raw: String): Season {
        var number = 1
        var stripped = raw
        for (re in SEASON_PATTERNS) {
            val m = re.find(raw) ?: continue
            val n = number(m.groupValues[1])
            if (n == null || n !in 1..99) continue
            number = n
            stripped = re.replaceFirst(raw, "")
            break
        }
        if (number == 1) {
            val m = TRAILING_SEASON.find(raw)
            if (m != null) {
                val tail = m.value.trim().trim('(', '（', ')', '）')
                number = when (tail.uppercase()) {
                    "Ⅱ" -> 2; "III" -> 3; "IV" -> 4
                    else -> tail.toIntOrNull() ?: 1
                }
                if (number > 1) stripped = raw.substring(0, m.range.first)
            }
        }
        val baseRaw = stripped
            .replace(Regex("""[（(]\s*(?:19|20)\d{2}\s*[）)]"""), "")
            .trim()
            .trim('-', '—', '·', ':', '：', ',', '，')
        return Season(
            baseRaw = baseRaw.ifBlank { raw },
            base = normalize(baseRaw.ifBlank { raw }),
            number = number,
        )
    }

    /** 比较用归一化：全角转半角、去标点空格、小写。 */
    fun normalize(raw: String): String {
        val half = buildString(raw.length) {
            raw.forEach { c ->
                append(
                    when {
                        c.code in 0xFF01..0xFF5E -> (c.code - 0xFEE0).toChar()
                        c == '\u3000' -> ' '
                        else -> c
                    }
                )
            }
        }
        return half.lowercase().filter { it.isLetterOrDigit() }
    }

    private fun number(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        if (s.isEmpty()) return null
        // 「十」是单字但不在 CN_DIGIT 表里，必须先判：
        // 否则会落到下一行返回 null，「第十季」被当成没有季标记的剧名，
        // 归一化后与「持械入宋」不同名，整条被过滤掉（5.7.97 漏第十季的根因）。
        if (s == "十") return 10
        if (s.length == 1) return CN_DIGIT[s[0]]
        val ten = s.indexOf('十')
        if (ten > 0) {
            val hi = CN_DIGIT[s[0]] ?: return null
            val lo = s.substring(ten + 1).firstOrNull()?.let { CN_DIGIT[it] } ?: 0
            return hi * 10 + lo
        }
        if (ten == 0) return 10 + (CN_DIGIT[s.getOrNull(1)] ?: 0)
        return null
    }

    private fun cn(n: Int): String = when (n) {
        2 -> "二"; 3 -> "三"; 4 -> "四"; 5 -> "五"; 6 -> "六"
        7 -> "七"; 8 -> "八"; 9 -> "九"; 10 -> "十"
        else -> n.toString()
    }

    private fun sameBase(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        // 站点常在剧名后加「全集 / 完整版 / 高清」等后缀，允许包含关系
        return a.length >= 6 && b.length >= 6 && (a.contains(b) || b.contains(a))
    }

    private fun bareId(id: String): String =
        id.substringAfterLast(':').substringAfterLast('|')

    /**
     * 返回下一部要播的完整请求；找不到或任一步失败返回 null，
     * 播放器会照旧显示「已看完」提示，绝不因为续播失败而卡住。
     */
    suspend fun nextRequest(currentTitle: String, currentId: String): PlaybackHub.Request? =
        withContext(Dispatchers.IO) {
            if (app == null || currentTitle.isBlank()) return@withContext null
            val cur = parseSeason(currentTitle)
            val exclude = bareId(currentId)

            val picked = withTimeoutOrNull(SEARCH_BUDGET_MS) {
                findNextSeason(cur, exclude) ?: randomPick(exclude)
            }
            val summary = picked ?: run {
                Log.i(TAG, "没找到可续播的剧：$currentTitle")
                return@withContext null
            }

            val src = DramaHub.hongguo() ?: DramaHub.source() ?: return@withContext null
            val req = withTimeoutOrNull(BUILD_BUDGET_MS) {
                runCatching { buildRequest(summary, src) }.getOrNull()
            }
            if (req != null) {
                Log.i(TAG, "续播：${currentTitle} → ${summary.title}（第 ${cur.number} 季之后）")
            }
            req
        }

    private suspend fun findNextSeason(cur: Season, exclude: String): DramaSummary? {
        val pool = LinkedHashMap<String, DramaSummary>()
        val sources = listOfNotNull(DramaHub.source(), DramaHub.hongguo()).distinct()
        val queries = listOf(
            cur.baseRaw,
            "${cur.baseRaw}第${cur.number + 1}季",
            "${cur.baseRaw}第${cn(cur.number + 1)}季",
        )
        for (src in sources) {
            for (q in queries) {
                val items = runCatching { src.search(q, 1).items }.getOrDefault(emptyList())
                items.forEach { if (it.id.isNotBlank()) pool[bareId(it.id)] = it }
            }
            if (pool.size >= 10) break
        }
        return pool.values
            .filter { bareId(it.id) != exclude }
            .map { it to parseSeason(it.title) }
            .filter { (_, s) -> sameBase(s.base, cur.base) && s.number > cur.number }
            .sortedBy { it.second.number }
            .firstOrNull()
            ?.first
    }

    /** 没有同名下一季时，从官网目录随机抽一部（排除当前剧）。 */
    private suspend fun randomPick(exclude: String): DramaSummary? {
        val pool: List<DramaSummary> = runCatching {
            HgWebCatalog.browse(HgWebCatalog.Selection(), (1..8).random()).items
        }.getOrElse {
            val src = DramaHub.source() ?: return@getOrElse emptyList()
            val ch = runCatching { src.channels().randomOrNull() }.getOrNull()
                ?: return@getOrElse emptyList()
            runCatching { src.browse(ch, (1..5).random()).items }.getOrDefault(emptyList())
        }
        return pool
            .filter { bareId(it.id) != exclude && it.title.isNotBlank() }
            .randomOrNull()
    }

    private suspend fun buildRequest(
        summary: DramaSummary,
        src: DramaSource,
        logTag: String = "续播",
    ): PlaybackHub.Request? {
        val ctx = app ?: return null
        val d = src.detail(summary.id)
        val eps = src.episodes(summary.id)
        if (eps.isEmpty()) {
            Log.w(TAG, "${logTag}起播：${summary.title} 目录为空")
            return null
        }
        val q = DramaEpisodeQueue(context = ctx, source = src, episodes = eps, seriesTitle = d.title)
        val lines = q.load(0)
        if (lines.isEmpty()) {
            Log.w(TAG, "${logTag}起播：${summary.title} 首集取流为空")
            return null
        }
        return PlaybackHub.Request(
            title = d.title,
            overview = d.description ?: summary.description,
            backdrop = d.cover ?: summary.cover,
            lines = lines,
            lineIndex = 0,
            episodeIndex = 0,
            libraryId = "drama:${d.id}",
            kind = MediaKind.DRAMA,
            queue = q,
            startEpisodeIndex = 0,
            headers = q.lastHeaders,
            danmakuEnabled = if (q.supportsDanmaku) {
                com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.enabled(ctx)
            } else {
                false
            },
            danmakuConfig = if (q.supportsDanmaku) {
                com.aiotvlauncher.data.drama.hongguo.DramaDanmakuPrefs.config(ctx)
            } else {
                com.aiotvlauncher.feature.player.DanmakuConfig()
            },
        )
    }

    /**
     * 列出同名剧的所有季（含当前季），供播放器「选季」浮层。
     *
     * 和 [nextRequest] 的区别：那个只要「下一季」且失败就静默放弃；
     * 这个要给用户看完整列表，所以：
     * - 当前剧先塞进池子，站源搜不到也至少显示「正在播放」这一季；
     * - 先走官网搜索接口按 `totalPages` 动态翻页（上限 20 页、分批并发），
     *   季号连续且后面不再冒出新季才早停；实测「持械入宋」的第六/八/十季
     *   只在 page=2，SDK 搜索拿不到，重名剧多时正季还可能在更后面；
     * - 官网接口不可达时，退回 SDK 搜索 + 按缺失季号并发补搜（中文/阿拉伯数字两种写法）；
     * - 同一季号只留一个（优先当前剧、其次标题明确带季标记者），按季号升序。
     */
    suspend fun seasonChoices(currentTitle: String, currentId: String): List<SeasonChoice> =
        withContext(Dispatchers.IO) {
            if (app == null || currentTitle.isBlank()) return@withContext emptyList()
            val cur = parseSeason(currentTitle)
            val exclude = bareId(currentId)
            val key = cur.base + "|" + exclude
            val hit: List<SeasonChoice>? = synchronized(this@DramaAutoNext) {
                seasonCache.takeIf {
                    seasonCacheKey == key &&
                        System.currentTimeMillis() - seasonCacheAt < SEASON_CACHE_TTL_MS
                }
            }
            if (!hit.isNullOrEmpty()) return@withContext hit

            val pool = LinkedHashMap<String, DramaSummary>()
            if (exclude.isNotBlank()) {
                pool[exclude] = DramaSummary(id = currentId, title = currentTitle)
            }
            val sources = listOfNotNull(DramaHub.source(), DramaHub.hongguo()).distinct()
            withTimeoutOrNull(SEASON_LIST_BUDGET_MS) {
                suspend fun searchAll(q: String) {
                    for (src in sources) {
                        val items = runCatching { src.search(q, 1).items }.getOrDefault(emptyList())
                        // 下面的补搜是并发的，写池子必须加锁。
                        synchronized(pool) {
                            items.forEach { if (it.id.isNotBlank()) pool[bareId(it.id)] = it }
                        }
                    }
                }
                fun knownSeasons(): List<Int> = synchronized(pool) {
                    pool.values
                        .map { parseSeason(it.title) }
                        .filter { sameBase(it.base, cur.base) }
                        .map { it.number }
                }

                // 官网搜索接口真能翻页：按 totalPages 动态翻（上限 20 页、5 页一批并发）。
                // 同名/衍生剧很多时正季可能排在后面，所以早停条件放着两条：
                // 已发现季号从 1 连续到最大季，且这一批没再冒出新季。
                var lastSeasonCount = -1
                var stableBatches = 0
                HgWebCatalog.searchSeries(
                    cur.baseRaw,
                    maxPages = 20,
                    shouldStop = { collected ->
                        val nums = collected
                            .map { parseSeason(it.title) }
                            .filter { sameBase(it.base, cur.base) }
                            .map { it.number }
                            .toSet()
                        val max = nums.maxOrNull() ?: 0
                        val continuous = max > 0 && (1..max).all { it in nums }
                        if (continuous && nums.size == lastSeasonCount) stableBatches++
                        else stableBatches = 0
                        lastSeasonCount = nums.size
                        continuous && stableBatches >= 1
                    },
                ).forEach { summary ->
                    if (summary.id.isNotBlank()) {
                        synchronized(pool) { pool[bareId(summary.id)] = summary }
                    }
                }
                searchAll(cur.baseRaw)
                val found = knownSeasons().toSet()
                val maxN = (found.maxOrNull() ?: cur.number).coerceAtMost(20)
                // 官网接口不可达时的兜底：按已发现的最大季号把中间缺的季并发补回来。
                // 优先补当前季之后的，再补前面的；最多 8 个季号、每个两种写法。
                val missing = (1..maxN).filter { it !in found }
                    .sortedBy { if (it > cur.number) it - cur.number else 100 + it }
                    .take(8)
                val queries = missing.flatMap { n ->
                    listOf("${cur.baseRaw}第${n}季", "${cur.baseRaw}第${cn(n)}季")
                }
                queries.map { q -> async { searchAll(q) } }.awaitAll()
            }

            val list: List<SeasonChoice> = pool.values
                .map { it to parseSeason(it.title) }
                .filter { (_, s) -> sameBase(s.base, cur.base) }
                .groupBy { it.second.number }
                .map { (n, group) ->
                    // 同季号只留一条：优先当前剧；其次标题里明确写了「第 N 季」的
                    // （官网搜索会混进「持械入宋」这种无标记的合集/衍生条目，
                    // 它归一化后也同名，但点进去未必是这一季）；最后才比标题长度。
                    val best = group.minByOrNull { (summary, season) ->
                        val current = if (bareId(summary.id) == exclude) 0 else 1
                        val noSeasonMark = if (season.baseRaw == summary.title.trim()) 1 else 0
                        current * 10_000 + noSeasonMark * 1_000 + summary.title.length
                    }!!.first
                    SeasonChoice(
                        id = best.id,
                        title = best.title,
                        number = n,
                        cover = best.cover,
                        isCurrent = bareId(best.id) == exclude,
                    )
                }
                .sortedBy { it.number }

            synchronized(this@DramaAutoNext) {
                seasonCacheKey = key
                seasonCacheAt = System.currentTimeMillis()
                seasonCache = list
            }
            Log.i(TAG, "选季：${currentTitle} → ${list.size} 季 ${list.map { it.number }}")
            list
        }

    /**
     * 按用户选中的季构造全新播放请求。
     * 季可能来自另一个站源，逐个试当前源与红果源；全失败返回 null，
     * 浮层显示可重试的提示，而不是让整个播放器报错。
     */
    suspend fun requestForSeason(choice: SeasonChoice): PlaybackHub.Request? =
        withContext(Dispatchers.IO) {
            if (app == null) return@withContext null
            val summary = DramaSummary(id = choice.id, title = choice.title, cover = choice.cover)
            val sources = listOfNotNull(DramaHub.source(), DramaHub.hongguo()).distinct()
            var result: PlaybackHub.Request? = null
            // 红果取流会按设备会话质量间歇拒绝（日志「凭证无效 / 空 200」），
            // 重新注册后下一次往往就成。换季时旧播放器还在预加载下一集，
            // 两个取流抢同一会话更容易撞上，所以整体重试三轮而不是一次判死。
            repeat(3) { attempt ->
                if (result != null) return@repeat
                for (src in sources) {
                    if (result != null) break
                    val req = withTimeoutOrNull(BUILD_BUDGET_MS) {
                        runCatching { buildRequest(summary, src, "选季") }
                            .onFailure { Log.w(TAG, "选季起播异常：${it.message}") }
                            .getOrNull()
                    }
                    if (req != null) {
                        Log.i(
                            TAG,
                            "选季切换：${choice.title}（第 ${choice.number} 季，第 ${attempt + 1} 次尝试）",
                        )
                        result = req
                    }
                }
                if (result == null && attempt < 2) delay(900)
            }
            if (result == null) {
                Log.w(TAG, "选季切换失败：${choice.title}，三次起播都没拿到可播线路")
            }
            result
        }
}
