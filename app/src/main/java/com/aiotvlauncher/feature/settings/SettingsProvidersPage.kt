package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.parse.ParseRepository
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.providers.EpgRepository
import com.aiotvlauncher.data.providers.FnOsProvider
import com.aiotvlauncher.data.providers.LiveRepository
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.ext.ExtensionHub
import com.aiotvlauncher.data.ext.ExtensionLoader
import com.aiotvlauncher.data.spider.SpiderHub
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.media.SubscribeHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 → 数据源 / 片源接入。这两个子页跟"外部协议"绑得最紧，
 * 加一个新 Provider 就往这里加一段，不和界面/播放类设置混在一起。
 */

/** 片源接入里需要弹输入框的字段。放这里而不是壳层：只有本文件用。 */
internal enum class ProviderDialog {
    STREMIO_ADD, FNOS_HOST, FNOS_USER, FNOS_PASS, LIVE_URL, SPIDER_JAR, EPG_URL,
    EXTENSION_URL, PARSE_URL,
}

@Composable
internal fun SourcesPage() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val config = TvBoxStore.config
    val subs = TvBoxStore.subs
    var result by remember { mutableStateOf<String?>(null) }

    SectionLabel("订阅（多仓多源）")
    Spacer(Modifier.height(4.dp))
    if (subs.isEmpty()) {
        SettingRow(
            label = "还没有订阅源",
            value = "点此添加 TVBox / FongMi 订阅地址",
            onClick = { SubscribeHub.open() },
        )
    } else {
        ThreeColGrid(subs) { sub ->
            FocusableTile(
                modifier = Modifier.fillMaxWidth(),
                corner = 12.dp,
                focusedScale = 1.01f,
                baseColor = Palette.Glass,
                focusedColor = Palette.FocusGreenSoft,
                borderColor = Color(0x14FFFFFF),
                focusedBorderColor = Palette.FocusGreen,
                onClick = {
                    TvBoxStore.removeSubscription(context, sub.url)
                    result = "已删除订阅「${sub.label}」"
                },
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(
                        sub.label,
                        color = Palette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        when {
                            sub.error != null && sub.sites > 0 -> "旧缓存 ${sub.sites} 站 · ${sub.error.substringBefore('：').take(16)} · 点此删除"
                            sub.error != null -> "${sub.error.substringBefore('：').take(18)} · 点此删除"
                            else -> "${sub.sites} 个站点 · 点此删除"
                        },
                        color = if (sub.error != null) Color(0xFFFF9C9C) else Palette.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        SettingRow(
            label = "合并结果",
            value = "${config?.sites?.size ?: 0} 个站点（去重后）",
        )
    }
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton("管理订阅") { SubscribeHub.open() }
        Spacer(Modifier.width(10.dp))
        if (subs.isNotEmpty()) {
            SmallButton("刷新全部") {
                scope.launch {
                    result = if (TvBoxStore.refreshAll(context)) "订阅已全部刷新" else (TvBoxStore.error ?: "刷新失败")
                }
            }
            Spacer(Modifier.width(10.dp))
            SmallButton("清空订阅") {
                TvBoxStore.clear(context)
                result = "已清空全部订阅"
            }
        }
    }
    result?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = Palette.TextSecondary, fontSize = 12.sp)
    }

    Spacer(Modifier.height(18.dp))
    SectionLabel("采集资源")
    SettingRow("可直接浏览的站点", "${config?.directSites?.size ?: 0}")
    SettingRow("解析 / 直播", "${config?.parses?.size ?: 0} 个解析 · ${config?.lives?.size ?: 0} 个直播源")

    Spacer(Modifier.height(18.dp))
    SectionLabel("jar 运行时")
    SettingRow(
        label = "Spider 运行时",
        value = SpiderLoader.status,
        onClick = { com.aiotvlauncher.feature.media.JarRuntimeHub.open() },
    )
    SettingRow(
        label = "自动加载结果",
        value = com.aiotvlauncher.data.spider.SpiderAutoLoad.lastResult,
        onClick = { com.aiotvlauncher.feature.media.JarRuntimeHub.open() },
    )

    // 崩溃隔离的可查可恢复入口。
    //
    // 有一部分 spider.jar 会在自己的构造器 / 静态块里 `new` 一个抽象基类，
    // ART 直接 `JNI DETECTED ERROR` + SIGABRT —— try/catch、UncaughtExceptionHandler
    // 全都拦不住，进程必死。这类源点一次崩一次，所以自动禁用；
    // 但禁用必须是**可见、可逆**的，否则用户会以为源被偷偷删了。
    val guardRev = com.aiotvlauncher.data.spider.SpiderCrashGuard.revision
    val disabledSources = remember(guardRev) {
        com.aiotvlauncher.data.spider.SpiderCrashGuard.disabledKeys
    }
    if (disabledSources.isNotEmpty()) {
        Spacer(Modifier.height(18.dp))
        SectionLabel("崩溃隔离源")
        SettingRow(
            label = "已自动禁用",
            value = "${disabledSources.size} 个 · " +
                disabledSources.take(3).joinToString("、") { it.substringBefore("|") } +
                if (disabledSources.size > 3) " 等" else "",
        )
        Spacer(Modifier.height(8.dp))
        Row {
            SmallButton("全部恢复") {
                com.aiotvlauncher.data.spider.SpiderCrashGuard.enableAll()
                result = "已恢复全部被禁用的源"
            }
        }
    }

}

/**
 * 片源接入：Stremio 插件、飞牛 NAS、直播源。
 * 三者都是纯 HTTP，不需要 spider / jar 之类的本地运行时。
 */
@Composable
internal fun ProvidersPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<ProviderDialog?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val config = TvBoxStore.config

    WeboxScriptSection()
    Spacer(Modifier.height(20.dp))

    SectionLabel("Stremio 插件")
    if (ProviderHub.stremioAddons.isEmpty()) {
        SettingRow("已添加插件", "0 个")
    } else {
        ProviderHub.stremioAddons.forEachIndexed { index, url ->
            SettingRow(
                label = "插件 ${index + 1} · ${url.substringAfter("://").substringBefore('/')}",
                value = "点此删除",
                onClick = {
                    ProviderHub.removeAddon(context, url)
                    result = "已移除插件"
                },
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton("添加插件") { dialog = ProviderDialog.STREMIO_ADD }
        Spacer(Modifier.width(10.dp))
        SmallButton(if (testing) "测试中…" else "测试连接") {
            if (!testing) {
                testing = true
                result = null
                scope.launch {
                    val list = ProviderHub.stremioProviders()
                    val parts = mutableListOf<String>()
                    for (p in list) {
                        parts += "${p.label}：" + p.test().fold({ it }, { "失败 ${it.message}" })
                    }
                    result = if (parts.isEmpty()) "还没有添加插件" else parts.joinToString("；")
                    testing = false
                }
            }
        }
    }
    // 结果必须真的画出来：以前只赋值不渲染，点「测试连接」像是没反应
    result?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = Palette.Accent, fontSize = 12.sp, lineHeight = 17.sp)
    }

    Spacer(Modifier.height(18.dp))
    SectionLabel("飞牛 NAS 影视")
    SettingRow("服务器地址", ProviderHub.fnosHost.ifBlank { "未设置" }) { dialog = ProviderDialog.FNOS_HOST }
    SettingRow("账号", ProviderHub.fnosUser.ifBlank { "未设置" }) { dialog = ProviderDialog.FNOS_USER }
    SettingRow(
        "密码",
        if (ProviderHub.fnosPass(context).isBlank()) "未设置" else "••••••",
    ) { dialog = ProviderDialog.FNOS_PASS }
    SettingRow("登录状态", if (ProviderHub.fnosToken.isNotBlank()) "已登录" else "未登录")
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton("登录 / 测试") {
            if (!testing) {
                testing = true
                result = null
                scope.launch {
                    result = FnOsProvider(context).test().fold({ it }, { "失败：${it.message}" })
                    testing = false
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        SmallButton("清除配置") {
            ProviderHub.clearFnos(context)
            result = "已清除飞牛配置"
        }
    }

    Spacer(Modifier.height(18.dp))
    SectionLabel("Spider 运行时")
    SettingRow(
        "jar 地址",
        SpiderHub.jarCandidates().firstOrNull()?.let { "${it.source}：${it.url.take(48)}" } ?: "未设置",
    ) { dialog = ProviderDialog.SPIDER_JAR }
    SettingRow("运行状态", SpiderLoader.status)
    SettingRow("已加载类", SpiderLoader.handles.joinToString { it.simpleName }.ifBlank { "无" })
    SpiderLoader.error?.let { SettingRow("最近错误", it) }
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton(if (testing) "加载中…" else "加载 / 重新加载") {
            if (!testing) {
                testing = true
                scope.launch {
                    result = com.aiotvlauncher.data.spider.SpiderAutoLoad
                        .run(context, "片源接入手动加载", force = true)
                        .fold(
                            { "Spider 加载成功：$it 个类，去 影视 → 源设置 → 站点列表 浏览" },
                            { "Spider 加载失败：${it.message}" },
                        )
                    testing = false
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        SmallButton("清除运行时") {
            SpiderLoader.clear()
            result = "已清除 Spider 运行时"
        }
    }

    Spacer(Modifier.height(26.dp))
    SectionLabel("直播源")
    CustomLiveSourcesSection(onNotice = { result = it })
    Spacer(Modifier.height(8.dp))
    SettingRow("订阅里的 lives", "${config?.lives?.size ?: 0} 个")
    SettingRow("可解析的源", "${LiveRepository.sources().size} 个")

    Spacer(Modifier.height(18.dp))
    SectionLabel("直播 EPG 节目单")
    SettingRow(
        "XMLTV 地址",
        ProviderHub.epgUrl.ifBlank {
            config?.epg?.let { "订阅配置：${it.take(36)}" } ?: "未设置"
        },
    ) { dialog = ProviderDialog.EPG_URL }
    SettingRow("实际使用地址", EpgRepository.url().ifBlank { "未配置" })

    Spacer(Modifier.height(18.dp))
    SectionLabel("脚本类站点")
    val scriptSites = config?.scriptSites.orEmpty()
    SettingRow("订阅中的脚本站", "${scriptSites.size} 个（不执行）")
    if (scriptSites.isNotEmpty()) {
        SettingRow(
            "其中",
            scriptSites.groupingBy { it.kindLabel }.eachCount()
                .entries.joinToString(" · ") { "${it.key} ${it.value}" },
        )
    }
    SettingRow("采集站", "${config?.directSites?.size ?: 0} 个（直连，无需运行时）")
    SettingRow("jar 站", "${config?.jarSites?.size ?: 0} 个（依赖 spider.jar）")

    Spacer(Modifier.height(18.dp))
    SectionLabel("扩展运行时")
    SettingRow(
        "扩展地址",
        ProviderHub.extensionUrl.ifBlank {
            config?.ext?.let { "订阅配置：${it.take(36)}" } ?: "未设置"
        },
    ) { dialog = ProviderDialog.EXTENSION_URL }
    SettingRow("运行状态", ExtensionLoader.status)
    SettingRow(
        "已探测扩展",
        ExtensionLoader.handles.joinToString { ExtensionLoader.describe(it) }.ifBlank { "无" },
    )
    ExtensionLoader.error?.let { SettingRow("最近错误", it) }
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton("加载 / 重新加载") {
            if (!testing) {
                testing = true
                scope.launch {
                    result = ExtensionHub.loadAll(context).fold(
                        { "扩展加载成功：$it 个，去 影视 → 源设置 里浏览" },
                        { "扩展加载失败：${it.message}" },
                    )
                    testing = false
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        SmallButton("清除运行时") {
            ExtensionLoader.clear()
            result = "已清除扩展运行时"
        }
    }

    Spacer(Modifier.height(18.dp))
    SectionLabel("解析服务 parses[]")
    SettingRow("订阅里的解析", "${config?.parses?.size ?: 0} 个")
    SettingRow("自定义解析地址", ProviderHub.parseUrl.ifBlank { "未设置" }) {
        dialog = ProviderDialog.PARSE_URL
    }
    SettingRow("解析方式", parseTypeLabel(ProviderHub.parseType)) {
        ProviderHub.setParseType(context, (ProviderHub.parseType + 1) % 4)
    }
    SettingRow("启用解析", if (ProviderHub.parseEnabled) "开启" else "关闭") {
        ProviderHub.setParseEnabled(context, !ProviderHub.parseEnabled)
    }
    SettingRow("可用解析器", "${ParseRepository.parses().size} 个")
    Spacer(Modifier.height(10.dp))
    SmallButton("测试解析") {
        if (!testing) {
            testing = true
            scope.launch {
                val parsed = ParseRepository.resolve("https://example.com/play/demo.html", "qq")
                result = parsed?.let { "解析成功 · ${it.from} → ${it.url}" }
                    ?: "没有解析器返回结果（检查解析地址或关闭后重试）"
                testing = false
            }
        }
    }

    Spacer(Modifier.height(24.dp))
    SettingRow("检查结果", result ?: if (testing) "测试中…" else "未测试")

    Spacer(Modifier.height(26.dp))
    // 短剧数据源：公开接口 / 自定义接口切换。单独成一块，
    // 因为它有自己的配置模型（地址+参数+鉴权+字段映射），塞进上面的行式设置会乱。
    DramaSourcePage()

    when (dialog) {
        ProviderDialog.STREMIO_ADD -> TextInputPanel(
            title = "添加 Stremio 插件",
            hint = "例如 https://v3-cinemeta.strem.io/manifest.json；也可以只填插件根地址。",
            label = "插件地址",
            initial = "",
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.addAddon(context, value)
                dialog = null
                result = "已添加插件，可点测试连接"
            },
        )
        ProviderDialog.FNOS_HOST -> TextInputPanel(
            title = "飞牛 NAS 地址",
            hint = "填 IP 或域名，可带端口，例如 192.168.1.10:5666。没写协议时默认 http。\n" +
                "从浏览器地址栏整段粘进来也可以：末尾的 /v/api/v1、/api/v1 会自动去掉。",
            label = "服务器地址",
            initial = ProviderHub.fnosHost,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveFnos(
                    context, value, ProviderHub.fnosUser, ProviderHub.fnosPass(context)
                )
                dialog = null
            },
        )
        ProviderDialog.FNOS_USER -> TextInputPanel(
            title = "飞牛账号",
            hint = "用于登录（会自动尝试 /api/v1 与 /v/api/v1 两种前缀，JSON 与表单两种提交）。" +
                "登录成功后 token 保存在本机。",
            label = "账号",
            initial = ProviderHub.fnosUser,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveFnos(
                    context, ProviderHub.fnosHost, value, ProviderHub.fnosPass(context)
                )
                dialog = null
            },
        )
        ProviderDialog.FNOS_PASS -> TextInputPanel(
            title = "飞牛密码",
            hint = "只保存在本机 SharedPreferences，改动账号或密码会清掉旧 token。",
            label = "密码",
            initial = ProviderHub.fnosPass(context),
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveFnos(
                    context, ProviderHub.fnosHost, ProviderHub.fnosUser, value
                )
                dialog = null
            },
        )
        ProviderDialog.LIVE_URL -> Unit
        ProviderDialog.SPIDER_JAR -> TextInputPanel(
            title = "spider.jar 地址",
            hint = "留空保存则改用订阅配置里的 spider 字段。必须是 dex 化的 jar（内含 classes.dex），普通 class jar 加载不了。",
            label = "jar 地址",
            initial = ProviderHub.spiderJar,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveSpiderJar(context, value)
                SpiderLoader.clear()
                dialog = null
                result = "jar 地址已保存，点「加载 / 重新加载」生效"
            },
        )
        ProviderDialog.EPG_URL -> TextInputPanel(
            title = "XMLTV 节目单地址",
            hint = "留空保存则改用订阅配置里的 epg 字段。保存后去直播 Tab 刷新即可看到节目单。",
            label = "XMLTV 地址",
            initial = ProviderHub.epgUrl,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveEpgUrl(context, value)
                dialog = null
                result = "EPG 地址已保存，去直播 Tab 刷新"
            },
        )
        ProviderDialog.EXTENSION_URL -> TextInputPanel(
            title = "扩展包地址",
            hint = "留空保存则使用订阅配置里的 ext 字段。必须是 dex 化的 jar/apk（内含 classes.dex）。",
            label = "扩展地址",
            initial = ProviderHub.extensionUrl,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveExtensionUrl(context, value)
                dialog = null
                result = "扩展地址已保存，点「加载 / 重新加载」生效"
            },
        )
        ProviderDialog.PARSE_URL -> TextInputPanel(
            title = "自定义解析服务地址",
            hint = "留空保存则只用订阅配置里的 parses[]。地址后面会拼上待解析的网页 URL（原始与 URL 编码两种都试）。",
            label = "解析地址",
            initial = ProviderHub.parseUrl,
            onDismiss = { dialog = null },
            onSubmit = { value ->
                ProviderHub.saveParse(context, value, ProviderHub.parseType, ProviderHub.parseEnabled)
                dialog = null
                result = "解析服务已保存，点「测试解析」验证"
            },
        )
        null -> Unit
    }
}

@Composable
private fun WeboxScriptSection() {
    // ── 脚本源（WeBox）────────────────────────────────────────
    // 与上面几种源的本质区别：本站不解释任何站点规则，规则全在 .webox.js 里。
    // 目录以磁盘为准（丢文件即生效），所以「同一目录多个 js 一起加载」是扫描语义，
    // 不需要登记表，也不会出现「清单里有、文件没了」的不一致。
    val webox = com.aiotvlauncher.data.webox.WeboxStore
    val weboxList = webox.scripts
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val upload = com.aiotvlauncher.data.webox.WeboxUploadServer
    var weboxMsg by remember { mutableStateOf<String?>(null) }
    var weboxBusy by remember { mutableStateOf(false) }
    var weboxTestResults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var weboxProxyDialog by remember { mutableStateOf(false) }
    // 页面销毁时收掉上传服务：它开着一个局域网端口，没有理由长期挂着
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { upload.stop() }
    }
    LaunchedEffect(Unit) {
        com.aiotvlauncher.data.webox.WeboxHost.init(context)
        if (weboxList.isEmpty()) withContext(Dispatchers.IO) { webox.scan() }
    }
    SectionLabel("脚本源（WeBox）")
    Caption("脚本目录：${webox.dirLabel()}（点下方行切换启停，支持扫码上传）")
    SettingRow(
        label = "脚本出站代理",
        value = webox.proxy().ifBlank { "自动跟随全局（${com.aiotvlauncher.data.net.NetProxy.detectedSummary}）" },
        onClick = { weboxProxyDialog = true },
    )
    SettingRow(
        label = "加密脚本密钥（.webox.enc）",
        value = webox.keyStatusSummary(),
        onClick = {
            weboxMsg = "把 webox-script-keys.json 和 *.webox.enc 一起通过下方「扫码上传」传到电视，或放入 ${webox.dirLabel()} 后点「扫描目录」即可自动解密运行。"
        },
    )
    if (weboxList.isEmpty()) {
        SettingRow("未发现脚本", webox.lastError ?: "点下面「扫描目录」")
    } else {
        Spacer(Modifier.height(6.dp))
        ThreeColGrid(weboxList) { s ->
            val enabled = webox.enabled(s)
            val testResult = weboxTestResults[s.id]
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    (if (enabled) "✓ " else "○ ") + s.name,
                    color = if (enabled) Palette.TextPrimary else Palette.TextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    if (testResult != null) "${s.summary} · $testResult" else s.summary,
                    color = when {
                        !s.ok -> Color(0xFFFF9C9C)
                        testResult?.startsWith("✓") == true -> Palette.FocusGreen
                        testResult?.startsWith("✗") == true -> Color(0xFFFF9C9C)
                        else -> Palette.TextMuted
                    },
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SmallButton(if (enabled) "停用" else "启用") {
                        if (s.ok) {
                            webox.setEnabled(s, !enabled)
                            weboxMsg = if (!enabled) "已启用「${s.name}」" else "已停用「${s.name}」"
                        } else {
                            weboxMsg = "「${s.name}」：${s.error}"
                        }
                    }
                    SmallButton("删除") {
                        val ok = webox.delete(s)
                        weboxMsg = if (ok) "已删除脚本「${s.name}」" else "删除失败：${s.file.name}"
                    }
                }
            }
        }
    }
    // 结果放在按钮**上方**：按钮在页面最底部，文字放它下面就永远被裁在屏幕外。
    weboxMsg?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = Palette.TextSecondary, fontSize = 12.sp)
    }
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton(if (weboxBusy) "执行中…" else "扫描目录") {
            if (weboxBusy) return@SmallButton
            weboxBusy = true
            weboxTestResults = emptyMap()
            scope.launch {
                val list = withContext(Dispatchers.IO) { webox.scan() }
                weboxBusy = false
                weboxMsg = "扫描到 ${list.size} 个脚本，可用 ${list.count { it.ok }} 个"
            }
        }
        if (weboxList.any { it.ok }) {
            Spacer(Modifier.width(10.dp))
            SmallButton(if (weboxBusy) "测试中…" else "测试全部") {
                if (weboxBusy) return@SmallButton
                val targets = weboxList.filter { it.ok }
                if (targets.isEmpty()) return@SmallButton
                scope.launch {
                    weboxBusy = true
                    val results = LinkedHashMap<String, String>()
                    weboxTestResults = emptyMap()
                    var okCount = 0
                    val failedNames = mutableListOf<String>()
                    targets.forEachIndexed { idx, script ->
                        weboxMsg = "正在测试 ${idx + 1}/${targets.size}：「${script.name}」…"
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        val r = withContext(Dispatchers.IO) {
                            runCatching {
                                kotlinx.coroutines.withTimeout(15_000L) {
                                    com.aiotvlauncher.data.webox.WeboxProvider(script).test()
                                }
                            }.getOrElse { Result.failure(it) }
                        }
                        val ms = (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                        if (r.isSuccess) {
                            okCount++
                            val detail = r.getOrNull().orEmpty().ifBlank { "可用" }
                            results[script.id] = "✓ $detail（${ms}ms）"
                        } else {
                            failedNames += script.name
                            val err = r.exceptionOrNull()?.message.orEmpty().ifBlank { "失败" }.take(36)
                            results[script.id] = "✗ $err（${ms}ms）"
                        }
                        weboxTestResults = results.toMap()
                    }
                    weboxBusy = false
                    weboxMsg = buildString {
                        append("全部测试完成：共 ${targets.size} 个，可用 $okCount 个，失败 ${failedNames.size} 个")
                        if (failedNames.isNotEmpty()) {
                            append("\n失败：").append(failedNames.joinToString("、"))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        SmallButton(if (upload.running) "停止上传" else "扫码上传") {
            if (upload.running) {
                upload.stop()
                weboxMsg = "上传服务已停止"
            } else {
                val u = upload.start(context)
                weboxMsg = if (u != null) "手机扫码打开：$u" else upload.lastResult
            }
        }
        if (weboxList.isNotEmpty()) {
            Spacer(Modifier.width(10.dp))
            SmallButton("清空全部") {
                if (weboxBusy) return@SmallButton
                val n = webox.clearAll()
                weboxTestResults = emptyMap()
                weboxMsg = "已清空全部 WeBox 脚本（共删除 $n 个文件）"
            }
        }
    }

    // 手机上传区：只在服务开着时占位，避免平时挂一张没用的二维码
    if (upload.running) {
        Spacer(Modifier.height(12.dp))
        Text(
            "手机扫码后在网页里选文件，支持同时多选 .webox.js / .webox.enc 与 webox-script-keys.json；上传成功会自动解密并重新扫描目录。",
            color = Palette.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        WeboxQr(upload.url)
        upload.url?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, color = Palette.TextMuted, fontSize = 11.sp)
        }
        upload.lastResult?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, color = Palette.TextSecondary, fontSize = 12.sp)
        }
    }

    // 代理是「脚本 HTTP 出站」级别的，不影响播放器本身。
    // 电视上不好打字，所以也保留了 am start --es weboxproxy 的命令行入口。
    if (weboxProxyDialog) {
        TextInputPanel(
            title = "脚本出站代理",
            hint = "填 PC / 软路由上的 HTTP 代理，例如 192.168.1.5:7890；留空恢复直连。\n" +
                "域名被污染、TLS 被重置的源需要它。换代理会重建 OkHttp 客户端，改完重新测试即可。",
            label = "地址 host:port",
            initial = webox.proxy(),
            onDismiss = { weboxProxyDialog = false },
            onSubmit = { value ->
                webox.setProxy(value)
                weboxProxyDialog = false
                weboxMsg = if (value.isBlank()) "脚本 HTTP 已改为直连" else "脚本 HTTP 代理：${value.trim()}"
            },
        )
    }
}

internal fun parseTypeLabel(type: Int): String = when (type) {
    0 -> "type 0 · GET 拼接"
    1 -> "type 1 · JSON 解析"
    2 -> "type 2 · POST JSON"
    else -> "type 3 · WvParse 嗅探"
}

/** 上传地址的二维码。用 zxing 现场生成，不自带图片资源。 */
@Composable
private fun WeboxQr(url: String?) {
    if (url.isNullOrBlank()) return
    val bitmap = remember(url) {
        runCatching {
            val hints = mapOf(
                com.google.zxing.EncodeHintType.MARGIN to 1,
                com.google.zxing.EncodeHintType.ERROR_CORRECTION to
                    com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
                com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val m = com.google.zxing.qrcode.QRCodeWriter()
                .encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 420, 420, hints)
            android.graphics.Bitmap.createBitmap(
                m.width, m.height, android.graphics.Bitmap.Config.ARGB_8888,
            ).also { bmp ->
                for (x in 0 until m.width) {
                    for (y in 0 until m.height) {
                        bmp.setPixel(
                            x, y,
                            if (m.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE,
                        )
                    }
                }
            }
        }.getOrNull()
    }
    bitmap?.let {
        androidx.compose.foundation.Image(
            bitmap = it.asImageBitmap(),
            contentDescription = "上传二维码",
            modifier = Modifier.size(200.dp),
        )
    }
}
