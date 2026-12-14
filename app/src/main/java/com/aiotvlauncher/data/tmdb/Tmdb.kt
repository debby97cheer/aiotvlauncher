package com.aiotvlauncher.data.tmdb

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.Http
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TMDB 元数据。
 *
 * 采集站给的名字经常带"第X季""国语版"这类后缀，直接搜命中率不高，
 * 所以先做一次名字清洗，再按 年份接近 + 长度接近 打分选最佳结果。
 * 所有请求走系统代理（模拟器/电视上就是全局 http_proxy）。
 */
object Tmdb {

    const val API_BASE = "https://api.themoviedb.org/3"

    /** 开源版不内置个人 TMDB API Key，请用户在「设置 → 网络与刮削 → 元数据」中填写自己的 v3 Key。 */
    const val DEFAULT_API_KEY = ""

    /**
     * 当前生效的 TMDB API Key（v3 auth，32 位十六进制）。
     *
     * 未单独保存自定义 key 时默认使用 [DEFAULT_API_KEY]；
     * 读回在 [loadProxy]（首次启动/冷启动统一读配置），写入在 [saveApiKey]。
     */
    var apiKey by mutableStateOf(DEFAULT_API_KEY)
        private set

    /**
     * 内置中转（TMDB 官方备用域名 api.tmdb.org）。
     *
     * 为什么要内置：api.themoviedb.org 在国内直连必超时（TLS 阶段就被掐），
     * 而 `image.tmdb.org` 是能直连的（实测 404 = 通了）。所以只把 **API** 换到
     * api.tmdb.org 就够了 —— 实测直连 `GET /3/configuration` 返回 200，
     * 不需要代理、不需要用户自己搭反代。
     *
     * 这是"开箱可用"的默认通路（[ROUTE_BUILTIN]）：电视上装代理软件对普通用户太难，
     * 而自建中转（[ROUTE_RELAY]）仍然保留给想完全自控的人。
     */
    const val BUILTIN_RELAY = "https://api.tmdb.org"

    /**
     * 内置图片中转（tmdb.quswer.com）。
     *
     * 实测（2026-11，PC 与 N1 均不挂代理）：
     * - API：`https://api.tmdb.org/3/configuration?api_key=...` 返回 200，
     *   所以元数据那边不用动；`api.themoviedb.org` 直连 14 秒超时。
     * - 图片：`https://image.tmdb.org/t/p/w500/...` 在 PC 上 200，但在电视网络里
     *   常被 DNS/SNI 掐掉，表现就是「TMDB key 填了、影视页却全是灰块」。
     *   `https://tmdb.quswer.com/image/w500/...` 经 Cloudflare + CloudFront 回源，
     *   同一张海报实测 200 / 81KB JPEG，国内直连可达。
     *
     * 注意路径形状与官方不同：官方是 `/t/p/{size}{path}`，这里是
     * `/image/{size}{path}`（不带 `t/p`）。[imageBase] 已按通路分别返回，
     * [posterUrl] 的拼接不用改。
     */
    const val BUILTIN_IMAGE_RELAY = "https://tmdb.quswer.com/image"

    /** 0 = 官方域名（配代理）、1 = 自建中转、2 = 内置中转（api.tmdb.org，默认）。 */
    const val ROUTE_OFFICIAL = 0
    const val ROUTE_RELAY = 1
    const val ROUTE_BUILTIN = 2
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p"
    private const val PREF = "nexttv_prefs"
    private const val KEY_PROXY = "tmdb_proxy"
    private const val KEY_RELAY = "tmdb_relay"
    private const val KEY_ROUTE = "tmdb_route"
    private const val KEY_API_KEY = "tmdb_api_key"

    /**
     * 出厂种子值：模拟器上 10.0.2.2 就是宿主机回环，mihomo/clash 默认混合口是 7890。
     *
     * 为什么需要"种子"：装机验证时踩过一个很实际的坑——重装 APK 之后
     * SharedPreferences 被清空，代理地址变成空串，于是首页所有海报都取不到（TMDB
     * 图片域名直连不通），用户看到的是整片空白，而不是一条"请配置代理"的提示。
     * 现在首次启动（键不存在）就写入这个种子，重装即恢复，不用再手动填一遍。
     */
    private const val SEED_EMULATOR = "10.0.2.2:7890"

    /**
     * 自动探测顺序。前三个是模拟器映射宿主机的常见端口
     * （7890 混合 / 7891 http / 7892 socks），后两个对应"代理装在电视本机"
     * 和"代理装在路由器"两种真机形态。探测只打 TMDB 的 configuration 接口，
     * 成功即保存——用户不必知道自己的代理端口是多少。
     */
    private val AUTO_CANDIDATES = listOf(
        "10.0.2.2:7890",
        "10.0.2.2:7891",
        "10.0.2.2:7892",
        "127.0.0.1:7890",
    )

    /**
     * TMDB 专用代理（形如 "10.0.2.2:7890"）。
     * 只作用于 api/image.tmdb.org——不能设成系统全局代理，否则本地/局域网的采集站和 NAS 全会被劫走。
     */
    var proxy by mutableStateOf("")
        private set

    /**
     * 通路：0 = 官方域名（走 [proxy] 代理），1 = 自建中转（阿里云/腾讯云函数、Cloudflare Worker…）。
     *
     * 为什么要有 1：TMDB 的两个域名在国内直连不通，而电视上装代理软件对普通用户太难。
     * 用户可以在阿里云函数计算/腾讯云 SCF 上部署一个 20 行的反向代理，把域名填进来，
     * 之后 api/image 都走这个域名——不依赖本机代理，也不用改 DNS。
     */
    var route by mutableStateOf(0)
        private set

    /** 中转根地址，例如 `https://tmdb.xxx.cn`（末尾不要带 /）。 */
    var relayBase by mutableStateOf("")
        private set

    /** 实际请求用的 API 根。 */
    fun apiBase(): String = when {
        route == ROUTE_RELAY && relayBase.isNotBlank() -> relayBase.trimEnd('/') + "/3"
        route == ROUTE_BUILTIN -> BUILTIN_RELAY + "/3"
        else -> API_BASE
    }

    /**
     * 实际请求用的图片根。
     *
     * 内置通路改为走 [BUILTIN_IMAGE_RELAY] 的图片反代：官方 `image.tmdb.org`
     * 在电视网络里不挂代理常常取不到，而 quswer 的图片反代国内直连可用。
     * 自建中转仍按官方形状 `/t/p` 拼；用户手动切回官方通路（配了代理）时也用官方域名。
     */
    fun imageBase(): String = when {
        route == ROUTE_RELAY && relayBase.isNotBlank() -> relayBase.trimEnd('/') + "/t/p"
        route == ROUTE_BUILTIN -> BUILTIN_IMAGE_RELAY
        else -> IMAGE_BASE
    }

    /** 上一次 [autoDetect] 的结论，设置页直接显示，省一次点击。 */
    var lastDetect by mutableStateOf<String?>(null)
        private set

    fun loadProxy(context: Context) {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val saved = p.getString(KEY_PROXY, null)
        if (saved == null) {
            // 键不存在 = 首次安装 / 升级后重装。写入种子并落盘，
            // 保证「影视首页能出海报」这个默认体验不需要用户先跑一趟设置页。
            val seed = if (isEmulator()) SEED_EMULATOR else ""
            proxy = seed
            p.edit().putString(KEY_PROXY, seed).apply()
        } else {
            proxy = saved
        }
        val savedKey = p.getString(KEY_API_KEY, null)?.trim().orEmpty()
        apiKey = savedKey
        relayBase = p.getString(KEY_RELAY, "").orEmpty()
        // 首次安装默认走「内置中转」：不依赖代理也能出海报（见 BUILTIN_RELAY）
        route = p.getInt(KEY_ROUTE, ROUTE_BUILTIN).coerceIn(0, 2)
        if (route == ROUTE_RELAY && relayBase.isBlank()) route = ROUTE_BUILTIN
    }

    /** 是否配置了 key。没配时所有 TMDB 请求短路，避免打一串必失败的无效请求。 */
    fun hasKey(): Boolean = apiKey.length >= 16

    /** 用户填写并保存自己的 TMDB API Key（留空即清除）。 */
    fun saveApiKey(context: Context, value: String) {
        apiKey = value.trim()
        cache.clear()
        railCache.clear()
        dailyCache = null
        TmdbDetail.clear()
        TmdbPerson.clear()
        lastDetect = null
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_API_KEY, apiKey).apply()
    }

    /** 切换通路：0 官方 / 1 自建中转 / 2 内置中转。 */
    fun saveRoute(context: Context, value: Int) {
        route = value.coerceIn(0, 2)
        if (route == ROUTE_RELAY && relayBase.isBlank()) route = ROUTE_BUILTIN
        cache.clear()
        railCache.clear()
        dailyCache = null
        TmdbDetail.clear()
        TmdbPerson.clear()
        TrailerFinder.clear()
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putInt(KEY_ROUTE, route).apply()
    }

    fun saveRelay(context: Context, base: String, useRelay: Boolean) {
        relayBase = base.trim().trimEnd('/')
        route = if (useRelay && relayBase.isNotBlank()) ROUTE_RELAY else ROUTE_OFFICIAL
        cache.clear()
        railCache.clear()
        dailyCache = null
        TmdbDetail.clear()
        TmdbPerson.clear()
        TrailerFinder.clear()
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RELAY, relayBase)
            .putInt(KEY_ROUTE, route)
            .apply()
    }

    fun saveProxy(context: Context, value: String) {
        val cleaned = value.trim()
        proxy = cleaned
        cache.clear()
        railCache.clear()
        dailyCache = null
        TmdbDetail.clear()
        TmdbPerson.clear()
        TrailerFinder.clear()
        // 采集站兜底代理跟着 TMDB 代理走：改完设置立刻生效，
        // 不用等下次冷启动（原来只有 MainActivity 里赋值，改完当次仍走旧值）。
        Http.fallbackProxy = cleaned.takeIf { it.isNotBlank() }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROXY, cleaned).apply()
    }

    private fun isEmulator(): Boolean {
        val fp = android.os.Build.FINGERPRINT.orEmpty()
        val model = android.os.Build.MODEL.orEmpty()
        return fp.startsWith("generic") || fp.contains("emulator") ||
            model.contains("sdk", true) || model.contains("Emulator", true) ||
            android.os.Build.PRODUCT.contains("sdk", true)
    }

    /**
     * 逐个探测候选代理，第一个能取到 TMDB 配置的就写回配置。
     *
     * 顺序里先试"当前已保存的地址"，再试候选：用户手工填过的地址如果还有效，
     * 不该被自动探测覆盖成别的。
     *
     * @param includeGateway 是否把当前网络的默认网关也加进候选（真机 + 路由器上跑代理的场景）。
     * @return 探测成功的地址；全失败返回 null（此时保留原配置不变）。
     */
    suspend fun autoDetect(context: Context, includeGateway: Boolean = true): String? {
        if (!hasKey()) { lastDetect = "未配置 API Key"; return null }
        val list = buildList {
            proxy.takeIf { it.isNotBlank() }?.let { add(it) }
            addAll(AUTO_CANDIDATES)
            if (includeGateway) gatewayHost(context)?.let { gw ->
                add("$gw:7890")
                add("$gw:7891")
            }
        }.distinct()

        for (candidate in list) {
            val ok = runCatching {
                val body = Http.getText(
                    "${apiBase()}/configuration?api_key=$apiKey",
                    timeoutMs = 3500,
                    proxy = candidate,
                )
                body.contains("images")
            }.getOrDefault(false)
            if (ok) {
                saveProxy(context, candidate)
                lastDetect = candidate
                return candidate
            }
        }
        lastDetect = ""
        return null
    }

    /** 当前网络的默认网关。代理跑在路由器上时，它就是 tmdb 的唯一出口。 */
    private fun gatewayHost(context: Context): String? = runCatching {
        // ConnectivityManager.activeNetwork 是 API 23；5.x 上不做网关探测，
        // 代理改为手填（设置 → 元数据）。
        if (android.os.Build.VERSION.SDK_INT < 23) return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return null
        val network = cm.activeNetwork ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        lp.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }
            ?.gateway?.hostAddress
    }.getOrNull()

    private val cache = HashMap<String, CmsApi.Item?>()

    /** 接口结果缓存的条数（「设置 → 缓存管理」展示用）。 */
    fun cacheSize(): Int = synchronized(cache) { cache.size }

    /** 只清元数据缓存，不动任何用户数据。 */
    fun clearCache() {
        synchronized(cache) { cache.clear() }
        railCache.clear()
        dailyCache = null
        TmdbDetail.clear()
        TmdbPerson.clear()
        TrailerFinder.clear()
    }

    fun posterUrl(path: String?, size: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "${imageBase()}/$size$it" }

    fun backdropUrl(path: String?, size: String = "w1280"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "${imageBase()}/$size$it" }

    suspend fun testConnection(): Result<String> = runCatching {
        if (!hasKey()) return@runCatching "未配置 API Key：请先在上方「API Key」里填写并保存"
        val url = "${apiBase()}/configuration?api_key=$apiKey"
        val body = Http.getText(url, timeoutMs = 10_000, proxy = proxy.takeIf { it.isNotBlank() })
        if (body.contains("images")) "TMDB 连接正常" else "TMDB 返回异常"
    }

    /**
     * 用片名 + 年份去 TMDB 找对应条目，把海报/背景图/评分/简介补到 item 上。
     * 找不到就原样返回——宁可不美化，也不能把错误的元数据贴上去。
     */
    suspend fun enrich(item: CmsApi.Item): CmsApi.Item {
        if (!hasKey()) return item
        val key = "${item.name}|${item.year}"
        if (cache.containsKey(key)) return cache[key] ?: item

        val query = cleanTitle(item.name)
        if (query.length < 2) {
            cache[key] = null
            return item
        }

        val info = runCatching { search(query, item.year) }.getOrNull()
        val enriched = if (info == null || info.rating == null && info.backdrop == null) {
            item
        } else {
            item.copy(
                pic = posterUrl(info.poster) ?: item.pic,
                backdrop = backdropUrl(info.backdrop),
                rating = info.rating,
                // TMDB 分单独留一份：条目原本的 rating 可能是豆瓣分（豆瓣榜单进来的），
                // 只写 rating 会把来源标签和数值搞混，详情页也就画不出两个角标。
                tmdbRating = info.rating,
                desc = info.overview?.takeIf { it.length > 12 } ?: item.desc,
                tmdbId = info.id,
                isTv = info.isTv,
                year = item.year ?: info.year,
            )
        }
        cache[key] = enriched.takeIf { it !== item }
        return enriched
    }

    private data class Info(
        val id: Int,
        val isTv: Boolean,
        val title: String,
        val overview: String?,
        val poster: String?,
        val backdrop: String?,
        val rating: Double?,
        val year: String?,
    )

    private suspend fun search(query: String, year: String?): Info? {
        if (!hasKey()) return null
        val url = buildUrl(
            "${apiBase()}/search/multi",
            mapOf(
                "api_key" to apiKey,
                "language" to "zh-CN",
                "include_adult" to "false",
                "query" to query,
            ),
        )
        val root = JSONObject(Http.getText(url, timeoutMs = 10_000, proxy = proxy.takeIf { it.isNotBlank() }))
        val results = root.optJSONArray("results") ?: return null

        var best: Info? = null
        var bestScore = 0.0
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val mediaType = o.optString("media_type")
            if (mediaType != "movie" && mediaType != "tv") continue

            val title = o.str("title") ?: o.str("name") ?: continue
            val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
            val score = score(query, year, title, date)
            if (score <= bestScore) continue

            bestScore = score
            best = Info(
                id = o.optInt("id"),
                isTv = mediaType == "tv",
                title = title,
                overview = o.str("overview"),
                poster = o.str("poster_path"),
                backdrop = o.str("backdrop_path"),
                rating = o.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let {
                    (it * 10).toInt() / 10.0
                },
                year = date.take(4).ifBlank { null },
            )
        }
        return best?.takeIf { bestScore >= 60 && (it.poster != null || it.backdrop != null) }
    }

    /** 名称相似度（0–80）+ 年份接近（0–20）。低于 60 分直接丢掉。 */
    private fun score(query: String, year: String?, title: String, date: String): Double {
        val a = query.replace(" ", "").lowercase()
        val b = title.replace(" ", "").lowercase()
        if (a.isEmpty() || b.isEmpty()) return 0.0

        val nameScore = when {
            a == b -> 80.0
            a.contains(b) || b.contains(a) -> 62.0
            else -> {
                val common = a.filter { it in b }.length
                if (common.toDouble() / a.length >= 0.7) 55.0 else 0.0
            }
        }
        if (nameScore == 0.0) return 0.0

        val yearScore = if (year.isNullOrBlank() || date.isBlank()) {
            // 没有年份信息时给个中性分，避免把不同年份的同名片顶上来
            8.0
        } else {
            val left = year.toIntOrNull() ?: 0
            val right = date.take(4).toIntOrNull() ?: 0
            val diff = kotlin.math.abs(left - right)
            when {
                diff == 0 -> 20.0
                diff <= 1 -> 14.0
                diff <= 3 -> 6.0
                else -> -20.0
            }
        }
        return nameScore + yearScore
    }

    /** 去掉"第X季 / 国语版 / 1080P / 全集"这类尾巴，提高检索命中率。 */
    private fun cleanTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(?i)\\[[^]]*]"), " ")
        s = s.replace(Regex("""[（(【\[].*?[）)】\]]"""), " ")
        s = s.replace(Regex("(?i)\\b(4k|1080p|720p|hdr|web-?dl|bluray)\\b"), " ")
        s = s.replace(Regex("第[一二三四五六七八九十0-9]+季"), " ")
        s = s.replace(Regex("(国语|粤语|英语|日语|韩语|中字|双字|全集|完结|更新至.*)版?"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    /** org.json 的坑：optString 遇到 JSON null 会返回字符串 "null"，必须显式判断。 */
    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && it != "null" }
    }

    private fun buildUrl(base: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            k + "=" + URLEncoder.encode(v, "UTF-8")
        }
        return if (base.contains('?')) "$base&$query" else "$base?$query"
    }

    // ---------- 首页片单 / 分类 ----------

    data class Rail(val title: String, val items: List<CmsApi.Item>)

    /** 一个分类 = 一条 TMDB 查询。path 里可以自带 query。 */
    data class Category(
        val title: String,
        val path: String,
        val isTv: Boolean,
    )

    /**
     * 分类清单，对齐原版 NextTGTV 的首页分组。
     * 全部走 TMDB 的 trending / popular / now_playing / top_rated / discover。
     */
    val categories: List<Category> = listOf(
        Category("本周热门", "/trending/movie/week", false),
        Category("热门电影", "/movie/popular", false),
        Category("正在上映", "/movie/now_playing", false),
        Category("高分电影", "/movie/top_rated", false),
        Category("即将上映", "/movie/upcoming", false),
        Category("热门剧集", "/tv/popular", true),
        Category("高分剧集", "/tv/top_rated", true),
        Category("国产剧", "/discover/tv?with_origin_country=CN&sort_by=popularity.desc", true),
        Category("港台剧", "/discover/tv?with_origin_country=HK%7CTW&sort_by=popularity.desc", true),
        Category("韩剧", "/discover/tv?with_origin_country=KR&sort_by=popularity.desc", true),
        Category("日剧", "/discover/tv?with_origin_country=JP&sort_by=popularity.desc", true),
        Category("欧美剧", "/discover/tv?with_origin_country=US%7CGB&sort_by=popularity.desc", true),
        Category("热门综艺", "/discover/tv?with_genres=10764&sort_by=popularity.desc", true),
        Category("国产综艺", "/discover/tv?with_genres=10764&with_origin_country=CN&sort_by=popularity.desc", true),
        Category("日韩综艺", "/discover/tv?with_genres=10764&with_origin_country=JP%7CKR&sort_by=popularity.desc", true),
        Category("国漫", "/discover/tv?with_genres=16&with_origin_country=CN&sort_by=popularity.desc", true),
        Category("日漫", "/discover/tv?with_genres=16&with_origin_country=JP&sort_by=popularity.desc", true),
        Category("欧美动画", "/discover/tv?with_genres=16&with_origin_country=US%7CGB&sort_by=popularity.desc", true),
        Category("动作", "/discover/movie?with_genres=28&sort_by=popularity.desc", false),
        Category("科幻", "/discover/movie?with_genres=878&sort_by=popularity.desc", false),
        Category("悬疑", "/discover/movie?with_genres=9648&sort_by=popularity.desc", false),
        Category("喜剧", "/discover/movie?with_genres=35&sort_by=popularity.desc", false),
        Category("恐怖", "/discover/movie?with_genres=27&sort_by=popularity.desc", false),
        Category("纪录片", "/discover/movie?with_genres=99&sort_by=popularity.desc", false),
    )

    private val railCache = HashMap<String, Pair<Long, List<CmsApi.Item>>>()
    private var dailyCache: Triple<String, Long, List<CmsApi.Item>>? = null
    private const val RAIL_TTL_MS = 10 * 60 * 1000L

    fun todayIso(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /**
     * 影视首页顶部「今日推荐」：走 TMDB `/trending/movie/day`，优先挑选已上映、有高清横版剧照、
     * 有评分且带简介的电影排在最前，避免还没上映的预告片占领首屏。
     */
    suspend fun loadDailyPicks(limit: Int = 10): List<CmsApi.Item> {
        if (!hasKey()) return emptyList()
        val today = todayIso()
        dailyCache?.let { (day, time, data) ->
            if (day == today && System.currentTimeMillis() - time < RAIL_TTL_MS && data.isNotEmpty()) {
                return data.take(limit)
            }
        }
        val url = buildUrl(
            "${apiBase()}/trending/movie/day",
            mapOf("api_key" to apiKey, "language" to "zh-CN", "page" to "1"),
        )
        val body = Http.getText(
            url,
            timeoutMs = 12_000,
            proxy = proxy.takeIf { it.isNotBlank() },
            totalBudgetMs = 12_000,
        )
        val items = parseDailyPicksJson(body, todayIso = today, imageBase = imageBase(), limit = limit)
        if (items.isNotEmpty()) {
            dailyCache = Triple(today, System.currentTimeMillis(), items)
        }
        return items
    }

    internal fun parseDailyPicksJson(
        json: String,
        todayIso: String = todayIso(),
        imageBase: String = imageBase(),
        limit: Int = 10,
    ): List<CmsApi.Item> {
        val root = JsonParser.parseString(json).asJsonObject
        val results = root.get("results")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()

        data class Ranked(val tier: Int, val index: Int, val item: CmsApi.Item)

        val ranked = ArrayList<Ranked>()
        for (index in 0 until results.size()) {
            val el = results.get(index)
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            if (o.gsonBool("adult")) continue
            val id = o.gsonInt("id")
            if (id <= 0) continue
            val title = o.gsonStr("title") ?: o.gsonStr("name") ?: continue
            val posterPath = o.gsonStr("poster_path") ?: continue
            val backdropPath = o.gsonStr("backdrop_path")
            val releaseDate = o.gsonStr("release_date").orEmpty()
            val overview = o.gsonStr("overview")
            val rating = o.gsonDouble("vote_average")
                .takeIf { it > 0 }
                ?.let { (it * 10).toInt() / 10.0 }

            val item = CmsApi.Item(
                id = "tmdb:$id",
                name = title,
                pic = "$imageBase/w500$posterPath",
                remarks = null,
                year = releaseDate.take(4).ifBlank { null },
                area = null,
                typeName = "电影",
                desc = overview,
                lines = emptyList(),
                rating = rating,
                backdrop = backdropPath?.let { "$imageBase/w1280$it" },
                tmdbId = id,
                isTv = false,
                ratingSource = if (rating != null) "TMDB" else null,
                tmdbRating = rating,
            )

            val released = releaseDate.isNotBlank() && releaseDate <= todayIso
            val hasBackdrop = backdropPath != null
            val hasOverview = !overview.isNullOrBlank()
            val tier = when {
                hasBackdrop && released && rating != null && rating >= 6.0 && hasOverview -> 0
                hasBackdrop && released && rating != null -> 1
                hasBackdrop -> 2
                else -> 3
            }
            ranked += Ranked(tier = tier, index = index, item = item)
        }

        return ranked
            .sortedWith(compareBy<Ranked> { it.tier }.thenBy { it.index })
            .map { it.item }
            .distinctBy { it.id }
            .take(limit)
    }

    private fun JsonObject.gsonStr(key: String): String? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        return el.asString.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun JsonObject.gsonInt(key: String): Int {
        val el = get(key) ?: return 0
        return if (el.isJsonPrimitive) runCatching { el.asInt }.getOrDefault(0) else 0
    }

    private fun JsonObject.gsonDouble(key: String): Double {
        val el = get(key) ?: return 0.0
        return if (el.isJsonPrimitive) runCatching { el.asDouble }.getOrDefault(0.0) else 0.0
    }

    private fun JsonObject.gsonBool(key: String): Boolean {
        val el = get(key) ?: return false
        return if (el.isJsonPrimitive) runCatching { el.asBoolean }.getOrDefault(false) else false
    }

    /** 取某个分类的第一页（首页横滑轨用）。带 10 分钟缓存，避免来回切 Tab 反复请求。 */
    suspend fun loadRail(category: Category): List<CmsApi.Item> {
        railCache[category.title]?.let { (time, data) ->
            if (System.currentTimeMillis() - time < RAIL_TTL_MS) return data
        }
        val items = fetchList(category.path, category.isTv, page = 1).first
        if (items.isNotEmpty()) railCache[category.title] = System.currentTimeMillis() to items
        return items
    }

    /** 分类页：分页取，返回 (条目, 总页数)。 */
    suspend fun page(category: Category, page: Int): Pair<List<CmsApi.Item>, Int> =
        fetchList(category.path, category.isTv, page)

    private suspend fun fetchList(path: String, isTv: Boolean, page: Int): Pair<List<CmsApi.Item>, Int> {
        if (!hasKey()) return emptyList<CmsApi.Item>() to 1
        val url = buildUrl(
            "${apiBase()}$path",
            mapOf("api_key" to apiKey, "language" to "zh-CN", "page" to page.toString()),
        )
        val root = JSONObject(
            Http.getText(
                url,
                timeoutMs = 8_000,
                proxy = proxy.takeIf { it.isNotBlank() },
                totalBudgetMs = 8_000,
            )
        )
        val results = root.optJSONArray("results") ?: return emptyList<CmsApi.Item>() to 1
        val items = (0 until results.length()).mapNotNull { i ->
            val o = results.optJSONObject(i) ?: return@mapNotNull null
            val title = o.str("title") ?: o.str("name") ?: return@mapNotNull null
            val poster = o.str("poster_path") ?: return@mapNotNull null
            val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
            CmsApi.Item(
                id = "tmdb:${o.optInt("id")}",
                name = title,
                pic = posterUrl(poster),
                remarks = null,
                year = date.take(4).ifBlank { null },
                area = null,
                typeName = if (isTv) "剧集" else "电影",
                desc = o.str("overview"),
                lines = emptyList(),
                rating = o.optDouble("vote_average", 0.0).takeIf { it > 0 }
                    ?.let { (it * 10).toInt() / 10.0 },
                backdrop = backdropUrl(o.str("backdrop_path")),
                tmdbId = o.optInt("id").takeIf { it > 0 },
                isTv = isTv,
            )
        }
        val totalPages = root.optInt("total_pages", 1).coerceIn(1, 500)
        return items to totalPages
    }

    /**
     * 详情页用的完整元数据：片长、类型、导演、演职员。
     * 采集站条目没有 tmdbId 时会先 enrich 一次拿到 id；拿不到就原样返回。
     */
    suspend fun detail(item: CmsApi.Item): CmsApi.Item {
        val withId = if (item.parsedTmdbId == null) enrich(item) else item
        val id = withId.parsedTmdbId ?: return withId
        val extra = TmdbDetail.load(id, withId.isTv) ?: return withId
        return withId.copy(
            backdrop = extra.backdrop ?: withId.backdrop,
            pic = extra.poster ?: withId.pic,
            desc = extra.overview ?: withId.desc,
            runtime = extra.runtime,
            genres = extra.genres,
            director = extra.director,
            cast = extra.cast,
            seasons = extra.seasons,
        )
    }

    /**
     * 搜索页用的检索：一次拿到可展示的条目列表（海报 + 评分 + 年份）。
     * multi 会同时返回 movie / tv / person，person 直接丢掉。
     */
    suspend fun searchItems(query: String, page: Int = 1): List<CmsApi.Item> {
        val q = query.trim()
        if (q.length < 1 || !hasKey()) return emptyList()
        val url = buildUrl(
            "${apiBase()}/search/multi",
            mapOf(
                "api_key" to apiKey,
                "language" to "zh-CN",
                "include_adult" to "false",
                "query" to q,
                "page" to page.toString(),
            ),
        )
        val root = JSONObject(
            // totalBudgetMs：两次尝试（配置代理 / 兜底代理）共用一份 12 秒预算。
            // 搜索页里「影片」是最显眼的一栏，不能因为它单独等 24 秒才出现。
            Http.getText(
                url,
                timeoutMs = 12_000,
                proxy = proxy.takeIf { it.isNotBlank() },
                totalBudgetMs = 12_000,
            )
        )
        val results = root.optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            val o = results.optJSONObject(i) ?: return@mapNotNull null
            val mediaType = o.optString("media_type")
            if (mediaType != "movie" && mediaType != "tv") return@mapNotNull null
            val title = o.str("title") ?: o.str("name") ?: return@mapNotNull null
            val poster = o.str("poster_path") ?: return@mapNotNull null
            val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
            CmsApi.Item(
                id = "tmdb:${o.optInt("id")}",
                name = title,
                pic = posterUrl(poster),
                remarks = null,
                year = date.take(4).ifBlank { null },
                area = null,
                typeName = if (mediaType == "tv") "剧集" else "电影",
                desc = o.str("overview"),
                lines = emptyList(),
                rating = o.optDouble("vote_average", 0.0).takeIf { it > 0 }
                    ?.let { (it * 10).toInt() / 10.0 },
                backdrop = backdropUrl(o.str("backdrop_path")),
                tmdbId = o.optInt("id").takeIf { it > 0 },
                isTv = mediaType == "tv",
            )
        }
    }

    /** 给设置页做展示用：把 key 遮一半。 */
    fun maskedKey(): String =
        if (apiKey.isBlank()) "未配置 · 点此填写"
        else if (apiKey.length <= 10) "已配置（长度偏短）"
        else apiKey.take(6) + "…" + apiKey.takeLast(4)
}
