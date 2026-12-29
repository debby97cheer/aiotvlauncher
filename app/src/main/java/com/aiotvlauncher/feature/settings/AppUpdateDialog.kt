package com.aiotvlauncher.feature.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aiotvlauncher.data.store.StoreMirrors
import com.aiotvlauncher.data.update.AppUpdater
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * 启动发现新版 / 设置页手动检查后的全局升级弹窗：
 * - 遥控器与触屏双友好，打开时自动聚焦「立即升级」按钮；
 * - 展示当前版本 → 新版本、自动匹配的架构包信息、更新日志、国内镜像切换与实时下载进度条；
 * - 点「稍后再说」记住已忽略版本，不再重复弹窗直到发布更新的版本。
 */
@Composable
fun AppUpdateDialog() {
    val release = AppUpdater.latestRelease ?: return
    val ctx = LocalContext.current
    val (curName, _) = remember { AppUpdater.currentVersion(ctx) }
    val matchedApk = remember(release) {
        AppUpdater.pickApkForDevice(release, Build.SUPPORTED_ABIS.toList())
    }
    val dlState = AppUpdater.downloadState
    val primaryFocus = remember { FocusRequester() }
    val secondaryFocus = remember { FocusRequester() }
    val mirrorFocus = remember { FocusRequester() }

    LaunchedEffect(dlState::class) {
        delay(80)
        runCatching { primaryFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            if (dlState !is AppUpdater.DownloadState.Downloading && dlState !is AppUpdater.DownloadState.Verifying) {
                AppUpdater.dismissDialog()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        GlassPanel(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 560.dp)
                .fillMaxWidth(0.9f),
            corner = 22.dp,
            color = Color(0xF514161D),
            borderColor = Palette.Hairline,
        ) {
            Column(Modifier.padding(22.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "发现新版本 v${release.versionName}",
                            color = Palette.TextPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(4.dp))
                        val sizePart = matchedApk?.let {
                            val sz = if (it.size > 0L) " · ${AppUpdater.formatBytes(it.size)}" else ""
                            " · ${it.abi}$sz"
                        }.orEmpty()
                        Text(
                            "当前 v$curName → 新版 v${release.versionName}$sizePart",
                            color = Palette.TextMuted,
                            fontSize = 12.5.sp,
                        )
                    }
                    if (release.sourceLabel.isNotBlank()) {
                        Text(
                            release.sourceLabel,
                            color = Color(0xFF93C5FD),
                            fontSize = 11.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x223B82F6))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // 更新与修复内容标题 + 发布时间
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "本次更新与修复内容",
                        color = Palette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    val pubDate = release.publishedAt.take(10)
                    if (pubDate.isNotBlank()) {
                        Text(
                            "发布于 $pubDate",
                            color = Palette.TextMuted,
                            fontSize = 11.5.sp,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))

                // 更新日志区域（支持多行条目标注与滚动查看）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp, max = 250.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x14FFFFFF))
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val lines = release.changelog
                        .ifBlank { "包含体验优化与问题修复，推荐升级至最新版本。" }
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                    lines.forEach { line ->
                        val formatted = if (line.startsWith("-") || line.startsWith("•") || line.startsWith("·")) {
                            "· " + line.trimStart('-', '•', '·', ' ')
                        } else {
                            line
                        }
                        Text(
                            formatted,
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // 镜像线路切换条（复用应用商店国内加速线路）
                val mirrorCycle = remember {
                    listOf(
                        StoreMirrors.MirrorPreset.AUTO,
                        StoreMirrors.MirrorPreset.GH_PROXY_COM,
                        StoreMirrors.MirrorPreset.GH_PROXY_ORG,
                        StoreMirrors.MirrorPreset.GHPROXY_NET,
                        StoreMirrors.MirrorPreset.HK_GH_PROXY,
                        StoreMirrors.MirrorPreset.DIRECT,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("下载镜像：", color = Palette.TextMuted, fontSize = 12.sp)
                    UpdateDialogButton(
                        text = StoreMirrors.selected.label,
                        modifier = Modifier
                            .focusRequester(mirrorFocus)
                            .focusProperties {
                                down = primaryFocus
                            },
                    ) {
                        val idx = mirrorCycle.indexOf(StoreMirrors.selected)
                        val next = mirrorCycle[(idx + 1) % mirrorCycle.size]
                        StoreMirrors.setPreset(ctx, next)
                    }
                    Spacer(Modifier.weight(1f))
                    Text("支持免代理国内加速", color = Palette.TextMuted, fontSize = 11.sp)
                }

                // 实时下载/校验/安装状态
                when (dlState) {
                    is AppUpdater.DownloadState.Idle -> Unit
                    is AppUpdater.DownloadState.Downloading -> {
                        Spacer(Modifier.height(12.dp))
                        val frac = if (dlState.total > 0L) {
                            (dlState.downloaded.toFloat() / dlState.total.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val pct = (frac * 100f).toInt()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "正在下载（${dlState.mirrorLabel}）$pct%",
                                color = Palette.TextPrimary,
                                fontSize = 12.sp,
                            )
                            val speed = if (dlState.speedBytesPerSec > 0L) {
                                "${AppUpdater.formatBytes(dlState.speedBytesPerSec)}/s"
                            } else "连接中…"
                            Text(
                                "${AppUpdater.formatBytes(dlState.downloaded)} / ${AppUpdater.formatBytes(dlState.total)} · $speed",
                                color = Palette.TextMuted,
                                fontSize = 11.5.sp,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0x28FFFFFF)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(frac)
                                    .background(Color(0xFF60A5FA)),
                            )
                        }
                    }
                    is AppUpdater.DownloadState.Verifying -> {
                        Spacer(Modifier.height(12.dp))
                        Text(dlState.message, color = Color(0xFF93C5FD), fontSize = 12.5.sp)
                    }
                    is AppUpdater.DownloadState.Installing -> {
                        Spacer(Modifier.height(12.dp))
                        Text(dlState.message, color = Color(0xFF86EFAC), fontSize = 12.5.sp)
                    }
                    is AppUpdater.DownloadState.ReadyToInstall -> {
                        Spacer(Modifier.height(12.dp))
                        Text(dlState.message, color = Color(0xFF86EFAC), fontSize = 12.5.sp)
                    }
                    is AppUpdater.DownloadState.Succeeded -> {
                        Spacer(Modifier.height(12.dp))
                        Text(dlState.message, color = Color(0xFF86EFAC), fontSize = 12.5.sp)
                    }
                    is AppUpdater.DownloadState.Failed -> {
                        Spacer(Modifier.height(12.dp))
                        Text(dlState.message, color = Color(0xFFFCA5A5), fontSize = 12.5.sp)
                    }
                }

                Spacer(Modifier.height(18.dp))

                // 操作按钮行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when (dlState) {
                        is AppUpdater.DownloadState.Downloading,
                        is AppUpdater.DownloadState.Verifying -> {
                            UpdateDialogButton(
                                text = "取消下载",
                                modifier = Modifier
                                    .focusRequester(secondaryFocus)
                                    .focusProperties {
                                        up = mirrorFocus
                                        right = primaryFocus
                                    },
                            ) { AppUpdater.cancelDownload() }
                            Spacer(Modifier.width(10.dp))
                            UpdateDialogButton(
                                text = "后台下载",
                                modifier = Modifier
                                    .focusRequester(primaryFocus)
                                    .focusProperties {
                                        up = mirrorFocus
                                        left = secondaryFocus
                                    },
                            ) { AppUpdater.dismissDialog() }
                        }
                        is AppUpdater.DownloadState.Installing -> {
                            UpdateDialogButton(
                                text = "隐藏",
                                modifier = Modifier
                                    .focusRequester(primaryFocus)
                                    .focusProperties { up = mirrorFocus },
                            ) { AppUpdater.dismissDialog() }
                        }
                        is AppUpdater.DownloadState.ReadyToInstall -> {
                            UpdateDialogButton(
                                text = "稍后",
                                modifier = Modifier
                                    .focusRequester(secondaryFocus)
                                    .focusProperties {
                                        up = mirrorFocus
                                        right = primaryFocus
                                    },
                            ) { AppUpdater.dismissDialog() }
                            Spacer(Modifier.width(10.dp))
                            PrimaryUpdateButton(
                                text = "立即安装",
                                focusRequester = primaryFocus,
                                upFocus = mirrorFocus,
                                leftFocus = secondaryFocus,
                            ) {
                                AppUpdater.triggerSystemInstall(ctx, dlState.apkPath)
                            }
                        }
                        is AppUpdater.DownloadState.Succeeded -> {
                            PrimaryUpdateButton(
                                text = "完成",
                                focusRequester = primaryFocus,
                                upFocus = mirrorFocus,
                            ) { AppUpdater.dismissDialog() }
                        }
                        is AppUpdater.DownloadState.Idle,
                        is AppUpdater.DownloadState.Failed -> {
                            UpdateDialogButton(
                                text = "稍后再说",
                                modifier = Modifier
                                    .focusRequester(secondaryFocus)
                                    .focusProperties {
                                        up = mirrorFocus
                                        right = primaryFocus
                                    },
                            ) {
                                AppUpdater.ignoreRelease(ctx, release)
                            }
                            Spacer(Modifier.width(10.dp))
                            PrimaryUpdateButton(
                                text = if (dlState is AppUpdater.DownloadState.Failed) "重试升级" else "立即升级",
                                focusRequester = primaryFocus,
                                upFocus = mirrorFocus,
                                leftFocus = secondaryFocus,
                            ) {
                                AppUpdater.startDownloadAndInstall(ctx, release)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateDialogButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 10.dp,
        focusedScale = 1.04f,
        baseColor = Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color(0x28FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            text,
            color = Palette.TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun PrimaryUpdateButton(
    text: String,
    focusRequester: FocusRequester,
    upFocus: FocusRequester? = null,
    leftFocus: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier
            .focusRequester(focusRequester)
            .focusProperties {
                if (upFocus != null) up = upFocus
                if (leftFocus != null) left = leftFocus
            },
        corner = 12.dp,
        focusedScale = 1.04f,
        baseColor = Palette.TextPrimary,
        focusedColor = Color.White,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            text,
            color = Palette.Ink,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
        )
    }
}
