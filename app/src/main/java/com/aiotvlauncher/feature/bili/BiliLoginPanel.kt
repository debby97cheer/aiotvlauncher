package com.aiotvlauncher.feature.bili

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
import com.aiotvlauncher.data.bili.BiliAuth
import com.aiotvlauncher.data.bili.BiliSettings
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
 * B 站扫码登录浮层。
 *
 * v2.8.1 修的是「手机上确认了，TV 却一直停在二维码」：
 * 根因是数据层用了 B 站已下线的老轮询接口（见 [BiliAuth] 注释）。
 * 这一版同时补了三件体验问题：
 * - 登录成功后**自动关闭面板并刷新 B 站 Tab**（原来只把按钮改成「完成」，要用户自己点）；
 * - 加「我已在手机确认，立即检查」，网络慢或轮询卡住时能手动触发一次，不必干等；
 * - 二维码 3 分钟倒计时 + 明确区分「未扫码 / 已扫码待确认 / 已过期」。
 */
@Composable
fun BiliLoginPanel(onDismiss: () -> Unit) {
    var nonce by remember { mutableIntStateOf(0) }
    var session by remember { mutableStateOf<BiliAuth.QrSession?>(null) }
    var status by remember { mutableStateOf("正在申请二维码…") }
    var hint by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf(false) }
    var secondsLeft by remember { mutableIntStateOf(180) }
    val checks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val scope = rememberCoroutineScope()

    // 和其它输入浮层一样，打开时把顶栏收起来，二维码上方不被 Tab 胶囊压住
    DisposableEffect(Unit) {
        InputPanelHub.open()
        onDispose { InputPanelHub.close() }
    }

    LaunchedEffect(nonce) {
        session = null
        finished = false
        secondsLeft = 180
        hint = ""

        // 先查上一次未过期的二维码：如果手机上其实已经确认过，这次直接恢复登录。
        // 修的是「旧版本轮询失效 → 用户白扫一遍 → 重开面板仍然是二维码」这条死路。
        status = "正在检查登录状态…"
        val resumed = runCatching { BiliAuth.resumeFromPending() }.getOrNull()
        if (resumed != null) {
            status = "检测到已确认的登录，正在恢复…"
            val user = BiliAuth.finishLogin(resumed)
            status = user.fold(
                onSuccess = { "登录成功：${it.name}，正在刷新…" },
                onFailure = { "凭证已保存（资料校验：${it.message}），正在刷新…" },
            )
            finished = true
            delay(1200)
            onDismiss()
            return@LaunchedEffect
        }

        status = "正在申请二维码…"
        session = runCatching { BiliAuth.requestQr() }
            .getOrElse {
                status = "申请二维码失败：${it.message}"
                hint = "检查网络后点「刷新二维码」重试"
                null
            }
    }

    LaunchedEffect(session?.key) {
        val key = session?.key ?: return@LaunchedEffect
        status = "请用 B站 App 扫描二维码"
        while (isActive) {
            // 每 2 秒轮询；点「立即检查」会把这次等待提前结束，但不会产生并发请求
            withTimeoutOrNull(2000L) { checks.first() }
            val s = runCatching { BiliAuth.poll(key) }
                .getOrElse { BiliAuth.PollState.Failed("轮询异常：${it.message ?: "网络错误"}") }
            when (s) {
                BiliAuth.PollState.Waiting -> {
                    status = "请用 B站 App 扫描二维码"
                    hint = "扫码后记得在手机上点「确认登录」"
                }

                BiliAuth.PollState.Scanned -> {
                    status = "已扫码，请在手机上点「确认登录」"
                    hint = "TV 会自动检测；若手机已确认，可点「立即检查」"
                }

                BiliAuth.PollState.Expired -> {
                    status = "二维码已过期"
                    hint = "点「刷新二维码」重新生成后再扫"
                    return@LaunchedEffect
                }

                is BiliAuth.PollState.Failed -> {
                    status = s.message
                    hint = "可点「立即检查」重试，或刷新二维码"
                }

                is BiliAuth.PollState.Success -> {
                    status = "正在保存登录凭证…"
                    val user = BiliAuth.finishLogin(s)
                    status = user.fold(
                        onSuccess = { "登录成功：${it.name}，正在刷新…" },
                        onFailure = { "凭证已保存（资料校验：${it.message}），正在刷新…" },
                    )
                    hint = ""
                    finished = true
                    // 关掉浮层后 BiliScreen 会重组：顶栏昵称、动态 Feed、三连状态
                    // 都把 BiliSettings.isLoggedIn 当作 LaunchedEffect 的 key，会自动重新加载。
                    delay(1200)
                    onDismiss()
                    return@LaunchedEffect
                }
            }
        }
    }

    // 二维码有效期约 180 秒；到点只提示，不自动换码（可能用户正举着手机在扫）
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
                Text("B 站扫码登录", color = Palette.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    "用 B站 App 扫码并点「确认登录」。凭证只保存在本机，用于看动态、评论和三连。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(14.dp))

                val qr = session?.url
                if (qr != null) {
                    QrBitmap(content = qr, size = 210.dp)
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
                    color = if (finished) BiliColors.Pink else Palette.TextPrimary,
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
                    if (BiliSettings.isLoggedIn) "当前已登录：${BiliSettings.uname.ifBlank { BiliSettings.mid.toString() }}"
                    else "当前未登录",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "若手机已提示登录成功而这里没反应，点「刷新二维码」重新扫一次。",
                    color = Palette.TextMuted.copy(alpha = 0.75f),
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("刷新二维码") { nonce++ }
                    SmallButton("立即检查") {
                        scope.launch { checks.tryEmit(Unit) }
                    }
                    if (BiliSettings.isLoggedIn) {
                        SmallButton("退出登录") {
                            BiliSettings.logout()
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

/** zxing → Android Bitmap → Compose Image。和 TextInputPanel 里的二维码同一套实现。 */
@Composable
private fun QrBitmap(content: String, size: androidx.compose.ui.unit.Dp) {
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
            contentDescription = "B站登录二维码",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size).background(Color.White),
        )
    }
}
