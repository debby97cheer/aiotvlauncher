package com.aiotvlauncher.data.tvbox.runtime

import java.net.URLDecoder

/**
 * 播放头（playerContent 的 url / header / parse / proxy://）解析器。
 *
 * TVBox 生态里「播放头」从来不是一个统一字段：
 *  - `header` 可能是 JSON 对象、JSON 字符串、`k=v&k=v` 查询串、或 `Header: value` 文本；
 *  - Referer / UA / Cookie 也可能直接平铺在结果根节点上；
 *  - 地址里会用 `|` 或 `#` 拼接随行请求头（`https://x/a.m3u8|Referer=https://x/`）；
 *  - `parse` / `jx` 表示要走 parses[]，`proxy://` / `local://` 表示走本地代理；
 *  - `data` 里还常常再包一层。
 *
 * 以前这些散落在 SpiderProvider / JsProvider / ParseRepository 三处各写一遍，
 * 且只认 JSON 对象一种。这里统一成一次解析，产出 [PlayPlan]；需要网络/本地代理的
 * 两步（解析服务、LocalProxy.wrap）由调用方执行后再用 [finish] 收口，这样纯 JVM
 * 也能测完整链路。
 */

data class PlayFallback(
    val url: String,
    val flag: String = "",
    val name: String = "",
    val headers: Map<String, String> = emptyMap(),
)

data class PlayPlan(
    val url: String,
    val headers: Map<String, String>,
    val needParse: Boolean,
    /** 非 null 表示 url 是 proxy:// / local://，值为剥掉协议后的真实地址。 */
    val proxyTarget: String? = null,
    val flag: String = "",
    val name: String = "",
    val extras: Map<String, String> = emptyMap(),
    val warnings: List<String> = emptyList(),
    /** playerContent 没给 url（或不是 JSON）时按原地址直连。 */
    val directFallback: Boolean = false,
    /** 由「网页地址自动解析」触发，而不是 spider 显式写了 parse=1；用于加总超时。 */
    val autoParse: Boolean = false,
)

data class PlayResolution(
    val url: String,
    val headers: Map<String, String>,
    val tag: String,
    val note: String,
    val name: String,
    val flag: String,
    val needParse: Boolean,
    val resolvedByParse: Boolean,
    val viaProxy: Boolean,
    val extras: Map<String, String>,
    val warnings: List<String>,
    /** playerContent 没给出可用 url，结果是按 vod_play_url 直连的。 */
    val directFallback: Boolean = false,
)

data class PlayEpisode(val name: String, val url: String, val headers: Map<String, String>)

object PlayHeaderResolver {

    /** 自动解析网页线路的总预算；显式 parse=1 不受这个限制。 */
    const val AUTO_PARSE_TIMEOUT_MS = 12_000L

    private val MEDIA_SUFFIXES = listOf(
        ".m3u8", ".mp4", ".mkv", ".avi", ".flv", ".ts", ".mov", ".m4v",
        ".mp3", ".m4a", ".aac", ".webm", ".mpd",
    )

    /** 请求头的规范拼写。大小写/连字符/下划线差异在这里归一。 */
    private val CANONICAL = mapOf(
        "referer" to "Referer",
        "useragent" to "User-Agent",
        "ua" to "User-Agent",
        "cookie" to "Cookie",
        "origin" to "Origin",
        "accept" to "Accept",
        "acceptlanguage" to "Accept-Language",
        "acceptencoding" to "Accept-Encoding",
        "authorization" to "Authorization",
        "contenttype" to "Content-Type",
        "xrequestedwith" to "X-Requested-With",
        "xforwardedfor" to "X-Forwarded-For",
        "range" to "Range",
        "host" to "Host",
        "secfetchdest" to "Sec-Fetch-Dest",
        "secfetchmode" to "Sec-Fetch-Mode",
        "secfetchsite" to "Sec-Fetch-Site",
    )

    private fun canonicalKey(key: String): String {
        val flat = key.lowercase().replace("-", "").replace("_", "")
        return CANONICAL[flat] ?: key
    }

    fun normalizeHeaders(headers: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        headers.forEach { (k, v) ->
            val key = k.trim()
            val value = v.trim()
            if (key.isEmpty() || value.isEmpty() || value.equals("null", true)) return@forEach
            out[canonicalKey(key)] = value
        }
        return out
    }

    /** 后者覆盖前者；所有输入都先归一。 */
    fun merge(vararg parts: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        parts.forEach { out.putAll(normalizeHeaders(it)) }
        return out
    }

    /**
     * 把 header 的各种写法解成 Map。任何异常输入都返回空 Map，绝不抛。
     */
    fun parseHeader(value: Any?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        when (value) {
            null -> Unit
            is Map<*, *> -> value.forEach { (k, v) ->
                val key = k?.toString()?.trim().orEmpty()
                val text = RuntimeJson.scalar(v).trim()
                if (key.isNotEmpty() && text.isNotEmpty()) out[canonicalKey(key)] = text
            }
            is List<*> -> value.forEach { out.putAll(parseHeader(it)) }
            is Array<*> -> value.forEach { out.putAll(parseHeader(it)) }
            is String -> {
                val s = value.trim()
                when {
                    s.isEmpty() -> Unit
                    s.startsWith("{") -> RuntimeJson.readMap(s)?.let { out.putAll(parseHeader(it)) }
                    s.startsWith("[") -> RuntimeJson.readList(s)?.let { out.putAll(parseHeader(it)) }
                    // 裸的 `"Referer":"x","User-Agent":"y"`：补一层花括号再解析
                    s.contains("\":") && s.contains("\"") -> {
                        RuntimeJson.readMap("{$s}")?.let { out.putAll(parseHeader(it)) }
                    }
                    // 多行头文本（Referer: https://x/\nCookie: sid=1）优先于查询串，
                    // 否则值里带 = 的 Cookie 会把整段误当成 k=v 串。
                    s.contains('\n') && s.contains(':') && !s.startsWith("http", true) -> {
                        s.split(Regex("[\r\n]+")).forEach { line ->
                            val cut = line.indexOf(':')
                            if (cut <= 0) return@forEach
                            val key = line.substring(0, cut).trim()
                            val v = line.substring(cut + 1).trim()
                            if (key.isNotEmpty() && v.isNotEmpty()) out[canonicalKey(key)] = v
                        }
                    }
                    // 单行 Header: value
                    s.contains(":") && !s.contains("=") && !s.startsWith("http", true) -> {
                        val cut = s.indexOf(':')
                        out[canonicalKey(s.substring(0, cut).trim())] = s.substring(cut + 1).trim()
                    }
                    // Referer=https://x/&User-Agent=Mozilla&Cookie=a=b
                    s.contains("=") -> {
                        s.split('&').forEach { pair ->
                            val cut = pair.indexOf('=')
                            if (cut <= 0) return@forEach
                            val key = pair.substring(0, cut).trim()
                            val raw = pair.substring(cut + 1).trim()
                            val v = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                            if (key.isNotEmpty() && v.isNotEmpty()) out[canonicalKey(key)] = v
                        }
                    }
                    else -> Unit
                }
            }
            else -> Unit
        }
        return normalizeHeaders(out)
    }

    /**
     * 从播放地址里剥出随行请求头。
     *
     * 只在分隔符后确实出现 `xxx=` 且含已知头名时才切，避免误伤 m3u8 的 query 参数
     * （`?token=a|b` 这类合法地址很常见）。
     */
    fun splitInline(url: String): Pair<String, Map<String, String>> {
        val s = url.trim()
        var cut = -1
        for (sep in charArrayOf('|', '#')) {
            val idx = s.indexOf(sep)
            if (idx <= 0) continue
            val tail = s.substring(idx + 1)
            if (tail.contains('=') && HEADER_HINT.containsMatchIn(tail)) {
                cut = idx
                break
            }
        }
        if (cut < 0) return s to emptyMap()
        return s.substring(0, cut).trim() to parseHeader(s.substring(cut + 1))
    }

    private val HEADER_HINT = Regex(
        "(referer|user-agent|user_agent|\\bua\\b|cookie|origin|authorization|token)",
        RegexOption.IGNORE_CASE,
    )

    /** `名称$地址` → 剧集，地址里的随行 header 一并解出来。 */
    fun parseEpisode(segment: String, lineName: String = ""): PlayEpisode {
        val s = segment.trim()
        val cut = s.indexOf('$')
        val name = if (cut <= 0) "正片" else s.substring(0, cut).trim().ifBlank { "正片" }
        val rawUrl = if (cut <= 0) s else s.substring(cut + 1).trim()
        val (url, headers) = splitInline(rawUrl)
        return PlayEpisode(name, url, headers)
    }

    fun isMedia(url: String): Boolean {
        if (!url.startsWith("http", true)) return false
        val path = url.substringBefore('?').lowercase()
        return MEDIA_SUFFIXES.any { path.endsWith(it) } ||
            path.contains(".m3u8") || path.contains(".mpd") || path.contains("/hls/")
    }

    fun looksLikeWebPage(url: String): Boolean {
        if (!url.startsWith("http", true)) return false
        val path = url.substringBefore('?').lowercase()
        if (path.contains("127.0.0.1") || path.contains("localhost")) return false
        return MEDIA_SUFFIXES.none { path.endsWith(it) }
    }

    /**
     * 解析 playerContent 的原始返回，产出「要怎么起播」的计划；不发网络请求。
     *
     * [autoParseWebPage] 由调用方按「parses[] 是否可用」传入：默认 false，
     * 保持原来「没写 parse 就按直链处理」的行为；打开后网页地址会自动走解析服务。
     */
    @JvmOverloads
    fun plan(
        rawJson: String?,
        fallback: PlayFallback,
        config: RuntimeConfig? = null,
        autoParseWebPage: Boolean = false,
    ): PlayPlan {
        val warnings = mutableListOf<String>()
        val root = if (rawJson.isNullOrBlank()) null else RuntimeJson.readMap(rawJson)
        if (!rawJson.isNullOrBlank() && root == null) warnings += "playerContent 不是有效 JSON，按原地址直连"

        val scope = mutableListOf<Map<String, Any?>>()
        root?.let { scope += it }
        (root?.get("data") as? Map<*, *>)?.let {
            scope += it.entries.associate { e -> e.key.toString() to e.value }
        }

        fun pick(vararg keys: String): String? {
            for (o in scope) for (k in keys) {
                val v = RuntimeJson.scalar(o[k])
                if (v.isNotBlank()) return v.trim()
            }
            return null
        }

        fun pickAny(vararg keys: String): Any? {
            for (o in scope) for (k in keys) if (o.containsKey(k) && o[k] != null) return o[k]
            return null
        }

        val rawUrl = pick("url", "playUrl", "play_url", "playurl", "realUrl", "m3u8", "video")
        if (root != null && rawUrl == null) warnings += "playerContent 没有 url 字段，回退 vod_play_url"
        val (url, inlineHeaders) = if (rawUrl.isNullOrBlank()) {
            splitInline(fallback.url)
        } else {
            splitInline(rawUrl)
        }

        val rootHeaders = parseHeader(
            pickAny("header", "headers", "requestHeaders") ?: root?.get("Header"),
        )
        // 平铺在根节点上的单头字段（drpy 常见）
        val flatHeaders = mutableMapOf<String, String>()
        listOf("Referer", "referer", "User-Agent", "user-agent", "ua", "Cookie", "cookie",
            "Origin", "origin", "Authorization", "authorization").forEach { k ->
            val v = pick(k)
            if (!v.isNullOrBlank()) flatHeaders[k] = v
        }
        val headers = merge(
            config?.headers.orEmpty(),
            fallback.headers,
            rootHeaders,
            flatHeaders,
            inlineHeaders,
        )

        val parseFlag = pickAny("parse", "jx", "isParse", "needParse")
        val explicitParse = when (parseFlag) {
            null -> null
            is Boolean -> parseFlag
            is Number -> parseFlag.toInt() != 0
            is String -> parseFlag == "1" || parseFlag.equals("true", true)
            else -> null
        }
        val autoParse = explicitParse == null &&
            autoParseWebPage && looksLikeWebPage(url) && !url.startsWith("proxy://", true)
        val needParse = explicitParse ?: autoParse

        val proxyTarget = when {
            url.startsWith("proxy://", true) || url.startsWith("local://", true) ->
                url.substringAfter("://")
            else -> null
        }

        val extras = mutableMapOf<String, String>()
        listOf("danmaku", "subt", "subtitle", "format", "contentType", "jxFrom", "type")
            .forEach { k -> pick(k)?.let { extras[k] = it } }

        return PlayPlan(
            url = url,
            headers = headers,
            needParse = needParse,
            proxyTarget = proxyTarget,
            flag = pick("flag") ?: fallback.flag,
            name = pick("name") ?: fallback.name,
            extras = extras,
            warnings = warnings,
            directFallback = root == null || rawUrl.isNullOrBlank(),
            autoParse = autoParse,
        )
    }

    /**
     * 调用方完成「解析服务 / 本地代理」两步后，用最终地址收口成 tag / note。
     * tag / note 的判定顺序与既有 SpiderProvider 保持一致，避免 UI 上的线路标签跳变。
     */
    fun finish(
        plan: PlayPlan,
        finalUrl: String,
        sourceLabel: String,
        resolvedByParse: Boolean = false,
        viaProxy: Boolean = false,
    ): PlayResolution {
        val resolved = finalUrl != plan.url && !finalUrl.startsWith("http://127.0.0.1") &&
            !finalUrl.startsWith("http://localhost", true)
        val tag = when {
            resolved -> if (finalUrl.contains(".m3u8", true)) "HLS" else "直链"
            viaProxy || finalUrl.startsWith("http://127.0.0.1") -> "HLS"
            plan.needParse -> "网页"
            plan.url.contains(".m3u8", true) -> "HLS"
            else -> "直链"
        }
        val note = when {
            resolved -> "解析服务已解析 · $sourceLabel"
            viaProxy || finalUrl.startsWith("http://127.0.0.1") -> "本地代理缓存 · $sourceLabel"
            plan.directFallback -> "$sourceLabel · 直连"
            plan.needParse -> "需要解析服务（parses）"
            else -> "$sourceLabel · playerContent"
        }
        return PlayResolution(
            url = finalUrl,
            headers = plan.headers,
            tag = tag,
            note = note,
            name = plan.name,
            flag = plan.flag,
            needParse = plan.needParse,
            resolvedByParse = resolvedByParse && resolved,
            viaProxy = viaProxy,
            extras = plan.extras,
            warnings = plan.warnings,
            directFallback = plan.directFallback,
        )
    }

    /** 一站式（纯 JVM 测试用）：解析服务与本地代理用注入的同步函数替代。 */
    fun resolvePlayer(
        rawJson: String?,
        fallback: PlayFallback,
        config: RuntimeConfig? = null,
        autoParseWebPage: Boolean = false,
        sourceLabel: String = "runtime",
        resolver: (String, String?) -> String? = { _, _ -> null },
        proxyWrapper: (String, Map<String, String>) -> String? = { u, _ -> u },
    ): PlayResolution {
        val p = plan(rawJson, fallback, config, autoParseWebPage)
        val target = p.proxyTarget
        val finalUrl = when {
            target != null -> proxyWrapper(target, p.headers) ?: p.url
            p.needParse -> resolver(p.url, p.flag.ifBlank { null }) ?: p.url
            else -> p.url
        }
        return finish(
            plan = p,
            finalUrl = finalUrl,
            sourceLabel = sourceLabel,
            resolvedByParse = p.needParse && target == null,
            viaProxy = target != null,
        )
    }
}
