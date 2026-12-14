package com.aiotvlauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 免责声明正文。
 *
 * 措辞按分发/上架口径逐字固定：
 * **"本软件仅提供聚合展示功能，所有资源均来自网络，软件不参与任何制作、上传、储存、下载等环节，
 * 仅供学习参考，请于安装后 24 小时内删除。"**
 *
 * 不要随手改写：`不参与…下载` 是核心抗辩点，`24 小时内删除` 是给用户的明确时限，
 * 少一句含义就变了。
 */
const val DISCLAIMER_TEXT =
    "本软件仅提供聚合展示功能，所有资源均来自网络，软件不参与任何制作、上传、储存、下载等环节，" +
        "仅供学习参考，请于安装后 24 小时内删除。"

/** 免责声明的配色：暖橙，和周围的灰色说明文字明确区分。 */
private val WarnFg = Color(0xFFFFD8A8)
private val WarnBg = Color(0x1FFFB067)
private val WarnBar = Color(0xFFFFA14A)
private val WarnInk = Color(0xFF2A1A08)

/**
 * 醒目展示的免责声明条。
 *
 * 用在两处：首次启动的提示窗（一次性、必须看到）、设置 → 关于与赞助（随时可复查）。
 * 靠"左侧竖条 + 暖色底 + 图标 + 加重字重"把它从周围说明里拎出来，
 * 而不是丢一段和正文同色的灰字。
 *
 * 竖条高度用 `IntrinsicSize.Min` + `fillMaxHeight`：Row 先按右侧文字量出高度，
 * 竖条再撑满 —— 文字换行数变化（不同分辨率/字号）时不会出现"竖条比文字短一截"。
 */
@Composable
fun DisclaimerBanner(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(12.dp))
            .background(WarnBg),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(WarnBar),
        )
        Row(
            Modifier.padding(start = 12.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 用"!"圆点而不是 ⚠ 字形：部分电视字体缺 U+26A0，会显示成豆腐块
            Box(
                Modifier.size(16.dp).clip(CircleShape).background(WarnBar),
                contentAlignment = Alignment.Center,
            ) {
                Text("!", color = WarnInk, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(9.dp))
            Text(
                DISCLAIMER_TEXT,
                color = WarnFg,
                fontSize = 12.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
