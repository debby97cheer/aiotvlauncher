package com.aiotvlauncher.feature.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import com.aiotvlauncher.data.plugin.FeaturePluginManager
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 功能插件中心（真·外置在线插件市场）：
 * - 主壳默认仅保留「应用、影视、设置」，商店/动漫/直播/音乐/B站/A站/抖音/红果/短剧/阅读均托管于独立 GitHub 插件仓库；
 * - 按网络自动在「GitHub 直连」与国内多镜像源间切换拉取清单和下载 `.apk` 插件包；
 * - 支持一键在线安装、更新、启停、真卸载（删除本地 `.apk`）、自定义插件仓库 URL 与第三方直链安装。
 */
@Composable
internal fun FeaturePluginPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var urlDialogOpen by remember { mutableStateOf(false) }
    var repoDialogOpen by remember { mutableStateOf(false) }
    var loadingCatalog by remember { mutableStateOf(false) }
    var searchingCommunity by remember { mutableStateOf(false) }
    var busyHint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        FeaturePluginManager.init(context)
        if (FeaturePluginManager.remoteCatalog.isEmpty()) {
            loadingCatalog = true
            FeaturePluginManager.fetchRemoteCatalog(context)
            loadingCatalog = false
        }
    }

    val remoteList = FeaturePluginManager.remoteCatalog
    val installedList = FeaturePluginManager.externalPlugins
    val communityList = FeaturePluginManager.communityRepos
    val communityUpdates = FeaturePluginManager.communityUpdates
    val downloadingId = FeaturePluginManager.downloadingPluginId
    val dlProgress = FeaturePluginManager.downloadProgress
    val downloadTasks = FeaturePluginManager.downloadTasks
    val activeDlCount = downloadTasks.values.count {
        it.status == FeaturePluginManager.DownloadStatus.DOWNLOADING ||
            it.status == FeaturePluginManager.DownloadStatus.INSTALLING
    }

    Column(Modifier.fillMaxWidth()) {
        SectionLabel("极简核心 + 在线插件仓库")
        Text(
            text = "主程序仅保留「应用、影视、我的、设置」，所有扩展插件均独立托管在 GitHub 插件仓库按需在线下载（支持多插件同时下载、暂停断点续传、低速自动换源与即时取消）。",
            color = Palette.TextMuted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        Text(
            text = buildString {
                append("当前网络通道：${FeaturePluginManager.activeChannelLabel}   ·   已装插件：${installedList.size} 个")
                if (activeDlCount > 0) append("   ·   并发下载中：$activeDlCount 个")
            },
            color = Palette.Accent,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmallButton(label = if (loadingCatalog) "刷新中…" else "刷新在线插件库") {
                if (loadingCatalog) return@SmallButton
                scope.launch {
                    loadingCatalog = true
                    val res = FeaturePluginManager.fetchRemoteCatalog(context)
                    FeaturePluginManager.checkCommunityUpdates(context)
                    loadingCatalog = false
                    res.onSuccess {
                        Toast.makeText(context, "已同步 ${it.size} 个在线插件（${FeaturePluginManager.activeChannelLabel}）", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(context, "拉取失败：${it.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            SmallButton(label = if (searchingCommunity) "搜索中…" else "发现社区插件") {
                if (searchingCommunity) return@SmallButton
                scope.launch {
                    searchingCommunity = true
                    val res = FeaturePluginManager.discoverCommunityRepos(context)
                    searchingCommunity = false
                    res.onSuccess {
                        Toast.makeText(context, "全 GitHub 发现 ${it.size} 个社区插件项目", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(context, "社区搜索失败：${it.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            SmallButton(label = "从链接/GitHub安装") { urlDialogOpen = true }
            SmallButton(label = "插件仓库地址") { repoDialogOpen = true }
            SmallButton(label = "扫描本地") {
                val list = FeaturePluginManager.scanExternalPlugins(context)
                Toast.makeText(context, "扫描完成：已识别 ${list.size} 个本地插件", Toast.LENGTH_SHORT).show()
            }
        }

        busyHint?.let { msg ->
            Spacer(Modifier.height(6.dp))
            Text(msg, color = Palette.Accent, fontSize = 12.sp)
        }
        FeaturePluginManager.registryError?.let { err ->
            Spacer(Modifier.height(6.dp))
            Text("在线仓库拉取异常：$err", color = Palette.Warn, fontSize = 12.sp)
        }

        val remoteMap = remember(remoteList, communityUpdates) {
            LinkedHashMap<String, FeaturePluginManager.RemotePluginInfo>().apply {
                remoteList.forEach { put(it.id, it) }
                communityUpdates.forEach { (id, info) -> if (!containsKey(id)) put(id, info) }
            }
        }
        val installedIds = remember(installedList) { installedList.map { it.manifest.id }.toSet() }
        // 已安装列表：有新版本的插件自动置顶排序，方便一眼一键更新
        val sortedInstalled = remember(installedList, remoteMap) {
            installedList.sortedByDescending { local ->
                val remote = remoteMap[local.manifest.id]
                remote != null && remote.version != local.manifest.version
            }
        }
        val availableList = remember(remoteList, installedIds) {
            remoteList.filter { it.id !in installedIds }
        }
        val updateCount = remember(sortedInstalled, remoteMap) {
            sortedInstalled.count { local ->
                val remote = remoteMap[local.manifest.id]
                remote != null && remote.version != local.manifest.version
            }
        }

        val cols = if (Metrics.compact()) 1 else 3

        // ── 分区 1：已安装扩展插件（三列网格展示，有新版自动高亮置顶）──
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionLabel(
                if (updateCount > 0) {
                    "已安装扩展插件（${sortedInstalled.size} 个 · $updateCount 个可更新）"
                } else {
                    "已安装扩展插件（${sortedInstalled.size} 个）"
                },
            )
            if (updateCount > 1) {
                CompactActionButton("全部更新($updateCount)") {
                    sortedInstalled.forEach { local ->
                        val remote = remoteMap[local.manifest.id]
                        if (remote != null && local.manifest.version != remote.version) {
                            FeaturePluginManager.startOrResumeDownload(context, remote) { res ->
                                res.onSuccess { m ->
                                    Toast.makeText(context, "已更新「${m.tabLabel}」至 v${m.version}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    Toast.makeText(context, "已开始并发更新 $updateCount 个插件", Toast.LENGTH_SHORT).show()
                }
            }
        }
        Spacer(Modifier.height(6.dp))

        if (sortedInstalled.isEmpty()) {
            Text(
                text = "尚未安装任何扩展插件，可在下方「未安装的官方插件」中按需一键安装。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            )
        } else {
            sortedInstalled.chunked(cols).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { local ->
                        val remote = remoteMap[local.manifest.id]
                        val dlTask = downloadTasks[local.manifest.id]
                        val hasUpdate = remote != null && local.manifest.version != remote.version
                        val displayName = remote?.name ?: local.manifest.tabLabel

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    when {
                                        hasUpdate -> Palette.Warn.copy(alpha = 0.14f)
                                        local.enabled && local.loadError == null -> Palette.Accent.copy(alpha = 0.14f)
                                        else -> Palette.Glass
                                    },
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = displayName,
                                    color = if (hasUpdate) Palette.Warn else Palette.Accent,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = "v${local.manifest.version}",
                                    color = Palette.TextMuted,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                )
                                if (hasUpdate && remote != null) {
                                    Text(
                                        text = "→v${remote.version}",
                                        color = Color(0xFF0A0A0C),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(Palette.Warn)
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = when {
                                    local.loadError != null -> "加载异常：${local.loadError}"
                                    else -> remote?.description ?: local.manifest.description.ifBlank { local.manifest.id }
                                },
                                color = if (local.loadError != null) Palette.Warn else Palette.TextMuted,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                maxLines = 2,
                                minLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(8.dp))
                            if (dlTask != null) {
                                PluginDownloadControlBar(
                                    task = dlTask,
                                    actionWord = "更新",
                                    onPause = { FeaturePluginManager.pauseDownload(local.manifest.id) },
                                    onResume = {
                                        FeaturePluginManager.startOrResumeDownload(context, dlTask.info) { res ->
                                            res.onSuccess { m ->
                                                Toast.makeText(context, "已更新「${m.tabLabel}」至 v${m.version}", Toast.LENGTH_SHORT).show()
                                            }.onFailure { err ->
                                                if (err.message != "已暂停") {
                                                    Toast.makeText(context, "更新失败：${err.message}", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        }
                                    },
                                    onSwitchMirror = {
                                        FeaturePluginManager.switchMirrorAndRetry(context, local.manifest.id) { res ->
                                            res.onSuccess { m ->
                                                Toast.makeText(context, "已更新「${m.tabLabel}」至 v${m.version}", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    onCancel = { FeaturePluginManager.cancelDownload(context, local.manifest.id) },
                                )
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (hasUpdate && remote != null) {
                                        SmallButton(label = "更新") {
                                            FeaturePluginManager.startOrResumeDownload(context, remote) { res ->
                                                res.onSuccess { m ->
                                                    Toast.makeText(context, "已更新「${m.tabLabel}」至 v${m.version}", Toast.LENGTH_SHORT).show()
                                                }.onFailure { err ->
                                                    if (err.message != "已暂停") {
                                                        Toast.makeText(context, "更新失败：${err.message}", Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    SmallButton(label = if (local.enabled) "停用" else "启用") {
                                        FeaturePluginManager.setExternalEnabled(context, local.manifest.id, !local.enabled)
                                    }
                                    SmallButton(label = "卸载") {
                                        FeaturePluginManager.uninstallExternal(context, local.manifest.id)
                                        Toast.makeText(context, "已卸载并删除「$displayName」插件包", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                    repeat(cols - rowItems.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }

        // ── 分区 2：未安装的官方在线插件（三列网格展示）──
        Spacer(Modifier.height(14.dp))
        SectionLabel("未安装的官方插件（${availableList.size} 个可用）")
        Spacer(Modifier.height(6.dp))

        if (loadingCatalog && remoteList.isEmpty()) {
            Text(
                text = "正在通过直连 / 国内镜像拉取官方插件清单…",
                color = Palette.TextMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )
        } else if (remoteList.isEmpty()) {
            Text(
                text = "暂未获取到在线插件清单，请点击上方「刷新在线插件库」重试，或检查网络连接。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )
        } else if (availableList.isEmpty()) {
            Text(
                text = "所有官方在线扩展插件均已安装。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )
        } else {
            availableList.chunked(cols).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { remote ->
                        val dlTask = downloadTasks[remote.id]
                        val sizeMb = if (remote.sizeBytes > 0) {
                            if (remote.sizeBytes >= 1024 * 1024) {
                                "%.1fMB".format(remote.sizeBytes / (1024.0 * 1024.0))
                            } else {
                                "${(remote.sizeBytes / 1024).coerceAtLeast(1)}KB"
                            }
                        } else ""

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.Glass)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = remote.name,
                                    color = Palette.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = remote.category,
                                    color = Palette.TextMuted,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(Color(0x1FFFFFFF))
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = buildString {
                                    append("v${remote.version}")
                                    if (sizeMb.isNotEmpty()) append(" · $sizeMb")
                                },
                                color = Palette.TextMuted,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = remote.description,
                                color = Palette.TextMuted,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                maxLines = 2,
                                minLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(8.dp))
                            if (dlTask != null) {
                                PluginDownloadControlBar(
                                    task = dlTask,
                                    actionWord = "下载",
                                    onPause = { FeaturePluginManager.pauseDownload(remote.id) },
                                    onResume = {
                                        FeaturePluginManager.startOrResumeDownload(context, remote) { res ->
                                            res.onSuccess { m ->
                                                Toast.makeText(context, "已安装「${m.tabLabel}」v${m.version}，已加入顶栏", Toast.LENGTH_SHORT).show()
                                            }.onFailure { err ->
                                                if (err.message != "已暂停") {
                                                    Toast.makeText(context, "安装失败：${err.message}", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        }
                                    },
                                    onSwitchMirror = {
                                        FeaturePluginManager.switchMirrorAndRetry(context, remote.id) { res ->
                                            res.onSuccess { m ->
                                                Toast.makeText(context, "已安装「${m.tabLabel}」v${m.version}，已加入顶栏", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    onCancel = { FeaturePluginManager.cancelDownload(context, remote.id) },
                                )
                            } else {
                                SmallButton(label = "在线安装") {
                                    FeaturePluginManager.startOrResumeDownload(context, remote) { res ->
                                        res.onSuccess { m ->
                                            Toast.makeText(context, "已安装「${m.tabLabel}」v${m.version}，已加入顶栏", Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            if (err.message != "已暂停") {
                                                Toast.makeText(context, "安装失败：${err.message}", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    repeat(cols - rowItems.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }

        // ── 分区 3：全 GitHub 发现的社区插件仓库（三列网格展示）──
        if (communityList.isNotEmpty() || FeaturePluginManager.communityError != null) {
            Spacer(Modifier.height(14.dp))
            SectionLabel("GitHub 社区发现的插件（${communityList.size} 个仓库）")
            Spacer(Modifier.height(6.dp))
            FeaturePluginManager.communityError?.let { err ->
                Text("社区搜索提示：$err", color = Palette.Warn, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
            }
            communityList.chunked(cols).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { repo ->
                        val isBusy = downloadingId == "gh_${repo.fullName.lowercase()}"
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.Glass)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = repo.name,
                                    color = Palette.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = "★${repo.stars}",
                                    color = Palette.Warn,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${repo.owner} · ${repo.updatedAt}",
                                color = Palette.TextMuted,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = repo.description,
                                color = Palette.TextMuted,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                maxLines = 2,
                                minLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(8.dp))
                            if (isBusy) {
                                Text(
                                    text = if (dlProgress >= 0) "安装中 $dlProgress%" else "识别中…",
                                    color = Palette.Accent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            } else {
                                SmallButton(label = "识别并安装") {
                                    if (downloadingId != null) return@SmallButton
                                    scope.launch {
                                        busyHint = "正在自动识别 ${repo.fullName} 最新 Release…"
                                        val res = FeaturePluginManager.installFromGithubRepo(
                                            context = context,
                                            owner = repo.owner,
                                            repo = repo.name,
                                            defaultBranch = repo.defaultBranch,
                                        )
                                        busyHint = null
                                        res.onSuccess { m ->
                                            Toast.makeText(context, "已安装社区插件「${m.tabLabel}」v${m.version}", Toast.LENGTH_LONG).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, "安装失败：${err.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    repeat(cols - rowItems.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }

    if (urlDialogOpen) {
        TextInputPanel(
            title = "从链接 / GitHub 仓库安装插件",
            hint = "支持直接粘贴 GitHub 项目页（github.com/作者/项目）、releases/tag/vX.Y、owner/repo 简写，或 .apk / .aiotv-plug 直链（全程自动适配国内镜像加速）",
            label = "GitHub 仓库 / Release / APK 链接",
            initial = "",
            onDismiss = { urlDialogOpen = false },
            onSubmit = { raw ->
                urlDialogOpen = false
                if (raw.isBlank()) return@TextInputPanel
                scope.launch {
                    busyHint = "正在下载并校验功能插件…"
                    val res = FeaturePluginManager.installFromUrl(context, raw)
                    busyHint = null
                    res.onSuccess { m ->
                        Toast.makeText(context, "已安装「${m.tabLabel}」v${m.version}，已加入顶栏", Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(context, "安装失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }

    if (repoDialogOpen) {
        TextInputPanel(
            title = "自定义在线插件仓库地址",
            hint = "输入 registry.json 地址，留空恢复默认官方仓库（debby97cheer/aiotv-plugins）",
            label = "仓库 registry.json URL",
            initial = FeaturePluginManager.registryUrl,
            onDismiss = { repoDialogOpen = false },
            onSubmit = { raw ->
                repoDialogOpen = false
                FeaturePluginManager.setRegistryUrl(context, raw)
                scope.launch {
                    loadingCatalog = true
                    val res = FeaturePluginManager.fetchRemoteCatalog(context)
                    loadingCatalog = false
                    res.onSuccess {
                        Toast.makeText(context, "已切换并拉取 ${it.size} 个插件", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(context, "拉取失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
}

@Composable
private fun PluginDownloadControlBar(
    task: FeaturePluginManager.PluginDownloadTask,
    actionWord: String,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSwitchMirror: () -> Unit,
    onCancel: () -> Unit,
) {
    val pct = task.progress.coerceAtLeast(0)
    val frac = if (task.totalBytes > 0L) {
        (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val speedStr = when {
        task.speedBytesPerSec >= 1024L * 1024L -> "%.1fMB/s".format(task.speedBytesPerSec / (1024.0 * 1024.0))
        task.speedBytesPerSec >= 1024L -> "${task.speedBytesPerSec / 1024}KB/s"
        else -> ""
    }
    val statusText = when (task.status) {
        FeaturePluginManager.DownloadStatus.DOWNLOADING -> buildString {
            append(if (task.progress >= 0) "${actionWord}中 $pct%" else "${actionWord}中…")
            if (speedStr.isNotEmpty()) append(" · $speedStr")
            if (task.channelLabel.isNotBlank()) append(" · ${task.channelLabel}")
        }
        FeaturePluginManager.DownloadStatus.PAUSED -> "已暂停 $pct%（断点已保留）"
        FeaturePluginManager.DownloadStatus.INSTALLING -> "校验安装中…"
        FeaturePluginManager.DownloadStatus.FAILED -> "失败：${task.error.orEmpty().take(28)}"
    }
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = statusText,
            color = if (task.status == FeaturePluginManager.DownloadStatus.FAILED) Palette.Warn else Palette.Accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color(0x28FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(if (task.status == FeaturePluginManager.DownloadStatus.INSTALLING) 1f else frac)
                    .fillMaxHeight()
                    .background(if (task.status == FeaturePluginManager.DownloadStatus.FAILED) Palette.Warn else Palette.Accent),
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (task.status) {
                FeaturePluginManager.DownloadStatus.DOWNLOADING -> {
                    CompactActionButton("暂停", onPause)
                    CompactActionButton("换源", onSwitchMirror)
                    CompactActionButton("取消", onCancel)
                }
                FeaturePluginManager.DownloadStatus.PAUSED -> {
                    CompactActionButton("继续", onResume)
                    CompactActionButton("换源", onSwitchMirror)
                    CompactActionButton("取消", onCancel)
                }
                FeaturePluginManager.DownloadStatus.FAILED -> {
                    CompactActionButton("重试", onResume)
                    CompactActionButton("换源", onSwitchMirror)
                    CompactActionButton("取消", onCancel)
                }
                FeaturePluginManager.DownloadStatus.INSTALLING -> {
                    Text("即将完成…", color = Palette.TextMuted, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun CompactActionButton(label: String, onClick: () -> Unit) {
    FocusableTile(
        corner = 8.dp,
        focusedScale = 1.04f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color(0x28FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = Palette.TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    FocusableTile(
        corner = 10.dp,
        focusedScale = 1.03f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color(0x28FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            text = label,
            color = Palette.TextPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}
