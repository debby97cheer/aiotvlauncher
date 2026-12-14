package com.aiotvlauncher.feature.music

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.music.LxScriptCatalog
import com.aiotvlauncher.data.music.MusicSourceDef
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/** 编辑面板里正在填的字段。null 表示面板关闭。 */
private enum class SourceField { NAME, URL, UPSTREAM }

private enum class SourceGroup(val label: String) {
    CORE("核心与推荐"),
    PDONE("pdone 音源库"),
    XZH767("xzh767 音源库"),
    ALL("全部"),
}

/**
 * 音乐源管理。
 *
 * 交互按「一眼能看出哪个源可用」设计：每行都有内联的「测试」按钮，
 * 点一下就打真实接口并显示结论（搜到几首 / 报什么错）。电视上没法打开浏览器验证，
 * 这一步是用户唯一的判断依据，所以不做成二级菜单。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicSourcePage() {
    var editing by remember { mutableStateOf<MusicSourceDef?>(null) }
    var creating by remember { mutableStateOf(false) }

    // 新建草稿
    var draftName by remember { mutableStateOf("") }
    var draftUrl by remember { mutableStateOf("") }
    var draftUpstream by remember { mutableStateOf("netease") }
    var field by remember { mutableStateOf<SourceField?>(null) }
    var editorError by remember { mutableStateOf<String?>(null) }

    var group by remember { mutableStateOf(SourceGroup.CORE) }
    var testResult by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var testingKey by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun openCreate() {
        creating = true
        editing = null
        draftName = ""
        draftUrl = ""
        draftUpstream = "netease"
        editorError = null
    }

    fun openEdit(def: MusicSourceDef) {
        editing = def
        creating = false
        draftName = def.name
        draftUrl = def.url
        draftUpstream = def.upstream
        editorError = null
    }

    fun closeEditor() {
        creating = false
        editing = null
        editorError = null
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("音乐源", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                MusicCaption("支持添加自定义洛雪 v2 JS 音源脚本或在线音乐 API 地址")
            }
            SmallButton("添加音乐源") { openCreate() }
            Spacer(Modifier.width(8.dp))
            SmallButton("清空自定义") {
                MusicSourceStore.resetCustom()
                testResult = emptyMap()
            }
        }
        Spacer(Modifier.height(12.dp))

        val allDefs = MusicSourceStore.defs
        val visibleDefs = allDefs

        // 设置页外层已经是 verticalScroll：普通 Column + 按库分组显示，既不触碰 Lazy 嵌套滚动限制又能快速定位。
        Column(Modifier.fillMaxWidth()) {
            visibleDefs.forEach { def ->
                SourceRow(
                    def = def,
                    isActive = def.key == MusicSourceStore.activeKey,
                    testing = testingKey == def.key,
                    result = testResult[def.key],
                    onActivate = { MusicSourceStore.setActive(def.key) },
                    onToggle = { MusicSourceStore.toggle(def.key, !def.enabled) },
                    onEdit = { openEdit(def) },
                    onDelete = {
                        MusicSourceStore.remove(def.key)
                        testResult = testResult - def.key
                    },
                    onTest = {
                        testingKey = def.key
                        scope.launch {
                            // test() 本身返回 Result<String>，外面再包一层防它抛异常
                            val inner = runCatching { MusicSourceStore.source(def).test() }.getOrNull()
                            val msg = inner?.fold(
                                onSuccess = { it },
                                onFailure = { "失败：${it.message ?: "接口无响应"}" },
                            ) ?: "失败：调用异常"
                            testResult = testResult + (def.key to msg)
                            testingKey = null
                        }
                    },
                )
                Spacer(Modifier.height(10.dp))
            }
            Spacer(Modifier.height(6.dp))
            MusicCaption(
                "支持的自定义源形式：① 洛雪 v2 JS 音源脚本（.js 直链）；" +
                    "② 洛雪 / GD 在线 API（api.php 结尾或 /search、/song/url 路径）；" +
                    "同时支持 B 站音频与本地音乐扫描播放。"
            )
        }
    }

    if (creating || editing != null) {
        SourceEditorPanel(
            title = if (creating) "添加音乐源" else "编辑音乐源",
            name = draftName,
            url = draftUrl,
            upstream = draftUpstream,
            builtin = editing?.builtin == true,
            error = editorError,
            onEditField = { field = it },
            onCancel = { closeEditor() },
            onSave = {
                val url = draftUrl.trim()
                if (url.isBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) {
                    editorError = "地址必须以 http:// 或 https:// 开头"
                } else {
                    val target = editing
                    if (target == null) {
                        MusicSourceStore.add(draftName, url, draftUpstream)
                    } else {
                        MusicSourceStore.update(target.key, draftName, url, draftUpstream)
                    }
                    closeEditor()
                }
            },
        )
    }

    when (field) {
        SourceField.NAME -> TextInputPanel(
            title = "音乐源名称",
            hint = "给自己看的名字，比如「我的洛雪源」",
            label = "名称",
            initial = draftName,
            onDismiss = { field = null },
            onSubmit = { draftName = it; field = null },
        )
        SourceField.URL -> TextInputPanel(
            title = "接口 / 脚本地址",
            hint = "支持 .js 洛雪脚本地址，或 api.php / 洛雪在线 API 地址",
            label = "地址",
            initial = draftUrl,
            onDismiss = { field = null },
            onSubmit = { draftUrl = it.trim(); field = null },
        )
        SourceField.UPSTREAM -> TextInputPanel(
            title = "上游平台",
            hint = "仅 GD 风格需要：netease / tencent / kugou / kuwo / migu，默认 netease",
            label = "上游",
            initial = draftUpstream,
            onDismiss = { field = null },
            onSubmit = { draftUpstream = it.trim().ifBlank { "netease" }; field = null },
        )
        null -> Unit
    }
}

@Composable
private fun SourceRow(
    def: MusicSourceDef,
    isActive: Boolean,
    testing: Boolean,
    result: String?,
    onActivate: () -> Unit,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit,
) {
    GlassPanel(
        modifier = Modifier.fillMaxWidth(),
        corner = 14.dp,
        color = if (isActive) Color(0x1A3FD8C2) else Palette.Glass,
        borderColor = if (isActive) Color(0x553FD8C2) else Palette.Hairline,
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isActive) Palette.Accent else Color(0x1FFFFFFF))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        if (isActive) "当前" else def.kind.label,
                        color = if (isActive) Palette.Ink else Palette.TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    def.name,
                    color = Palette.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (def.builtin) {
                    TinyTag("默认")
                    Spacer(Modifier.width(6.dp))
                }
                if (!def.enabled) {
                    TinyTag("已停用", Palette.TextMuted)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                def.url,
                color = Palette.TextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (def.kind == MusicSourceKind.GD || def.kind == MusicSourceKind.LX) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "协议：${def.kind.label} · 上游：${def.upstream}",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            } else if (def.kind == MusicSourceKind.LX_SCRIPT) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "协议：洛雪 v2 脚本 · 来源：${def.upstream}",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
            }
            result?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    it,
                    color = if (it.startsWith("失败") || it.contains("必须")) Palette.Warm else Palette.Accent,
                    fontSize = 11.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isActive) SmallButton("设为当前") { onActivate() }
                SmallButton(if (def.enabled) "停用" else "启用") { onToggle() }
                SmallButton(if (testing) "测试中…" else "测试") { if (!testing) onTest() }
                SmallButton(if (def.builtin) "查看" else "编辑") { onEdit() }
                if (!def.builtin) {
                    SmallButton("删除") { onDelete() }
                }
            }
        }
    }
}

/** 编辑面板：三个字段各占一行，点行内内容再弹输入法（电视上没法同时放三个输入框）。 */
@Composable
private fun SourceEditorPanel(
    title: String,
    name: String,
    url: String,
    upstream: String,
    builtin: Boolean,
    error: String?,
    onEditField: (SourceField) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    com.aiotvlauncher.ui.shell.OverlaySignal("music-source-editor")
    Box(
        Modifier.fillMaxSize().background(Color(0xCC000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 720.dp),
            corner = 20.dp,
            color = Color(0xFF16161B),
            borderColor = Palette.Hairline,
        ) {
            Column(Modifier.padding(24.dp)) {
                Text(title, color = Palette.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                MusicCaption("默认源可修改接口地址（如替换为自建镜像），自定义源可随时编辑或删除。")
                Spacer(Modifier.height(14.dp))

                EditField("名称", name.ifBlank { "未填写" }) { onEditField(SourceField.NAME) }
                EditField("接口地址", url.ifBlank { "未填写" }) { onEditField(SourceField.URL) }
                if (!builtin) {
                    EditField("上游平台", upstream) { onEditField(SourceField.UPSTREAM) }
                }

                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = Palette.Warm, fontSize = 12.sp)
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SmallButton("保存", onClick = onSave)
                    SmallButton("取消", onClick = onCancel)
                }
            }
        }
    }
}

@Composable
private fun EditField(label: String, value: String, onClick: () -> Unit) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        corner = 10.dp,
        baseColor = Color(0x0DFFFFFF),
        focusedColor = Palette.SurfaceFocus,
        borderColor = Palette.Hairline,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = Palette.TextMuted, fontSize = 12.sp, modifier = Modifier.width(76.dp))
            Text(
                value,
                color = Palette.TextPrimary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("修改", color = Palette.Accent, fontSize = 11.sp)
        }
    }
}
