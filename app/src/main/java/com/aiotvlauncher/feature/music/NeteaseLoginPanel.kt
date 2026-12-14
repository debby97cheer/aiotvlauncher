package com.aiotvlauncher.feature.music

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.aiotvlauncher.data.music.NeteaseAuth
import com.aiotvlauncher.data.music.NeteaseStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.InputPanelHub
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 网易云扫码登录浮层。
 *
 * 结构与 B 站登录面板一致（2 秒轮询 + 立即检查 + 倒计时 + 自动关闭），
 * 状态机换成网易云的 801/802/803/800。二维码内容是
 * `https://music.163.com/login?codekey=<unikey>`，用手机网易云 App 扫。
 */
@Composable
fun NeteaseLoginPanel(onDismiss: () -> Unit) {
    var nonce by remember { mutableIntStateOf(0) }
    var session by remember { mutableStateOf<NeteaseAuth.QrSession?>(null) }
    var status by remember { mutableStateOf("正在申请二维码…") }
    var hint by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf(false) }
    var secondsLeft by remember { mutableIntStateOf(180) }
    val checks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        InputPanelHub.open()
        onDispose { InputPanelHub.close() }
    }

    LaunchedEffect(nonce) {
        session = null
        finished = false
        secondsLeft = 180
        hint = ""
        status = "正在申请二维码…"
        session = runCatching { NeteaseAuth.requestQr() }
            .getOrElse {
                status = "申请二维码失败：${it.message}"
                hint = "检查网络后点「刷新二维码」重试"
                null
            }
    }

    LaunchedEffect(session?.key) {
        val key = session?.key ?: return@LaunchedEffect
        status = "请用网易云 App 扫描二维码"
        while (isActive) {
            withTimeoutOrNull(2000L) { checks.first() }
            val s = runCatching { NeteaseAuth.poll(key) }
                .getOrElse { NeteaseAuth.PollState.Failed("轮询异常：${it.message ?: "网络错误"}") }
            when (s) {
                NeteaseAuth.PollState.Waiting -> {
                    status = "请用网易云 App 扫描二维码"
                    hint = "扫码后记得在手机上点「确认登录」"
                }

                is NeteaseAuth.PollState.Scanned -> {
                    status = "已扫码，请在手机上点「确认登录」"
                    hint = s.nickname?.let { "$it，请在手机上确认" } ?: "TV 会自动检测，也可点「立即检查」"
                }

                NeteaseAuth.PollState.Expired -> {
                    status = "二维码已过期"
                    hint = "点「刷新二维码」重新生成后再扫"
                    return@LaunchedEffect
                }

                is NeteaseAuth.PollState.Failed -> {
                    status = s.message
                    hint = "可点「立即检查」重试，或刷新二维码"
                }

                is NeteaseAuth.PollState.Success -> {
                    status = "正在保存登录凭证…"
                    val acc = NeteaseAuth.finishLogin(s)
                    status = acc.fold(
                        onSuccess = { "登录成功：${it.nickname}，正在同步红心歌单…" },
                        onFailure = { "凭证已保存（资料校验：${it.message}），正在刷新…" },
                    )
                    finished = true
                    delay(1200)
                    onDismiss()
                    return@LaunchedEffect
                }
            }
        }
    }

    LaunchedEffect(session?.key, finished) {
        val key = session?.key ?: return@LaunchedEffect
        while (isActive && !finished && secondsLeft > 0) {
            delay(1000)
            secondsLeft--
        }
        if (!finished && secondsLeft <= 0) {
            status = "二维码可能已失效"
            hint = "点「刷新二维码」重新生成后再扫"
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0xDD000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 600.dp),
            corner = 20.dp,
            color = Color(0xFF16161B),
            borderColor = Palette.Hairline,
        ) {
            Column(
                Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("网易云扫码登录", color = Palette.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    "用网易云 App 扫码并确认。凭证只保存在本机，用于同步「我喜欢的音乐」和获取更高音质。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(14.dp))

                val qr = session?.url
                if (qr != null) {
                    NeteaseQrBitmap(content = qr, size = 210.dp)
                } else {
                    Box(
                        Modifier.size(210.dp).background(Color(0xFF222228)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("二维码加载中…", color = Palette.TextMuted, fontSize = 12.sp)
                    }
                }

                Spacer(Modifier.height(12.dp))
                Text(
                    status,
                    color = if (finished) Palette.Accent else Palette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
                if (hint.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(hint, color = Palette.TextMuted, fontSize = 11.sp, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (session != null && !finished) "二维码剩余 ${secondsLeft / 60}:${"%02d".format(secondsLeft % 60)}" else "",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    if (NeteaseStore.isLoggedIn) "当前已登录：${NeteaseStore.nickname.ifBlank { NeteaseStore.userId.toString() }}"
                    else "当前未登录",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("刷新二维码") { nonce++ }
                    SmallButton("立即检查") { scope.launch { checks.tryEmit(Unit) } }
                    if (NeteaseStore.isLoggedIn) {
                        SmallButton("退出登录") {
                            NeteaseStore.logout()
                            status = "已退出登录，可重新扫码"
                            hint = ""
                        }
                    }
                    SmallButton(if (finished) "完成" else "关闭", onClick = onDismiss)
                }
            }
        }
    }
}

/** zxing → Android Bitmap → Compose Image。 */
@Composable
private fun NeteaseQrBitmap(content: String, size: androidx.compose.ui.unit.Dp) {
    val bitmap = remember(content) {
        runCatching {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 512, 512, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    pixels[y * w + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { setPixels(pixels, 0, w, 0, 0, w, h) }
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "网易云登录二维码",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size).background(Color.White),
        )
    }
}
