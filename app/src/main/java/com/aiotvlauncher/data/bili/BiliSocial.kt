package com.aiotvlauncher.data.bili

import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 一条评论（含最多 3 条楼中楼预览）。 */
data class BiliReply(
    val id: Long,
    val uname: String,
    val avatar: String?,
    val content: String,
    val likes: Int,
    val replyCount: Int,
    val timeSec: Long,
    val sub: List<BiliReply> = emptyList(),
)

/** 收藏夹。faved 表示当前稿件是否已在这个夹子里。 */
data class BiliFavFolder(
    val id: Long,
    val title: String,
    val faved: Boolean = false,
    val mediaCount: Int = 0,
    val cover: String? = null,
)

/** 个人空间资料。 */
data class BiliProfile(
    val mid: Long,
    val name: String,
    val face: String?,
    val sign: String,
    val level: Int,
    val following: Int,
    val follower: Int,
    val likes: Int,
    val views: Int,
    val vip: Boolean,
)

/** 三连状态。未登录时全是 false/0，UI 会据此把按钮置灰并提示先登录。 */
data class BiliActionState(
    val liked: Boolean = false,
    val coined: Int = 0,
    val folders: List<BiliFavFolder> = emptyList(),
) {
    val favored: Boolean get() = folders.any { it.faved }
}

/** 一条动态（视频动态 / 纯文字动态统一模型）。 */
data class BiliDynamic(
    val id: String,
    val author: String,
    val face: String?,
    val text: String,
    val timeSec: Long,
    val video: BiliVideo?,
)

data class BiliDynamicPage(val items: List<BiliDynamic>, val offset: String?, val hasMore: Boolean)

/**
 * 评论区 / 三连 / 动态。
 *
 * 这几个能力对登录态的要求不一样，代码里分开处理：
 * - **评论**：`x/v2/reply` 公开可读，不登录也能看；
 * - **点赞 / 投币 / 收藏**：写操作，必须 `SESSDATA + bili_jct(csrf)`，
 *   所以每个入口都先检查 [BiliSettings.isLoggedIn]，不登录直接返回可读的错误，
 *   绝不发一个注定失败、还可能被风控记一笔的请求；
 * - **动态**：`feed/all` 需要登录，未登录返回 -101。
 *
 * 三连是**真实改动用户账号**的操作：投币消耗硬币、收藏写进收藏夹。
 * UI 层因此对投币加了二次确认，这里不做任何自动/批量调用。
 */
object BiliSocial {

    private const val API = "https://api.bilibili.com"

    private fun h(): Map<String, String> = BiliApi.apiHeaders().toMutableMap().apply {
        // 动态接口的 Referer 必须是 t.bilibili.com，否则容易被判为异常请求
        put("Origin", "https://www.bilibili.com")
    }

    private suspend fun json(url: String, referer: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val headers = h().toMutableMap()
        if (referer != null) headers["Referer"] = referer
        val root = JSONObject(Http.getText(url, headers = headers, timeoutMs = 12_000))
        if (root.optInt("code", -1) != 0) {
            error("${root.optInt("code", -1)} ${root.optString("message")}")
        }
        root
    }

    private suspend fun post(url: String, form: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        if (!BiliSettings.isLoggedIn) error("请先扫码登录 B 站")
        val body = form.toMutableMap().apply { put("csrf", BiliSettings.csrf) }
        val resp = Http.postForm(url, form = body, headers = h(), timeoutMs = 12_000)
        val root = runCatching { JSONObject(resp.body) }.getOrElse { error("接口返回异常") }
        if (root.optInt("code", -1) != 0) error(root.optString("message").ifBlank { "操作失败" })
        root
    }

    private fun clean(s: String): String = s
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">")
        .trim()

    // ───────────────────── 评论 ─────────────────────

    /** @param sort 2 = 按热度，0 = 按时间。 */
    suspend fun replies(aid: Long, page: Int = 1, sort: Int = 2): Pair<List<BiliReply>, Int> {
        if (aid <= 0) return emptyList<BiliReply>() to 0
        val root = json("$API/x/v2/reply?type=1&oid=$aid&pn=$page&ps=20&sort=$sort")
        val data = root.optJSONObject("data") ?: return emptyList<BiliReply>() to 0
        val arr = data.optJSONArray("replies")
        val total = data.optJSONObject("page")?.optInt("count") ?: 0
        val list = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            parseReply(arr?.optJSONObject(i), withSub = true)
        }
        return list to total
    }

    private fun parseReply(o: JSONObject?, withSub: Boolean): BiliReply? {
        o ?: return null
        val member = o.optJSONObject("member")
        val content = o.optJSONObject("content")
        val text = content?.optString("message").orEmpty()
        if (text.isBlank()) return null
        val subs = if (withSub) {
            val arr = o.optJSONArray("replies")
            (0 until minOf(arr?.length() ?: 0, 3)).mapNotNull { i ->
                parseReply(arr?.optJSONObject(i), withSub = false)
            }
        } else emptyList()
        return BiliReply(
            id = o.optLong("rpid"),
            uname = member?.optString("uname").orEmpty().ifBlank { "匿名用户" },
            avatar = member?.optString("avatar")?.let { BiliApi.normalizeImage(it) },
            content = clean(text),
            likes = o.optInt("like"),
            replyCount = o.optInt("rcount"),
            timeSec = o.optLong("ctime"),
            sub = subs,
        )
    }

    // ───────────────────── 三连 ─────────────────────

    suspend fun actionState(bvid: String, aid: Long): BiliActionState = withContext(Dispatchers.IO) {
        if (!BiliSettings.isLoggedIn || bvid.isBlank()) return@withContext BiliActionState()
        var liked = false
        var coined = 0
        var folders = emptyList<BiliFavFolder>()
        runCatching { json("$API/x/web-interface/archive/has/like?bvid=$bvid") }
            .onSuccess { liked = it.opt("data") == 1 || it.optInt("data", 0) == 1 }
        runCatching { json("$API/x/web-interface/archive/coins?bvid=$bvid") }
            .onSuccess { r ->
                val d = r.opt("data")
                coined = if (d is Number) d.toInt() else (d as? JSONObject)?.optInt("multiply", 0) ?: 0
            }
        // 必须带 up_mid：不带时 B 站返回 -400「请求错误」，旧实现把异常吞掉后
        // folders 为空，UI 就误报「账号里没有可用收藏夹」——实际账号有 3 个夹子。
        folders = runCatching {
            val r = json("$API/x/v3/fav/folder/created/list-all?up_mid=${BiliSettings.mid}&rid=$aid&type=2")
            val arr = r.optJSONObject("data")?.optJSONArray("list")
            (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                val f = arr?.optJSONObject(i) ?: return@mapNotNull null
                BiliFavFolder(
                    id = f.optLong("id"),
                    title = f.optString("title").ifBlank { "默认收藏夹" },
                    faved = f.optInt("fav_state", 0) == 1,
                    mediaCount = f.optInt("media_count"),
                )
            }
        }.getOrElse {
            // 兜底：list-all 被风控时用老版 v2 接口，只拿不到 fav_state
            runCatching { favFolders(BiliSettings.mid, aid) }.getOrDefault(emptyList())
        }
        BiliActionState(liked = liked, coined = coined, folders = folders)
    }

    /** 账号创建的收藏夹列表。带 aid 时用 list-all 顺带取「是否已收藏该稿件」。 */
    suspend fun favFolders(mid: Long = BiliSettings.mid, aid: Long = 0): List<BiliFavFolder> =
        withContext(Dispatchers.IO) {
            if (!BiliSettings.isLoggedIn || mid <= 0) return@withContext emptyList()
            // 带封面的 created/list 优先（「我的收藏」页要用）
            runCatching {
                val r = json("$API/x/v3/fav/folder/created/list?pn=1&ps=50&up_mid=$mid")
                val arr = r.optJSONObject("data")?.optJSONArray("list")
                (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    val f = arr?.optJSONObject(i) ?: return@mapNotNull null
                    BiliFavFolder(
                        id = f.optLong("id"),
                        title = f.optString("title").ifBlank { "默认收藏夹" },
                        mediaCount = f.optInt("media_count"),
                        cover = BiliApi.normalizeImage(f.optString("cover")),
                    )
                }
            }.getOrElse {
                runCatching {
                    val r = json("$API/x/v2/fav/folder?pn=1&ps=50&vmid=$mid")
                    val arr = r.optJSONArray("data")
                    (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                        val f = arr?.optJSONObject(i) ?: return@mapNotNull null
                        BiliFavFolder(
                            id = f.optLong("media_id"),
                            title = f.optString("name").ifBlank { "默认收藏夹" },
                            mediaCount = f.optInt("cur_count"),
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }

    /** 收藏夹里的视频，点开可直接进稿件详情。 */
    suspend fun favMedias(folderId: Long, page: Int = 1, size: Int = 20): List<BiliVideo> =
        withContext(Dispatchers.IO) {
            if (!BiliSettings.isLoggedIn) return@withContext emptyList()
            val r = runCatching {
                json("$API/x/v3/fav/resource/list?media_id=$folderId&pn=$page&ps=$size&platform=web")
            }.getOrElse { return@withContext emptyList() }
            val arr = r.optJSONObject("data")?.optJSONArray("medias")
                ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val m = arr.optJSONObject(i) ?: return@mapNotNull null
                val bvid = m.optString("bvid").ifBlank { return@mapNotNull null }
                // 收藏接口把播放/弹幕/收藏数放在 cnt_info 里（不是 stat），
                // 不读的话卡片角标全是 0，看起来像坏数据。
                val cnt = m.optJSONObject("cnt_info")
                BiliVideo(
                    bvid = bvid,
                    aid = m.optLong("id"),
                    title = clean(m.optString("title")),
                    cover = BiliApi.normalizeImage(m.optString("cover")),
                    up = m.optJSONObject("upper")?.optString("name"),
                    durationSec = m.optLong("duration"),
                    views = cnt?.optLong("play") ?: 0,
                    danmaku = cnt?.optLong("danmaku") ?: 0,
                    likes = cnt?.optLong("collect") ?: 0,
                )
            }
        }

    /** 个人空间资料：card + 关系统计 + 播放/获赞统计，任一失败都不影响其余字段。 */
    suspend fun profile(mid: Long = BiliSettings.mid): BiliProfile = withContext(Dispatchers.IO) {
        val card = runCatching { json("$API/x/web-interface/card?mid=$mid&photo=false") }
            .getOrNull()?.optJSONObject("data")?.optJSONObject("card")
        val stat = runCatching { json("$API/x/relation/stat?vmid=$mid") }
            .getOrNull()?.optJSONObject("data")
        val up = runCatching { json("$API/x/space/upstat?mid=$mid") }
            .getOrNull()?.optJSONObject("data")
        val nav = runCatching { json("$API/x/web-interface/nav") }
            .getOrNull()?.optJSONObject("data")
        BiliProfile(
            mid = mid,
            name = card?.optString("name").orEmpty().ifBlank { BiliSettings.uname },
            face = BiliApi.normalizeImage(card?.optString("face").orEmpty())
                ?: BiliSettings.face.takeIf { it.isNotBlank() },
            sign = card?.optString("sign").orEmpty(),
            level = nav?.optJSONObject("level_info")?.optInt("current_level")
                ?: card?.optJSONObject("level_info")?.optInt("current_level") ?: 0,
            following = stat?.optInt("following") ?: card?.optInt("attention") ?: 0,
            follower = stat?.optInt("follower") ?: card?.optInt("fans") ?: 0,
            likes = up?.optInt("likes") ?: 0,
            views = up?.optJSONObject("archive")?.optInt("view") ?: 0,
            vip = nav?.optBoolean("vipStatus", false) == true
                || nav?.optJSONObject("vip")?.optInt("status", 0) == 1,
        )
    }

    suspend fun like(bvid: String, like: Boolean) {
        post(
            "$API/x/web-interface/archive/like",
            mapOf("bvid" to bvid, "like" to if (like) "1" else "2"),
        )
    }

    /** @param count 1 或 2 枚硬币；调用方必须先做二次确认。 */
    suspend fun coin(bvid: String, count: Int) {
        post(
            "$API/x/web-interface/coin/add",
            mapOf(
                "bvid" to bvid,
                "multiply" to count.coerceIn(1, 2).toString(),
                "select_like" to "0",
            ),
        )
    }

    suspend fun favorite(aid: Long, folderId: Long, add: Boolean) {
        post(
            "$API/x/v3/fav/resource/deal",
            mapOf(
                "rid" to aid.toString(),
                "type" to "2",
                "add_media_ids" to if (add) folderId.toString() else "",
                "del_media_ids" to if (add) "" else folderId.toString(),
                "platform" to "web",
            ),
        )
    }

    // ───────────────────── 动态 ─────────────────────

    suspend fun dynamicFeed(offset: String? = null): BiliDynamicPage {
        if (!BiliSettings.isLoggedIn) error("动态需要登录：请先在「B站设置」里扫码登录")
        val url = buildString {
            append("$API/x/polymer/web-dynamic/v1/feed/all?type=all&timezone_offset=-480&features=itemOpusStyle")
            if (!offset.isNullOrBlank()) append("&offset=${java.net.URLEncoder.encode(offset, "UTF-8")}")
        }
        val root = json(url, referer = "https://t.bilibili.com/")
        val data = root.optJSONObject("data") ?: return BiliDynamicPage(emptyList(), null, false)
        val arr = data.optJSONArray("items")
        val items = (0 until (arr?.length() ?: 0)).mapNotNull { i -> parseDynamic(arr?.optJSONObject(i)) }
        return BiliDynamicPage(
            items = items,
            offset = data.optString("offset").ifBlank { null },
            hasMore = data.optBoolean("has_more", false),
        )
    }

    private fun parseDynamic(o: JSONObject?): BiliDynamic? {
        o ?: return null
        val modules = o.optJSONObject("modules") ?: return null
        val author = modules.optJSONObject("module_author") ?: return null
        val dyn = modules.optJSONObject("module_dynamic")
        val text = clean(
            dyn?.optJSONObject("desc")?.optString("text").orEmpty()
                .ifBlank { dyn?.optJSONObject("major")?.optJSONObject("opus")?.optJSONObject("summary")?.optString("text").orEmpty() }
        )
        val archive = dyn?.optJSONObject("major")?.optJSONObject("archive")
        val video = if (archive != null && archive.optString("bvid").isNotBlank()) {
            BiliVideo(
                bvid = archive.optString("bvid"),
                aid = archive.optLong("aid"),
                title = clean(archive.optString("title")),
                cover = BiliApi.normalizeImage(archive.optString("cover")),
                durationSec = 0,
                desc = clean(archive.optString("desc")),
                up = author.optString("name"),
            )
        } else null
        if (text.isBlank() && video == null) return null
        return BiliDynamic(
            id = o.optString("id_str").ifBlank { o.optString("id") },
            author = author.optString("name").ifBlank { "UP 主" },
            face = BiliApi.normalizeImage(author.optString("face")),
            text = text,
            timeSec = author.optJSONObject("pub")?.optLong("ts")
                ?: author.optLong("pub_ts"),
            video = video,
        )
    }
}
