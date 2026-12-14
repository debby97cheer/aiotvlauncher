package com.aiotvlauncher.feature.settings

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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.account.AccountStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 账号与用户。
 *
 * ## 设计取舍（对齐 hongguoTV 的语义）
 * hongguoTV 是「游客直接看 + 可选手机号登录本人红果账号」。它能做手机号登录，
 * 是因为它自己实现了红果的登录接口；而我们用的 openhongguo SDK **只有匿名设备**，
 * 没有登录能力。
 *
 * 用户已明确决定**不做红果手机号登录**，所以这一版把入口整段移除了——
 * 保留一个"暂未开放"的灰色按钮只会让人反复点，不如干脆去掉。
 * 以下是原始的取舍记录，留作背景：
 *
 * - **游客**：默认身份，直接浏览/收藏/看进度，数据存本机
 * - **本地账号**：一份独立数据空间 + 一个名字，可建多个、随时切换；
 *   第一次切入某账号时，游客期间的数据会并入该账号（与 hongguoTV 的迁移规则一致）
 * - **红果手机号登录**：不做（SDK 无登录能力，已按用户决定整段移除）
 *
 * 功能边界清楚比"看起来功能多"重要：与其放一个点了没反应的入口，
 * 不如把可用的部分做扎实。
 */
@Composable
internal fun AccountPage() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<AccountDialog?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }

    SectionLabel("当前身份")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                AccountStore.displayName,
                color = Palette.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                if (AccountStore.isGuest) {
                    "游客模式：无需登录即可观看，收藏与进度保存在本机"
                } else {
                    "已切换到本地账号「${AccountStore.displayName}」，数据与游客独立"
                },
                color = Palette.TextMuted,
                fontSize = 11.sp,
            )
        }
        if (!AccountStore.isGuest) {
            SmallButton("退出到游客") {
                scope.launch {
                    AccountStore.switchTo(context, AccountStore.GUEST)
                    hint = "已切回游客，账号数据保留"
                }
            }
        }
    }

    Spacer(Modifier.height(18.dp))

    SectionLabel("本地账号")
    Caption("各账号独立保存收藏、历史与进度。")
    Spacer(Modifier.height(8.dp))

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AccountStore.profiles.forEach { profile ->
            val selected = profile.id == AccountStore.activeId
            FocusableTile(
                corner = 16.dp,
                focusedScale = 1.04f,
                baseColor = if (selected) Palette.TextPrimary else Color(0x14FFFFFF),
                focusedColor = if (selected) Palette.TextPrimary else Color(0x26FFFFFF),
                borderColor = Color.Transparent,
                focusedBorderColor = Palette.FocusGreen,
                onClick = {
                    scope.launch {
                        AccountStore.switchTo(context, profile.id)
                        hint = "已切换到「${profile.name}」"
                    }
                },
            ) {
                Text(
                    profile.name,
                    color = if (selected) Palette.Ink else Palette.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        SmallButton("＋ 新建账号") { dialog = AccountDialog.CREATE }
        AccountStore.profiles.firstOrNull { it.id == AccountStore.activeId }?.let { p ->
            Spacer(Modifier.width(6.dp))
            SmallButton("重命名") { dialog = AccountDialog.RENAME }
            Spacer(Modifier.width(6.dp))
            SmallButton("删除") {
                AccountStore.deleteProfile(context, p.id)
                hint = "已删除「${p.name}」，其数据不再显示"
            }
        }
    }

    Spacer(Modifier.height(20.dp))

    hint?.let {
        Spacer(Modifier.height(14.dp))
        Text(it, color = Palette.Warm, fontSize = 12.sp)
    }

    dialog?.let { d ->
        TextInputPanel(
            title = when (d) {
                AccountDialog.CREATE -> "新建本地账号"
                AccountDialog.RENAME -> "重命名账号"
            },
            hint = "只影响本机显示名，不涉及任何账号密码。",
            label = "账号名称",
            initial = if (d == AccountDialog.RENAME) AccountStore.displayName else "",
            onDismiss = { dialog = null },
            onSubmit = { value ->
                when (d) {
                    AccountDialog.CREATE -> {
                        val p = AccountStore.createProfile(context, value)
                        hint = "已新建并切换到「${p.name}」"
                    }
                    AccountDialog.RENAME -> {
                        AccountStore.renameProfile(context, AccountStore.activeId, value)
                        hint = "已重命名"
                    }
                }
                dialog = null
            },
        )
    }
}

private enum class AccountDialog { CREATE, RENAME }
