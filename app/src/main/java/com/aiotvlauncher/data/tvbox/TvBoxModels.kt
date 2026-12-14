package com.aiotvlauncher.data.tvbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * TVBox / FongMi 配置模型。
 *
 * 只保留"能用来干活"的字段：站点、解析、直播、flags、请求头规则。
 * 配置里还有大量播放器/UI 参数（danmaku、ads、wallpaper 等），按需再加。
 */
/**
 * 一个站点由**哪个运行时**来执行，5.7.9 起是本机的唯一分类口径。
 *
 * ## 为什么不再按 `type` 判断
 *
 * `type` 在真实订阅里不可信。实测一份 171 个站点的流行订阅：
 *
 * ```
 * type 3 = 135、type 1 = 21、type 4 = 15、type 0 = 0
 * ```
 *
 * 但其中 25 个的 `api` 其实是 `.../api.php/provide/vod/`（标准苹果CMS 采集接口）。
 * 旧判定 `type == 0 && api.startsWith("http")` 把它们全判成「要 jar 运行时」，
 * 于是卡片显示「站点缺类名」，而它本来是**纯 HTTP 直接能播**的采集站。
 * 反过来也有 `type 4` 却指向 `api.php` 的（5 个），按 type 判会白白丢掉。
 *
 * 结论：`api` 的形态是事实，`type` 只是 hint。分类一律以 `api` 为准。
 *
 * ## 保留哪些运行时（5.7.9 起）
 *
 * [CMS] 纯 HTTP 采集 —— 核心路径，零依赖；
 * [JAR] dex 里跑 spider —— 已跑通，改成懒实例化后单站点失败不连坐；
 * [JS]/[PY]/[PHP] 脚本运行时 —— **本版本已移除**，仅用于给出准确的不可用原因，
 * 不再尝试执行（WebView 在 2GB 盒子上常驻 80~150MB，py 需要内嵌 CPython，成本远高于收益）。
 */
enum class SiteRuntimeKind(val label: String) {
    /** 苹果CMS 等采集接口：拼参数 GET → JSON，不需要任何插件。 */
    CMS("采集"),

    /** dex 里的 spider 类（type 1 的 `csp_Xxx`、type 3 的类全名）。 */
    JAR("jar"),

    /** CatVod / drpy2 的 JS 规则源（TVBox type:3）：本版本没有 drpy 运行时，不执行。 */
    JS("JS"),

    /** drpy Python 源：本版本不支持。 */
    PY("Python"),

    /** PHP 脚本源：本版本不支持。 */
    PHP("PHP"),

    /** 认不出来的形态（空 api、未知协议）。 */
    UNKNOWN("未知"),
}

/**
 * 站点分类的唯一实现。
 *
 * 判断顺序是有讲究的，不能调换：
 *  1. `csp_` / `class:` 前缀是最强的信号，先认；
 *  2. **再**看是不是采集接口 —— 必须早于「.php 后缀」判断，因为采集站的地址
 *     本身就常以 `/api.php` 结尾（`https://so.yinpai.xyz/api.php`），
 *     先判后缀会把它误判成「PHP 脚本源」；
 *  3. 之后才按脚本后缀分流；
 *  4. 剩下的 http 地址：type 4 当 JS（脚本语义），type 0/1 当采集（尽力而为）。
 */
fun classifySite(type: Int, api: String): SiteRuntimeKind {
    val raw = api.trim()
    if (raw.isEmpty()) return SiteRuntimeKind.UNKNOWN

    // 1) spider 类名，与 HTTP 无关
    if (raw.startsWith("csp_", ignoreCase = true)) return SiteRuntimeKind.JAR
    if (raw.startsWith("class:", ignoreCase = true)) return SiteRuntimeKind.JAR

    // 2) 采集接口：先于脚本后缀判断
    if (raw.startsWith("http", ignoreCase = true) && isCmsEndpoint(raw)) return SiteRuntimeKind.CMS

    // 3) 脚本后缀
    val path = raw.substringBefore('?').substringBefore('#').lowercase()
    when {
        path.endsWith(".py") -> return SiteRuntimeKind.PY
        path.endsWith(".js") -> return SiteRuntimeKind.JS
        path.endsWith(".php") -> return SiteRuntimeKind.PHP
    }
    if (!raw.startsWith("http", ignoreCase = true)) {
        // 不含协议又不是 csp_ 的，按「类名」处理：部分仓直接写 `com.foo.Bar` 或 `Bar`。
        return if (raw.contains('.') || raw.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
            SiteRuntimeKind.JAR
        } else {
            SiteRuntimeKind.UNKNOWN
        }
    }
    // 4) 普通 http：TVBox / drpy 的事实标准是 **type 3 = JS 规则源**
    //    （aimimang 的 README、jsspider.py 与「源的要求与例子.md」都按 type:3 取规则文件）。
    //    旧代码只认 type 4，于是没有 .js 后缀的 type:3 规则（base64 规则、伪装成图片的
    //    配置等）被误判成采集接口，用 ?ac=videolist 去请求一个规则地址 → 长期报错。
    //    type 4 也按脚本处理，保持兼容。
    return if (type == 3 || type == 4) SiteRuntimeKind.JS else SiteRuntimeKind.CMS
}

/**
 * 是不是苹果CMS 一类的采集接口。
 *
 * 认四个特征就够覆盖主流仓：`api.php`（含 `api.php/provide/vod`）、
 * `provide/vod`、`?ac=` 形式的参数、以及 `/api.php/` 之后还有路径的写法。
 * 宁可多认（后面还有真实的 HTTP 探测兜底），也不要漏掉一个能用的采集站。
 */
private fun isCmsEndpoint(url: String): Boolean {
    val lower = url.lowercase()
    return lower.contains("api.php") ||
        lower.contains("provide/vod") ||
        lower.contains("?ac=") ||
        lower.contains("&ac=")
}

data class TvBoxSite(
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val searchable: Boolean,
    val quickSearch: Boolean,
    val filterable: Boolean,
    val ext: String?,
    val jar: String?,
) {
    /** 这个站点由哪个运行时执行；见 [SiteRuntimeKind] 的说明。 */
    val runtime: SiteRuntimeKind by lazy { classifySite(type, api) }

    /**
     * 纯 HTTP 采集站：不需要任何插件，直接可浏览。
     *
     * 注意判定依据是 [runtime] 而不是 `type` —— 订阅里大量采集站写成 type 1/4。
     */
    val isDirect: Boolean get() = runtime == SiteRuntimeKind.CMS

    /** 需要 jar 里某个类才能跑。 */
    val isJar: Boolean get() = runtime == SiteRuntimeKind.JAR

    /** 是脚本源（JS/PY/PHP）：本版本已移除运行时，不可用。 */
    val isScript: Boolean
        get() = runtime == SiteRuntimeKind.JS ||
            runtime == SiteRuntimeKind.PY ||
            runtime == SiteRuntimeKind.PHP

    val kindLabel: String
        get() = when (runtime) {
            SiteRuntimeKind.CMS -> "采集"
            SiteRuntimeKind.JAR -> if (type == 3) "jar" else "spider"
            SiteRuntimeKind.JS -> "js"
            SiteRuntimeKind.PY -> "py"
            SiteRuntimeKind.PHP -> "php"
            SiteRuntimeKind.UNKNOWN -> "type $type"
        }
}

/**
 * parses[] 解析服务。
 * type: 0 = 普通 GET 拼接、1 = JSON 解析、2 = POST JSON、3 = WebView 嗅探（WvParse）。
 * ext 是原样留存的扩展 JSON（常见 flag 白名单 / 自定义 header）。
 */
data class TvBoxParse(
    val name: String,
    val type: Int,
    val url: String,
    val ext: String? = null,
    val header: Map<String, String> = emptyMap(),
) {
    /** ext.flag 里声明的线路名白名单；空表示不挑线路。 */
    val flags: List<String>
        get() = runCatching {
            val root = JSONObject(ext.orEmpty())
            val arr = root.optJSONArray("flag") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
}

data class TvBoxLive(val name: String, val url: String, val group: String, val ua: String? = null)

data class TvBoxConfig(
    val spider: String?,
    val wallpaper: String?,
    val logo: String?,
    val sites: List<TvBoxSite>,
    val parses: List<TvBoxParse>,
    val lives: List<TvBoxLive>,
    val flags: List<String>,
    val ads: List<String>,
    /** XMLTV 节目单地址；配置里没有时也能在设置页单独填。 */
    val epg: String? = null,
    /** 豆瓣元数据 JSON 源（社区源 / 自建代理），非 TVBox 标准字段，缺省为空。 */
    val douban: String? = null,
    /**
     * 配置顶层的 `js` 字段（CatVod JS 源地址）。
     *
     * 5.7.9 起**不再使用**：影视站点源的 JS 运行时已移除。字段保留是因为它在
     * 订阅 JSON 里客观存在，解析时丢掉会让「配置原文 / 解析结果」对不上，
     * 排查订阅问题时会误以为解析器漏字段。不要再新增对它的读取。
     */
    val js: String? = null,
    /** 扩展运行时（CloudStream / Aniyomi / Mihon / LNReader）的 dex 包地址。 */
    val ext: String? = null,
    /**
     * 提供 [spider] 的那条订阅地址。
     *
     * 多订阅时 `merge()` 的 spider 取「第一个非空」，但 [TvBoxStore.baseUrl]
     * 取的是**第一条订阅**；带 spider 的订阅若不是第一条，把 `./spider.jar`
     * 按第一条订阅的主机解析就会 404。所以每个解析结果都带上自己的来源地址。
     */
    val spiderBaseUrl: String? = null,
) {
    /** 采集站：纯 HTTP，本版本的一等公民。 */
    val directSites: List<TvBoxSite> get() = sites.filter { it.isDirect }

    /** 需要 jar 里某个类才能跑的站点。 */
    val jarSites: List<TvBoxSite> get() = sites.filter { it.isJar }

    /** 脚本源（JS/PY/PHP）：本版本不支持，只用于统计与提示。 */
    val scriptSites: List<TvBoxSite> get() = sites.filter { it.isScript }

    /** 其它（认不出来的形态）。 */
    val runtimeSites: List<TvBoxSite> get() = sites.filter { !it.isDirect }
}

object TvBoxConfigParser {

    fun parse(raw: String): TvBoxConfig {
        val text = clean(raw)
        if (!text.startsWith("{")) {
            throw IllegalArgumentException("不是有效的配置 JSON（应以 { 开头）")
        }
        val root = JSONObject(text)
        return TvBoxConfig(
            spider = root.optString("spider").ifBlank { null },
            wallpaper = root.optString("wallpaper").ifBlank { null },
            logo = root.optString("logo").ifBlank { null },
            sites = parseSites(root.optJSONArray("sites")),
            parses = parseParses(root.optJSONArray("parses")),
            lives = parseLives(root.optJSONArray("lives")),
            flags = parseStringArray(root.optJSONArray("flags")),
            ads = parseStringArray(root.optJSONArray("ads")),
            epg = root.optString("epg").ifBlank { null },
            douban = root.optString("douban").ifBlank { null },
            js = root.optString("js").ifBlank { null },
            ext = root.optString("ext").ifBlank { null },
        )
    }

    /**
     * 把「人写的」配置清洗成严格 JSON。
     *
     * TVBox 生态的配置几乎都不是合法 JSON：整行 `//` 注释、行尾 `//` 注释、`#` 注释、
     * `/* */` 块注释、尾逗号、开头塞一段说明文字都有。以前只处理「开头连续几行 //」，
     * 于是 25 个主流仓里有 6 个在这里直接解析失败（小盒子4K / 宝盒 / 真心 / 分享 /
     * 苹果CMS…），用户看到的是「订阅拉取失败」。
     *
     * 这里用一遍带状态的扫描（区分字符串内外、处理转义），只删字符串**外**的注释；
     * 再用一遍扫描删尾逗号。宁可多花几百微秒，也不要因为注释丢掉整份配置。
     */
    private fun clean(raw: String): String {
        var s = raw.trim().removePrefix("\uFEFF")
        // 说明文字包在 JSON 外面（pastebin 常见）：只保留最外层 { … }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start >= 0 && end > start) s = s.substring(start, end + 1)

        // pass 1：去注释
        val noComments = StringBuilder(s.length)
        var i = 0
        var inString = false
        var escaped = false
        var lineHasContent = false
        while (i < s.length) {
            val c = s[i]
            if (inString) {
                noComments.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            when {
                c == '"' -> {
                    inString = true
                    lineHasContent = true
                    noComments.append(c)
                    i++
                }
                c == '/' && i + 1 < s.length && s[i + 1] == '/' -> {
                    while (i < s.length && s[i] != '\n') i++
                }
                c == '/' && i + 1 < s.length && s[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < s.length && !(s[i] == '*' && s[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(s.length)
                }
                // `#` 只有出现在行首（前面全是空白）才算注释，避免吃掉 URL 里的 #fragment
                c == '#' && !lineHasContent -> {
                    while (i < s.length && s[i] != '\n') i++
                }
                else -> {
                    if (c == '\n') lineHasContent = false else if (!c.isWhitespace()) lineHasContent = true
                    noComments.append(c)
                    i++
                }
            }
        }

        // pass 2：去尾逗号（同样要避开字符串）
        val text = noComments.toString()
        val out = StringBuilder(text.length)
        inString = false
        escaped = false
        i = 0
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                out.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            if (c == '"') { inString = true; out.append(c); i++; continue }
            if (c == ',') {
                var j = i + 1
                while (j < text.length && text[j].isWhitespace()) j++
                if (j < text.length && (text[j] == '}' || text[j] == ']')) {
                    i++ // 丢掉这个逗号
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString().trim()
    }

    private fun parseSites(arr: JSONArray?): List<TvBoxSite> {
        if (arr == null) return emptyList()
        val out = ArrayList<TvBoxSite>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val api = o.optString("api").ifBlank { o.optString("ext") }
            out += TvBoxSite(
                key = o.optString("key").ifBlank { "site_$i" },
                name = o.optString("name").ifBlank { "未命名站点" },
                type = o.optInt("type", 0),
                api = api,
                searchable = o.flag("searchable", false),
                quickSearch = o.flag("quickSearch", false),
                filterable = o.flag("filterable", false),
                ext = if (o.has("ext") && !o.isNull("ext")) o.opt("ext")?.toString() else null,
                jar = o.optString("jar").ifBlank { null },
            )
        }
        return out
    }

    private fun parseParses(arr: JSONArray?): List<TvBoxParse> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val headers = mutableMapOf<String, String>()
            val ho = o.optJSONObject("header") ?: o.optJSONObject("headers")
            ho?.keys()?.forEach { k -> headers[k] = ho.optString(k) }
            TvBoxParse(
                name = o.optString("name").ifBlank { "解析${i + 1}" },
                type = o.optInt("type", 0),
                url = o.optString("url"),
                ext = if (o.has("ext") && !o.isNull("ext")) o.opt("ext")?.toString() else null,
                header = headers,
            )
        }
    }

    private fun parseLives(arr: JSONArray?): List<TvBoxLive> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url")
            if (url.isBlank()) return@mapNotNull null
            TvBoxLive(
                name = o.optString("name").ifBlank { "直播源" },
                url = url,
                group = o.optString("group"),
                ua = o.optString("ua").ifBlank { o.optString("userAgent") }.ifBlank { null },
            )
        }
    }

    private fun parseStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
    }

    /** TVBox 的布尔字段三种写法都见过：1/0、true/false、"1"/"0"。 */
    private fun JSONObject.flag(key: String, def: Boolean): Boolean {
        if (!has(key) || isNull(key)) return def
        return when (val v = opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> def
        }
    }
}
