package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import com.aiotvlauncher.data.js.JsRuntime
import com.aiotvlauncher.data.spider.SpiderHub
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.media.SubscribeHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 播放 / 界面 / 元数据 / 手机与备份 / 诊断 / 关于。
 * 这些都是"本机行为"类设置，改动频率低，单独放一个文件。
 */

@Composable
internal fun PlaybackPage() {
    val context = LocalContext.current

    SectionLabel("画面叠加")
    SettingRow(
        label = "显示时钟",
        value = PlayerPrefs.clock.label,
        onClick = { PlayerPrefs.setClock(context, PlayerPrefs.clock.next()) },
    )
    SettingRow(
        label = "显示网速",
        value = PlayerPrefs.netSpeed.label,
        onClick = { PlayerPrefs.setNetSpeed(context, PlayerPrefs.netSpeed.next()) },
    )
    SettingRow(
        label = "显示分辨率",
        value = PlayerPrefs.resolution.label,
        onClick = { PlayerPrefs.setResolution(context, PlayerPrefs.resolution.next()) },
    )

    Spacer(Modifier.height(18.dp))
    SectionLabel("播放行为")
    SettingRow(
        label = "自动连播（下一集）",
        value = if (PlayerPrefs.autoNext) "开启" else "关闭",
        onClick = { PlayerPrefs.setAutoNext(context, !PlayerPrefs.autoNext) },
    )
    SettingRow(
        label = "看完整部自动续播",
        value = when {
            !PlayerPrefs.autoNext -> "已随连播关闭"
            PlayerPrefs.autoNextSeries -> "同名下一季 / 随机换剧"
            else -> "关闭"
        },
        onClick = {
            if (PlayerPrefs.autoNext) {
                PlayerPrefs.setAutoNextSeries(context, !PlayerPrefs.autoNextSeries)
            }
        },
    )
    // 预加载阈值：只在开了连播时才有意义，关掉时置灰说明
    SettingRow(
        label = "提前预加载下一集",
        value = if (!PlayerPrefs.autoNext) "已随连播关闭"
        else PlayerPrefs.preloadLabel(PlayerPrefs.preloadLeadSec),
        onClick = {
            if (PlayerPrefs.autoNext) {
                val opts = PlayerPrefs.preloadOptions
                val idx = opts.indexOf(PlayerPrefs.preloadLeadSec).coerceAtLeast(0)
                PlayerPrefs.setPreloadLeadSec(context, opts[(idx + 1) % opts.size])
            }
        },
    )
    SettingRow(
        label = "缓冲策略",
        value = PlayerPrefs.bufferPolicy.label,
        onClick = { PlayerPrefs.setBufferPolicy(context, PlayerPrefs.bufferPolicy.next()) },
    )
    SettingRow(
        label = "HLS 多线程并发预读",
        value = if (PlayerPrefs.hlsPrefetch) "开启（推荐）" else "关闭",
        onClick = { PlayerPrefs.setHlsPrefetch(context, !PlayerPrefs.hlsPrefetch) },
    )
    SettingRow(
        label = "点击播放自动选最快高清源",
        value = if (PlayerPrefs.directBestSource) "开启（直接起播·推荐）" else "关闭（先弹选源）",
        onClick = { PlayerPrefs.setDirectBestSource(context, !PlayerPrefs.directBestSource) },
    )
    SettingRow(
        label = "显示「正在准备下一集」",
        value = if (PlayerPrefs.showPreloadHint) "开启" else "关闭",
        onClick = { PlayerPrefs.setShowPreloadHint(context, !PlayerPrefs.showPreloadHint) },
    )
    SettingRow(
        label = "默认画面比例",
        value = PlayerPrefs.resizeLabel,
        onClick = {
            val order = listOf("适应", "填充", "裁剪")
            val next = order[(order.indexOf(PlayerPrefs.resizeLabel).coerceAtLeast(0) + 1) % order.size]
            PlayerPrefs.setResize(context, next)
        },
    )
    SettingRow(
        label = "快进 / 快退步长",
        value = "${PlayerPrefs.seekStep} 秒",
        onClick = {
            val order = listOf(5, 10, 15, 30)
            val next = order[(order.indexOf(PlayerPrefs.seekStep).coerceAtLeast(0) + 1) % order.size]
            PlayerPrefs.setSeekStep(context, next)
        },
    )

    Spacer(Modifier.height(18.dp))
    SectionLabel("详情页背景预告")
    SettingRow(
        label = "背景展示方式",
        value = PlayerPrefs.detailTrailerMode.label,
        onClick = { PlayerPrefs.setDetailTrailerMode(context, PlayerPrefs.detailTrailerMode.next()) },
    )
    SettingRow(
        label = "预告片数据源",
        value = PlayerPrefs.trailerSource.label,
        onClick = {
            PlayerPrefs.setTrailerSource(context, PlayerPrefs.trailerSource.next())
            com.aiotvlauncher.data.tmdb.TrailerFinder.clear()
        },
    )
    SettingRow(
        label = "播预告时界面布局",
        value = if (PlayerPrefs.detailTrailerLowerUi) "自动下移组件（上键/上滑展开）" else "保持原位",
        onClick = { PlayerPrefs.setDetailTrailerLowerUi(context, !PlayerPrefs.detailTrailerLowerUi) },
    )

}

@Composable
internal fun MetadataPage(
    onEditProxy: () -> Unit,
    onEditRelay: () -> Unit,
    onEditDouban: () -> Unit,
    onEditApiKey: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var detecting by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var doubanResult by remember { mutableStateOf<String?>(null) }
    var doubanTesting by remember { mutableStateOf(false) }

    val apiKeyFocus = remember { FocusRequester() }
    val proxyFocus = remember { FocusRequester() }
    val routeFocus = remember { FocusRequester() }
    val relayFocus = remember { FocusRequester() }
    val tmdbTestFocus = remember { FocusRequester() }
    val tmdbDetectFocus = remember { FocusRequester() }
    val doubanUrlFocus = remember { FocusRequester() }
    val doubanTestFocus = remember { FocusRequester() }
    val doubanClearFocus = remember { FocusRequester() }

    val runTmdbTest: () -> Unit = {
        if (!testing) {
            testing = true
            result = null
            scope.launch {
                result = Tmdb.testConnection().fold({ it }, { it.message ?: "连接失败" })
                testing = false
            }
        }
    }
    val runDoubanTest: () -> Unit = {
        if (!doubanTesting) {
            doubanTesting = true
            doubanResult = null
            scope.launch {
                doubanResult = Douban.test().fold({ it }, { it.message ?: "连接失败" })
                doubanTesting = false
            }
        }
    }

    SectionLabel("TMDB")
    SettingRow(
        label = "API Key",
        value = Tmdb.maskedKey(),
        modifier = Modifier
            .focusRequester(apiKeyFocus)
            .focusProperties { down = proxyFocus },
        onClick = onEditApiKey,
    )
    SettingRow(
        "Key 状态",
        if (!Tmdb.hasKey()) "未配置 · TMDB 元数据已停用"
        else "已保存（自定义）· 仅本机持有",
    )
    Spacer(Modifier.height(6.dp))
    SettingRow(
        label = "代理地址",
        value = Tmdb.proxy.ifBlank { "未设置（直连）" },
        modifier = Modifier
            .focusRequester(proxyFocus)
            .focusProperties { up = apiKeyFocus; down = routeFocus },
        onClick = onEditProxy,
    )
    SettingRow(
        label = "通路（点一下切换）",
        value = when (Tmdb.route) {
            Tmdb.ROUTE_RELAY -> "自建中转（${Tmdb.relayBase}）"
            Tmdb.ROUTE_BUILTIN -> "内置中转（api.tmdb.org）"
            else -> "官方域名 + 代理"
        },
        modifier = Modifier
            .focusRequester(routeFocus)
            .focusProperties { up = proxyFocus; down = relayFocus },
        // 三档循环：官方配代理 → 内置中转 → 自建中转 → 回官方
        onClick = { Tmdb.saveRoute(context, (Tmdb.route + 1) % 3) },
    )
    SettingRow(
        label = "自建中转地址",
        value = Tmdb.relayBase.ifBlank { "未设置（阿里云 / 腾讯云函数均可）" },
        modifier = Modifier
            .focusRequester(relayFocus)
            .focusProperties { up = routeFocus; down = tmdbTestFocus },
        onClick = onEditRelay,
    )
    SettingRow("连接状态", result ?: if (testing) "测试中…" else "未测试")
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton(
            label = if (testing) "测试中…" else "测试连接",
            modifier = Modifier
                .focusRequester(tmdbTestFocus)
                .focusProperties { up = relayFocus; right = tmdbDetectFocus; down = doubanUrlFocus },
            onClick = runTmdbTest,
        )
        Spacer(Modifier.width(10.dp))
        // 一键探测：先试当前地址，再试模拟器映射端口与本机/网关的 7890、7891。
        // 电视上真正难的是"代理装在电脑上、端口是多少"，这一步替用户试出来。
        SmallButton(
            label = if (detecting) "检测中…" else "自动检测",
            modifier = Modifier
                .focusRequester(tmdbDetectFocus)
                .focusProperties { up = relayFocus; left = tmdbTestFocus; down = doubanUrlFocus },
        ) {
            if (!detecting) {
                detecting = true
                result = null
                scope.launch {
                    val found = Tmdb.autoDetect(context)
                    result = when {
                        !Tmdb.hasKey() -> "未配置 API Key：请先在上方填写并保存"
                        found != null -> "已自动选用 $found"
                        else -> "未找到可用代理，请手动填写"
                    }
                    detecting = false
                }
            }
        }
    }
    Spacer(Modifier.height(18.dp))
    SectionLabel("豆瓣")
    SettingRow(
        label = "豆瓣数据源",
        value = Douban.url().ifBlank { "内置（movie.douban.com · 免 key）" },
        modifier = Modifier
            .focusRequester(doubanUrlFocus)
            .focusProperties { up = tmdbTestFocus; down = doubanTestFocus },
        onClick = onEditDouban,
    )
    SettingRow("连接状态", doubanResult ?: if (doubanTesting) "测试中…" else "未测试")
    Spacer(Modifier.height(10.dp))
    Row {
        SmallButton(
            label = if (doubanTesting) "测试中…" else "测试连接",
            modifier = Modifier
                .focusRequester(doubanTestFocus)
                .focusProperties { up = doubanUrlFocus; right = doubanClearFocus },
            onClick = runDoubanTest,
        )
        Spacer(Modifier.width(10.dp))
        SmallButton(
            label = "清除地址",
            modifier = Modifier
                .focusRequester(doubanClearFocus)
                .focusProperties { up = doubanUrlFocus; left = doubanTestFocus },
        ) {
            ProviderHub.saveDoubanUrl(context, "")
            Douban.clear()
            doubanResult = "已清除豆瓣源"
        }
    }
}

@Composable
internal fun AboutPage() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // 版本号从安装包读，别写死：写死的那次一直显示 1.3.0，实际已经到 2.x，
    // 用户反馈问题时报的版本号就是错的。
    val version = remember {
        runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val name = pi.versionName ?: "?"
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else 0L
            "$name（$code）"
        }.getOrDefault("未知")
    }
    var sponsorPicker by remember { mutableStateOf(false) }
    var editDistRepo by remember { mutableStateOf(false) }
    val updateScope = rememberCoroutineScope()
    LaunchedEffect(Unit) { com.aiotvlauncher.data.update.AppUpdater.init(ctx) }
    // 最近一次崩溃的落盘内容（没有崩溃时为 null，入口不显示）
    var crashText by remember { mutableStateOf<String?>(null) }

    // 免责声明置顶：这是分发/合规最需要被看到的一段，压在任何信息之下都不合适。
    SectionLabel("免责声明")
    com.aiotvlauncher.ui.components.DisclaimerBanner()
    Spacer(Modifier.height(22.dp))

    // 赞助入口放在最上面（免责声明之后）：它是这一页唯一"需要主动点"的项，
    // 沉到底部既不好找，又容易被当成信息行忽略。
    SectionLabel("赞助支持")
    SettingRow(
        label = "支持这个项目（支付宝 / 微信）",
        value = "按 OK 查看二维码",
        onClick = { sponsorPicker = true },
    )
    Caption("自愿赠与，不含内容授权或额外承诺。")

    Spacer(Modifier.height(18.dp))
    SectionLabel("版本与在线更新")
    SettingRow("aiotv 桌面 · All in One", version)
    SettingRow(
        label = "检查在线更新",
        value = when {
            com.aiotvlauncher.data.update.AppUpdater.checking -> "正在检查…"
            com.aiotvlauncher.data.update.AppUpdater.hasNewVersion ->
                "发现新版本 v${com.aiotvlauncher.data.update.AppUpdater.latestRelease?.versionName}（点击升级）"
            else -> com.aiotvlauncher.data.update.AppUpdater.statusText ?: "点击检查最新版本"
        },
        onClick = {
            if (!com.aiotvlauncher.data.update.AppUpdater.checking) {
                updateScope.launch {
                    com.aiotvlauncher.data.update.AppUpdater.checkForUpdate(ctx, manual = true)
                }
            }
        },
    )
    SettingRow(
        label = "启动时自动检查更新",
        value = if (com.aiotvlauncher.data.update.AppUpdater.autoCheck) "开启（有新版直接弹窗）" else "关闭",
        onClick = {
            com.aiotvlauncher.data.update.AppUpdater.setAutoCheck(
                ctx,
                !com.aiotvlauncher.data.update.AppUpdater.autoCheck,
            )
        },
    )
    SettingRow(
        label = "更新下载镜像",
        value = com.aiotvlauncher.data.store.StoreMirrors.selected.label,
        onClick = {
            val cycle = listOf(
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.AUTO,
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.GH_PROXY_COM,
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.GH_PROXY_ORG,
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.GHPROXY_NET,
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.HK_GH_PROXY,
                com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset.DIRECT,
            )
            val cur = com.aiotvlauncher.data.store.StoreMirrors.selected
            val next = cycle[(cycle.indexOf(cur) + 1) % cycle.size]
            com.aiotvlauncher.data.store.StoreMirrors.setPreset(ctx, next)
        },
    )
    SettingRow(
        label = "公开分发仓 / 更新清单",
        value = com.aiotvlauncher.data.update.AppUpdater.distRepo,
        onClick = { editDistRepo = true },
    )
    // 直接在设置页展示最新/当前版本的更新与修复内容，让用户随时清楚改了什么
    val notesTitle = if (com.aiotvlauncher.data.update.AppUpdater.hasNewVersion) {
        "新版本 v${com.aiotvlauncher.data.update.AppUpdater.latestRelease?.versionName} 更新与修复内容"
    } else {
        "当前版本更新与修复内容"
    }
    val notesBody = com.aiotvlauncher.data.update.AppUpdater.latestRelease?.changelog
        ?.takeIf { it.isNotBlank() }
        ?: com.aiotvlauncher.data.update.AppUpdater.CURRENT_VERSION_NOTES
    Spacer(Modifier.height(8.dp))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x12FFFFFF))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(notesTitle, color = Palette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        notesBody.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val clean = if (line.startsWith("-") || line.startsWith("•") || line.startsWith("·")) {
                "· " + line.trimStart('-', '•', '·', ' ')
            } else line
            Text(clean, color = Palette.TextSecondary, fontSize = 12.sp, lineHeight = 18.sp)
        }
    }
    SettingRow("包名", ctx.packageName)
    SettingRow("桌面能力", if (com.aiotvlauncher.data.desktop.LauncherSetup.isDefaultHome(ctx)) "已是默认桌面" else "未设为默认桌面")

    // 崩溃记录：只有真的崩过才出现，点开直接看堆栈（不用连电脑抓 logcat）
    com.aiotvlauncher.data.diag.CrashGuard.latestText(ctx)?.let { text ->
        Spacer(Modifier.height(12.dp))
        SettingRow(
            label = "最近一次崩溃",
            value = "点此查看堆栈（可截图反馈）",
            onClick = { crashText = text },
        )
    }

    Spacer(Modifier.height(18.dp))
    SectionLabel("开源组件")
    SettingRow("播放 / 图片 / 界面 / 书源", "Media3 · Coil · Compose · jsoup · QuickJS")


    // 崩溃堆栈查看：支持遥控器 ↑↓ 方向键翻页、按钮翻页与触屏滚动，方便电视用户完整查看并拍照反馈
    crashText?.let { text ->
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { crashText = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val crashScroll = rememberScrollState()
            val crashScope = rememberCoroutineScope()
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth(0.94f)
                    .widthIn(max = 980.dp)
                    .fillMaxHeight(0.92f)
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.DirectionDown, Key.PageDown -> {
                                if (crashScroll.value < crashScroll.maxValue) {
                                    crashScope.launch {
                                        crashScroll.animateScrollTo((crashScroll.value + 280).coerceAtMost(crashScroll.maxValue))
                                    }
                                    true
                                } else false
                            }
                            Key.DirectionUp, Key.PageUp -> {
                                if (crashScroll.value > 0) {
                                    crashScope.launch {
                                        crashScroll.animateScrollTo((crashScroll.value - 280).coerceAtLeast(0))
                                    }
                                    true
                                } else false
                            }
                            else -> false
                        }
                    },
                corner = 22.dp,
                color = Color(0xFF14151A),
                borderColor = Palette.Hairline,
            ) {
                Column(Modifier.fillMaxSize().padding(18.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("最近一次崩溃", color = Palette.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        val pct = if (crashScroll.maxValue > 0) {
                            (crashScroll.value * 100 / crashScroll.maxValue).coerceIn(0, 100)
                        } else 100
                        Text(
                            "遥控器 ↑↓ 滚动 · $pct%",
                            color = Palette.TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Column(
                        Modifier.weight(1f).verticalScroll(crashScroll),
                    ) {
                        Text(
                            text,
                            color = Palette.TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("关闭") { crashText = null }
                        SmallButton("▲ 上翻") {
                            crashScope.launch {
                                crashScroll.animateScrollTo((crashScroll.value - 320).coerceAtLeast(0))
                            }
                        }
                        SmallButton("▼ 下翻") {
                            crashScope.launch {
                                crashScroll.animateScrollTo((crashScroll.value + 320).coerceAtMost(crashScroll.maxValue))
                            }
                        }
                        SmallButton("清空记录") {
                            com.aiotvlauncher.data.diag.CrashGuard.clear(ctx)
                            crashText = null
                        }
                    }
                }
            }
        }
    }

    if (editDistRepo) {
        TextInputPanel(
            title = "更新发布仓库或清单地址",
            hint = "填公开 GitHub 分发仓（格式 owner/repo，默认 ${com.aiotvlauncher.data.update.AppUpdater.DEFAULT_DIST_REPO}），" +
                "或直接填写完整的 latest.json URL。留空保存恢复默认。",
            label = "仓库 / latest.json 地址",
            initial = com.aiotvlauncher.data.update.AppUpdater.distRepo,
            onDismiss = { editDistRepo = false },
            onSubmit = { value ->
                com.aiotvlauncher.data.update.AppUpdater.setDistRepo(ctx, value)
                editDistRepo = false
            },
        )
    }

    if (sponsorPicker) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { sponsorPicker = false },
            // 平台默认把 Dialog 窗口限到很窄（实测 900dp 的面板被裁成一条），
            // 关掉默认宽度约束，两张二维码才能并排放下。
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            GlassPanel(
                modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 900.dp),
                corner = 24.dp,
                color = Color(0xFF14151A),
                borderColor = Palette.Hairline,
            ) {
                Column(
                    Modifier
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "赞助支持",
                        color = Palette.TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "手机扫码 · 金额随意 · 不影响任何功能",
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "赞助为自愿赠与，不含任何内容授权或服务承诺",
                        color = Palette.TextMuted,
                        fontSize = 10.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SponsorQr("支付宝", com.aiotvlauncher.R.drawable.sponsor_alipay)
                        Text(
                            "or",
                            color = Palette.TextMuted,
                            fontSize = 15.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 18.dp),
                        )
                        SponsorQr("微信支付", com.aiotvlauncher.R.drawable.sponsor_wechat)
                    }
                    Spacer(Modifier.height(12.dp))
                    SmallButton("关闭") { sponsorPicker = false }
                }
            }
        }
    }
}

/** 弹窗里的单张二维码：白底、够大（电视前 2–3 米要能扫）。 */
@Composable
private fun SponsorQr(label: String, resId: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(300.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFFFFFFFF))
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(id = resId),
                contentDescription = "$label 赞助二维码",
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(label, color = Palette.TextSecondary, fontSize = 14.sp)
    }
}
