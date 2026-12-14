package com.aiotvlauncher.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/** 倒计时秒数：确认按钮在这之前不可用。 */
private const val COUNTDOWN_SECONDS = 30

/**
 * 首次启动的「使用提示与免责声明」。
 *
 * ## 为什么做成弹窗而不是设置里的一页
 * 分发场景里审核方/用户要看的是"启动即告知"，藏在设置第三级里等于没告知。
 * 现在改为：装好第一次打开 → 立即弹出；不确认就进不去。
 *
 * ## 交互
 * - 弹窗内容可上下滚动（遥控器 ↑↓ 移到正文区后按方向键）；
 * - 「我已阅读并明白」在 [COUNTDOWN_SECONDS] 秒内是灰的、按了没反应，
 *   按钮上直接写出剩余秒数，避免"为什么点不动"；
 * - 「取消」立即关闭并退出 App（由调用方 `finishAffinity + killProcess`）；
 * - 返回键不关弹窗（[DialogProperties.dismissOnBackPress] = false）——只能明确二选一。
 */
@Composable
fun LegalNoticeDialog(
    onAccept: () -> Unit,
    onExit: () -> Unit,
) {
    var remain by remember { mutableIntStateOf(COUNTDOWN_SECONDS) }
    LaunchedEffect(Unit) {
        while (remain > 0) {
            delay(1_000)
            remain -= 1
        }
    }

    Dialog(
        onDismissRequest = { /* 只能通过两个按钮离开 */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 860.dp).fillMaxHeight(0.90f),
            corner = 24.dp,
            color = Color(0xFF14151A),
            borderColor = Palette.Hairline,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 24.dp)) {
                Text(
                    "使用提示与免责声明",
                    color = Palette.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "请先阅读下面的说明。读完点「我已阅读并明白」进入应用。",
                    color = Palette.TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(12.dp))

                // 免责声明固定在顶部（不随正文滚动跑掉）：这是必须被看到的一段话
                DisclaimerBanner()

                Spacer(Modifier.height(12.dp))

                // 正文：可滚动。不放进 LazyColumn —— 弹窗高度固定，普通 Column 更稳
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LegalParagraph(
                        "一、应用定位",
                        "本应用是本地播放与聚合工具：不提供、不存储、不分发任何影视、音乐、小说或漫画内容，" +
                            "也不含破解、去 DRM、绕过付费墙之类的功能。你在「影视 / 阅读」里看到的一切，" +
                            "都来自你自行填写的第三方站点或订阅源——内容和本应用无关。",
                    )
                    LegalParagraph(
                        "二、防侵权",
                        "第三方采集站、书源的授权状态由站点运营方负责，本应用没有能力也没有立场逐站审核其合法性。" +
                            "请只添加你有权访问、且已获合法授权的源；不要添加明知侵权的站点。" +
                            "如果你是权利人，认为某个源侵犯了你的著作权，请停止使用并在「源设置」里删除该源" +
                            "（删除即从本机移除，本应用侧不保留任何内容副本）。",
                    )
                    LegalParagraph(
                        "三、法律法规风险",
                        "请遵守你所在国家或地区的法律，包括但不限于著作权法、网络安全法、未成年人保护法。" +
                            "不得利用本应用传播、观看或下载侵权盗版、淫秽色情、暴力恐怖、赌博等违法内容，" +
                            "不得将聚合结果用于商业性再分发。因使用第三方源产生的一切法律责任，由使用者自行承担。",
                    )
                    LegalParagraph(
                        "四、未成年人",
                        "请在家长或监护人指导下使用，并配合系统级的家长控制 / 内容分级限制。" +
                            "本应用不主动推荐任何成人向内容，相关分组默认关闭。",
                    )
                    LegalParagraph(
                        "五、数据与隐私",
                        "本应用不收集个人身份信息，不上传你的观看记录；订阅地址、书源与播放历史只保存在本机。" +
                            "卸载应用即一并删除。",
                    )
                    LegalParagraph(
                        "六、确认",
                        "点击「我已阅读并明白」表示你已完整阅读并同意以上全部内容；" +
                            "若不同意，请点「取消」退出，并卸载本应用。",
                    )
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        if (remain > 0) "请阅读 ${remain} 秒后可确认" else "已可确认",
                        color = if (remain > 0) Palette.TextMuted else Palette.Accent,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    DialogButton(
                        label = "取消",
                        primary = false,
                        enabled = true,
                        onClick = onExit,
                    )
                    DialogButton(
                        label = if (remain > 0) "我已阅读并明白（$remain）" else "我已阅读并明白",
                        primary = true,
                        enabled = remain == 0,
                        onClick = { if (remain == 0) onAccept() },
                    )
                }
            }
        }
    }
}

@Composable
private fun LegalParagraph(title: String, body: String) {
    Column {
        Text(title, color = Palette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(3.dp))
        Text(body, color = Palette.TextSecondary, fontSize = 12.sp, lineHeight = 19.sp)
    }
}

/**
 * 弹窗里的按钮。禁用态只是变灰 + 不响应，**仍然留在焦点树里** ——
 * 否则遥控器在倒计时期间按方向键会"跳过"它，用户以为按钮不存在。
 */
@Composable
private fun DialogButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val base = when {
        !enabled -> Color(0x12FFFFFF)
        primary -> Color(0xFFEDEDF2)
        else -> Color(0x1FFFFFFF)
    }
    val textColor = when {
        !enabled -> Palette.TextMuted
        primary -> Palette.Ink
        else -> Palette.TextPrimary
    }
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // 首次组合就把焦点放在「确认」上，遥控器一进来就能看到要按哪里
        if (primary) {
            delay(120)
            runCatching { requester.requestFocus() }
        }
    }
    FocusableTile(
        corner = 14.dp,
        focusedScale = 1.03f,
        baseColor = base,
        focusedColor = if (primary) Color(0xFFFFFFFF) else Color(0x33FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        focusRequester = if (primary) requester else null,
        onClick = { if (enabled) onClick() },
    ) {
        Text(
            label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
        )
    }
}
