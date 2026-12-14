package com.aiotvlauncher.data.providers

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * 外部片源配置的唯一状态源。
 *
 * 采集站走 TvBoxStore（订阅配置），这里只管三样新东西：Stremio 插件地址列表、
 * 飞牛 NAS 的地址/账号/token、以及两者在设置页里要显示的状态。
 * 用 SharedPreferences 落盘，冷启动不打网络。
 */
object ProviderHub {

    private const val PREF = "nexttv_providers"
    private const val K_ADDONS = "stremio_addons"
    private const val K_FNOS_HOST = "fnos_host"
    private const val K_FNOS_USER = "fnos_user"
    private const val K_FNOS_PASS = "fnos_pass"
    private const val K_FNOS_TOKEN = "fnos_token"
    private const val K_FNOS_COOKIE = "fnos_cookie"
    private const val K_LIVE_URL = "live_url"
    private const val K_LIVE_UA = "live_ua"
    private const val K_CUSTOM_LIVES = "custom_live_sources"
    private const val K_INCLUDE_SUB_LIVES = "live_include_sub_lives"
    private const val K_SPIDER_JAR = "spider_jar"
    private const val K_EPG_URL = "epg_url"
    private const val K_EXTENSION_URL = "extension_url"
    private const val K_PARSE_URL = "parse_url"
    private const val K_PARSE_TYPE = "parse_type"
    private const val K_PARSE_ENABLED = "parse_enabled"
    private const val K_DOUBAN_URL = "douban_url"

    var stremioAddons by mutableStateOf<List<String>>(emptyList())
        private set
    var fnosHost by mutableStateOf("")
        private set
    var fnosUser by mutableStateOf("")
        private set
    var fnosToken by mutableStateOf("")
        private set
    /** 登录响应 Set-Cookie 回传用：浏览器版把登录态放在 Cookie 里。 */
    var fnosCookie by mutableStateOf("")
        private set
    /** 自定义 M3U / M3U8 直播源（支持独立 User-Agent）。 */
    data class CustomLiveSource(
        val name: String,
        val url: String,
        val userAgent: String = "",
    )

    /** 常见 IPTV / M3U8 直播源 User-Agent 快捷预设。 */
    val LIVE_UA_PRESETS: List<Pair<String, String>> = listOf(
        "okhttp/3.15" to "okhttp/3.15",
        "okHttp/Mod" to "okHttp/Mod-1.0.1",
        "AptvPlayer" to "AptvPlayer/1.4.1",
        "VLC" to "VLC/3.0.20 LibVLC/3.0.20",
        "PotPlayer" to "PotPlayer/230208",
        "Chrome" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36",
    )

    /** 独立于订阅的手工直播源地址（M3U / M3U8 / TXT）。 */
    var liveUrl by mutableStateOf("")
        private set
    /** 手工直播源请求与播放使用的自定义 User-Agent（留空使用默认）。 */
    var liveUa by mutableStateOf("")
        private set
    /** 多条自定义 M3U / M3U8 直播源列表（每条可独立配置名称、地址与 User-Agent）。 */
    var customLiveSources by mutableStateOf<List<CustomLiveSource>>(emptyList())
        private set
    /** 是否同时加载影视订阅（TVBox 配置）自带的 lives[] 直播源。关闭后只显示自定义与手动勾选的内置直播源。 */
    var includeSubLives by mutableStateOf(true)
        private set
    /** 直播源配置变更版本号：直播页监听它自动刷新。 */
    var liveRevision by mutableStateOf(0)
        private set
    /** spider.jar 地址；留空则用订阅配置里的 spider 字段。 */
    var spiderJar by mutableStateOf("")
        private set
    /** XMLTV 节目单地址。 */
    var epgUrl by mutableStateOf("")
        private set
    /** 扩展运行时：dex 化的扩展 jar / apk 地址。 */
    var extensionUrl by mutableStateOf("")
        private set
    /** 自定义解析服务地址（parses[] 之外的补充）。 */
    var parseUrl by mutableStateOf("")
        private set
    /** 解析服务 type：0/1 GET、2 POST、3 WvParse 嗅探。 */
    var parseType by mutableStateOf(1)
        private set
    /** 关掉后所有网页线路都不再尝试解析，照原地址播。 */
    var parseEnabled by mutableStateOf(true)
        private set
    /** 豆瓣元数据 JSON 源地址（社区源 / 自建代理）。 */
    var doubanUrl by mutableStateOf("")
        private set

    private var inited = false

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (inited) return
        inited = true
        val p = prefs(context)
        stremioAddons = p.getString(K_ADDONS, "").orEmpty()
            .split("\n").map { it.trim() }.filter { it.isNotBlank() }.distinct()
        fnosHost = p.getString(K_FNOS_HOST, "").orEmpty()
        fnosUser = p.getString(K_FNOS_USER, "").orEmpty()
        fnosToken = p.getString(K_FNOS_TOKEN, "").orEmpty()
        fnosCookie = p.getString(K_FNOS_COOKIE, "").orEmpty()
        liveUrl = p.getString(K_LIVE_URL, "").orEmpty()
        liveUa = p.getString(K_LIVE_UA, "").orEmpty()
        customLiveSources = deserializeCustomLives(p.getString(K_CUSTOM_LIVES, "").orEmpty())
        includeSubLives = p.getBoolean(K_INCLUDE_SUB_LIVES, true)
        spiderJar = p.getString(K_SPIDER_JAR, "").orEmpty()
        epgUrl = p.getString(K_EPG_URL, "").orEmpty()
        extensionUrl = p.getString(K_EXTENSION_URL, "").orEmpty()
        parseUrl = p.getString(K_PARSE_URL, "").orEmpty()
        parseType = p.getInt(K_PARSE_TYPE, 1)
        parseEnabled = p.getBoolean(K_PARSE_ENABLED, true)
        doubanUrl = p.getString(K_DOUBAN_URL, "").orEmpty()
    }

    val hasFnos: Boolean get() = fnosHost.isNotBlank()

    /**
     * 把用户填的地址规整成 `scheme://host[:port]`。
     *
     * 用户复制浏览器地址栏时很容易连 `/v/api/v1/...` 一起粘进来（飞牛 Web 端就在这个前缀下）。
     * 旧实现只 trim 尾斜杠，于是最终请求变成 `/v/api/v1/api/v1/login` → 404 →
     * 设置页只报"登录失败"。这里把已知的接口后缀一并剥掉，address 与路径拼装才自洽。
     */
    fun fnosBase(host: String = fnosHost): String {
        var base = host.trim()
        if (base.isBlank()) return ""
        if (!base.startsWith("http://") && !base.startsWith("https://")) base = "http://$base"
        base = base.trimEnd('/')
        // 反复剥：/v/api/v1、/api/v1，以及后面可能跟的具体接口名
        val suffixes = listOf(
            "/v/api/v1/login", "/api/v1/login",
            "/v/api/v1", "/api/v1", "/v/api", "/api", "/v",
        )
        var changed = true
        while (changed) {
            changed = false
            for (s in suffixes) {
                if (base.endsWith(s, ignoreCase = true)) {
                    base = base.dropLast(s.length).trimEnd('/')
                    changed = true
                }
            }
        }
        // 只剩协议头（用户只填了 `http://`）→ 视为未设置
        val rest = base.substringAfter("://")
        return if (rest.isBlank()) "" else base
    }

    fun fnosPass(context: Context): String = prefs(context).getString(K_FNOS_PASS, "").orEmpty()

    fun addAddon(context: Context, url: String) {
        val value = url.trim()
        if (value.isBlank()) return
        val next = (stremioAddons + value).distinct()
        prefs(context).edit().putString(K_ADDONS, next.joinToString("\n")).apply()
        stremioAddons = next
    }

    fun removeAddon(context: Context, url: String) {
        val next = stremioAddons - url
        prefs(context).edit().putString(K_ADDONS, next.joinToString("\n")).apply()
        stremioAddons = next
    }

    fun saveFnos(context: Context, host: String, user: String, pass: String) {
        prefs(context).edit()
            .putString(K_FNOS_HOST, host.trim())
            .putString(K_FNOS_USER, user.trim())
            .putString(K_FNOS_PASS, pass)
            .putString(K_FNOS_TOKEN, "")
            .putString(K_FNOS_COOKIE, "")
            .apply()
        fnosHost = host.trim()
        fnosUser = user.trim()
        fnosToken = ""
        fnosCookie = ""
    }

    fun setFnosToken(context: Context, token: String) {
        prefs(context).edit().putString(K_FNOS_TOKEN, token).apply()
        fnosToken = token
    }

    /** 登录响应的整串 Cookie（name=value; ...），auth() 会作为 Cookie 头回传。 */
    fun setFnosCookie(context: Context, cookie: String) {
        prefs(context).edit().putString(K_FNOS_COOKIE, cookie).apply()
        fnosCookie = cookie
    }

    fun clearFnos(context: Context) {
        prefs(context).edit()
            .remove(K_FNOS_HOST).remove(K_FNOS_USER)
            .remove(K_FNOS_PASS).remove(K_FNOS_TOKEN).remove(K_FNOS_COOKIE).apply()
        fnosHost = ""
        fnosUser = ""
        fnosToken = ""
        fnosCookie = ""
    }

    fun saveLiveUrl(context: Context, url: String) {
        val value = url.trim()
        prefs(context).edit().putString(K_LIVE_URL, value).apply()
        liveUrl = value
        liveRevision++
    }

    fun saveLiveUa(context: Context, ua: String) {
        val value = ua.trim()
        prefs(context).edit().putString(K_LIVE_UA, value).apply()
        liveUa = value
        liveRevision++
    }

    fun saveLive(context: Context, url: String, ua: String) {
        val cleanUrl = url.trim()
        val cleanUa = ua.trim()
        prefs(context).edit()
            .putString(K_LIVE_URL, cleanUrl)
            .putString(K_LIVE_UA, cleanUa)
            .apply()
        liveUrl = cleanUrl
        liveUa = cleanUa
        liveRevision++
    }

    fun upsertCustomLive(context: Context, name: String, url: String, userAgent: String = "") {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val cleanName = name.trim().ifBlank { defaultLiveName(cleanUrl) }
        val cleanUa = userAgent.trim()
        val entry = CustomLiveSource(cleanName, cleanUrl, cleanUa)
        val idx = customLiveSources.indexOfFirst { it.url == cleanUrl }
        val next = if (idx >= 0) {
            customLiveSources.toMutableList().apply { set(idx, entry) }
        } else {
            customLiveSources + entry
        }
        prefs(context).edit().putString(K_CUSTOM_LIVES, serializeCustomLives(next)).apply()
        customLiveSources = next
        liveRevision++
    }

    fun removeCustomLive(context: Context, url: String) {
        val next = customLiveSources.filterNot { it.url == url }
        prefs(context).edit().putString(K_CUSTOM_LIVES, serializeCustomLives(next)).apply()
        customLiveSources = next
        liveRevision++
    }

    fun setIncludeSubLives(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(K_INCLUDE_SUB_LIVES, enabled).apply()
        includeSubLives = enabled
        liveRevision++
    }

    private fun defaultLiveName(url: String): String {
        val host = url.substringAfter("://", url).substringBefore('/').substringBefore('|').trim()
        return if (host.isNotBlank()) "自定义 · $host" else "自定义直播源"
    }

    internal fun serializeCustomLives(list: List<CustomLiveSource>): String {
        val arr = JSONArray()
        list.forEach { item ->
            arr.put(
                JSONObject()
                    .put("name", item.name)
                    .put("url", item.url)
                    .put("ua", item.userAgent)
            )
        }
        return arr.toString()
    }

    internal fun deserializeCustomLives(raw: String): List<CustomLiveSource> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = obj.optString("url").trim()
                if (url.isBlank()) return@mapNotNull null
                val name = obj.optString("name").trim().ifBlank { defaultLiveName(url) }
                val ua = obj.optString("ua").trim()
                CustomLiveSource(name = name, url = url, userAgent = ua)
            }
        }.getOrDefault(emptyList())
    }

    fun saveSpiderJar(context: Context, url: String) {
        val value = url.trim()
        prefs(context).edit().putString(K_SPIDER_JAR, value).apply()
        spiderJar = value
    }

    fun saveEpgUrl(context: Context, url: String) {
        val value = url.trim()
        prefs(context).edit().putString(K_EPG_URL, value).apply()
        epgUrl = value
    }

    fun saveExtensionUrl(context: Context, url: String) {
        val value = url.trim()
        prefs(context).edit().putString(K_EXTENSION_URL, value).apply()
        extensionUrl = value
    }

    fun saveParse(context: Context, url: String, type: Int, enabled: Boolean) {
        val value = url.trim()
        prefs(context).edit()
            .putString(K_PARSE_URL, value)
            .putInt(K_PARSE_TYPE, type)
            .putBoolean(K_PARSE_ENABLED, enabled)
            .apply()
        parseUrl = value
        parseType = type
        parseEnabled = enabled
    }

    fun setParseEnabled(context: Context, enabled: Boolean) =
        saveParse(context, parseUrl, parseType, enabled)

    fun setParseType(context: Context, type: Int) =
        saveParse(context, parseUrl, type, parseEnabled)

    fun saveDoubanUrl(context: Context, url: String) {
        val value = url.trim()
        prefs(context).edit().putString(K_DOUBAN_URL, value).apply()
        doubanUrl = value
    }

    /** 每个插件地址一个 provider，UI 按 key 区分。 */
    fun stremioProviders(): List<StremioProvider> = stremioAddons.map { StremioProvider(it) }
}
