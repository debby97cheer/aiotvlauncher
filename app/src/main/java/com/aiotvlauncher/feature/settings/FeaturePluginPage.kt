package com.aiotvlauncher.feature.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.plugin.FeaturePluginManager
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 功能插件中心：
 * - 官方可选功能模块（动漫/直播/音乐/B站/A站/抖音/红果/短剧/阅读）按需一键安装或卸载；
 * - 外部第三方功能插件（基于 `plugin-sdk` 开发的 `.apk` / `.aiotv-plug`）扫描、URL 下载安装、启停与卸载。
 */
@Composable
internal fun FeaturePluginPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var urlDialogOpen by remember { mutableStateOf(false) }
    var busyHint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        FeaturePluginManager.init(context)
    }

    val enabledSet = FeaturePluginManager.enabledModules
    val externals = FeaturePluginManager.externalPlugins
    val pluginDirPath = remember(context) { FeaturePluginManager.pluginDir(context).absolutePath }

    Column(Modifier.fillMaxWidth()) {
        SectionLabel("核心模式说明")
        Text(
            text = "默认极简底座仅保留「应用、影视、我的、商店、设置」。以下功能均可按需安装或卸载，未安装模块不会出现在顶栏也不占用内存。",
            color = Palette.TextMuted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmallButton(label = "全部安装（${FeaturePluginManager.OFFICIAL_MODULES.size}个）") {
                FeaturePluginManager.setAllOfficialModules(context, true)
                Toast.makeText(context, "已启用全部官方功能插件", Toast.LENGTH_SHORT).show()
            }
            SmallButton(label = "恢复极简核心") {
                FeaturePluginManager.setAllOfficialModules(context, false)
                Toast.makeText(context, "已卸载全部可选模块，恢复极简核心", Toast.LENGTH_SHORT).show()
            }
        }

        Spacer(Modifier.height(16.dp))
        SectionLabel("官方可选功能插件（已装 ${enabledSet.size} / ${FeaturePluginManager.OFFICIAL_MODULES.size}）")
        Spacer(Modifier.height(6.dp))

        FeaturePluginManager.OFFICIAL_MODULES.forEach { mod ->
            val installed = mod.tab in enabledSet
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                corner = 14.dp,
                focusedScale = 1.0f,
                baseColor = if (installed) Palette.Accent.copy(alpha = 0.14f) else Palette.Glass,
                focusedColor = Palette.GlassStrong,
                borderColor = if (installed) Palette.Accent.copy(alpha = 0.50f) else Color.Transparent,
                focusedBorderColor = Palette.FocusRing,
                onClick = {
                    FeaturePluginManager.setModuleInstalled(context, mod.tab, !installed)
                    Toast.makeText(
                        context,
                        if (!installed) "已安装「${mod.name}」插件，已加入顶栏" else "已卸载「${mod.name}」插件",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                mod.name,
                                color = if (installed) Palette.Accent else Palette.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                mod.category,
                                color = Palette.TextMuted,
                                fontSize = 10.5.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x1FFFFFFF))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(mod.summary, color = Palette.TextMuted, fontSize = 12.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (installed) "已安装 · 点此卸载" else "未安装 · 点此安装",
                        color = if (installed) Palette.Accent else Palette.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        SectionLabel("第三方扩展插件（AioTV Plugin SDK v1）")
        Text(
            text = "外部插件目录：$pluginDirPath（放入含 assets/aiotv-plugin.json 的 .apk / .aiotv-plug 即可自动扩展新 Tab）",
            color = Palette.TextMuted,
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmallButton(label = "从 URL 安装插件") { urlDialogOpen = true }
            SmallButton(label = "重新扫描目录") {
                val list = FeaturePluginManager.scanExternalPlugins(context)
                Toast.makeText(context, "扫描完成：发现 ${list.size} 个外部功能插件", Toast.LENGTH_SHORT).show()
            }
        }
        busyHint?.let { msg ->
            Spacer(Modifier.height(6.dp))
            Text(msg, color = Palette.Accent, fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))

        if (externals.isEmpty()) {
            Text(
                text = "当前未安装第三方外部插件。开发者可参考仓库 docs/PLUGIN_DEV.md 基于 plugin-sdk 编写新 Tab 插件。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            )
        } else {
            externals.forEach { ext ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (ext.enabled && ext.loadError == null) Palette.Accent.copy(alpha = 0.14f) else Palette.Glass
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${ext.manifest.tabLabel}  v${ext.manifest.version} · ${ext.manifest.author}",
                            color = Palette.TextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            ext.loadError?.let { "加载失败：$it" }
                                ?: ext.manifest.description.ifBlank { ext.manifest.id },
                            color = if (ext.loadError != null) Palette.Warn else Palette.TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    SmallButton(label = if (ext.enabled) "停用" else "启用") {
                        FeaturePluginManager.setExternalEnabled(context, ext.manifest.id, !ext.enabled)
                    }
                    Spacer(Modifier.width(6.dp))
                    SmallButton(label = "删除") {
                        FeaturePluginManager.uninstallExternal(context, ext.manifest.id)
                        Toast.makeText(context, "已删除「${ext.manifest.tabLabel}」", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    if (urlDialogOpen) {
        TextInputPanel(
            title = "从 URL 下载安装功能插件",
            hint = "输入符合 AioTV Plugin SDK v1 规范的 .apk 或 .aiotv-plug 直链地址",
            label = "插件下载地址",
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
