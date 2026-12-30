package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.drama.DramaAuthType
import com.aiotvlauncher.data.drama.DramaConfig
import com.aiotvlauncher.data.drama.DramaHub
import com.aiotvlauncher.data.drama.DramaSourceKind
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items

/**
 * 设置 → 片源接入 → 短剧数据源。
 *
 * 两种源用切换胶囊表达，不做成两个页面：用户只需要理解「我现在用哪个」，
 * 不需要理解下面的实现是 SDK 还是 HTTP。
 *
 * 自定义接口字段很多，用一张表列出而不是层层弹窗——TV 上每多一次弹窗就多一次遥控器操作。
 * 每一项点击都复用内置键盘（它是唯一能输 URL/JSON 的入口）。
 */
@Composable
internal fun DramaSourcePage() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { DramaHub.init(context) }
        }
    }

    // 站源注册表：可增删多条，当前条目决定下面的编辑区
    val active = DramaHub.active
    var kind by remember(active.id) { mutableStateOf(active.kind) }
    var custom by remember(active.id) {
        mutableStateOf(active.config ?: DramaConfig(name = active.name))
    }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var syncingQuange by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<DramaField?>(null) }
    /** 是否展开站点模板行。默认收起，避免把设置页撑得太长。 */
    var showPresets by remember { mutableStateOf(false) }
    // 红果登录凭证：导入/退出后刷新展示状态
    var credentialVersion by remember { mutableStateOf(0) }
    var showCredentialDialog by remember { mutableStateOf(false) }
    var showQrLogin by remember { mutableStateOf(false) }
    val credentialState = remember(credentialVersion, active.id) { DramaHub.credentialSummary() }

    LaunchedEffect(active.id) { testResult = null }

    Text(
        text = "提示：导入短剧源后，需前往「设置 → 界面与桌面 → 功能插件」安装官方「短剧」或「红果」扩展插件，顶栏才会显示对应频道并可观看。",
        color = Palette.Warn,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        modifier = Modifier
            .fillMaxWidth()
            .background(Palette.Warn.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
    Spacer(Modifier.height(10.dp))

    SectionLabel("短剧站源")
    Spacer(Modifier.height(6.dp))

    // 站源列表：三列网格紧凑展示全部已添加短剧源，遥控器上下左右直达
    ThreeColGrid(DramaHub.visibleSources) { entry ->
        val selected = entry.id == active.id
        FocusableTile(
            modifier = Modifier.fillMaxWidth(),
            corner = 12.dp,
            focusedScale = 1.02f,
            baseColor = if (selected) Color(0x3322C55E) else Color(0x14FFFFFF),
            focusedColor = Palette.FocusGreenSoft,
            borderColor = if (selected) Palette.FocusGreen else Color.Transparent,
            focusedBorderColor = Palette.FocusGreen,
            onClick = {
                DramaHub.setActive(context, entry.id)
                testResult = "已切换到「${entry.name}」"
            },
        ) {
            Text(
                if (selected) "✓ ${entry.name}" else entry.name,
                color = if (selected) Palette.FocusGreen else Palette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallButton("＋ 自定义") {
            DramaHub.addCustom(context, "", DramaConfig())
            testResult = "已添加自定义站源，请填写接口地址"
        }
        if (active.deletable) {
            val isPreset = active.id.startsWith("preset:") || active.id.startsWith(DramaHub.QUANGE_PREFIX)
            SmallButton(if (isPreset) "禁用当前站源" else "删除当前站源") {
                DramaHub.removeCustom(context, active.id)
                testResult = if (isPreset) {
                    "已禁用「${active.name}」，不会再自动恢复；可在下方单独启用"
                } else {
                    "已删除「${active.name}」"
                }
            }
        }
    }

    // 禁用名单：出厂源删掉后以前会被 ensureDefaults() 自动补回，
    // 现在改成持久禁用，这里给「单独启用 / 全部恢复」两个出口。
    if (DramaHub.disabledPresets.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Text(
            "已禁用的出厂源（${DramaHub.disabledPresets.size}）",
            color = Palette.TextMuted,
            fontSize = 11.sp,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DramaHub.disabledPresets.sorted().forEach { id ->
                SmallButton("启用 ${presetLabel(id)}") {
                    DramaHub.setPresetDisabled(context, id, false)
                    testResult = "已启用「${presetLabel(id)}」"
                }
            }
            SmallButton("恢复全部") {
                DramaHub.restoreDisabledPresets(context)
                testResult = "已恢复全部出厂站源"
            }
        }
    }

    // 站点模板：点一下建一个预配置站源，只需要再填域名
    if (showPresets) {
        Spacer(Modifier.height(14.dp))
        Text(
            "选择一个模板。模板只帮你预填接口风格，域名要自己填——" +
                "这些站的域名换得很勤，写死在代码里下个月就失效了。",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            lineHeight = 17.sp,
        )
        Spacer(Modifier.height(10.dp))
        // 必须用 LazyRow 而不是 Row：8 个模板在 1080p 大屏上一行放不下，
        // Row 溢出到屏幕外后 Compose 的焦点系统会直接跳过这一整行——
        // 装机实测就是这样：模板看得见，但方向键怎么按都focus不到。
        // LazyRow 会跟着焦点自动滚动，这个坑就没了。
        androidx.compose.foundation.lazy.LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(end = 8.dp),
        ) {
            items(com.aiotvlauncher.data.drama.DramaSitePresets.all) { preset ->
                FocusableTile(
                    corner = 14.dp,
                    focusedScale = 1.04f,
                    baseColor = Color(0x14FFFFFF),
                    focusedColor = Color(0x26FFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusGreen,
                    onClick = {
                        DramaHub.addFromPreset(context, preset)
                        testResult = "已添加「${preset.name}」，请填域名后点测试连接"
                        showPresets = false
                    },
                ) {
                    Text(
                        preset.name,
                        color = Palette.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        SmallButton(if (testing) "测试中…" else "测试连接") {
            if (!testing) {
                testing = true
                scope.launch {
                    // 测当前站源：公开源直接用实例；自定义源用「未保存的编辑值」，
                    // 方便先验证再落盘
                    val preview = when (kind) {
                        DramaSourceKind.OPEN_HONGGUO -> DramaHub.source()
                        // HGhub 线路源：不需要配置，直接测「线路 + 列表」这一条链路
                        DramaSourceKind.EDGE -> DramaHub.source()
                        // 黄剧 / 黄豆：同样是零配置内置源，直接测当前 active 的实例
                        DramaSourceKind.HUANGJU, DramaSourceKind.HUANGDOU,
                        DramaSourceKind.LANGUO, DramaSourceKind.HUANGUO_AI,
                        DramaSourceKind.HUANGUO_VIDEO, DramaSourceKind.HUANGUO_LEGACY,
                        DramaSourceKind.QUANGE_JS -> DramaHub.source()
                        DramaSourceKind.MACCMS ->
                            if (custom.baseUrl.isBlank()) null
                            else com.aiotvlauncher.data.drama.MacCmsSource(custom)
                        DramaSourceKind.CUSTOM ->
                            if (custom.baseUrl.isBlank()) null
                            else com.aiotvlauncher.data.drama.CustomDramaSource(custom)
                    }
                    val r = preview?.test()
                    testResult = when {
                        preview == null -> "这个站源还没填接口地址"
                        r == null -> "站源不可用"
                        r.isSuccess -> r.getOrNull()
                        else -> "失败：${r.exceptionOrNull()?.message}"
                    }
                    testing = false
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        if (kind == DramaSourceKind.OPEN_HONGGUO) {
            SmallButton("扫码登录红果") { showQrLogin = true }
            Spacer(Modifier.width(10.dp))
            SmallButton("导入登录凭证") { showCredentialDialog = true }
            Spacer(Modifier.width(10.dp))
            SmallButton(if (DramaHub.strictAccountOnly) "仅账号登录：开" else "仅账号登录：关") {
                DramaHub.strictAccountOnly = !DramaHub.strictAccountOnly
                credentialVersion++
                testResult = if (DramaHub.strictAccountOnly) {
                    "已开启严格模式：必须登录账号才能播放"
                } else {
                    "已关闭严格模式：账号或服务端签发的设备会话均可"
                }
            }
            Spacer(Modifier.width(10.dp))
            SmallButton("退出登录") {
                scope.launch {
                    val r = DramaHub.clearCredential()
                    credentialVersion++
                    testResult = r.fold(
                        { "已清除登录凭证；未授权时播放会给出明确提示" },
                        { "退出失败：${it.message}" },
                    )
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        testResult?.let {
            Text(it, color = Palette.TextSecondary, fontSize = 12.sp)
        }
    }

    Spacer(Modifier.height(20.dp))

    if (kind == DramaSourceKind.OPEN_HONGGUO) {
        SectionLabel("红果账号与授权")
        SettingRow("当前状态", credentialState)
        SettingRow("设备档案", DramaHub.deviceProfilePath() ?: "尚未生成")
        Caption("推荐扫码登录红果或导入 Cookie 授权播放。")
    } else if (kind == DramaSourceKind.MACCMS) {
        SectionLabel("基础")
        EditRow("配置名称", custom.name.ifBlank { "未填写" }) { dialog = DramaField.NAME }
        EditRow("站点地址", custom.baseUrl.ifBlank { "未填写（必填，如 https://example.com）" }) {
            dialog = DramaField.BASE_URL
        }
        EditRow("接口路径", custom.browsePath.ifBlank { "/api.php/provide/vod/" }) {
            dialog = DramaField.BROWSE
        }
        EditRow("分类（可留空）", custom.channelsRaw.ifBlank { "自动从站点的 class 接口读取" }) {
            dialog = DramaField.CHANNELS
        }
    } else {
        SectionLabel("基础")
        EditRow("配置名称", custom.name.ifBlank { "未填写" }) { dialog = DramaField.NAME }
        EditRow("接口根地址", custom.baseUrl.ifBlank { "未填写（必填）" }) { dialog = DramaField.BASE_URL }
        EditRow("请求方式", custom.method) { dialog = DramaField.METHOD }
        EditRow("频道列表", custom.channelsRaw.ifBlank { "未填写（如 hot|热门,new|上新）" }) {
            dialog = DramaField.CHANNELS
        }

        Spacer(Modifier.height(18.dp))
        SectionLabel("接口路径")
        Caption("路径可写相对地址（自动拼到根地址后），也可写完整 URL。支持 {q} {page} {channel} {id} {episode_id} 占位符。")
        Spacer(Modifier.height(8.dp))
        EditRow("浏览路径", custom.browsePath.ifBlank { "如 /api/list?page={page}" }) { dialog = DramaField.BROWSE }
        EditRow("搜索路径", custom.searchPath.ifBlank { "留空则用浏览路径 + q 参数" }) { dialog = DramaField.SEARCH }
        EditRow("详情路径", custom.detailPath.ifBlank { "如 /api/detail?id={id}" }) { dialog = DramaField.DETAIL }
        EditRow("分集路径", custom.episodePath.ifBlank { "留空则用详情路径" }) { dialog = DramaField.EPISODE }
        EditRow("播放路径", custom.playPath.ifBlank { "留空则用详情路径" }) { dialog = DramaField.PLAY }

        Spacer(Modifier.height(18.dp))
        SectionLabel("鉴权")
        EditRow("鉴权方式", custom.authType.label) { dialog = DramaField.AUTH_TYPE }
        EditRow(
            if (custom.authType == DramaAuthType.BEARER) "Token" else "Header 名 / 参数名",
            custom.token.ifBlank { "未填写" },
        ) { dialog = DramaField.TOKEN }
        if (custom.authType == DramaAuthType.HEADER || custom.authType == DramaAuthType.QUERY) {
            EditRow("Header 名 / 参数名", custom.authHeaderName.ifBlank { "未填写" }) {
                dialog = DramaField.AUTH_NAME
            }
        }

        Spacer(Modifier.height(18.dp))
        SectionLabel("固定参数与请求头")
        Caption("每次请求都会带。参数写 k=v&k2=v2；请求头写 k:v，每行一个。")
        Spacer(Modifier.height(8.dp))
        EditRow("固定参数", custom.params.entries.joinToString("&") { "${it.key}=${it.value}" }.ifBlank { "无" }) {
            dialog = DramaField.PARAMS
        }
        EditRow("固定请求头", custom.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }.ifBlank { "无" }) {
            dialog = DramaField.HEADERS
        }

        Spacer(Modifier.height(18.dp))
        SectionLabel("字段映射（返回格式不一致时用）")
        Caption(
            "列表路径支持点号表达式：data.list / result.items。留空会自动尝试 " +
                "data.list、result.items、list、items、records 等常见路径。"
        )
        Spacer(Modifier.height(8.dp))
        EditRow("列表路径", custom.fields.listPath.ifBlank { "自动识别" }) { dialog = DramaField.LIST_PATH }
        EditRow("分集列表路径", custom.fields.episodeListPath.ifBlank { "自动识别" }) { dialog = DramaField.EP_LIST_PATH }
        EditRow("播放列表路径", custom.fields.streamListPath.ifBlank { "自动识别" }) { dialog = DramaField.STREAM_LIST_PATH }
        EditRow("ID 字段", custom.fields.id) { dialog = DramaField.ID_FIELD }
        EditRow("标题字段", custom.fields.title) { dialog = DramaField.TITLE_FIELD }
        EditRow("封面字段", custom.fields.cover) { dialog = DramaField.COVER_FIELD }
        EditRow("简介字段", custom.fields.description) { dialog = DramaField.DESC_FIELD }
        EditRow("集数字段", custom.fields.episodeCount) { dialog = DramaField.COUNT_FIELD }
        EditRow("播放地址字段", custom.fields.streamUrl) { dialog = DramaField.URL_FIELD }
        EditRow("清晰度字段", custom.fields.streamQuality) { dialog = DramaField.QUALITY_FIELD }
    }

    // ───── 输入弹窗 ─────
    dialog?.let { field ->
        val (title, initial, hint) = field.describe(custom)
        TextInputPanel(
            title = title,
            hint = hint,
            label = field.label,
            initial = initial,
            multiLine = field == DramaField.HEADERS || field == DramaField.PARAMS,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                custom = field.apply(custom, value)
                // 以前这里只处理 CUSTOM，MACCMS 的地址根本存不下去——
                // 装机实测：填了域名、测试连接也成功了，但短剧页仍提示"还没填接口地址"。
                // 两种非公开源都要落盘。
                if (active.kind != DramaSourceKind.OPEN_HONGGUO) {
                    DramaHub.updateCustom(context, active.id, custom.name, custom)
                }
                dialog = null
            },
        )
    }

    // 登录凭证独立成一张输入面板：它是身份信息，绝不能写进站源配置里跟着导出/备份走。
    if (showCredentialDialog) {
        TextInputPanel(
            title = "导入红果登录凭证",
            hint = "粘贴已登录红果的完整 Cookie，或 sessionid=xxx，或裸 32 位 sessionid",
            label = "登录凭证",
            initial = "",
            multiLine = true,
            onDismiss = { showCredentialDialog = false },
            onSubmit = { value ->
                val ok = DramaHub.importCredential(value)
                credentialVersion++
                testResult = if (ok) {
                    "登录凭证已保存，凭证状态：" + DramaHub.credentialSummary()
                } else {
                    "凭证格式不对：需要 Cookie 串、sessionid=xxx 或 32 位 sessionid"
                }
                showCredentialDialog = false
            },
        )
    }

    // 扫码登录浮层：成功后凭证已写入 HgCredentialStore，关掉时刷新状态行。
    if (showQrLogin) {
        HongguoQrLoginPanel(
            onDismiss = {
                showQrLogin = false
                credentialVersion++
            },
        )
    }
}

/** 可编辑字段枚举：比十几个 boolean 弹窗状态干净。 */
private enum class DramaField(val label: String) {
    NAME("配置名称"),
    BASE_URL("根地址"),
    METHOD("请求方式"),
    CHANNELS("频道列表"),
    BROWSE("浏览路径"),
    SEARCH("搜索路径"),
    DETAIL("详情路径"),
    EPISODE("分集路径"),
    PLAY("播放路径"),
    AUTH_TYPE("鉴权方式"),
    TOKEN("Token"),
    AUTH_NAME("Header 名"),
    PARAMS("固定参数"),
    HEADERS("固定请求头"),
    LIST_PATH("列表路径"),
    EP_LIST_PATH("分集列表路径"),
    STREAM_LIST_PATH("播放列表路径"),
    ID_FIELD("ID 字段"),
    TITLE_FIELD("标题字段"),
    COVER_FIELD("封面字段"),
    DESC_FIELD("简介字段"),
    COUNT_FIELD("集数字段"),
    URL_FIELD("播放地址字段"),
    QUALITY_FIELD("清晰度字段"),
    ;

    fun describe(c: DramaConfig): Triple<String, String, String> = when (this) {
        NAME -> Triple("配置名称", c.name, "给自己看的备注名，随便填")
        BASE_URL -> Triple(
            "接口根地址",
            c.baseUrl,
            "例如 https://example.com/api。下面的路径会拼到它后面。",
        )
        METHOD -> Triple("请求方式", c.method, "填 GET 或 POST")
        CHANNELS -> Triple(
            "频道列表",
            c.channelsRaw,
            "格式 id|名称，逗号分隔。例如 hot|热门,new|上新。留空则只有一个「全部」。",
        )
        BROWSE -> Triple("浏览路径", c.browsePath, "支持 {page} {channel} 占位符")
        SEARCH -> Triple("搜索路径", c.searchPath, "支持 {q} {page} 占位符。留空则用浏览路径")
        DETAIL -> Triple("详情路径", c.detailPath, "支持 {id} 占位符")
        EPISODE -> Triple("分集路径", c.episodePath, "支持 {id} 占位符。留空则用详情路径")
        PLAY -> Triple("播放路径", c.playPath, "支持 {episode_id} {id} 占位符。留空则用详情路径")
        AUTH_TYPE -> Triple(
            "鉴权方式",
            c.authType.name,
            "填 NONE / BEARER / HEADER / QUERY 之一。BEARER 用 Authorization: Bearer <token>；" +
                "HEADER 用自定义请求头；QUERY 拼到 URL 参数里。",
        )
        TOKEN -> Triple("Token / 值", c.token, "鉴权用的 token，或自定义 Header 的值")
        AUTH_NAME -> Triple("Header 名 / 参数名", c.authHeaderName, "例如 X-API-Key 或 key")
        PARAMS -> Triple("固定参数", c.params.entries.joinToString("&") { "${it.key}=${it.value}" }, "格式 k=v&k2=v2")
        HEADERS -> Triple("固定请求头", c.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }, "格式 k:v，每行一个")
        LIST_PATH -> Triple("列表路径", c.fields.listPath, "例如 data.list。留空自动识别")
        EP_LIST_PATH -> Triple("分集列表路径", c.fields.episodeListPath, "例如 data.episodes")
        STREAM_LIST_PATH -> Triple("播放列表路径", c.fields.streamListPath, "例如 data.urls")
        ID_FIELD -> Triple("ID 字段", c.fields.id, "条目唯一 id 的字段名")
        TITLE_FIELD -> Triple("标题字段", c.fields.title, "标题字段名")
        COVER_FIELD -> Triple("封面字段", c.fields.cover, "封面图字段名")
        DESC_FIELD -> Triple("简介字段", c.fields.description, "简介字段名")
        COUNT_FIELD -> Triple("集数字段", c.fields.episodeCount, "总集数字段名")
        URL_FIELD -> Triple("播放地址字段", c.fields.streamUrl, "播放地址字段名")
        QUALITY_FIELD -> Triple("清晰度字段", c.fields.streamQuality, "清晰度字段名")
    }

    fun apply(c: DramaConfig, v: String): DramaConfig = when (this) {
        NAME -> c.copy(name = v)
        BASE_URL -> c.copy(baseUrl = v.trim())
        METHOD -> c.copy(method = if (v.contains("POST", true)) "POST" else "GET")
        CHANNELS -> c.copy(channelsRaw = v)
        BROWSE -> c.copy(browsePath = v)
        SEARCH -> c.copy(searchPath = v)
        DETAIL -> c.copy(detailPath = v)
        EPISODE -> c.copy(episodePath = v)
        PLAY -> c.copy(playPath = v)
        AUTH_TYPE -> c.copy(authType = DramaAuthType.of(v.trim()))
        TOKEN -> c.copy(token = v.trim())
        AUTH_NAME -> c.copy(authHeaderName = v.trim())
        PARAMS -> c.copy(params = parseKv(v))
        HEADERS -> c.copy(headers = parseKv(v, sep = "\n", kvSep = ":"))
        LIST_PATH -> c.copy(fields = c.fields.copy(listPath = v.trim()))
        EP_LIST_PATH -> c.copy(fields = c.fields.copy(episodeListPath = v.trim()))
        STREAM_LIST_PATH -> c.copy(fields = c.fields.copy(streamListPath = v.trim()))
        ID_FIELD -> c.copy(fields = c.fields.copy(id = v.trim().ifBlank { "id" }))
        TITLE_FIELD -> c.copy(fields = c.fields.copy(title = v.trim().ifBlank { "title" }))
        COVER_FIELD -> c.copy(fields = c.fields.copy(cover = v.trim().ifBlank { "cover" }))
        DESC_FIELD -> c.copy(fields = c.fields.copy(description = v.trim().ifBlank { "description" }))
        COUNT_FIELD -> c.copy(fields = c.fields.copy(episodeCount = v.trim().ifBlank { "episode_count" }))
        URL_FIELD -> c.copy(fields = c.fields.copy(streamUrl = v.trim().ifBlank { "url" }))
        QUALITY_FIELD -> c.copy(fields = c.fields.copy(streamQuality = v.trim().ifBlank { "quality" }))
    }

    private fun parseKv(raw: String, sep: String = "&", kvSep: String = "="): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.split(sep).forEach { part ->
            val t = part.trim()
            if (t.isBlank()) return@forEach
            val i = t.indexOf(kvSep)
            if (i <= 0) return@forEach
            out[t.substring(0, i).trim()] = t.substring(i + kvSep.length).trim()
        }
        return out
    }
}

/** 一行「标签 + 当前值」，点一下进编辑。 */
@Composable
private fun EditRow(label: String, value: String, onClick: () -> Unit) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        corner = 10.dp,
        focusedScale = 1.0f,
        baseColor = Color(0x0AFFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = Palette.TextSecondary, fontSize = 12.sp, modifier = Modifier.width(150.dp))
            Text(
                value,
                color = Palette.TextPrimary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("编辑", color = Palette.TextMuted, fontSize = 11.sp)
        }
    }
}

/** 禁用名单里显示中文名，别把 `preset:huangguo-edge` 这种内部 id 甩给用户。 */
private fun presetLabel(id: String): String = when (id) {
    com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGGUO -> "黄果短剧"
    com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGGUO_EDGE -> "黄果 HGhub"
    else -> id.removePrefix("preset:").removePrefix(com.aiotvlauncher.data.drama.DramaHub.QUANGE_PREFIX)
}
