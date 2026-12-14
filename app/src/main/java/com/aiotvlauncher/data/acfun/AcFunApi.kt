package com.aiotvlauncher.data.acfun

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * A站（AcFun）Web API。
 *
 * 接口依据 acfunsdk（dolacmeo/acfunsdk）与 acfundanmu（orzogc/acfundanmu）的公开实现，
 * 并在 2026-11-17 对真实站点逐项验证过：
 * - 首页用 `rank/channel`（`feed/webPush` 对未登录访客返回空列表）；
 * - 详情直接解析 `https://www.acfun.cn/v/ac<aid>` 页面里的 `window.videoInfo` JSON，
 *   其中 `currentVideoInfo.ksPlayJson` 已含 m3u8 直链，无需再调 playInfo（那个接口要真实 cid）；
 * - 弹幕 `new-danmaku/list`，评论 `comment/list`，两者都支持匿名读取；
 * - 点赞/投香蕉/发弹幕/发评论需要登录 cookie；扫码走 `scan.acfun.cn` 的三段式。
 *
 * 请求头统一带 PC Web UA + Referer。取流地址交给播放器时也必须带同一套头，
 * 否则 A站 CDN 会 403。
 */
object AcFunApi {

    private const val TAG = "AcFunApi"
    private const val MAIN = "https://www.acfun.cn"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
        AcFunSettings.init(context)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun ms() = System.currentTimeMillis()

    private fun headers(includeAuth: Boolean = true, cookieOverride: String? = null): Map<String, String> = buildMap {
        put("User-Agent", UA)
        put("Referer", "$MAIN/")
        put("Accept", "application/json, text/plain, */*")
        // 鉴权只看 cookie 是否非空，不能看 isLoggedIn：登录流程里 acceptResult 已拿到
        // cookie 但还没 applyLogin（uid 未定），isLoggedIn 仍是 false，
        // 若在这里拦住，紧随其后的 personalInfo 就带不上 Cookie，拉不到 uid，
        // 结果 applyLogin 存了 cookie 却存了空 uid，界面显示「成功」但账号仍是未登录。
        val cookie = cookieOverride?.takeIf { it.isNotBlank() } ?: AcFunSettings.authCookie
        if (includeAuth && cookie.isNotBlank()) {
            put("Cookie", cookie)
        }
    }

    /** 访客 token：互动接口（点赞等）要用 `acfun.api.visitor_st` 参数。 */
    suspend fun ensureVisitor() {
        if (AcFunSettings.visitorSt.isNotBlank()) return
        runCatching {
            val r = Http.postForm(
                "https://id.app.acfun.cn/rest/app/visitor/login",
                form = mapOf("sid" to "acfun.api.visitor"),
                headers = headers(false),
                timeoutMs = 10_000,
            )
            val j = JSONObject(r.body)
            if (j.optInt("result") != 0) error(j.optString("error_msg").ifBlank { "访客登录失败" })
            AcFunSettings.setVisitor(
                st = j.optString("acfun.api.visitor_st"),
                security = j.optString("acSecurity"),
                userId = j.optString("userId"),
            )
            Log.i(TAG, "访客凭证已获取 uid=${AcFunSettings.visitorUid}")
        }.onFailure { Log.w(TAG, "访客凭证获取失败：${it.message}") }
    }

    private suspend fun getJson(
        url: String,
        auth: Boolean = true,
        cookieOverride: String? = null,
    ): JSONObject {
        val text = Http.getText(url, headers = headers(auth, cookieOverride), timeoutMs = 15_000)
        return runCatching { JSONObject(text) }
            .getOrElse { error("接口返回的不是 JSON：${text.take(80)}") }
    }

    private fun checkResult(root: JSONObject) {
        val r = root.optInt("result", -1)
        if (r != 0) error(root.optString("error_msg").ifBlank { "请求失败（result=$r）" })
    }

    // ───────────────────── 列表 / 搜索 ─────────────────────

    /** 分区 id → 首页 pagelet 名。rank/channel 接口只有 0/1 有数据，其余分区走 pagelet。 */
    private val channelPagelet = mapOf(
        1 to "douga", 2 to "bangumi", 3 to "guochuang", 4 to "music",
        5 to "dance", 6 to "game", 7 to "tech", 11 to "life",
        13 to "animal", 121 to "film", 127 to "art",
    )

    /** 排行榜即首页信息流。channelId=0 为全站；其他分区无排行榜数据时可按需回退到 pagelet。 */
    suspend fun rank(
        channelId: Int = 0,
        page: Int = 1,
        count: Int = 30,
        allowPageletFallback: Boolean = true,
    ): List<AcFunVideo> {
        if (channelId != 0) {
            runCatching {
                val url = "$MAIN/rest/pc-direct/rank/channel?channelId=$channelId&page=$page&count=$count"
                val root = getJson(url)
                if (root.optInt("result", -1) == 0) {
                    val list = parseVideoArray(root.optJSONArray("rankList"))
                    if (list.isNotEmpty()) return list
                }
            }
            if (!allowPageletFallback) return emptyList()
            // 排行榜无数据：回退到首页分区 pagelet
            val name = channelPagelet[channelId] ?: return emptyList()
            return pagelet(name)
        }
        val url = "$MAIN/rest/pc-direct/rank/channel?channelId=0&page=$page&count=$count"
        val root = getJson(url)
        checkResult(root)
        return parseVideoArray(root.optJSONArray("rankList"))
    }

    /**
     * 分页信息流：第 1 页用排行榜，之后按分区取首页 pagelet 续页。
     *
     * 为什么不能直接给 rank 传 page：**AcFun 的 rank/channel 接口固定只返回 10 条，
     * 且完全忽略 page 参数**（page=1/2/3 返回同一批，channelId 0~127 都一样）。
     * 所以「往下翻没有更多」不是 UI 分页没写，而是数据源本身就只有一页。
     *
     * 真正的续页来源是首页 pagelet（`/?pagelets=pagelet_<name>`）：每个分区约 20~38 条，
     * 与排行榜的内容不重复，正好用来凑后续页。全站（channelId=0）按分区顺序逐页推进，
     * 分区（channelId!=0）只有一次 pagelet 扩展。
     */
    suspend fun feed(channelId: Int, page: Int): FeedPage {
        if (page <= 1) return FeedPage(rank(channelId, 1, 10), 2)
        if (channelId != 0) {
            val name = channelPagelet[channelId] ?: return FeedPage(emptyList(), page + 1)
            return if (page == 2) FeedPage(pagelet(name), 3) else FeedPage(emptyList(), page + 1)
        }
        val entries = channelPagelet.entries.toList()
        var idx = page - 2
        // 有的分区 pagelet 是空的（实测 pagelet_bangumi 返回 0 条）。
        // 一页空不能就把整个列表判成「没有更多了」，继续往后找一个有内容的分区，
        // 并把游标一起交回去（nextPage），避免下次从同一个空页重新开始。
        while (idx in entries.indices) {
            val (regionId, name) = entries[idx]
            // 一个分区能出两份互不重复的内容：它自己的排行榜（10 条）+ 首页 pagelet（约 11 条），
            // 合起来约 20 条，比单用 pagelet 厚一倍。按 aid 去重，顺序保持排行榜在前。
            val merged = LinkedHashMap<Long, AcFunVideo>()
            runCatching { rank(regionId, 1, 10, allowPageletFallback = false) }.getOrDefault(emptyList())
                .forEach { merged.putIfAbsent(it.aid, it) }
            runCatching { pagelet(name) }.getOrDefault(emptyList())
                .forEach { merged.putIfAbsent(it.aid, it) }
            if (merged.isNotEmpty()) return FeedPage(merged.values.toList(), idx + 3)
            idx++
        }
        return FeedPage(emptyList(), page + 1)
    }

    /**
     * 一页信息流。[nextPage] 是「下一页该用哪个游标」——中间跳过的空分区已经算掉，
     * 调用方直接用它作为下次的 page，不要自己 +1。
     */
    data class FeedPage(val items: List<AcFunVideo>, val nextPage: Int)

    /**
     * 首页分区 pagelet：AcFun 大多数分区没有 rank 数据，内容在首页异步区块里。
     * GET /?pagelets=pagelet_<name>&reqID=0&ajaxpipe=1&t=<ms>
     * 返回 HTML 片段，视频卡片形如：
     *   <div class="normal-video log-item" data-mediaid="48975676" ...>
     *     <a class="normal-video-cover" href="/v/ac48975676"><img src="封面"...>
     *       <span class="video-time">02:52</span>
     *     <a class="normal-video-title" title="标题..." >标题</a>
     */
    private suspend fun pagelet(name: String): List<AcFunVideo> {
        val url = "$MAIN/?pagelets=pagelet_$name&reqID=0&ajaxpipe=1&t=${ms()}"
        val raw = Http.getText(url, headers = headers(), timeoutMs = 15_000)
        // 响应是 JSON：{"html":"<div ...>..."}，html 里的引号被转义成 \"；
        // 末尾可能带 /*<!-- fetch-stream -->*/ 标记，先去掉再解析。
        val html = runCatching {
            val cleaned = raw.trim().removeSuffix("/*<!-- fetch-stream -->*/").trim()
            JSONObject(cleaned).optString("html")
        }.getOrDefault(raw)
        val out = mutableListOf<AcFunVideo>()
        val cardRe = Regex(
            """(?s)data-mediaid="(\d+)"[^>]*>.*?<a class="normal-video-cover"[^>]*>\s*<img[^>]+src="([^"]+)"[^>]*>.*?<span class="video-time">([^<]+)</span>.*?<a class="normal-video-title"[^>]*title="([^"]*)"[^>]*>([^<]*)</a>"""
        )
        for (m in cardRe.findAll(html)) {
            val aid = m.groupValues[1].toLongOrNull() ?: continue
            val cover = normalizeImage(unescape(m.groupValues[2])).orEmpty()
            val title = unescape(m.groupValues[5].ifBlank { m.groupValues[4] }).trim()
            if (title.isBlank()) continue
            out += AcFunVideo(
                aid = aid,
                title = title.substringBefore("&#13;").trim(),
                cover = cover,
                durationMs = parseAcDuration(m.groupValues[3]),
            )
        }
        Log.w(TAG, "pagelet $name → ${out.size} 条")
        return out
    }

    private fun parseAcDuration(s: String): Long {
        val parts = s.trim().split(":")
        return runCatching {
            when (parts.size) {
                2 -> (parts[0].toLong() * 60 + parts[1].toLong()) * 1000
                3 -> (parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()) * 1000
                else -> 0L
            }
        }.getOrDefault(0L)
    }

    private suspend fun searchHtml(keyword: String, page: Int): String = Http.getText(
        "$MAIN/search?keyword=${enc(keyword)}&page=$page&type=video",
        headers = headers(),
        timeoutMs = 15_000,
    )

    /**
     * 搜索页没有稳定的 JSON 接口，解析页面里内嵌的稿件链接与标题。
     * 同一 t 标签里常同时有 `href="/v/ac123"` 与 `title`，用就近窗口取标题。
     */
    suspend fun search(keyword: String, page: Int = 1): List<AcFunVideo> {
        val html = searchHtml(keyword, page)
        val out = mutableListOf<AcFunVideo>()
        val seen = mutableSetOf<Long>()
        val re = Regex("""(?:https?:)?//www\.acfun\.cn/v/ac(\d+)|/v/ac(\d+)""")
        for (m in re.findAll(html)) {
            val aid = (m.groupValues[1].ifBlank { m.groupValues[2] }).toLongOrNull() ?: continue
            if (!seen.add(aid)) continue
            val end = (m.range.last + 400).coerceAtMost(html.length)
            val tail = html.substring(m.range.last, end)
            val title = Regex("""title=["']([^"']{4,120})["']""").find(tail)?.groupValues?.getOrNull(1)
                ?: Regex(""">([\p{L}\p{N}　 ，。！？·「」《》_—-]{4,120})<""").find(tail)?.groupValues?.getOrNull(1)
                ?: "ac$aid"
            out += AcFunVideo(aid = aid, title = unescape(title.trim()))
            if (out.size >= 30) break
        }
        return out
    }

    // ───────────────────── 详情 ─────────────────────

    /** 从 HTML 里取出 `window.pageInfo = window.videoInfo = {...}` 这一整段 JSON。 */
    private fun extractObject(text: String, marker: String): JSONObject {
        val at = text.indexOf(marker)
        if (at < 0) error("页面里没有 $marker（站点可能改版或返回验证页）")
        val start = text.indexOf('{', at + marker.length)
        if (start < 0) error("页面 JSON 起始位置异常")
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return JSONObject(text.substring(start, i + 1))
                }
            }
        }
        error("页面 JSON 没有闭合")
    }

    suspend fun detail(aid: Long): AcFunDetail {
        val html = Http.getText("$MAIN/v/ac$aid", headers = headers(), timeoutMs = 15_000)
        val info = extractObject(html, "window.pageInfo = window.videoInfo = ")
        val cur = info.optJSONObject("currentVideoInfo") ?: error("详情里没有 currentVideoInfo")
        val cid = info.optLong("currentVideoId", cur.optLong("id"))
        val ch = info.optJSONObject("channel") ?: JSONObject()

        val pages = mutableListOf<AcFunPage>()
        val arr = info.optJSONArray("videoList")
        if (arr != null) for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            pages += AcFunPage(
                cid = o.optLong("id", cid),
                title = o.optString("title").ifBlank { "P${i + 1}" },
            )
        }
        if (pages.isEmpty()) pages += AcFunPage(cid, "正片")

        val streams = streamsFromKsPlayJson(cur.optString("ksPlayJson"))
        val stream = streams.first().url
        val video = AcFunVideo(
            aid = aid,
            // info.title 是稿件标题，currentVideoInfo.title 是分 P 标题（常是日期），
            // 详情顶部应显示稿件标题。
            title = info.optString("title").takeIf { it.isNotBlank() && it != "null" }
                ?: cur.optString("title"),
            cover = firstHttp(info.opt("coverUrl"), info.opt("coverImgInfo")),
            author = info.optString("author").ifBlank { info.optString("userName") },
            viewCount = info.optLong("viewCount", numOf(info.opt("viewCountShow"))),
            danmakuCount = info.optLong("danmakuCount"),
            durationMs = cur.optLong("durationMillis"),
            channelId = ch.optInt("id"),
            channelName = ch.optString("name"),
        )
        return AcFunDetail(
            video = video,
            // org.json 的 optString 对 JSON null 会返回字符串 "null"，直接显示很难看。
            desc = info.optString("description").takeIf { it.isNotBlank() && it != "null" }
                ?: info.optString("intro").takeIf { it.isNotBlank() && it != "null" }
                ?: "",
            pages = pages,
            streamUrl = stream,
            streams = streams,
            likeCount = info.optLong("likeCount"),
            bananaCount = info.optLong("bananaCount", numOf(info.opt("bananaCountShow"))),
            liked = info.optBoolean("isLike"),
        )
    }

    /** 画质档位排序权重，越大越清晰。qualityType 如 1080p+ / 1080p / 720p / 4K。 */
    private fun qualityScore(q: String, width: Int): Int {
        val qNum = Regex("""(\d+)""").find(q)?.groupValues?.get(1)?.toIntOrNull()
            ?: (width / 100) * 100
        var score = qNum
        if (q.contains("+", true) || q.contains("蓝光", true)) score += 50
        if (q.contains("4k", true) || q.contains("2160", true)) score += 1000
        if (q.contains("dolby", true) || q.contains("杜比", true)) score += 30
        return score
    }

    /**
     * 解析 ksPlayJson 的所有清晰度档位。
     * 注意：representation.id 是档位序号（1=1080p+, 5=360p），数字越大画质越差，
     * 且数据里没有 bandwidth 字段 —— 旧代码用 id+bw 排序结果选到了最低画质 360p。
     * 这里改用 qualityType / width 判断画质，返回按清晰度从高到低排列的档位。
     */
    private fun streamsFromKsPlayJson(raw: String): List<AcFunStream> {
        if (raw.isBlank()) error("详情未提供播放信息 ksPlayJson")
        val play = runCatching { JSONObject(raw) }.getOrElse { error("ksPlayJson 解析失败") }
        val sets = play.optJSONArray("adaptationSet") ?: error("ksPlayJson 无 adaptationSet")
        val out = mutableListOf<AcFunStream>()
        for (i in 0 until sets.length()) {
            val reps = sets.optJSONObject(i)?.optJSONArray("representation") ?: continue
            for (j in 0 until reps.length()) {
                val o = reps.optJSONObject(j) ?: continue
                val url = o.optString("url").ifBlank {
                    o.optJSONArray("backupUrl")?.optString(0).orEmpty()
                }
                if (!url.startsWith("http")) continue
                val q = o.optString("qualityType").ifBlank { "${o.optInt("height")}p" }
                out += AcFunStream(
                    quality = q,
                    url = url,
                    width = o.optInt("width"),
                    height = o.optInt("height"),
                    id = o.optInt("id"),
                )
            }
        }
        if (out.isEmpty()) error("ksPlayJson 里没有可播放地址")
        return out.sortedByDescending { qualityScore(it.quality, it.width) }
    }

    private fun streamFromKsPlayJson(raw: String): String = streamsFromKsPlayJson(raw).first().url

    // ───────────────────── 弹幕 ─────────────────────

    suspend fun danmaku(cid: Long): List<AcFunDanmaku> {
        val url = "$MAIN/rest/pc-direct/new-danmaku/list?resourceId=$cid" +
            "&resourceType=9&enableAdvanced=true&pcursor=1&count=500&sortType=2&asc=true"
        val root = getJson(url)
        if (root.optInt("result", -1) != 0) return emptyList()
        val arr = root.optJSONArray("danmakus") ?: return emptyList()
        val out = mutableListOf<AcFunDanmaku>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("body").ifBlank { o.optString("content") }
            if (text.isBlank()) continue
            out += AcFunDanmaku(
                timeMs = o.optLong("position", o.optLong("timeMs")),
                text = text,
                color = runCatching { o.optInt("color", -1) }.getOrDefault(-1),
                mode = o.optInt("mode", 1),
                size = o.optInt("size", 25),
            )
        }
        return out
    }

    /** 发弹幕。需要登录 cookie；position 是视频内毫秒位置。 */
    suspend fun sendDanmaku(aid: Long, cid: Long, text: String, positionMs: Long): String {
        requireLoggedIn()
        val form = mapOf(
            "size" to AcFunSettings.danmakuSize.toString(),
            "mode" to "1",
            "color" to "16777215",
            "position" to positionMs.toString(),
            "body" to text,
            "type" to "douga",
            "videoId" to cid.toString(),
            "id" to aid.toString(),
            "roleId" to "",
        )
        val r = Http.postForm(
            "$MAIN/rest/pc-direct/new-danmaku/add",
            form = form,
            headers = headers(),
            timeoutMs = 12_000,
        )
        val root = JSONObject(r.body)
        checkResult(root)
        return "弹幕已发送"
    }

    // ───────────────────── 评论 ─────────────────────

    suspend fun comments(aid: Long, page: Int = 1): List<AcFunComment> {
        val url = "$MAIN/rest/pc-direct/comment/list?sourceId=$aid&sourceType=1" +
            "&page=$page&pivotCommentId=0&newPivotCommentId=&t=${ms()}&supportZtEmot=true"
        val root = getJson(url)
        val arr = root.optJSONArray("rootComments") ?: return emptyList()
        val out = mutableListOf<AcFunComment>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val content = o.optString("content").ifBlank {
                o.optJSONObject("contentInfo")?.optString("content").orEmpty()
            }
            if (content.isBlank()) continue
            val u = o.optJSONObject("userHeadImgInfo") ?: JSONObject()
            val avatar = u.optJSONObject("smallSharedImage")
                ?.optJSONObject("thumbnailImageCdnUrl")?.optString("url")
                ?: u.optJSONObject("thumbnailImage")
                    ?.optJSONArray("cdnUrls")?.optJSONObject(0)?.optString("url").orEmpty()
            out += AcFunComment(
                id = o.optLong("commentId", o.optLong("id")),
                floor = o.optInt("floor"),
                user = o.optString("userName").ifBlank { o.optString("nickname") },
                avatar = normalizeImage(avatar).orEmpty(),
                content = cleanHtml(content),
                timeText = timeText(o.optLong("createTimeMillis", o.optLong("createTime"))),
                likeCount = o.optLong("likeCount"),
            )
        }
        return out
    }

    /** 发表评论。需要先登录。 */
    suspend fun addComment(aid: Long, text: String, replyId: Long = 0L): String {
        requireLoggedIn()
        val r = Http.postForm(
            "$MAIN/rest/pc-direct/comment/add",
            form = buildMap {
                put("sourceId", aid.toString())
                put("sourceType", "1")
                put("content", text)
                if (replyId > 0) put("replyToCommentId", replyId.toString())
            },
            headers = headers(),
            timeoutMs = 12_000,
        )
        val root = JSONObject(r.body)
        checkResult(root)
        return "评论已发布"
    }

    // ───────────────────── 互动 ─────────────────────

    /** 点赞 / 取消点赞。互动接口走 visitor token（未登录时绑访客身份）。 */
    suspend fun like(aid: Long, on: Boolean): String {
        ensureVisitor()
        val url = "https://kuaishouzt.com/rest/zt/interact/" + if (on) "add" else "delete"
        val r = Http.postForm(
            url,
            form = buildMap {
                put("kpn", "ACFUN_APP")
                put("kpf", "PC_WEB")
                put("subBiz", "mainApp")
                put("interactType", "1")
                put("objectType", "1")
                put("objectId", aid.toString())
                put("userId", AcFunSettings.uid.ifBlank { AcFunSettings.visitorUid })
                if (AcFunSettings.isLoggedIn) {
                    put("acfun.midground.api_st", AcFunSettings.authCookie.tokenValue("acfun.midground.api_st"))
                } else {
                    put("acfun.api.visitor_st", AcFunSettings.visitorSt)
                }
            },
            headers = headers(),
            timeoutMs = 12_000,
        )
        val root = JSONObject(r.body)
        if (root.optInt("result", -1) !in listOf(0, 1)) {
            error(root.optString("error_msg").ifBlank { "点赞失败" })
        }
        return if (on) "已点赞" else "已取消点赞"
    }

    /** 投香蕉（A站的「投币」）。count 1~5，会真实消耗账号香蕉。 */
    suspend fun banana(aid: Long, count: Int): String {
        requireLoggedIn()
        val r = Http.postForm(
            "$MAIN/rest/pc-direct/banana/throwBanana",
            form = mapOf(
                "count" to count.coerceIn(1, 5).toString(),
                "resourceId" to aid.toString(),
                "resourceType" to "1",
            ),
            headers = headers(),
            timeoutMs = 12_000,
        )
        val root = JSONObject(r.body)
        checkResult(root)
        return "已投 $count 根香蕉"
    }

    private fun requireLoggedIn() {
        if (!AcFunSettings.isLoggedIn) error("请先扫码登录 A站")
    }

    suspend fun test(): Result<String> = runCatching {
        val list = rank(0, 1, 5)
        if (list.isEmpty()) error("排行榜没有返回视频")
        val head = "连接正常，全站排行 ${list.size} 条" +
            if (AcFunSettings.isLoggedIn) " · 已登录 ${AcFunSettings.uname}" else " · 访客模式"
        // 顺带验证第一个视频的清晰度档位，确认取的是最高画质而非最低。
        val qualities = runCatching { detail(list.first().aid).streams.map { it.quality } }
            .getOrElse { listOf("详情失败：${it.message}") }
        "$head · 清晰度档位=$qualities"
    }

    // ───────────────────── 扫码登录 ─────────────────────

    data class QrResult(
        val imageData: String,
        val token: String,
        val signature: String,
        val expireMs: Long,
    )

    data class RawResponse(val body: String, val headers: Map<String, List<String>>)

    /**
     * 扫码三步必须共用同一个 CookieJar：qr/start 会下发会话 cookie，
     * 后续 scanResult / acceptResult 不带它就会被判成非法客户端（client error）。
     * scanResult 实测是长轮询（实测 20 秒不返回），所以 readTimeout 给 45 秒，
     * 由一次请求等到扫码状态变化，而不是 2 秒轮询制造一堆超时请求。
     */
    private val rawClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .cookieJar(object : okhttp3.CookieJar {
                private val jar = mutableListOf<okhttp3.Cookie>()
                override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
                    synchronized(jar) {
                        for (c in cookies) {
                            jar.removeAll { it.name == c.name && it.domain == c.domain }
                            jar.add(c)
                        }
                    }
                }
                override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> =
                    synchronized(jar) { jar.toList() }
            })
            .build()
    }

    private suspend fun getRaw(url: String): RawResponse = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).headers(okhttp3.Headers.Builder().apply {
            add("User-Agent", UA)
            add("Referer", "$MAIN/")
            add("Accept", "application/json, text/plain, */*")
        }.build()).get().build()
        rawClient.newCall(req).execute().use { r ->
            RawResponse(
                body = r.body?.string().orEmpty(),
                headers = r.headers.toMultimap(),
            )
        }
    }

    /** 初始 signature：scanResult 会下发新的，若新签名在 acceptResult 失败，回退到它再试一次。 */
    @Volatile private var qrInitialSig = ""

    /** 第一步：取二维码（imageData 是 base64 PNG）。 */
    suspend fun requestQr(): QrResult {
        val root = JSONObject(getRaw("https://scan.acfun.cn/rest/pc-direct/qr/start?type=WEB_LOGIN&_=${ms()}").body)
        checkResult(root)
        val token = root.optString("qrLoginToken")
        val sig = root.optString("qrLoginSignature")
        qrInitialSig = sig
        val image = root.optString("imageData")
        if (token.isBlank() || sig.isBlank() || image.isBlank()) error("二维码响应缺少必要字段")
        AcFunSettings.saveQr(token, sig)
        return QrResult(image, token, sig, root.optLong("expireTime", 120_000))
    }

    enum class QrState { WAITING, SCANNED, ACCEPTED }
    /** signature 用响应里原样返回的值，绝不从 SharedPreferences 二次读取。 */
    data class QrPoll(val state: QrState, val signature: String, val cookies: List<String>)

    /**
     * 第二步：查扫码状态（长轮询）。
     *
     * AcFun 是两段式确认：手机扫码 → SCANNED，用户在手机上点「确认登录」→ ACCEPTED。
     * 关键：手机点确认后服务端会下发**新的 qrLoginSignature**，acceptResult 必须用
     * 这个最新签名。所以这里每次响应都更新签名，并把状态原样返回给 UI：
     * - SCANNED 只表示「已扫码待确认」，不能立刻 acceptResult（服务端会挂起到超时，
     *   返回 result=10 client error）；
     * - 必须继续轮询直到 ACCEPTED，再用最新签名确认。
     * scanResult 的 ACCEPTED 响应本身也可能带 Set-Cookie，一并收集作为兜底。
     */
    suspend fun pollQr(): QrPoll {
        val token = AcFunSettings.qrToken
        val sig = AcFunSettings.qrSignature
        if (token.isBlank() || sig.isBlank()) error("二维码已失效，请重新获取")
        val r = getRaw("https://scan.acfun.cn/rest/pc-direct/qr/scanResult?qrLoginToken=$token&qrLoginSignature=$sig&_=${ms()}")
        val body = r.body
        if (body.isBlank()) error("扫码状态接口没有响应（长轮询超时）")
        val root = runCatching { JSONObject(body) }.getOrElse {
            Log.w(TAG, "scanResult 非 JSON：${body.take(160)}")
            error("扫码状态返回异常：${body.take(60)}")
        }
        Log.w(TAG, "scanResult result=${root.optInt("result", -1)} status=${root.optString("status")} msg=${root.optString("error_msg")}")
        if (root.optInt("result", -1) != 0) {
            val msg = root.optString("error_msg")
            if (msg.contains("expired", true)) error("二维码已过期")
            error("扫码状态查询失败：${msg.ifBlank { "未知错误" }}")
        }
        val newSig = root.optString("qrLoginSignature")
        if (newSig.isNotBlank()) AcFunSettings.updateQrSignature(newSig)
        val cookies = r.headers.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
            .map { it.substringBefore(';').trim() }
            .filter { it.isNotBlank() }
        val state = when (root.optString("status")) {
            "SCANNED" -> QrState.SCANNED
            "ACCEPTED" -> QrState.ACCEPTED
            else -> QrState.WAITING
        }
        Log.w(TAG, "scanResult state=$state newSig=${newSig.take(8)} cookies=${cookies.size}")
        // 响应里若没带新签名，退回请求时用的旧签名（SER-ACCEPT 前最后一次有效签名）
        return QrPoll(state, newSig.ifBlank { sig }, cookies)
    }

    /**
     * 第三步：确认登录，从 Set-Cookie 取登录态，再拉用户信息。
     * @param pollCookies scanResult 阶段（ACCEPTED 时）就已下发的 cookie，作为兜底：
     *        部分环境下 acceptResult 会返回 client error，但登录 cookie 其实
     *        已经随 scanResult 的 ACCEPTED 响应下发了，这时直接用它即可登录。
     */
    suspend fun acceptQr(
        pollCookies: List<String> = emptyList(),
        scanSignature: String = "",
    ): Pair<String, String> {
        val token = AcFunSettings.qrToken
        // 优先用 scanResult(SCANNED) 响应里原样带回的签名 —— 官方 SDK 就是这么做的：
        // 这个签名是一次性的，只配 acceptResult；绝不能从 SharedPreferences 二次读取。
        val sig = scanSignature.ifBlank { AcFunSettings.qrSignature }
        if (token.isBlank() || sig.isBlank()) error("二维码已失效，请重新获取")
        // 新签名优先；仅当它失败才回退初始签名，兼容个别服务端版本。
        val signatures = listOf(sig, qrInitialSig).filter { it.isNotBlank() }.distinct().ifEmpty { listOf(sig) }
        var r: RawResponse? = null
        var root: JSONObject? = null
        var accepted = false
        for ((attempt, useSig) in signatures.withIndex()) {
            if (accepted) break
            if (attempt > 0) kotlinx.coroutines.delay(1200L)
            val rr = getRaw("https://scan.acfun.cn/rest/pc-direct/qr/acceptResult?qrLoginToken=$token&qrLoginSignature=$useSig&_=${ms()}")
            r = rr
            val parsed = runCatching { JSONObject(rr.body) }.getOrNull()
            if (parsed == null) {
                Log.w(TAG, "acceptResult 非 JSON：${rr.body.take(160)}")
                continue
            }
            root = parsed
            val ok = parsed.optInt("result", -1) == 0 || parsed.optString("status") == "ACCEPTED"
            Log.w(
                TAG,
                "acceptResult 第${attempt + 1}次 sig=${useSig.take(8)} result=${parsed.optInt("result", -1)} " +
                    "status=${parsed.optString("status")} msg=${parsed.optString("error_msg")} body=${rr.body.take(200)}",
            )
            if (ok) accepted = true
        }
        // 取 cookie：优先 acceptResult 的响应，其次 scanResult(ACCEPTED) 的兜底 cookie。
        // 合并两者，避免只拿到一半会话信息。
        val acceptCookies = r?.headers?.entries
            ?.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            ?.flatMap { it.value }
            .orEmpty()
        val allCookies = (acceptCookies + pollCookies)
            .map { it.substringBefore(';').trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.substringBefore('=') } // 同名 cookie 保留第一次（acceptResult 优先）
        val cookie = buildString {
            allCookies.forEach { pair ->
                if (isNotEmpty()) append("; ")
                append(pair)
            }
        }
        if (cookie.isBlank()) error("登录响应没有带回 Cookie")
        val resultRoot = root ?: JSONObject()
        if (!accepted) Log.w(TAG, "acceptResult 未返回成功，但已收集到 cookie，尝试用兜底 cookie 完成登录")

        var uid = ""
        var name = ""
        var face = ""
        // 关键：显式把刚拿到的 cookie 传进去，不能依赖 headers() 从 isLoggedIn 推断，
        // 否则这一步是匿名请求，拉回来的是空/访客信息，uid 永远拿不到。
        runCatching {
            val info = getJson("$MAIN/rest/pc-direct/user/personalInfo", cookieOverride = cookie)
            val u = info.optJSONObject("info") ?: JSONObject()
            uid = u.optString("userId").ifBlank {
                val id = u.optLong("id", 0L)
                if (id > 0) id.toString() else ""
            }
            name = u.optString("userName").ifBlank { u.optString("nickname") }
            face = normalizeImage(u.optString("userImg")).orEmpty()
        }.onFailure { Log.w(TAG, "personalInfo 拉取失败：${it.message}") }

        // 兜底 1：acceptResult 响应体里常直接带 userId / user 对象。
        if (uid.isBlank()) {
            uid = resultRoot.optString("userId").ifBlank {
                (resultRoot.optJSONObject("user") ?: resultRoot.optJSONObject("info"))?.let { u ->
                    u.optString("userId").ifBlank {
                        val id = u.optLong("id", 0L); if (id > 0) id.toString() else ""
                    }
                }.orEmpty()
            }
        }
        // 兜底 2：从 Cookie 里解析 userId（AcFun 的 Set-Cookie 常含 userId=xxx）。
        if (uid.isBlank()) {
            uid = Regex("""(?:userId|uid|userId%3D)=(\d+)""").find(cookie)?.groupValues?.getOrNull(1).orEmpty()
        }
        Log.w(TAG, "扫码登录解析：uid=$uid name=$name cookie片段=${cookie.take(60)}")
        // uid 是 isLoggedIn 的必要条件，拉不到就不算登录成功，避免「显示成功但没登录」。
        if (uid.isBlank()) error("登录成功但未取到用户 ID，请重新扫码登录")

        AcFunSettings.applyLogin(cookie, uid, name.ifBlank { "A站用户" }, face)
        return name.ifBlank { uid } to cookie
    }

    // ───────────────────── 小工具 ─────────────────────

    private fun parseVideoArray(arr: JSONArray?): List<AcFunVideo> {
        if (arr == null) return emptyList()
        val out = mutableListOf<AcFunVideo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val aid = o.optLong("dougaId", o.optLong("contentId", o.optLong("resourceId")))
            if (aid <= 0) continue
            val title = o.optString("contentTitle")
                .ifBlank { o.optString("title") }
                .ifBlank { o.optString("videoTitle") }
            if (title.isBlank()) continue
            out += AcFunVideo(
                aid = aid,
                title = title,
                cover = normalizeImage(o.optString("videoCover").ifBlank { o.optString("coverUrl") }).orEmpty(),
                author = o.optString("userName").ifBlank { o.optString("userSignature") },
                authorId = o.optLong("userId"),
                viewCount = o.optLong("viewCount", numOf(o.opt("viewCountShow"))),
                danmakuCount = o.optLong("danmakuCount", o.optLong("danmakuCountShow")),
                durationMs = o.optLong("durationMillis", o.optLong("duration")),
                channelId = o.optInt("channelId"),
                channelName = o.optString("channelName"),
            )
        }
        return out
    }

    private fun numOf(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> runCatching {
            val s = v.trim()
            when {
                s.endsWith("万") -> (s.removeSuffix("万").toFloat() * 10_000).toLong()
                s.endsWith("亿") -> (s.removeSuffix("亿").toFloat() * 100_000_000).toLong()
                else -> s.filter { it.isDigit() }.toLongOrNull() ?: 0L
            }
        }.getOrDefault(0L)
        else -> 0L
    }

    private fun firstHttp(vararg values: Any?): String {
        for (v in values) {
            when (v) {
                is String -> if (v.startsWith("http")) return v
                is JSONObject -> {
                    val url = v.optString("url")
                    if (url.startsWith("http")) return url
                    val arr = v.optJSONArray("cdnUrls")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val u = arr.optJSONObject(i)?.optString("url").orEmpty()
                        if (u.startsWith("http")) return u
                    }
                }
            }
        }
        return ""
    }

    fun normalizeImage(s: String): String? = when {
        s.startsWith("http") -> s
        s.startsWith("//") -> "https:$s"
        else -> null
    }

    private fun unescape(s: String) = s
        .replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace("\\u002F", "/").replace("\\/", "/")

    private fun cleanHtml(s: String) = unescape(s.replace(Regex("<[^>]+>"), ""))
        .replace(Regex("""\[emot=[^\]]+\]"""), "[表情]")
        .trim()

    private fun timeText(ms: Long): String {
        if (ms <= 0) return ""
        val s = if (ms > 100_000_000_000L) ms / 1000 else ms
        val date = java.util.Date(s)
        return java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(date)
    }

    private fun String.tokenValue(name: String): String =
        split(';').map { it.trim() }.firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=').orEmpty()
}
