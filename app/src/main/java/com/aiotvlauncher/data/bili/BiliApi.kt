package com.aiotvlauncher.data.bili

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * B 站公开 Web API（无需登录）。
 *
 * 参考第三方开源客户端（PiliPala / biliyou / BiliYou）的接口选择：
 * ```
 * /x/web-interface/popular          热门推荐（分页）
 * /x/web-interface/ranking/v2       全站排行榜
 * /x/web-interface/newlist          分区最新投稿
 * /x/web-interface/search/type      搜视频（**必须带 buvid3**，否则返回反爬 HTML）
 * /x/web-interface/view             稿件详情 + pages[] 分 P
 * /x/player/playurl?fnval=0         durl 直链 mp4（音视频合一，ExoPlayer 可直接播）
 * /x/frontend/finger/spi            访客凭证 buvid3/buvid4
 * ```
 *
 * ## 两个关键约束
 * 1. **搜索需要访客 cookie**：`finger/spi` 拿 buvid3/buvid4，缓存在本地设置里，
 *    之后所有请求都带上；没这一步搜索会拿到一张 HTML 反爬页，`JSONObject()` 直接抛错。
 * 2. **视频 CDN 校验 Referer**：取到 durl 后必须把 `Referer: https://www.bilibili.com/`
 *    和同一个 UA/Cookie 交给播放器（[videoHeaders]），否则 403。
 *
 * 不登录能拿到的清晰度由稿件决定（通常 360P~720P）；1080P+ 需要 SESSDATA。
 * `fnval=0` 特意不走 DASH：dash 把音视频拆成两条流，ExoPlayer 单 MediaItem 放不了。
 */
object BiliApi {

    private const val TAG = "BiliApi"
    private const val API = "https://api.bilibili.com"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val REFERER = "https://www.bilibili.com/"

    private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
        BiliSettings.init(context)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * 所有请求统一带 UA / Referer / Cookie。
     *
     * [includeAuth] = false 时只带访客凭证：**取流接口用**。实测带登录 Cookie 请求
     * `playurl` 会稳定返回 `-351 受到神秘力量干扰`，去掉登录 Cookie 立刻正常返回 durl。
     * 这是 B 站对登录态的取流风控，跟 SESSDATA 是否有效无关。
     */
    private fun headers(includeAuth: Boolean = true): Map<String, String> = buildMap {
        put("User-Agent", UA)
        put("Referer", REFERER)
        put("Accept", "application/json, text/plain, */*")
        // 登录凭证里可能自带 buvid3/buvid4，直接拼接会出现同名 Cookie 重复项；
        // 部分接口会取第一个，导致登录态被访客凭证盖掉，所以按 name 合并去重。
        val cookie = BiliAuth.mergeCookie(
            BiliSettings.visitorCookie,
            if (includeAuth && BiliSettings.isLoggedIn) BiliSettings.authCookie
            else if (includeAuth) BiliSettings.sessData.takeIf { it.isNotBlank() }
                ?.let { "SESSDATA=$it" }.orEmpty()
            else "",
        )
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    /**
     * 启动时预热访客凭证。搜索接口第一次调用也会自己取，但那次往返会叠加在搜索耗时里；
     * 放后台先跑掉，用户第一次搜 B 站就是热状态，设置页也能立刻显示「已获取」。
     */
    suspend fun warmup() {
        runCatching { ensureCookie() }
    }

    /** 评论头像 / 动态封面也可能是 `//` 开头，统一补协议。 */
    fun normalizeImage(s: String): String? = normalizeUrl(s)

    /** 供同模块的评论 / 三连 / 动态复用同一套请求头。 */
    fun apiHeaders(): Map<String, String> = headers()

    /** 交给播放器的防盗链请求头（PlaybackHub.Request.headers）。 */
    fun videoHeaders(): Map<String, String> = headers()

    /** 访客态请求头：取流回退时使用，CDN 也要用同一套，避免 Referer/Cookie 不一致。 */
    fun guestHeaders(): Map<String, String> = headers(includeAuth = false)

    /** 拉一次访客凭证；失败不抛——热门/排行不带 cookie 也能用，只有搜索会受影响。 */
    private suspend fun ensureCookie() {
        if (BiliSettings.visitorCookie.isNotBlank()) return
        runCatching {
            val root = JSONObject(
                Http.getText("$API/x/frontend/finger/spi", headers = headers(), timeoutMs = 8000)
            )
            val d = root.optJSONObject("data") ?: return
            val b3 = d.optString("b_3")
            val b4 = d.optString("b_4")
            if (b3.isNotBlank()) {
                val v = buildString {
                    append("buvid3=").append(b3)
                    if (b4.isNotBlank()) append("; buvid4=").append(b4)
                }
                BiliSettings.changeVisitorCookie(v)
            }
        }.onFailure { Log.w(TAG, "获取访客凭证失败：${it.message}") }
    }

    private suspend fun getJson(url: String, needCookie: Boolean = false): JSONObject {
        if (needCookie) ensureCookie()
        val text = Http.getText(url, headers = headers(), timeoutMs = 12_000)
        val root = runCatching { JSONObject(text) }.getOrElse {
            // 反爬页是 HTML，给一句能看懂的提示，而不是 JSON 解析异常
            error("B 站接口返回的不是 JSON（可能被反爬拦截），可尝试在 B站设置里刷新访客凭证")
        }
        if (root.optInt("code", -1) != 0) {
            error("B 站接口返回 ${root.optInt("code", -1)}：${root.optString("message")}")
        }
        return root
    }

    // ───────────────────── 列表 ─────────────────────

    suspend fun popular(page: Int = 1, size: Int = BiliSettings.pageSize): List<BiliVideo> {
        val root = getJson("$API/x/web-interface/popular?ps=$size&pn=$page")
        return parseList(root.optJSONObject("data")?.optJSONArray("list"))
    }

    /** BiliSail 推荐流（WBI `/index/top/feed/rcmd`，被风控或空时回退综合热门）。 */
    suspend fun recommendFeed(freshIdx: Int = 1, size: Int = BiliSettings.pageSize): List<BiliVideo> {
        val wbiRes = runCatching {
            ensureCookie()
            val url = BiliWbi.signedUrl(
                "$API/x/web-interface/wbi/index/top/feed/rcmd",
                mapOf(
                    "fresh_idx" to freshIdx.toString(),
                    "fresh_idx_1h" to freshIdx.toString(),
                    "ps" to size.toString(),
                    "fresh_type" to if (freshIdx <= 1) "3" else "4",
                    "feed_version" to "V8",
                ),
                headers = headers(),
            )
            val root = getJson(url, needCookie = true)
            parseList(root.optJSONObject("data")?.optJSONArray("item"))
        }.getOrDefault(emptyList())
        return if (wbiRes.isNotEmpty()) wbiRes else popular(freshIdx, size)
    }

    /** 每周必看期数列表（返回 `(number, name, subject)`）。 */
    suspend fun weeklySeriesList(): List<Triple<Int, String, String>> {
        val url = BiliWbi.signedUrl(
            "$API/x/web-interface/popular/series/list",
            mapOf("web_location" to "333.934"),
            headers = headers(),
        )
        val root = getJson(url)
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val num = o.optInt("number")
            val name = o.optString("name")
            val subj = o.optString("subject")
            if (num <= 0) null else Triple(num, name, subj)
        }
    }

    suspend fun weeklySeriesOne(number: Int): List<BiliVideo> {
        val url = BiliWbi.signedUrl(
            "$API/x/web-interface/popular/series/one",
            mapOf("number" to number.toString(), "web_location" to "333.934"),
            headers = headers(),
        )
        val root = getJson(url)
        return parseList(root.optJSONObject("data")?.optJSONArray("list"))
    }

    /** 入站必刷 100 选。 */
    suspend fun precious(): List<BiliVideo> {
        val url = BiliWbi.signedUrl(
            "$API/x/web-interface/popular/precious",
            mapOf("page_size" to "50", "page" to "1", "web_location" to "333.934"),
            headers = headers(),
        )
        val root = getJson(url)
        return parseList(root.optJSONObject("data")?.optJSONArray("list"))
    }

    suspend fun ranking(rid: Int = 0): List<BiliVideo> {
        val root = getJson("$API/x/web-interface/ranking/v2?rid=$rid&type=all")
        return parseList(root.optJSONObject("data")?.optJSONArray("list"))
    }

    suspend fun region(rid: Int, page: Int = 1, size: Int = BiliSettings.pageSize): List<BiliVideo> {
        val root = getJson("$API/x/web-interface/newlist?rid=$rid&pn=$page&ps=$size")
        return parseList(root.optJSONObject("data")?.optJSONArray("archives"))
    }

    suspend fun relatedVideos(bvid: String): List<BiliVideo> {
        val root = getJson("$API/x/web-interface/archive/related?bvid=${enc(bvid)}")
        return parseList(root.optJSONArray("data"))
    }

    /** PGC 番剧/国创/放映厅列表：`seasonType` = 1 番剧 / 4 国创 / 2 电影 / 5 电视剧 / 3 纪录片。 */
    suspend fun pgcIndex(seasonType: Int, page: Int = 1): List<BiliVideo> {
        val url = "$API/pgc/season/index/result?season_type=$seasonType&type=1&order=2&sort=0&page=$page&pagesize=20"
        val root = getJson(url)
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val ssid = o.optLong("season_id")
            val title = cleanText(o.optString("title"))
            if (ssid <= 0L || title.isBlank()) return@mapNotNull null
            BiliVideo(
                bvid = "ss$ssid",
                title = title,
                cover = normalizeUrl(o.optString("cover")),
                up = o.optString("index_show").ifBlank { o.optString("badge") }.ifBlank { null },
                region = o.optString("badge").ifBlank { "番剧/影视" },
                rcmdReason = o.optString("score").takeIf { it.isNotBlank() }?.let { "${it}分" },
                seasonId = ssid,
            )
        }
    }

    /** 解析 PGC season 第一集或指定集可播信息（通过 season/status 拿到 bvid/aid/cid）。 */
    suspend fun resolvePgcStream(seasonId: Long, qn: Int = BiliSettings.quality.qn): Triple<String, Long, BiliStream> {
        val infoRoot = getJson("$API/pgc/view/web/season?season_id=$seasonId")
        val eps = infoRoot.optJSONObject("result")?.optJSONArray("episodes")
            ?: error("该剧集暂无可用分集")
        val first = eps.optJSONObject(0) ?: error("暂无可用分集")
        val epId = first.optLong("id")
        val title = first.optString("long_title").ifBlank { first.optString("title") }.ifBlank { "第1集" }
        val playRoot = getJson(
            "$API/pgc/player/web/playurl?ep_id=$epId&qn=$qn&fnval=0&fnver=0&fourk=0&otype=json"
        )
        val url = extractDurl(playRoot.toString())
        return Triple(title, first.optLong("cid"), BiliStream(url, headers(), viaGuest = false))
    }

    suspend fun liveRecommend(page: Int = 1): List<BiliVideo> {
        val url = "https://api.live.bilibili.com/xlive/web-interface/v1/index/getList?platform=web&page=$page"
        val text = Http.getText(url, headers = headers(), timeoutMs = 10_000)
        val root = JSONObject(text)
        val roomArr = root.optJSONObject("data")?.optJSONArray("room_list") ?: return emptyList()
        val list = mutableListOf<BiliVideo>()
        for (gIdx in 0 until roomArr.length()) {
            val group = roomArr.optJSONObject(gIdx) ?: continue
            val groupName = group.optJSONObject("module_info")?.optString("title").orEmpty()
            val arr = group.optJSONArray("list") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val roomId = o.optLong("roomid")
                val title = cleanText(o.optString("title"))
                if (roomId <= 0L || title.isBlank()) continue
                list += BiliVideo(
                    bvid = "live:$roomId",
                    title = title,
                    cover = normalizeUrl(o.optString("cover").ifBlank { o.optString("system_cover") }),
                    up = o.optString("uname").ifBlank { null },
                    face = normalizeUrl(o.optString("face")),
                    views = o.optLong("online"),
                    region = o.optString("area_name").ifBlank { groupName },
                    rcmdReason = "直播中",
                    liveRoomId = roomId,
                )
            }
        }
        return list.distinctBy { it.liveRoomId }
    }

    suspend fun resolveLiveStream(roomId: Long): BiliStream {
        val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
            "?room_id=$roomId&no_playurl=0&mask=1&qn=10000&platform=web&protocol=0,1&format=0,1,2&codec=0,1"
        val text = Http.getText(url, headers = headers(), timeoutMs = 10_000)
        val root = JSONObject(text)
        val streams = root.optJSONObject("data")
            ?.optJSONObject("playurl_info")
            ?.optJSONObject("playurl")
            ?.optJSONArray("stream") ?: error("未取到直播流")
        val pickedUrls = mutableListOf<String>()
        for (i in 0 until streams.length()) {
            val formats = streams.optJSONObject(i)?.optJSONArray("format") ?: continue
            for (j in 0 until formats.length()) {
                val codecs = formats.optJSONObject(j)?.optJSONArray("codec") ?: continue
                for (k in 0 until codecs.length()) {
                    val c = codecs.optJSONObject(k) ?: continue
                    val baseUrl = c.optString("base_url")
                    val urlInfo = c.optJSONArray("url_info") ?: continue
                    val firstInfo = urlInfo.optJSONObject(0) ?: continue
                    val host = firstInfo.optString("host")
                    val extra = firstInfo.optString("extra")
                    if (host.isNotBlank() && baseUrl.isNotBlank()) {
                        pickedUrls += "$host$baseUrl$extra"
                    }
                }
            }
        }
        val best = pickedUrls.firstOrNull { ".m3u8" in it } ?: pickedUrls.firstOrNull()
            ?: error("暂无可用的直播地址")
        return BiliStream(best, mapOf("User-Agent" to UA, "Referer" to "https://live.bilibili.com/"), true)
    }

    suspend fun watchHistory(): List<BiliVideo> {
        if (!BiliSettings.isLoggedIn) return emptyList()
        val root = getJson("$API/x/web-interface/history/cursor?type=archive&ps=24")
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val hist = o.optJSONObject("history")
            val bvid = hist?.optString("bvid").orEmpty().ifBlank { return@mapNotNull null }
            val dur = o.optLong("duration")
            val prog = o.optLong("progress")
            val frac = when {
                prog < 0 -> 1f
                dur > 0 -> (prog.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                else -> 0f
            }
            BiliVideo(
                bvid = bvid,
                aid = hist?.optLong("oid") ?: 0L,
                title = cleanText(o.optString("title")),
                cover = normalizeUrl(o.optString("cover")),
                up = o.optString("author_name").ifBlank { null },
                face = normalizeUrl(o.optString("author_face")),
                durationSec = dur,
                region = o.optString("tag_name").ifBlank { null },
                cid = hist?.optLong("cid") ?: 0L,
                watchProgress = frac,
            )
        }
    }

    suspend fun watchLater(): List<BiliVideo> {
        if (!BiliSettings.isLoggedIn) return emptyList()
        val root = getJson("$API/x/v2/history/toview")
        return parseList(root.optJSONObject("data")?.optJSONArray("list"))
    }

    suspend fun toggleWatchLater(aid: Long, add: Boolean): String {
        if (!BiliSettings.isLoggedIn || BiliSettings.csrf.isBlank()) error("请先扫码登录 B 站")
        val url = if (add) "$API/x/v2/history/toview/add" else "$API/x/v2/history/toview/del"
        val resp = Http.postForm(
            url,
            form = mapOf("aid" to aid.toString(), "csrf" to BiliSettings.csrf),
            headers = headers(),
        )
        val root = JSONObject(resp.body)
        if (root.optInt("code", -1) != 0) error(root.optString("message").ifBlank { "操作失败" })
        return if (add) "已加入稍后再看" else "已移出稍后再看"
    }

    suspend fun searchTrending(): List<String> = runCatching {
        val root = getJson("$API/x/v2/search/trending/ranking?limit=10")
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@runCatching emptyList()
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.optString("keyword")?.takeIf { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    suspend fun searchAdvanced(
        query: String,
        page: Int = 1,
        order: String = "totalrank",
        duration: Int = 0,
    ): List<BiliVideo> {
        if (query.isBlank()) return emptyList()
        val url = "$API/x/web-interface/search/type?search_type=video&keyword=${enc(query)}" +
            "&order=${enc(order)}&duration=$duration&page=$page&page_size=${BiliSettings.pageSize}"
        val root = getJson(url, needCookie = true)
        val arr = root.optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        return parseList(arr, fromSearch = true)
    }

    /** 搜索。结果里的 title 带 `<em class="keyword">` 高亮标签、pic 是 `//` 开头。 */
    suspend fun search(query: String, page: Int = 1): List<BiliVideo> =
        searchAdvanced(query, page = page)

    private fun parseList(arr: JSONArray?, fromSearch: Boolean = false): List<BiliVideo> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val bvid = o.optString("bvid").ifBlank { return@mapNotNull null }
            val owner = o.optJSONObject("owner")
            val stat = o.optJSONObject("stat")
            val reason = o.optJSONObject("rcmd_reason")?.optString("content")?.ifBlank { null }
                ?: o.optJSONObject("rcmd_reason_style")?.optString("text")?.ifBlank { null }
            BiliVideo(
                bvid = bvid,
                aid = o.optLong("aid", o.optLong("id")),
                title = cleanText(o.optString("title")),
                cover = normalizeUrl(
                    o.optString("pic").ifBlank { o.optString("cover") }
                ),
                up = (owner?.optString("name") ?: o.optString("author"))
                    .ifBlank { null }?.let { cleanText(it) },
                face = normalizeUrl(owner?.optString("face").orEmpty()),
                durationSec = durationOf(o.opt("duration")),
                views = stat?.optLong("view") ?: o.optLong("play"),
                danmaku = stat?.optLong("danmaku")
                    ?: o.optLong("video_review").takeIf { it > 0 }
                    ?: o.optLong("danmaku"),
                likes = stat?.optLong("like") ?: o.optLong("like"),
                desc = (o.optString("desc").ifBlank { o.optString("description") })
                    .ifBlank { null }?.let { cleanText(it) },
                pubDate = o.optLong("pubdate"),
                region = (o.optString("tname").ifBlank { o.optString("typename") }).ifBlank { null },
                cid = o.optLong("cid"),
                rcmdReason = reason,
            )
        }.filter { it.title.isNotBlank() }
    }

    /** 列表接口给整数秒，搜索接口给 "419:2" 这种字符串。 */
    private fun durationOf(raw: Any?): Long = when (raw) {
        is Number -> raw.toLong()
        is String -> {
            val parts = raw.trim().split(':')
            when (parts.size) {
                2 -> (parts[0].toLongOrNull() ?: 0) * 60 + (parts[1].toLongOrNull() ?: 0)
                3 -> (parts[0].toLongOrNull() ?: 0) * 3600 +
                    (parts[1].toLongOrNull() ?: 0) * 60 + (parts[2].toLongOrNull() ?: 0)
                else -> raw.toLongOrNull() ?: 0
            }
        }
        else -> 0L
    }

    private fun cleanText(s: String): String = s
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#39;", "'")
        .trim()

    private fun normalizeUrl(s: String): String? = when {
        s.isBlank() -> null
        s.startsWith("//") -> "https:$s"
        s.startsWith("http://") -> "https://" + s.removePrefix("http://")
        else -> s
    }

    // ───────────────────── 详情 / 取流 ─────────────────────

    suspend fun detail(bvid: String): BiliDetail {
        val root = getJson("$API/x/web-interface/view?bvid=${enc(bvid)}")
        val d = root.optJSONObject("data") ?: error("稿件详情为空")
        val owner = d.optJSONObject("owner")
        val stat = d.optJSONObject("stat")
        val pagesArr = d.optJSONArray("pages")
        val pages = (0 until (pagesArr?.length() ?: 0)).mapNotNull { i ->
            val p = pagesArr?.optJSONObject(i) ?: return@mapNotNull null
            BiliPage(
                cid = p.optLong("cid"),
                number = p.optInt("page"),
                title = p.optString("part").ifBlank { "P${i + 1}" },
                durationSec = p.optLong("duration"),
            )
        }
        val video = BiliVideo(
            bvid = d.optString("bvid").ifBlank { bvid },
            aid = d.optLong("aid"),
            title = cleanText(d.optString("title")),
            cover = normalizeUrl(d.optString("pic")),
            up = owner?.optString("name")?.ifBlank { null },
            face = normalizeUrl(owner?.optString("face").orEmpty()),
            durationSec = d.optLong("duration"),
            views = stat?.optLong("view") ?: 0,
            danmaku = stat?.optLong("danmaku") ?: 0,
            likes = stat?.optLong("like") ?: 0,
            desc = d.optString("desc").ifBlank { null },
            pubDate = d.optLong("pubdate"),
            cid = d.optLong("cid"),
        )
        return BiliDetail(
            video = video,
            cid = d.optLong("cid", pages.firstOrNull()?.cid ?: 0),
            desc = d.optString("desc").ifBlank { null },
            pages = pages.ifEmpty {
                listOf(
                    BiliPage(
                        cid = d.optLong("cid"),
                        number = 1,
                        title = video.title,
                        durationSec = video.durationSec,
                    )
                )
            },
        )
    }

    /**
     * 取一条可直接播放的 mp4 地址。
     * 接口返回 durl[]（音视频合一），取第一段；多段视频（超长分片）目前只取第一段，
     * 照实说明，不假装能连播。
     */
    /** 解析出的可播放流：地址 + 该用哪一套 CDN 请求头。 */
    data class BiliStream(
        val url: String,
        val headers: Map<String, String>,
        /** true 表示登录态取流被风控、已回退到访客态（清晰度可能降一档）。 */
        val viaGuest: Boolean,
    )

    /** 该账号的登录态取流一直被拒时，后续直接走访客态，省掉一次必然失败的往返。 */
    private var forceGuestStream = false

    /**
     * 取流。B 站对「带登录 Cookie 的 playurl」有风控（实测稳定 -351），
     * 所以先按登录态试一次拿高清晰度，失败立刻回退到只带访客凭证的请求。
     *
     * 这一步是「播放按钮点了没反应」的真正原因：旧实现只在底部显示一行 11sp、
     * 4 秒就消失的提示，取流失败看起来就像什么都没发生。
     */
    suspend fun resolveStream(
        bvid: String,
        cid: Long,
        qn: Int = BiliSettings.quality.qn,
    ): BiliStream {
        val api = "$API/x/player/playurl?bvid=${enc(bvid)}&cid=$cid&qn=$qn" +
            "&fnval=0&fnver=0&fourk=0&otype=json"

        if (BiliSettings.isLoggedIn && !forceGuestStream) {
            runCatching { extractDurl(Http.getText(api, headers = headers(), timeoutMs = 12_000)) }
                .onSuccess { return BiliStream(it, videoHeaders(), false) }
                .onFailure { Log.w(TAG, "登录态取流失败（${it.message}），回退访客态") }
            forceGuestStream = true
        }

        val guest = guestHeaders()
        val url = extractDurl(Http.getText(api, headers = guest, timeoutMs = 12_000))
        return BiliStream(url, guest, true)
    }

    private fun extractDurl(text: String): String {
        val root = runCatching { JSONObject(text) }.getOrElse {
            error("取流返回不是 JSON（可能被反爬拦截）")
        }
        if (root.optInt("code", -1) != 0) {
            error("取流被拒绝 ${root.optInt("code", -1)}：${root.optString("message")}")
        }
        val d = root.optJSONObject("data") ?: root.optJSONObject("result") ?: error("取流结果为空")
        val durl = d.optJSONArray("durl")
        val firstObj = (0 until (durl?.length() ?: 0)).mapNotNull { i -> durl?.optJSONObject(i) }
            .firstOrNull { it.optString("url").startsWith("http") }
            ?: error("该稿件没有返回可直连的播放地址（可能是 DASH 独占或版权受限）")
        val mainUrl = firstObj.optString("url")
        val backupsArr = firstObj.optJSONArray("backup_url") ?: firstObj.optJSONArray("backupUrl")
        val backups = (0 until (backupsArr?.length() ?: 0)).mapNotNull { j ->
            backupsArr?.optString(j)?.takeIf { it.startsWith("http") }
        }
        return BiliDash.applyCdn(mainUrl, backups, BiliSettings.cdnMode)
    }

    /**
     * 取 DASH 流并生成供播放器打开的本地 MPD。
     *
     * 与 [resolveStream] 的 fnval=0 直连不同：fnval=16 返回 fMP4 + SegmentBase(sidx)，
     * 音视频分离，需 MPD 描述；可拿到 1080P+/4K/杜比视界/8K（取决于大会员与稿件）。
     * 风控回退策略与取 MP4 时一致，并共用 [forceGuestStream]。
     */
    suspend fun resolveDash(
        bvid: String,
        cid: Long,
        qn: Int,
        durationMs: Long = 0,
    ): BiliDashResult {
        val cacheDir = app?.cacheDir ?: error("BiliApi 未初始化")
        val api = "$API/x/player/playurl?bvid=${enc(bvid)}&cid=$cid&qn=$qn" +
            "&fnval=16&fnver=0&fourk=1&otype=json"

        fun parse(text: String): BiliDashResult {
            val root = runCatching { JSONObject(text) }.getOrElse {
                error("DASH 取流返回不是 JSON（可能被反爬拦截）")
            }
            if (root.optInt("code", -1) != 0) {
                error("DASH 取流被拒绝 ${root.optInt("code", -1)}：${root.optString("message")}")
            }
            val data = root.optJSONObject("data") ?: error("DASH 取流结果为空")
            val dash = data.optJSONObject("dash")
            if (dash == null || (dash.optJSONArray("video")?.length() ?: 0) == 0) {
                error("该稿件不支持 DASH 或该清晰度不可用")
            }
            return BiliDash.selectAndBuildMpd(dash, qn, cacheDir, durationMs)
        }

        if (BiliSettings.isLoggedIn && !forceGuestStream) {
            val auth = headers()
            runCatching { parse(Http.getText(api, headers = auth, timeoutMs = 12_000)) }
                .onSuccess { return it.copy(headers = auth, viaGuest = false) }
                .onFailure { Log.w(TAG, "登录态 DASH 取流失败（${it.message}），回退访客态") }
            forceGuestStream = true
        }

        val guest = guestHeaders()
        val result = parse(Http.getText(api, headers = guest, timeoutMs = 12_000))
        return result.copy(headers = guest, viaGuest = true)
    }

    /** 兼容旧调用：只要地址。 */
    suspend fun playUrl(bvid: String, cid: Long, qn: Int = BiliSettings.quality.qn): String =
        resolveStream(bvid, cid, qn).url

    suspend fun test(): Result<String> = runCatching {
        ensureCookie()
        val list = popular(1, 2)
        if (list.isEmpty()) error("接口没有返回视频")
        "连接正常，热门 ${list.size} 条" +
            if (BiliSettings.visitorCookie.isBlank()) "（访客凭证未取到，搜索可能不可用）" else ""
    }
}
