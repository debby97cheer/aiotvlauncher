package com.aiotvlauncher.feature.acfun

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.acfun.AcFunApi
import com.aiotvlauncher.data.acfun.AcFunSettings
import com.aiotvlauncher.data.acfun.AcFunVideo
import com.aiotvlauncher.data.acfun.acCount
import com.aiotvlauncher.data.acfun.acDuration
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.InputPanelHub
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/** A站主色：AcFun 橙。只用于模块标识/选中态，整体仍是 NextTV 深色玻璃风格。 */
object AcFunColors {
    val Orange = Color(0xFFFF6B2C)
    val OrangeSoft = Color(0x33FF6B2C)
    val Pink = Color(0xFFFF416C)
}

@Composable
fun AcFunVideoCard(video: AcFunVideo, onClick: () -> Unit, modifier: Modifier = Modifier) {
    FocusableTile(onClick = onClick, modifier = modifier) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Palette.Glass),
            ) {
                if (video.cover.isNotBlank()) {
                    AsyncImage(
                        model = video.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                // 左侧橙色竖条：与 B站粉条做区分，扫一眼知道是哪个站
                Box(
                    Modifier
                        .padding(start = 8.dp, top = 8.dp, bottom = 8.dp)
                        .width(3.dp)
                        .height(28.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(AcFunColors.Orange),
                )
                if (video.durationMs > 0) {
                    Text(
                        acDuration(video.durationMs),
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xAA000000))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            Text(
                video.title,
                color = Palette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    video.author.ifBlank { "A站用户" },
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (video.viewCount > 0) {
                    Text("▶\uFE0E ${acCount(video.viewCount)}", color = Palette.TextMuted, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun AcFunChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FocusableTile(
        onClick = onClick,
        corner = 18.dp,
        baseColor = if (selected) AcFunColors.Orange else Palette.Glass,
        focusedColor = if (selected) AcFunColors.Orange else Palette.Glass,
    ) {
        Text(
            label,
            color = if (selected) Color(0xFF1A1008) else Palette.TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun AcFunSectionTitle(text: String, trailing: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(4.dp, 15.dp).clip(RoundedCornerShape(2.dp)).background(AcFunColors.Orange))
        Spacer(Modifier.width(8.dp))
        Text(text, color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            Text(trailing, color = Palette.TextMuted, fontSize = 11.sp)
        }
    }
}

@Composable
fun AcFunHint(text: String) {
    Text(text, color = Palette.TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
}

/**
 * A站扫码登录。服务端返回的就是 PNG 的 base64，不需要再生成二维码。
 * 2 秒轮询 scanResult，手机确认后 acceptResult 会带回 Set-Cookie。
 */
@Composable
fun AcFunLoginPanel(onDismiss: () -> Unit) {
    var image by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var status by remember { mutableStateOf("正在获取二维码…") }
    /** 只驱动 UI 上色，绝不作为任何 LaunchedEffect 的 key。 */
    var scannedForUi by remember { mutableStateOf(false) }
    /** 刷新按钮改这个 key 触发整条登录流程重跑。 */
    var qrGeneration by remember { mutableStateOf(0) }

    DisposableEffect(Unit) {
        InputPanelHub.open()
        onDispose { InputPanelHub.close() }
    }

    // 取码 → 轮询 → 确认必须在同一条协程里跑完。
    // 之前的写法把 scanned 同时当状态又当 LaunchedEffect(scanned, expireAt) 的 key：
    // 一旦 pollQr 检测到 SCANNED 并置 scanned=true，Compose 立刻取消当前协程并重启，
    // 确认分支（acceptQr）还没机会执行就被打断 —— 界面就永远卡在「已扫码请在手机上确认」。
    // 现在扫码状态是协程内的局部变量，只有 qrGeneration 一个 key，绝不会自己取消自己。
    LaunchedEffect(qrGeneration) {
        try {
            status = "正在获取二维码…"
            scannedForUi = false
            image = null

            val qr = AcFunApi.requestQr()
            val bytes = Base64.decode(qr.imageData, Base64.DEFAULT)
            image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val deadline = System.currentTimeMillis() + qr.expireMs
            status = "请用 AcFun App 扫码登录"

            // 严格按官方 SDK：qr/start → scanResult(长轮询，只一次) → 拿 SCANNED
            // 响应里的新签名 → 立刻 acceptResult(该签名)，中间绝不再查 scanResult。
            // 这个签名是一次性的、专配 acceptResult；拿它再查 scanResult 会 client error
            // （设备日志已证实：SCANNED 后用新签名查 scanResult，78ms 即被拒）。
            var pollCookies = emptyList<String>()
            var scanSig = ""
            var scanned = false
            while (System.currentTimeMillis() < deadline) {
                val poll = AcFunApi.pollQr()
                pollCookies = poll.cookies
                if (poll.state == AcFunApi.QrState.SCANNED || poll.state == AcFunApi.QrState.ACCEPTED) {
                    scanSig = poll.signature
                    scanned = true
                    scannedForUi = true
                    status = "已扫码，正在确认…"
                    break
                }
            }
            if (!scanned) {
                status = "二维码已过期，请点「刷新二维码」"
                return@LaunchedEffect
            }

            // 用 scanResult 原样带回的签名确认，不读库、不再查状态。
            var loggedInName: String? = null
            var lastError = ""
            repeat(3) { round ->
                val r = runCatching { AcFunApi.acceptQr(pollCookies, scanSig) }
                if (r.isSuccess) {
                    loggedInName = r.getOrNull()?.first
                    return@repeat
                }
                lastError = r.exceptionOrNull()?.message.orEmpty()
                status = "登录中…（第 ${round + 1} 次）$lastError"
                kotlinx.coroutines.delay(1500)
            }
            if (loggedInName != null) {
                status = "登录成功：$loggedInName"
                kotlinx.coroutines.delay(800)
                onDismiss()
            } else {
                status = "登录失败：$lastError"
                scannedForUi = false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 面板关闭/刷新导致的取消不是业务失败，必须重抛，否则会误显示错误文字。
            throw e
        } catch (e: Exception) {
            status = "登录失败：${e.message}"
        }
    }

    DialogPanel(onDismiss = onDismiss, title = "扫码登录 A站") {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            val bmp = image
            if (bmp != null) {
                androidx.compose.foundation.Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "A站登录二维码",
                    modifier = Modifier
                        .size(230.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White),
                )
            } else {
                Box(
                    Modifier.size(230.dp).clip(RoundedCornerShape(8.dp)).background(Palette.Glass),
                    contentAlignment = Alignment.Center,
                ) { Text(status, color = Palette.TextMuted, fontSize = 12.sp, textAlign = TextAlign.Center) }
            }
            Spacer(Modifier.height(12.dp))
            Text(status, color = if (scannedForUi) AcFunColors.Orange else Palette.TextSecondary, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            Text("二维码 2 分钟有效", color = Palette.TextMuted, fontSize = 11.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallButton("刷新二维码") { qrGeneration++ }
                SmallButton("取消") { onDismiss() }
            }
        }
    }
}

/** 统一的弹窗玻璃容器，避免每个面板重复写 Dialog + 焦点处理。 */
@Composable
internal fun DialogPanel(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.fillMaxWidth(0.68f).fillMaxHeight(0.86f)) {
            Column(Modifier.padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AcFunSectionTitle(title)
                    Spacer(Modifier.weight(1f))
                    SmallButton("关闭") { onDismiss() }
                }
                Spacer(Modifier.height(14.dp))
                content()
            }
        }
    }
}
