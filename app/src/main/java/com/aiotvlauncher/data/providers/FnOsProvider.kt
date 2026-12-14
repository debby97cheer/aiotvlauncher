package com.aiotvlauncher.data.providers

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.random.Random

/** org.json 对 JSON null 会返回 "null"，统一挡掉。 */
private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

private fun JSONObject.arrayAny(): JSONArray? {
    val data = optJSONObject("data")
    val candidates = listOf(
        data?.optJSONArray("list"),
        data?.optJSONArray("items"),
        data?.optJSONArray("records"),
        data?.optJSONArray("data"),
        optJSONArray("list"),
        optJSONArray("items"),
        optJSONArray("data"),
    )
    return candidates.firstOrNull { it != null && it.length() > 0 }
        ?: candidates.firstOrNull { it != null }
}

/** token 失效：飞牛用「HTTP 200 + code=-2」表达，和 5xx 完全不是一回事。 */
private class TokenExpired(message: String) : RuntimeException(message)

/**
 * 飞牛 NAS 影视服务端（fnOS）原生接口。
 *
 * ## 接口事实（来自飞牛 Web 前端 bundle，多个开源实现一致，不要再猜）
 * - 前缀 `/v` 必经：所有接口是 `/v/api/v1/...`（根上的 `/api/v1/...` 只可能是很老的固件）。
 * - **每个请求都要有 `authx` 签名头**，登录也不例外；少了就是 `{"code":5000,"msg":"invalid sign"}`。
 * - 列表是 `POST /v/api/v1/item/list`（不是 GET，也没有 `/all` 后缀）。
 *   旧实现 GET `/api/v1/item/list/all`，网关直接 501——就是日志里那条报错。
 * - 鉴权失败不是 5xx，而是 **HTTP 200 + code=-2**（token 失效）或 code=5000（签名不合法）。
 *   所以「设置页显示已登录」完全可能是假阳性：登录本身没带 authx，被当成 200 成功。
 *
 * ## 签名
 * ```
 * bodyHash = md5(实际发出的 body 字节)；无 body 时 md5("")
 * sign     = md5("$A_" + path + "_" + nonce + "_" + timestamp + "_" + bodyHash + "_$B")
 * authx    = "nonce=$nonce&timestamp=$timestamp&sign=$sign"
 * ```
 * `path` 是**不含 query** 的请求路径，且必须含 `/v`（例 `/v/api/v1/item/list`）。
 *
 * 关键约束：bodyHash 必须对应真正写进请求体的字节，所以这里一律「先 toString()
 * 拿字符串 → 对它的 UTF-8 字节求 md5 → 把同一个字符串当 body 发出去」，不做二次序列化。
 *
 * GET 带 query 时各实现的签名规则并不一致（有的把 query 也算进 path）；这里按多数实现
 * 的「bodyHash = md5("")、path 不含 query」处理。线上若返回 code=5000 invalid sign，
 * 先看日志里打印的 path，再考虑把 query 拼回签名。
 *
 * ## 「设置页能登录 / 影视页切飞牛报 <!doctype」的根因（2026-11-14 定位）
 * 1. 全局 `Http.baseClient` 默认**跟随重定向**。飞牛在登录态失效、路径不被接受或地址
 *    填成 NAS 系统页时会 302 到 `/v/login`，OkHttp 跟随后拿到 HTTP 200 + `<!doctype html>`，
 *    调用方按 JSON 解析就抛 `Value <!doctype ... cannot be converted to JSONObject`。
 *    本类所有请求已改为 `followRedirects=false`，3xx 由 [reason] 翻译成可操作提示。
 * 2. [test] 以前用 `runCatching{}.getOrNull()` 把媒体库与内容列表的异常全吞掉，
 *    只凭登录成功就返回「已连接 · 0 个条目可读」，于是设置页假阳性、影视页必失败。
 *    现在 test() 会真的读一次列表，失败如实报错。
 *
 * 端点核对来源：`thshu/fnos-tv`（官方接口清单）、`Cp0204/quark-auto-save` PR#106
 * （`/v/api/v1/login` + `/v/api/v1/mdb/list` + authx）、`puermilk/aimimang` 的 mitm.py
 * （`/v/api/v1/mediadb/list`、`/v/api/v1/item/list`、`Trim-MC-token` Cookie）。
 * 两处媒体库路径都保留为候选，因为不同固件/插件版本只认其中一个。
 */
class FnOsProvider(private val context: Context) : SourceProvider {

    override val key: String get() = "fnos"
    override val label: String get() = "飞牛影视"

    companion object {
        const val TAG = "FnOs"

        /**
         * 飞牛 Web 前端签名用的两个固定常量。
         *
         * **固件升级后可能变化**：变了会表现为登录/列表统一 code=5000 invalid sign。
         * 届时需要重新从 NAS 上前端 bundle（`/v` 下的 js）里提取，不要在本文件里瞎调。
         */
        private const val SIGN_A = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
        private const val SIGN_B = "16CCEB3D-AB42-077D-36A1-F355324E4237"

        /** `/v` 为主；空串只在「固件很老」时作为最后一次尝试。 */
        private val API_PREFIXES = listOf("/v", "")

        private const val LOGIN_PATH = "/api/v1/login"
        private const val MEDIADB_PATH = "/api/v1/mediadb/list"
        /** GitHub 开源实现（quark-auto-save 的 Fnv 插件）用的是 /mdb/list，部分固件只认这一条。 */
        private const val MEDIADB_ALT_PATH = "/api/v1/mdb/list"
        private const val ITEM_LIST_PATH = "/api/v1/item/list"
        private const val PLAY_INFO_PATH = "/api/v1/play/info"
        private const val PLAY_RECORD_PATH = "/api/v1/play/record"

        private const val PAGE_SIZE = 30
        private val EMPTY_BODY = ByteArray(0)
        private const val UA = Http.UA
        private val tokenRefreshLock = Any()
        @Volatile private var lastAutoLoginFailAt = 0L

        /** 规整后的飞牛服务根地址（`http://host:port`），未配置返回空串。 */
        fun resolvedBaseUrl(): String {
            var b = ProviderHub.fnosBase().ifBlank { ProviderHub.fnosHost.trim() }
            if (b.isBlank()) return ""
            if (!b.startsWith("http://", true) && !b.startsWith("https://", true)) b = "http://$b"
            b = b.trimEnd('/')
            val tails = listOf("/v/api/v1", "/api/v1", "/v/api", "/api", "/v")
            var changed = true
            while (changed) {
                changed = false
                for (t in tails) {
                    if (!b.endsWith(t, true)) continue
                    val rest = b.dropLast(t.length).trimEnd('/')
                    if (rest.substringAfter("://").isBlank()) continue
                    b = rest
                    changed = true
                }
            }
            return if (b.substringAfter("://").isBlank()) "" else b
        }

        private fun md5HexStatic(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("MD5").digest(bytes)
            val chars = "0123456789abcdef"
            val out = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = chars[v ushr 4]
                out[i * 2 + 1] = chars[v and 0x0F]
            }
            return String(out)
        }

        fun computeAuthx(path: String, body: ByteArray = EMPTY_BODY): String {
            val nonce = Random.nextInt(0, 1_000_000).toString().padStart(6, '0')
            val timestamp = System.currentTimeMillis().toString()
            val bodyHash = md5HexStatic(body)
            val raw = "${SIGN_A}_${path}_${nonce}_${timestamp}_${bodyHash}_$SIGN_B"
            val sign = md5HexStatic(raw.toByteArray(Charsets.UTF_8))
            return "nonce=$nonce&timestamp=$timestamp&sign=$sign"
        }

        fun buildCookieHeader(token: String): String {
            val parts = LinkedHashMap<String, String>()
            parts["mode"] = "relay"
            if (token.isNotBlank()) parts["Trim-MC-token"] = token
            for (seg in ProviderHub.fnosCookie.split(';')) {
                val s = seg.trim()
                if (!s.contains('=')) continue
                val k = s.substringBefore('=').trim()
                val v = s.substringAfter('=').trim()
                if (k.isBlank() || v.isBlank()) continue
                if (k.equals("mode", true) || k.equals("Trim-MC-token", true)) continue
                parts[k] = v
            }
            return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        /** 判断一个 URL / URI 是否指向当前配置的飞牛 NAS 服务（供图片加载器与代理选择器直连放行）。 */
        fun isFnosUri(uri: java.net.URI): Boolean {
            val root = resolvedBaseUrl()
            if (root.isBlank()) return false
            val base = runCatching { java.net.URI(root) }.getOrNull() ?: return false
            val bPort = if (base.port > 0) base.port else if (base.scheme.equals("https", true)) 443 else 80
            val uPort = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
            return base.host != null && base.host.equals(uri.host, ignoreCase = true) && bPort == uPort
        }

        fun isFnosUrl(url: okhttp3.HttpUrl): Boolean {
            val root = resolvedBaseUrl()
            if (root.isBlank()) return false
            val base = runCatching { java.net.URI(root) }.getOrNull() ?: return false
            val bPort = if (base.port > 0) base.port else if (base.scheme.equals("https", true)) 443 else 80
            return base.host != null && base.host.equals(url.host, ignoreCase = true) && bPort == url.port
        }

        /**
         * 为 Coil 图片请求补齐飞牛鉴权头（Authorization + Trim-MC-token Cookie + authx）。
         *
         * 飞牛的 `/v/api/v1/sys/img/...` 同样强校验登录态：裸请求会被 302 到 `/v/login`（返回 HTML）
         * 或直接 501/401，导致海报墙全部变成空白灰块。
         */
        fun decorateImageRequest(context: Context, req: okhttp3.Request): okhttp3.Request {
            if (!isFnosUrl(req.url)) return req
            val root = resolvedBaseUrl()
            var token = ProviderHub.fnosToken
            if (token.isBlank()) {
                token = ensureTokenBlocking(context, forceRefresh = false)
            }
            val path = req.url.encodedPath
            return req.newBuilder().apply {
                if (token.isNotBlank()) {
                    header("Authorization", token)
                    header("Cookie", buildCookieHeader(token))
                }
                header("authx", computeAuthx(path, EMPTY_BODY))
                header("Referer", "$root/v")
                header("Origin", root)
                header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                header("User-Agent", UA)
            }.build()
        }

        /**
         * 图片请求只在 token 缺失或被服务端判失效（302 登录页 / HTML / JSON code=-2）时同步刷新一次。
         * 加锁合并并发：一屏 14 张海报同时触发失效时只登录一次，不打爆飞牛登录接口。
         */
        fun ensureTokenBlocking(context: Context, forceRefresh: Boolean): String {
            if (!ProviderHub.hasFnos) return ""
            val before = ProviderHub.fnosToken
            if (!forceRefresh && before.isNotBlank()) return before
            synchronized(tokenRefreshLock) {
                val cur = ProviderHub.fnosToken
                if (!forceRefresh && cur.isNotBlank()) return cur
                if (forceRefresh && cur.isNotBlank() && cur != before) return cur
                val now = System.currentTimeMillis()
                if (now - lastAutoLoginFailAt < 15_000L) return ""
                if (forceRefresh) ProviderHub.setFnosToken(context, "")
                val fresh = runCatching {
                    kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                        FnOsProvider(context.applicationContext).login().getOrNull().orEmpty()
                    }
                }.getOrDefault("")
                if (fresh.isBlank()) lastAutoLoginFailAt = now
                return fresh
            }
        }

        /**
         * 带实时 `authx` 签名的播放进度上报（`POST /v/api/v1/play/record`）。
         *
         * 以前 PlayerScreen 只发 `{"item_id","position","duration"}` 且不带 `authx`，
         * 服务端每条都回 `{"code":5000,"msg":"invalid sign"}`。这里按飞牛原生字段签名发送。
         */
        suspend fun reportPlayback(report: PlaybackReport, posSec: Long, durSec: Long) {
            val signPath = report.fnosSignPath ?: return
            val token = ProviderHub.fnosToken
            if (token.isBlank()) return
            val root = resolvedBaseUrl()
            val bodyObj = JSONObject().apply {
                put("item_guid", report.episodeId?.takeIf { it.isNotBlank() } ?: report.itemId)
                report.mediaGuid?.takeIf { it.isNotBlank() }?.let { put("media_guid", it) }
                report.videoGuid?.takeIf { it.isNotBlank() }?.let { put("video_guid", it) }
                report.audioGuid?.takeIf { it.isNotBlank() }?.let { put("audio_guid", it) }
                report.subtitleGuid?.takeIf { it.isNotBlank() }?.let { put("subtitle_guid", it) }
                put("ts", posSec.coerceAtLeast(0L))
                put("duration", durSec.coerceAtLeast(0L))
            }
            val text = bodyObj.toString()
            val bytes = text.toByteArray(Charsets.UTF_8)
            val headers = LinkedHashMap<String, String>().apply {
                put("Authorization", token)
                put("Cookie", buildCookieHeader(token))
                put("authx", computeAuthx(signPath, bytes))
                put("Content-Type", "application/json")
                put("Accept", "application/json, text/plain, */*")
                if (root.isNotBlank()) {
                    put("Referer", "$root/v")
                    put("Origin", root)
                }
                put("User-Agent", UA)
            }
            Http.postRaw(
                url = report.url,
                body = text,
                contentType = "application/json; charset=utf-8",
                headers = headers,
                timeoutMs = 10_000,
                followRedirects = false,
            )
        }
    }

    // ───────────────────────────── 基础工具 ─────────────────────────────

    private fun baseUrl(): String = resolvedBaseUrl()

    private fun authx(path: String, body: ByteArray = EMPTY_BODY): String = computeAuthx(path, body)

    /**
     * 统一请求头。
     *
     * - `Authorization` 是 token **原文**（不加 `Bearer`，加了就被判未登录）。
     * - `Cookie` 必须同时带 `mode=relay` 与 `Trim-MC-token=<token>`，浏览器版就是靠它。
     * - `authx` 每次请求现算，不能缓存。
     */
    private fun signedHeaders(
        path: String,
        body: ByteArray,
        token: String,
        includeJsonContentType: Boolean = true,
    ): Map<String, String> {
        val root = baseUrl()
        val headers = LinkedHashMap<String, String>()
        if (token.isNotBlank()) {
            headers["Authorization"] = token
            headers["Cookie"] = cookieHeader(token)
        }
        headers["authx"] = authx(path, body)
        if (includeJsonContentType) headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json, text/plain, */*"
        headers["Referer"] = "$root/v"
        headers["Origin"] = root
        headers["User-Agent"] = UA
        return headers
    }

    /** `mode=relay; Trim-MC-token=<token>[; 其它保存下来的 Cookie]`。 */
    private fun cookieHeader(token: String): String = buildCookieHeader(token)

    private fun candidates(path: String): List<String> = API_PREFIXES.map { it + path }

    /** 相对地址补全成绝对地址（Location 重定向、直链路径等）。 */
    private fun abs(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) return raw
        val root = baseUrl()
        if (root.isBlank()) return null
        return root + "/" + raw.trimStart('/')
    }

    /**
     * 飞牛海报 / 剧照 / 背景图的真实图片地址构造。
     *
     * **之前不显示海报的核心根因**：
     * 飞牛 `/v/api/v1/item/list` 返回的 `poster` / `posters` / `still_path` 是相对资源标识
     * （如 `/abcd1234.jpg` 或 `abcd1234.jpg`），Web 前端实际请求的是系统图片代理端点：
     *   `{root}/v/api/v1/sys/img/{path}`
     * 旧实现直接调 `abs(poster)` 拼成了 `{root}/abcd1234.jpg`，命中前端 SPA 路由返回
     * `200 text/html (<!doctype html>)`，再叠加上 Coil 请求未带 `Trim-MC-token` 与 `authx`，
     * 导致飞牛所有影视海报一律空白。
     */
    private fun imgUrl(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        val root = baseUrl()
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            return s
        }
        if (root.isBlank()) return null
        val pathOnly = s.substringBefore('?')
        val query = s.substringAfter('?', "").let { if (it.isBlank()) "" else "?$it" }
        val encodedPath = pathOnly.split('/').joinToString("/") { seg ->
            if (seg.isEmpty() || seg.contains('%')) seg
            else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return when {
            encodedPath.startsWith("/v/api/", ignoreCase = true) -> "$root$encodedPath$query"
            encodedPath.startsWith("/api/", ignoreCase = true) -> "$root/v$encodedPath$query"
            encodedPath.startsWith("/sys/img/", ignoreCase = true) -> "$root/v/api/v1$encodedPath$query"
            encodedPath.startsWith("sys/img/", ignoreCase = true) -> "$root/v/api/v1/$encodedPath$query"
            else -> "$root/v/api/v1/sys/img/" + encodedPath.trimStart('/') + query
        }
    }

    /**
     * 从条目 JSON 中提取首张可用图片路径：兼容单值字段与 `posters` / `poster_list` / `backdrops` 数组
     * （合集/文件夹条目常把封面放在 `posters` 或 `poster_list` 数组里，单读 `poster` 为空）。
     */
    private fun extractImage(o: JSONObject, keys: List<String>, arrayKeys: List<String> = emptyList()): String? {
        for (k in keys) {
            o.text(k)?.let { return imgUrl(it) }
        }
        for (ak in arrayKeys) {
            val arr = o.optJSONArray(ak) ?: continue
            for (i in 0 until arr.length()) {
                val str = arr.optJSONObject(i)?.let { sub ->
                    sub.text("poster") ?: sub.text("url") ?: sub.text("path") ?: sub.text("src")
                } ?: if (!arr.isNull(i)) arr.optString(i).takeIf { it.isNotBlank() && it != "null" } else null
                imgUrl(str)?.let { return it }
            }
        }
        return null
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** token 只打长度与首尾 4 位，绝不整串进日志。 */
    private fun mask(token: String): String =
        if (token.length <= 8) "长度 ${token.length}"
        else "长度 ${token.length}（${token.take(4)}…${token.takeLast(4)}）"

    // ───────────────────────────── 请求层 ─────────────────────────────

    private data class Api(
        val code: Int,
        val json: JSONObject?,
        val headers: Map<String, List<String>>,
    )

    private suspend fun apiGet(path: String, query: Map<String, String> = emptyMap(), token: String): Api {
        val url = baseUrl() + path + queryString(query)
        val res = Http.getWithHeaders(
            url,
            headers = signedHeaders(path, EMPTY_BODY, token),
            timeoutMs = 15000,
            followRedirects = false,
        )
        logResponse("GET", path, res)
        return Api(res.code, parseOrNull(res.body), res.headers)
    }

    private suspend fun apiPost(path: String, body: JSONObject, token: String): Api {
        // 序列化一次、发同一份字符串：bodyHash 才能对上真正发出的字节
        val text = body.toString()
        val bytes = text.toByteArray(Charsets.UTF_8)
        val res = Http.postRaw(
            url = baseUrl() + path,
            body = text,
            contentType = "application/json; charset=utf-8",
            headers = signedHeaders(path, bytes, token),
            timeoutMs = 15000,
            followRedirects = false,
        )
        logResponse("POST", path, res)
        return Api(res.code, parseOrNull(res.body), res.headers)
    }

    /**
     * 现场复测用的诊断日志：只记路径、状态码、Content-Type、正文形状和 Location，
     * **不记 token / Cookie / 正文内容**，回家看 logcat 就能区分「302 到登录页」
     * 与「接口不存在返回前端 HTML」这两种都表现为 <!doctype 的故障。
     */
    private fun logResponse(method: String, path: String, res: Http.TextResponse) {
        val contentType = res.headers.entries
            .firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull().orEmpty()
        val location = res.headers.entries
            .firstOrNull { it.key.equals("Location", true) }?.value?.firstOrNull().orEmpty()
        val shape = res.body.trimStart().firstOrNull()?.let {
            if (it == '{' || it == '[') "JSON" else "非JSON(首字符 $it)"
        } ?: "空正文"
        Log.i(
            TAG,
            "$method $path → HTTP ${res.code} / ${contentType.ifBlank { "无Content-Type" }} / $shape" +
                if (location.isNotBlank()) " / Location=$location" else "",
        )
    }

    private fun parseOrNull(text: String): JSONObject? = runCatching { Http.parseJson(text) }.getOrNull()

    private fun queryString(params: Map<String, String>): String {
        if (params.isEmpty()) return ""
        return "?" + params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
    }

    /**
     * 把飞牛的响应翻译成能指导下一步操作的中文。
     *
     * 状态码语义（和普通 REST 不一样，别按 5xx 猜）：
     * - 501 → 路径/方法不对（旧实现 GET `/item/list/all` 就死在这）
     * - 200 + code=-2 → token 失效
     * - 200 + code=5000 → authx 签名不被接受（常量或签名串与固件不匹配）
     * - 401/403 → 网关层拒绝（访问码、反代鉴权）
     */
    private fun reason(res: Api): String {
        val code = res.json?.optInt("code", Int.MIN_VALUE) ?: Int.MIN_VALUE
        val msg = res.json?.let { it.text("msg") ?: it.text("message") }
        val tail = msg?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        return when {
            res.code in 300..399 -> {
                val loc = res.headers.entries
                    .firstOrNull { it.key.equals("Location", true) }?.value?.firstOrNull().orEmpty()
                "被重定向到网页/登录页（HTTP ${res.code}${if (loc.isNotBlank()) " → $loc" else ""}）。" +
                    "通常是登录态失效，或地址填成了 NAS 系统页而不是飞牛影视端口（默认 5666）"
            }
            res.code == 501 -> "接口路径或方法不被飞牛接受（501），可能固件版本不同"
            res.code == 404 -> "接口不存在（404），飞牛固件的接口版本可能不同"
            res.code == 401 || res.code == 403 -> "被网关拒绝（HTTP ${res.code}），检查访问码/反向代理"
            res.json == null && res.code in 200..299 ->
                "接口返回 200 但不是 JSON（通常是飞牛 Web 前端页）。检查地址是否为飞牛影视端口 5666、" +
                    "是否误填了 NAS 系统地址/FN Connect 域名，以及是否被反向代理或 NAS 插件接管"
            res.code !in 200..299 -> "HTTP ${res.code}$tail"
            code == -2 -> "登录已失效，请重新登录"
            // msg 本身就是 "invalid sign"，不必再拼一遍
            code == 5000 -> "请求签名不被接受（invalid sign），可能是固件版本差异"
            code == Int.MIN_VALUE -> "响应里没有 code 字段"
            else -> "code=$code$tail"
        }
    }

    private fun failure(action: String, res: Api): RuntimeException {
        val detail = reason(res)
        Log.w(TAG, "飞牛${action}失败：$detail（HTTP ${res.code}）")
        return RuntimeException("飞牛影视${action}失败：$detail")
    }

    /** 成功返回 data 对象；code=-2 抛 [TokenExpired] 交给上层重登。 */
    private fun requireOk(action: String, res: Api): JSONObject {
        val json = res.json
        if (res.code in 200..299) {
            if (json == null) throw failure(action, res)
            val code = json.optInt("code", 0)
            if (code == -2) throw TokenExpired("飞牛影视${action}失败：登录已失效，请重新登录")
            if (code == 0 || code == 200) return json
        }
        throw failure(action, res)
    }

    /**
     * 按前缀候选发一次「必须是 JSON」的请求。
     *
     * 收敛后的兜底：`/v` 打不通且是 501/404 时，才把根前缀（老固件）再试一次；
     * 签名/鉴权类错误说明路径是对的，直接返回，不再用错误前缀制造干扰信息。
     */
    private suspend fun jsonRequest(
        action: String,
        path: String,
        token: String,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject {
        val tried = ArrayList<String>(2)
        var best: RuntimeException? = null
        for (p in candidates(path)) {
            val res = try {
                if (body == null) apiGet(p, query, token) else apiPost(p, body, token)
            } catch (e: Exception) {
                best = RuntimeException("飞牛影视${action}失败：连不上飞牛服务（${e.message}）")
                tried += "$p → ${e.message}"
                continue
            }
            try {
                return requireOk(action, res)
            } catch (e: TokenExpired) {
                throw e
            } catch (e: RuntimeException) {
                best = e
                tried += "$p → ${reason(res)}"
                // 3xx 已被禁重定向拦住，换前缀也只会再吃一次同样的跳转
                if (res.code in 300..399) break
                if (res.code == 501 || res.code == 404 || res.json == null) continue
                break
            }
        }
        Log.w(TAG, "飞牛${action}候选全部失败：${tried.joinToString("；")}")
        throw best ?: RuntimeException("飞牛影视${action}失败：接口不可用")
    }

    /** token 过期（code=-2）自动重登一次；其它异常原样抛。 */
    private suspend fun <T> signed(block: suspend (String) -> T): T {
        val token = token()
        return try {
            block(token)
        } catch (e: TokenExpired) {
            Log.w(TAG, "token 失效，清掉后重新登录再试一次")
            ProviderHub.setFnosToken(context, "")
            block(login().getOrThrow())
        }
    }

    private suspend fun token(): String = ProviderHub.fnosToken.ifBlank { login().getOrThrow() }

    // ───────────────────────────── 登录 ─────────────────────────────

    /**
     * `POST /v/api/v1/login`，body `{"username","password","app_name":"trimemedia-web"}`。
     *
     * 判定成功必须是 **code == 0 且 data.token 非空**，不能只看 HTTP 200：
     * 以前只看 200，于是「invalid sign」被当成登录成功，设置页一直显示「已登录」。
     */
    suspend fun login(): Result<String> = runCatching {
        val root = baseUrl()
        if (root.isBlank()) error("登录失败：还没填飞牛地址")
        val user = ProviderHub.fnosUser.trim()
        val pass = ProviderHub.fnosPass(context)
        if (user.isBlank() || pass.isBlank()) error("登录失败：还没填飞牛账号或密码")

        val body = JSONObject()
            .put("username", user)
            .put("password", pass)
            .put("app_name", "trimemedia-web")
            .toString()
        val bytes = body.toByteArray(Charsets.UTF_8)

        var best: RuntimeException? = null
        for (path in candidates(LOGIN_PATH)) {
            val res = try {
                Http.postRaw(
                    url = root + path,
                    body = body,
                    contentType = "application/json; charset=utf-8",
                    // 登录也要 authx；此时没有 token，Authorization/Cookie 不带 token 部分
                    headers = signedHeaders(path, bytes, ""),
                    timeoutMs = 15000,
                    followRedirects = false,
                )
            } catch (e: Exception) {
                best = RuntimeException("登录失败：连不上飞牛服务（${e.message}）")
                Log.w(TAG, "登录候选连接失败：$path → ${e.message}")
                continue
            }
            val json = parseOrNull(res.body)
            val api = Api(res.code, json, res.headers)
            val code = json?.optInt("code", Int.MIN_VALUE) ?: Int.MIN_VALUE
            val token = json?.optJSONObject("data")?.text("token")
            if (res.code in 200..299 && code == 0 && !token.isNullOrBlank()) {
                ProviderHub.setFnosToken(context, token)
                ProviderHub.setFnosCookie(context, cookieFromLogin(res.headers, token))
                Log.i(TAG, "登录成功：$path（token ${mask(token)}）")
                return@runCatching token
            }
            best = RuntimeException("飞牛影视登录失败：${reason(api)}")
            Log.w(TAG, "登录候选失败：$path → ${reason(api)}（HTTP ${res.code}）")
            // code 里已经有明确答案（签名/账号问题）时，换前缀没有意义
            if (json != null && code != Int.MIN_VALUE && code != -2) break
        }
        throw best ?: RuntimeException("飞牛影视登录失败：接口没有返回 token")
    }

    /**
     * 把登录响应的 Set-Cookie 与 token 合成一串可回传的 Cookie。
     *
     * 飞牛的浏览器前端登录态在 `Trim-MC-token` 里，另外要求 `mode=relay`；
     * Set-Cookie 里若还有别的会话项，一并保留。
     */
    private fun cookieFromLogin(headers: Map<String, List<String>>, token: String): String {
        val parts = LinkedHashMap<String, String>()
        parts["mode"] = "relay"
        parts["Trim-MC-token"] = token
        for (raw in headers.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }) {
            val pair = raw.substringBefore(';').trim()
            if (!pair.contains('=')) continue
            val k = pair.substringBefore('=').trim()
            val v = pair.substringAfter('=').trim()
            if (k.isBlank() || v.isBlank()) continue
            if (k.equals("mode", true) || k.equals("Trim-MC-token", true)) continue
            parts[k] = v
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    // ───────────────────────────── 媒体库 / 列表 ─────────────────────────────

    private data class MediaLib(val guid: String, val name: String)

    @Volatile private var cachedLibs: List<MediaLib> = emptyList()
    @Volatile private var cachedLibsScope: String = ""

    /**
     * 媒体库列表在固件间有两个路径：aimimang 逆向的是 `/mediadb/list`，
     * GitHub 上 quark-auto-save 的 Fnv 插件用 `/mdb/list`。逐个试，都不通才抛错。
     */
    private suspend fun libraryRoot(token: String): JSONObject {
        var best: RuntimeException? = null
        for (path in listOf(MEDIADB_PATH, MEDIADB_ALT_PATH)) {
            try {
                return jsonRequest("读取媒体库", path, token)
            } catch (e: TokenExpired) {
                throw e
            } catch (e: RuntimeException) {
                best = e
                Log.w(TAG, "媒体库候选 $path 失败：${e.message}")
            }
        }
        throw best ?: RuntimeException("飞牛影视读取媒体库失败：接口不可用")
    }

    private fun parseLibs(root: JSONObject): List<MediaLib> {
        val arr = root.arrayAny()
        return buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val g = o.text("guid") ?: o.text("ancestor_guid") ?: o.text("lib_guid")
                        ?: o.text("id") ?: continue
                    if (g.isBlank()) continue
                    val n = o.text("name") ?: o.text("title") ?: o.text("mediadb_name") ?: "媒体库 ${size + 1}"
                    add(MediaLib(g, n))
                }
            }
        }.distinctBy { it.guid }
    }

    private suspend fun libraries(token: String): List<MediaLib> {
        val scopeKey = "${baseUrl()}|${ProviderHub.fnosUser}"
        if (cachedLibsScope == scopeKey && cachedLibs.isNotEmpty()) return cachedLibs
        val root = runCatching { libraryRoot(token) }.getOrNull() ?: return emptyList()
        val libs = parseLibs(root)
        cachedLibs = libs
        cachedLibsScope = scopeKey
        Log.d(TAG, "媒体库 ${libs.size} 个：${libs.joinToString { it.name }}")
        return libs
    }

    private fun listBody(
        page: Int,
        ancestor: String?,
        catalogId: String,
        keyword: String?,
    ): JSONObject {
        val types = when (catalogId) {
            "movie" -> JSONArray().put("Movie").put("Video")
            "show" -> JSONArray().put("TV").put("Directory")
            else -> JSONArray().put("Movie").put("TV").put("Directory").put("Video")
        }
        val body = JSONObject()
        if (!ancestor.isNullOrBlank()) body.put("ancestor_guid", ancestor)
        body.put("tags", JSONObject().put("type", types))
        body.put("exclude_grouped_video", 1)
        body.put("sort_type", "DESC")
        body.put("sort_column", "create_time")
        body.put("page", page.coerceAtLeast(1))
        body.put("page_size", PAGE_SIZE)
        // 老固件/部分版本支持 keyword；不支持时由调用方本地过滤兜底
        if (!keyword.isNullOrBlank()) body.put("keyword", keyword)
        return body
    }

    private suspend fun fetchList(
        token: String,
        page: Int,
        ancestor: String?,
        catalogId: String,
        keyword: String?,
    ): JSONArray? = jsonRequest(
        action = "读取内容",
        path = ITEM_LIST_PATH,
        token = token,
        body = listBody(page, ancestor, catalogId, keyword),
    ).arrayAny()

    /** 测试页顺带探一张真实海报，直接把「海报是否能正常加载」告诉用户。 */
    private suspend fun probePoster(posterUrl: String): String {
        val httpReq = okhttp3.Request.Builder().url(posterUrl).build()
        val authed = decorateImageRequest(context, httpReq)
        return runCatching {
            val headers = buildMap {
                for (i in 0 until authed.headers.size) {
                    put(authed.headers.name(i), authed.headers.value(i))
                }
            }
            var res = Http.getNoRedirect(posterUrl, headers, timeoutMs = 8_000)
            var ct = res.headers.entries.firstOrNull { it.key.equals("Content-Type", true) }
                ?.value?.firstOrNull().orEmpty()
            if ((res.code == 404 || res.code == 501) && authed.url.encodedPath.startsWith("/v/api/v1/sys/img/")) {
                val legacyUrl = authed.url.newBuilder()
                    .encodedPath(authed.url.encodedPath.removePrefix("/v"))
                    .build()
                val legacyAuthed = decorateImageRequest(context, okhttp3.Request.Builder().url(legacyUrl).build())
                val legacyHeaders = buildMap {
                    for (i in 0 until legacyAuthed.headers.size) {
                        put(legacyAuthed.headers.name(i), legacyAuthed.headers.value(i))
                    }
                }
                val alt = runCatching { Http.getNoRedirect(legacyUrl.toString(), legacyHeaders, timeoutMs = 8_000) }.getOrNull()
                if (alt != null && alt.code in 200..299) {
                    res = alt
                    ct = alt.headers.entries.firstOrNull { it.key.equals("Content-Type", true) }
                        ?.value?.firstOrNull().orEmpty()
                }
            }
            when {
                res.code in 200..299 && !ct.contains("text/html", true) && !ct.contains("json", true) ->
                    "海报正常"
                res.code == 404 || res.code == 501 -> "海报接口 HTTP ${res.code}（已启用旧版路径自动回退）"
                else -> "海报响应 HTTP ${res.code}（$ct）"
            }
        }.getOrElse { "海报探测失败（${it.message}）" }
    }

    override suspend fun test(): Result<String> = runCatching {
        val token = login().getOrThrow()
        val libs = parseLibs(libraryRoot(token))
        cachedLibs = libs
        cachedLibsScope = "${baseUrl()}|${ProviderHub.fnosUser}"
        val first = fetchList(token, 1, null, "all", null)?.takeIf { it.length() > 0 }
            ?: libs.firstNotNullOfOrNull { lib ->
                fetchList(token, 1, lib.guid, "all", null)?.takeIf { it.length() > 0 }
            }
            ?: fetchList(token, 1, libs.firstOrNull()?.guid, "all", null)
            ?: throw RuntimeException("飞牛影视读取内容失败：列表接口没有返回条目")
        val samplePoster = (0 until first.length()).firstNotNullOfOrNull { idx ->
            parseItem(first.optJSONObject(idx))?.poster
        }
        val posterStatus = if (samplePoster != null) " · ${probePoster(samplePoster)}" else ""
        "已连接 · ${libs.size} 个媒体库 · 首屏 ${first.length()} 个条目$posterStatus · token ${mask(token)}"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val base = mutableListOf(
            ProviderCatalog("all", "全部", searchable = true),
            ProviderCatalog("movie", "电影", searchable = true),
            ProviderCatalog("show", "剧集", searchable = true),
        )
        // 把飞牛上用户自建的各个媒体库（如「电影」「动漫」「纪录片」）直接列成独立分类胶囊，
        // 避免之前多媒体库用户切到「剧集」时只扫了第一个非空库就 break、看不到其它库的内容。
        val libs = runCatching { signed { token -> libraries(token) } }.getOrDefault(emptyList())
        for (lib in libs) {
            val key = "lib:${lib.guid}"
            base += ProviderCatalog(id = key, name = lib.name, searchable = true, key = key)
        }
        return base
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = signed { token ->
        val keyword = query?.trim().orEmpty()
        val kwOrNull = keyword.ifBlank { null }

        val items = if (catalog.id.startsWith("lib:") && keyword.isBlank()) {
            val libGuid = catalog.id.removePrefix("lib:")
            val arr = fetchList(token, page, libGuid, "all", null)
            parseItemArray(arr)
        } else {
            // 优先不限 ancestor_guid 跨全库拉取；若固件要求必传 ancestor_guid 才逐库合并，
            // 修复旧逻辑「第一个媒体库非空就 break，后续媒体库永远不显示」的问题。
            val direct = runCatching { fetchList(token, page, null, catalog.id, kwOrNull) }.getOrNull()
            val parsedDirect = parseItemArray(direct)
            if (parsedDirect.isNotEmpty()) {
                parsedDirect
            } else {
                val libs = libraries(token)
                val merged = LinkedHashMap<String, ProviderEntry>()
                for (lib in libs) {
                    val arr = runCatching { fetchList(token, page, lib.guid, catalog.id, kwOrNull) }.getOrNull()
                    for (entry in parseItemArray(arr)) {
                        merged.putIfAbsent(entry.id, entry)
                    }
                }
                merged.values.toList()
            }
        }
        // 服务端若不认 keyword，就在本地按标题过滤，避免「搜什么都是同一页」
        if (keyword.isBlank()) items else items.filter { it.title.contains(keyword, ignoreCase = true) }
    }

    private fun parseItemArray(arr: JSONArray?): List<ProviderEntry> = buildList {
        if (arr != null) {
            for (i in 0 until arr.length()) {
                parseItem(arr.optJSONObject(i))?.let { add(it) }
            }
        }
    }

    private fun parseItem(o: JSONObject?): ProviderEntry? {
        o ?: return null
        val id = o.text("guid") ?: o.text("item_guid") ?: o.text("id") ?: o.text("item_id")
            ?: return null
        val title = o.text("title") ?: o.text("name") ?: o.text("original_title") ?: return null
        val rawType = (o.text("type") ?: o.text("media_type") ?: o.text("category")).orEmpty()
        val isShow = rawType.contains("tv", true) || rawType.contains("show", true) ||
            rawType.contains("series", true) || rawType.contains("season", true) ||
            rawType.contains("directory", true) || rawType.contains("folder", true) ||
            rawType.contains("剧", true) || o.optInt("episode_count", 0) > 0 ||
            o.optInt("season_count", 0) > 0 || o.optInt("number_of_episodes", 0) > 0 ||
            o.optInt("number_of_seasons", 0) > 0
        val poster = extractImage(
            o,
            keys = listOf("poster", "poster_path", "poster_url", "cover", "cover_url", "still_path", "thumb", "image"),
            arrayKeys = listOf("posters", "poster_list"),
        )
        val backdrop = extractImage(
            o,
            keys = listOf("backdrop", "backdrop_path", "still_path", "background", "fanart"),
            arrayKeys = listOf("backdrops"),
        ) ?: poster
        val yearVal = (o.text("year") ?: o.text("release_year")
            ?: o.text("release_date")?.take(4) ?: o.text("air_date")?.take(4))
            ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
        val epBadge = when {
            o.optInt("episode_count", 0) > 0 -> "共 ${o.optInt("episode_count")} 集"
            o.optInt("number_of_episodes", 0) > 0 -> "共 ${o.optInt("number_of_episodes")} 集"
            else -> null
        }
        return ProviderEntry(
            id = id,
            title = title,
            subtitle = listOfNotNull(yearVal, epBadge).joinToString(" · ").ifBlank { null },
            poster = poster,
            backdrop = backdrop,
            desc = o.text("description") ?: o.text("overview") ?: o.text("desc") ?: o.text("summary"),
            rating = (o.text("vote_average") ?: o.text("rating"))?.toDoubleOrNull()?.takeIf { it > 0.0 },
            year = yearVal,
            group = o.text("genre") ?: o.text("genres") ?: o.text("type_name"),
            type = if (isShow) "show" else "movie",
        )
    }

    // ───────────────────────────── 详情 / 选集 ─────────────────────────────

    /**
     * 剧集展开：`GET /v/api/v1/item/{guid}` → `season/list/{guid}` → `episode/list/{seasonGuid}`。
     *
     * 有的固件在 item 详情里直接给 episodes，先吃这一份，省两次请求。
     * 取不到剧集返回空列表，界面会退回「直接取流」。
     */
    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        // 电影/单集没有可展开的层级，直接空列表让界面去取流
        if (entry.isEpisode || entry.type != "show") return emptyList()
        return runCatching {
            signed { token ->
                val guid = entry.id
                val out = mutableListOf<ProviderEntry>()
                var index = 0

                fun addEpisode(raw: JSONObject?, seasonPrefix: String? = null) {
                    raw ?: return
                    val eg = raw.text("guid") ?: raw.text("episode_guid") ?: raw.text("id") ?: return
                    index += 1
                    val no = raw.text("episode") ?: raw.text("episode_number")
                        ?: raw.optInt("episode_no", 0).takeIf { it > 0 }?.toString()
                    val epLabel = raw.text("title")?.takeIf { it != entry.title }
                        ?.let { if (no != null) "第 $no 集 · $it" else it }
                        ?: "第 ${no ?: index} 集"
                    val epPoster = extractImage(
                        raw,
                        keys = listOf("poster", "poster_path", "still_path", "cover", "thumb"),
                        arrayKeys = listOf("posters"),
                    ) ?: entry.poster
                    val epBackdrop = extractImage(
                        raw,
                        keys = listOf("still_path", "backdrop", "backdrop_path"),
                    ) ?: entry.backdrop ?: epPoster
                    out += ProviderEntry(
                        id = guid,
                        title = entry.title,
                        subtitle = if (!seasonPrefix.isNullOrBlank()) "$seasonPrefix $epLabel" else epLabel,
                        poster = epPoster,
                        backdrop = epBackdrop,
                        desc = raw.text("overview") ?: raw.text("description") ?: entry.desc,
                        type = "show",
                        extra = eg,
                        isEpisode = true,
                    )
                }

                // 1) 详情里内嵌剧集（部分固件）
                val detail = runCatching { jsonRequest("读取详情", "/api/v1/item/${enc(guid)}", token) }.getOrNull()
                detail?.optJSONObject("data")?.optJSONArray("episodes")?.let { arr ->
                    for (i in 0 until arr.length()) addEpisode(arr.optJSONObject(i))
                }

                // 2) 季节表 → 每季的剧集表
                if (out.isEmpty()) {
                    val seasons = runCatching {
                        jsonRequest("读取季列表", "/api/v1/season/list/${enc(guid)}", token)
                    }.getOrNull()?.arrayAny()
                    if (seasons != null) {
                        val multiSeason = seasons.length() > 1
                        for (i in 0 until seasons.length()) {
                            val s = seasons.optJSONObject(i) ?: continue
                            val sg = s.text("guid") ?: s.text("season_guid") ?: s.text("id") ?: continue
                            val sNo = s.text("season_number") ?: s.optInt("season", 0).takeIf { it > 0 }?.toString()
                            val sPrefix = if (multiSeason) {
                                s.text("title")?.takeIf { it.isNotBlank() } ?: "第${sNo ?: (i + 1)}季"
                            } else null
                            val eps = runCatching {
                                jsonRequest("读取剧集", "/api/v1/episode/list/${enc(sg)}", token)
                            }.getOrNull()?.arrayAny() ?: continue
                            for (j in 0 until eps.length()) addEpisode(eps.optJSONObject(j), sPrefix)
                        }
                    }
                }

                // 3) 没有季结构 / Directory 文件夹：直接按 guid 取 episode 或子条目
                if (out.isEmpty()) {
                    val eps = runCatching {
                        jsonRequest("读取剧集", "/api/v1/episode/list/${enc(guid)}", token)
                    }.getOrNull()?.arrayAny()
                    if (eps != null) {
                        for (j in 0 until eps.length()) addEpisode(eps.optJSONObject(j))
                    }
                }
                if (out.isEmpty()) {
                    val children = runCatching { fetchList(token, 1, guid, "all", null) }.getOrNull()
                    if (children != null) {
                        for (j in 0 until children.length()) addEpisode(children.optJSONObject(j))
                    }
                }

                Log.d(TAG, "展开「${entry.title}」得到 ${out.size} 集")
                out
            }
        }.getOrElse { e ->
            Log.w(TAG, "展开失败「${entry.title}」：${e.message}")
            emptyList()
        }
    }

    // ───────────────────────────── 取流 ─────────────────────────────

    /**
     * 取流：`POST /v/api/v1/play/info {"item_guid"}` → media_guid →
     * `GET /v/api/v1/media/range/{media_guid}` 的 302 Location（原画直链）。
     *
     * 直链有时效，所以每次点播都重新走一遍，不缓存。
     */
    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> = signed { token ->
        val itemGuid = if (entry.isEpisode) {
            entry.extra?.takeIf { it.isNotBlank() } ?: entry.id
        } else {
            entry.id
        }
        val info = jsonRequest(
            action = "取播放信息",
            path = PLAY_INFO_PATH,
            token = token,
            body = JSONObject().put("item_guid", itemGuid),
        )
        val data = info.optJSONObject("data")
        val mediaGuid = data?.text("media_guid") ?: data?.text("mediaGuid")
            ?: data?.text("media_id") ?: data?.text("guid")
        // 有 media_guid 走 range 签发；没有就看 play/info 是否直接给了 url（少数固件）
        val source = if (!mediaGuid.isNullOrBlank()) {
            rangeSource(mediaGuid, token)
                ?: throw RuntimeException("飞牛影视取播放地址失败：media/range 没有返回可播放地址")
        } else {
            null
        }
        val playUrl = source?.url
            ?: abs(data?.text("url") ?: data?.text("play_url") ?: info.text("url"))
            ?: throw RuntimeException("飞牛影视取播放地址失败：/play/info 没有返回 media_guid")

        // authx 的 path 必须与实际请求路径一致，所以用命中那条候选的 path 现算；流请求不发 JSON body，不带 Content-Type
        val headers = if (source != null) {
            signedHeaders(source.path, EMPTY_BODY, token, includeJsonContentType = false)
        } else {
            signedHeaders(PLAY_INFO_PATH, EMPTY_BODY, token, includeJsonContentType = false)
        }
        val resumeSec = data?.optLong("ts", 0L)?.coerceAtLeast(0L) ?: 0L
        val signPath = "/v$PLAY_RECORD_PATH"
        listOf(
            ProviderStream(
                name = data?.text("name") ?: "飞牛原画",
                url = playUrl,
                tag = if (playUrl.contains(".m3u8", ignoreCase = true)) "HLS" else "直链",
                note = "由 /v/api/v1/media/range 实时签发" +
                    if (resumeSec > 5L) " · 续播 ${resumeSec / 60}:${"%02d".format(resumeSec % 60)}" else "",
                headers = headers,
                resumeFromMs = resumeSec * 1000L,
                libraryId = "fnos:$itemGuid",
                report = PlaybackReport(
                    url = baseUrl() + signPath,
                    headers = mapOf(
                        "Authorization" to token,
                        "Cookie" to cookieHeader(token),
                        "Referer" to "${baseUrl()}/v",
                        "Origin" to baseUrl(),
                        "User-Agent" to UA,
                    ),
                    itemId = entry.id,
                    episodeId = entry.extra?.takeIf { entry.isEpisode },
                    mediaGuid = mediaGuid,
                    videoGuid = data?.text("video_guid"),
                    audioGuid = data?.text("audio_guid"),
                    subtitleGuid = data?.text("subtitle_guid"),
                    fnosSignPath = signPath,
                ),
            )
        )
    }

    /** 取流结果：可播地址 + 该地址对应的请求路径（authx 要按这个 path 签名）。 */
    private data class PlaySource(val url: String, val path: String)

    /**
     * `GET /v/api/v1/media/range/{mediaGuid}`：302 时取 Location，200 时该地址本身即可播。
     *
     * 必须**不跟随重定向**——跟着跳会把整段视频当正文读进内存。
     */
    private suspend fun rangeSource(mediaGuid: String, token: String): PlaySource? {
        val path = "/api/v1/media/range/${enc(mediaGuid)}"
        val root = baseUrl()
        for (p in candidates(path)) {
            val res = try {
                Http.getNoRedirect(root + p, signedHeaders(p, EMPTY_BODY, token), timeoutMs = 15000)
            } catch (e: Exception) {
                Log.w(TAG, "media/range 请求失败：$p → ${e.message}")
                continue
            }
            val location = res.headers.entries
                .firstOrNull { it.key.equals("Location", true) }?.value?.firstOrNull()
            Log.d(TAG, "media/range $p → HTTP ${res.code}${if (location.isNullOrBlank()) "" else "（有 Location）"}")
            val redirected = if (res.code in 300..399) abs(location) else null
            if (redirected != null) return PlaySource(redirected, p)
            if (res.code in 200..299) return PlaySource(root + p, p)
        }
        return null
    }
}
