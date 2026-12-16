package com.aiotvlauncher.data.music

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.providers.MusicSource
import org.json.JSONArray
import org.json.JSONObject

/**
 * 音乐源协议。
 *
 * 参考 lx-music（洛雪音乐）的「音乐源 = 一组 search / url / lyric 接口」模型，
 * 但把它压成**声明式配置**而不是 JS 脚本：
 *
 * - [BILI]      B 站音频（内置首选，直取 DASH 高音质音轨与 MP4 兜底，带防盗链 Referer）
 * - [NETEASE]   网易云官方接口直连（免 key，VIP 曲目自动回退洛雪脚本 / B 站音频）
 * - [LX_SCRIPT] 洛雪（LX-Music v2）JS 音源脚本（随包内置 pdone / xzh767 双仓安全音源及自定义 `.js`）
 * - [LX]        洛雪在线 API 标准：`/search?keywords=&page=&limit=`、`/song/url?id=`、`/lyric?id=`
 * - [GD]        GD Studio 风格：`api.php?types=search|url|pic|lyric|playlist&source=`
 */
enum class MusicSourceKind(val label: String) {
    KUWO("酷我曲库"),
    BILI("B站音频"),
    NETEASE("网易云直连"),
    LX_SCRIPT("洛雪脚本"),
    LX("洛雪 API"),
    GD("GD Studio"),
    ;
}

/** 音质档位：只对支持 br 参数的源有效。 */
enum class MusicQuality(val label: String, val br: Int) {
    STANDARD("标准 128K", 128),
    HIGH("较高 192K", 192),
    EXCELLENT("极高 320K", 320),
}

/**
 * 一条音乐源配置。
 *
 * [key] 是稳定主键（内置源写死，自定义源用 "u_" + 时间戳），改名字不会丢数据。
 * [enabled] 只是"在列表里显示"，真正播放用 [MusicSourceStore.activeKey]。
 */
data class MusicSourceDef(
    val key: String,
    val name: String,
    val kind: MusicSourceKind,
    val url: String,
    /** GD 风格的 `source=` 上游：netease / tencent / kugou / kuwo / migu。 */
    val upstream: String = "netease",
    /** 内置源不可删除，只能停用——删掉之后用户没有任何可用源，页面会变成死的。 */
    val builtin: Boolean = false,
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("name", name)
        put("kind", kind.name)
        put("url", url)
        put("upstream", upstream)
        put("builtin", builtin)
        put("enabled", enabled)
    }

    /** 地址合法性的最低门槛：非空且是 http(s) 或内置 asset://。 */
    val urlOk: Boolean
        get() = url.startsWith("http://", true) ||
            url.startsWith("https://", true) ||
            url.startsWith("asset://", true)

    companion object {
        fun fromJson(o: JSONObject): MusicSourceDef? {
            val key = o.optString("key").trim()
            val url = o.optString("url").trim()
            if (key.isBlank()) return null
            val kind = runCatching {
                MusicSourceKind.valueOf(o.optString("kind", MusicSourceKind.LX.name))
            }.getOrDefault(MusicSourceKind.LX)
            return MusicSourceDef(
                key = key,
                name = o.optString("name").trim().ifBlank { key },
                kind = kind,
                url = url,
                upstream = o.optString("upstream", "netease").ifBlank { "netease" },
                builtin = o.optBoolean("builtin", false),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }
}

/** 榜单 / 歌单入口。内置源给固定几张榜，自定义源不提供（返回空）。 */
data class MusicChart(
    val id: String,
    val title: String,
    val subtitle: String,
    val cover: String? = null,
)

/**
 * 音乐源仓库：保存用户添加的源、当前选中的源，并负责内置源的兜底。
 *
 * ## 重装不丢
 * 内置源在每次 [init] 时按 [builtins] 补齐——即使用户把配置写坏、或升级时字段变了，
 * 至少还有两条能用的源。自定义源存在 SharedPreferences，重装会丢；
 * 界面上给「复制为文本」，需要长期保留的用户可以自己存一份。
 */
object MusicSourceStore {

    private const val TAG = "MusicSourceStore"
    private const val PREF = "nexttv_music"
    private const val K_SOURCES = "sources"
    private const val K_ACTIVE = "active"
    private const val K_MIGRATED_BILI = "migrated_bili_default_v1"
    private const val K_MIGRATED_OLBYINE = "migrated_olbyine_v3"

    /** 开源空壳版仅内置 B 站音频，其余酷我/洛雪自定义 `.js` 音源由用户自行导入。 */
    val coreBuiltins: List<MusicSourceDef> = listOf(
        MusicSourceDef(
            key = "builtin-bili",
            name = "B站音频",
            kind = MusicSourceKind.BILI,
            url = "https://api.bilibili.com",
            builtin = true,
            enabled = true,
        ),
    )

    /** 全部内置源（开源空壳版不随包内置任何第三方洛雪 `.js` 脚本）。 */
    val builtins: List<MusicSourceDef>
        get() = coreBuiltins + LxScriptCatalog.toSourceDefs()

    var defs by mutableStateOf(builtins)
        private set

    var activeKey by mutableStateOf("builtin-bili")
        private set

    /** 首次启动时跑一次连通性探测，结论给设置页显示。 */
    var lastProbe by mutableStateOf<String?>(null)

    private var app: Context? = null
    private var seq = 0L

    val active: MusicSourceDef
        get() = defs.firstOrNull { it.key == activeKey && it.enabled }
            ?: defs.firstOrNull { it.enabled }
            ?: builtins.first()

    fun init(context: Context) {
        app = context.applicationContext
        LxScriptCatalog.init(context)
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

        val parsed = runCatching {
            val raw = p.getString(K_SOURCES, null) ?: return@runCatching emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { MusicSourceDef.fromJson(it) }
            }
        }.getOrElse { emptyList() }

        // 内置源永远补齐：缺失的插到最前，已存在但字段被改坏（比如 url 空）的用出厂值覆盖。
        val merged = buildList {
            addAll(parsed.filter { it.builtin && builtins.none { b -> b.key == it.key } })
            builtins.forEach { b ->
                val saved = parsed.firstOrNull { it.key == b.key }
                add(if (saved == null || !saved.urlOk) b else saved)
            }
            addAll(parsed.filterNot { it.builtin })
        }.distinctBy { it.key }

        defs = merged
        var act = p.getString(K_ACTIVE, "").orEmpty()
        // 第三方公益 GD Studio 源经常 503，导致音乐 Tab 默认不可播：
        // 对旧版本仍停在 builtin-lx 的用户做一次平滑迁移到内置 B 站音频源。
        if (!p.getBoolean(K_MIGRATED_BILI, false)) {
            if (act.isBlank() || act == "builtin-lx") {
                act = "builtin-bili"
            }
            p.edit().putBoolean(K_MIGRATED_BILI, true).putString(K_ACTIVE, act).apply()
        }
        // Olbyine 音乐全量升级：优先保留用户自导洛雪脚本，未导入时保持内置 B 站音频
        if (!p.getBoolean(K_MIGRATED_OLBYINE, false)) {
            if (act.isBlank() || act == "builtin-lx") {
                act = merged.firstOrNull { it.enabled && it.kind == MusicSourceKind.LX_SCRIPT }?.key
                    ?: "builtin-bili"
            }
            p.edit().putBoolean(K_MIGRATED_OLBYINE, true).putString(K_ACTIVE, act).apply()
        }
        activeKey = act.takeIf { k -> merged.any { it.key == k && it.enabled } }
            ?: merged.firstOrNull { it.enabled }?.key
            ?: builtins.first().key
    }

    fun byKey(key: String): MusicSourceDef? = defs.firstOrNull { it.key == key }

    fun kuwoSource(): MusicSource = source(
        defs.firstOrNull { it.kind == MusicSourceKind.KUWO }
            ?: MusicSourceDef(
                key = KuwoMusicEngine.SOURCE_KEY,
                name = "酷我音乐",
                kind = MusicSourceKind.KUWO,
                url = "http://www.kuwo.cn",
                builtin = true,
                enabled = true,
            )
    )

    fun biliSource(): MusicSource = source(defs.firstOrNull { it.kind == MusicSourceKind.BILI } ?: builtins.last())

    fun neteaseSource(): MusicSource = source(
        defs.firstOrNull { it.kind == MusicSourceKind.NETEASE }
            ?: MusicSourceDef(
                key = "builtin-netease",
                name = "网易云歌词",
                kind = MusicSourceKind.NETEASE,
                url = "https://music.163.com",
                builtin = false,
                enabled = false,
            )
    )

    fun recommendedLxSources(limit: Int = 2): List<MusicSource> = defs
        .filter {
            it.enabled && it.kind == MusicSourceKind.LX_SCRIPT &&
                (!it.builtin || LxScriptCatalog.isRecommendedKey(it.key))
        }
        .take(limit)
        .map { source(it) }

    /** 当前选中源对应的实现。 */
    fun source(def: MusicSourceDef = active): MusicSource = when (def.kind) {
        MusicSourceKind.KUWO -> KuwoMusicSource(def)
        MusicSourceKind.BILI -> BiliMusicSource(def)
        MusicSourceKind.NETEASE -> NeteaseMusicSource(def)
        MusicSourceKind.LX_SCRIPT -> LxScriptMusicSource(def)
        MusicSourceKind.GD, MusicSourceKind.LX -> LxMusicSource(def)
    }

    // ───────────────────── 变更 ─────────────────────

    /**
     * 新增自定义源。
     * @return 新源的 key；参数不合法返回 null。
     */
    fun add(name: String, url: String, upstream: String = "netease"): String? {
        val cleanUrl = url.trim().trimEnd('/')
        if (cleanUrl.isBlank()) return null
        val def = MusicSourceDef(
            key = "u_${System.currentTimeMillis()}_${seq++}",
            name = name.trim().ifBlank { "自定义源" },
            kind = detectKind(cleanUrl),
            url = cleanUrl,
            upstream = upstream.ifBlank { "netease" },
            builtin = false,
            enabled = true,
        )
        defs = defs + def
        persist()
        return def.key
    }

    fun update(key: String, name: String, url: String, upstream: String) {
        defs = defs.map { d ->
            if (d.key != key) d
            else d.copy(
                name = name.trim().ifBlank { d.name },
                url = url.trim().trimEnd('/').ifBlank { d.url },
                kind = detectKind(url.trim()),
                upstream = upstream.ifBlank { d.upstream },
            )
        }
        persist()
    }

    /** 删除。内置源不删，只停用——否则页面上会连一个可用源都不剩。 */
    fun remove(key: String): Boolean {
        val target = defs.firstOrNull { it.key == key } ?: return false
        if (target.builtin) {
            toggle(key, false)
            return false
        }
        defs = defs.filterNot { it.key == key }
        if (activeKey == key) activeKey = defs.firstOrNull { it.enabled }?.key ?: builtins.first().key
        persist()
        return true
    }

    fun toggle(key: String, enabled: Boolean) {
        defs = defs.map { if (it.key == key) it.copy(enabled = enabled) else it }
        // 停用当前源时自动切到另一个可用源，避免「点播放没反应」
        if (!enabled && activeKey == key) {
            activeKey = defs.firstOrNull { it.enabled }?.key ?: builtins.first().key
        }
        persist()
    }

    fun setActive(key: String) {
        if (defs.none { it.key == key }) return
        if (defs.first { it.key == key }.enabled.not()) toggle(key, true)
        MusicSourceCooldown.clear(key)
        activeKey = key
        persist()
    }

    fun resetCustom() {
        defs = builtins
        activeKey = builtins.first().key
        persist()
    }

    /** `.js` → 洛雪脚本；`kuwo.cn` → 酷我曲库；`bilibili.com` → B 站音频；`api.php` → GD 风格；其余按洛雪标准。 */
    fun detectKind(url: String): MusicSourceKind = when {
        url.substringBefore('?').trim().endsWith(".js", true) -> MusicSourceKind.LX_SCRIPT
        url.contains("kuwo.cn", true) -> MusicSourceKind.KUWO
        url.contains("bilibili.com", true) -> MusicSourceKind.BILI
        url.contains("music.163.com", true) -> MusicSourceKind.NETEASE
        url.contains("api.php", true) -> MusicSourceKind.GD
        else -> MusicSourceKind.LX
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            val arr = JSONArray().apply { defs.forEach { put(it.toJson()) } }
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_SOURCES, arr.toString())
                .putString(K_ACTIVE, activeKey)
                .apply()
        }.onFailure { Log.w(TAG, "保存音乐源失败：${it.message}") }
    }
}
