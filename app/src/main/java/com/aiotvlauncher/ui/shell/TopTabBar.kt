package com.aiotvlauncher.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * 顶栏是**浮在内容之上**的浮层（不是占位的 AppBar），所以「顶栏可见时内容要让出多少」
 * 必须由内容页自己给。以前各页各猜一个数（84 / 92 / 74 / 20 / 18dp），还各自用
 * 180ms 动画追赶 —— 顶栏淡入是即时的，padding 却要 180ms 才从 18dp 涨到 84dp，
 * 这 180ms 里标题行就与 Tab 胶囊画在同一条线上（用户报的「偶发重叠」）。
 *
 * 统一规则：**带自己标题行的二级页恒让位 [TopBarInset]**，不看顶栏显隐、不做动画。
 * 顶栏隐藏时只是多留一段空白，绝不会出现「顶栏已出现但内容还在上面」的窗口。
 */
val TopBarInset: Dp = 84.dp

/** 首页右上胶囊（分类 / 源设置）相对屏幕顶部的安全偏移。 */
val TopBarPillInset: Dp = TopBarInset + 8.dp

/**
 * 顶部导航。样式对齐 NextTGTV：右侧一排胶囊，选中态是实心白底黑字，
 * 焦点态是白描边——两件事分开表达，不会互相打架。
 *
 * v1.4 起支持折叠：主 Tab 只留前 [primaryCount] 个，其余收进「更多」下拉。
 * 原因：现在是 5 个 Tab，加音乐/短剧/小说/漫画/B站后会变成 10 个，
 * 1920 宽下硬塞每个胶囊会被压到只剩几十 dp，遥控器跳数也从 5 次变 10 次。
 * 主 Tab 保留"天天用"的，小众的进二级。
 */
@Composable
fun TopTabBar(
    tabs: List<HomeTab>,
    selected: HomeTab,
    onSelect: (HomeTab) -> Unit,
    modifier: Modifier = Modifier,
    /** 直接显示在顶栏的 Tab 上限（核心 + 扩展插件合计），超出自动折叠进「更多 ▾」下拉菜单。 */
    primaryCount: Int = 10,
    /** 左上角放大镜。搜索不再占一个 Tab，改成图标入口。 */
    onSearch: () -> Unit = {},
    /** 当前是否停在搜索页（用于给放大镜描边）。 */
    searchActive: Boolean = false,
    /**
     * 是否可聚焦。沉浸式下顶栏默认隐藏，隐藏时必须把胶囊设成不可聚焦，
     * 否则首帧焦点会落到一条"看不见的导航"上，用户按方向键会觉得整个界面失灵。
     */
    focusable: Boolean = true,
    /** 在顶栏内按 ↓：收起顶栏，把焦点交回内容。 */
    onHide: () -> Unit = {},
    /**
     * 顶栏的焦点请求器，由外壳持有并在「按 ↑ 唤出」的那一刻请求焦点。
     *
     * 之所以不在这里用 LaunchedEffect(focusable) 自己请求：那么写会在任何一次重组
     * 里重新抢焦点 —— 实测向右键刚把焦点移到「影视」，90ms 后又被拽回「应用」。
     */
    barFocus: FocusRequester = remember { FocusRequester() },
    /** 右侧留白。应用页浮在 Aerial 桌面上时要躲开它右上角的状态胶囊（WiFi/电量）。 */
    endPad: androidx.compose.ui.unit.Dp = com.aiotvlauncher.ui.theme.Metrics.pagePad(),
    /**
     * 出现时是否把焦点抢到当前 Tab 上。
     *
     * 「自动隐藏」模式下按任意键唤出导航，**不能抢焦点** —— 用户按 ↓ 是想看下一行内容，
     * 焦点却被拽到顶栏，等于按键被吃掉一半。只有按 ↑ 主动唤出 / 切 Tab 后才抢。
     */
    autoFocus: Boolean = true,
    /** 焦点是否在顶栏（含子节点）上。自动隐藏靠它判断"用户正在用导航，先别收"。 */
    onBarFocusChanged: (Boolean) -> Unit = {},
    /** **本项目定制**：胶囊靠右（默认，历史行为）还是靠左。 */
    alignEnd: Boolean = true,
    /** **本项目定制**：导航栏贴底时，下拉「更多」反向展开、上下留白反过来。 */
    atBottom: Boolean = false,
    /** **本项目定制**：横向微调（dp），在组件内部按剩余可视空间严格裁剪，绝不把胶囊推出屏幕外。 */
    offsetX: Float = 0f,
    /** 已启用的外部第三方功能插件 Tab 列表（id -> label）。 */
    externalTabs: List<Pair<String, String>> = emptyList(),
    /** 当前选中的外部插件 ID（非空时表示正停留在外部插件 Tab）。 */
    selectedExternalId: String? = null,
    onSelectExternal: (String) -> Unit = {},
) {
    // 顶栏只在可见时才在组合里（外壳用 AnimatedVisibility），
    // 所以这里用 Unit 作为 key：每次唤出恰好请求一次焦点，之后不再抢
    // （否则左右移动胶囊时会被拽回当前选中的那个）。
    val barFocusLocal = barFocus
    LaunchedEffect(Unit) {
        if (!autoFocus) return@LaunchedEffect
        delay(60)
        runCatching { barFocusLocal.requestFocus() }
    }

    // 顶栏能放几个 Tab，按**实测文字宽度**算，不再拍固定数字。
    //
    // 5.7.16 之前窄屏写死只露 3 个：用户把「界面模式」切成手机界面后，
    // 在 960dp 宽（电视上强制窄屏布局）明明放得下 9 个，却只看到
    // 「应用 影视 音乐 更多」，其余全塞进下拉 —— 观感就是 B站/阅读/短剧"不见了"。
    val navCtx = androidx.compose.ui.platform.LocalContext.current
    val compact = com.aiotvlauncher.ui.theme.Metrics.compact()
    var moreOpen by remember { mutableStateOf(false) }
    // 面板展开时，返回键先收面板，而不是直接退出当前页/退出应用
    BackHandler(enabled = moreOpen) { moreOpen = false }

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val unifiedOrder = TopNavPrefs.unifiedOrder
    val allItems = remember(tabs, externalTabs, unifiedOrder) {
        val coreByKey = tabs.associateBy { TopNavPrefs.coreKey(it) }
        val extByKey = externalTabs.associateBy { TopNavPrefs.extKey(it.first) }
        val keys = TopNavPrefs.resolvedUnifiedKeys(tabs, externalTabs.map { it.first })
        buildList<NavBarItem> {
            keys.forEach { k ->
                coreByKey[k]?.let { add(NavBarItem.Core(it)) }
                extByKey[k]?.let { (id, label) -> add(NavBarItem.Ext(id, label)) }
            }
        }
    }
    val denseTabs = allItems.size > 9
    val pillPad = if (denseTabs) 14.dp else 20.dp
    val pillGap = if (denseTabs) 3.dp else 4.dp
    // 用 SemiBold 量：偏宽一点算，宁可少放一个也不要挤到折行
    val pillTextStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    fun pillWidth(label: String): Dp {
        val px = measurer.measure(
            text = AnnotatedString(label),
            style = pillTextStyle,
            maxLines = 1,
            softWrap = false,
        ).size.width
        return with(density) { px.toDp() } + pillPad
    }

    // 用真实屏幕尺寸，而不是 BoxWithConstraints 的 maxWidth：
    // 顶栏在 AnimatedVisibility 里、又是 align(TopCenter) 的子节点，
    // 实测拿到的 maxWidth/maxHeight 是 Infinity —— 于是"全都放得下"永远成立，
    // 结果 9 个 Tab 全画出来直接溢出屏幕（B站被切一半、「更多」根本看不见）。
    val screenWidth = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    val screenHeight = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
    // 竖屏平板（如 1000×1600）虽然宽≥600dp 走电视双栏设置页，但顶栏仍应使用全宽可横滑布局，
    // 不扣 132dp 电视状态胶囊留白，也不套用横屏横向偏移，防止导航栏被挤出屏幕。
    val scrollableBar = compact || (screenHeight > screenWidth)
    val effectiveEndPad = if (scrollableBar) 12.dp else endPad
    val effectiveStartPad = if (scrollableBar) 16.dp else com.aiotvlauncher.ui.theme.Metrics.pagePad()

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 焦点进出顶栏都要报给外壳：自动隐藏模式下"焦点还在导航上就别收"
            .onFocusChanged { onBarFocusChanged(it.hasFocus) }
            // 顶栏内按 ↓：先让 Compose 自己试着把焦点移到下方内容；
            // 移不动（下面没有可聚焦元素）时这里会收到未消费的 DOWN，主动收起。
            .onKeyEvent { e ->
                if (moreOpen) return@onKeyEvent false
                val hideKey = if (atBottom) Key.DirectionUp else Key.DirectionDown
                if (e.type == KeyEventType.KeyDown && e.key == hideKey) {
                    onHide()
                    true
                } else false
            }
    ) {
        val barHeight = if (scrollableBar) 58.dp else 112.dp
        // 面板最高到屏幕底部：超过就自己滚动
        val panelMaxHeight = (screenHeight - barHeight - 8.dp).coerceAtLeast(160.dp)
        val chrome = effectiveStartPad + effectiveEndPad + 42.dp +
            if (scrollableBar) 8.dp else 36.dp
        val avail = (screenWidth - chrome).coerceAtLeast(120.dp)
        // 统一计算核心 Tab + 扩展插件 Tab 的可见数量：超过 primaryCount（默认 10）或超出宽度自动收进「更多 ▾」
        val visibleCount = remember(allItems, avail, primaryCount, density) {
            val allWidth = allItems.fold(0.dp) { acc, item -> acc + pillWidth(item.label) + pillGap }
            if (allItems.size <= primaryCount && allWidth <= avail) {
                allItems.size
            } else {
                val moreWidth = pillWidth("更多 ▾") + pillGap
                var used = 0.dp
                var n = 0
                for (item in allItems) {
                    if (n >= primaryCount) break
                    val w = pillWidth(item.label) + pillGap
                    if (used + w + moreWidth <= avail) {
                        used += w
                        n++
                    } else {
                        break
                    }
                }
                n.coerceAtLeast(1)
            }
        }
        val primaryItems = if (scrollableBar) allItems else allItems.take(visibleCount)
        val overflowItems = if (scrollableBar) emptyList() else allItems.drop(visibleCount)
        val moreBtnFocus = remember { FocusRequester() }
        val moreFirstFocus = remember { FocusRequester() }
        LaunchedEffect(moreOpen, overflowItems.size) {
            if (moreOpen && overflowItems.isNotEmpty()) {
                kotlinx.coroutines.delay(50)
                runCatching { moreFirstFocus.requestFocus() }
            }
        }
        // 横竖屏各自独立保存偏移，允许一直左移到屏幕边缘（8dp 安全边界）且绝不超出屏幕
        val safeOffsetX = offsetX

        val renderMoreDropdown: @Composable () -> Unit = {
            // 下拉面板：紧贴标签行下方（贴底时反向在标签行上方展开），对齐胶囊起始/末尾侧。
            Box(
                Modifier.fillMaxWidth().padding(
                    top = if (atBottom) 0.dp else 4.dp,
                    bottom = if (atBottom) 4.dp else 0.dp,
                    start = if (alignEnd) 0.dp else 16.dp,
                    end = if (alignEnd) endPad else 0.dp,
                ),
                contentAlignment = if (atBottom) {
                    if (alignEnd) Alignment.BottomEnd else Alignment.BottomStart
                } else {
                    if (alignEnd) Alignment.TopEnd else Alignment.TopStart
                },
            ) {
                Column(
                    modifier = Modifier
                        .width(220.dp)
                        .heightIn(max = panelMaxHeight)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xF01A1A1E))
                        .onPreviewKeyEvent { ev ->
                            if (ev.type == KeyEventType.KeyDown && ev.key == Key.Back) {
                                moreOpen = false
                                runCatching { moreBtnFocus.requestFocus() }
                                true
                            } else false
                        }
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    overflowItems.forEachIndexed { idx, item ->
                        val isSelected = when (item) {
                            is NavBarItem.Core -> selectedExternalId == null && item.tab == selected
                            is NavBarItem.Ext -> selectedExternalId == item.id
                        }
                        FocusableTile(
                            modifier = Modifier
                                .fillMaxWidth()
                                .let { if (idx == 0) it.focusRequester(moreFirstFocus) else it },
                            corner = 12.dp,
                            focusedScale = 1.0f,
                            baseColor = if (isSelected) Color(0x26FFFFFF) else Color.Transparent,
                            focusedColor = Color(0x3DFFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = {
                                when (item) {
                                    is NavBarItem.Core -> onSelect(item.tab)
                                    is NavBarItem.Ext -> onSelectExternal(item.id)
                                }
                                moreOpen = false
                            },
                        ) {
                            Text(
                                text = item.label,
                                color = if (isSelected) Palette.TextPrimary else Palette.TextSecondary,
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 11.dp),
                            )
                        }
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth()) {
        if (moreOpen && atBottom) renderMoreDropdown()
        // ── 单行顶部：时钟/天气（Aerial 自己画在左边）· 搜索 · Tab · 状态胶囊 ──
        //
        // 之前是两行：Aerial 的时钟在 y=28..62，我们的搜索+Tab 被 padding 下移到 84..126，
        // 中间还垫了一条压暗（"黑布"）。现在取消下移与压暗，整条栏回到 y≈24..66 这一带，
        // 与时钟/状态胶囊同高；同时把放大镜从最左移到 Tab 左边 ——
        // 最左是 Aerial 的时钟位置（x≈28..180），放大镜留在那儿会直接盖住时间。
        // 这样一行里的顺序是：[时钟/天气] [🔍] [应用 影视 … 设置] [状态胶囊]，互不重叠。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 固定高度只作用在「标签行」上：下拉面板是它的兄弟节点，
                // 手机/竖屏模式下用 heightIn(min) 防止大字体或旋转瞬间被固定高度裁切。
                .let { if (scrollableBar) it.heightIn(min = 52.dp) else it.height(barHeight) }
                .let { if (scrollableBar) it.offset(x = safeOffsetX.dp) else it }
                .padding(
                    start = if (scrollableBar) effectiveStartPad else 0.dp,
                    end = effectiveEndPad,
                    top = if (scrollableBar) 8.dp
                    else if (atBottom) 12.dp else 20.dp,
                    bottom = if (scrollableBar) 6.dp
                    else if (atBottom) 20.dp else 10.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 电视横屏智能锚点：
            // 1. 默认未手动微调（safeOffsetX == 0f）且靠右时，按全部可见 Tab（含新装扩展插件与「更多」）总宽右对齐，
            //    新安装扩展插件时导航栏自动向左平滑让位，绝不掉出屏幕右边界外；
            // 2. 用户手动微调后以自定义搜索框位置为基准，同时限制右边界使新装扩展插件始终完整留在可视安全区内。
            if (!scrollableBar) {
                val visibleTabsWidth = primaryItems.fold(0.dp) { acc, item -> acc + pillWidth(item.label) + pillGap } +
                    (if (overflowItems.isNotEmpty()) pillWidth("更多 ▾") + pillGap else 0.dp)
                val allVisibleGroupWidth = 42.dp + 36.dp + visibleTabsWidth
                val contentWidth = (screenWidth - effectiveEndPad).coerceAtLeast(160.dp)
                val defaultAnchor = if (alignEnd) {
                    (contentWidth - allVisibleGroupWidth).coerceAtLeast(8.dp)
                } else {
                    effectiveStartPad
                }
                val maxAnchor = (contentWidth - allVisibleGroupWidth).coerceAtLeast(8.dp)
                val anchorX = (defaultAnchor + safeOffsetX.dp).coerceIn(8.dp, maxAnchor)
                Spacer(Modifier.width(anchorX))
            }

            Box(Modifier.focusProperties { canFocus = focusable }) {
                SearchGlyph(active = searchActive, onClick = onSearch)
            }
            Spacer(Modifier.width(if (scrollableBar) 8.dp else 36.dp))

            val pillHorizontalPad = if (scrollableBar) 11.dp else pillPad / 2
            if (scrollableBar) {
                val compactListState = rememberLazyListState()
                LaunchedEffect(selected, selectedExternalId, allItems) {
                    val idx = allItems.indexOfFirst { item ->
                        when (item) {
                            is NavBarItem.Core -> selectedExternalId == null && item.tab == selected
                            is NavBarItem.Ext -> selectedExternalId != null && item.id == selectedExternalId
                        }
                    }
                    if (idx >= 0) {
                        runCatching { compactListState.animateScrollToItem(idx) }
                    }
                }
                LazyRow(
                    state = compactListState,
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(allItems, key = { item ->
                        when (item) {
                            is NavBarItem.Core -> "core_${item.tab.name}"
                            is NavBarItem.Ext -> "ext_${item.id}"
                        }
                    }) { item ->
                        when (item) {
                            is NavBarItem.Core -> {
                                val tab = item.tab
                                TabPill(
                                    label = tab.label,
                                    selected = selectedExternalId == null && tab == selected,
                                    focusable = focusable,
                                    horizontalPad = pillHorizontalPad,
                                    compact = true,
                                    requester = if (selectedExternalId == null && tab == selected) barFocus else null,
                                    onClick = { onSelect(tab) },
                                    onFocused = { focused ->
                                        if (focused && TopNavPrefs.focusSwitch && (selectedExternalId != null || tab != selected)) onSelect(tab)
                                    },
                                )
                            }
                            is NavBarItem.Ext -> {
                                TabPill(
                                    label = item.label,
                                    selected = selectedExternalId == item.id,
                                    focusable = focusable,
                                    horizontalPad = pillHorizontalPad,
                                    compact = true,
                                    requester = if (selectedExternalId == item.id) barFocus else null,
                                    onClick = { onSelectExternal(item.id) },
                                    onFocused = { focused ->
                                        if (focused) {
                                            com.aiotvlauncher.data.plugin.FeaturePluginManager.prewarmPlugin(navCtx, item.id)
                                            if (TopNavPrefs.focusSwitch && selectedExternalId != item.id) onSelectExternal(item.id)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(pillGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    primaryItems.forEach { item ->
                        when (item) {
                            is NavBarItem.Core -> {
                                val tab = item.tab
                                TabPill(
                                    label = tab.label,
                                    selected = selectedExternalId == null && tab == selected,
                                    focusable = focusable,
                                    horizontalPad = pillHorizontalPad,
                                    requester = if (selectedExternalId == null && tab == selected) barFocus else null,
                                    onClick = { onSelect(tab) },
                                    onFocused = { focused ->
                                        if (focused && TopNavPrefs.focusSwitch && (selectedExternalId != null || tab != selected)) onSelect(tab)
                                    },
                                )
                            }
                            is NavBarItem.Ext -> {
                                TabPill(
                                    label = item.label,
                                    selected = selectedExternalId == item.id,
                                    focusable = focusable,
                                    horizontalPad = pillHorizontalPad,
                                    requester = if (selectedExternalId == item.id) barFocus else null,
                                    onClick = { onSelectExternal(item.id) },
                                    onFocused = { focused ->
                                        if (focused) {
                                            com.aiotvlauncher.data.plugin.FeaturePluginManager.prewarmPlugin(navCtx, item.id)
                                            if (TopNavPrefs.focusSwitch && selectedExternalId != item.id) onSelectExternal(item.id)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (overflowItems.isNotEmpty()) {
                        val overflowSelected = overflowItems.any { item ->
                            when (item) {
                                is NavBarItem.Core -> selectedExternalId == null && item.tab == selected
                                is NavBarItem.Ext -> selectedExternalId == item.id
                            }
                        }
                        TabPill(
                            label = "更多",
                            selected = overflowSelected,
                            focusable = focusable,
                            horizontalPad = pillHorizontalPad,
                            requester = if (overflowSelected) barFocus else moreBtnFocus,
                            onClick = { moreOpen = !moreOpen },
                            hasMore = true,
                        )
                    }
                }
            }
        }

        if (moreOpen && !atBottom) renderMoreDropdown()
        }
    }
}

/** 单个顶栏胶囊。 */
private sealed interface NavBarItem {
    val label: String
    data class Core(val tab: HomeTab) : NavBarItem {
        override val label: String get() = tab.label
    }
    data class Ext(val id: String, override val label: String) : NavBarItem
}

@Composable
private fun TabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    hasMore: Boolean = false,
    focusable: Boolean = true,
    horizontalPad: Dp = 10.dp,
    compact: Boolean = false,
    requester: FocusRequester? = null,
    onFocused: (Boolean) -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lowEnd = remember(context) { com.aiotvlauncher.data.tmdb.Images.isLowEnd(context) }
    FocusableTile(
        onFocused = onFocused,
        modifier = Modifier
            .focusProperties { canFocus = focusable }
            .let { if (requester != null) it.focusRequester(requester) else it },
        corner = 20.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color.Transparent,
        focusedColor = if (selected) Palette.TextPrimary else Color(0x3DFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        clipContent = false,
        onClick = onClick,
    ) {
        Text(
            text = if (hasMore) "$label ▾" else label,
            color = if (selected) Palette.Ink else Palette.TextPrimary,
            fontSize = if (compact) 13.sp else 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            // 窄屏被挤时宁可省略也不要折成两行（实测「B站」被拆成「B / 站」）
            maxLines = 1,
            softWrap = false,
            // 取消压暗层后，未选中项的白字要直接压在壁纸上：加一层柔和阴影保证可读性
            // （选中项是实心白底黑字，不需要）。Aerial 的角落时钟也是同一种做法。
            style = if (selected) TextStyle.Default else if (lowEnd) UnselectedTabTextStyleLite else UnselectedTabTextStyle,
            modifier = Modifier.padding(horizontal = horizontalPad, vertical = if (compact) 7.dp else 9.dp),
        )
    }
}

private val UnselectedTabTextStyle = TextStyle(
    shadow = androidx.compose.ui.graphics.Shadow(
        color = Color(0x99000000),
        offset = Offset(0f, 1.5f),
        blurRadius = 6f,
    ),
)

private val UnselectedTabTextStyleLite = TextStyle(
    shadow = androidx.compose.ui.graphics.Shadow(
        color = Color(0xB3000000),
        offset = Offset(0f, 1.5f),
        blurRadius = 0f,
    ),
)

/** 顶栏压住内容的高度，非沉浸页面用它让出位置。 */
val TopBarHeight = 74.dp

/** 二级导航（首页 / 站点），比顶栏更轻。 */
@Composable
fun SectionPills(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { index, label ->
            val isSelected = index == selectedIndex
            FocusableTile(
                corner = 18.dp,
                focusedScale = 1.04f,
                baseColor = if (isSelected) Palette.TextPrimary else Color(0x14FFFFFF),
                focusedColor = if (isSelected) Palette.TextPrimary else Color(0x26FFFFFF),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = { onSelect(index) },
            ) {
                Text(
                    label,
                    color = if (isSelected) Palette.Ink else Palette.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** 纯展示的胶囊标签（评分、来源、分类之类的角标）。 */
@Composable
fun Chip(text: String, alpha: Float = 0.14f, color: Color = Palette.TextPrimary) {
    Box(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(color.copy(alpha = alpha))
            .padding(horizontal = 12.dp, vertical = 5.dp)
    ) {
        Text(text, color = color, fontSize = 12.sp)
    }
}

/** 设置页的说明文字：小号、灰、宽度收窄，避免一行铺满 1920，窄屏自适应不裁切。 */
@Composable
fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = Palette.TextMuted,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        modifier = modifier.widthIn(max = 820.dp).fillMaxWidth(),
    )
}


/**
 * 左上角的放大镜图标。
 *
 * 为什么用 Canvas 手画而不是引 material-icons：项目当前没有任何图标依赖，
 * 为了一个放大镜引入一整个图标库不划算。图形本身只有圆 + 手柄两条线，
 * 手画的代价远小于依赖。
 */
@Composable
private fun SearchGlyph(active: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 20.dp,
        focusedScale = 1.06f,
        baseColor = if (active) Palette.TextPrimary else Color.Transparent,
        focusedColor = if (active) Palette.TextPrimary else Color(0x3DFFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Box(
            Modifier.size(42.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(19.dp)) {
                val tint = if (active) Palette.Ink else Palette.TextPrimary
                val stroke = size.minDimension * 0.115f
                val r = size.minDimension * 0.32f
                val c = Offset(size.width * 0.42f, size.height * 0.42f)
                // 镜片圆环
                drawCircle(
                    color = tint,
                    radius = r,
                    center = c,
                    style = Stroke(width = stroke),
                )
                // 手柄：从圆环右下沿 45° 拉出去
                val start = Offset(
                    c.x + r * 0.7071f,
                    c.y + r * 0.7071f,
                )
                drawLine(
                    color = tint,
                    start = start,
                    end = Offset(size.width * 0.92f, size.height * 0.92f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
