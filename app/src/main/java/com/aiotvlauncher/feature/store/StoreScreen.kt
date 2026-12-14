package com.aiotvlauncher.feature.store

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.store.StoreCatalog
import com.aiotvlauncher.data.store.StoreCatalog.BrowseMode
import com.aiotvlauncher.data.store.StoreCatalog.StoreApk
import com.aiotvlauncher.data.store.StoreCatalog.StoreApp
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import com.aiotvlauncher.data.store.StoreInstaller
import com.aiotvlauncher.data.store.StoreMirrors
import com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset
import com.aiotvlauncher.data.store.StoreTransferServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch
import java.io.File

/**
 * Open Shelf 开源电视应用商店（基于 wingedpanther/openshelf）。
 *
 * - 支持「热门趋势 / 全部应用 / 已安装」、18 个中文分类、关键词 / 5 位直达码搜索；
 * - 内置国内多镜像故障切换 + 自定义镜像输入，安装包边下边算 SHA-256 并通过 PackageInstaller / FileProvider 安装；
 * - 遵循 N1 性能红线与单色极简美学：不使用彩色 emoji，卡片统一走 FocusableTile。
 */
@Composable
fun StoreScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagePad = Metrics.pagePad()
    val wide = LocalConfiguration.current.screenWidthDp >= 840
    val columns = if (wide) 4 else 2

    var mode by remember { mutableStateOf(BrowseMode.TRENDING) }
    var selectedRoom by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var mirrorOpen by remember { mutableStateOf(false) }
    var installModeOpen by remember { mutableStateOf(false) }
    var transferOpen by remember { mutableStateOf(false) }
    var customMirrorInputOpen by remember { mutableStateOf(false) }
    var detailApp by remember { mutableStateOf<StoreApp?>(null) }
    var probeHint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        StoreMirrors.init(context)
        com.aiotvlauncher.data.store.SilentApkInstaller.init(context)
        StoreCatalog.load(context)
        StoreCatalog.refreshInstalled(context)
    }

    // 监听系统包安装/卸载广播，回页面后第一时间刷新「已安装 / 可更新」状态
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                scope.launch { StoreCatalog.refreshInstalled(context) }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        context.registerReceiver(receiver, filter)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    val allApps = StoreCatalog.apps
    val installed = StoreCatalog.installedMap
    val installedCount = remember(allApps, installed) {
        allApps.count { it.pkg.isNotBlank() && installed.containsKey(it.pkg) }
    }
    val updateCount = remember(allApps, installed) {
        allApps.count { StoreCatalog.hasUpdate(it, installed[it.pkg]) }
    }
    val roomCounts = remember(allApps) {
        allApps.groupingBy { it.room }.eachCount()
    }
    val visibleRooms = remember(roomCounts) {
        StoreCatalog.ROOM_ORDER.filter { (roomCounts[it] ?: 0) > 0 }
    }
    val filteredApps = remember(allApps, searchQuery, selectedRoom, mode, installed) {
        StoreCatalog.filterApps(
            source = allApps,
            query = searchQuery,
            room = selectedRoom,
            mode = mode,
            installed = installed,
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = pagePad)
                .padding(top = 12.dp, bottom = 14.dp),
        ) {
            // ── 顶部控制栏：视图切换 / 搜索 / 镜像切换 / 目录更新 ──────────
            // 使用 horizontalScroll + 紧凑内边距，确保 960dp TV 屏下最右侧「更新目录」按钮绝不被挤扁裁切
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BrowseMode.entries.forEach { m ->
                    val label = when (m) {
                        BrowseMode.INSTALLED -> when {
                            updateCount > 0 -> "${m.label} $installedCount · 更新 $updateCount"
                            installedCount > 0 -> "${m.label} $installedCount"
                            else -> m.label
                        }
                        BrowseMode.ALL -> if (allApps.isNotEmpty()) "${m.label} ${allApps.size}" else m.label
                        else -> m.label
                    }
                    StorePillButton(
                        text = label,
                        selected = mode == m,
                        onClick = { mode = m },
                    )
                }

                Spacer(Modifier.width(6.dp))

                if (searchQuery.isNotBlank()) {
                    StorePillButton(
                        text = "搜索：$searchQuery",
                        selected = true,
                        onClick = { searchOpen = true },
                    )
                    StorePillButton(
                        text = "清除",
                        selected = false,
                        onClick = { searchQuery = "" },
                    )
                } else {
                    StorePillButton(
                        text = "搜索 / 5位码",
                        selected = false,
                        onClick = { searchOpen = true },
                    )
                }

                StorePillButton(
                    text = "扫码传文件",
                    selected = transferOpen,
                    onClick = { transferOpen = true },
                )

                StorePillButton(
                    text = "安装：${com.aiotvlauncher.data.store.SilentApkInstaller.mode.shortLabel}",
                    selected = installModeOpen,
                    onClick = { installModeOpen = true },
                )

                StorePillButton(
                    text = "镜像：${StoreMirrors.selected.label}",
                    selected = false,
                    onClick = {
                        probeHint = null
                        mirrorOpen = true
                    },
                )

                StorePillButton(
                    text = if (StoreCatalog.updating) "更新中…" else "更新目录",
                    selected = false,
                    onClick = {
                        if (!StoreCatalog.updating) {
                            scope.launch {
                                val res = StoreCatalog.refreshOnline(context)
                                val msg = res.getOrElse { "更新失败：${it.message ?: "网络异常"}" }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
            }

            Spacer(Modifier.height(6.dp))

            // 副标题状态条
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = buildString {
                        append("Open Shelf 开源电视应用库")
                        if (StoreCatalog.generated.isNotBlank()) {
                            append(" · 目录日期 ${StoreCatalog.generated}")
                        }
                        append(" · 当前筛选 ${filteredApps.size} 款")
                    },
                    color = Palette.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "直连国内镜像下载安装，按确认键查看详情",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
            }

            Spacer(Modifier.height(10.dp))

            // ── 分类筛选条 ─────────────────────────────────────────────────
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(end = 12.dp),
            ) {
                item(key = "__all_rooms") {
                    StoreRoomChip(
                        text = "全部分类",
                        selected = selectedRoom == null,
                        onClick = { selectedRoom = null },
                    )
                }
                items(visibleRooms, key = { it }) { room ->
                    val count = roomCounts[room] ?: 0
                    StoreRoomChip(
                        text = "${StoreCatalog.roomLabel(room)} $count",
                        selected = selectedRoom == room,
                        onClick = {
                            selectedRoom = if (selectedRoom == room) null else room
                        },
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // ── 主体内容区 ─────────────────────────────────────────────────
            when {
                StoreCatalog.loading && allApps.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("正在加载 Open Shelf 应用目录…", color = Palette.TextSecondary, fontSize = 16.sp)
                    }
                }
                StoreCatalog.loadError != null && allApps.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "目录加载失败：${StoreCatalog.loadError}",
                                color = Palette.Warn,
                                fontSize = 15.sp,
                            )
                            Spacer(Modifier.height(12.dp))
                            StorePillButton(
                                text = "重新加载",
                                selected = true,
                                onClick = {
                                    scope.launch { StoreCatalog.load(context, forceReload = true) }
                                },
                            )
                        }
                    }
                }
                filteredApps.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                when {
                                    mode == BrowseMode.INSTALLED -> "当前还没有与 Open Shelf 匹配的已安装应用"
                                    searchQuery.isNotBlank() -> "没有找到匹配「$searchQuery」的应用"
                                    else -> "当前分类暂无应用"
                                },
                                color = Palette.TextSecondary,
                                fontSize = 15.sp,
                            )
                            if (searchQuery.isNotBlank() || selectedRoom != null) {
                                Spacer(Modifier.height(12.dp))
                                StorePillButton(
                                    text = "重置筛选",
                                    selected = false,
                                    onClick = {
                                        searchQuery = ""
                                        selectedRoom = null
                                    },
                                )
                            }
                        }
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(bottom = 20.dp),
                    ) {
                        items(filteredApps, key = { it.id }) { app ->
                            val job = StoreInstaller.jobs[app.id]
                            val instInfo = installed[app.pkg]
                            StoreAppCard(
                                app = app,
                                installedInfo = instInfo,
                                jobState = job,
                                onClick = { detailApp = app },
                            )
                        }
                    }
                }
            }
        }

        // ── 模态弹窗（互斥单窗口，避免多层 Dialog 叠窗抢焦点） ──────────────────
        when {
            customMirrorInputOpen -> TextInputPanel(
                title = "自定义 GitHub 下载镜像",
                hint = "填写镜像前缀（如 https://gh-proxy.com/）或含 {url} 模板",
                label = "保存并启用",
                initial = StoreMirrors.customTemplate.ifBlank { "https://" },
                selectAllOnOpen = false,
                onDismiss = { customMirrorInputOpen = false },
                onSubmit = { value ->
                    StoreMirrors.setCustomTemplate(context, value)
                    customMirrorInputOpen = false
                    Toast.makeText(
                        context,
                        if (value.isBlank()) "已恢复自动优选" else "已切换至自定义镜像",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
            searchOpen -> TextInputPanel(
                title = "搜索开源电视应用",
                hint = "支持应用名 / 包名 / 仓库 / 分类 / Open Shelf 5位短码",
                label = "搜索",
                initial = searchQuery,
                onDismiss = { searchOpen = false },
                onSubmit = { q ->
                    searchQuery = q.trim()
                    if (searchQuery.isNotBlank() && mode == BrowseMode.TRENDING) {
                        mode = BrowseMode.ALL
                    }
                    searchOpen = false
                },
            )
            transferOpen -> StoreTransferOverlay(
                onClose = { transferOpen = false },
            )
            installModeOpen -> InstallModeOverlay(
                onClose = { installModeOpen = false },
            )
            mirrorOpen -> MirrorPickerOverlay(
                probeHint = probeHint,
                onProbe = {
                    probeHint = "正在测速目录与代理节点…"
                    scope.launch {
                        val res = StoreCatalog.probeCatalogEndpoint()
                        probeHint = res.fold(
                            onSuccess = { (name, ms) -> "目录节点连通正常：$name（${ms} ms）" },
                            onFailure = { "节点测速失败：${it.message ?: "请尝试切换镜像"}" },
                        )
                    }
                },
                onOpenCustom = { customMirrorInputOpen = true },
                onClose = { mirrorOpen = false },
            )
            detailApp != null -> {
                val current = detailApp!!
                StoreDetailOverlay(
                    app = current,
                    installedInfo = installed[current.pkg],
                    jobState = StoreInstaller.jobs[current.id],
                    onClose = { detailApp = null },
                    onOpenMirrorPicker = {
                        probeHint = null
                        mirrorOpen = true
                    },
                )
            }
        }
    }
}

@Composable
private fun StorePillButton(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 10.dp,
        focusedScale = 1.05f,
        baseColor = if (selected) Palette.TextPrimary else Palette.GlassStrong,
        focusedColor = if (selected) Palette.FocusGreen else Palette.SurfaceFocus,
        borderColor = if (selected) Color.Transparent else Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        focusRequester = focusRequester,
        onClick = onClick,
    ) {
        Text(
            text = text,
            color = if (selected) Palette.Ink else Palette.TextPrimary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun StoreRoomChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 8.dp,
        focusedScale = 1.03f,
        baseColor = if (selected) Palette.AccentSoft else Palette.Glass,
        focusedColor = if (selected) Palette.AccentSoft else Palette.SurfaceFocus,
        borderColor = if (selected) Palette.Accent else Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            text = text,
            color = if (selected) Palette.Accent else Palette.TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun StoreAppCard(
    app: StoreApp,
    installedInfo: StoreCatalog.InstalledAppInfo?,
    jobState: StoreInstaller.JobState?,
    onClick: () -> Unit,
) {
    val picked = remember(app.id) { StoreCatalog.pickApk(app) }
    val unsupported = remember(app.id) { StoreCatalog.unsupportedReason(app) }
    val hasUpdate = remember(app.id, installedInfo) { StoreCatalog.hasUpdate(app, installedInfo) }
    val iconUrl = remember(app.art.icon, app.art.banner, StoreMirrors.selected, StoreMirrors.customTemplate) {
        StoreMirrors.imageUrl(app.art.icon ?: app.art.banner)
    }

    val statusText = when (jobState) {
        is StoreInstaller.JobState.Downloading -> {
            val pct = if (jobState.total > 0L) {
                ((jobState.downloaded * 100L) / jobState.total).toInt().coerceIn(0, 100)
            } else 0
            if (pct > 0) "下载中 $pct%" else "下载中"
        }
        is StoreInstaller.JobState.Checking -> "校验中"
        is StoreInstaller.JobState.Installing -> "安装中"
        is StoreInstaller.JobState.Succeeded -> "已安装"
        is StoreInstaller.JobState.Failed -> "安装失败"
        null -> when {
            hasUpdate -> "可更新"
            installedInfo != null -> "已安装"
            unsupported != null -> "不兼容"
            else -> null
        }
    }

    val statusColor = when {
        jobState is StoreInstaller.JobState.Failed || statusText == "不兼容" -> Palette.Warn
        statusText == "可更新" -> Palette.Accent
        statusText == "已安装" -> Palette.FocusGreen
        jobState != null -> Palette.Sky
        else -> Palette.TextSecondary
    }

    FocusableTile(
        modifier = Modifier
            .fillMaxWidth()
            .height(132.dp),
        corner = 14.dp,
        focusedScale = 1.03f,
        baseColor = Palette.Glass,
        focusedColor = Palette.SurfaceFocus,
        borderColor = Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StoreIconBox(
                    name = app.name,
                    iconUrl = iconUrl,
                    sizeDp = 44,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = app.name,
                            color = Palette.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (statusText != null) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = statusText,
                                color = statusColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Palette.InkElevated)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = buildString {
                            append(StoreCatalog.roomLabel(app.room))
                            append(" · ")
                            append(app.displayVersion)
                            if (app.stars > 0) {
                                append(" · ★ ")
                                append(StoreCatalog.formatStars(app.stars))
                            }
                        },
                        color = Palette.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val summary = app.note.ifBlank { app.desc }.ifBlank { app.repo }
            Text(
                text = summary,
                color = Palette.TextSecondary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = app.maker.ifBlank { app.repo },
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = buildString {
                        if (picked != null && picked.size > 0L) {
                            append(StoreCatalog.formatSize(picked.size))
                        } else if (app.apks.isNotEmpty() && app.apks.first().size > 0L) {
                            append(StoreCatalog.formatSize(app.apks.first().size))
                        }
                        if (app.code.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append("#${app.code}")
                        }
                    },
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun StoreIconBox(
    name: String,
    iconUrl: String?,
    sizeDp: Int,
) {
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(shape)
            .background(Palette.InkElevated)
            .border(1.dp, Palette.Hairline, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = Palette.TextSecondary,
            fontSize = (sizeDp / 2).sp,
            fontWeight = FontWeight.Bold,
        )
        if (!iconUrl.isNullOrBlank()) {
            AsyncImage(
                model = iconUrl,
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun StoreDetailOverlay(
    app: StoreApp,
    installedInfo: StoreCatalog.InstalledAppInfo?,
    jobState: StoreInstaller.JobState?,
    onClose: () -> Unit,
    onOpenMirrorPicker: () -> Unit,
) {
    val context = LocalContext.current
    val autoPicked = remember(app.id) { StoreCatalog.pickApk(app) }
    var chosenApk by remember(app.id) { mutableStateOf<StoreApk?>(autoPicked ?: app.apks.firstOrNull()) }
    val unsupported = remember(app.id) { StoreCatalog.unsupportedReason(app) }
    val hasUpdate = remember(app.id, installedInfo) { StoreCatalog.hasUpdate(app, installedInfo) }
    val iconUrl = remember(app.art.icon, app.art.banner, StoreMirrors.selected, StoreMirrors.customTemplate) {
        StoreMirrors.imageUrl(app.art.icon ?: app.art.banner)
    }
    val primaryFocus = remember { FocusRequester() }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // 必须在 Dialog 独立窗口内部监听 isWindowFocused 再抢焦：
        // 此前写在 Dialog 外面，父窗口跑完 LaunchedEffect 时 Dialog 还没拿到窗口焦点，导致焦点丢失。
        val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
        LaunchedEffect(app.id, windowInfo.isWindowFocused) {
            if (!windowInfo.isWindowFocused) return@LaunchedEffect
            repeat(5) { attempt ->
                kotlinx.coroutines.delay(if (attempt == 0) 40L else 80L)
                if (runCatching { primaryFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
            }
        }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xD808080A))
            .padding(horizontal = 36.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        val shape = RoundedCornerShape(18.dp)
        Column(
            modifier = Modifier
                .widthIn(max = 860.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(Palette.InkElevated)
                .border(1.dp, Palette.Hairline, shape)
                .padding(24.dp),
        ) {
            // 上半区可滚动，底部操作按钮栏固定在视口内，防止长简介把「下载并安装」挤出屏幕丢焦
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
            // 顶部信息区
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StoreIconBox(
                    name = app.name,
                    iconUrl = iconUrl,
                    sizeDp = 64,
                )
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.name,
                        color = Palette.TextPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = buildString {
                            append(StoreCatalog.roomLabel(app.room))
                            append(" · ")
                            append(app.displayVersion)
                            if (app.licence.isNotBlank()) append(" · ${app.licence}")
                            if (app.stars > 0) append(" · ★ ${StoreCatalog.formatStars(app.stars)}")
                            if (app.code.isNotBlank()) append(" · 编号 ${app.code}")
                        },
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = buildString {
                            if (app.pkg.isNotBlank()) append("包名：${app.pkg}")
                            if (app.repo.isNotBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append("仓库：${app.repo}")
                            }
                        },
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (installedInfo != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = if (hasUpdate) {
                        "本机已安装：${installedInfo.versionName.ifBlank { installedInfo.versionCode.toString() }}，商店可更新至 ${app.displayVersion}"
                    } else {
                        "本机已安装版本：${installedInfo.versionName.ifBlank { installedInfo.versionCode.toString() }}"
                    },
                    color = if (hasUpdate) Palette.Accent else Palette.FocusGreen,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (unsupported != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "兼容性提示：$unsupported",
                    color = Palette.Warn,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            Spacer(Modifier.height(14.dp))

            val bodyDesc = listOf(app.note, app.desc)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("\n")
            if (bodyDesc.isNotBlank()) {
                Text(
                    text = bodyDesc,
                    color = Palette.TextPrimary,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                )
                Spacer(Modifier.height(12.dp))
            }

            // 最新发行说明
            val latestRelease = app.releases.firstOrNull()
            if (latestRelease != null && latestRelease.notes.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Glass)
                        .border(1.dp, Palette.Hairline, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Column {
                        Text(
                            text = "更新日志 ${latestRelease.version} ${latestRelease.date}".trim(),
                            color = Palette.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = latestRelease.notes,
                            color = Palette.TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // 多架构 APK 选择
            if (app.apks.size > 1) {
                Text(
                    text = "安装包变体（已自动优先匹配本机架构）：",
                    color = Palette.TextSecondary,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(app.apks, key = { it.url }) { apk ->
                        val abiLabel = StoreCatalog.abiOf(apk)
                        val sz = if (apk.size > 0L) " (${StoreCatalog.formatSize(apk.size)})" else ""
                        StoreRoomChip(
                            text = "$abiLabel$sz",
                            selected = chosenApk?.url == apk.url,
                            onClick = { chosenApk = apk },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // 实时下载与安装进度面板
            if (jobState != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Glass)
                        .border(1.dp, Palette.Hairline, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        when (jobState) {
                            is StoreInstaller.JobState.Downloading -> {
                                val fraction = if (jobState.total > 0L) {
                                    (jobState.downloaded.toFloat() / jobState.total.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                val pct = (fraction * 100f).toInt()
                                val speedStr = if (jobState.speedBytesPerSec > 0L) {
                                    "${StoreCatalog.formatSize(jobState.speedBytesPerSec)}/s"
                                } else "连接中"
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "节点：${jobState.mirrorLabel} · $speedStr",
                                        color = Palette.Sky,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = if (jobState.total > 0L) {
                                            "${StoreCatalog.formatSize(jobState.downloaded)} / ${StoreCatalog.formatSize(jobState.total)} ($pct%)"
                                        } else {
                                            StoreCatalog.formatSize(jobState.downloaded)
                                        },
                                        color = Palette.TextSecondary,
                                        fontSize = 12.sp,
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(Palette.Hairline),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(if (fraction > 0f) fraction else 0.05f)
                                            .fillMaxHeight()
                                            .background(Palette.Accent),
                                    )
                                }
                            }
                            is StoreInstaller.JobState.Checking -> {
                                Text(jobState.message, color = Palette.Sky, fontSize = 13.sp)
                            }
                            is StoreInstaller.JobState.Installing -> {
                                Text(jobState.message, color = Palette.Accent, fontSize = 13.sp)
                            }
                            is StoreInstaller.JobState.Succeeded -> {
                                Text(jobState.message, color = Palette.FocusGreen, fontSize = 13.sp)
                            }
                            is StoreInstaller.JobState.Failed -> {
                                Text(
                                    text = jobState.message,
                                    color = Palette.Warn,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
            } // 结束上半区滚动容器

            Spacer(Modifier.height(10.dp))
            // 操作按钮行（常驻底部视口，确保首焦永远可见可达）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val targetApk = chosenApk
                val hasPrimaryAction = jobState is StoreInstaller.JobState.Downloading ||
                    (hasUpdate && targetApk != null) ||
                    (installedInfo != null && (app.pkg.isNotBlank() || targetApk != null)) ||
                    targetApk != null
                when {
                    jobState is StoreInstaller.JobState.Downloading -> {
                        StorePillButton(
                            text = "取消下载",
                            selected = true,
                            focusRequester = primaryFocus,
                            onClick = { StoreInstaller.cancel(app.id) },
                        )
                    }
                    hasUpdate && targetApk != null -> {
                        StorePillButton(
                            text = "更新应用",
                            selected = true,
                            focusRequester = primaryFocus,
                            onClick = { StoreInstaller.startInstall(context, app, targetApk) },
                        )
                        if (app.pkg.isNotBlank()) {
                            StorePillButton(
                                text = "打开",
                                selected = false,
                                onClick = {
                                    if (!StoreCatalog.launchApp(context, app.pkg)) {
                                        Toast.makeText(context, "该应用没有可启动界面", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                            StorePillButton(
                                text = "卸载",
                                selected = false,
                                onClick = { StoreCatalog.uninstallApp(context, app.pkg) },
                            )
                        }
                    }
                    installedInfo != null -> {
                        if (app.pkg.isNotBlank()) {
                            StorePillButton(
                                text = "打开应用",
                                selected = true,
                                focusRequester = primaryFocus,
                                onClick = {
                                    if (!StoreCatalog.launchApp(context, app.pkg)) {
                                        Toast.makeText(context, "该应用没有可启动界面", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                        if (targetApk != null) {
                            StorePillButton(
                                text = "重新安装",
                                selected = false,
                                focusRequester = if (app.pkg.isBlank()) primaryFocus else null,
                                onClick = { StoreInstaller.startInstall(context, app, targetApk) },
                            )
                        }
                        if (app.pkg.isNotBlank()) {
                            StorePillButton(
                                text = "卸载",
                                selected = false,
                                onClick = { StoreCatalog.uninstallApp(context, app.pkg) },
                            )
                        }
                    }
                    targetApk != null -> {
                        StorePillButton(
                            text = if (jobState is StoreInstaller.JobState.Failed) "重试下载并安装" else "下载并安装",
                            selected = true,
                            focusRequester = primaryFocus,
                            onClick = { StoreInstaller.startInstall(context, app, targetApk) },
                        )
                    }
                }

                if (jobState is StoreInstaller.JobState.Failed && !jobState.cachedApkPath.isNullOrBlank()) {
                    StorePillButton(
                        text = "系统安装器安装",
                        selected = false,
                        onClick = {
                            val ok = StoreInstaller.installViaFileProvider(context, File(jobState.cachedApkPath))
                            if (!ok) {
                                Toast.makeText(context, "未找到缓存的安装包或系统阻止拉起", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }

                StorePillButton(
                    text = "切换镜像",
                    selected = false,
                    onClick = onOpenMirrorPicker,
                )

                Spacer(Modifier.weight(1f))

                StorePillButton(
                    text = "返回",
                    selected = false,
                    focusRequester = if (!hasPrimaryAction) primaryFocus else null,
                    onClick = onClose,
                )
            }
        }
    }
    }
}

@Composable
private fun MirrorPickerOverlay(
    probeHint: String?,
    onProbe: () -> Unit,
    onOpenCustom: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(16.dp)
    val firstFocus = remember { FocusRequester() }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
        LaunchedEffect(windowInfo.isWindowFocused) {
            if (!windowInfo.isWindowFocused) return@LaunchedEffect
            repeat(5) { attempt ->
                kotlinx.coroutines.delay(if (attempt == 0) 40L else 80L)
                if (runCatching { firstFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
            }
        }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xD808080A))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(Palette.InkElevated)
                .border(1.dp, Palette.Hairline, shape)
                .padding(22.dp),
        ) {
            Text(
                text = "选择下载镜像源",
                color = Palette.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "国内网络建议选择「自动优选（国内镜像）」，单个节点超时或失败会自动切换下一个节点。",
                color = Palette.TextSecondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(14.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(310.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(MirrorPreset.entries, key = { it.id }) { preset ->
                    val isSelected = StoreMirrors.selected == preset
                    val subtitle = if (preset == MirrorPreset.CUSTOM && StoreMirrors.customTemplate.isNotBlank()) {
                        "当前模板：${StoreMirrors.customTemplate}"
                    } else {
                        preset.desc
                    }
                    FocusableTile(
                        modifier = Modifier.fillMaxWidth(),
                        corner = 10.dp,
                        focusedScale = 1.02f,
                        baseColor = if (isSelected) Palette.AccentSoft else Palette.Glass,
                        focusedColor = Palette.SurfaceFocus,
                        borderColor = if (isSelected) Palette.Accent else Palette.Hairline,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (preset == MirrorPreset.entries.first()) firstFocus else null,
                        onClick = {
                            if (preset == MirrorPreset.CUSTOM && StoreMirrors.customTemplate.isBlank()) {
                                onOpenCustom()
                            } else {
                                StoreMirrors.setPreset(context, preset)
                                Toast.makeText(context, "已切换：${preset.label}", Toast.LENGTH_SHORT).show()
                                onClose()
                            }
                        },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = preset.label,
                                    color = if (isSelected) Palette.Accent else Palette.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = subtitle,
                                    color = Palette.TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isSelected) {
                                Text(
                                    text = "当前使用",
                                    color = Palette.Accent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            if (!probeHint.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = probeHint,
                    color = Palette.Sky,
                    fontSize = 12.sp,
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StorePillButton(
                    text = "配置自定义镜像",
                    selected = false,
                    onClick = onOpenCustom,
                )
                StorePillButton(
                    text = "测试连通性",
                    selected = false,
                    onClick = onProbe,
                )
                Spacer(Modifier.weight(1f))
                StorePillButton(
                    text = "关闭",
                    selected = false,
                    onClick = onClose,
                )
            }
        }
    }
    }
}

@Composable
private fun StoreTransferOverlay(
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(16.dp)
    val closeFocus = remember { FocusRequester() }

    DisposableEffect(Unit) {
        StoreTransferServer.start(context)
        onDispose { StoreTransferServer.stop() }
    }

    val serverUrl = StoreTransferServer.url
    val errorMsg = StoreTransferServer.errorMessage
    val active = StoreTransferServer.activeTransfer
    val records = StoreTransferServer.records
    val qrBitmap = remember(serverUrl) {
        serverUrl?.let { renderTransferQr(it, 360) }
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
        LaunchedEffect(windowInfo.isWindowFocused) {
            if (!windowInfo.isWindowFocused) return@LaunchedEffect
            repeat(5) { attempt ->
                kotlinx.coroutines.delay(if (attempt == 0) 40L else 80L)
                if (runCatching { closeFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xD808080A))
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 880.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Palette.InkElevated)
                    .border(1.dp, Palette.Hairline, shape)
                    .padding(22.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(
                            text = "扫码传文件（同局域网直传）",
                            color = Palette.TextPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "手机扫码或浏览器访问下方地址，支持一次多选传输，传完自动安装或导入对应页",
                            color = Palette.TextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                    FocusableTile(
                        focusRequester = closeFocus,
                        corner = 999.dp,
                        focusedScale = 1.04f,
                        baseColor = Palette.GlassStrong,
                        focusedColor = Palette.SurfaceFocus,
                        borderColor = Palette.Hairline,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = onClose,
                    ) {
                        Text(
                            text = "关闭",
                            color = Palette.TextPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    // ── 左栏：二维码 + 地址 + 支持格式说明 ─────────────────────
                    Column(
                        modifier = Modifier
                            .width(268.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Palette.GlassStrong)
                            .border(1.dp, Palette.Hairline, RoundedCornerShape(14.dp))
                            .padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(182.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White)
                                .padding(8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (qrBitmap != null) {
                                Image(
                                    bitmap = qrBitmap.asImageBitmap(),
                                    contentDescription = "扫码传文件二维码",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Text(
                                    text = errorMsg ?: "正在启动服务…",
                                    color = Color(0xFF333333),
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(8.dp),
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = serverUrl ?: "服务未就绪",
                            color = if (serverUrl != null) Palette.Accent else Color(0xFFF87171),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("APK → 自动调起安装", color = Palette.TextSecondary, fontSize = 11.sp)
                            Text("TXT / EPUB → 导入「阅读」小说书架", color = Palette.TextSecondary, fontSize = 11.sp)
                            Text("CBZ / ZIP / PDF → 导入「阅读」漫画书架", color = Palette.TextSecondary, fontSize = 11.sp)
                            Text("MP3 / FLAC / M4A / LRC → 导入「音乐」", color = Palette.TextSecondary, fontSize = 11.sp)
                        }
                    }

                    // ── 右栏：实时进度 + 传输记录 ───────────────────────────────
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        if (active != null) {
                            val pct = if (active.totalBytes > 0L) {
                                (active.receivedBytes.toFloat() / active.totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Palette.GlassStrong)
                                    .border(1.dp, Palette.Accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                                    .padding(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "正在接收：${active.fileName}",
                                        color = Palette.TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${(pct * 100).toInt()}%",
                                        color = Palette.Accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Palette.Hairline),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(pct)
                                            .fillMaxHeight()
                                            .background(Palette.Accent),
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "${StoreTransferServer.formatSize(active.receivedBytes)} / ${StoreTransferServer.formatSize(active.totalBytes)}",
                                    color = Palette.TextSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "传输记录（${records.size}）",
                                color = Palette.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "APK 条目按确认键可再次调起安装",
                                color = Palette.TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                        Spacer(Modifier.height(8.dp))

                        if (records.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Palette.GlassStrong)
                                    .border(1.dp, Palette.Hairline, RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "等待手机上传文件…",
                                    color = Palette.TextMuted,
                                    fontSize = 13.sp,
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(records, key = { it.id }) { rec ->
                                    val canReinstall = rec.category == StoreTransferServer.FileCategory.APK &&
                                        !rec.localPath.isNullOrBlank()
                                    FocusableTile(
                                        modifier = Modifier.fillMaxWidth(),
                                        corner = 11.dp,
                                        focusedScale = 1.01f,
                                        baseColor = Palette.GlassStrong,
                                        focusedColor = Palette.SurfaceFocus,
                                        borderColor = Palette.Hairline,
                                        focusedBorderColor = Palette.FocusRing,
                                        onClick = {
                                            if (canReinstall) {
                                                val (_, msg) = StoreInstaller.installLocalApk(
                                                    context,
                                                    File(rec.localPath!!),
                                                    rec.fileName,
                                                )
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            } else {
                                                Toast.makeText(context, rec.status, Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 9.dp),
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                Text(
                                                    text = rec.fileName,
                                                    color = Palette.TextPrimary,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    text = "${rec.category.label} · ${StoreTransferServer.formatSize(rec.sizeBytes)}",
                                                    color = Palette.TextSecondary,
                                                    fontSize = 11.sp,
                                                )
                                            }
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                text = rec.status,
                                                color = if (rec.ok) Color(0xFF4ADE80) else Color(0xFFF87171),
                                                fontSize = 11.sp,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StorePillButton(
                        text = "重启服务 / 刷新地址",
                        selected = false,
                        onClick = {
                            StoreTransferServer.stop()
                            StoreTransferServer.start(context)
                        },
                    )
                    if (records.isNotEmpty()) {
                        StorePillButton(
                            text = "清空记录",
                            selected = false,
                            onClick = { StoreTransferServer.clearRecords() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InstallModeOverlay(
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var rootStatus by remember { mutableStateOf("检测中…") }
    var adbStatus by remember { mutableStateOf("检测中…") }
    var adbProbing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val hasRoot = com.aiotvlauncher.data.store.SilentApkInstaller.isRootAvailable()
            val adbProbe = com.aiotvlauncher.data.store.LocalAdbClient.probe(
                context,
                port = com.aiotvlauncher.data.store.SilentApkInstaller.adbPort,
                allowPrompt = false,
            )
            rootStatus = if (hasRoot) "可用（su uid=0，可免弹窗直装）" else "未获取 Root"
            adbStatus = adbProbe.message
        }
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
        LaunchedEffect(windowInfo.isWindowFocused) {
            if (!windowInfo.isWindowFocused) return@LaunchedEffect
            repeat(5) {
                if (runCatching { firstFocus.requestFocus(); true }.getOrDefault(false)) return@LaunchedEffect
                kotlinx.coroutines.delay(50)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB804060A)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.68f)
                    .widthIn(max = 760.dp)
                    .then(Modifier.padding(vertical = 24.dp))
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF141820))
                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(18.dp))
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "应用安装方式（支持免电脑本地 ADB / Root 静默安装）",
                        color = Palette.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    StorePillButton(text = "关闭", selected = false, onClick = onClose)
                }

                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0E1218))
                        .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Root 权限：$rootStatus", color = Palette.TextPrimary, fontSize = 12.sp)
                    Text(
                        "本地 ADB (127.0.0.1:${com.aiotvlauncher.data.store.SilentApkInstaller.adbPort})：$adbStatus",
                        color = Palette.TextSecondary,
                        fontSize = 12.sp,
                    )
                }

                Spacer(Modifier.height(12.dp))
                com.aiotvlauncher.data.store.SilentApkInstaller.InstallMode.entries.forEachIndexed { idx, m ->
                    val active = com.aiotvlauncher.data.store.SilentApkInstaller.mode == m
                    FocusableTile(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        corner = 12.dp,
                        focusedScale = 1.02f,
                        baseColor = if (active) Color(0x282CE26B) else Palette.GlassStrong,
                        focusedColor = Palette.SurfaceFocus,
                        borderColor = if (active) Palette.FocusGreen else Palette.Hairline,
                        focusedBorderColor = Palette.FocusRing,
                        focusRequester = if (idx == 0) firstFocus else null,
                        onClick = {
                            com.aiotvlauncher.data.store.SilentApkInstaller.setMode(context, m)
                        },
                    ) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Text(
                                (if (active) "✓ " else "") + m.label,
                                color = Palette.TextPrimary,
                                fontSize = 13.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(m.desc, color = Palette.TextSecondary, fontSize = 11.5.sp)
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorePillButton(
                        text = if (adbProbing) "正在检测/等待授权…" else "检测 / 预授权本地 ADB",
                        selected = true,
                        onClick = {
                            if (adbProbing) return@StorePillButton
                            adbProbing = true
                            adbStatus = "正在连接 127.0.0.1:${com.aiotvlauncher.data.store.SilentApkInstaller.adbPort}…"
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val res = com.aiotvlauncher.data.store.LocalAdbClient.probe(
                                    context,
                                    port = com.aiotvlauncher.data.store.SilentApkInstaller.adbPort,
                                    allowPrompt = true,
                                    onStatus = { msg -> adbStatus = msg },
                                )
                                adbStatus = res.message
                                adbProbing = false
                            }
                        },
                    )
                    StorePillButton(
                        text = "重新检测 Root",
                        selected = false,
                        onClick = {
                            rootStatus = "检测中…"
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val ok = com.aiotvlauncher.data.store.SilentApkInstaller.isRootAvailable()
                                rootStatus = if (ok) "可用（su uid=0，可免弹窗直装）" else "未获取 Root"
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun renderTransferQr(content: String, sizePx: Int): Bitmap? = runCatching {
    val hints = mapOf(
        EncodeHintType.MARGIN to 1,
        EncodeHintType.CHARACTER_SET to "UTF-8",
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
    for (y in 0 until sizePx) {
        for (x in 0 until sizePx) {
            bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    bmp
}.getOrNull()
