package com.aiotvlauncher.data.tvbox

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.gate.HiddenGate
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeBindings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * 订阅源的唯一状态源。
 *
 * ## 5.3 起支持「多仓多源」
 *
 * 以前只有一个订阅地址：加第二条 = **覆盖**第一条，用户辛苦攒的站点全丢。
 * 现在是一个**订阅列表**，每条各自缓存自己的配置原文，[config] 是它们的合并结果：
 *
 * ```
 * subs = [ A.json, B.json, C.json ]        // 各自落盘 tvbox_sub_<hash>.json
 * config = merge(A, B, C)                  // 站点按 key 去重、解析按 name 去重
 * ```
 *
 * 合并而不是替换，才能同时用「主仓 + 备用仓」「影视仓 + 短剧仓」这种组合；
 * 想回到干净状态用 [useBuiltin]（清空所有订阅，回到内置的 5 个采集站）。
 *
 * 去重键：站点用 `key`（TVBox 配置里本来就要求唯一），解析用 `name`，
 * 直播源用 `name+url`。同一个 key 出现在多个订阅里时**先加的优先**，
 * 这样用户后加的"补充仓"不会把主仓里同名但更完整的站点顶掉。
 */
object TvBoxStore {

    private const val PREF = "tvbox"
    private const val KEY_URL = "config_url"          // 旧版单订阅，仅用于迁移
    private const val KEY_SUBS = "subs_json"          // 新版：订阅列表
    private const val CACHE_FILE = "tvbox_config.json" // 旧版单订阅缓存，仅用于迁移

    /** 空壳状态（未解锁且没有订阅）时展示的来源标签。 */
    const val EMPTY_LABEL = "未添加订阅"

    /** 一条订阅。`file` 是它在 filesDir 下的缓存文件名。 */
    data class Sub(
        val url: String,
        val label: String,
        val file: String,
        /** 最近一次解析出的站点数（0 表示还没成功拉过）。 */
        val sites: Int = 0,
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null && sites > 0
    }

    var config by mutableStateOf<TvBoxConfig?>(null)
        private set

    /**
     * 配置变化的唯一出口：UI 状态与 TVBox 运行时上下文一起更新。
     *
     * 5.7.4 起 spider / QuickJS / type 4 JS / 播放头 / 反爬都从同一个上下文读配置，
     * 订阅增删、刷新、切回内置源后必须让它同步，否则脚本读到的还是上一份配置。
     * 同步失败只记日志，不影响订阅流程本身。
     */
    private fun applyConfig(next: TvBoxConfig?) {
        config = next
        runCatching { TvBoxRuntimeBindings.syncFromStore() }
            .onFailure { com.aiotvlauncher.data.diag.LogFacade.w("TvBoxStore", "运行时上下文同步失败：${it.message}") }
    }

    /** 兼容旧代码：所有订阅地址用「 · 」连起来，仅用于展示。 */
    var sourceUrl by mutableStateOf("")
        private set

    /**
     * 第一个订阅的地址：相对路径（spider / js / epg 这类）要基于它解析。
     * 多订阅时取第一条 —— 它们是"能据此定位同目录资源"的仓，取哪个都合理，取第一个最可预期。
     */
    val baseUrl: String get() = subs.firstOrNull()?.url.orEmpty()

    /** 多订阅列表（空 = 用的是内置源）。 */
    var subs by mutableStateOf<List<Sub>>(emptyList())
        private set

    /**
     * 当前有没有可展示的源（订阅 or 解锁后的内置源）。
     *
     * 「空壳」的定义是**未解锁且没有订阅**，不是 [subs] 为空：
     * 解锁时 [useBuiltin] 会把 subs 清空以切到内置源（订阅列表为空、内置站点满的），
     * 用 `subs.isEmpty()` 判空会让「分类」入口和分类页在解锁后一起消失。
     */
    val hasSources: Boolean
        get() = subs.isNotEmpty() || HiddenGate.unlocked || config?.sites?.isNotEmpty() == true

    var loading by mutableStateOf(false)
        private set

    /**
     * 「首页海报墙 / 搜索 / 找片源」实际使用的可直连站点。
     *
     * ## 规则（5.7.7 起）
     * 1. **订阅优先**：用户填了订阅，先用订阅里的可直连站。
     * 2. **限量**：订阅里塞几百个站时，全量并发会把首页和搜索拖死，而其中绝大多数是
     *    需要 jar 的 type 1/3 站点（根本不参与直连）。这里只取前 [MAX_PLAY_SITES] 个。
     * 3. **内置采集站只在解锁高级模式后兜底**：以前这一行是无条件的
     *    `own + BuiltinSources.sites`，于是**没订阅、没解锁**的机器照样能搜片、
     *    能选线路、能播 —— 高级开关形同虚设（用户实测就是这个）。
     *    现在内置站跟着 [HiddenGate.unlocked] 走；用户自己加的订阅不受限制。
     * 4. 去重按 `key` + 规范化后的 `api`：用户把内置源原样加进订阅时，同一个接口
     *    不会被查两遍，播放线路里也不会出现两条一模一样的来源。
     */
    val playSites: List<TvBoxSite>
        get() {
            val own = config?.directSites.orEmpty().take(MAX_PLAY_SITES)
            // 兜底的 5 个公开采集站属于「高级功能」的一部分：未解锁时不能绕过门控
            val base = own + if (HiddenGate.unlocked) BuiltinSources.sites else emptyList()
            if (base.size <= 1) return base
            val seenKey = HashSet<String>()
            val seenApi = HashSet<String>()
            return base.filter { site ->
                val api = site.api.trim().trimEnd('/').lowercase()
                if (!seenKey.add(site.key)) return@filter false
                api.isEmpty() || seenApi.add(api)
            }
        }

    var error by mutableStateOf<String?>(null)
        private set

    private var inited = false
    private var appCtx: Context? = null

    suspend fun init(context: Context) {
        if (inited) return
        inited = true
        appCtx = context.applicationContext
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

        // 1) 读订阅列表；没有就尝试从旧版单订阅迁移
        val list = readSubs(prefs)
        if (list.isEmpty()) {
            val legacy = prefs.getString(KEY_URL, "").orEmpty().trim()
            if (legacy.isNotBlank()) {
                val f = File(context.filesDir, CACHE_FILE)
                val sub = Sub(legacy, labelOf(legacy), fileNameFor(legacy))
                if (f.exists()) runCatching { f.copyTo(File(context.filesDir, sub.file), overwrite = true) }
                subs = listOf(sub)
                writeSubs(prefs, subs)
                prefs.edit().remove(KEY_URL).apply()
            }
        } else {
            subs = list
        }

        // 2) 冷启动直接用缓存合并，不打网络
        val loaded = cachedConfigs(context)
        if (loaded.isNotEmpty()) {
            applyConfig(merge(loaded))
        } else if (subs.isEmpty()) {
            // 未解锁 = 空壳：不装内置站，用户自己填订阅才有内容
            applyConfig(builtinOrEmpty())
        }
        sourceUrl = if (subs.isEmpty()) if (HiddenGate.unlocked) BuiltinSources.LABEL else EMPTY_LABEL
        else subs.joinToString(" · ") { it.label }
        updateError()
    }

    /** 未解锁时返回 null（空壳），避免各处再各自判断一遍。 */
    private fun builtinOrEmpty(): TvBoxConfig? =
        if (HiddenGate.unlocked) BuiltinSources.config() else null

    /** 切回内置源（清空所有订阅）。未解锁时回到空壳。 */
    fun useBuiltin(context: Context) {
        subs.forEach { runCatching { File(context.filesDir, it.file).delete() } }
        File(context.filesDir, CACHE_FILE).delete()
        subs = emptyList()
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().remove(KEY_SUBS).remove(KEY_URL).apply()
        applyConfig(builtinOrEmpty())
        sourceUrl = if (HiddenGate.unlocked) BuiltinSources.LABEL else EMPTY_LABEL
        error = null
    }

    /**
     * **追加**一条订阅：拉取 → 解析 → 落盘 → 与已有订阅合并。
     *
     * 与旧版 `subscribe()` 的关键区别：不再替换列表，也**不会**因为新地址拉取失败
     * 而把老订阅丢掉（失败只把错误挂在这条新订阅上，方便用户看到哪条坏了）。
     */
    suspend fun addSubscription(context: Context, url: String): Boolean {
        val target = url.trim()
        if (target.isBlank()) {
            error = "地址不能为空"
            return false
        }
        if (subs.any { it.url == target }) {
            error = "这个地址已经在订阅列表里了"
            return false
        }
        loading = true
        error = null
        val sub = Sub(target, labelOf(target), fileNameFor(target))
        return try {
            val text = withContext(Dispatchers.IO) { fetchSubText(target) }
            val parsed = TvBoxConfigParser.parse(text)
            withContext(Dispatchers.IO) { File(context.filesDir, sub.file).writeText(text) }
            subs = subs + sub.copy(sites = parsed.sites.size, error = null)
            writeSubs(context.getSharedPreferences(PREF, Context.MODE_PRIVATE), subs)
            applyConfig(merge(cachedConfigs(context)))
            sourceUrl = subs.joinToString(" · ") { it.label }
            true
        } catch (e: Exception) {
            val msg = subErrorMessage(target, e)
            subs = subs + sub.copy(sites = 0, error = msg)
            writeSubs(context.getSharedPreferences(PREF, Context.MODE_PRIVATE), subs)
            error = msg
            applyConfig(merge(cachedConfigs(context)))
            false
        } finally {
            loading = false
        }
    }

    /**
     * 把 `HTTP 404` 这种只有状态码的报错，翻译成能直接照着做的说明。
     *
     * 订阅地址最常见的三类失败：
     *  - 404：地址失效，或者贴的是站点首页而不是配置文件的完整路径
     *    （`https://xxx.kstore.space/` 这种，kstore 的配置要指到具体的 .json）；
     *  - 403：站点加了防盗链 / 需要登录 / Cloudflare 拦截；
     *  - 200 但不是 JSON：常见于地址被重定向到登录页或广告页，解析阶段才会失败。
     */
    private fun subErrorMessage(url: String, e: Exception): String {
        val raw = e.message.orEmpty().trim()
        val code = Regex("""HTTP\s+(\d{3})""").find(raw)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val path = runCatching { java.net.URI(url).path.orEmpty() }.getOrDefault("")
        val looksRoot = path.isEmpty() || path == "/"
        return when {
            code == 404 && looksRoot ->
                "地址不存在（404）：这个地址是站点首页，不是配置文件。" +
                    "订阅需要填到具体的 .json 文件，例如 https://xxx.kstore.space/xxx.json"
            code == 404 ->
                "地址不存在（404）：配置文件可能已被删除或改名，先用浏览器打开确认能下到内容"
            code == 403 ->
                "被站点拒绝（403）：多数是防盗链、需要登录，或 Cloudflare 拦截了非浏览器请求"
            code == 401 -> "需要登录（401）：这个地址不是公开的订阅"
            code != null && code >= 500 ->
                "站点服务器出错（$code）：稍后再试，或换一个订阅地址"
            code != null -> "请求失败（HTTP $code）"
            raw.contains("timeout", true) || raw.contains("timed out", true) ->
                "请求超时：网络到不了这个站点，可在设置里配代理后重试"
            raw.contains("Unable to resolve host", true) ->
                "域名解析失败：地址拼错了，或者这个域名已经失效"
            raw.contains("JSON", true) || raw.contains("Expected", true) ->
                "内容不是有效的 JSON 配置：地址可能被重定向到了网页"
            else -> raw.ifBlank { "订阅加载失败" }
        }
    }

    /** 删除一条订阅并重新合并；删光了自动回到内置源。 */
    fun removeSubscription(context: Context, url: String) {
        val target = subs.firstOrNull { it.url == url } ?: return
        runCatching { File(context.filesDir, target.file).delete() }
        subs = subs.filterNot { it.url == url }
        writeSubs(context.getSharedPreferences(PREF, Context.MODE_PRIVATE), subs)
        if (subs.isEmpty()) {
            applyConfig(builtinOrEmpty())
            sourceUrl = if (HiddenGate.unlocked) BuiltinSources.LABEL else EMPTY_LABEL
        } else {
            applyConfig(merge(cachedConfigs(context)))
            sourceUrl = subs.joinToString(" · ") { it.label }
        }
        error = null
    }

    /** 重新拉取全部订阅（保留列表，逐条更新）。 */
    suspend fun refreshAll(context: Context): Boolean {
        if (subs.isEmpty()) return false
        loading = true
        error = null
        var anyOk = false
        val updated = ArrayList<Sub>()
        for (sub in subs) {
            val result = runCatching {
                val text = withContext(Dispatchers.IO) { fetchSubText(sub.url) }
                val parsed = TvBoxConfigParser.parse(text)
                withContext(Dispatchers.IO) { File(context.filesDir, sub.file).writeText(text) }
                sub.copy(sites = parsed.sites.size, error = null)
            }.getOrElse { sub.copy(error = subErrorMessage(sub.url, (it as? Exception) ?: Exception(it.message, it))) }
            if (result.error == null) anyOk = true
            updated += result
        }
        subs = updated
        writeSubs(context.getSharedPreferences(PREF, Context.MODE_PRIVATE), subs)
        applyConfig(merge(cachedConfigs(context)))
        loading = false
        if (!anyOk) error = "所有订阅都刷新失败"
        return anyOk
    }

    /**
     * 拉取订阅文本：对 GitHub / raw.githubusercontent.com 链接在直连失败时自动回退国内加速镜像，
     * 避免国内网络下 GitHub 社区仓直接报拉取失败。
     */
    private suspend fun fetchSubText(url: String): String {
        val isGithub = url.startsWith("https://raw.githubusercontent.com/", true) ||
            url.startsWith("https://github.com/", true)
        if (!isGithub) return Http.getText(url)
        val candidates = listOf(
            url,
            "https://gh-proxy.com/$url",
            "https://ghfast.top/$url",
        )
        var lastErr: Throwable? = null
        for (u in candidates) {
            try {
                val text = Http.getText(u)
                if (text.isNotBlank()) return text
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("GitHub 订阅拉取失败")
    }

    /** 兼容旧调用点：等价于「刷新全部订阅」。 */
    suspend fun refresh(context: Context): Boolean = refreshAll(context)

    fun clear(context: Context) = useBuiltin(context)

    // ───────────────────────── 合并 ─────────────────────────

    private fun cachedConfigs(context: Context): List<TvBoxConfig> = subs.mapNotNull { sub ->
        val f = File(context.filesDir, sub.file)
        if (!f.exists()) return@mapNotNull null
        // 每条配置都记住自己来自哪条订阅：spider 等相对路径必须按它解析，
        // 不能笼统用「第一条订阅」的主机（多订阅时经常对不上）。
        runCatching { TvBoxConfigParser.parse(f.readText()).copy(spiderBaseUrl = sub.url) }.getOrNull()
    }

    /**
     * 所有订阅里声明的 spider.jar（含各自 baseUrl），供运行时自动加载逐个尝试。
     *
     * [merge] 只保留「第一个非空 spider」，多仓订阅里其它仓的 jar 会丢失；
     * 于是几百个 jar 站点里只有少数能对上已加载的类。这里直接从每条订阅的缓存
     * 配置里把声明都捞出来，去重后交给 [com.aiotvlauncher.data.spider.SpiderHub]。
     */
    fun allSpiderJars(): List<Pair<String, String?>> {
        val ctx = appCtx ?: return emptyList()
        val out = ArrayList<Pair<String, String?>>()
        val seen = HashSet<String>()
        fun add(raw: String?, base: String?) {
            val v = raw?.trim().orEmpty()
                .substringBefore(";md5;").substringBefore(";MD5;").trim()
            if (v.isNotBlank() && seen.add(v)) out += v to base
        }
        cachedConfigs(ctx).forEach { cfg ->
            add(cfg.spider, cfg.spiderBaseUrl)
            cfg.sites.forEach { site -> if (!site.jar.isNullOrBlank()) add(site.jar, cfg.spiderBaseUrl) }
        }
        // 上限 8：单条订阅里 5 个不同的站点 jar + 全局 spider 很常见，压到 6 会漏掉尾部
        return out.take(8)
    }

    /**
     * 把多份配置合成一份。
     *
     * 去重键选得保守一点：站点 `key`、解析 `name`、直播 `name+url`。
     * 单值字段（spider / epg / js / ext / douban / wallpaper / logo）取**第一个非空**，
     * 因为它们是"运行时怎么跑"的全局设置，后加的仓不该篡改主仓的运行时。
     */
    private fun merge(list: List<TvBoxConfig>): TvBoxConfig? {
        if (list.isEmpty()) return null
        if (list.size == 1) return list[0]
        val sites = LinkedHashMap<String, TvBoxSite>()
        val parses = LinkedHashMap<String, TvBoxParse>()
        val lives = LinkedHashMap<String, TvBoxLive>()
        val flags = LinkedHashSet<String>()
        val ads = LinkedHashSet<String>()
        for (c in list) {
            c.sites.forEach { sites.putIfAbsent(it.key, it) }
            c.parses.forEach { parses.putIfAbsent(it.name, it) }
            c.lives.forEach { lives.putIfAbsent(it.name + "|" + it.url, it) }
            flags += c.flags
            ads += c.ads
        }
        // spider 与它的来源地址必须成对取：否则「第二条订阅带的相对 spider」
        // 会被 baseUrl 解析到第一条订阅的主机上。
        val spiderOwner = list.firstOrNull { !it.spider.isNullOrBlank() }
        return TvBoxConfig(
            spider = spiderOwner?.spider?.takeIf { it.isNotBlank() },
            spiderBaseUrl = spiderOwner?.spiderBaseUrl,
            wallpaper = list.firstNotNullOfOrNull { it.wallpaper?.takeIf { s -> s.isNotBlank() } },
            logo = list.firstNotNullOfOrNull { it.logo?.takeIf { s -> s.isNotBlank() } },
            sites = sites.values.toList(),
            parses = parses.values.toList(),
            lives = lives.values.toList(),
            flags = flags.toList(),
            ads = ads.toList(),
            epg = list.firstNotNullOfOrNull { it.epg?.takeIf { s -> s.isNotBlank() } },
            douban = list.firstNotNullOfOrNull { it.douban?.takeIf { s -> s.isNotBlank() } },
            js = list.firstNotNullOfOrNull { it.js?.takeIf { s -> s.isNotBlank() } },
            ext = list.firstNotNullOfOrNull { it.ext?.takeIf { s -> s.isNotBlank() } },
        )
    }

    private fun updateError() {
        error = subs.firstOrNull { it.error != null }?.error
    }

    // ───────────────────────── 持久化 ─────────────────────────

    private fun readSubs(prefs: SharedPreferences): List<Sub> {
        val raw = prefs.getString(KEY_SUBS, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Sub(
                    url = url,
                    label = o.optString("label").ifBlank { labelOf(url) },
                    file = o.optString("file").ifBlank { fileNameFor(url) },
                    sites = o.optInt("sites", 0),
                    error = o.optString("error").takeIf { it.isNotBlank() },
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeSubs(prefs: SharedPreferences, list: List<Sub>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(
                JSONObject()
                    .put("url", s.url)
                    .put("label", s.label)
                    .put("file", s.file)
                    .put("sites", s.sites)
                    .put("error", s.error ?: ""),
            )
        }
        prefs.edit().putString(KEY_SUBS, arr.toString()).apply()
    }

    /** 订阅名：优先取地址里最后一段有意义的文件名。 */
    private fun labelOf(url: String): String {
        val tail = url.substringAfterLast('/').substringBefore('?').substringBefore('#')
        val name = tail.takeIf { it.isNotBlank() && it.length > 2 } ?: url.substringAfter("://").substringBefore('/')
        return name.take(28)
    }

    /** 每条订阅一个固定文件名：用地址哈希，避免不同订阅互相覆盖。 */
    private fun fileNameFor(url: String): String {
        val h = abs(url.hashCode()).toString(16)
        return "tvbox_sub_$h.json"
    }
}

/** 参与首页/搜索/找源的用户订阅直连站上限（内置采集站不占这个名额）。 */
private const val MAX_PLAY_SITES = 12
