package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.reader.LegadoImport
import com.aiotvlauncher.data.reader.LocalBooks
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.data.reader.builtin.BuiltinSites
import com.aiotvlauncher.data.reader.legado.LegadoReaderSource
import com.aiotvlauncher.data.reader.legado.LegadoSelfCheck
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 → 书源（小说 / 漫画）。
 *
 * ## 为什么和「片源接入」分开
 * 视频源和书源的配置语义不同：视频要清晰度/解析服务，书要章节抽取。
 * 混在一页会让用户找不到东西。放在「数据源」分组下、单独一页。
 *
 * ## 三类书源
 * - **本地 TXT**：填文件路径或 http 直链，自动分章（[com.aiotvlauncher.data.reader.TxtReaderSource]）
 * - **苹果CMS 站点**：填域名，章节地址在 `vod_play_url` 里，正文从网页抽
 * - **Legado 书源**：粘贴 yckceo 那类站点给的 JSON，规则完全由源自带
 *
 * ## 导入为什么用「粘贴」而不是「选文件」
 * TV 上没有文件管理器，用遥控器选文件比粘贴还难。
 * 用户的实际动线是：手机浏览器打开书源站 → 复制 JSON → 在电视上粘贴。
 * （本机的输入浮层还带扫码远程输入，手机直接打字传过来更省事。）
 */
@Composable
internal fun ReaderSourcePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var dialog by remember { mutableStateOf<ReaderField?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    /** 正在测试连接的内置源 key（null = 没有在测）。 */
    var testingKey by remember { mutableStateOf<String?>(null) }
    /** 是否打开「本地 TXT」面板（扫描 + 文件选择）。 */
    var showLocal by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<LocalBooks.Found>>(emptyList()) }
    var needsStoragePerm by remember { mutableStateOf(false) }

    // 系统文件选择器：content:// 授权是临时的，导入时会复制进私有目录，见 LocalBooks
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val name = queryDisplayName(context, uri)
            scope.launch {
                val r = withContext(Dispatchers.IO) {
                    LocalBooks.importInto(context, name, uri.toString())
                }
                r.onSuccess { loc ->
                    ReaderHub.importTxtBook(context, name, loc)
                    result = "已导入《$name》，书架里可以看到"
                    showLocal = false
                }.onFailure {
                    result = "导入失败：${it.message}"
                }
            }
        }
    }

    LaunchedEffect(ReaderHub.activeKey) { result = null }

    val active = ReaderHub.active
    val ready = active.ready
    // 内置书源（站点型 + 随包导入的 Legado 源）只在解锁后展示；
    // 「添加书源」入口本身始终可见，不受解锁状态影响。
    val unlocked = com.aiotvlauncher.data.gate.HiddenGate.unlocked
    val legadoCount = ReaderHub.sources.count {
        it.origin == ReaderHub.Origin.LEGADO && (unlocked || !ReaderHub.isFactorySource(it))
    }

    // 全网搜源已移除：书源一律由用户自行粘贴 JSON / 填站点地址导入

    Text(
        text = "提示：导入小说或漫画书源后，需前往「设置 → 界面与桌面 → 功能插件」安装官方「阅读」扩展插件，顶栏才会显示阅读页面并可使用。",
        color = Palette.Warn,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        modifier = Modifier
            .fillMaxWidth()
            .background(Palette.Warn.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
    Spacer(Modifier.height(10.dp))

    SectionLabel("书源")
    Caption(
        "阅读模块支持小说与漫画。本地 TXT 填文件地址即可（自动分章）；" +
            "站点源填苹果CMS 域名；点「＋ 添加书源」粘贴 Legado 书源 JSON 即可，" +
            "规则完全按源自带的走。"
    )
    Spacer(Modifier.height(12.dp))

    // 源列表（可横向滚动的胶囊）
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallButton("＋ 本地 TXT") { showLocal = true }
            Spacer(Modifier.width(2.dp))
            SmallButton("＋ 小说站") { dialog = ReaderField.SITE_URL_NOVEL }
            Spacer(Modifier.width(2.dp))
            SmallButton("＋ 漫画站") { dialog = ReaderField.SITE_URL_COMIC }
            Spacer(Modifier.width(2.dp))
            SmallButton("＋ 添加书源") { dialog = ReaderField.LEGADO_JSON }
            Spacer(Modifier.width(2.dp))
            // LNReader 是"装扩展 → 变成书源"，管理入口在单独一页，这里只做跳转
            Spacer(Modifier.width(2.dp))
            SmallButton("＋ 轻小说扩展") {
                com.aiotvlauncher.ui.shell.AppNav.goSettings("轻小说扩展")
            }
            if (!active.builtin) {
                Spacer(Modifier.width(2.dp))
                SmallButton("删除当前") {
                    ReaderHub.remove(context, active.key)
                    result = "已删除「${active.name}」"
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 内置书源：随包发布、结构对齐过，开箱即用；只在解锁高级模式后展示
    if (unlocked) {
        BuiltinSection(
            onPick = { key ->
            ReaderHub.setActive(context, key)
            result = "已切换到「${ReaderHub.sources.firstOrNull { it.key == key }?.name}」"
        },
        onTest = { key ->
            // 同一时间只跑一个：电视上并发请求会互相拖慢，看起来像"都超时"
            if (testingKey == null) {
                testingKey = key
                scope.launch {
                    val nm = ReaderHub.sources.firstOrNull { it.key == key }?.name.orEmpty()
                    val src = ReaderHub.source(key)
                    result = if (src == null) {
                        "「$nm」不可用"
                    } else {
                        src.test().fold(
                            { "「$nm」：$it" },
                            { "「$nm」：失败 · ${it.message}" },
                        )
                    }
                    testingKey = null
                }
            }
        },
            testingKey = testingKey,
        )
    }

    Spacer(Modifier.height(16.dp))

    // 当前源下的条目
    SourceChips(unlocked = unlocked) { key ->
        ReaderHub.setActive(context, key)
        result = "已切换到「${ReaderHub.sources.firstOrNull { it.key == key }?.name}」"
    }

    Spacer(Modifier.height(16.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        SmallButton(if (testing) "测试中…" else "测试连接") {
            if (!testing) {
                testing = true
                scope.launch {
                    val src = ReaderHub.source()
                    result = when {
                        !ready -> ReaderHub.unavailableReason() ?: "这个源还没配置完整"
                        src == null -> "源不可用"
                        else -> src.test().fold({ it }, { "失败：${it.message}" })
                    }
                    testing = false
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        result?.let {
            Text(it, color = Palette.TextSecondary, fontSize = 12.sp, lineHeight = 18.sp)
        }
    }

    Spacer(Modifier.height(20.dp))

    if (unlocked || !ReaderHub.isFactorySource(active)) {
    SectionLabel("当前源")
        SettingRow("名称", active.name)
        SettingRow(
            "类型",
            when (active.kind) {
                MediaKind.COMIC -> "漫画"
                else -> "小说"
            },
        )
        SettingRow(
            "种类",
            when (active.origin) {
                ReaderHub.Origin.TXT -> "本地 / 远程 TXT"
                ReaderHub.Origin.LOCAL_COMIC -> "本地导入漫画（CBZ / ZIP / PDF）"
                ReaderHub.Origin.SITE -> "苹果CMS 站点"
                ReaderHub.Origin.LEGADO -> "Legado 书源（规则导入）"
                ReaderHub.Origin.BUILTIN -> "自定义书源"
                ReaderHub.Origin.LNREADER -> "LNReader 扩展（JS 插件）"
            },
        )
        SettingRow(
            "地址",
            active.location.ifBlank { "未填写（必填）" },
            onClick = {
                dialog = when (active.origin) {
                    ReaderHub.Origin.TXT -> ReaderField.TXT_PATH
                    ReaderHub.Origin.LOCAL_COMIC -> null
                    ReaderHub.Origin.LEGADO -> ReaderField.LEGADO_JSON
                    ReaderHub.Origin.SITE -> ReaderField.SITE_URL_NOVEL
                    // 内置源的地址是随包固定的，不给改；LNReader 扩展由仓库管理
                    ReaderHub.Origin.BUILTIN -> null
                    ReaderHub.Origin.LNREADER -> null
                }
            },
        )
        if (active.origin == ReaderHub.Origin.LEGADO) {
            ReaderHub.legadoSources[active.key]?.let { book ->
                SettingRow("分组", book.group.ifBlank { "未分组" })
                SettingRow("书源类型", if (book.isComic) "漫画" else "文本")
                val limits = runCatching { LegadoReaderSource(book).limitations() }.getOrDefault(emptyList())
                if (limits.isNotEmpty()) {
                    SettingRow("已知限制", limits.joinToString("；"))
                }
                // 「启用」以前只是个只读文字，看着像开关却点不动 —— 现在真能切
                SettingRow(
                    label = "启用",
                    value = if (book.enabled) "是 · 点此禁用" else "已禁用 · 点此启用",
                    onClick = {
                        ReaderHub.setEnabled(context, active.key, !book.enabled)
                        result = if (book.enabled) "已禁用「${book.name}」" else "已启用「${book.name}」"
                    },
                )
            }
        }

    }
    if (legadoCount > 0) {
        Spacer(Modifier.height(20.dp))
        SectionLabel("已导入的书源（$legadoCount）")
        Caption("点一下切换。长按/删除键可移除；这里也支持批量清理失效源。")
        Spacer(Modifier.height(8.dp))
        ImportedList(
            unlocked = unlocked,
            onPick = { key ->
                ReaderHub.setActive(context, key)
                result = "已切换到「${ReaderHub.sources.firstOrNull { it.key == key }?.name}」"
            },
            onRemove = { key ->
                val nm = ReaderHub.sources.firstOrNull { it.key == key }?.name ?: ""
                ReaderHub.remove(context, key)
                result = "已删除「$nm」"
            },
        )
    }

    Spacer(Modifier.height(14.dp))
    Caption(
        "TXT 地址支持 content:// （系统文件选择器的分享链接）、file:// 与 http(s) 直链。\n" +
            "Legado 书源来自社区公开分享，App 不内置任何书源；书源失效、需要登录、" +
            "需要 WebView 解密的规则都会如实在「已知限制」里标出来。\n" +
            "本模块不破解付费章节，是否可读取决于书源规则与站点本身。"
    )

    // 输入弹窗
    dialog?.let { field ->
        val spec = field.describe(active)
        TextInputPanel(
            title = spec.title,
            hint = spec.hint,
            label = spec.label,
            initial = spec.initial,
            multiLine = spec.multiLine,
            selectAllOnOpen = !spec.multiLine,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                when (field) {
                    ReaderField.TXT_PATH -> {
                        if (value.isNotBlank()) {
                            ReaderHub.upsertTxt(context, "", value.trim())
                            result = "已添加 TXT 书源"
                        }
                    }
                    ReaderField.SITE_URL_NOVEL, ReaderField.SITE_URL_COMIC -> {
                        val kind = if (field == ReaderField.SITE_URL_COMIC) MediaKind.COMIC else MediaKind.NOVEL
                        if (value.isNotBlank()) {
                            ReaderHub.addSiteSource(context, "", value.trim(), kind)
                            result = "已添加站点书源，可点「测试连接」验证"
                        }
                    }
                    ReaderField.LEGADO_JSON -> {
                        if (value.isNotBlank()) {
                            val r = ReaderHub.importLegado(context, value)
                            result = if (r.ok) {
                                buildString {
                                    append("已导入 ${r.sources.size} 个书源")
                                    if (r.skipped.isNotEmpty()) {
                                        append("，跳过 ${r.skipped.size} 条")
                                    }
                                }
                            } else {
                                r.error ?: "导入失败"
                            }
                        }
                    }
                }
                dialog = null
            },
        )
    }

    // 本地 TXT 面板
    if (showLocal) {
        // 打开面板时先扫一次；扫描是 IO，别放主线程
        LaunchedEffect(showLocal) {
            if (showLocal) {
                scanning = true
                val r = withContext(Dispatchers.IO) { LocalBooks.scanWithState(context) }
                found = r.files
                needsStoragePerm = r.needsPermission
                scanning = false
            }
        }
        LocalTxtPanel(
            onDismiss = { showLocal = false },
            onPickFile = { picker.launch(arrayOf("text/plain")) },
            found = found,
            scanning = scanning,
            needsPermission = needsStoragePerm,
            onGrant = { LocalBooks.openStorageSettings(context) },
            onRescan = {
                scope.launch {
                    scanning = true
                    val r = withContext(Dispatchers.IO) { LocalBooks.scanWithState(context) }
                    found = r.files
                    needsStoragePerm = r.needsPermission
                    scanning = false
                }
            },
            onImport = { f ->
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        LocalBooks.importInto(context, f.name, f.location)
                    }
                    r.onSuccess { loc ->
                        ReaderHub.importTxtBook(context, f.name, loc)
                        result = "已导入《${f.name}》"
                        showLocal = false
                    }.onFailure {
                        result = "导入失败：${it.message}"
                    }
                }
            },
        )
    }
}

/**
 * 当前所有书源的胶囊列表（Legado 源按分组排在后面）。
 *
 * 只列 [ReaderHub.sourceBar]：本地导入的 txt 是自己的书架上的一本书，
 * 不该混进"书源"列表（那会让用户以为每本书都是一个源）。
 */
@Composable
private fun SourceChips(unlocked: Boolean, onPick: (String) -> Unit) {
    val list = ReaderHub.sourceBar().filter { unlocked || !ReaderHub.isFactorySource(it) }
    LazyColumn(
        modifier = Modifier.fillMaxWidth().height(if (list.size > 8) 176.dp else (list.size * 40 + 8).dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(list, key = { it.key }) { e ->
            val selected = e.key == ReaderHub.activeKey
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 12.dp,
                focusedScale = 1.01f,
                baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
                focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusGreen,
                onClick = { onPick(e.key) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        e.name,
                        color = if (selected) Palette.Ink else Palette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val tag = when (e.origin) {
                        ReaderHub.Origin.TXT -> "TXT"
                        ReaderHub.Origin.LOCAL_COMIC -> "本地漫画"
                        ReaderHub.Origin.SITE -> "站点"
                        ReaderHub.Origin.LEGADO -> if (e.kind == MediaKind.COMIC) "书源·漫画" else "书源"
                        ReaderHub.Origin.BUILTIN -> "扩展"
                        ReaderHub.Origin.LNREADER -> "轻小说"
                    }
                    Text(
                        tag,
                        color = if (selected) Color(0x99000000) else Palette.TextMuted,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

/** 已导入（Legado）源的管理列表：点切换，右侧删除。 */
@Composable
private fun ImportedList(
    unlocked: Boolean,
    onPick: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf<String?>(null) }

    // 每个源的自检结果。key → 四步可用性
    var probes by remember { mutableStateOf<Map<String, LegadoSelfCheck.Probe>>(emptyMap()) }
    var probing by remember { mutableStateOf<String?>(null) }

    val imported = ReaderHub.sources.filter {
        it.origin == ReaderHub.Origin.LEGADO && (unlocked || !ReaderHub.isFactorySource(it))
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        imported.forEach { e ->
            val book = ReaderHub.legadoSources[e.key]
            val probe = probes[e.key]
            Row(verticalAlignment = Alignment.CenterVertically) {
                FocusableTile(
                    modifier = Modifier.weight(1f),
                    corner = 12.dp,
                    focusedScale = 1.01f,
                    baseColor = Color(0x12FFFFFF),
                    focusedColor = Color(0x26FFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusGreen,
                    onClick = { expanded = if (expanded == e.key) null else e.key },
                ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                e.name,
                                color = Palette.TextPrimary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            // 自检的结果直接标在这里：用户不用点进去就知道能不能读
                            if (probe != null) {
                                Text(
                                    when {
                                        probe.readable -> "可读 ✓  ${probe.tocCount} 章"
                                        probe.searchOk -> "部分可用"
                                        else -> "不可用"
                                    },
                                    color = when {
                                        probe.readable -> Color(0xFF7FD08A)
                                        probe.searchOk -> Palette.Warm
                                        else -> Color(0xFFE06C6C)
                                    },
                                    fontSize = 10.sp,
                                )
                            } else {
                                Text(
                                    buildString {
                                        append(if (e.kind == MediaKind.COMIC) "漫画" else "小说")
                                        if (book != null && !book.enabled) append(" · 已禁用")
                                        if (book != null && !book.canSearch) append(" · 无搜索")
                                    },
                                    color = Palette.TextMuted,
                                    fontSize = 10.sp,
                                )
                            }
                        }
                        if (expanded == e.key) {
                            val limits = book?.let {
                                runCatching { LegadoReaderSource(it).limitations() }.getOrDefault(emptyList())
                            }.orEmpty()
                            Text(
                                "地址：${e.location}",
                                color = Palette.TextMuted,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            if (limits.isNotEmpty()) {
                                Text(
                                    "限制：${limits.joinToString("；")}",
                                    color = Palette.Warm,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                            probe?.let { p ->
                                val steps = buildList {
                                    add("搜索" + if (p.searchOk) "✓${p.searchCount}" else "✗")
                                    add("详情" + if (p.detailOk) "✓" else "✗")
                                    add("目录" + if (p.tocOk) "✓${p.tocCount}" else "✗")
                                    add("正文" + if (p.contentOk) "✓" else "✗")
                                }
                                Text(
                                    "自检：${steps.joinToString("  ")}",
                                    color = if (p.readable) Color(0xFF7FD08A) else Palette.Warm,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                                p.firstFailure?.let {
                                    Text(
                                        "卡在：$it",
                                        color = Color(0xFFE06C6C),
                                        fontSize = 10.sp,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                SmallButton("启用") { onPick(e.key) }
                if (book != null) {
                    Spacer(Modifier.width(6.dp))
                    SmallButton(if (book.enabled) "禁用" else "恢复") {
                        ReaderHub.setEnabled(ctx, e.key, !book.enabled)
                    }
                }
                Spacer(Modifier.width(6.dp))
                SmallButton(if (probing == e.key) "检测中" else "自检") {
                    // 串行自检：同时打多个源的网络会让电视上的请求互相拖慢
                    if (probing == null) {
                        val src = ReaderHub.source(e.key)
                        if (src is LegadoReaderSource) {
                            probing = e.key
                            scope.launch {
                                val p = runCatching { LegadoSelfCheck.probe(src) }.getOrDefault(
                                    LegadoSelfCheck.Probe(firstFailure = "自检异常")
                                )
                                probes = probes + (e.key to p)
                                probing = null
                            }
                        }
                    }
                }
                Spacer(Modifier.width(6.dp))
                SmallButton("删除") { onRemove(e.key) }
            }
        }
    }
}

/** 需要弹输入框的字段。 */
private enum class ReaderField {
    TXT_PATH,
    SITE_URL_NOVEL,
    SITE_URL_COMIC,
    LEGADO_JSON,
    ;

    fun describe(active: ReaderHub.Entry): FieldSpec = when (this) {
        TXT_PATH -> FieldSpec(
            title = "TXT 文件地址",
            hint = "支持 http(s) 直链，或系统文件选择器给出的 content:// 地址。导入后会自动分章。",
            label = "文件地址",
            initial = "",
        )
        SITE_URL_NOVEL -> FieldSpec(
            title = "小说站地址",
            hint = "填苹果CMS 站点域名，如 https://example.com。接口路径默认 /api.php/provide/vod/。",
            label = "站点地址",
            initial = if (active.origin == ReaderHub.Origin.SITE) active.location else "",
        )
        SITE_URL_COMIC -> FieldSpec(
            title = "漫画站地址",
            hint = "同小说站，只是章节内容按图片解析。",
            label = "站点地址",
            initial = if (active.kind == MediaKind.COMIC && active.origin == ReaderHub.Origin.SITE) {
                active.location
            } else "",
        )
        LEGADO_JSON -> FieldSpec(
            title = "导入 Legado 书源",
            hint = "把你从书源站复制的 JSON 粘贴进来（可以是一条，也可以是整个合集数组）。" +
                "支持点「手机输入」扫码后在手机上粘贴。重复导入同一个书源会覆盖旧规则。",
            label = "书源 JSON",
            initial = "",
            multiLine = true,
        )
    }
}

/** 一个输入弹窗需要的信息。 */
private data class FieldSpec(
    val title: String,
    val hint: String,
    val label: String,
    val initial: String,
    val multiLine: Boolean = false,
)

// ═════════════════════ 内置书源 ═════════════════════

/**
 * 内置书源列表。
 *
 * 与"导入的 Legado 书源"分开显示是刻意的：
 * 内置源是**我们维护的**，出问题是我们的事；Legado 源是**用户导入的**，
 * 失效了要用户自己换一个。混在一起会让人分不清该找谁。
 */
@Composable
private fun BuiltinSection(
    onPick: (String) -> Unit,
    onTest: (String) -> Unit,
    testingKey: String?,
) {
    // 开源空壳版不预置任何书源
}

// ═════════════════════ 本地 TXT ═════════════════════

/**
 * 本地 TXT 选择面板。
 *
 * 为什么不是"手打路径"：电视上遥控器输入长路径几乎不可行。
 * 这里给两条路：扫描常见目录（一本书常在 Downloads）+ 系统文件选择器（任意位置）。
 * 两个入口都指向同一个动作：**复制进应用私有目录后入库**（见 [LocalBooks]）。
 */
@Composable
private fun LocalTxtPanel(
    onDismiss: () -> Unit,
    onPickFile: () -> Unit,
    found: List<LocalBooks.Found>,
    scanning: Boolean,
    needsPermission: Boolean,
    onGrant: () -> Unit,
    onRescan: () -> Unit,
    onImport: (LocalBooks.Found) -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xF00D0D10))
                .padding(horizontal = 64.dp, vertical = 36.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("导入本地 TXT", color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                SmallButton("关闭") { onDismiss() }
            }
            Spacer(Modifier.height(8.dp))
            Caption(
                "会扫描「下载 / 文档 / 书籍」目录里的 .txt，也可以从任意位置挑文件。" +
                    "选中的文件会复制到应用私有目录，之后即使原文件被删也能继续读。"
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallButton("从文件管理器选") { onPickFile() }
                SmallButton(if (scanning) "扫描中…" else "重新扫描") { if (!scanning) onRescan() }
                if (needsPermission) {
                    SmallButton("授权访问文件") { onGrant() }
                }
            }
            if (needsPermission) {
                Spacer(Modifier.height(10.dp))
                ReaderHintLine(
                    "还没拿到「访问所有文件」权限，所以只扫到应用自己目录里的书。" +
                        "点「授权访问文件」去系统设置里打开，回来再点「重新扫描」就能看到下载目录了。" +
                        "（不想授权也可以：用「从文件管理器选」单独挑一个文件。）"
                )
            }
            Spacer(Modifier.height(12.dp))
            when {
                scanning -> ReaderHintLine("正在扫描…")
                found.isEmpty() -> ReaderHintLine(
                    "没有找到 .txt。把小说放进「下载」目录后点「重新扫描」，" +
                        "或用「从文件管理器选」直接挑文件。"
                )
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(found, key = { it.location }) { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FocusableTile(
                                modifier = Modifier.weight(1f),
                                corner = 12.dp,
                                focusedScale = 1.01f,
                                baseColor = Color(0x12FFFFFF),
                                focusedColor = Color(0x26FFFFFF),
                                borderColor = Color.Transparent,
                                focusedBorderColor = Palette.FocusGreen,
                                onClick = { onImport(f) },
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        f.name,
                                        color = Palette.TextPrimary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        buildString {
                                            append(f.sizeText)
                                            if (f.hint.isNotBlank()) append(" · ${f.hint}")
                                        },
                                        color = Palette.TextMuted,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            SmallButton("导入") { onImport(f) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderHintLine(text: String) {
    Text(text, color = Palette.TextSecondary, fontSize = 12.sp, lineHeight = 20.sp)
}

/** 从 `content://` URI 问出文件名。问不到就用时间戳兜底。 */
private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String {
    val proj = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME)
    return runCatching {
        context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
        ?.substringBeforeLast('.')
        ?.takeIf { it.isNotBlank() }
        ?: "本地书籍_${System.currentTimeMillis()}"
}
