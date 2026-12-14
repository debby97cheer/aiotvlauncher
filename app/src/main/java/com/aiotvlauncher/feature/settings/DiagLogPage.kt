package com.aiotvlauncher.feature.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.diag.DiagLog
import com.aiotvlauncher.data.diag.LogExporter
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 系统 → 诊断日志。
 *
 * 给「别人的机器上出问题」这个场景准备的：对方装好包，出问题后点两下
 * （导出 → 分享）就能把一份带环境信息的报告发回来，不需要连电脑、不需要 root。
 *
 * 刻意做成**一页只有三件事**：导出、分享、清空。
 * 参数（是否保留域名）只留一个开关，其余全自动——现场的人没耐心读说明。
 */
@Composable
internal fun DiagLogPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember {
        context.getSharedPreferences("nexttv_diag", Context.MODE_PRIVATE)
    }
    var keepHost by remember { mutableStateOf(prefs.getBoolean("keep_host", true)) }
    var busy by remember { mutableStateOf(false) }
    var lastFile by remember { mutableStateOf(LogExporter.latest(context)) }
    var notice by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        SettingRow(
            label = "日志包含域名",
            value = if (keepHost) "开" else "关（隐藏域名）",
            onClick = {
                keepHost = !keepHost
                prefs.edit().putBoolean("keep_host", keepHost).apply()
            },
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DiagButton(if (busy) "正在导出…" else "导出日志", enabled = !busy) {
                if (busy) return@DiagButton
                busy = true
                scope.launch {
                    val r = runCatching { LogExporter.export(context, keepHost) }
                    busy = false
                    r.onSuccess {
                        lastFile = it.file
                        notice = buildString {
                            append("已导出 ${it.file.name}（${it.totalBytes / 1024} KB）")
                            if (it.logcatUnavailable) append("；logcat 不可用，仅含关键事件")
                            else append("；logcat ${it.logcatLines} 行")
                        }
                    }.onFailure {
                        notice = "导出失败：${it.message ?: it.javaClass.simpleName}"
                    }
                }
            }
            DiagButton("分享", enabled = lastFile != null) {
                val f = lastFile ?: return@DiagButton
                runCatching {
                    context.startActivity(
                        Intent.createChooser(LogExporter.shareIntent(context, f), "发送诊断日志")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { notice = "分享失败：${it.message}" }
            }
            DiagButton("清空", enabled = !busy) {
                LogExporter.clearAll(context)
                DiagLog.event("diag", "用户清空了诊断日志")
                lastFile = null
                notice = "已清空导出文件、崩溃记录与内存缓冲"
            }
        }

        lastFile?.let {
            Spacer(Modifier.height(12.dp))
            SettingRow(
                label = "最近一次导出",
                value = "${it.name}（${it.length() / 1024} KB）",
            )
        }

        notice?.let {
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Text(it, color = Palette.Accent, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }

        Spacer(Modifier.height(12.dp))
        SettingRow(
            label = "导出目录",
            value = "Android/data/${context.packageName}/files/logs/",
        )
    }
}

@Composable
private fun DiagButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    FocusableTile(
        corner = 12.dp,
        focusedScale = 1.02f,
        baseColor = if (enabled) Palette.Glass else Color(0x14FFFFFF),
        focusedColor = Palette.FocusGreenSoft,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = { if (enabled) onClick() },
    ) {
        Box(
            Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                color = if (enabled) Palette.TextPrimary else Palette.TextMuted,
                fontSize = 14.sp,
            )
        }
    }
}
