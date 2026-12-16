package com.aiotvlauncher.feature.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.MusicSourceDef
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.RadMusicPrefs
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import kotlinx.coroutines.launch

/**
 * Olbyine 风格音源与音质管理页（同时供「音乐 → 音源」与「设置 → 阅读与音乐」复用）：
 * - 单选切换活跃音源后立即生效并清冷却，不再私自回跳 B 站源；
 * - 支持一键导入远程 `.js` 洛雪自定义源、一键连通性实测与音质偏好切换。
 */
@Composable
fun MusicSourcePage(
    firstContentFocus: FocusRequester? = null,
    onSourceSwitched: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var addDialogOpen by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var testingKey by remember { mutableStateOf<String?>(null) }

    val defs = MusicSourceStore.defs
    val activeKey = MusicSourceStore.activeKey
    val lxSources = defs.filter { it.kind == MusicSourceKind.LX_SCRIPT }
    val coreSources = defs.filter { it.kind != MusicSourceKind.LX_SCRIPT }

    val qualityOptions = listOf("自动最高", "无损 FLAC", "极高 320K", "标准 128K")

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "音源与音质管理",
                            color = OlbyinePalette.TextPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "当前活跃：${MusicSourceStore.active.name} · 切源立即生效，绝不私自跳回 B站",
                            color = OlbyinePalette.Pink,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OlbyinePill(
                        label = "+ 导入 .js 音源",
                        accent = true,
                        focusRequester = firstContentFocus,
                    ) { addDialogOpen = true }
                }
            }

            item(key = "quality_row") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(OlbyinePalette.Card)
                        .border(1.dp, OlbyinePalette.Border, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                ) {
                    Text(
                        text = "优先音质偏好",
                        color = OlbyinePalette.TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        qualityOptions.forEach { label ->
                            val sel = RadMusicPrefs.preferredQualityLabel == label
                            OlbyinePill(label, selected = sel) {
                                RadMusicPrefs.setPreferredQuality(context, label)
                            }
                        }
                    }
                }
            }

            if (lxSources.isNotEmpty()) {
                item(key = "lx_hdr") {
                    Text(
                        text = "洛雪自定义音源（支持酷我 kw / 网易云 wy 双平台自动路由 · ${lxSources.size} 个）",
                        color = OlbyinePalette.Pink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                items(lxSources, key = { it.key }) { def ->
                    OlbyineSourceRow(
                        def = def,
                        isActive = def.key == activeKey,
                        statusText = testStatus[def.key],
                        testing = testingKey == def.key,
                        onSelect = {
                            MusicSourceStore.setActive(def.key)
                            onSourceSwitched?.invoke()
                        },
                        onTest = {
                            if (testingKey != null) return@OlbyineSourceRow
                            testingKey = def.key
                            testStatus = testStatus + (def.key to "正在测试取流…")
                            scope.launch {
                                val r = MusicSourceStore.source(def).test()
                                val msg = r.fold(
                                    onSuccess = { "可用：$it" },
                                    onFailure = { "失败：${it.message ?: "超时"}" },
                                )
                                testStatus = testStatus + (def.key to msg)
                                testingKey = null
                            }
                        },
                        onDelete = if (!def.builtin) {
                            { MusicSourceStore.remove(def.key) }
                        } else null,
                    )
                }
            }

            item(key = "core_hdr") {
                Text(
                    text = "原生曲库与直连源（${coreSources.size} 个）",
                    color = OlbyinePalette.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(coreSources, key = { it.key }) { def ->
                OlbyineSourceRow(
                    def = def,
                    isActive = def.key == activeKey,
                    statusText = testStatus[def.key],
                    testing = testingKey == def.key,
                    onSelect = {
                        MusicSourceStore.setActive(def.key)
                        onSourceSwitched?.invoke()
                    },
                    onTest = {
                        if (testingKey != null) return@OlbyineSourceRow
                        testingKey = def.key
                        testStatus = testStatus + (def.key to "正在检测…")
                        scope.launch {
                            val r = MusicSourceStore.source(def).test()
                            val msg = r.fold(
                                onSuccess = { "可用：$it" },
                                onFailure = { "失败：${it.message ?: "超时"}" },
                            )
                            testStatus = testStatus + (def.key to msg)
                            testingKey = null
                        }
                    },
                    onDelete = if (!def.builtin) {
                        { MusicSourceStore.remove(def.key) }
                    } else null,
                )
            }
        }

        if (addDialogOpen) {
            TextInputPanel(
                title = "导入洛雪 .js 音源或在线音乐 API",
                hint = "粘贴 https://.../*.js 洛雪脚本地址，或 api.php 接口地址",
                label = "添加并启用",
                initial = "",
                onDismiss = { addDialogOpen = false },
                onSubmit = { raw ->
                    addDialogOpen = false
                    val clean = raw.trim()
                    if (clean.startsWith("http", ignoreCase = true)) {
                        val fileName = clean.substringBefore('?').substringAfterLast('/')
                            .removeSuffix(".js").ifBlank { "自定义音源" }
                        val newKey = MusicSourceStore.add(fileName, clean)
                        if (newKey != null) {
                            MusicSourceStore.setActive(newKey)
                            onSourceSwitched?.invoke()
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun OlbyineSourceRow(
    def: MusicSourceDef,
    isActive: Boolean,
    statusText: String?,
    testing: Boolean,
    onSelect: () -> Unit,
    onTest: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isActive) OlbyinePalette.PinkSoft else OlbyinePalette.Card)
            .border(
                1.dp,
                if (isActive) OlbyinePalette.Pink.copy(alpha = 0.75f) else OlbyinePalette.Border,
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FocusableTile(
            modifier = Modifier.weight(1f),
            corner = 10.dp,
            focusedScale = 1.01f,
            baseColor = Color.Transparent,
            focusedColor = OlbyinePalette.CardHover,
            focusedBorderColor = OlbyinePalette.FocusBg,
            onClick = onSelect,
        ) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = def.name,
                        color = if (isActive) OlbyinePalette.Pink else OlbyinePalette.TextPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isActive) "当前使用" else def.kind.label,
                        color = if (isActive) OlbyinePalette.FocusInk else OlbyinePalette.TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (isActive) OlbyinePalette.Pink else OlbyinePalette.Pill)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(3.dp))
                val desc = statusText ?: def.upstream.ifBlank { def.url }
                val isOk = statusText?.startsWith("可用") == true
                val isFail = statusText?.startsWith("失败") == true
                Text(
                    text = desc,
                    color = when {
                        isOk -> OlbyinePalette.Mint
                        isFail -> Color(0xFFFCA5A5)
                        else -> OlbyinePalette.TextMuted
                    },
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!isActive) {
                OlbyinePill("启用", onClick = onSelect)
            }
            OlbyinePill(if (testing) "测试中…" else "测试", onClick = onTest)
            if (onDelete != null) {
                OlbyinePill("删除", onClick = onDelete)
            }
        }
    }
}
