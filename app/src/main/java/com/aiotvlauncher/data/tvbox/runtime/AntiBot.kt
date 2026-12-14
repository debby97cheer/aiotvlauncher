package com.aiotvlauncher.data.tvbox.runtime

/**
 * 反爬 / 拦截页策略（纯 JVM）。
 *
 * TVBox 能播、宿主不能播的站里，很大一部分不是「缺站点实现」，而是同一条链路上
 * 有反爬：采集接口被 Cloudflare / Anubis / Crypto gate 挡住、播放 CDN 校验
 * Referer+UA+Cookie、WebVie 嗅探只认 `.m3u8` 后缀而真实请求是 `/api/play?id=…`。
 *
 * 这里把三件事做成可判定、可测试的纯函数：
 *  1. [inspect] 从状态码 + 响应体 + 响应头识别挑战类型，给出「该不该换头重试 / 该不该
 *     交给 WebView / 该不该走代理」；
 *  2. [headersFor] 生成浏览器级请求头；默认只给 Referer + UA，与既有采集链路完全一致，
 *     只有明确遇到挑战才升级成完整头，不改变正常路径的行为；
 *  3. [sniff] 放宽 WvParse 的媒体判定：后缀、路径关键字、Content-Type、XHR 头都算分，
 *     同时把广告/统计域名排除掉。
 */
enum class ChallengeType {
    NONE, CLOUDFLARE, ANUBIS, CRYPTO_GATE, CAPTCHA, RATE_LIMIT,
    FORBIDDEN, JS_CHALLENGE, BOT_HTML, UNKNOWN,
}

data class AntiBotVerdict(
    val type: ChallengeType,
    val blocked: Boolean,
    val needBrowser: Boolean = false,
    val retryable: Boolean = false,
    val waitMs: Long = 0L,
    val useProxy: Boolean = false,
    val reason: String = "",
) {
    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "type" to type.name, "blocked" to blocked, "needBrowser" to needBrowser,
            "retryable" to retryable, "waitMs" to waitMs, "useProxy" to useProxy,
            "reason" to reason,
        ),
    )
}

data class SniffHit(
    val url: String,
    val score: Int,
    val kind: String,
    val headers: Map<String, String> = emptyMap(),
)

object AntiBot {

    const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    private val CLOUDFLARE = Regex(
        "(just a moment|cf-chl|cloudflare|checking your browser|challenge-platform|cf_clearance|attention required)",
        RegexOption.IGNORE_CASE,
    )
    private val ANUBIS = Regex(
        "(anubis|proof[- ]of[- ]work|make sure you have javascript|anubis/static)",
        RegexOption.IGNORE_CASE,
    )
    private val CRYPTO = Regex(
        "(cryptojs|aes\\.js|crypto gate|_0x[0-9a-f]{4,}|obfuscated|javascript 解密|请开启 ?javascript|jsjiami)",
        RegexOption.IGNORE_CASE,
    )
    private val CAPTCHA = Regex(
        "(captcha|geetest|turnstile|hcaptcha|验证码|滑动验证)",
        RegexOption.IGNORE_CASE,
    )
    private val FORBIDDEN = Regex(
        "(access denied|403 forbidden|forbidden|您没有权限|请求被拒绝)",
        RegexOption.IGNORE_CASE,
    )
    private val STATIC = Regex(
        "\\.(?:js|css|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|eot|map)(?:\\?|$)",
        RegexOption.IGNORE_CASE,
    )
    private val AD_HOST = Regex(
        "(google-analytics|googlesyndication|doubleclick|googletagmanager|umeng|cnzz|51\\.la|baidu\\.com/hm|/ad[s]?/|banner|tracker|pixel|beacon|analytics)",
        RegexOption.IGNORE_CASE,
    )
    private val MEDIA_SUFFIX = Regex(
        "\\.(?:m3u8|mpd|mp4|mkv|flv|ts|mov|m4v|webm|mp3|m4a|aac)(?:\\?|$)",
        RegexOption.IGNORE_CASE,
    )
    private val MEDIA_PATH = Regex(
        "(m3u8|manifest\\.mpd|/hls/|/dash/|playlist|/video/|/vod/|playurl|getplay|\\.php\\?.*(?:id|url|play))",
        RegexOption.IGNORE_CASE,
    )

    /** 状态码 + 响应体 + 响应头 → 挑战判定。正常响应一律 NONE，不做启发式误伤。 */
    fun inspect(
        code: Int,
        contentType: String? = null,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): AntiBotVerdict {
        val lower = body.lowercase()
        val server = headers.entries.firstOrNull { it.key.equals("server", true) }?.value.orEmpty()
        val cfHeader = headers.entries.any {
            it.key.equals("cf-mitigated", true) || it.key.equals("cf-chl-bypass", true)
        }
        val looksHtml = contentType?.lowercase()?.contains("html") == true ||
            lower.startsWith("<!doctype html") || lower.startsWith("<html")

        val type = when {
            code == 429 -> ChallengeType.RATE_LIMIT
            CLOUDFLARE.containsMatchIn(lower) || (cfHeader && code >= 400) ||
                (server.contains("cloudflare", true) && code >= 400) -> ChallengeType.CLOUDFLARE
            ANUBIS.containsMatchIn(lower) -> ChallengeType.ANUBIS
            CRYPTO.containsMatchIn(lower) -> ChallengeType.CRYPTO_GATE
            CAPTCHA.containsMatchIn(lower) -> ChallengeType.CAPTCHA
            code == 403 || code == 401 || FORBIDDEN.containsMatchIn(lower) -> ChallengeType.FORBIDDEN
            code == 418 || code == 503 || code in 520..527 -> ChallengeType.JS_CHALLENGE
            looksHtml && lower.contains("<script") &&
                (lower.contains("document.cookie") || lower.contains("location.reload")) ->
                ChallengeType.JS_CHALLENGE
            code >= 400 && looksHtml -> ChallengeType.BOT_HTML
            code >= 400 -> ChallengeType.UNKNOWN
            else -> ChallengeType.NONE
        }
        if (type == ChallengeType.NONE) return AntiBotVerdict(type, blocked = false, reason = "正常响应")

        return when (type) {
            ChallengeType.CLOUDFLARE -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = true, waitMs = 1200,
                useProxy = true, reason = "Cloudflare 挑战页",
            )
            ChallengeType.ANUBIS -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = true, waitMs = 1500,
                useProxy = true, reason = "Anubis 工作量证明",
            )
            ChallengeType.CRYPTO_GATE -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = true, waitMs = 800,
                reason = "JS 加密 / Crypto gate",
            )
            ChallengeType.CAPTCHA -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = false, reason = "需要人工验证码",
            )
            ChallengeType.RATE_LIMIT -> AntiBotVerdict(
                type, true, retryable = true, waitMs = 3000, useProxy = true, reason = "HTTP 429 限流",
            )
            ChallengeType.FORBIDDEN -> AntiBotVerdict(
                type, true, retryable = true, useProxy = true, reason = "HTTP $code 拒绝访问",
            )
            ChallengeType.JS_CHALLENGE -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = true, waitMs = 1000,
                reason = "HTTP $code / JS 挑战",
            )
            ChallengeType.BOT_HTML -> AntiBotVerdict(
                type, true, needBrowser = true, retryable = true, reason = "返回的是拦截 HTML",
            )
            else -> AntiBotVerdict(type, true, retryable = true, reason = "HTTP $code")
        }
    }

    fun shouldRetry(verdict: AntiBotVerdict, attempt: Int, max: Int = 2): Boolean =
        verdict.retryable && verdict.blocked && attempt < max

    /**
     * 生成请求头。[extra] 优先级最高，永远不会被默认值覆盖。
     *
     * 默认（[verdict] 为 null 且 [full] 为 false）只输出 Referer + User-Agent，
     * 与 SourceFinder 之前的播放头完全一致；只有命中挑战或显式 full 才升级成完整浏览器头。
     */
    @JvmOverloads
    fun headersFor(
        url: String,
        extra: Map<String, String> = emptyMap(),
        config: RuntimeConfig? = null,
        verdict: AntiBotVerdict? = null,
        full: Boolean = false,
    ): Map<String, String> {
        val origin = originOf(url)
        val base = LinkedHashMap<String, String>()
        if (origin.isNotBlank()) base["Referer"] = origin
        base["User-Agent"] = config?.userAgent?.takeIf { it.isNotBlank() } ?: BROWSER_UA
        if (full || verdict?.blocked == true) {
            base["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            base["Accept-Language"] = "zh-CN,zh;q=0.9,en;q=0.8"
            base["Sec-Fetch-Dest"] = "document"
            base["Sec-Fetch-Mode"] = "navigate"
            base["Sec-Fetch-Site"] = "none"
            base["Upgrade-Insecure-Requests"] = "1"
            base["X-Requested-With"] = "XMLHttpRequest"
            if (origin.isNotBlank()) base["Origin"] = origin.trimEnd('/')
            config?.cookie?.takeIf { it.isNotBlank() }?.let { base["Cookie"] = it }
            base["Cache-Control"] = "no-cache"
        }
        return PlayHeaderResolver.merge(base, config?.headers.orEmpty(), extra)
    }

    /** `scheme://host[:port]/`；URI 解析不了时返回空串，不抛。 */
    fun originOf(url: String): String {
        val u = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return ""
        val scheme = u.scheme ?: return ""
        val host = u.host ?: return ""
        if (!scheme.equals("http", true) && !scheme.equals("https", true)) return ""
        val port = if (u.port > 0) ":${u.port}" else ""
        return "$scheme://$host$port/"
    }

    fun isAd(url: String, config: RuntimeConfig? = null): Boolean {
        if (AD_HOST.containsMatchIn(url)) return true
        return config?.ads.orEmpty().any { word ->
            word.length > 2 && url.contains(word.trim(), true)
        }
    }

    /**
     * WvParse 嗅探判定：不再只匹配媒体后缀。
     *
     * 打分 >= 50 才算命中；广告/统计/静态资源直接排除。返回的 [SniffHit.headers]
     * 是可直接带回播放请求的头（XHR 场景下带 Sec-Fetch / Range 等）。
     */
    fun sniff(
        url: String,
        method: String = "GET",
        contentType: String? = null,
        requestHeaders: Map<String, String> = emptyMap(),
        config: RuntimeConfig? = null,
    ): SniffHit? {
        if (!url.startsWith("http", true)) return null
        if (isAd(url, config)) return null
        if (STATIC.containsMatchIn(url)) return null

        var score = 0
        var kind = "media"
        val path = url.substringBefore('?').lowercase()
        if (MEDIA_SUFFIX.containsMatchIn(url)) score += 100
        else if (MEDIA_PATH.containsMatchIn(url)) score += 55

        val ct = contentType?.lowercase().orEmpty()
        when {
            // 响应 Content-Type 是最强的信号：无后缀的 /api/play 只要声明了 mpegurl
            // 就应当命中，不再因为「路径不像 m3u8」被丢掉。
            ct.contains("mpegurl") || ct.contains("apple.mpegurl") -> { score += 55; kind = "hls" }
            ct.contains("dash+xml") -> { score += 55; kind = "dash" }
            ct.startsWith("video/") || ct.startsWith("audio/") -> { score += 50; kind = "binary" }
            ct == "application/octet-stream" && MEDIA_PATH.containsMatchIn(url) -> score += 25
            ct.contains("text/html") && score < 100 -> score -= 30
        }
        if (requestHeaders.entries.any { it.key.equals("Range", true) }) score += 10
        if (requestHeaders.entries.any {
                it.key.equals("Sec-Fetch-Dest", true) && it.value.equals("empty", true)
            } || requestHeaders.entries.any {
                it.key.equals("X-Requested-With", true) && it.value.equals("XMLHttpRequest", true)
            }) score += 10
        if (method.equals("GET", true) && path.contains("/api/") && score < 50) score += 10
        if (score < 50) return null
        return SniffHit(
            url = url,
            score = score,
            kind = kind,
            headers = PlayHeaderResolver.normalizeHeaders(requestHeaders),
        )
    }
}
