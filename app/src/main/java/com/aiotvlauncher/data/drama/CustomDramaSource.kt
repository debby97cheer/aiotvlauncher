package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 自定义短剧接口适配器。
 *
 * 用户要能「填地址 / 填参数 / 填鉴权」，但第三方接口的响应格式几乎不可能统一
 * （`data.list` / `result.items` / 根数组都见过）。所以这里分两层：
 *
 * - **请求层**：地址模板（`{q}` `{page}` `{channel}` 占位）、GET/POST、自定义参数、
 *   三种鉴权（Bearer / 自定义 Header / URL 参数）
 * - **解析层**：[DramaFieldMap] 把「响应里的 JSON 路径」映射到统一模型；
 *   不填就用一组常见字段名兜底，尽量做到「只填一个地址也能用」
 *
 * 所有失败都收敛成 [DramaException]，并区分「可重试」与「配置错误」——
 * 用户看到「地址不对」才知道该去改设置，而不是傻等重试。
 */
class CustomDramaSource(private val config: DramaConfig) : DramaSource {

    override val label: String = config.name.ifBlank { "自定义接口" }

    private companion object {
        const val TAG = "DramaCustom"
        const val TIMEOUT_MS = 12_000L
        const val CONNECT_TIMEOUT_S = 8L
        /** 与新源 HuangguoEdgeSource.UA 一致的稳定浏览器 UA，本文件内自定义，避免跨模块引用。 */
        const val UA = "Mozilla/5.0 (Linux; Android 9) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    }

    /** 独立 OkHttp：避免污染全局连接池，也让超时可单独设。 */
    private val http: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            // 故意不挂 okhttp3.CookieJar：见下方 cookieJar 的说明，
            // OkHttp 5 解析 Set-Cookie 时会在部分 ROM 上炸 PublicSuffixDatabase。
            .build()
    }

    /**
     * 进程内的 Cookie 罐（自研，**不实现** `okhttp3.CookieJar`）。
     *
     * ## 为什么不用 OkHttp 的 CookieJar
     * OkHttp 5 在把 `Set-Cookie` 解析成 `okhttp3.Cookie` 时要加载
     * `PublicSuffixDatabase.list`。实测 N1（以及反馈里的华为/鸿蒙）上这份
     * assets 资源读不出来，直接抛
     * `Unable to load PublicSuffixDatabase.list resource.`，于是 `/play/{id}`
     * 整个请求被包成「连不上接口」——点选集就失败，而 OPPO 上资源正常、
     * 表现完全没事。这正是「两个源在一台机器上一起挂、另一台正常」的
     * 设备差异之一。
     *
     * 这里只取 `name=value` 和可选的 `Domain`，自己拼 `Cookie` 头，
     * 完全不碰 `okhttp3.Cookie`，也就不再依赖那份资源。
     *
     * 不落盘：签名本身有有效期（约 1 小时），存下来没意义，还会泄露凭证。
     */
    private val cookieJar = object {
        // key = "domain|name" → Triple(domain, "name=value", 保存时间)。
        // 用 Triple 而不是局部 data class：object 表达式里不允许声明类。
        private val store =
            java.util.concurrent.ConcurrentHashMap<String, Triple<String, String, Long>>()
        private val ttlMs = 60 * 60 * 1000L

        fun saveFromResponse(host: String, setCookies: List<String>) {
            val now = System.currentTimeMillis()
            setCookies.forEach { raw ->
                val pair = raw.substringBefore(';').trim()
                if (!pair.contains('=')) return@forEach
                val name = pair.substringBefore('=').trim()
                if (name.isBlank()) return@forEach
                val domain = raw.split(';')
                    .firstOrNull { it.trim().startsWith("Domain=", ignoreCase = true) }
                    ?.substringAfter('=')?.trim()?.removePrefix(".")?.lowercase()
                    ?.takeIf { it.isNotBlank() }
                    ?: host.lowercase()
                store["$domain|$name"] = Triple(domain, pair, now)
            }
        }

        fun headerFor(rawUrl: String): String {
            val host = rawUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return ""
            val now = System.currentTimeMillis()
            return store.values
                .filter {
                    now - it.third < ttlMs &&
                        (host == it.first || host.endsWith(".${it.first}"))
                }
                .joinToString("; ") { it.second }
        }
    }

    // ───────────────────── DramaSource ─────────────────────

    override suspend fun test(): Result<String> = runCatching {
        val raw = request(config.browsePath, mapOf("page" to "1"))
        val page = parsePage(raw, config.channels.firstOrNull()?.param)
        "接口可用 · ${label} · 返回 ${page.items.size} 条"
    }

    override suspend fun channels(): List<DramaChannel> =
        config.channels.ifEmpty { listOf(DramaChannel("", "全部")) }

    override suspend fun browse(
        channel: DramaChannel,
        page: Int,
        cursor: String?,
    ): DramaPage {
        val raw = request(
            config.browsePath,
            mapOf("page" to page.toString(), "channel" to (channel.param ?: "")),
        )
        return parsePage(raw, channel.param)
    }

    override suspend fun search(
        query: String,
        page: Int,
        filters: DramaFilters,
    ): DramaPage {
        if (config.searchPath.isBlank()) {
            // 没配搜索地址就退化成「浏览接口 + q 参数」，很多简易接口是这么设计的
            val raw = request(config.browsePath, mapOf("q" to query, "page" to page.toString()))
            return parsePage(raw, null).let { page0 ->
                // 本地再过滤一次：接口不认 q 时至少别把全部内容当结果
                val kw = query.trim()
                if (kw.isBlank()) page0
                else DramaPage(
                    items = page0.items.filter { it.title.contains(kw, ignoreCase = true) },
                    hasMore = page0.hasMore,
                    cursor = page0.cursor,
                )
            }
        }
        val raw = request(
            config.searchPath,
            mapOf("q" to query, "page" to page.toString()),
        )
        return parsePage(raw, null)
    }

    override suspend fun detail(seriesId: String): DramaSeries {
        require(config.detailPath.isNotBlank()) { "未配置详情接口地址" }
        val raw = request(config.detailPath, mapOf("id" to seriesId))
        // 详情响应的"对象在哪一层"和列表响应不是一回事：
        // 列表常见 `{"data":{"list":[...]}}`，详情常见 `{"data":{...}}` 或根就是对象。
        // 以前直接拿 listPath 去找详情，配了 `listPath=items` 的接口（黄果这类）
        // 永远找不到 → 详情页打不开。这里按「列表路径 → data → 根」依次退。
        val obj = locateObject(raw, config.fields.listPath)
            ?: locateObject(raw, "data")
            ?: locateObject(raw, "")
            ?: throw DramaException(
                "详情接口返回的内容无法解析（期望对象，实际是 ${raw.take(80)}）",
            )
        return obj.toSeries(seriesId)
    }

    override suspend fun episodes(seriesId: String): List<DramaEpisode> {
        val raw = request(
            config.episodePath.ifBlank { config.detailPath },
            mapOf("id" to seriesId),
        )
        val arr = locateArray(raw, config.fields.episodeListPath)
            ?: locateArray(raw, config.fields.listPath)
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DramaEpisode(
                id = o.str(config.fields.episodeId, "id", "episode_id") ?: return@mapNotNull null,
                seriesId = seriesId,
                number = o.int(config.fields.episodeNumber, "number", "episode", "sort") ?: (i + 1),
                title = o.str(config.fields.episodeTitle, "title", "name") ?: "第 ${i + 1} 集",
                playable = o.optBoolean("playable", true),
            )
        }
    }

    override suspend fun resolve(episodeId: String): List<DramaStream> {
        val raw = request(
            config.playPath.ifBlank { config.detailPath },
            mapOf("episode_id" to episodeId, "id" to episodeId),
        )
        val arr = locateArray(raw, config.fields.streamListPath)
        val urlField = listOf(config.fields.streamUrl, "url", "play_url", "src", "link")

        // /play 这类接口在响应头里下发签名 Cookie，播放器必须一起带上。
        // 解析出地址后按目标地址取一次 Cookie；无论有没有 Cookie 都补一份稳定 UA，
        // 让接口请求与播放头保持一致，避免 CDN 校验时 403。
        fun headersFor(url: String): Map<String, String> {
            val cookie = cookieJar.headerFor(url)
            // 始终带 UA：接口请求带 UA、播放头不带时 CDN 校验 Referer/UA/Cookie 一致性容易 403。
            return if (cookie.isBlank()) mapOf("User-Agent" to UA)
            else mapOf("Cookie" to cookie, "User-Agent" to UA)
        }

        if (arr != null) {
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = urlField.firstNotNullOfOrNull { o.str(it) } ?: return@mapNotNull null
                DramaStream(
                    quality = o.str(config.fields.streamQuality, "quality", "name", "definition")
                        ?: "线路 ${i + 1}",
                    url = url,
                    hls = url.contains(".m3u8", ignoreCase = true),
                    headers = headersFor(url),
                )
            }
        }
        // 有些接口直接给 {"url": "..."} 或 {"data":{"play_url":"..."}}
        val obj = locateObject(raw, config.fields.streamListPath)
            ?: locateObject(raw, "")
        val single = obj?.let { o -> urlField.firstNotNullOfOrNull { o.str(it) } }
        return if (single != null) {
            listOf(
                DramaStream(
                    quality = "默认",
                    url = single,
                    hls = single.contains(".m3u8", ignoreCase = true),
                    headers = headersFor(single),
                )
            )
        } else {
            emptyList()
        }
    }

    // ───────────────────── 请求 ─────────────────────

    /**
     * 发一次请求并返回响应文本。
     *
     * 地址模板支持 `{q}` `{page}` `{channel}` `{id}` 这些占位符；
     * 没写占位符就自动追加到查询串——两种写法都很常见，不该强制用户学一种。
     */
    private suspend fun request(
        path: String,
        params: Map<String, String>,
    ): String = withContext(Dispatchers.IO) {
        if (config.baseUrl.isBlank()) {
            throw DramaException("还没填接口地址，请到 设置 → 片源接入 → 短剧 里配置", configError = true)
        }
        var url = joinUrl(config.baseUrl, path)
        // 占位符替换
        url = url
            .replace("{q}", enc(params["q"].orEmpty()))
            .replace("{page}", params["page"] ?: "1")
            .replace("{channel}", enc(params["channel"].orEmpty()))
            .replace("{id}", enc(params["id"].orEmpty()))
            .replace("{episode_id}", enc(params["episode_id"].orEmpty()))

        val query = LinkedHashMap<String, String>()
        config.params.forEach { (k, v) -> query[k] = v }
        // 只有地址里没用到该占位符时才追加查询串
        params.forEach { (k, v) ->
            if (k.isBlank() || v.isBlank()) return@forEach
            if (!url.contains("{$k}") && !url.contains("$k=")) query.putIfAbsent(k, v)
        }
        authParams().forEach { (k, v) -> query[k] = v }

        val resp: okhttp3.Response = try {
            if (config.method.equals("POST", ignoreCase = true)) {
                val body = query.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
                    .toRequestBody("application/x-www-form-urlencoded".toMediaType())
                val req = Request.Builder().url(url).post(body).apply {
                    config.headers.forEach { (k, v) -> addHeader(k, v) }
                    authHeaders().forEach { (k, v) -> addHeader(k, v) }
                    // config.headers 没给 UA 时补一个稳定的浏览器 UA（避免默认 okhttp/5.x）
                    if (config.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                        addHeader("User-Agent", UA)
                    }
                    val cookie = cookieJar.headerFor(url)
                    if (cookie.isNotBlank() &&
                        config.headers.keys.none { it.equals("Cookie", ignoreCase = true) }
                    ) header("Cookie", cookie)
                }.build()
                http.newCall(req).execute()
            } else {
                val full = if (query.isEmpty()) url
                else url + (if (url.contains("?")) "&" else "?") +
                    query.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
                val req = Request.Builder().url(full).apply {
                    config.headers.forEach { (k, v) -> addHeader(k, v) }
                    authHeaders().forEach { (k, v) -> addHeader(k, v) }
                    if (config.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                        addHeader("User-Agent", UA)
                    }
                    val cookie = cookieJar.headerFor(full)
                    if (cookie.isNotBlank() &&
                        config.headers.keys.none { it.equals("Cookie", ignoreCase = true) }
                    ) header("Cookie", cookie)
                }.build()
                http.newCall(req).execute()
            }
        } catch (e: IllegalArgumentException) {
            // OkHttp 对非法 URL 抛 IllegalArgumentException，这是典型的配置错误
            throw DramaException("接口地址格式不对：${e.message}", configError = true, cause = e)
        } catch (e: Exception) {
            throw DramaException("连不上接口：${e.message ?: e.javaClass.simpleName}", retryable = true, cause = e)
        }

        resp.use { r ->
            // OkHttp 已不再挂 CookieJar（见 cookieJar 注释），这里自己收下 /play
            // 下发的 CloudFront 签名三元组，后续 resolve() 会拼进播放头的 Cookie。
            cookieJar.saveFromResponse(r.request.url.host, r.headers("Set-Cookie"))
            val text = r.body?.string().orEmpty()
            when {
                r.code == 401 || r.code == 403 ->
                    throw DramaException("鉴权失败（HTTP ${r.code}），请检查 token / Header 配置", configError = true)
                r.code == 404 ->
                    throw DramaException("接口路径不存在（HTTP 404），请检查地址", configError = true)
                r.code == 429 ->
                    throw DramaException("请求被限流（HTTP 429），稍后再试", retryable = true)
                r.code >= 500 ->
                    throw DramaException("接口服务异常（HTTP ${r.code}）", retryable = true)
                !r.isSuccessful ->
                    throw DramaException("接口返回 HTTP ${r.code}", retryable = r.code >= 500)
                text.isBlank() ->
                    throw DramaException("接口返回了空内容", retryable = true)
            }
            text
        }
    }

    private fun authHeaders(): Map<String, String> = when (config.authType) {
        DramaAuthType.BEARER ->
            if (config.token.isBlank()) emptyMap()
            else mapOf("Authorization" to "Bearer ${config.token}")
        DramaAuthType.HEADER ->
            if (config.authHeaderName.isBlank() || config.token.isBlank()) emptyMap()
            else mapOf(config.authHeaderName to config.token)
        else -> emptyMap()
    }

    private fun authParams(): Map<String, String> = when (config.authType) {
        DramaAuthType.QUERY ->
            if (config.authHeaderName.isBlank() || config.token.isBlank()) emptyMap()
            else mapOf(config.authHeaderName to config.token)
        else -> emptyMap()
    }

    // ───────────────────── 解析 ─────────────────────

    /**
     * 解析列表页。
     *
     * 兜底顺序：根数组 → 配置的 listPath → 一组常见路径（data.list / data / result.items …）。
     * 实在找不到就抛带片段的消息，方便用户对着自己的接口调映射字段。
     */
    private fun parsePage(raw: String, channel: String?): DramaPage {
        val root = runCatching { JSONObject(raw) }.getOrNull()
        val rootArr = runCatching { JSONArray(raw) }.getOrNull()

        val arr: JSONArray = rootArr
            ?: locateArray(root, config.fields.listPath)
            ?: locateArray(
                root,
                "data.list", "data.items", "data.data", "data",
                "result.list", "result.items", "result",
                "list", "items", "records", "rows", "content",
            )
            ?: throw DramaException(
                "返回内容里找不到列表（试过 data.list / result.items / list …）。" +
                    "可在设置里指定列表路径。片段：${raw.take(120)}",
            )

        val items = (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i)
            if (obj != null) {
                obj.toSummary(channel)
            } else {
                // 有些接口列表里是纯字符串 id
                arr.optString(i).takeIf { it.isNotBlank() }?.let { id ->
                    DramaSummary(id = id, title = id, sourceKey = config.sourceKey)
                }
            }
        }

        val hasMore = root?.optBoolean("has_more")
            ?: root?.optBoolean("hasMore")
            ?: root?.optBoolean("more")
            ?: (items.size >= 20)

        return DramaPage(
            items = items,
            hasMore = hasMore,
            cursor = root?.optString("cursor")?.takeIf { it.isNotBlank() },
        )
    }

    private fun JSONObject.toSummary(channel: String?): DramaSummary? {
        val id = str(config.fields.id, "id", "series_id", "seriesId", "book_id") ?: return null
        val title = str(config.fields.title, "title", "name", "book_name", "series_name") ?: id
        return DramaSummary(
            id = id,
            title = title,
            cover = str(config.fields.cover, "cover", "cover_url", "pic", "image", "poster"),
            description = str(config.fields.description, "description", "desc", "intro", "summary"),
            episodeCount = int(config.fields.episodeCount, "episode_count", "episodes", "total"),
            author = str(config.fields.author, "author", "actor"),
            category = str(config.fields.category, "category", "channel") ?: channel,
            sourceKey = config.sourceKey,
        )
    }

    private fun JSONObject.toSeries(fallbackId: String): DramaSeries {
        val id = str(config.fields.id, "id", "series_id") ?: fallbackId
        return DramaSeries(
            id = id,
            title = str(config.fields.title, "title", "name") ?: fallbackId,
            cover = str(config.fields.cover, "cover", "cover_url", "pic", "poster"),
            description = str(config.fields.description, "description", "desc", "intro"),
            episodeCount = int(config.fields.episodeCount, "episode_count", "episodes", "total") ?: 0,
            author = str(config.fields.author, "author", "actor"),
            category = str(config.fields.category, "category"),
            sourceKey = config.sourceKey,
        )
    }

    /** 重载：直接给原始响应文本。 */
    private fun locateArray(raw: String, vararg paths: String): JSONArray? =
        locateArray(runCatching { JSONObject(raw) }.getOrNull(), *paths)

    /** 按点号路径找 JSONArray；多路径依次尝试。 */
    private fun locateArray(root: JSONObject?, vararg paths: String): JSONArray? {
        if (root == null) return null
        for (p in paths) {
            val found = walk(root, p) as? JSONArray
            if (found != null) return found
        }
        return null
    }

    /** 在已解析的根对象上按路径找子对象；path 为空返回根。 */
    private fun locateObject(root: JSONObject?, path: String): JSONObject? {
        if (root == null) return null
        if (path.isBlank()) return root
        return walk(root, path) as? JSONObject
    }

    /** 重载：直接给原始响应文本。调用点两种写法都有，保留两个更省事。 */
    private fun locateObject(raw: String, path: String): JSONObject? =
        locateObject(runCatching { JSONObject(raw) }.getOrNull(), path)

    /** `data.list` → root.data.list。遇到数组/非对象就停。 */
    private fun walk(root: JSONObject, path: String): Any? {
        if (path.isBlank()) return root
        var cur: Any? = root
        for (seg in path.split('.')) {
            cur = when (cur) {
                is JSONObject -> cur.opt(seg)
                else -> return null
            } ?: return null
        }
        return cur
    }

    // ───────────────────── 小工具 ─────────────────────

    private fun JSONObject.str(vararg keys: String): String? {
        for (k in keys) {
            if (k.isBlank() || !has(k) || isNull(k)) continue
            val v = optString(k)
            if (v.isNotBlank() && v != "null") return v
        }
        return null
    }

    private fun JSONObject.int(vararg keys: String): Int? {
        for (k in keys) {
            if (k.isBlank() || !has(k)) continue
            val v = opt(k) ?: continue
            val n = when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull()
                else -> null
            }
            if (n != null) return n
        }
        return null
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 相对路径拼到 baseUrl 上；绝对地址原样返回。 */
    private fun joinUrl(base: String, path: String): String {
        if (path.isBlank()) return base
        if (path.startsWith("http://", true) || path.startsWith("https://", true)) return path
        val b = base.trimEnd('/')
        return if (path.startsWith("/")) b + path else "$b/$path"
    }
}

/** 鉴权方式。UI 上做成三选一，不用让用户理解抽象。 */
enum class DramaAuthType(val label: String) {
    /** 不加鉴权（公开接口）。 */
    NONE("不需要"),
    /** `Authorization: Bearer <token>`。 */
    BEARER("Bearer Token"),
    /** 自定义 Header 名 + 值。 */
    HEADER("自定义 Header"),
    /** 拼到 URL 查询串里（`?key=value`），不少小接口用这种。 */
    QUERY("URL 参数"),
    ;

    companion object {
        fun of(raw: String?): DramaAuthType =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NONE
    }
}

/**
 * 自定义接口的完整配置。落 SharedPreferences（配置类，不是集合类数据）。
 */
data class DramaConfig(
    val name: String = "",
    val baseUrl: String = "",
    /** 浏览路径，可含 `{page}` `{channel}` 占位。 */
    val browsePath: String = "",
    val searchPath: String = "",
    val detailPath: String = "",
    val episodePath: String = "",
    val playPath: String = "",
    val method: String = "GET",
    /** 固定请求参数（每次请求都带）。 */
    val params: Map<String, String> = emptyMap(),
    /** 固定请求头。 */
    val headers: Map<String, String> = emptyMap(),
    val authType: DramaAuthType = DramaAuthType.NONE,
    /** Header 名（HEADER/QUERY 模式）或 token（BEARER 模式）。 */
    val authHeaderName: String = "",
    val token: String = "",
    /** 频道列表，格式 `id|名称` 逗号分隔。 */
    val channelsRaw: String = "",
    val fields: DramaFieldMap = DramaFieldMap(),
    /** 落库用的来源标识，固定为 custom。 */
    val sourceKey: String = "drama:custom",
) {
    /** 解析 `id|名称,id|名称`。没配就给一个「全部」。 */
    val channels: List<DramaChannel>
        get() = channelsRaw.split(',', '，')
            .mapNotNull { part ->
                val t = part.trim()
                if (t.isBlank()) return@mapNotNull null
                val bits = t.split('|', '｜')
                if (bits.size >= 2) DramaChannel(bits[0].trim(), bits[1].trim(), bits[0].trim())
                else DramaChannel(t, t, t)
            }
            .ifEmpty { listOf(DramaChannel("", "全部")) }
}
