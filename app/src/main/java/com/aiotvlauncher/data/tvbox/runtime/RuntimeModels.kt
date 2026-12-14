package com.aiotvlauncher.data.tvbox.runtime

/**
 * TVBox 运行时上下文的数据模型（纯 JVM）。
 *
 * 与 Android 侧 `TvBoxConfig` 一一对应，但不含 android.* / org.json / Compose，
 * 因此可以在 JVM 单元测试里真实构造、读取、序列化。Android 侧只负责把
 * `TvBoxConfig` 转成这里的模型，运行时能力全部落在本包里。
 */

data class RuntimeSite(
    val key: String,
    val name: String,
    val type: Int = 0,
    val api: String = "",
    val ext: String? = null,
    val jar: String? = null,
    val searchable: Boolean = false,
    val quickSearch: Boolean = false,
    val filterable: Boolean = false,
    val header: Map<String, String> = emptyMap(),
) {
    val isDirect: Boolean get() = type == 0 && api.startsWith("http", true)

    val kind: String
        get() = when (type) {
            0 -> "采集"
            1 -> "spider"
            3 -> "jar"
            4 -> "js"
            else -> "type $type"
        }

    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "key" to key, "name" to name, "type" to type, "api" to api,
            "ext" to ext, "jar" to jar, "searchable" to searchable,
            "quickSearch" to quickSearch, "filterable" to filterable,
            "header" to header,
        ),
    )
}

data class RuntimeParse(
    val name: String,
    val type: Int = 0,
    val url: String = "",
    val ext: String? = null,
    val header: Map<String, String> = emptyMap(),
) {
    /** ext.flag 白名单；空表示不挑线路。与 Android 侧 TvBoxParse.flags 同义。 */
    val flags: List<String>
        get() {
            val text = ext?.trim().orEmpty()
            if (!text.startsWith("{")) return emptyList()
            val root = RuntimeJson.readMap(text) ?: return emptyList()
            val arr = root["flag"] as? List<*> ?: return emptyList()
            return arr.mapNotNull { RuntimeJson.scalar(it).takeIf { s -> s.isNotBlank() } }
        }

    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "name" to name, "type" to type, "url" to url,
            "ext" to ext, "header" to header, "flags" to flags,
        ),
    )
}

/**
 * 一份「已经被规整过」的运行时配置，是宿主 API、播放头解析与反爬策略的共同输入。
 *
 * [source] 是这条配置的来源订阅地址，用于把 `./spider.jar` 之类的相对路径补全；
 * [raw] 保留配置原文，让 spider / JS 能取到宿主没建模的私有字段。
 */
data class RuntimeConfig(
    val source: String = "",
    val raw: String = "",
    val spider: String? = null,
    val spiderBaseUrl: String? = null,
    val js: String? = null,
    val ext: String? = null,
    val wallpaper: String? = null,
    val logo: String? = null,
    val epg: String? = null,
    val douban: String? = null,
    val sites: List<RuntimeSite> = emptyList(),
    val parses: List<RuntimeParse> = emptyList(),
    val lives: List<Map<String, String>> = emptyList(),
    val flags: List<String> = emptyList(),
    val ads: List<String> = emptyList(),
    /** 配置根节点的 header / headers：全局默认请求头。 */
    val headers: Map<String, String> = emptyMap(),
    val cookie: String? = null,
    val userAgent: String? = null,
    val proxy: String? = null,
) {
    val directSites: List<RuntimeSite> get() = sites.filter { it.isDirect }
    val runtimeSites: List<RuntimeSite> get() = sites.filter { !it.isDirect }

    fun site(keyOrName: String): RuntimeSite? =
        sites.firstOrNull { it.key.equals(keyOrName, true) }
            ?: sites.firstOrNull { it.name.equals(keyOrName, true) }

    fun parse(name: String): RuntimeParse? =
        parses.firstOrNull { it.name.equals(name, true) }

    /** 站点/解析接口派生出的 `scheme://host[:port]/`，用作默认 Referer / Origin。 */
    fun origin(api: String = source): String {
        val u = runCatching { java.net.URI(api.trim()) }.getOrNull() ?: return ""
        val scheme = u.scheme ?: return ""
        val host = u.host ?: return ""
        if (!scheme.equals("http", true) && !scheme.equals("https", true)) return ""
        val port = if (u.port > 0) ":${u.port}" else ""
        return "$scheme://$host$port/"
    }

    /** 相对路径按订阅地址解析；`;md5;` 校验后缀先剥掉。绝对地址原样返回。 */
    fun resolve(rawUrl: String, base: String = spiderBaseUrl ?: source): String {
        val value = rawUrl.trim()
            .substringBefore(";md5;").substringBefore(";MD5;").trim()
        if (value.isBlank()) return ""
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
        if (value.startsWith("proxy://", true) || value.startsWith("local://", true)) return value
        if (base.isBlank()) return value
        return runCatching {
            java.net.URI(base).resolve(value).toString()
        }.getOrDefault(value)
    }

    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "source" to source,
            "spider" to spider, "spiderBaseUrl" to spiderBaseUrl,
            "js" to js, "ext" to ext, "wallpaper" to wallpaper, "logo" to logo,
            "epg" to epg, "douban" to douban,
            "sites" to sites.map { RuntimeJson.readMap(it.toJson()) },
            "parses" to parses.map { RuntimeJson.readMap(it.toJson()) },
            "lives" to lives, "flags" to flags, "ads" to ads,
            "header" to headers, "cookie" to cookie,
            "userAgent" to userAgent, "proxy" to proxy,
        ),
    )

    fun summary(): String = buildString {
        append(sites.size).append(" 站 / ").append(parses.size).append(" 解析 / ")
        append(flags.size).append(" flags")
        if (source.isNotBlank()) append(" · ").append(source.substringAfterLast('/').take(28))
    }
}

/** 上下文加载结果。[issues] 是非致命问题（缺字段、重复 key、相对路径没 base 等）。 */
data class LoadReport(
    val ok: Boolean,
    val config: RuntimeConfig,
    val issues: List<String> = emptyList(),
    val loadedAt: Long = System.currentTimeMillis(),
) {
    val siteCount: Int get() = config.sites.size
    val parseCount: Int get() = config.parses.size

    companion object {
        fun failure(message: String, source: String = "", raw: String = ""): LoadReport = LoadReport(
            ok = false,
            config = RuntimeConfig(source = source, raw = raw),
            issues = listOf(message),
        )
    }
}
