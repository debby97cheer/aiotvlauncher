package com.aiotvlauncher.data.douyin

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.PlaybackHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class DouyinApiException(
    message: String,
    val loginRequired: Boolean = false,
    val verificationRequired: Boolean = false,
    val statusCode: Int = 0,
) : Exception(message)

/**
 * 抖音核心服务层（参考 `yangyu2004/myDV` 与 `mytv-android/myDV`）：
 * - 免登录访客会话自动引导（`s_v_web_id` + `ttwid` + 首页 Cookie + `msToken` + `webId`）；
 * - 支持账号 Cookie 登录、退出、自动轮换响应 Cookie；
 * - 全量接口：推荐流（多批次聚合 + 过滤竖屏 + 防重播）、搜索 / 热搜 / 搜索联想、
 *   关注直播间（HLS 优先 + FLV 兜底）、弹幕、作者资料与作品、我的（作品/喜欢/收藏/关注/历史）、
 *   点赞/收藏/关注/写入观看历史。
 */
object DouyinApi {

    private const val TAG = "DouyinApi"
    private const val PREF = "nexttv_douyin_session"
    private const val K_USER_COOKIE = "user_cookie"
    private const val K_USER_WEBID = "user_webid"
    private const val K_GUEST_COOKIE = "guest_cookie"
    private const val K_GUEST_WEBID = "guest_webid"

    private val BASE_URL: HttpUrl = "https://www.douyin.com/".toHttpUrl()
    private val LANDING_URL: HttpUrl = "https://www.douyin.com/?recommend=1".toHttpUrl()
    private val TTWID_URL: HttpUrl = "https://ttwid.bytedance.com/ttwid/union/register/".toHttpUrl()
    private val MSTOKEN_URL: HttpUrl = "https://mssdk.bytedance.com/web/report".toHttpUrl()

    private val signer = DouyinSigner()
    private val random = SecureRandom()
    private val rotationLock = Any()

    @Volatile
    private var app: Context? = null

    @Volatile
    private var userCookie: DouyinCookie = DouyinCookie.EMPTY

    @Volatile
    private var guestCookie: DouyinCookie = DouyinCookie.EMPTY

    var isLoggedIn by mutableStateOf(false)
        private set

    var currentUser by mutableStateOf<DouyinUserProfile?>(null)
        private set

    private fun client(): OkHttpClient {
        // 抖音属于国内直连服务，优先走 PlaybackHttp 的国内直连客户端（挂代理时也能秒开）
        val base = runCatching { PlaybackHttp.pickClientFor("https://www.douyin.com/").first }
            .getOrElse { PlaybackHttp.compatClient }
        return base.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        DouyinSettings.init(ctx)
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val rawUser = p.getString(K_USER_COOKIE, null).orEmpty()
        if (rawUser.isNotBlank()) {
            runCatching {
                var c = DouyinCookie.parse(rawUser)
                p.getString(K_USER_WEBID, null)?.takeIf { it.isNotBlank() }?.let { c = c.withWebId(it) }
                userCookie = c
                isLoggedIn = c.isAuthenticated
            }
        }
        val rawGuest = p.getString(K_GUEST_COOKIE, null).orEmpty()
        if (rawGuest.isNotBlank()) {
            runCatching {
                var c = DouyinCookie.parse(rawGuest)
                p.getString(K_GUEST_WEBID, null)?.takeIf { it.isNotBlank() }?.let { c = c.withWebId(it) }
                guestCookie = c
            }
        }
    }

    fun activeCookieHeader(): String? {
        val active = activeCookieSnapshot()
        return if (active.isEmpty) null else active.toRequestHeader()
    }

    fun playbackHeaders(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = DouyinWebProfile.USER_AGENT
        h["Referer"] = "https://www.douyin.com/"
        h["Origin"] = "https://www.douyin.com"
        activeCookieHeader()?.let { h["Cookie"] = it }
        return h
    }

    private fun activeCookieSnapshot(): DouyinCookie =
        if (!userCookie.isEmpty) userCookie else guestCookie

    /** 保存用户登录 Cookie，并补齐浏览器指纹/ttwid/msToken 后拉取个人资料。 */
    suspend fun loginWithCookie(rawCookie: String): Result<DouyinUserProfile> = withContext(Dispatchers.IO) {
        runCatching {
            val parsed = DouyinCookie.parse(rawCookie)
            if (parsed.isEmpty) throw DouyinApiException("Cookie 为空，请重新粘贴或扫码")
            val prepared = bootstrapCookie(parsed)
            userCookie = prepared
            persistCookie(isUser = true, cookie = prepared)
            val profile = fetchCurrentUserInternal(prepared)
            currentUser = profile
            isLoggedIn = true
            profile
        }.onFailure {
            Log.w(TAG, "登录校验失败：${it.message}")
        }
    }

    fun logout() {
        userCookie = DouyinCookie.EMPTY
        currentUser = null
        isLoggedIn = false
        app?.getSharedPreferences(PREF, Context.MODE_PRIVATE)?.edit()
            ?.remove(K_USER_COOKIE)
            ?.remove(K_USER_WEBID)
            ?.apply()
    }

    /** 确保存在可用会话（已登录优先，否则自动引导免登录访客 Cookie）。 */
    suspend fun ensureSession(): DouyinCookie = withContext(Dispatchers.IO) {
        if (!userCookie.isEmpty) {
            if (currentUser == null && userCookie.isAuthenticated) {
                runCatching { currentUser = fetchCurrentUserInternal(userCookie) }
            }
            return@withContext userCookie
        }
        if (!guestCookie.isEmpty && !guestCookie.getValue("ttwid").isNullOrBlank()) {
            return@withContext guestCookie
        }
        val bootstrapped = bootstrapCookie(guestCookie)
        guestCookie = bootstrapped
        persistCookie(isUser = false, cookie = bootstrapped)
        bootstrapped
    }

    private fun persistCookie(isUser: Boolean, cookie: DouyinCookie) {
        val p = app?.getSharedPreferences(PREF, Context.MODE_PRIVATE) ?: return
        p.edit().apply {
            if (isUser) {
                putString(K_USER_COOKIE, cookie.toRequestHeader())
                if (cookie.webId != null) putString(K_USER_WEBID, cookie.webId) else remove(K_USER_WEBID)
            } else {
                putString(K_GUEST_COOKIE, cookie.toRequestHeader())
                if (cookie.webId != null) putString(K_GUEST_WEBID, cookie.webId) else remove(K_GUEST_WEBID)
            }
        }.apply()
    }

    // ───────────────────── Guest & Browser Bootstrap ─────────────────────

    private fun bootstrapCookie(original: DouyinCookie): DouyinCookie {
        var cookie = original
        if (cookie.getValue("s_v_web_id").isNullOrBlank()) {
            cookie = cookie.withValue("s_v_web_id", "verify_" + UUID.randomUUID().toString().replace('-', '_'))
        }
        if (cookie.getValue("ttwid").isNullOrBlank()) {
            runCatching { registerTtwid() }.getOrNull()?.let {
                cookie = cookie.withValue("ttwid", it)
            }
        }
        val http = client()
        var target = LANDING_URL
        val responseCookieNames = mutableSetOf<String>()
        for (attempt in 0..5) {
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", DouyinWebProfile.USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", DouyinWebProfile.ACCEPT_LANGUAGE)
                .header("Sec-CH-UA", DouyinWebProfile.SEC_CH_UA)
                .header("Sec-CH-UA-Mobile", DouyinWebProfile.SEC_CH_UA_MOBILE)
                .header("Sec-CH-UA-Platform", DouyinWebProfile.SEC_CH_UA_PLATFORM)
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", if (attempt == 0) "none" else "same-origin")
                .header("Upgrade-Insecure-Requests", "1")
                .apply { if (!cookie.isEmpty) header("Cookie", cookie.toRequestHeader()) }
                .build()
            val nextUrl = runCatching {
                http.newCall(req).execute().use { resp ->
                    val now = System.currentTimeMillis()
                    for (c in Cookie.parseAll(resp.request.url, resp.headers)) {
                        if (!c.matches(resp.request.url)) continue
                        responseCookieNames.add(c.name)
                        cookie = if (c.expiresAt <= now) {
                            cookie.withoutValue(c.name)
                        } else {
                            runCatching { cookie.withValue(c.name, c.value) }.getOrDefault(cookie)
                        }
                    }
                    if (resp.code in setOf(301, 302, 303, 307, 308)) {
                        resp.header("Location")?.let(target::resolve)
                    } else {
                        val html = resp.body?.string().orEmpty()
                        for (name in listOf("msToken", "odin_tt")) {
                            if (name !in responseCookieNames && cookie.getValue(name).isNullOrBlank()) {
                                extractJsonStringField(html, name)?.let { v ->
                                    cookie = runCatching { cookie.withValue(name, v) }.getOrDefault(cookie)
                                }
                            }
                        }
                        if (cookie.webId == null) {
                            val id = extractJsonStringField(html, "user_unique_id")
                                ?: extractJsonStringField(html.replace("\\\"", "\""), "user_unique_id")
                            if (id != null && id.matches(Regex("[0-9]{1,64}"))) {
                                cookie = cookie.withWebId(id)
                            }
                        }
                        null
                    }
                }
            }.getOrNull() ?: break
            target = nextUrl
        }
        if (cookie.getValue("msToken").isNullOrBlank()) {
            val token = runCatching { fetchLiveMsToken() }.getOrNull() ?: randomMsToken()
            cookie = runCatching { cookie.withValue("msToken", token) }.getOrDefault(cookie)
        }
        return cookie
    }

    private fun registerTtwid(): String? {
        val body = """{"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com","migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}"""
        val req = Request.Builder()
            .url(TTWID_URL)
            .header("User-Agent", DouyinWebProfile.USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", "https://www.douyin.com")
            .header("Referer", "https://www.douyin.com/")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            Cookie.parseAll(TTWID_URL, resp.headers)
                .firstOrNull { it.name == "ttwid" && it.value.isNotBlank() }?.value
                ?: runCatching {
                    JSONObject(resp.body?.string().orEmpty()).optString("ttwid").takeIf { it.isNotBlank() }
                }.getOrNull()
        }
    }

    private fun fetchLiveMsToken(): String? {
        val ts = System.currentTimeMillis() / 1000L
        val body = """{"magic":538969122,"version":1,"dataType":8,"strData":"","tspFromClient":$ts}"""
        val req = Request.Builder()
            .url(MSTOKEN_URL)
            .header("User-Agent", DouyinWebProfile.USER_AGENT)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            Cookie.parseAll(MSTOKEN_URL, resp.headers)
                .firstOrNull { it.name == "msToken" && it.value.length in 100..256 }?.value
        }
    }

    private fun randomMsToken(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(128)
        repeat(126) { sb.append(chars[random.nextInt(chars.length)]) }
        return sb.append("==").toString()
    }

    private fun extractJsonStringField(html: String, field: String): String? {
        val m = Regex("\"${Regex.escape(field)}\"\\s*:\\s*\"([^\"\\\\]{1,4096})\"").find(html)
        return m?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    // ───────────────────── Signed Execution ─────────────────────

    private suspend fun signedGet(
        path: String,
        params: Map<String, String>,
        cookie: DouyinCookie,
        referer: String = defaultReferer(path, params),
        retries: Int = 5,
    ): JSONObject = signedExecute("GET", path, params, cookie, referer, retries)

    private suspend fun signedPost(
        path: String,
        formParams: Map<String, String>,
        cookie: DouyinCookie,
        referer: String = defaultReferer(path, formParams),
    ): JSONObject = signedExecute("POST", path, formParams, cookie, referer, retries = 0)

    private suspend fun signedExecute(
        method: String,
        path: String,
        params: Map<String, String>,
        cookie: DouyinCookie,
        referer: String,
        retries: Int,
    ): JSONObject = withContext(Dispatchers.IO) {
        val http = client()
        var currentCookie = cookie
        for (attempt in 0..retries) {
            val common = DouyinWebProfile.commonParams()
            mapOf(
                "dy_swidth" to "screen_width",
                "dy_sheight" to "screen_height",
                "device_web_cpu_core" to "cpu_core_num",
                "device_web_memory_size" to "device_memory",
            ).forEach { (ck, field) ->
                currentCookie.getValue(ck)?.let { common[field] = it }
            }
            currentCookie.getValue("s_v_web_id")?.let { common["verifyFp"] = it; common["fp"] = it }
            currentCookie.getValue("UIFID")?.let { common["uifid"] = it }
            currentCookie.webId?.let { common["webid"] = it }

            val sessionMsToken = currentCookie.getValue("msToken").orEmpty()
            val query = LinkedHashMap(common)
            if (method == "GET") query.putAll(params)
            query["msToken"] = sessionMsToken
            query["a_bogus"] = signer.sign(method, query)

            val url = BASE_URL.newBuilder()
                .encodedPath(path)
                .encodedQuery(DouyinWebProfile.encodeParameters(query))
                .build()

            val rb = Request.Builder()
                .url(url)
                .header("User-Agent", DouyinWebProfile.USER_AGENT)
                .header("Referer", referer)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", DouyinWebProfile.ACCEPT_LANGUAGE)
                .header("Sec-CH-UA", DouyinWebProfile.SEC_CH_UA)
                .header("Sec-CH-UA-Mobile", DouyinWebProfile.SEC_CH_UA_MOBILE)
                .header("Sec-CH-UA-Platform", DouyinWebProfile.SEC_CH_UA_PLATFORM)
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("x-tt-argus", "1")
            if (!currentCookie.isEmpty) rb.header("Cookie", currentCookie.toRequestHeader())
            if (method == "POST") {
                val fb = FormBody.Builder()
                val formAll = LinkedHashMap(common)
                if (sessionMsToken.isNotEmpty()) formAll["msToken"] = sessionMsToken
                formAll.putAll(params)
                formAll.forEach { (k, v) -> fb.add(k, v) }
                rb.header("Origin", "https://www.douyin.com")
                rb.header("X-Secsdk-Csrf-Token", "DOWNGRADE")
                currentCookie.getValue("UIFID")?.let { rb.header("Uifid", it) }
                rb.post(fb.build())
            }

            val parsed = http.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) throw DouyinApiException("请求失败（HTTP ${resp.code}）", statusCode = resp.code)
                absorbCookies(resp.request.url, resp.headers)
                currentCookie = activeCookieSnapshot()
                val body = resp.body?.string().orEmpty()
                if (body.isBlank() && attempt < retries) {
                    null
                } else {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                        ?: throw DouyinApiException("抖音接口返回异常数据，请稍后重试")
                    val status = obj.optInt("status_code", -1)
                    if (status in setOf(8, 2096, 10008)) {
                        throw DouyinApiException("需要登录抖音账号后才能查看", loginRequired = true, statusCode = status)
                    }
                    if (status != 0) {
                        throw DouyinApiException(
                            obj.optString("status_msg").ifBlank { "抖音服务返回错误码 $status" },
                            statusCode = status,
                        )
                    }
                    obj
                }
            }
            if (parsed != null) return@withContext parsed
            delay(50L)
        }
        throw DouyinApiException("抖音返回空内容，请稍后重试或扫码登录")
    }

    private fun absorbCookies(url: HttpUrl, headers: okhttp3.Headers) {
        val received = Cookie.parseAll(url, headers).filter { it.matches(url) }
        if (received.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(rotationLock) {
            val isUser = !userCookie.isEmpty
            var c = if (isUser) userCookie else guestCookie
            var changed = false
            for (r in received) {
                if (r.expiresAt <= now) {
                    if (r.name !in setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "uid_tt_ss")) {
                        if (c.getValue(r.name) != null) {
                            c = c.withoutValue(r.name)
                            changed = true
                        }
                    }
                } else if (r.value.isNotBlank() && c.getValue(r.name) != r.value) {
                    c = runCatching { c.withValue(r.name, r.value) }.getOrDefault(c)
                    changed = true
                }
            }
            if (changed) {
                if (isUser) userCookie = c else guestCookie = c
                persistCookie(isUser, c)
            }
        }
    }

    private fun defaultReferer(path: String, params: Map<String, String>): String = when (path) {
        "/aweme/v1/web/tab/feed/" -> "https://www.douyin.com/?recommend=1"
        "/aweme/v1/web/user/profile/self/" -> "https://www.douyin.com/user/self"
        "/webcast/web/feed/follow/" -> "https://www.douyin.com/follow/live"
        "/aweme/v1/web/general/search/single/", "/aweme/v1/web/search/sug/" ->
            params["keyword"]?.let { "https://www.douyin.com/search/${URLEncoder.encode(it, "UTF-8")}?type=general" }
                ?: "https://www.douyin.com/"
        "/aweme/v1/web/aweme/detail/", "/aweme/v1/web/danmaku/get_v2/",
        "/aweme/v1/web/commit/item/digg/", "/aweme/v1/web/aweme/collect/" ->
            (params["aweme_id"] ?: params["item_id"])?.let { "https://www.douyin.com/video/$it" }
                ?: "https://www.douyin.com/"
        else -> params["sec_user_id"]?.let { "https://www.douyin.com/user/$it" } ?: "https://www.douyin.com/"
    }

    // ───────────────────── High-level Endpoints ─────────────────────

    suspend fun fetchRecommendations(
        refreshIndex: Long = 1L,
        filterVertical: Boolean = DouyinSettings.filterVertical,
        dedupWatched: Boolean = false,
    ): DouyinPage<DouyinVideo> = withContext(Dispatchers.IO) {
        val cookie = ensureSession()
        val aggregated = ArrayList<DouyinVideo>(12)
        val seen = HashSet<String>()
        var cursor = refreshIndex.coerceAtLeast(1L)
        var hasMore = true
        var batches = 0
        while (batches < 3 && aggregated.size < 10 && hasMore) {
            val results = coroutineScope {
                (0 until 2).map { offset ->
                    val idx = cursor + offset
                    async {
                        runCatching {
                            val raw = signedGet(
                                "/aweme/v1/web/tab/feed/",
                                linkedMapOf(
                                    "tag_id" to "",
                                    "share_aweme_id" to "",
                                    "live_insert_type" to "",
                                    "count" to "20",
                                    "refresh_index" to idx.toString(),
                                    "video_type_select" to "1",
                                    "aweme_pc_rec_raw_data" to """{"is_client":false,"ff_danmaku_status":1,"danmaku_switch_status":1,"is_auto_play":0,"is_full_screen":0,"is_full_webscreen":0,"is_mute":0,"is_speed":1,"is_visible":1,"related_recommend":1}""",
                                ),
                                cookie,
                            )
                            decodeRecommendations(raw, idx)
                        }
                    }
                }.awaitAll()
            }
            var firstErr: Throwable? = null
            var anyOk = false
            for (r in results) {
                val err = r.exceptionOrNull()
                if (err != null) {
                    if (firstErr == null) firstErr = err
                    continue
                }
                val page = r.getOrThrow()
                anyOk = true
                for (v in page.items) {
                    if (filterVertical && !v.isLandscape) continue
                    if (dedupWatched && DouyinSettings.isWatched(v.videoId)) continue
                    if (seen.add(v.videoId)) aggregated += v
                }
                cursor = maxOf(cursor, page.nextCursor)
                hasMore = hasMore && page.hasMore
            }
            if (!anyOk && aggregated.isEmpty()) {
                throw firstErr ?: DouyinApiException("获取抖音推荐失败")
            }
            batches++
        }
        DouyinPage(aggregated, cursor, hasMore)
    }

    suspend fun searchVideos(keyword: String, offset: Long = 0L): DouyinPage<DouyinVideo> = withContext(Dispatchers.IO) {
        val q = keyword.trim()
        if (q.isEmpty()) return@withContext DouyinPage(emptyList())
        val cookie = ensureSession()
        val raw = signedGet(
            "/aweme/v1/web/general/search/single/",
            linkedMapOf(
                "search_channel" to "aweme_general",
                "enable_history" to "0",
                "keyword" to q,
                "query_correct_type" to "1",
                "offset" to offset.toString(),
                "count" to "15",
                "need_filter_settings" to "0",
                "list_type" to "single",
            ),
            cookie,
        )
        decodeSearchResults(raw)
    }

    suspend fun fetchHotSearches(): List<DouyinHotSearch> = withContext(Dispatchers.IO) {
        val cookie = ensureSession()
        val raw = signedGet("/aweme/v1/web/hot/search/list/", emptyMap(), cookie)
        val words = raw.optJSONObject("data")?.optJSONArray("word_list") ?: JSONArray()
        (0 until words.length()).mapNotNull { i ->
            val o = words.optJSONObject(i) ?: return@mapNotNull null
            val w = o.optString("word").trim()
            if (w.isEmpty()) null
            else DouyinHotSearch(w, o.optLong("hot_value", 0), o.optInt("position", i + 1))
        }
    }

    suspend fun fetchSearchSuggestions(keyword: String): List<String> = withContext(Dispatchers.IO) {
        val q = keyword.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val cookie = ensureSession()
        val raw = signedGet(
            "/aweme/v1/web/search/sug/",
            linkedMapOf("keyword" to q, "source" to "aweme_video_web"),
            cookie,
        )
        val arr = raw.optJSONArray("data") ?: raw.optJSONArray("sug_list") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            o.optString("content").ifBlank { o.optString("keyword") }.trim().takeIf { it.isNotEmpty() }
        }.distinct()
    }

    suspend fun fetchVideoDetail(videoId: String): DouyinVideo = withContext(Dispatchers.IO) {
        val cookie = ensureSession()
        val raw = signedGet("/aweme/v1/web/aweme/detail/", mapOf("aweme_id" to videoId), cookie)
        val d = raw.optJSONObject("aweme_detail")
            ?: throw DouyinApiException("未找到该视频详情")
        decodeVideo(d) ?: throw DouyinApiException("解析视频详情失败")
    }

    suspend fun fetchDanmaku(video: DouyinVideo, startMs: Long, endMs: Long): List<DouyinDanmaku> =
        withContext(Dispatchers.IO) {
            val cookie = ensureSession()
            val token = video.danmakuToken.ifBlank {
                runCatching { fetchVideoDetail(video.videoId).danmakuToken }.getOrDefault("")
            }
            if (token.isBlank()) return@withContext emptyList()
            val dur = video.durationMs.coerceAtLeast(endMs)
            val safeEnd = minOf(endMs, startMs + 60_000L, dur)
            if (safeEnd <= startMs) return@withContext emptyList()
            val raw = signedGet(
                "/aweme/v1/web/danmaku/get_v2/",
                linkedMapOf(
                    "app_name" to "aweme",
                    "format" to "json",
                    "group_id" to video.videoId,
                    "item_id" to video.videoId,
                    "start_time" to startMs.toString(),
                    "end_time" to safeEnd.toString(),
                    "duration" to dur.toString(),
                    "authentication_token" to token,
                    "pc_libra_divert" to "Windows",
                    "support_h265" to "0",
                    "support_dash" to "1",
                    "version_code" to "170400",
                    "version_name" to "17.4.0",
                ),
                cookie,
            )
            val arr = raw.optJSONArray("danmaku_list") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val status = o.optInt("status", 1)
                val isAd = o.optBoolean("is_ad", false)
                val cid = o.optString("danmaku_id").ifBlank { "$i" }
                val txt = o.optString("text").trim()
                val off = o.optLong("offset_time", -1L)
                if (status == 1 && !isAd && txt.isNotEmpty() && off >= 0) {
                    DouyinDanmaku(cid, txt, off)
                } else null
            }.distinctBy { it.commentId }.sortedBy { it.offsetMs }
        }

    data class LivePartition(val key: String, val label: String)

    /** 免登录公开直播分区（直接解析 live.douyin.com/categorynew/{key} 服务端渲染数据，无需账号即可看播）。 */
    val PUBLIC_LIVE_PARTITIONS: List<LivePartition> = listOf(
        LivePartition("1_720", "热门游戏"),
        LivePartition("4_105", "舞蹈"),
        LivePartition("4_102", "音乐"),
        LivePartition("4_101", "聊天"),
        LivePartition("4_104", "二次元"),
        LivePartition("4_107", "生活"),
        LivePartition("4_106", "文化"),
        LivePartition("4_108", "运动"),
        LivePartition("1_1010045", "王者荣耀"),
        LivePartition("1_1010014", "英雄联盟"),
    )

    const val FOLLOWED_LIVE_KEY = "__follow__"

    /**
     * 免登录获取抖音热门/分区在播直播间（直接拉取 `live.douyin.com/categorynew/{partitionKey}` 的 SSR 房间数据，
     * 含完整 HLS + FLV 多档拉流地址，无需登录即可直接播放）。
     */
    suspend fun fetchPublicLiveRooms(partitionKey: String = "1_720"): List<DouyinLiveRoom> = withContext(Dispatchers.IO) {
        val safeKey = partitionKey.trim().ifEmpty { "1_720" }
        val url = "https://live.douyin.com/categorynew/$safeKey"
        val http = client()

        fun requestOnce(withCookie: Boolean): String {
            val rb = Request.Builder()
                .url(url)
                .header("User-Agent", DouyinWebProfile.USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                .header("Accept-Language", DouyinWebProfile.ACCEPT_LANGUAGE)
                .header("Referer", "https://live.douyin.com/")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Upgrade-Insecure-Requests", "1")
            if (withCookie) {
                val cookie = activeCookieSnapshot()
                if (!cookie.isEmpty) rb.header("Cookie", cookie.toRequestHeader())
            }
            return http.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw DouyinApiException("获取热门直播失败（HTTP ${resp.code}）", statusCode = resp.code)
                }
                absorbCookies(resp.request.url, resp.headers)
                resp.body?.string().orEmpty()
            }
        }

        // 先用干净无 Cookie 浏览器请求（实测稳定下发完整 SSR 房间列表），若为空再带当前会话重拉一次
        val html = requestOnce(withCookie = false)
        var rooms = parsePublicLiveRoomsFromHtml(html)
        if (rooms.isEmpty()) {
            val retryHtml = requestOnce(withCookie = true)
            rooms = parsePublicLiveRoomsFromHtml(retryHtml)
            Log.i(TAG, "免登直播重试 partition=$safeKey html1=${html.length} html2=${retryHtml.length} rooms=${rooms.size}")
        } else {
            Log.i(TAG, "免登直播加载成功 partition=$safeKey html=${html.length} rooms=${rooms.size}")
        }
        rooms
    }

    /** 从 `live.douyin.com/categorynew/{partition}` 的 RSC/SSR HTML 中提取所有带播放流的房间对象（纯线性扫描，避免 Android 正则大串栈溢出）。 */
    internal fun parsePublicLiveRoomsFromHtml(html: String): List<DouyinLiveRoom> {
        if (html.isBlank()) return emptyList()
        val out = ArrayList<DouyinLiveRoom>()
        val seen = HashSet<String>()

        fun extractFromText(payload: String) {
            if (!payload.contains("hls_pull_url_map") && !payload.contains("flv_pull_url")) return
            val marker = "\"room\":{"
            var searchFrom = 0
            while (searchFrom < payload.length) {
                val idx = payload.indexOf(marker, searchFrom)
                if (idx < 0) break
                val objStart = idx + marker.length - 1
                val objEnd = findBalancedJsonObjectEnd(payload, objStart)
                if (objEnd <= objStart) {
                    searchFrom = objStart + 1
                    continue
                }
                val slice = payload.substring(objStart, objEnd + 1)
                if (slice.contains("stream_url")) {
                    runCatching { JSONObject(slice) }.getOrNull()?.let { roomObj ->
                        val decoded = decodeLiveRoom(roomObj, "")
                        if (decoded != null && seen.add(decoded.roomId)) {
                            out += decoded
                        }
                    }
                }
                searchFrom = objEnd + 1
            }
        }

        // 1) O(N) 线性扫描 Next.js / Pace RSC flight 数据块：`self.__pace_f.push([1,"..."])`
        //    注意：单个数据块可达 300KB+，绝不能用 `(?:[^"\\]|\\.)*` 正则（Android ICU 正则会回溯溢出返回 0 匹配）。
        val pushMarker = "self.__pace_f.push("
        var cursor = 0
        val n = html.length
        while (cursor < n) {
            val pos = html.indexOf(pushMarker, cursor)
            if (pos < 0) break
            var i = pos + pushMarker.length
            // 定位到 `[1, "` 中的开引号
            val quoteStart = html.indexOf('"', i)
            if (quoteStart < 0 || quoteStart - i > 24) {
                cursor = i
                continue
            }
            // 线性扫描直到未转义的闭引号
            var j = quoteStart + 1
            while (j < n) {
                val c = html[j]
                if (c == '\\') {
                    j += 2
                    continue
                }
                if (c == '"') break
                j++
            }
            if (j >= n) break
            val rawLiteral = html.substring(quoteStart + 1, j)
            cursor = j + 1
            if (!rawLiteral.contains("hls_pull_url_map") && !rawLiteral.contains("flv_pull_url")) continue
            val decoded = runCatching {
                JSONObject("{\"s\":\"$rawLiteral\"}").getString("s")
            }.getOrNull() ?: continue
            extractFromText(decoded)
        }
        // 2) 兜底：若页面直接内联未转义 JSON
        if (out.isEmpty()) extractFromText(html)
        return out
    }

    private fun findBalancedJsonObjectEnd(text: String, startIndex: Int): Int {
        if (startIndex !in text.indices || text[startIndex] != '{') return -1
        var depth = 0
        var inString = false
        var i = startIndex
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (inString) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    suspend fun fetchFollowedLiveRooms(): List<DouyinLiveRoom> = withContext(Dispatchers.IO) {
        if (!isLoggedIn || userCookie.isEmpty) {
            throw DouyinApiException("查看「关注直播」需要先登录抖音账号", loginRequired = true)
        }
        val raw = signedGet("/webcast/web/feed/follow/", mapOf("scene" to "aweme_pc_follow_top"), userCookie)
        val arr = raw.optJSONObject("data")?.optJSONArray("data") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val entry = arr.optJSONObject(i) ?: return@mapNotNull null
            val room = entry.optJSONObject("room")
                ?: entry.optString("rawdata").takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return@mapNotNull null
            decodeLiveRoom(room, entry.optString("web_rid"))
        }
    }

    suspend fun fetchUserProfile(secUserId: String): DouyinUserProfile = withContext(Dispatchers.IO) {
        val cookie = ensureSession()
        val raw = signedGet(
            "/aweme/v1/web/user/profile/other/",
            linkedMapOf(
                "sec_user_id" to secUserId,
                "source" to "channel_pc_web",
                "publish_video_strategy_type" to "2",
                "personal_center_strategy" to "1",
            ),
            cookie,
        )
        decodeUser(raw.optJSONObject("user") ?: throw DouyinApiException("未获取到作者信息"))
    }

    suspend fun fetchLibraryVideos(
        tab: DouyinLibraryTab,
        user: DouyinUserProfile? = currentUser,
        cursor: Long = 0L,
    ): DouyinPage<DouyinVideo> = withContext(Dispatchers.IO) {
        val cookie = ensureSession()
        val raw = when (tab) {
            DouyinLibraryTab.PUBLISHED -> {
                val sec = user?.secUserId?.takeIf { it.isNotBlank() }
                    ?: throw DouyinApiException("缺少用户标识", loginRequired = true)
                signedGet(
                    "/aweme/v1/web/aweme/post/",
                    linkedMapOf(
                        "sec_user_id" to sec,
                        "count" to "20",
                        "max_cursor" to cursor.toString(),
                        "locate_query" to "false",
                        "show_live_replay_strategy" to "1",
                        "need_time_list" to if (cursor == 0L) "1" else "0",
                        "time_list_query" to "0",
                        "publish_video_strategy_type" to "2",
                    ),
                    cookie,
                )
            }
            DouyinLibraryTab.LIKED -> {
                val sec = user?.secUserId?.takeIf { it.isNotBlank() }
                    ?: throw DouyinApiException("请先登录抖音账号", loginRequired = true)
                signedGet(
                    "/aweme/v1/web/aweme/favorite/",
                    linkedMapOf(
                        "sec_user_id" to sec,
                        "count" to "20",
                        "max_cursor" to cursor.toString(),
                        "min_cursor" to "0",
                        "whale_cut_token" to "",
                        "cut_version" to "1",
                        "publish_video_strategy_type" to "2",
                    ),
                    cookie,
                )
            }
            DouyinLibraryTab.COLLECTED -> {
                val u = user ?: throw DouyinApiException("请先登录抖音账号", loginRequired = true)
                signedPost(
                    "/aweme/v1/web/aweme/listcollection/",
                    linkedMapOf(
                        "cursor" to cursor.toString(),
                        "count" to "20",
                        "offset" to cursor.toString(),
                        "source_type" to "1",
                        "is_top" to "1",
                        "user_id" to u.userId,
                        "sec_user_id" to u.secUserId,
                    ),
                    cookie,
                )
            }
            DouyinLibraryTab.HISTORY -> {
                if (!isLoggedIn) throw DouyinApiException("请先登录抖音查看观看历史", loginRequired = true)
                signedGet(
                    "/aweme/v1/web/history/read/",
                    linkedMapOf(
                        "count" to "20",
                        "max_cursor" to cursor.toString(),
                        "directory" to "0",
                        "category" to "0",
                        "status" to "0",
                    ),
                    cookie,
                )
            }
            DouyinLibraryTab.FOLLOWING -> return@withContext DouyinPage(emptyList())
        }
        decodeVideoPage(raw)
    }

    suspend fun fetchFollowing(offset: Long = 0L): DouyinPage<DouyinUserProfile> = withContext(Dispatchers.IO) {
        val u = currentUser ?: throw DouyinApiException("请先登录抖音账号", loginRequired = true)
        val raw = signedGet(
            "/aweme/v1/web/user/following/list/",
            linkedMapOf(
                "user_id" to u.userId,
                "sec_user_id" to u.secUserId,
                "count" to "20",
                "offset" to offset.toString(),
                "max_time" to "0",
                "min_time" to "0",
                "source_type" to "4",
                "gps_access" to "0",
                "address_book_access" to "0",
                "is_top" to "1",
            ),
            userCookie,
        )
        val arr = raw.optJSONArray("followings") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { runCatching { decodeUser(it) }.getOrNull() }
        }
        DouyinPage(list, raw.optLong("offset", offset + list.size), optFlexibleBool(raw, "has_more"))
    }

    suspend fun setVideoLiked(videoId: String, liked: Boolean) {
        if (!isLoggedIn || userCookie.isEmpty) throw DouyinApiException("请先登录抖音账号", loginRequired = true)
        signedPost(
            "/aweme/v1/web/commit/item/digg/",
            linkedMapOf("aweme_id" to videoId, "item_type" to "0", "type" to if (liked) "1" else "0"),
            userCookie,
        )
    }

    suspend fun setVideoCollected(videoId: String, collected: Boolean) {
        if (!isLoggedIn || userCookie.isEmpty) throw DouyinApiException("请先登录抖音账号", loginRequired = true)
        signedPost(
            "/aweme/v1/web/aweme/collect/",
            linkedMapOf("aweme_id" to videoId, "action" to if (collected) "1" else "0", "aweme_type" to "0"),
            userCookie,
        )
    }

    suspend fun setUserFollowed(userId: String, secUserId: String, followed: Boolean) {
        if (!isLoggedIn || userCookie.isEmpty) throw DouyinApiException("请先登录抖音账号", loginRequired = true)
        signedPost(
            "/aweme/v1/web/commit/follow/user/",
            linkedMapOf(
                "user_id" to userId,
                "sec_user_id" to secUserId,
                "type" to if (followed) "1" else "0",
                "channel_id" to "3",
                "from" to "19",
                "from_pre" to "13",
            ),
            userCookie,
        )
    }

    suspend fun recordWatchHistory(authorId: String, videoId: String) {
        if (!isLoggedIn || userCookie.isEmpty || authorId.isBlank() || videoId.isBlank()) return
        runCatching {
            signedPost(
                "/aweme/v1/web/history/write/",
                linkedMapOf("author_id" to authorId, "aweme_id" to videoId),
                userCookie,
            )
        }
    }

    private suspend fun fetchCurrentUserInternal(cookie: DouyinCookie): DouyinUserProfile {
        val raw = signedGet("/aweme/v1/web/user/profile/self/", emptyMap(), cookie)
        return decodeUser(raw.optJSONObject("user") ?: throw DouyinApiException("登录凭证无效或已过期", loginRequired = true))
    }

    // ───────────────────── Stream Selection (myDV Parity) ─────────────────────

    fun selectVideoUrls(
        video: DouyinVideo,
        quality: DouyinVideoQuality = DouyinSettings.quality,
        strategy: DouyinDecoderStrategy = DouyinSettings.decoderStrategy,
    ): List<String> {
        val h264 = collectBitRateUrls(video.bitRates, quality, isHevc = false) + video.h264Urls
        val hevc = collectBitRateUrls(video.bitRates, quality, isHevc = true) + video.hevcUrls
        val fallback = collectBitRateUrls(video.bitRates, quality, isHevc = null) + video.defaultUrls
        val ordered = when (strategy) {
            DouyinDecoderStrategy.FORCE_H264 -> h264.ifEmpty { fallback }
            DouyinDecoderStrategy.H264_FIRST -> h264 + fallback + hevc
            DouyinDecoderStrategy.SMART -> h264 + hevc + fallback
        }
        val expanded = ArrayList<String>(ordered.size * 2)
        for (raw in ordered) {
            val u = raw.trim()
            if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) continue
            if (isAudioOnlyUrl(u)) continue
            if (u.startsWith("http://", true) && isKnownDouyinTlsHost(u)) {
                expanded += "https://" + u.substring("http://".length)
            }
            expanded += u
        }
        // 完全对齐 yangyu2004/myDV PlaybackUrlSelector：
        // 0 = https://www.douyin.com/aweme/v1/play/ 网关（实时 302 签发当前出口 IP 可播的边缘 CDN），
        // 1 = https:// 其他直链 CDN，2 = http:// 网关，3 = http:// 其他；收敛至前 8 条避免失效链拖死起播。
        return expanded
            .distinct()
            .sortedWith(compareBy<String> { videoCandidatePriority(it) })
            .take(8)
    }

    private fun videoCandidatePriority(url: String): Int {
        val isHttps = url.startsWith("https://", ignoreCase = true)
        val isDouyinGateway = url.contains("douyin.com", ignoreCase = true) &&
            !url.contains("douyinvod", ignoreCase = true)
        return when {
            isHttps && isDouyinGateway -> 0
            isHttps -> 1
            isDouyinGateway -> 2
            else -> 3
        }
    }

    private fun isAudioOnlyUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac") || path.endsWith(".wav")
    }

    private fun collectBitRateUrls(
        rates: List<DouyinBitRate>,
        quality: DouyinVideoQuality,
        isHevc: Boolean?,
    ): List<String> {
        if (rates.isEmpty()) return emptyList()
        val sorted = rates.sortedBy { qualityRank(it.gearName, it.height, quality) }
        val out = ArrayList<String>()
        for (r in sorted) {
            when (isHevc) {
                false -> out.addAll(r.h264Urls.ifEmpty { if (!r.isHevc) r.defaultUrls else emptyList() })
                true -> out.addAll(r.hevcUrls.ifEmpty { if (r.isHevc) r.defaultUrls else emptyList() })
                null -> out.addAll(r.defaultUrls)
            }
        }
        return out
    }

    private fun qualityRank(gearName: String, height: Int, target: DouyinVideoQuality): Int {
        val g = gearName.lowercase(Locale.US)
        val tier = when {
            height >= 1000 || "1080" in g -> 1080
            height >= 700 || "720" in g -> 720
            height in 1..699 || "540" in g || "480" in g -> 480
            else -> 720
        }
        return when (target) {
            DouyinVideoQuality.AUTO, DouyinVideoQuality.P1080 -> when (tier) {
                1080 -> 0; 720 -> 1; else -> 2
            }
            DouyinVideoQuality.P720 -> when (tier) {
                720 -> 0; 1080 -> 1; else -> 2
            }
            DouyinVideoQuality.P480 -> when (tier) {
                480 -> 0; 720 -> 1; else -> 2
            }
        }
    }

    fun selectLiveUrls(room: DouyinLiveRoom, quality: DouyinVideoQuality = DouyinSettings.quality): List<String> {
        fun order(map: Map<String, String>): List<String> {
            return map.entries
                .mapNotNull { (k, raw) ->
                    val u = raw.trim()
                    if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return@mapNotNull null
                    val upgraded = if (u.startsWith("http://", true) && isKnownDouyinTlsHost(u)) {
                        "https://" + u.substring("http://".length)
                    } else u
                    Triple(upgraded, u, liveQualityRank(k, quality))
                }
                .sortedBy { it.third }
                .flatMap { (up, orig, _) -> if (up != orig) listOf(up, orig) else listOf(orig) }
        }
        return (order(room.hlsStreams) + order(room.flvStreams)).distinct()
    }

    private fun liveQualityRank(rawKey: String, target: DouyinVideoQuality): Int {
        val k = rawKey.uppercase(Locale.US)
        val tier = when {
            "ORIGIN" in k || "FULL_HD" in k || "UHD" in k || "1080" in k -> 1080
            "HD" in k || "720" in k -> 720
            else -> 480
        }
        return when (target) {
            DouyinVideoQuality.AUTO, DouyinVideoQuality.P1080 -> if (tier == 1080) 0 else if (tier == 720) 1 else 2
            DouyinVideoQuality.P720 -> if (tier == 720) 0 else if (tier == 1080) 1 else 2
            DouyinVideoQuality.P480 -> if (tier == 480) 0 else if (tier == 720) 1 else 2
        }
    }

    private fun isKnownDouyinTlsHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase(Locale.US) }.getOrNull() ?: return false
        return listOf(
            "douyinvod.com", "douyincdn.com", "douyinliving.com", "bytefcdn.com",
            "huoshanlive.com", "amemv.com", "douyin.com", "zjcdn.com",
        ).any { host == it || host.endsWith(".$it") }
    }

    // ───────────────────── Tolerant JSON Decoders ─────────────────────

    internal fun decodeRecommendations(raw: JSONObject, refreshIndex: Long): DouyinPage<DouyinVideo> {
        val list = ArrayList<DouyinVideo>()
        val direct = raw.optJSONArray("aweme_list")
        if (direct != null && direct.length() > 0) {
            for (i in 0 until direct.length()) {
                direct.optJSONObject(i)?.let(::decodeVideo)?.let(list::add)
            }
        } else {
            val cards = raw.optJSONArray("cards") ?: JSONArray()
            for (i in 0 until cards.length()) {
                val c = cards.optJSONObject(i) ?: continue
                val awemeObj = c.optJSONObject("aweme")
                    ?: c.optJSONObject("aweme_info")
                    ?: c.optString("aweme").takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
                awemeObj?.let(::decodeVideo)?.let(list::add)
            }
        }
        val playable = list.filter { it.contentType !in setOf(68, 150) && selectVideoUrls(it).isNotEmpty() }
        val hasMore = optFlexibleBool(raw, "has_more", default = true) && list.isNotEmpty()
        return DouyinPage(playable, refreshIndex + 1L, hasMore)
    }

    internal fun decodeSearchResults(raw: JSONObject): DouyinPage<DouyinVideo> {
        val items = ArrayList<DouyinVideo>()
        val dataArr = raw.optJSONArray("data")
        if (dataArr != null) {
            for (i in 0 until dataArr.length()) {
                val entry = dataArr.optJSONObject(i) ?: continue
                entry.optJSONObject("aweme_info")?.let(::decodeVideo)?.let(items::add)
            }
        }
        if (items.isEmpty()) {
            val arr = raw.optJSONArray("aweme_list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(::decodeVideo)?.let(items::add)
            }
        }
        val nilInfo = raw.optJSONObject("search_nil_info")
        if (items.isEmpty() && (nilInfo?.optString("search_nil_type") == "verify_check" ||
                nilInfo?.optString("search_nil_item") == "verify_check")) {
            throw DouyinApiException("抖音搜索触发风控验证，请扫码登录后重试", verificationRequired = true)
        }
        val hasMore = optFlexibleBool(raw, "has_more")
        val nextCursor = raw.optLong("cursor", 0L).coerceAtLeast(0L)
        return DouyinPage(items.filter { selectVideoUrls(it).isNotEmpty() }, nextCursor, hasMore)
    }

    internal fun decodeVideoPage(raw: JSONObject): DouyinPage<DouyinVideo> {
        val arr = raw.optJSONArray("aweme_list") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::decodeVideo) }
        val maxCursor = raw.optLong("max_cursor", 0L)
        val cursor = if (maxCursor != 0L) maxCursor else raw.optLong("cursor", 0L)
        return DouyinPage(items, cursor.coerceAtLeast(0L), optFlexibleBool(raw, "has_more"))
    }

    internal fun decodeVideo(o: JSONObject): DouyinVideo? {
        val id = o.optString("aweme_id").trim()
        if (id.isEmpty()) return null
        val v = o.optJSONObject("video")
        val stats = o.optJSONObject("statistics")
        val author = o.optJSONObject("author")?.let { runCatching { decodeUser(it) }.getOrNull() }
        val bitRates = ArrayList<DouyinBitRate>()
        val brArr = v?.optJSONArray("bit_rate")
        if (brArr != null) {
            for (i in 0 until brArr.length()) {
                val b = brArr.optJSONObject(i) ?: continue
                val gear = b.optString("gear_name")
                val isBytevc1 = optFlexibleBool(b, "is_bytevc1") || "bytevc1" in gear.lowercase(Locale.US)
                val playDef = extractUrlList(b.optJSONObject("play_addr"))
                val playH264 = extractUrlList(b.optJSONObject("play_addr_h264"))
                val bw = b.optJSONObject("play_addr")?.optInt("width", 0) ?: 0
                val bh = b.optJSONObject("play_addr")?.optInt("height", 0) ?: 0
                bitRates += DouyinBitRate(
                    gearName = gear,
                    width = bw,
                    height = bh,
                    h264Urls = playH264,
                    hevcUrls = if (isBytevc1) playDef else emptyList(),
                    defaultUrls = playDef,
                    isHevc = isBytevc1,
                )
            }
        }
        val cover = extractUrlList(v?.optJSONObject("cover")).firstOrNull()
            ?: extractUrlList(v?.optJSONObject("origin_cover")).firstOrNull()
            ?: ""
        val token = o.optString("authentication_token").ifBlank { v?.optString("authentication_token").orEmpty() }
        return DouyinVideo(
            videoId = id,
            description = o.optString("desc").trim().ifEmpty { "抖音视频 #$id" },
            coverUrl = cover,
            durationMs = v?.optLong("duration", 0L) ?: 0L,
            width = v?.optInt("width", 0) ?: 0,
            height = v?.optInt("height", 0) ?: 0,
            author = author,
            likeCount = stats?.optLong("digg_count", 0L) ?: 0L,
            commentCount = stats?.optLong("comment_count", 0L) ?: 0L,
            collectCount = stats?.optLong("collect_count", 0L) ?: 0L,
            shareCount = stats?.optLong("share_count", 0L) ?: 0L,
            createdAtSec = o.optLong("create_time", 0L),
            contentType = o.optInt("aweme_type", 0),
            isLiked = o.optInt("user_digged", 0) > 0,
            isCollected = o.optInt("collect_stat", 0) > 0,
            danmakuToken = token,
            bitRates = bitRates,
            h264Urls = extractUrlList(v?.optJSONObject("play_addr_h264")),
            hevcUrls = emptyList(),
            defaultUrls = extractUrlList(v?.optJSONObject("play_addr")),
        )
    }

    internal fun decodeUser(o: JSONObject): DouyinUserProfile {
        val uid = o.optString("uid").ifBlank { o.optString("id_str") }.ifBlank { o.optString("id") }
        val sec = o.optString("sec_uid")
        val avatar = extractUrlList(o.optJSONObject("avatar_larger")).firstOrNull()
            ?: extractUrlList(o.optJSONObject("avatar_medium")).firstOrNull()
            ?: extractUrlList(o.optJSONObject("avatar_thumb")).firstOrNull()
            ?: ""
        return DouyinUserProfile(
            userId = uid,
            secUserId = sec,
            nickname = o.optString("nickname").ifBlank { "抖音用户" },
            avatarUrl = avatar,
            biography = o.optString("signature"),
            followerCount = o.optLong("follower_count", 0L),
            followingCount = o.optLong("following_count", 0L),
            receivedLikeCount = o.optLong("total_favorited", 0L),
            publishedCount = o.optLong("aweme_count", 0L),
            likedCount = o.optLong("favoriting_count", 0L),
            isFollowed = o.optInt("follow_status", 0) > 0,
        )
    }

    private fun decodeLiveRoom(room: JSONObject, fallbackWebRid: String): DouyinLiveRoom? {
        val rid = room.optString("id_str").ifBlank { room.optString("room_id_str") }
            .ifBlank { room.optString("id") }.ifBlank { fallbackWebRid }.trim()
        if (rid.isEmpty() || rid == "0") return null
        val stream = room.optJSONObject("stream_url")
        val hls = jsonObjectToMap(stream?.optJSONObject("hls_pull_url_map"))
        val flv = jsonObjectToMap(stream?.optJSONObject("flv_pull_url"))
        if (hls.isEmpty() && flv.isEmpty()) return null
        return DouyinLiveRoom(
            roomId = rid,
            title = room.optString("title").ifBlank { "抖音直播间" },
            coverUrl = extractUrlList(room.optJSONObject("cover")).firstOrNull().orEmpty(),
            viewerCountText = room.optString("user_count_str"),
            owner = room.optJSONObject("owner")?.let { runCatching { decodeUser(it) }.getOrNull() },
            hlsStreams = hls,
            flvStreams = flv,
            status = room.optInt("status", 0),
        )
    }

    private fun extractUrlList(obj: JSONObject?): List<String> {
        val arr = obj?.optJSONArray("url_list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        }
    }

    private fun jsonObjectToMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.keys().forEach { k ->
            obj.optString(k).trim().takeIf { it.isNotEmpty() }?.let { out[k] = it }
        }
        return out
    }

    private fun optFlexibleBool(obj: JSONObject, key: String, default: Boolean = false): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return default
        return when (val v = obj.opt(key)) {
            is Boolean -> v
            is Number -> v.toLong() != 0L
            is String -> v.equals("true", true) || (v.toLongOrNull() ?: 0L) != 0L
            else -> default
        }
    }
}
