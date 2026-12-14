package com.aiotvlauncher.data.anime

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.net.NetProxy
import com.aiotvlauncher.data.net.TlsCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 动漫元数据接口（Bangumi 官方 / 社区直连镜像 / B站番剧国内保底）：
 *
 * 自动路由策略（[AnimeSettings.DataSourceMode.AUTO]）：
 * 1. 检测到本机代理或 VPN 时，默认通过本机代理连接官方 Bangumi（`next.bgm.tv/p1` + `api.bgm.tv/v0`）；
 * 2. 无代理设备优先直连 Bangumi 镜像（自定义镜像 → `fxbgm.tv` → `izuko-tv` 每日同步的 `bangumi-mirrors.json`），
 *    并将 `lain.bgm.tv` 封面图自动改写到对应镜像 `lain.<mirror>`；
 * 3. 若上述 Bangumi 链路不可达或上游 5xx，自动无缝降级到 B站官方番剧 API（`api.bilibili.com/pgc/`）保底。
 */
object BangumiApi {

    private const val UA = "NextTV/6.2 (https://github.com/openAnimeFlow/AnimeFlow)"
    private const val BILI_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val FAIL_COOLDOWN_MS = 5 * 60 * 1000L

    /** 每个 `(endpointId:channel)` 的失败冷却时间戳，避免反复等待失效镜像超时。 */
    private val failedBuckets = ConcurrentHashMap<String, Long>()

    /** 最近一次成功使用的通道说明，用于动漫设置页直观展示当前生效线路。 */
    var activeRouteLabel by mutableStateOf("待加载")
        private set

    internal fun isInCooldown(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = failedBuckets[key] ?: return false
        return (nowMs - ts) < FAIL_COOLDOWN_MS
    }

    private fun markFailed(key: String) {
        failedBuckets[key] = System.currentTimeMillis()
    }

    private fun markSucceeded(key: String, label: String) {
        failedBuckets.remove(key)
        activeRouteLabel = label
    }

    /**
     * 按当前模式与本机代理状态计算有序的 Bangumi 候选节点列表。
     * 返回空列表表示直接走国内 B站番剧直连通道。
     */
    internal fun candidateEndpoints(
        mode: AnimeSettings.DataSourceMode = AnimeSettings.dataSourceMode,
        hasProxyOrVpn: Boolean = NetProxy.hasDeviceProxyOrVpn(),
        customMirror: String = AnimeSettings.bangumiMirrorUrl,
    ): List<BangumiMirrorRepo.BangumiEndpoint> = when (mode) {
        AnimeSettings.DataSourceMode.DIRECT_CN -> emptyList()
        AnimeSettings.DataSourceMode.BANGUMI -> buildList {
            BangumiMirrorRepo.buildEndpoint(customMirror, labelPrefix = "自定义镜像")?.let { add(it) }
            add(BangumiMirrorRepo.OFFICIAL)
        }.distinctBy { it.p1Base }
        AnimeSettings.DataSourceMode.BANGUMI_MIRROR -> BangumiMirrorRepo.directMirrors(customMirror)
        AnimeSettings.DataSourceMode.AUTO -> {
            val mirrors = BangumiMirrorRepo.directMirrors(customMirror)
            if (hasProxyOrVpn) {
                (listOf(BangumiMirrorRepo.OFFICIAL) + mirrors).distinctBy { it.p1Base }
            } else {
                mirrors
            }
        }
    }

    internal fun allowBiliFallback(mode: AnimeSettings.DataSourceMode = AnimeSettings.dataSourceMode): Boolean =
        mode != AnimeSettings.DataSourceMode.BANGUMI

    fun clearCache() {
        cachedCalendar = null
        detailCache.clear()
        failedBuckets.clear()
        activeRouteLabel = "待加载"
    }

    data class AnimeSubject(
        val id: Int,
        val name: String,
        val nameCn: String,
        val cover: String?,
        val coverLarge: String?,
        val info: String,
        val score: Double,
        val rank: Int,
        val totalRatings: Int,
        val ratingCounts: List<Int>,
        val metaTags: List<String>,
        val eps: Int,
    ) {
        val displayTitle: String
            get() = nameCn.ifBlank { name }
    }

    data class AnimeEpisode(
        val id: Int,
        val sort: Double,
        val name: String,
        val nameCn: String,
        val duration: String,
        val airdate: String,
        val desc: String,
    ) {
        val codeLabel: String
            get() {
                val n = if (sort > 0 && sort == sort.toInt().toDouble()) {
                    "第${sort.toInt()}话"
                } else if (sort > 0) {
                    "第${sort}话"
                } else {
                    "番外"
                }
                return n
            }

        val displayTitle: String
            get() = nameCn.ifBlank { name }.ifBlank { codeLabel }
    }

    data class AnimeCharacter(
        val id: Int,
        val name: String,
        val nameCn: String,
        val roleName: String,
        val avatar: String?,
    ) {
        val displayName: String get() = nameCn.ifBlank { name }
    }

    data class AnimeDetail(
        val subject: AnimeSubject,
        val summary: String,
        val tags: List<Pair<String, Int>>,
        val infobox: List<Pair<String, String>>,
        val episodes: List<AnimeEpisode>,
        val characters: List<AnimeCharacter>,
        val relations: List<AnimeSubject>,
    )

    data class CalendarDay(
        val weekday: Int,
        val label: String,
        val items: List<AnimeSubject>,
    )

    /** 官方 Bangumi 客户端：优先使用本机系统代理 / App 代理（VPN 模式则透明走 NO_PROXY）。 */
    private val proxyClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .proxySelector(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> {
                    val p = NetProxy.current() ?: NetProxy.deviceSystemProxy()
                    return listOf(p ?: Proxy.NO_PROXY)
                }

                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
            })
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 直连镜像客户端：强制不走代理 + 较短连接超时，失效镜像快速跳过。 */
    private val directMirrorClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** B站番剧国内保底客户端：直连无代理。 */
    private val directClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun clientFor(ep: BangumiMirrorRepo.BangumiEndpoint): OkHttpClient =
        if (ep.useProxy) proxyClient else directMirrorClient

    private var cachedCalendar: List<CalendarDay>? = null
    private val detailCache = ConcurrentHashMap<Int, AnimeDetail>()

    private fun weekdayLabel(day: Int): String = when (day) {
        1 -> "周一"
        2 -> "周二"
        3 -> "周三"
        4 -> "周四"
        5 -> "周五"
        6 -> "周六"
        7 -> "周日"
        else -> "其他"
    }

    private fun routeTag(ep: BangumiMirrorRepo.BangumiEndpoint, suffix: String = ""): String {
        val via = if (ep.useProxy) {
            if (NetProxy.deviceSystemProxy() != null) "本机代理" else "VPN/直连"
        } else {
            "免代理直连"
        }
        return "${ep.label}（$via$suffix）"
    }

    suspend fun calendar(forceRefresh: Boolean = false): Result<List<CalendarDay>> {
        if (!forceRefresh) cachedCalendar?.let { return Result.success(it) }
        return withContext(Dispatchers.IO) {
            runCatching {
                val mode = AnimeSettings.dataSourceMode
                val candidates = candidateEndpoints(mode)
                var lastErr: Throwable? = null
                for (ep in candidates) {
                    val p1Key = "${ep.id}:p1"
                    if (!isInCooldown(p1Key)) {
                        val r1 = runCatching {
                            val body = getText("${ep.p1Base}/calendar", clientFor(ep))
                            parseCalendarJson(body, ep.imageHost)
                        }
                        if (r1.isSuccess && r1.getOrThrow().isNotEmpty()) {
                            markSucceeded(p1Key, routeTag(ep))
                            return@runCatching r1.getOrThrow().also { cachedCalendar = it }
                        }
                        markFailed(p1Key)
                        lastErr = r1.exceptionOrNull()
                    }
                    val v0Key = "${ep.id}:v0_cal"
                    if (!isInCooldown(v0Key)) {
                        val r0 = runCatching {
                            val body = getText("${ep.v0Base}/calendar", clientFor(ep))
                            parseCalendarJson(body, ep.imageHost)
                        }
                        if (r0.isSuccess && r0.getOrThrow().isNotEmpty()) {
                            markSucceeded(v0Key, routeTag(ep, " · v0"))
                            return@runCatching r0.getOrThrow().also { cachedCalendar = it }
                        }
                        markFailed(v0Key)
                        lastErr = r0.exceptionOrNull()
                    }
                }
                if (!allowBiliFallback(mode)) throw (lastErr ?: IllegalStateException("Bangumi 时间表加载失败"))
                val list = biliCalendar()
                activeRouteLabel = if (mode == AnimeSettings.DataSourceMode.DIRECT_CN) {
                    "B站番剧直连（手动）"
                } else {
                    "B站番剧直连（自动保底）"
                }
                list.also { cachedCalendar = it }
            }
        }
    }

    suspend fun trending(limit: Int = 24, offset: Int = 0): Result<List<AnimeSubject>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mode = AnimeSettings.dataSourceMode
                val candidates = candidateEndpoints(mode)
                var lastErr: Throwable? = null
                for (ep in candidates) {
                    val p1Key = "${ep.id}:p1"
                    if (!isInCooldown(p1Key)) {
                        val r1 = runCatching {
                            val body = getText("${ep.p1Base}/trending/subjects?type=2&limit=$limit&offset=$offset", clientFor(ep))
                            parseTrendingJson(body, ep.imageHost)
                        }
                        if (r1.isSuccess && r1.getOrThrow().isNotEmpty()) {
                            markSucceeded(p1Key, routeTag(ep))
                            return@runCatching r1.getOrThrow()
                        }
                        markFailed(p1Key)
                        lastErr = r1.exceptionOrNull()
                    }
                    val v0Key = "${ep.id}:v0_list"
                    if (!isInCooldown(v0Key)) {
                        val r0 = runCatching {
                            val body = getText("${ep.v0Base}/v0/subjects?type=2&sort=rank&limit=$limit&offset=$offset", clientFor(ep))
                            parseRankingJson(body, ep.imageHost)
                        }
                        if (r0.isSuccess && r0.getOrThrow().isNotEmpty()) {
                            markSucceeded(v0Key, routeTag(ep, " · v0"))
                            return@runCatching r0.getOrThrow()
                        }
                        markFailed(v0Key)
                        lastErr = r0.exceptionOrNull()
                    }
                }
                if (!allowBiliFallback(mode)) throw (lastErr ?: IllegalStateException("Bangumi 热门加载失败"))
                val list = biliTrending(limit, offset)
                activeRouteLabel = if (mode == AnimeSettings.DataSourceMode.DIRECT_CN) {
                    "B站番剧直连（手动）"
                } else {
                    "B站番剧直连（自动保底）"
                }
                list
            }
        }

    suspend fun ranking(
        sort: String = "rank",
        year: Int? = null,
        month: Int? = null,
        limit: Int = 24,
        offset: Int = 0,
    ): Result<List<AnimeSubject>> = withContext(Dispatchers.IO) {
        runCatching {
            val mode = AnimeSettings.dataSourceMode
            val candidates = candidateEndpoints(mode)
            var lastErr: Throwable? = null
            val querySuffix = buildString {
                append("?type=2&sort=$sort&limit=$limit&offset=$offset")
                if (year != null && year > 1970) append("&year=$year")
                if (month != null && month in 1..12) append("&month=$month")
            }
            for (ep in candidates) {
                val p1Key = "${ep.id}:p1"
                if (!isInCooldown(p1Key)) {
                    val r1 = runCatching {
                        val body = getText("${ep.p1Base}/subjects$querySuffix", clientFor(ep))
                        parseRankingJson(body, ep.imageHost)
                    }
                    if (r1.isSuccess && r1.getOrThrow().isNotEmpty()) {
                        markSucceeded(p1Key, routeTag(ep))
                        return@runCatching r1.getOrThrow()
                    }
                    markFailed(p1Key)
                    lastErr = r1.exceptionOrNull()
                }
                val v0Key = "${ep.id}:v0_list"
                if (!isInCooldown(v0Key)) {
                    val r0 = runCatching {
                        val body = getText("${ep.v0Base}/v0/subjects$querySuffix", clientFor(ep))
                        parseRankingJson(body, ep.imageHost)
                    }
                    if (r0.isSuccess && r0.getOrThrow().isNotEmpty()) {
                        markSucceeded(v0Key, routeTag(ep, " · v0"))
                        return@runCatching r0.getOrThrow()
                    }
                    markFailed(v0Key)
                    lastErr = r0.exceptionOrNull()
                }
            }
            if (!allowBiliFallback(mode)) throw (lastErr ?: IllegalStateException("Bangumi 排行加载失败"))
            val list = biliRanking(sort, year, limit, offset)
            activeRouteLabel = if (mode == AnimeSettings.DataSourceMode.DIRECT_CN) {
                "B站番剧直连（手动）"
            } else {
                "B站番剧直连（自动保底）"
            }
            list
        }
    }

    suspend fun search(keyword: String, limit: Int = 24, offset: Int = 0): Result<List<AnimeSubject>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return Result.success(emptyList())
        return withContext(Dispatchers.IO) {
            runCatching {
                val mode = AnimeSettings.dataSourceMode
                val candidates = candidateEndpoints(mode)
                var lastErr: Throwable? = null
                val payload = JsonObject().apply {
                    addProperty("keyword", kw)
                    add(
                        "filter",
                        JsonObject().apply {
                            add("type", JsonArray().apply { add(2) })
                        },
                    )
                }.toString()
                val encodedKw = URLEncoder.encode(kw, "UTF-8").replace("+", "%20")

                for (ep in candidates) {
                    val cli = clientFor(ep)
                    val p1Key = "${ep.id}:p1"
                    if (!isInCooldown(p1Key)) {
                        val r1 = runCatching {
                            val body = postJson("${ep.p1Base}/search/subjects?limit=$limit&offset=$offset", payload, cli)
                            parseRankingJson(body, ep.imageHost)
                        }
                        if (r1.isSuccess) {
                            markSucceeded(p1Key, routeTag(ep))
                            return@runCatching r1.getOrThrow()
                        }
                        markFailed(p1Key)
                        lastErr = r1.exceptionOrNull()
                    }
                    val v0Key = "${ep.id}:v0_search"
                    if (!isInCooldown(v0Key)) {
                        val r0 = runCatching {
                            val body = runCatching {
                                postJson("${ep.v0Base}/v0/search/subjects?limit=$limit&offset=$offset", payload, cli)
                            }.getOrElse {
                                getText("${ep.v0Base}/search/subject/$encodedKw?type=2&responseGroup=small&max_results=$limit", cli)
                            }
                            parseRankingJson(body, ep.imageHost)
                        }
                        if (r0.isSuccess) {
                            markSucceeded(v0Key, routeTag(ep, " · v0"))
                            return@runCatching r0.getOrThrow()
                        }
                        markFailed(v0Key)
                        lastErr = r0.exceptionOrNull()
                    }
                }
                if (!allowBiliFallback(mode)) throw (lastErr ?: IllegalStateException("Bangumi 搜索失败"))
                val list = biliSearch(kw, limit)
                activeRouteLabel = if (mode == AnimeSettings.DataSourceMode.DIRECT_CN) {
                    "B站番剧直连（手动）"
                } else {
                    "B站番剧直连（自动保底）"
                }
                list
            }
        }
    }

    suspend fun detail(subjectId: Int): Result<AnimeDetail> {
        detailCache[subjectId]?.let { return Result.success(it) }
        return withContext(Dispatchers.IO) {
            runCatching {
                // 负数 id 来自国内直连（B站番剧 season_id），直接查国内直连详情接口
                if (subjectId < 0) {
                    return@runCatching biliDetail(-subjectId).also { detailCache[subjectId] = it }
                }
                val mode = AnimeSettings.dataSourceMode
                val candidates = candidateEndpoints(mode).ifEmpty {
                    BangumiMirrorRepo.directMirrors() + BangumiMirrorRepo.OFFICIAL
                }
                var lastErr: Throwable? = null
                for (ep in candidates) {
                    val cli = clientFor(ep)
                    val p1Key = "${ep.id}:p1"
                    if (!isInCooldown(p1Key)) {
                        val r1 = runCatching { fetchDetailP1(ep, cli, subjectId) }
                        if (r1.isSuccess) {
                            markSucceeded(p1Key, routeTag(ep))
                            return@runCatching r1.getOrThrow().also { detailCache[subjectId] = it }
                        }
                        markFailed(p1Key)
                        lastErr = r1.exceptionOrNull()
                    }
                    val v0Key = "${ep.id}:v0_detail"
                    if (!isInCooldown(v0Key)) {
                        val r0 = runCatching { fetchDetailV0(ep, cli, subjectId) }
                        if (r0.isSuccess) {
                            markSucceeded(v0Key, routeTag(ep, " · v0"))
                            return@runCatching r0.getOrThrow().also { detailCache[subjectId] = it }
                        }
                        markFailed(v0Key)
                        lastErr = r0.exceptionOrNull()
                    }
                }
                throw (lastErr ?: IllegalStateException("加载番剧详情失败"))
            }
        }
    }

    private suspend fun fetchDetailP1(
        ep: BangumiMirrorRepo.BangumiEndpoint,
        cli: OkHttpClient,
        subjectId: Int,
    ): AnimeDetail = coroutineScope {
        val base = ep.p1Base
        val subjectDef = async { getText("$base/subjects/$subjectId", cli) }
        val epsDef = async { runCatching { getText("$base/subjects/$subjectId/episodes?limit=100&offset=0", cli) }.getOrDefault("") }
        val charsDef = async { runCatching { getText("$base/subjects/$subjectId/characters?limit=24&offset=0", cli) }.getOrDefault("") }
        val relDef = async { runCatching { getText("$base/subjects/$subjectId/relations?type=2&limit=16&offset=0", cli) }.getOrDefault("") }

        val baseDetail = parseDetailJson(subjectDef.await(), ep.imageHost)
        val eps = epsDef.await().takeIf { it.isNotBlank() }?.let { parseEpisodesJson(it) }.orEmpty()
        val chars = charsDef.await().takeIf { it.isNotBlank() }?.let { parseCharactersJson(it, ep.imageHost) }.orEmpty()
        val rels = relDef.await().takeIf { it.isNotBlank() }?.let { parseRelationsJson(it, ep.imageHost) }.orEmpty()

        baseDetail.copy(episodes = eps, characters = chars, relations = rels)
    }

    private suspend fun fetchDetailV0(
        ep: BangumiMirrorRepo.BangumiEndpoint,
        cli: OkHttpClient,
        subjectId: Int,
    ): AnimeDetail = coroutineScope {
        val base = ep.v0Base
        val subjectDef = async { getText("$base/v0/subjects/$subjectId", cli) }
        val epsDef = async { runCatching { getText("$base/v0/episodes?subject_id=$subjectId&limit=100&offset=0", cli) }.getOrDefault("") }
        val charsDef = async { runCatching { getText("$base/v0/subjects/$subjectId/characters", cli) }.getOrDefault("") }
        val relDef = async { runCatching { getText("$base/v0/subjects/$subjectId/subjects", cli) }.getOrDefault("") }

        val baseDetail = parseDetailJson(subjectDef.await(), ep.imageHost)
        val parsedEps = epsDef.await().takeIf { it.isNotBlank() }?.let { parseEpisodesJson(it) }.orEmpty()
        // 若 v0/episodes 上游 502 但条目已知集数，兜底生成标准分集列表以便选集起播
        val eps = if (parsedEps.isNotEmpty()) {
            parsedEps
        } else {
            val count = baseDetail.subject.eps.coerceIn(0, 100)
            (1..count).map { n ->
                AnimeEpisode(
                    id = subjectId * 1000 + n,
                    sort = n.toDouble(),
                    name = "第${n}话",
                    nameCn = "",
                    duration = "",
                    airdate = "",
                    desc = "",
                )
            }
        }
        val chars = charsDef.await().takeIf { it.isNotBlank() }?.let { parseCharactersJson(it, ep.imageHost) }.orEmpty()
        val rels = relDef.await().takeIf { it.isNotBlank() }?.let { parseRelationsJson(it, ep.imageHost) }.orEmpty()

        baseDetail.copy(episodes = eps, characters = chars, relations = rels)
    }

    // ── 国内免代理直连引擎（B站官方番剧 PGC API，国内 80ms 秒开） ────────────────

    private fun biliGet(url: String, cookie: String = ""): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BILI_UA)
            .header("Referer", "https://www.bilibili.com/")
            .header("Accept", "application/json")
            .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
            .get()
            .build()
        directClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("国内番剧接口 HTTP ${resp.code}")
            return resp.body?.string() ?: error("国内番剧接口响应为空")
        }
    }

    private fun biliCalendar(): List<CalendarDay> {
        val body = biliGet("https://api.bilibili.com/pgc/web/timeline?types=1&before=6&after=6")
        return parseBiliTimelineJson(body)
    }

    private fun biliTrending(limit: Int, offset: Int): List<AnimeSubject> {
        val body = biliGet("https://api.bilibili.com/pgc/web/rank/list?day=3&season_type=1")
        return parseBiliRankJson(body).drop(offset).take(limit)
    }

    private fun biliRanking(sort: String, year: Int?, limit: Int, offset: Int): List<AnimeSubject> {
        val order = when (sort) {
            "score", "rank" -> 4
            "heat", "trends" -> 2
            "collects" -> 3
            else -> 4
        }
        val page = (offset / limit.coerceAtLeast(1)) + 1
        val yearParam = if (year != null && year > 1970) {
            java.net.URLEncoder.encode("[${year},${year + 1})", "UTF-8")
        } else "-1"
        val url = "https://api.bilibili.com/pgc/season/index/result" +
            "?order=$order&st=1&sort=0&page=$page&season_type=1&pagesize=$limit&type=1&year=$yearParam"
        val body = biliGet(url)
        return parseBiliIndexJson(body)
    }

    private suspend fun biliSearch(keyword: String, limit: Int): List<AnimeSubject> {
        runCatching { com.aiotvlauncher.data.bili.BiliApi.warmup() }
        val encoded = java.net.URLEncoder.encode(keyword, "UTF-8")
        val cookie = runCatching { com.aiotvlauncher.data.bili.BiliApi.apiHeaders()["Cookie"].orEmpty() }.getOrDefault("")
        val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=media_bangumi&keyword=$encoded&page=1"
        val viaBili = runCatching { parseBiliSearchJson(biliGet(url, cookie)).take(limit) }.getOrDefault(emptyList())
        if (viaBili.isNotEmpty()) return viaBili
        // 若站内搜遇到风控，兜底在热门与排行榜里本地匹配标题
        val pool = runCatching { biliTrending(50, 0) + biliRanking("rank", null, 50, 0) }.getOrDefault(emptyList())
        return pool.distinctBy { it.id }.filter { it.displayTitle.contains(keyword, ignoreCase = true) }.take(limit)
    }

    private fun biliDetail(seasonId: Int): AnimeDetail {
        val body = biliGet("https://api.bilibili.com/pgc/view/web/season?season_id=$seasonId")
        return parseBiliDetailJson(body)
    }

    internal fun parseBiliTimelineJson(json: String): List<CalendarDay> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.get("result")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val byDay = linkedMapOf<Int, MutableList<AnimeSubject>>()
        for (d in 1..7) byDay[d] = mutableListOf()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val dayObj = el.asJsonObject
            val dow = dayObj.int("day_of_week").coerceIn(1, 7)
            val eps = dayObj.get("episodes")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val target = byDay[dow] ?: continue
            for (epEl in eps) {
                if (!epEl.isJsonObject) continue
                val o = epEl.asJsonObject
                val sid = o.int("season_id")
                val title = o.str("title")
                if (sid <= 0 || title.isBlank()) continue
                val cover = httpsUrl(o.str("cover").ifBlank { o.str("square_cover") })
                val info = listOf(o.str("pub_time"), o.str("pub_index")).filter { it.isNotBlank() }.joinToString(" · ")
                if (target.none { it.id == -sid }) {
                    target += AnimeSubject(
                        id = -sid,
                        name = title,
                        nameCn = title,
                        cover = cover,
                        coverLarge = cover,
                        info = info,
                        score = 0.0,
                        rank = 0,
                        totalRatings = 0,
                        ratingCounts = emptyList(),
                        metaTags = listOf("国内直连"),
                        eps = 0,
                    )
                }
            }
        }
        return (1..7).map { d -> CalendarDay(d, weekdayLabel(d), byDay[d].orEmpty()) }
    }

    internal fun parseBiliRankJson(json: String): List<AnimeSubject> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyList()
        return arr.mapIndexedNotNull { idx, el ->
            if (!el.isJsonObject) return@mapIndexedNotNull null
            val o = el.asJsonObject
            val sid = o.int("season_id")
            val title = o.str("title")
            if (sid <= 0 || title.isBlank()) return@mapIndexedNotNull null
            val cover = httpsUrl(o.str("cover"))
            val newEp = o.get("new_ep")?.takeIf { it.isJsonObject }?.asJsonObject
            val score = parseLeadingDouble(o.str("rating"))
            AnimeSubject(
                id = -sid,
                name = title,
                nameCn = title,
                cover = cover,
                coverLarge = cover,
                info = newEp?.str("index_show").orEmpty(),
                score = score,
                rank = o.int("rank").takeIf { it > 0 } ?: (idx + 1),
                totalRatings = 0,
                ratingCounts = emptyList(),
                metaTags = listOf("国内直连"),
                eps = 0,
            )
        }
    }

    internal fun parseBiliIndexJson(json: String): List<AnimeSubject> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.getAsJsonObject("data")?.getAsJsonArray("list") ?: return emptyList()
        return arr.mapIndexedNotNull { idx, el ->
            if (!el.isJsonObject) return@mapIndexedNotNull null
            val o = el.asJsonObject
            val sid = o.int("season_id")
            val title = o.str("title")
            if (sid <= 0 || title.isBlank()) return@mapIndexedNotNull null
            val cover = httpsUrl(o.str("cover"))
            val score = parseLeadingDouble(o.str("score").ifBlank { o.str("order") })
            AnimeSubject(
                id = -sid,
                name = title,
                nameCn = title,
                cover = cover,
                coverLarge = cover,
                info = o.str("index_show"),
                score = score,
                rank = idx + 1,
                totalRatings = 0,
                ratingCounts = emptyList(),
                metaTags = listOf("国内直连"),
                eps = 0,
            )
        }
    }

    internal fun parseBiliSearchJson(json: String): List<AnimeSubject> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.getAsJsonObject("data")?.getAsJsonArray("result") ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val sid = o.int("season_id")
            val title = o.str("title").replace(Regex("<[^>]+>"), "").trim()
            if (sid <= 0 || title.isBlank()) return@mapNotNull null
            val cover = httpsUrl(o.str("cover"))
            val score = o.get("media_score")?.takeIf { it.isJsonObject }?.asJsonObject?.double("score") ?: 0.0
            AnimeSubject(
                id = -sid,
                name = title,
                nameCn = title,
                cover = cover,
                coverLarge = cover,
                info = o.str("index_show").ifBlank { o.str("styles") },
                score = score,
                rank = 0,
                totalRatings = 0,
                ratingCounts = emptyList(),
                metaTags = listOfNotNull(o.str("styles").takeIf { it.isNotBlank() }),
                eps = o.int("ep_size"),
            )
        }
    }

    internal fun parseBiliDetailJson(json: String): AnimeDetail {
        val root = JsonParser.parseString(json).asJsonObject
        val r = root.get("result")?.takeIf { it.isJsonObject }?.asJsonObject ?: error("国内番剧详情为空")
        val sid = r.int("season_id")
        val title = r.str("title")
        val cover = httpsUrl(r.str("cover"))
        val ratingObj = r.get("rating")?.takeIf { it.isJsonObject }?.asJsonObject
        val score = ratingObj?.double("score") ?: 0.0
        val count = ratingObj?.int("count") ?: 0
        val styles = r.get("styles")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { runCatching { it.asString.trim() }.getOrNull()?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        val epsArr = r.get("episodes")?.takeIf { it.isJsonArray }?.asJsonArray
        val episodes = epsArr?.mapIndexedNotNull { idx, el ->
            if (!el.isJsonObject) return@mapIndexedNotNull null
            val ep = el.asJsonObject
            val sortNum = ep.str("title").toDoubleOrNull() ?: (idx + 1).toDouble()
            val durMs = ep.int("duration")
            val durStr = if (durMs > 0) "${durMs / 60000}分钟" else ""
            AnimeEpisode(
                id = ep.int("id"),
                sort = sortNum,
                name = ep.str("show_title").ifBlank { ep.str("title") },
                nameCn = ep.str("long_title").ifBlank { ep.str("show_title") },
                duration = durStr,
                airdate = "",
                desc = "",
            )
        }.orEmpty()
        val relations = r.get("seasons")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val s = el.asJsonObject
            val rSid = s.int("season_id")
            if (rSid <= 0 || rSid == sid) return@mapNotNull null
            val rCover = httpsUrl(s.str("cover"))
            AnimeSubject(
                id = -rSid,
                name = s.str("season_title").ifBlank { title },
                nameCn = s.str("season_title").ifBlank { title },
                cover = rCover,
                coverLarge = rCover,
                info = "",
                score = 0.0,
                rank = 0,
                totalRatings = 0,
                ratingCounts = emptyList(),
                metaTags = emptyList(),
                eps = 0,
            )
        }.orEmpty()
        val publish = r.get("publish")?.takeIf { it.isJsonObject }?.asJsonObject
        val newEp = r.get("new_ep")?.takeIf { it.isJsonObject }?.asJsonObject
        val infobox = buildList {
            publish?.str("pub_time_show")?.takeIf { it.isNotBlank() }?.let { add("开播时间" to it) }
            newEp?.str("desc")?.takeIf { it.isNotBlank() }?.let { add("更新状态" to it) }
            if (styles.isNotEmpty()) add("题材风格" to styles.joinToString(" / "))
            add("数据来源" to "国内直连（免代理）")
        }
        val subject = AnimeSubject(
            id = -sid,
            name = title,
            nameCn = title,
            cover = cover,
            coverLarge = cover,
            info = newEp?.str("desc").orEmpty(),
            score = score,
            rank = 0,
            totalRatings = count,
            ratingCounts = emptyList(),
            metaTags = styles,
            eps = episodes.size,
        )
        return AnimeDetail(
            subject = subject,
            summary = r.str("evaluate"),
            tags = styles.map { it to 0 },
            infobox = infobox,
            episodes = episodes,
            characters = emptyList(),
            relations = relations,
        )
    }

    private fun httpsUrl(raw: String): String? = raw.trim()
        .takeIf { it.isNotBlank() }
        ?.let { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it }

    private fun parseLeadingDouble(raw: String): Double =
        Regex("""(\d+(?:\.\d+)?)""").find(raw)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

    private fun getText(url: String, cli: OkHttpClient = proxyClient): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .get()
            .build()
        cli.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Bangumi HTTP ${resp.code}")
            return resp.body?.string() ?: error("Bangumi 响应为空")
        }
    }

    private fun postJson(url: String, jsonBody: String, cli: OkHttpClient = proxyClient): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .post(jsonBody.toRequestBody(JSON_MEDIA))
            .build()
        cli.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Bangumi 搜索 HTTP ${resp.code}")
            return resp.body?.string() ?: error("Bangumi 搜索响应为空")
        }
    }

    /** 兼容 `/p1/calendar`（JsonObject `"1".."7"`）与 `/calendar`（v0 JsonArray）两种格式。 */
    fun parseCalendarJson(json: String, imageHost: String? = null): List<CalendarDay> {
        val elRoot = JsonParser.parseString(json)
        val result = mutableListOf<CalendarDay>()
        if (elRoot.isJsonArray) {
            for (el in elRoot.asJsonArray) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val day = obj.get("weekday")?.takeIf { it.isJsonObject }?.asJsonObject?.int("id") ?: continue
                if (day !in 1..7) continue
                val items = obj.get("items")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                val subjects = items.mapNotNull { item ->
                    if (!item.isJsonObject) null else parseSubjectObj(item.asJsonObject, imageHost)
                }
                result += CalendarDay(day, weekdayLabel(day), subjects)
            }
            return result.sortedBy { it.weekday }
        }
        val root = elRoot.asJsonObject
        for (day in 1..7) {
            val arr = root.get(day.toString())?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val subjects = mutableListOf<AnimeSubject>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val subjObj = obj.get("subject")?.takeIf { it.isJsonObject }?.asJsonObject ?: obj
                parseSubjectObj(subjObj, imageHost)?.let { subjects += it }
            }
            result += CalendarDay(day, weekdayLabel(day), subjects)
        }
        return result
    }

    fun parseTrendingJson(json: String, imageHost: String? = null): List<AnimeSubject> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val subjObj = o.get("subject")?.takeIf { it.isJsonObject }?.asJsonObject ?: o
            parseSubjectObj(subjObj, imageHost)
        }
    }

    /** 兼容 `/p1` 与 `/v0` 的 `{"data":[...]}` 以及旧搜索接口的 `{"list":[...]}`。 */
    fun parseRankingJson(json: String, imageHost: String? = null): List<AnimeSubject> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: root.get("list")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) null else parseSubjectObj(el.asJsonObject, imageHost)
        }
    }

    fun parseDetailJson(json: String, imageHost: String? = null): AnimeDetail {
        val root = JsonParser.parseString(json).asJsonObject
        val subject = parseSubjectObj(root, imageHost) ?: error("无效的番剧详情")
        val summary = root.str("summary")
        val tags = mutableListOf<Pair<String, Int>>()
        root.get("tags")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (el.isJsonObject) {
                val t = el.asJsonObject
                val name = t.str("name")
                val count = t.int("count")
                if (name.isNotBlank()) tags += name to count
            }
        }
        val infobox = mutableListOf<Pair<String, String>>()
        root.get("infobox")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (el.isJsonObject) {
                val item = el.asJsonObject
                val key = item.str("key")
                val valEl = item.get("values") ?: item.get("value")
                val valueStr = when {
                    valEl == null || valEl.isJsonNull -> ""
                    valEl.isJsonPrimitive -> valEl.asString
                    valEl.isJsonArray -> valEl.asJsonArray.mapNotNull { v ->
                        when {
                            v.isJsonPrimitive -> v.asString
                            v.isJsonObject -> v.asJsonObject.str("v")
                            else -> null
                        }
                    }.filter { it.isNotBlank() }.joinToString("、")
                    else -> ""
                }
                if (key.isNotBlank() && valueStr.isNotBlank()) infobox += key to valueStr
            }
        }
        return AnimeDetail(
            subject = subject,
            summary = summary,
            tags = tags.take(20),
            infobox = infobox.take(16),
            episodes = emptyList(),
            characters = emptyList(),
            relations = emptyList(),
        )
    }

    fun parseEpisodesJson(json: String): List<AnimeEpisode> {
        val elRoot = JsonParser.parseString(json)
        val arr = when {
            elRoot.isJsonArray -> elRoot.asJsonArray
            elRoot.isJsonObject -> elRoot.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val type = o.int("type")
            // 优先展示正片(type=0)与特别篇(type=1)
            if (type > 1) return@mapNotNull null
            AnimeEpisode(
                id = o.int("id"),
                sort = o.double("sort"),
                name = o.str("name"),
                nameCn = o.str("nameCN").ifBlank { o.str("name_cn") },
                duration = o.str("duration"),
                airdate = o.str("airdate"),
                desc = o.str("desc"),
            )
        }.sortedBy { it.sort }
    }

    fun parseCharactersJson(json: String, imageHost: String? = null): List<AnimeCharacter> {
        val elRoot = JsonParser.parseString(json)
        val arr = when {
            elRoot.isJsonArray -> elRoot.asJsonArray
            elRoot.isJsonObject -> elRoot.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val c = o.get("character")?.takeIf { it.isJsonObject }?.asJsonObject ?: o
            val imgs = c.get("images")?.takeIf { it.isJsonObject }?.asJsonObject
            val rawAvatar = imgs?.str("medium")?.ifBlank { imgs.str("large") }?.ifBlank { null }
            val avatar = BangumiMirrorRepo.rewriteImageUrl(rawAvatar, imageHost)
            val roleNum = c.int("role")
            val roleName = o.str("relation").ifBlank {
                when (roleNum) {
                    1 -> "主角"
                    2 -> "配角"
                    else -> "客串"
                }
            }
            val id = c.int("id")
            if (id <= 0) return@mapNotNull null
            AnimeCharacter(
                id = id,
                name = c.str("name"),
                nameCn = c.str("nameCN").ifBlank { c.str("name_cn") },
                roleName = roleName,
                avatar = avatar,
            )
        }
    }

    fun parseRelationsJson(json: String, imageHost: String? = null): List<AnimeSubject> {
        val elRoot = JsonParser.parseString(json)
        val arr = when {
            elRoot.isJsonArray -> elRoot.asJsonArray
            elRoot.isJsonObject -> elRoot.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val subjObj = o.get("subject")?.takeIf { it.isJsonObject }?.asJsonObject ?: o
            parseSubjectObj(subjObj, imageHost)
        }
    }

    private fun parseSubjectObj(o: JsonObject, imageHost: String? = null): AnimeSubject? {
        val id = o.int("id")
        if (id <= 0) return null
        val name = o.str("name")
        val nameCn = o.str("nameCN").ifBlank { o.str("name_cn") }
        if (name.isBlank() && nameCn.isBlank()) return null

        val imgs = o.get("images")?.takeIf { it.isJsonObject }?.asJsonObject
        val rawCover = imgs?.str("common")
            ?.ifBlank { imgs.str("medium") }
            ?.ifBlank { imgs.str("large") }
            ?.ifBlank { null }
        val rawLarge = imgs?.str("large")?.ifBlank { rawCover }
        val cover = BangumiMirrorRepo.rewriteImageUrl(rawCover, imageHost)
        val coverLarge = BangumiMirrorRepo.rewriteImageUrl(rawLarge, imageHost)

        val rating = o.get("rating")?.takeIf { it.isJsonObject }?.asJsonObject
        val countEl = rating?.get("count")
        val counts: List<Int> = when {
            countEl == null || countEl.isJsonNull -> emptyList()
            countEl.isJsonArray -> countEl.asJsonArray.map { runCatching { it.asInt }.getOrDefault(0) }
            countEl.isJsonObject -> {
                val co = countEl.asJsonObject
                (1..10).map { co.int(it.toString()) }
            }
            else -> emptyList()
        }
        val tags = (o.get("metaTags") ?: o.get("meta_tags"))
            ?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
                runCatching { it.asString }.getOrNull()?.takeIf { s -> s.isNotBlank() }
            }.orEmpty()
        val info = o.str("info").ifBlank { o.str("date").ifBlank { o.str("air_date") } }
        val rank = rating?.int("rank")?.takeIf { it > 0 } ?: o.int("rank")

        return AnimeSubject(
            id = id,
            name = name,
            nameCn = nameCn,
            cover = cover,
            coverLarge = coverLarge,
            info = info,
            score = rating?.double("score") ?: 0.0,
            rank = rank,
            totalRatings = rating?.int("total") ?: 0,
            ratingCounts = counts,
            metaTags = tags,
            eps = o.int("eps").takeIf { it > 0 } ?: o.int("total_episodes"),
        )
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun JsonObject.int(key: String): Int =
        runCatching { get(key)?.takeIf { !it.isJsonNull }?.asInt ?: 0 }.getOrDefault(0)

    private fun JsonObject.double(key: String): Double =
        runCatching { get(key)?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0 }.getOrDefault(0.0)
}
