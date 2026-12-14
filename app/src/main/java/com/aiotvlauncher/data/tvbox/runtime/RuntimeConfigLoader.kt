package com.aiotvlauncher.data.tvbox.runtime

/**
 * 配置 → 运行时上下文的加载器。
 *
 * 与 `TvBoxConfigParser` 的分工：后者给 UI/订阅管理用，本类给运行时用，
 * 多做三件事 —— 规整请求头、补全相对地址、把「配置里有什么」变成 spider / JS
 * 可直接查询的结构；解析失败一律返回 [LoadReport] 而不是抛异常，因为 spider 的
 * 回调线程上抛异常会直接把播放链路带崩。
 */
object RuntimeConfigLoader {

    fun parse(raw: String, source: String = ""): LoadReport {
        val text = RuntimeJson.clean(raw)
        if (text.isBlank() || !text.startsWith("{")) {
            return LoadReport.failure("不是有效的配置 JSON（应以 { 开头）", source, raw)
        }
        val root = RuntimeJson.readMap(text)
            ?: return LoadReport.failure("配置 JSON 解析失败", source, raw)
        val issues = mutableListOf<String>()

        val sites = ArrayList<RuntimeSite>()
        val siteArr = root["sites"] as? List<*>
        if (siteArr == null) issues += "配置里没有 sites[]"
        siteArr?.forEachIndexed { i, v ->
            val o = asMap(v) ?: return@forEachIndexed
            val api = str(o["api"]).ifBlank { str(o["ext"]) }
            sites += RuntimeSite(
                key = str(o["key"]).ifBlank { "site_$i" },
                name = str(o["name"]).ifBlank { "未命名站点" },
                type = int(o["type"], 0),
                api = api,
                ext = valueOrNull(o["ext"]),
                jar = str(o["jar"]).ifBlank { null },
                searchable = bool(o["searchable"], false),
                quickSearch = bool(o["quickSearch"], false),
                filterable = bool(o["filterable"], false),
                header = headerMap(o["header"] ?: o["headers"]),
            )
        }

        val parses = ArrayList<RuntimeParse>()
        (root["parses"] as? List<*>)?.forEachIndexed { i, v ->
            val o = asMap(v) ?: return@forEachIndexed
            parses += RuntimeParse(
                name = str(o["name"]).ifBlank { "解析${i + 1}" },
                type = int(o["type"], 0),
                url = str(o["url"]),
                ext = valueOrNull(o["ext"]),
                header = headerMap(o["header"] ?: o["headers"]),
            )
        }

        val lives = ArrayList<Map<String, String>>()
        (root["lives"] as? List<*>)?.forEach { v ->
            val o = asMap(v) ?: return@forEach
            val url = str(o["url"])
            if (url.isBlank()) return@forEach
            lives += mapOf(
                "name" to str(o["name"]).ifBlank { "直播源" },
                "url" to url,
                "group" to str(o["group"]),
            )
        }

        val globalHeaders = headerMap(root["header"] ?: root["headers"])
        val cfg = RuntimeConfig(
            source = source,
            raw = raw,
            spider = str(root["spider"]).ifBlank { null },
            spiderBaseUrl = source.takeIf { it.isNotBlank() },
            js = str(root["js"]).ifBlank { null },
            ext = valueOrNull(root["ext"]),
            wallpaper = str(root["wallpaper"]).ifBlank { null },
            logo = str(root["logo"]).ifBlank { null },
            epg = str(root["epg"]).ifBlank { null },
            douban = str(root["douban"]).ifBlank { null },
            sites = sites,
            parses = parses,
            lives = lives,
            flags = stringList(root["flags"]),
            ads = stringList(root["ads"]),
            headers = globalHeaders,
            cookie = str(root["cookie"]).ifBlank { null },
            userAgent = str(root["userAgent"] ?: root["ua"]).ifBlank { null },
            proxy = str(root["proxy"]).ifBlank { null },
        )
        return normalize(cfg, issues)
    }

    /**
     * 规整一份已构造好的配置：去重、补全运行时资源的相对地址、统一请求头大小写。
     * Android 侧的 `TvBoxStore.config` 走这条路进入上下文，不需要重新解析原文。
     */
    @JvmOverloads
    fun normalize(config: RuntimeConfig, extraIssues: List<String> = emptyList()): LoadReport {
        val issues = extraIssues.toMutableList()
        val seenKeys = HashSet<String>()
        val sites = config.sites.mapNotNull { s ->
            if (!seenKeys.add(s.key)) {
                issues += "站点 key 重复：${s.key}"
                return@mapNotNull null
            }
            s.copy(
                header = PlayHeaderResolver.normalizeHeaders(s.header),
                jar = s.jar?.let { config.resolve(it) },
            )
        }
        val seenParses = HashSet<String>()
        val parses = config.parses.mapNotNull { p ->
            if (!seenParses.add(p.name)) {
                issues += "解析名重复：${p.name}"
                return@mapNotNull null
            }
            // parse.url 常是 `https://x/?url=`、`json:` 或带模板的拼接串，不能当相对路径补全；
            // 只规整请求头，保持与既有 ParseRepository 的拼接行为一致。
            p.copy(header = PlayHeaderResolver.normalizeHeaders(p.header))
        }
        val fixed = config.copy(
            spider = config.spider?.let { config.resolve(it) },
            js = config.js?.let { config.resolve(it) },
            sites = sites,
            parses = parses,
            headers = PlayHeaderResolver.normalizeHeaders(config.headers),
            flags = config.flags.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            ads = config.ads.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
        )
        if (fixed.sites.isEmpty() && fixed.parses.isEmpty()) issues += "配置里没有可用站点或解析服务"
        if (fixed.spiderBaseUrl.isNullOrBlank() && fixed.source.isNotBlank()) {
            issues += "配置缺少来源地址，相对路径无法补全"
        }
        return LoadReport(
            ok = issues.none { it.startsWith("配置 JSON") || it.startsWith("不是有效") } &&
                (fixed.sites.isNotEmpty() || fixed.parses.isNotEmpty()),
            config = fixed,
            issues = issues,
        )
    }

    /** 多订阅合并：与 TvBoxStore.merge 同样的「先加的优先」语义。 */
    fun merge(parts: List<RuntimeConfig>): RuntimeConfig {
        if (parts.isEmpty()) return RuntimeConfig()
        if (parts.size == 1) return parts[0]
        val sites = LinkedHashMap<String, RuntimeSite>()
        val parses = LinkedHashMap<String, RuntimeParse>()
        val lives = LinkedHashMap<String, Map<String, String>>()
        val flags = LinkedHashSet<String>()
        val ads = LinkedHashSet<String>()
        for (c in parts) {
            c.sites.forEach { sites.putIfAbsent(it.key, it) }
            c.parses.forEach { parses.putIfAbsent(it.name, it) }
            c.lives.forEach { lives.putIfAbsent(it["name"].orEmpty() + "|" + it["url"].orEmpty(), it) }
            flags += c.flags
            ads += c.ads
        }
        fun firstValue(select: (RuntimeConfig) -> String?): String? =
            parts.firstNotNullOfOrNull { select(it)?.takeIf { s -> s.isNotBlank() } }
        return RuntimeConfig(
            source = parts.first().source,
            raw = parts.first().raw,
            spider = firstValue { it.spider },
            spiderBaseUrl = parts.firstOrNull { !it.spider.isNullOrBlank() }?.spiderBaseUrl,
            js = firstValue { it.js },
            ext = firstValue { it.ext },
            wallpaper = firstValue { it.wallpaper },
            logo = firstValue { it.logo },
            epg = firstValue { it.epg },
            douban = firstValue { it.douban },
            sites = sites.values.toList(),
            parses = parses.values.toList(),
            lives = lives.values.toList(),
            flags = flags.toList(),
            ads = ads.toList(),
            headers = parts.firstOrNull { it.headers.isNotEmpty() }?.headers.orEmpty(),
            cookie = firstValue { it.cookie },
            userAgent = firstValue { it.userAgent },
            proxy = firstValue { it.proxy },
        )
    }

    // ───────────────────────── 取值工具 ─────────────────────────

    @Suppress("UNCHECKED_CAST")
    private fun asMap(v: Any?): Map<String, Any?>? =
        (v as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }

    private fun str(v: Any?): String = RuntimeJson.scalar(v).trim()

    /** ext 既可能是字符串，也可能是 JSON 对象；对象原样序列化，别丢字段。 */
    private fun valueOrNull(v: Any?): String? = when (v) {
        null -> null
        is String -> v.trim().takeIf { it.isNotBlank() }
        is Map<*, *>, is List<*> -> RuntimeJson.stringify(v).takeIf { it != "null" }
        else -> v.toString().takeIf { it.isNotBlank() }
    }

    private fun bool(v: Any?, def: Boolean): Boolean = when (v) {
        null -> def
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> v == "1" || v.equals("true", true)
        else -> def
    }

    private fun int(v: Any?, def: Int): Int = when (v) {
        null -> def
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: def
        else -> def
    }

    private fun headerMap(v: Any?): Map<String, String> = PlayHeaderResolver.parseHeader(v)

    private fun stringList(v: Any?): List<String> = when (v) {
        is List<*> -> v.mapNotNull { RuntimeJson.scalar(it).trim().takeIf { s -> s.isNotBlank() } }
        is String -> v.split('|', ',').map { it.trim() }.filter { it.isNotBlank() }
        else -> emptyList()
    }
}
