package com.aiotvlauncher.data.drama

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.gate.HiddenGate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 站源注册表：管理「有哪些站源」和「当前用哪个」。
 *
 * ## 为什么改成注册表
 * 参考 guoapp 的做法：站源不是一个写死的枚举，而是可增删的条目列表
 * （它的 `native/core/provider_*.go` 每个文件一个站源，由 runtime 分派）。
 * 我们没条件为每个站点写一个原生 provider，但**结构上先对齐**——
 * 以后加新站源只是往列表里加一条实现 `DramaSource` 的条目，
 * UI 与播放链路一行都不用改。
 *
 * ## 数据结构
 * ```
 * sources  = [红果(内置), 自定义A, 自定义B, ...]   // 用户可增删
 * activeId = "ohg" | "custom:<id>"                // 当前站源
 * ```
 * 内置源不可删除；自定义源可以配多套（不同地址/鉴权），随时切换。
 */
object DramaHub {

    private const val TAG = "DramaHub"
    private const val PREF = "nexttv_drama"
    private const val K_SOURCES = "sources_json"
    private const val K_ACTIVE = "active_id"
    private const val K_LEGACY_KIND = "source_kind"
    private const val K_LEGACY_CUSTOM = "custom_config_json"
    /** 被用户禁用的出厂预设 id，逗号分隔。禁用后 ensureDefaults 不再把它补回来。 */
    private const val K_DISABLED_PRESETS = "disabled_presets"

    const val BUILTIN_OHG = "ohg"

    /** 预设的黄果短剧站源 id（解锁后默认就在列表里）。 */
    const val PRESET_HUANGGUO = "preset:huangguo"

    /**
     * 「黄果（HGhub 线路）」站源 id。
     *
     * 与 [PRESET_HUANGGUO] **并存**：老源走 `api.huangju.net`，新源走 HGhub 的信封接口。
     * 用户明确要求「不影响现有黄果源，新增实现做成独立源」，所以这里是新增而非替换。
     */
    const val PRESET_HUANGGUO_EDGE = "preset:huangguo-edge"

    /** 黄剧（huangju.net）：目录分页 + 在线搜索。 */
    const val PRESET_HUANGJU = "preset:huangju"

    /** 黄豆（tideember.cc）：目录分页 + VIP 标记过滤。 */
    const val PRESET_HUANGDOU = "preset:huangdou"

    /** 蓝果（languo.ai）：标准 HLS，无需签名。 */
    const val PRESET_LANGUO = "preset:languo"

    /** 黄果 AI（huangguoai.com 多镜像）。 */
    const val PRESET_HUANGUO_AI = "preset:huangguo-ai"

    /** 黄果剧场（huangguoai.fit）。 */
    const val PRESET_HUANGUO_VIDEO = "preset:huangguo-video"

    /** 黄果旧版（/api/app/... AES 私有协议）。 */
    const val PRESET_HUANGUO_LEGACY = "preset:huangguo-legacy"

    /** `quange-lab-dist` 模块源 id 前缀（`quange:<moduleId>`）。 */
    const val QUANGE_PREFIX = "quange:"

    /** v6.3.6 起由 `quange-lab-dist` 22 套签名模块替换的旧失效预设 id。 */
    private val LEGACY_BROKEN_PRESET_IDS = setOf(
        PRESET_HUANGGUO,
        PRESET_HUANGGUO_EDGE,
        PRESET_HUANGJU,
        PRESET_HUANGDOU,
        PRESET_LANGUO,
        PRESET_HUANGUO_AI,
        PRESET_HUANGUO_VIDEO,
        PRESET_HUANGUO_LEGACY,
    )

    /** 一个站源条目。 */
    data class Entry(
        val id: String,
        val name: String,
        val kind: DramaSourceKind,
        val config: DramaConfig? = null,
    ) {
        val deletable: Boolean get() = id != BUILTIN_OHG
    }

    /**
     * 用户显式禁用的出厂预设。
     *
     * **声明顺序必须在 [sources] 之前**：`defaultSources()` 在 `sources` 初始化时
     * 就会读这份名单（过滤被禁用的出厂源）。放后面的话 Compose 的
     * `mutableStateOf` 委托还没建好，静态初始化直接 NPE → App 启动即崩。
     *
     * 之前「删除当前站源」对预设只是把条目从 `sources` 里拿掉，
     * 但 `init` / `onGateChanged` 会调 [ensureDefaults] 把缺的出厂源补齐，
     * 于是过一会儿（或下次启动）它又自己回来了。这里把「删除预设」升级成
     * 持久化禁用，补齐与可见性都尊重这份名单。
     */
    var disabledPresets by mutableStateOf<Set<String>>(emptySet())
        private set

    var sources by mutableStateOf(defaultSources())
        private set

    var activeId by mutableStateOf(BUILTIN_OHG)
        private set

    /**
     * 受「高级模式」门控的站源 id。
     *
     * 未解锁时这两条**等于不存在**：不显示、不能选、`sourceFor` 造不出实例，
     * 全局搜索也不会去问它们。用户要求「HGhub 默认无法使用和查看，解锁后才能看，
     * 行为与黄果一致」——只靠 [onGateChanged] 在写路径删条目是不够的
     * （持久化列表里若残留一条，`sourceFor` 照样能播出内容），所以读取时再拦一道。
     */
    /**
     * 受「高级模式」门控的站源：**除红果外全部**。
     *
     * 用户要求「把参考项目（guoapp）的站源加进短剧页 tab，除红果之外其他都要
     * 解锁高级模式才能查看」。所以这里不再维护固定 id 名单（原来只有两个黄果），
     * 而是把「红果 = 基础能力，永远可见」当成唯一例外：
     * 后续再加模板源、自定义源、苹果CMS 源，都会自动受门控，不会漏出一条。
     *
     * 注意：门控要在**读取时**拦（`visibleSources` / `sourceFor` 各拦一次），
     * 只靠写路径删条目不够 —— 持久化列表里若残留一条，`sourceFor` 照样能播出内容。
     */
    fun isGated(id: String): Boolean = id != BUILTIN_OHG && !HiddenGate.unlocked

    /**
     * 对外的站源列表（UI / 搜索都用它）。
     *
     * [sources] 是**持久化的事实**，这里再叠一层门控 —— 两处都拦，
     * 才能保证"解锁时装过、后来锁回去"的机器不会漏出一条还能播的入口。
     */
    val visibleSources: List<Entry>
        get() = sources.filterNot { isGated(it.id) }

    /** 当前站源。永远非 null：配置坏了也回落内置源。 */
    val active: Entry
        get() = visibleSources.firstOrNull { it.id == activeId }
            ?: visibleSources.firstOrNull()
            ?: defaultSources().firstOrNull { !isGated(it.id) }
            // 空壳状态下没有任何站源：给一个"占位"条目，UI 据此显示未启用，
            // 而不是抛异常或显示红果（那样就等于把内置源透出来了）。
            ?: Entry(id = "none", name = "未启用", kind = DramaSourceKind.CUSTOM)

    fun unavailableReason(): String? {
        val a = active
        return when {
            app == null -> "尚未初始化"
            (a.kind == DramaSourceKind.CUSTOM || a.kind == DramaSourceKind.MACCMS) &&
                a.config?.baseUrl.isNullOrBlank() ->
                "「${a.name}」还没填接口地址"
            else -> null
        }
    }

    @Volatile
    private var app: Context? = null

    @Volatile
    private var ohg: OpenHongguoSource? = null

    /** 自定义源实例缓存：同一条目复用，避免每次切源重建 OkHttp。 */
    private val customCache = HashMap<String, CustomDramaSource>()

    /** 苹果CMS 站点实例缓存。 */
    private val macCache = HashMap<String, MacCmsSource>()

    fun init(context: Context) {
        app = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        disabledPresets = p.getString(K_DISABLED_PRESETS, null).orEmpty()
            .split(',', '|')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()

        val raw = p.getString(K_SOURCES, null)
        if (raw.isNullOrBlank()) {
            // 迁移老版本：只有「一个自定义配置 + 一个 kind」
            val migrated = ArrayList(defaultSources())
            val legacy = p.getString(K_LEGACY_CUSTOM, null)
            if (!legacy.isNullOrBlank()) {
                runCatching {
                    val cfg = decodeConfig(JSONObject(legacy))
                    migrated.add(
                        Entry(
                            id = "custom:legacy",
                            name = cfg.name.ifBlank { "自定义接口" },
                            kind = DramaSourceKind.CUSTOM,
                            config = cfg,
                        )
                    )
                }.onFailure { Log.w(TAG, "迁移旧自定义配置失败：${it.message}") }
            }
            sources = migrated
            activeId = if (DramaSourceKind.of(p.getString(K_LEGACY_KIND, null)) == DramaSourceKind.CUSTOM) {
                migrated.firstOrNull { it.kind == DramaSourceKind.CUSTOM }?.id ?: BUILTIN_OHG
            } else BUILTIN_OHG
            persist()
        } else {
            sources = runCatching { decodeSources(raw) }.getOrElse {
                Log.w(TAG, "站源配置解析失败：${it.message}")
                defaultSources()
            }
            activeId = p.getString(K_ACTIVE, null) ?: BUILTIN_OHG
        }

        // 升级清理：把「模板但没填地址」的占位源从持久化列表里摘掉。
        // 只清 id 属于模板、且 baseUrl 仍为空的条目——用户自己填过地址的一律保留。
        run {
            val kept = sources.filterNot { e ->
                e.id in PLACEHOLDER_IDS && e.config?.baseUrl.isNullOrBlank()
            }
            if (kept.size != sources.size) {
                Log.i(TAG, "清理 ${sources.size - kept.size} 个未配置的占位站源")
                sources = kept
                if (sources.none { it.id == activeId }) {
                    activeId = sources.firstOrNull()?.id ?: BUILTIN_OHG
                }
                persist()
            }
        }

        // 升级修正：老「黄果短剧」预设把列表 slug 当 id，详情接口按 slug 尾部数字
        // 查到的是另一部剧。只迁移「仍是旧预设值」的条目，用户自己改过的一律保留。
        run {
            var changed = false
            val fixed = sources.map { e ->
                val c = e.config
                if (e.id == DramaSitePresets.huangguo.id && c != null &&
                    c.baseUrl == "https://api.huangju.net" &&
                    c.detailPath == "/dramas/{id}" && c.fields.id == "slug"
                ) {
                    changed = true
                    e.copy(
                        config = c.copy(
                            detailPath = "/dramas/yanyu-{id}",
                            episodePath = "/dramas/yanyu-{id}",
                            fields = c.fields.copy(id = "id"),
                        )
                    )
                } else e
            }
            if (changed) {
                sources = fixed
                customCache.remove(DramaSitePresets.huangguo.id)
                persist()
                Log.i(TAG, "已修正黄果短剧详情编号错配（改用列表 id 拼 yanyu- 路径）")
            }
        }

        // v6.3.6 升级迁移：把旧版失效非红果预设替换为 quange-lab-dist 22 套模块源，
        // 保留红果与用户手填的 custom:/mac: 自定义站源。
        run {
            val cleaned = sources.filterNot { it.id in LEGACY_BROKEN_PRESET_IDS }
            if (cleaned.size != sources.size) {
                Log.i(TAG, "已移除 ${sources.size - cleaned.size} 个旧失效预设，切换为 quange-lab-dist 模块源")
                sources = cleaned
                if (sources.none { it.id == activeId }) activeId = BUILTIN_OHG
                persist()
            }
        }

        // 已禁用的出厂源：老配置里可能还残留条目，先摘掉再补齐，
        // 否则升级后「禁用的黄果」又会冒出来一次。
        if (disabledPresets.isNotEmpty() && sources.any { it.id in disabledPresets }) {
            sources = sources.filterNot { it.id in disabledPresets }
            if (sources.none { it.id == activeId }) activeId = BUILTIN_OHG
            persist()
        }

        // 解锁状态决定出厂源：解锁补齐（红果 + 黄果），锁定收起。
        // 必须在 init 里做一次——否则「解锁时装上的站源」会一直留在持久化列表里，
        // 重新隐藏后短剧页照样能刷出内容。
        onGateChanged(context)
    }

    /**
     * 补齐出厂站源（红果 + 黄果短剧）。
     *
     * 两个场景会用到：
     * 1. 老版本升级：持久化列表里没有后来新增的预设；
     * 2. 运行期解锁：`init` 是在锁定时跑的，那时 sources 特意留空。
     */
    fun ensureDefaults(context: Context) {
        if (!HiddenGate.unlocked) return
        val missing = defaultSources().filter { d -> sources.none { it.id == d.id } }
        if (missing.isEmpty()) return
        sources = sources + missing
        if (sources.none { it.id == activeId }) activeId = sources.first().id
        persist()
    }

    /** 按当前站源造实例。 */
    fun source(): DramaSource? = sourceFor(active)

    /**
     * 按指定站源造实例。
     *
     * 从 [source] 抽出来是为了「全网搜索」：那个功能要同时问所有站源，
     * 不能只有 active 一个能造出实例。
     * 内置的红果是单例（[ohg]），自定义/苹果CMS 按 id 缓存，重复调用不会重复建连接池。
     */
    fun sourceFor(entry: Entry): DramaSource? {
        val ctx = app ?: return null
        // 门控：锁定状态下连实例都不给，杜绝"列表里没有、但还能从别处播"的漏口
        if (isGated(entry.id)) return null
        val a = entry
        return when (a.kind) {
            DramaSourceKind.OPEN_HONGGUO ->
                ohg ?: OpenHongguoSource(ctx).also { ohg = it }

            DramaSourceKind.MACCMS -> {
                val cfg = a.config ?: return null
                if (cfg.baseUrl.isBlank()) return null
                macCache.getOrPut(a.id) { MacCmsSource(cfg) }
            }

            DramaSourceKind.CUSTOM -> {
                val cfg = a.config ?: return null
                if (cfg.baseUrl.isBlank()) return null
                customCache.getOrPut(a.id) { CustomDramaSource(cfg) }
            }

            // 已淘汰的旧内置线路源（保留枚举兼容反序列化）
            DramaSourceKind.EDGE,
            DramaSourceKind.HUANGJU,
            DramaSourceKind.HUANGDOU,
            DramaSourceKind.LANGUO,
            DramaSourceKind.HUANGUO_AI,
            DramaSourceKind.HUANGUO_VIDEO,
            DramaSourceKind.HUANGUO_LEGACY,
            DramaSourceKind.QUANGE_JS -> null
        }
    }

    /**
     * 全网搜索：同时问所有站源，合并结果。
     *
     * 之前全局搜索只查 active 一个源 —— 用户配了「红果 + 黄豆 + 自定义」，
     * 搜索却只出红果的，其它站明明有同义词条却搜不到。
     *
     * 单源失败不影响其它源；每个源最多 [perSource] 条；结果按标题去重
     * （先命中的优先，即站源列表靠前的优先，因为那是用户排序过的偏好）。
     * 每条结果带 `sourceKey`，点进详情前要先 [setActive] 到那个源。
     *
     * ## 为什么要每源硬超时
     * 这条链路最坏情况不是「网络慢」，而是**重试叠乘**：
     * - 红果：`retryAttempts = 2`（SDK 内）+ 外层 `withRetry(attempts = 2)`，
     *   每次 20 秒 `guard`，最坏 3 × 20 = 60 秒；
     * - 黄果（HGhub 线路）：`edge()` 会按候选线路逐条试，每条 15 秒，
     *   最坏 4 × 15 = 60 秒，外加发布页 8 秒。
     * 而 `awaitAll()` 要等最慢的那个，于是「搜索短剧」这一块能卡一分钟以上。
     * 现在每源 10 秒到点就放弃（超时只标记、不影响其它源），
     * 并用 [onPartial] 把先回来的源立刻交给 UI，做到分阶段出结果。
     *
     * @param perSourceTimeoutMs 单个站源的硬超时，默认 10 秒。
     * @param onPartial 单源结果回调（**主线程**）；为 null 时只返回合并后的总表。
     */
    suspend fun searchAll(
        query: String,
        perSource: Int = 12,
        perSourceTimeoutMs: Long = 10_000L,
        onPartial: ((List<DramaSummary>) -> Unit)? = null,
    ): List<DramaSummary> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val list = visibleSources.mapNotNull { e -> sourceFor(e)?.let { e to it } }
        if (list.isEmpty()) return emptyList()
        // 按下标回填：既保留「站源列表顺序优先」的稳定排序，又不需要共享可变列表
        val slots = arrayOfNulls<List<DramaSummary>>(list.size)
        // supervisorScope：单源超时/异常只影响它自己这一格，不会连带取消其它源
        supervisorScope {
            val jobs = list.mapIndexed { index, (entry, src) ->
                async {
                    val hits = withTimeoutOrNull(perSourceTimeoutMs) {
                        runCatching {
                            src.search(q, 1).items.take(perSource).map { it.copy(sourceKey = entry.id) }
                        }.getOrElse {
                            com.aiotvlauncher.data.diag.LogFacade.d("DramaHub", "站源 ${entry.name} 搜索失败：${it.message}")
                            emptyList()
                        }
                    }
                    if (hits == null) {
                        com.aiotvlauncher.data.diag.LogFacade.d(
                            "DramaHub",
                            "站源 ${entry.name} 搜索超时（${perSourceTimeoutMs}ms），本轮跳过",
                        )
                        return@async
                    }
                    slots[index] = hits
                    if (hits.isNotEmpty() && onPartial != null) {
                        // Compose 状态只能在主线程写
                        withContext(Dispatchers.Main) { onPartial(hits) }
                    }
                }
            }
            jobs.forEach { it.join() }
        }
        return slots.filterNotNull().flatten().distinctBy { it.title + "|" + it.id }
    }

    // ───────────────────── 站源管理 ─────────────────────

    fun setActive(context: Context, id: String) {
        if (sources.none { it.id == id }) return
        if (isGated(id)) return
        activeId = id
        persist()
    }

    /** 新增站源，返回 id。kind 由 config 决定（自定义 / 苹果CMS）。 */
    fun addCustom(
        context: Context,
        name: String,
        config: DramaConfig,
        kind: DramaSourceKind = DramaSourceKind.CUSTOM,
    ): String {
        val id = (if (kind == DramaSourceKind.MACCMS) "mac:" else "custom:") +
            UUID.randomUUID().toString().take(8)
        val entry = Entry(
            id = id,
            name = name.ifBlank {
                val n = sources.count { it.kind == kind } + 1
                if (kind == DramaSourceKind.MACCMS) "苹果CMS 站点 $n" else "自定义站源 $n"
            },
            kind = kind,
            config = config,
        )
        sources = sources + entry
        activeId = id
        persist()
        return id
    }

    /**
     * 按模板新建一个站源。
     *
     * 模板只负责「预填名称、接口风格、默认接口路径」，
     * 域名一律留空让用户填——这些站的域名换得太勤，写死等于埋雷。
     */
    fun addFromPreset(context: Context, preset: DramaSitePreset): String {
        // 同名已存在时加序号，避免用户点了两次看到两条一样的
        val base = preset.name
        val taken = sources.map { it.name }.toSet()
        var name = base
        var n = 2
        while (name in taken) {
            name = "$base $n"
            n++
        }
        return addCustom(
            context = context,
            name = name,
            config = preset.config.copy(name = name),
            kind = preset.kind,
        )
    }

    fun updateCustom(context: Context, id: String, name: String, config: DramaConfig) {
        sources = sources.map {
            if (it.id == id) it.copy(name = name.ifBlank { it.name }, config = config) else it
        }
        customCache.remove(id)
        macCache.remove(id)
        persist()
    }

    fun removeCustom(context: Context, id: String) {
        val target = sources.firstOrNull { it.id == id } ?: return
        if (!target.deletable) return
        // 删出厂预设等价于「持久禁用」：只从 sources 摘掉的话，
        // ensureDefaults() 下次启动/解锁又会把它补回来（用户报的正是这个现象）。
        if (id.startsWith("preset:") || id.startsWith(QUANGE_PREFIX)) {
            setPresetDisabled(context, id, true)
            return
        }
        sources = sources.filterNot { it.id == id }
        customCache.remove(id)
        macCache.remove(id)
        if (activeId == id) activeId = sources.firstOrNull()?.id ?: BUILTIN_OHG
        persist()
    }

    /** 显式禁用 / 启用一个出厂预设。启用时立刻补齐回去。 */
    fun setPresetDisabled(context: Context, id: String, disabled: Boolean) {
        disabledPresets = if (disabled) disabledPresets + id else disabledPresets - id
        persistDisabled(context)
        if (disabled) {
            sources = sources.filterNot { it.id == id }
            customCache.remove(id)
            macCache.remove(id)
            if (activeId == id) activeId = sources.firstOrNull()?.id ?: BUILTIN_OHG
            persist()
        } else {
            ensureDefaults(context)
        }
        bumpRevision()
    }

    /** 一键恢复所有被禁用的出厂源（设置页给出口，避免禁用后没法回头）。 */
    fun restoreDisabledPresets(context: Context) {
        if (disabledPresets.isEmpty()) return
        disabledPresets = emptySet()
        persistDisabled(context)
        ensureDefaults(context)
        bumpRevision()
    }

    private fun persistDisabled(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_DISABLED_PRESETS, disabledPresets.sorted().joinToString(","))
            .apply()
    }

    fun trimIdleQuangeSources() = Unit

    fun reloadQuangeSources(context: Context) {
        bumpRevision()
    }

    /** 重新读取配置（设置页改完配置后让短剧页刷新）。 */
    fun bumpRevision() {
        revision += 1
    }

    /** 配置版本号：短剧页把它当 LaunchedEffect key，改完配置能自动重载。 */
    var revision by mutableStateOf(0)
        private set

    /** 设置页只跟本 Hub 打交道，不直接碰数据层的凭证实现。 */
    private fun ohgSource(): OpenHongguoSource? = app?.let { ctx ->
        ohg ?: OpenHongguoSource(ctx).also { ohg = it }
    }

    /**
     * 内置红果源（永不受高级模式门控）。
     *
     * 官网分类与账号云端卡片给出的都是官网 `series_id`，详情 / 分集 / 取流必须走内置
     * 红果源。若沿用当前 active 站源，用户切到黄果或自定义源后点这些卡片就会查错源，
     * 表现为「有海报但打不开详情」，还会误伤已验证的播放链路。
     */
    fun hongguo(): DramaSource? = ohgSource()

    fun credentialSummary(): String =
        ohgSource()?.credentials()?.summary() ?: "尚未初始化"

    /** 导入账号登录凭证（Cookie / sessionid）。格式不对返回 false。 */
    fun importCredential(raw: String): Boolean =
        ohgSource()?.credentials()?.saveAccount(raw) ?: false

    /** 严格模式：只认账号登录，设备会话不算授权。 */
    var strictAccountOnly: Boolean
        get() = ohgSource()?.credentials()?.requireAccountOnly ?: false
        set(value) { ohgSource()?.credentials()?.requireAccountOnly = value }

    /** 退出登录：清账号与设备会话凭证，不再自动注册匿名设备。 */
    suspend fun clearCredential(): Result<Unit> {
        val src = ohgSource() ?: return Result.failure(IllegalStateException("尚未初始化"))
        return src.clearCredential()
            .onFailure {
                ohg = null
                Log.w(TAG, "清除登录凭证失败，已丢弃红果源实例：${it.message}")
            }
            .onSuccess { bumpRevision() }
    }

    /** 复用同一个 ohg 实例取档案路径，避免每次 new 一个临时对象（路径已由 profileFile() 修正）。 */
    fun deviceProfilePath(): String? = app?.let { ctx ->
        val src = ohg ?: OpenHongguoSource(ctx).also { ohg = it }
        src.profileFile().absolutePath
    }

    // ───────────────────── 持久化 ─────────────────────

    /**
     * 出厂站源。
     *
     * **红果永远在**：它是短剧页的基础能力，不随「高级功能」解锁状态变化
     * （用户明确要求：未解锁时短剧的红果源也要正常显示、能刷能播）。
     *
     * 黄果短剧属于"额外的站源"，随解锁出现/收起。
     */
    /** 开源空壳版仅保留红果短剧（其余短剧站源由用户自行添加苹果CMS或自定义接口）。 */
    private fun defaultSources(): List<Entry> = listOf(
        Entry(id = BUILTIN_OHG, name = "红果", kind = DramaSourceKind.OPEN_HONGGUO)
    )

    /** 只有模板、没有地址的占位源 id（升级时用来清掉旧版本留下的死胶囊）。 */
    private val PLACEHOLDER_IDS: Set<String> by lazy {
        DramaSitePresets.extras.map { it.id }.toSet()
    }

    /**
     * 高级功能解锁状态变化时调用。
     *
     * - 解锁：补齐出厂站源（红果 + 黄果 + 参考项目的站源模板），见 [ensureDefaults]。
     * - 锁定：**不删除任何条目**，只保证红果在、`activeId` 合法。
     *
     * 为什么锁定不再删条目：5.7.61 起模板源带用户填的接口地址，
     * 删掉再解锁就把配置丢了。可见性由 [isGated] 在读取时拦（[visibleSources] 与
     * [sourceFor] 各拦一次），搜索走 [visibleSources]，所以不删也不会漏。
     */
    fun onGateChanged(context: Context) {
        if (HiddenGate.unlocked) {
            ensureDefaults(context)
            return
        }
        var changed = false
        if (sources.none { it.id == BUILTIN_OHG }) {
            sources = listOf(Entry(id = BUILTIN_OHG, name = "红果", kind = DramaSourceKind.OPEN_HONGGUO)) + sources
            changed = true
        }
        if (sources.none { it.id == activeId }) {
            activeId = BUILTIN_OHG
            changed = true
        }
        if (changed) persist()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_SOURCES, encodeSources(sources).toString())
                .putString(K_ACTIVE, activeId)
                .putString(K_DISABLED_PRESETS, disabledPresets.sorted().joinToString(","))
                .apply()
        }.onFailure { Log.w(TAG, "保存站源配置失败：${it.message}") }
        revision += 1
    }

    private fun encodeSources(list: List<Entry>): JSONArray = JSONArray().apply {
        list.forEach { e ->
            put(JSONObject().apply {
                put("id", e.id)
                put("name", e.name)
                put("kind", e.kind.name)
                e.config?.let { put("config", encodeConfig(it)) }
            })
        }
    }

    private fun decodeSources(raw: String): List<Entry> {
        val arr = JSONArray(raw)
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            out.add(
                Entry(
                    id = id,
                    name = o.optString("name").ifBlank { id },
                    kind = DramaSourceKind.of(o.optString("kind")),
                    config = o.optJSONObject("config")?.let { decodeConfig(it) },
                )
            )
        }
        if (out.none { it.id == BUILTIN_OHG }) out.addAll(defaultSources())
        return out
    }

    // ───────────────────── 配置 JSON ─────────────────────

    private fun encodeConfig(c: DramaConfig): JSONObject = JSONObject().apply {
        put("name", c.name)
        put("baseUrl", c.baseUrl)
        put("browsePath", c.browsePath)
        put("searchPath", c.searchPath)
        put("detailPath", c.detailPath)
        put("episodePath", c.episodePath)
        put("playPath", c.playPath)
        put("method", c.method)
        put("params", JSONObject(c.params as Map<*, *>))
        put("headers", JSONObject(c.headers as Map<*, *>))
        put("authType", c.authType.name)
        put("authHeaderName", c.authHeaderName)
        put("token", c.token)
        put("channelsRaw", c.channelsRaw)
        put("fields", JSONObject().apply {
            put("listPath", c.fields.listPath)
            put("id", c.fields.id)
            put("title", c.fields.title)
            put("cover", c.fields.cover)
            put("description", c.fields.description)
            put("episodeCount", c.fields.episodeCount)
            put("author", c.fields.author)
            put("category", c.fields.category)
            put("episodeListPath", c.fields.episodeListPath)
            put("episodeId", c.fields.episodeId)
            put("episodeTitle", c.fields.episodeTitle)
            put("episodeNumber", c.fields.episodeNumber)
            put("streamListPath", c.fields.streamListPath)
            put("streamUrl", c.fields.streamUrl)
            put("streamQuality", c.fields.streamQuality)
        })
    }

    private fun decodeConfig(o: JSONObject): DramaConfig {
        val f = o.optJSONObject("fields") ?: JSONObject()
        return DramaConfig(
            name = o.optString("name"),
            baseUrl = o.optString("baseUrl"),
            browsePath = o.optString("browsePath"),
            searchPath = o.optString("searchPath"),
            detailPath = o.optString("detailPath"),
            episodePath = o.optString("episodePath"),
            playPath = o.optString("playPath"),
            method = o.optString("method", "GET"),
            params = o.optJSONObject("params").toStringMap(),
            headers = o.optJSONObject("headers").toStringMap(),
            authType = DramaAuthType.of(o.optString("authType")),
            authHeaderName = o.optString("authHeaderName"),
            token = o.optString("token"),
            channelsRaw = o.optString("channelsRaw"),
            fields = DramaFieldMap(
                listPath = f.optString("listPath"),
                id = f.optString("id", "id"),
                title = f.optString("title", "title"),
                cover = f.optString("cover", "cover"),
                description = f.optString("description", "description"),
                episodeCount = f.optString("episodeCount", "episode_count"),
                author = f.optString("author", "author"),
                category = f.optString("category", "category"),
                episodeListPath = f.optString("episodeListPath"),
                episodeId = f.optString("episodeId", "id"),
                episodeTitle = f.optString("episodeTitle", "title"),
                episodeNumber = f.optString("episodeNumber", "number"),
                streamListPath = f.optString("streamListPath"),
                streamUrl = f.optString("streamUrl", "url"),
                streamQuality = f.optString("streamQuality", "quality"),
            ),
        )
    }

    private fun JSONObject?.toStringMap(): Map<String, String> {
        val src = this ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        src.keys().forEach { k -> out[k] = src.optString(k) }
        return out
    }
}
