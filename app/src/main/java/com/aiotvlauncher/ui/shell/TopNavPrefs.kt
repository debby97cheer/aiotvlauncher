package com.aiotvlauncher.ui.shell

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 顶栏 Tab 的用户自定义配置（显隐 + 排序）。
 *
 * ## 数据结构
 * 只用一个有序全量列表 + 一个隐藏集合，而不是「只存可见列表」：
 * ```
 * order   = [APPS, MEDIA, DRAMA, LIBRARY, LIVE, SETTINGS]   // 全量，决定顺序
 * hidden  = {LIBRARY}                                        // 被取消勾选的
 * visible = order.filterNot { it in hidden }                 // 渲染用
 * ```
 * 为什么不直接存「可见列表」：那样用户取消勾选再重新勾选，位置就丢了，
 * 只能排到末尾。分成两份后，取消/恢复勾选不改变它原来的位置。
 *
 * ## 兜底规则（重要）
 * 1. **全部隐藏** → `visible` 返回 `[APPS]`。绝不返回空列表，
 *    否则顶栏会变成一条空白，用户以为 App 坏了。
 * 2. **UI 层额外拦截**：取消最后一个勾选时不生效，改为恢复默认并提示。
 *    这是「不让用户走进死路」和「数据被写坏也能自愈」的双保险。
 * 3. **当前选中的 Tab 被隐藏** → 由 [NextTvApp] 自动切到第一个可见 Tab。
 * 4. **配置损坏/字段缺失** → 回落默认顺序，只保留能识别的枚举项。
 */
object TopNavPrefs {

    /** 顶栏的显示模式（设置 → 顶部导航 → 导航栏显示模式）。 */
    enum class NavMode {
        /** 始终显示：Tab 常驻。 */
        ALWAYS,

        /** 自动隐藏：默认收起，任意按键 / 上滑 / 滚轮上滚时出现，闲置几秒后收起。 */
        AUTO,

        /**
         * 滚动联动：跟着内容滚动走 —— 向下滚动（浏览后面的内容）时收起，
         * 向上滚动（或回到页面顶部）时显示。适合影视 / 直播这类长列表。
         */
        SCROLL,
    }

    /**
     * 导航栏在屏幕上的基准位置（设置 → 顶部导航 → 导航栏位置）。**本项目定制**。
     *
     * 默认 [TOP_RIGHT] 与历史行为一致（胶囊靠右上角、给 Aerial 状态胶囊让位）。
     * 想放到别处选这里，再用「方向微调」按步长挪到精确位置。
     */
    enum class NavPos(val key: String) {
        TOP_RIGHT("top_end"), TOP_LEFT("top_start"),
        BOTTOM_RIGHT("bottom_end"), BOTTOM_LEFT("bottom_start");

        val atEnd: Boolean get() = this == TOP_RIGHT || this == BOTTOM_RIGHT
        val atBottom: Boolean get() = this == BOTTOM_LEFT || this == BOTTOM_RIGHT

        companion object {
            fun of(key: String?) = entries.firstOrNull { it.key == key } ?: TOP_RIGHT
        }
    }

    private const val TAG = "TopNavPrefs"
    private const val PREF = "nexttv_topnav"
    private const val K_ORDER = "order"
    private const val K_HIDDEN = "hidden"
    private const val K_HOME_TABS = "home_show_tabs"
    private const val K_FOCUS_SWITCH = "focus_switch"
    private const val K_NAV_MODE = "nav_mode"
    // **本项目定制**：导航栏位置与自由微调。
    private const val K_NAV_POS = "nav_pos"
    private const val K_NAV_OFF_X = "nav_off_x"
    private const val K_NAV_OFF_Y = "nav_off_y"
    private const val K_NAV_PORT_OFF_X = "nav_port_off_x"
    private const val K_NAV_PORT_OFF_Y = "nav_port_off_y"
    private const val K_NAV_STEP = "nav_step"
    private const val K_START_TARGET = "start_target"
    private const val K_UNIFIED_ORDER = "unified_order"

    /** 微调步长可选项（dp）与默认值。**本项目定制**。 */
    val NAV_STEPS = listOf(8, 16, 32, 48)
    private const val NAV_STEP_DEFAULT = 16
    private const val NAV_OFFSET_MAX_X = 1280f
    private const val NAV_OFFSET_MAX_Y = 500f

    /** 出厂顺序：应用 → 影视 → 短剧 → 我的 → 直播 → 设置。 */
    val defaultOrder: List<HomeTab> = HomeTab.entries.toList()

    /**
     * 必须常驻的 Tab（逃生舱）。
     *
     * 装机验证时踩到了真实死锁：把「设置」也隐藏后，顶栏只剩应用，
     * 而设置页只能从顶栏进——用户再也改不回来了，只能清 App 数据。
     * 所以设置页锁死不可隐藏。这不是限制自由，是防止把门从里面反锁。
     */
    val pinned: Set<HomeTab> = setOf(HomeTab.SETTINGS)

    /** 全量顺序（含被隐藏的项）。 */
    var order by mutableStateOf(defaultOrder)
        private set

    /**
     * 核心 Tab 与扩展插件的统一自由混排顺序：
     * - 核心 Tab 键：`tab:<HomeTab.name>`（如 `tab:APPS`、`tab:MEDIA`）；
     * - 扩展插件键：`ext:<pluginId>`（如 `ext:official.tv`）。
     * 为空时自动按「核心 order + 扩展插件列表」回落，老用户无损迁移。
     */
    var unifiedOrder by mutableStateOf<List<String>>(emptyList())
        private set

    fun coreKey(tab: HomeTab): String = "tab:${tab.name}"
    fun extKey(pluginId: String): String = "ext:$pluginId"

    /** 将当前核心 Tab 与扩展插件合并按统一混排顺序排列（无位置限制，新装插件自动追尾）。 */
    fun resolvedUnifiedKeys(coreTabs: List<HomeTab>, extIds: List<String>): List<String> {
        val defaultKeys = buildList {
            coreTabs.forEach { add(coreKey(it)) }
            extIds.forEach { add(extKey(it)) }
        }
        if (unifiedOrder.isEmpty()) return defaultKeys
        val validSet = defaultKeys.toSet()
        val out = ArrayList<String>(defaultKeys.size)
        val seen = HashSet<String>()
        unifiedOrder.forEach { k ->
            if (k in validSet && seen.add(k)) out.add(k)
        }
        defaultKeys.forEach { k ->
            if (seen.add(k)) out.add(k)
        }
        return out
    }

    /** 在统一混排列表中将任意核心 Tab 或扩展插件上移（-1）/ 下移（+1），无位置限制。 */
    fun moveUnified(key: String, delta: Int, currentFullKeys: List<String>) {
        val list = currentFullKeys.toMutableList()
        val from = list.indexOf(key)
        if (from < 0) return
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return
        val moved = list.removeAt(from)
        list.add(to, moved)
        unifiedOrder = list
        persist()
    }

    /** 被取消勾选的 Tab。 */
    var hidden by mutableStateOf<Set<HomeTab>>(emptySet())
        private set

    /**
     * 应用页（Aerial 桌面）是否常驻显示顶栏。
     *
     * 默认 false：Aerial 的桌面是整屏作品（大时钟 / 状态胶囊 / 玻璃搁板），
     * 压一条导航上去就不像它了。但有人更喜欢"一眼看见 Tab"，所以给个开关
     * （设置 → 顶部导航 →「应用页显示导航栏」）。
     */
    var homeShowTabs by mutableStateOf(false)
        private set

    /** 改这个开关：立即生效并落盘。（不能叫 setHomeShowTabs —— 会和属性 setter 撞 JVM 签名） */
    fun chooseHomeShowTabs(on: Boolean) {
        homeShowTabs = on
        persist()
    }

    /**
     * 顶栏 Tab 的切换方式（系统级设置 → 顶部导航）：
     * - `false`（默认，保持历史手感）：焦点移到胶囊后**要按确认键**才切页；
     * - `true`（无缝切换）：焦点移到哪个胶囊就立刻切到那一页，不用再按确认。
     */
    var focusSwitch by mutableStateOf(false)
        private set

    fun chooseFocusSwitch(on: Boolean) {
        focusSwitch = on
        persist()
    }

    /**
     * 导航栏显示模式（设置 → 顶部导航 →「导航栏显示模式」）。
     *
     * - [NavMode.ALWAYS]（默认）：Tab 常驻，和历史手感一致；
     * - [NavMode.AUTO]：默认收起，遥控器任意键 / 触摸上滑 / 鼠标滚轮上滚时出现，
     *   焦点离开顶栏且闲置 5 秒后自动收起。
     */
    var navMode by mutableStateOf(NavMode.ALWAYS)
        private set

    /**
     * 导航栏基准位置。**本项目定制**。
     *
     * 位置（四角预设）、步长、方向微调三者完全独立：
     * 切预设只决定贴哪一角、并把微调归零；微调则是叠在预设上的像素级平移。
     */
    var navPos by mutableStateOf(NavPos.TOP_RIGHT)
        private set

    /** 相对基准位置的平移量（dp，正数向右/向下）：横屏与竖屏/手机模式各自独立保存，互不串扰。 */
    var navOffsetX by mutableStateOf(0f)
        private set
    var navOffsetY by mutableStateOf(0f)
        private set
    var navPortraitOffsetX by mutableStateOf(0f)
        private set
    var navPortraitOffsetY by mutableStateOf(0f)
        private set

    fun offsetX(portrait: Boolean): Float = if (portrait) navPortraitOffsetX else navOffsetX
    fun offsetY(portrait: Boolean): Float = if (portrait) navPortraitOffsetY else navOffsetY

    /** 每次按方向按钮移动的距离（dp）。 */
    var navStep by mutableStateOf(NAV_STEP_DEFAULT)
        private set

    /**
     * 打开 App 时默认显示的页面标识：
     * - `""`（默认）或 `"tab:APPS"`：应用桌面；
     * - `"tab:<HomeTab.name>"`：指定核心 Tab（如 `tab:MEDIA`）；
     * - `"ext:<pluginId>"`：指定已安装扩展插件（如 `ext:official.tv`、`ext:official.bili`）。
     */
    var startTarget by mutableStateOf("")
        private set

    fun chooseStartTarget(target: String) {
        startTarget = target.trim()
        persist()
    }

    fun startCoreTab(): HomeTab? {
        if (!startTarget.startsWith("tab:")) return null
        val name = startTarget.removePrefix("tab:")
        return HomeTab.entries.firstOrNull { it.name == name }
    }

    fun startExternalPluginId(): String? {
        if (!startTarget.startsWith("ext:")) return null
        return startTarget.removePrefix("ext:").ifBlank { null }
    }

    fun chooseNavMode(mode: NavMode) {
        navMode = mode
        persist()
    }

    fun toggleNavMode() {
        // 三态循环：始终显示 → 自动隐藏 → 滚动联动 → 始终显示
        chooseNavMode(
            when (navMode) {
                NavMode.ALWAYS -> NavMode.AUTO
                NavMode.AUTO -> NavMode.SCROLL
                NavMode.SCROLL -> NavMode.ALWAYS
            }
        )
    }

    /** **本项目定制**：切换导航栏基准位置，并把微调归零。 */
    fun chooseNavPos(pos: NavPos) {
        navPos = pos
        navOffsetX = 0f
        navOffsetY = 0f
        navPortraitOffsetX = 0f
        navPortraitOffsetY = 0f
        persist()
    }

    /** 按当前 [navStep] 把导航栏往一个方向挪一格（dx/dy 取 -1/0/1）。 */
    fun nudgeNav(dx: Int, dy: Int, portrait: Boolean = false) {
        if (dx == 0 && dy == 0) return
        if (portrait) {
            navPortraitOffsetX = (navPortraitOffsetX + dx * navStep).coerceIn(-NAV_OFFSET_MAX_X, NAV_OFFSET_MAX_X)
            navPortraitOffsetY = (navPortraitOffsetY + dy * navStep).coerceIn(-NAV_OFFSET_MAX_Y, NAV_OFFSET_MAX_Y)
        } else {
            navOffsetX = (navOffsetX + dx * navStep).coerceIn(-NAV_OFFSET_MAX_X, NAV_OFFSET_MAX_X)
            navOffsetY = (navOffsetY + dy * navStep).coerceIn(-NAV_OFFSET_MAX_Y, NAV_OFFSET_MAX_Y)
        }
        persist()
    }

    /** 微调归零，保留基准位置与步长。 */
    fun resetNavOffset(portrait: Boolean = false) {
        if (portrait) {
            navPortraitOffsetX = 0f
            navPortraitOffsetY = 0f
        } else {
            navOffsetX = 0f
            navOffsetY = 0f
        }
        persist()
    }

    fun chooseNavStep(step: Int) {
        if (step !in NAV_STEPS) return
        navStep = step
        persist()
    }

    /**
     * 顶栏实际渲染的列表。
     *
     * 永远非空：全被隐藏时兜底为 [HomeTab.APPS]。
     */
    val visible: List<HomeTab>
        get() = order
            .filter { com.aiotvlauncher.data.plugin.FeaturePluginManager.isTabInstalled(it) }
            .filterNot { it in hidden && it !in pinned }
            .ifEmpty { listOf(HomeTab.APPS) }

    /** 是否处于「被兜底」状态（用于设置页给出提示）。 */
    val isFallenBack: Boolean
        get() = order.none { it !in hidden || it in pinned }

    @Volatile
    private var app: Context? = null

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            app = context.applicationContext
            val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

            val rawOrder = p.getString(K_ORDER, null)
            order = if (rawOrder.isNullOrBlank()) {
                defaultOrder
            } else {
                decodeOrder(rawOrder)
            }

            val rawHidden = p.getString(K_HIDDEN, null)
            hidden = if (rawHidden.isNullOrBlank()) emptySet() else decodeHidden(rawHidden)

            homeShowTabs = p.getBoolean(K_HOME_TABS, false)
            focusSwitch = p.getBoolean(K_FOCUS_SWITCH, false)
            navMode = NavMode.entries.firstOrNull { it.name == p.getString(K_NAV_MODE, null) } ?: NavMode.ALWAYS
            navPos = NavPos.of(p.getString(K_NAV_POS, null))
            navOffsetX = p.getFloat(K_NAV_OFF_X, 0f).coerceIn(-NAV_OFFSET_MAX_X, NAV_OFFSET_MAX_X)
            navOffsetY = p.getFloat(K_NAV_OFF_Y, 0f).coerceIn(-NAV_OFFSET_MAX_Y, NAV_OFFSET_MAX_Y)
            navPortraitOffsetX = p.getFloat(K_NAV_PORT_OFF_X, 0f).coerceIn(-NAV_OFFSET_MAX_X, NAV_OFFSET_MAX_X)
            navPortraitOffsetY = p.getFloat(K_NAV_PORT_OFF_Y, 0f).coerceIn(-NAV_OFFSET_MAX_Y, NAV_OFFSET_MAX_Y)
            navStep = p.getInt(K_NAV_STEP, NAV_STEP_DEFAULT).takeIf { it in NAV_STEPS } ?: NAV_STEP_DEFAULT
            startTarget = p.getString(K_START_TARGET, "")?.trim().orEmpty()
            unifiedOrder = p.getString(K_UNIFIED_ORDER, "").orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            initialized = true
        }
    }

    // ───────────────────── 变更操作（即时生效） ─────────────────────

    /**
     * 勾选 / 取消勾选。
     *
     * @return false 表示这次操作被拒绝（试图隐藏最后一个可见 Tab）。
     */
    fun setVisible(tab: HomeTab, visible: Boolean): Boolean {
        if (!visible) {
            // 逃生舱不可隐藏：否则用户再也进不来设置页（实测过这个死锁）
            if (tab in pinned) return false
            // 不允许把最后一个隐藏掉——否则顶栏没东西可点，用户回不来
            if (visibleTabs().size <= 1 && tab !in hidden) return false
            hidden = hidden + tab
        } else {
            hidden = hidden - tab
        }
        persist()
        return true
    }

    /** 上移 / 下移。delta = -1 上移，+1 下移。越界自动忽略。 */
    fun move(tab: HomeTab, delta: Int) {
        val list = order.toMutableList()
        val from = list.indexOf(tab)
        if (from < 0) return
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return
        list.removeAt(from)
        list.add(to, tab)
        order = list
        persist()
    }

    /** 恢复默认：顺序、勾选、应用页开关、Tab 切换方式全部重置。 */
    fun reset() {
        order = defaultOrder
        hidden = emptySet()
        homeShowTabs = false
        focusSwitch = false
        navMode = NavMode.ALWAYS
        navPos = NavPos.TOP_RIGHT
        navOffsetX = 0f
        navOffsetY = 0f
        navPortraitOffsetX = 0f
        navPortraitOffsetY = 0f
        navStep = NAV_STEP_DEFAULT
        startTarget = ""
        unifiedOrder = emptyList()
        persist()
    }

    private fun visibleTabs(): List<HomeTab> =
        order.filter {
            com.aiotvlauncher.data.plugin.FeaturePluginManager.isTabInstalled(it) &&
                (it !in hidden || it in pinned)
        }

    // ───────────────────── 持久化 ─────────────────────

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_ORDER, order.joinToString(",") { it.name })
                .putString(K_HIDDEN, hidden.joinToString(",") { it.name })
                .putBoolean(K_HOME_TABS, homeShowTabs)
                .putBoolean(K_FOCUS_SWITCH, focusSwitch)
                .putString(K_NAV_MODE, navMode.name)
                .putString(K_NAV_POS, navPos.key)
                .putFloat(K_NAV_OFF_X, navOffsetX)
                .putFloat(K_NAV_OFF_Y, navOffsetY)
                .putFloat(K_NAV_PORT_OFF_X, navPortraitOffsetX)
                .putFloat(K_NAV_PORT_OFF_Y, navPortraitOffsetY)
                .putInt(K_NAV_STEP, navStep)
                .putString(K_START_TARGET, startTarget)
                .putString(K_UNIFIED_ORDER, unifiedOrder.joinToString(","))
                .apply()
        }.onFailure { Log.w(TAG, "保存顶栏配置失败：${it.message}") }
    }

    /**
     * 解析顺序。做了三件事保证健壮：
     * - 丢弃不认识的名字（旧版本存过、或手工改坏）
     * - 补齐缺失的枚举项（新版本加了 Tab，老配置里没有）
     * - 补齐时插到它在默认顺序里"前一个 Tab"的后面，而不是一律追加到末尾
     */
    private fun decodeOrder(raw: String): List<HomeTab> {
        val parsed = raw.split(',')
            .mapNotNull { name -> HomeTab.entries.firstOrNull { it.name.equals(name.trim(), true) } }
            .distinct()
        if (parsed.isEmpty()) return defaultOrder

        val result = parsed.toMutableList()
        // 新版本新增的 Tab 按默认位置插入：音乐排在影视后面，而不是被丢到设置后面。
        // 老用户升级后看到的位置才和出厂一致，只是多了他自定义过的排序。
        defaultOrder.forEachIndexed { defIndex, tab ->
            if (tab in result) return@forEachIndexed
            val prev = defaultOrder.take(defIndex).lastOrNull { it in result }
            val at = if (prev != null) result.indexOf(prev) + 1 else 0
            result.add(at.coerceIn(0, result.size), tab)
        }
        return result
    }

    private fun decodeHidden(raw: String): Set<HomeTab> =
        raw.split(',')
            .mapNotNull { name -> HomeTab.entries.firstOrNull { it.name.equals(name.trim(), true) } }
            .toSet()
}
