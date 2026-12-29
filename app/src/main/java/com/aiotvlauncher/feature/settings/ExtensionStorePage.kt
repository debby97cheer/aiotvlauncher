package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.ext.ExtensionLoader
import com.aiotvlauncher.data.ext.ExtensionStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 → 内容源 → **扩展插件**。
 *
 * CloudStream / Aniyomi / Mihon / Zangetsu 生态的统一入口。
 *
 * ## 5.6.3 的两处硬修
 *
 * 1. **真机遥控器点不到「安装」**：以前每行外面套了一个 `FocusableTile(onClick = {})`，
 *    焦点永远停在整行上、按确认什么都不做，行内按钮再也拿不到焦点。现在行只是普通
 *    `Box`（不进焦点树），只有「安装 / 移除 / 测试」这些按钮是可聚焦目标。
 * 2. **进来卡十几秒**：以前用普通 `Column` 一次性渲染 `visible` 里的 2031 个焦点卡片
 *    （每个都挂动画 / onKeyEvent / pointerInput），6 个内置源串行回拉时还会反复全量重组。
 *    现在按来源分组 + 搜索 + 分页，首屏最多 40 行；拉索引放到后台协程，不挡首屏。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtensionStorePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var repoPanel by remember { mutableStateOf(false) }
    var apkPanel by remember { mutableStateOf(false) }
    var searchPanel by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var group by remember { mutableStateOf(GROUP_ALL) }
    var page by remember { mutableIntStateOf(0) }
    var repo by remember { mutableStateOf(ExtensionStore.repoUrl(context)) }

    LaunchedEffect(Unit) {
        ExtensionLoader.init(context)
        // assets 里的 1961 条快照解析与 Zangetsu 已装目录扫描放到 IO，避免进页面首帧卡在主线程
        withContext(Dispatchers.IO) {
            ExtensionStore.init(context)
            com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(context)
        }
        ExtensionStore.refreshInstalled(context)
        // 远端刷新 + 6 个内置源串行回拉放后台：内容先显示，索引慢慢补，
        // 且两者串行执行，避免同时 rebuild 把合并列表写坏。
        scope.launch(Dispatchers.IO) {
            ExtensionStore.refresh(context)
            ExtensionStore.ensureRepos(context)
        }
    }

    // 换分组 / 改关键词都回到第一页，否则会停在一个空页上
    LaunchedEffect(group, keyword) { page = 0 }

    val unlocked = com.aiotvlauncher.data.gate.HiddenGate.unlocked
    val showNsfw = ExtensionStore.showNsfw
    // visible 是 getter（每次 filter 全量 2000+ 条），这里只算一次并复用
    val base = remember(ExtensionStore.plugins, unlocked, showNsfw) { ExtensionStore.visible }

    // 计数一次算好，翻页时不再对 2000+ 条重复 groupBy / count
    val groups = remember(base) {
        val counts = base.groupingBy { groupOf(it) }.eachCount()
        listOf(Triple(GROUP_ALL, "全部", base.size)) + GROUPS
            // NSFW 组常驻：即使开关关着也要让用户知道「成人源单独在这」，并引导去开开关
            .filter { (counts[it.first] ?: 0) > 0 || it.first == GROUP_NSFW }
            .map { Triple(it.first, it.second, counts[it.first] ?: 0) }
    }
    val filtered = remember(base, group, keyword) {
        val q = keyword.trim()
        base.filter { p ->
            (q.isBlank() || p.name.contains(q, true) ||
                p.internalName.contains(q, true) || p.description.contains(q, true) ||
                p.repoName.orEmpty().contains(q, true)) &&
                (q.isNotBlank() || group == GROUP_ALL || groupOf(p) == group)
        }
    }
    val pageCount = ((filtered.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
    val currentPage = page.coerceIn(0, pageCount - 1)
    val pageItems = remember(filtered, currentPage) {
        filtered.drop(currentPage * PAGE_SIZE).take(PAGE_SIZE)
    }

    val customRepos = ExtensionStore.customRepos

    SectionLabel("自定义扩展仓库（${customRepos.size} 个）")
    Caption("支持同时添加多个 CloudStream / Aniyomi / Mihon(JSON/pb) / Zangetsu 仓库共存合并，每条均可单独测试可用性。")
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SmallButton("＋ 添加仓库") { repoPanel = true }
        SmallButton(if (ExtensionStore.loading) "刷新中…" else "刷新全部仓库") {
            if (!ExtensionStore.loading) scope.launch { ExtensionStore.refresh(context) }
        }
        SmallButton("安装 APK 扩展") { apkPanel = true }
    }
    if (customRepos.isEmpty()) {
        Spacer(Modifier.height(8.dp))
        Caption("暂未添加任何扩展仓库。点击「＋ 添加仓库」可粘贴单条或多行仓库地址（也兼容盒子管家批量导入）。")
    } else {
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            customRepos.forEach { repoUrl ->
                val st = ExtensionStore.customRepoStatus[repoUrl]
                val testing = repoUrl in ExtensionStore.testingCustomRepos
                val label = ExtensionStore.inferRepoLabel(repoUrl)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Glass)
                        .border(1.dp, Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            label,
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            repoUrl.substringAfter("://").take(68),
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                testing -> "测试与拉取索引中…"
                                st == null -> "未测试 · 点右侧「测试」拉取该仓库"
                                st.ok -> "✓ ${st.count} 条 · ${st.ms} ms · ${st.message}"
                                else -> "✗ ${st.message}"
                            },
                            color = when {
                                testing -> Palette.Accent
                                st == null -> Palette.TextMuted
                                st.ok -> Palette.Accent
                                else -> Color(0xFFFF9C9C)
                            },
                            fontSize = 11.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    SmallButton(if (testing) "…" else "测试", enabled = !testing) {
                        scope.launch { ExtensionStore.testCustomRepo(context, repoUrl) }
                    }
                    Spacer(Modifier.width(6.dp))
                    SmallButton("删除") {
                        ExtensionStore.removeCustomRepo(context, repoUrl)
                    }
                }
            }
        }
    }

    // 结果提示行**恒定存在**（没有内容时留一行空白）。
    // 以前是 `error?.let { Text }` + `notice?.let { Text }`：安装失败的瞬间在列表
    // 上方凭空多出一个 Text 组，其后的焦点节点会被整段重建，焦点于是跳到别处。
    Spacer(Modifier.height(8.dp))
    Text(
        ExtensionStore.error ?: ExtensionStore.notice.orEmpty(),
        color = if (ExtensionStore.error != null) Color(0xFFFF9C9C) else Palette.Accent,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.fillMaxWidth().heightIn(min = 17.dp),
    )

    // ── 已安装插件区块（集中管理测试与移除，覆盖 Dex 与 Zangetsu JS 扩展） ─────────
    val installedDex = ExtensionStore.installed
    val loadedHandles = ExtensionLoader.handles
    val installedZangetsu = com.aiotvlauncher.data.zangetsu.ZangetsuStore.entries
    val allPlugins = ExtensionStore.plugins
    val installedEntries = remember(installedDex, loadedHandles, installedZangetsu, allPlugins) {
        val byKey = allPlugins.associateBy { it.key }
        val dexRows = installedDex.sortedBy { it.lowercase() }.map { key ->
            val h = loadedHandles.firstOrNull {
                it.sourceKey.equals(key, ignoreCase = true) ||
                    it.simpleName.equals(key, ignoreCase = true) ||
                    it.className.contains(key, ignoreCase = true)
            }
            val catalog = byKey[key]
            val title = catalog?.name
                ?: h?.meta?.get("Name")?.takeIf { it.isNotBlank() }
                ?: h?.simpleName
                ?: key
            val kind = when {
                h != null -> "${h.abi.label} · 已加载"
                else -> "本地插件（未加载）"
            }
            InstalledExtRow(key = key, name = title, kindLabel = kind, isZangetsu = false)
        }
        val zanRows = installedZangetsu.map { entry ->
            InstalledExtRow(
                key = entry.id,
                name = entry.name,
                kindLabel = buildString {
                    append("Zangetsu JS")
                    if (entry.type.isNotBlank()) append(" · ${entry.type}")
                    if (entry.version.isNotBlank()) append(" · v${entry.version}")
                },
                isZangetsu = true,
            )
        }
        dexRows + zanRows
    }

    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionLabel("已安装插件（${installedEntries.size} 个）")
        if (installedEntries.isNotEmpty()) {
            SmallButton(
                if (ExtensionStore.testingInstalled.isEmpty()) "测试全部已装" else "测试中…",
                enabled = ExtensionStore.testingInstalled.isEmpty(),
            ) {
                scope.launch { ExtensionStore.testAllInstalled(context) }
            }
        }
    }
    if (installedEntries.isEmpty()) {
        Caption("暂未安装任何扩展插件。可在下方列表中按需安装，或点击上方「安装 APK 扩展」手动导入。")
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            installedEntries.forEach { item ->
                val testing = item.key in ExtensionStore.testingInstalled
                val st = ExtensionStore.installedTestStatus[item.key]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Glass)
                        .border(1.dp, Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.name,
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                testing -> "${item.kindLabel} · 正在测试接口连通性…"
                                st == null -> "${item.kindLabel} · 未测试"
                                st.ok -> "✓ ${st.message} · ${st.ms} ms · ${item.kindLabel}"
                                else -> "✗ ${st.message} · ${item.kindLabel}"
                            },
                            color = when {
                                testing -> Palette.Accent
                                st?.ok == true -> Palette.FocusGreen
                                st?.ok == false -> Color(0xFFFF9C9C)
                                else -> Palette.TextMuted
                            },
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    SmallButton(if (testing) "测试中…" else "测试", enabled = !testing) {
                        scope.launch { ExtensionStore.testInstalled(context, item.key, item.isZangetsu) }
                    }
                    Spacer(Modifier.width(8.dp))
                    SmallButton("移除", enabled = !testing) {
                        ExtensionStore.removeByKey(context, item.key, item.name, item.isZangetsu)
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))
    SectionLabel(
        "插件列表（${base.size} 条可见 · 已装 ${ExtensionStore.installedAll.size} 个）"
    )

    // ── 搜索 + 成人源开关 ──────────────────────────────────────────────
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SmallButton(if (keyword.isBlank()) "搜索插件" else "搜索：$keyword") { searchPanel = true }
        if (keyword.isNotBlank()) SmallButton("清除搜索") { keyword = "" }
        if (unlocked) {
            SmallButton(if (showNsfw) "✓ 显示成人源" else "显示成人源") {
                ExtensionStore.setShowNsfw(context, !showNsfw)
            }
        }
    }
    Spacer(Modifier.height(10.dp))

    // ── 来源分组 ──────────────────────────────────────────────────────
    SectionLabel("按来源分组")
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        groups.forEach { (id, label, count) ->
            GroupChip(
                label = "$label  $count",
                selected = group == id && keyword.isBlank(),
                onClick = {
                    keyword = ""
                    group = id
                },
            )
        }
    }
    Spacer(Modifier.height(10.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (keyword.isBlank()) "当前：${groups.firstOrNull { it.first == group }?.second ?: "全部"} · " +
                "第 ${currentPage + 1}/$pageCount 页 · 共 ${filtered.size} 条"
            else "搜索「$keyword」· 第 ${currentPage + 1}/$pageCount 页 · 共 ${filtered.size} 条",
            color = Palette.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.width(12.dp))
        SmallButton("‹ 上一页") { if (currentPage > 0) page = currentPage - 1 }
        Spacer(Modifier.width(6.dp))
        SmallButton("下一页 ›") { if (currentPage < pageCount - 1) page = currentPage + 1 }
    }
    Spacer(Modifier.height(8.dp))

    if (base.isEmpty() && !ExtensionStore.loading) {
        Caption(
            "还没有列表。点上面的「刷新插件列表」，或在下面的「自定义仓库」里加一个源。"
        )
    } else if (filtered.isEmpty()) {
        Caption(
            when {
                keyword.isNotBlank() -> "没有名字匹配「$keyword」的插件。点「清除搜索」回到分组列表。"
                group == GROUP_NSFW && !showNsfw -> "成人源已隐藏。点上面的「显示成人源」后这里才会列出条目。"
                else -> "这个来源暂时没有条目，换个分组看看。"
            }
        )
    }

    // 只渲染当前页（最多 PAGE_SIZE 行）；行本身不进焦点树，焦点落在按钮上。
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pageItems.forEach { p ->
            val installed = p.key in ExtensionStore.installedAll
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .border(1.dp, Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        buildString {
                            append(p.name)
                            if (p.version > 1) append("  v${p.version}")
                            if (p.nsfw) append("  · NSFW")
                        },
                        color = Palette.TextPrimary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(
                            p.repoName?.let { "来源 · $it" },
                            p.description.takeIf { it.isNotBlank() },
                            p.tvTypes.takeIf { it.isNotBlank() },
                            p.authors.takeIf { it.isNotBlank() }?.let { "by $it" },
                        ).joinToString(" · ").ifBlank { p.url.substringAfter("://").take(60) },
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                // ── 每行**恒定**是同一个可聚焦按钮，只改文案 / 颜色 / 使能 ──────────
                // 以前这里按状态切组件（安装中 → Text、仅索引 → Text、否则按钮）：
                // 点「安装」的瞬间按钮被换成一段 Text，焦点目标从组合树里消失，
                // 系统就把焦点甩到最近的邻居上——用户实测跳到过「关于与赞助」和搜索放大镜。
                // 现在四种状态共用同一个 SmallButton 节点，焦点不移位。
                val installing = ExtensionStore.busy == p.key
                val label = when {
                    installing -> "安装中…"
                    installed -> "移除"
                    !p.installable -> "仅索引"
                    else -> "安装"
                }
                SmallButton(label, enabled = !installing && (installed || p.installable)) {
                    when {
                        installed -> {
                            if (p.ext == "js") {
                                com.aiotvlauncher.data.zangetsu.ZangetsuStore.remove(context, p.key)
                                ExtensionStore.notice = "已移除 ${p.name}"
                            } else {
                                ExtensionStore.remove(context, p)
                            }
                        }
                        p.installable -> scope.launch { ExtensionStore.install(context, p) }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionLabel("已加载的扩展")
    SettingRow("运行状态", ExtensionLoader.status)
    SettingRow(
        "扩展列表",
        ExtensionLoader.handles.joinToString { "${it.simpleName}(${it.abi.label})" }.ifBlank { "无" },
    )
    ExtensionLoader.error?.let { SettingRow("最近错误", it) }

    if (apkPanel) {
        TextInputPanel(
            title = "安装 APK 扩展（Aniyomi / Mihon）",
            hint = "填扩展 apk 的直链。示例：" +
                "https://raw.githubusercontent.com/aniyomiorg/aniyomi-extensions/repo/apk/aniyomi-all.jellyfin-v14.17.apk",
            label = "APK 地址",
            initial = "",
            onDismiss = { apkPanel = false },
            onSubmit = { v ->
                apkPanel = false
                scope.launch { ExtensionStore.installApk(context, v) }
            },
        )
    }

    if (repoPanel) {
        TextInputPanel(
            title = "添加扩展仓库地址（支持多条）",
            hint = "填 CloudStream (repo.json / plugins.json)、Aniyomi / Mihon (index.min.json / index.pb) 或 Zangetsu 仓库地址，支持换行一次粘贴多条。",
            label = "仓库地址",
            initial = "",
            multiLine = true,
            onDismiss = { repoPanel = false },
            onSubmit = { v ->
                repoPanel = false
                val added = ExtensionStore.addCustomRepo(context, v)
                if (added > 0) {
                    repo = ExtensionStore.repoUrl(context)
                    scope.launch { ExtensionStore.refresh(context) }
                }
            },
        )
    }

    if (searchPanel) {
        TextInputPanel(
            title = "搜索扩展插件",
            hint = "按插件名 / 内部名 / 简介 / 来源名过滤，例如「anime」「zangetsu」。留空保存即清除。",
            label = "插件名",
            initial = keyword,
            onDismiss = { searchPanel = false },
            onSubmit = { v ->
                searchPanel = false
                keyword = v.trim()
                if (v.isNotBlank()) group = GROUP_ALL
            },
        )
    }
}

private const val PAGE_SIZE = 40
private const val GROUP_ALL = "all"
private const val GROUP_NSFW = "nsfw"

/** 分组顺序即 UI 顺序：zangetsu / keiyoushi / cloud 各归各家，NSFW 独立。 */
private val GROUPS = listOf(
    "cloud" to "CloudStream",
    "zangetsu" to "Zangetsu",
    "keiyoushi" to "Keiyoushi",
    "yuzono" to "Yūzōnō",
    "phisher" to "Phisher98",
    "cnc" to "CNCVerse",
    "aniyomi" to "Aniyomi/Mihon",
    GROUP_NSFW to "NSFW（成人）",
)

/** nsfw 优先单独一组；两个 Zangetsu 仓合并；无 repoId 的 .cs3 归 CloudStream。 */
private fun groupOf(p: ExtensionStore.Plugin): String = when {
    p.nsfw -> GROUP_NSFW
    p.repoId == "spyou" || p.repoId == "spyhell" -> "zangetsu"
    p.repoId != null -> p.repoId
    p.apk -> "aniyomi"
    p.ext == "js" -> "zangetsu"
    else -> "cloud"
}

private data class InstalledExtRow(
    val key: String,
    val name: String,
    val kindLabel: String,
    val isZangetsu: Boolean,
)

@Composable
private fun GroupChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        corner = 10.dp,
        focusedScale = 1.04f,
        baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
        focusedColor = if (selected) Palette.TextPrimary else Color(0x33FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (selected) Palette.Ink else Palette.TextPrimary,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}
