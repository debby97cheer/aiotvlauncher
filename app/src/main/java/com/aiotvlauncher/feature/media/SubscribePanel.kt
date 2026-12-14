package com.aiotvlauncher.feature.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette

/**
 * TVBox / FongMi 订阅管理（多仓多源）。
 *
 * ## 为什么不是一个输入框了
 * 以前这里只有一个地址框：保存第二条 = **覆盖**第一条，用户加的第二个仓直接把第一个仓
 * 的站点全顶掉。现在列表化管理：每条订阅单独缓存、合并生效，可以随时删某一条。
 *
 * - 「添加订阅」不会再覆盖：新地址进列表，失败也留在列表里并标注原因；
 * - 「刷新全部」逐条重拉，哪条坏了只影响它自己；
 * - 「回到内置源」清空列表，回到随包的 5 个公开采集站（仅高级模式解锁后显示）。
 */
@Composable
fun SubscribePanel(
    current: String,
    loading: Boolean,
    error: String?,
    subs: List<TvBoxStore.Sub>,
    onDismiss: () -> Unit,
    /** 添加一条订阅（追加，不覆盖）。 */
    onSubmit: (String) -> Unit,
    onRemove: (String) -> Unit,
    onRefreshAll: () -> Unit,
    onClear: () -> Unit,
) {
    var addOpen by remember { mutableStateOf(SubscribeHub.addOnOpen) }
    var presetsOpen by remember { mutableStateOf(false) }
    // 只消费一次：用户关掉输入面板后别再被重新弹出来
    androidx.compose.runtime.LaunchedEffect(Unit) { SubscribeHub.consumeAdd() }

    // 「添加订阅」的输入面板自己就是一个 Dialog（独立窗口），必须放在本面板的外层：
    // Dialog 套 Dialog 会出现两层窗口互相抢焦点，返回键也会被里层吃掉。
    if (addOpen) {
        TextInputPanel(
            title = "添加订阅（不会覆盖已有的）",
            hint = "填 TVBox / FongMi 配置 JSON 地址（http/https）。支持多仓合并去重，先加的优先。",
            label = "配置地址",
            initial = "http://",
            onDismiss = { addOpen = false },
            onSubmit = { value ->
                addOpen = false
                if (value.isNotBlank()) onSubmit(value)
            },
        )
        return
    }

    // 订阅面板以前是壳层里的一个普通 Box 覆盖层：它能画在内容上面，
    // 但**和背景共用同一棵焦点树**，所以遥控器方向键还在操作背景按钮，
    // 返回键也没有人接（真机实测：弹窗在前台却完全按不动）。
    // 改成独立 Dialog 窗口后，背景窗口收不到按键；BackHandler 再兜住返回键。
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
        ),
    ) {
        androidx.compose.runtime.LaunchedEffect(Unit) {
            com.aiotvlauncher.data.diag.LogFacade.i("UiProbe", "订阅弹窗已显示（独立 Dialog 窗口）")
        }
        BackHandler {
            com.aiotvlauncher.data.diag.LogFacade.i("UiProbe", "订阅弹窗收到返回键")
            if (presetsOpen) presetsOpen = false else onDismiss()
        }
        if (presetsOpen) {
            PresetPicker(
                subs = subs,
                onPick = onSubmit,
                onDismiss = { presetsOpen = false },
            )
        } else {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xCC000000)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 900.dp)
                .fillMaxWidth(0.86f)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF21A1A1E))
                .padding(26.dp),
        ) {
            Text("TVBox / FongMi 订阅", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "多仓多源：可以同时挂多个配置地址，站点/解析/直播合并去重后一起用。" +
                    "新增订阅不会覆盖已有订阅。现在共 ${subs.size} 条订阅" +
                    if (subs.isEmpty()) "（还没有订阅，点击下方「添加订阅」开始）" else "。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
            if (loading) {
                Spacer(Modifier.height(6.dp))
                Text("正在拉取配置…", color = Palette.Accent, fontSize = 12.sp)
            }
            error?.let {
                Spacer(Modifier.height(6.dp))
                Text("上次失败：$it", color = Palette.Warm, fontSize = 12.sp)
            }

            Spacer(Modifier.height(14.dp))

            Column(
                Modifier.heightIn().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                subs.forEach { sub ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x14FFFFFF))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                sub.label,
                                color = Palette.TextPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                sub.url,
                                color = Palette.TextMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    sub.error != null -> "拉取失败：${sub.error}"
                                    sub.sites > 0 -> "${sub.sites} 个站点 · 已合并"
                                    else -> "尚未拉取成功"
                                },
                                color = if (sub.error != null) Palette.Warm else Palette.TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        FocusableTile(
                            corner = 12.dp,
                            focusedScale = 1.03f,
                            baseColor = Color(0x1AFFFFFF),
                            focusedColor = Palette.FocusRing,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { onRemove(sub.url) },
                        ) {
                            Text(
                                "删除",
                                color = Palette.TextSecondary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                FocusableTile(
                    corner = 14.dp,
                    baseColor = Palette.TextPrimary,
                    focusedColor = Palette.TextPrimary,
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = { addOpen = true },
                ) {
                    Text(
                        "＋ 添加订阅",
                        color = Palette.Ink,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                    )
                }
                if (subs.isNotEmpty()) {
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = onRefreshAll,
                    ) {
                        Text(
                            "刷新全部",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                    FocusableTile(
                        corner = 14.dp,
                        baseColor = Color(0x1AFFFFFF),
                        focusedColor = Color(0x2EFFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = onClear,
                    ) {
                        Text(
                            "清空订阅",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                FocusableTile(
                    corner = 14.dp,
                    baseColor = Color(0x1AFFFFFF),
                    focusedColor = Color(0x2EFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
            if (current.isNotBlank() && subs.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("当前：$current", color = Palette.TextMuted, fontSize = 11.sp)
            }
        }
    }
        } // else：订阅主面板
    } // Dialog content
}

/**
 * 内置源列表（一键添加社区仓）。
 *
 * 只列「实测能拉到配置」的仓；每条都标了站点数与「需要 spider 运行时」——
 * 用户点之前就知道加进去之后会不会是一屏「需 jar 运行时」。
 */
@Composable
private fun PresetPicker(
    subs: List<TvBoxStore.Sub>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val presets = com.aiotvlauncher.data.tvbox.BuiltinSources.presets
    // 高度必须按「屏幕剩余空间」算：写死 640dp 在 1080p@2x（540dp 高）的电视上会顶出屏幕，
    // 标题被裁到看不见、最后几行也滚不到底。
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxSize().background(Color(0xCC000000)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 940.dp)
                .fillMaxWidth(0.9f)
                .heightIn(max = maxHeight - 32.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF21A1A1E))
                .padding(24.dp),
        ) {
            Text(
                "订阅模板（${presets.size}）",
                color = Palette.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "点一下即添加，可随时删除。这些仓的站点多为 type 1/3/4，" +
                    "需要各自配置里的 spider.jar；加完会自动尝试加载。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            Spacer(Modifier.height(12.dp))
            androidx.compose.foundation.lazy.LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(presets.size) { index ->
                    val p = presets[index]
                    val added = subs.any { it.url == p.url }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x14FFFFFF))
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, color = Palette.TextPrimary, fontSize = 14.sp)
                            Text(
                                p.url,
                                color = Palette.TextMuted,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            "${p.sites} 站点",
                            color = Palette.TextSecondary,
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.width(12.dp))
                        FocusableTile(
                            corner = 10.dp,
                            focusedScale = 1.03f,
                            baseColor = if (added) Color(0x1AFFFFFF) else Palette.TextPrimary,
                            focusedColor = if (added) Color(0x1AFFFFFF) else Palette.TextPrimary,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { if (!added) onPick(p.url) },
                        ) {
                            Text(
                                if (added) "已添加" else "添加",
                                color = if (added) Palette.TextMuted else Palette.Ink,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row {
                Spacer(Modifier.weight(1f))
                FocusableTile(
                    corner = 14.dp,
                    baseColor = Color(0x1AFFFFFF),
                    focusedColor = Color(0x2EFFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusRing,
                    onClick = onDismiss,
                ) {
                    Text(
                        "关闭",
                        color = Palette.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}
