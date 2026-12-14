package com.aiotvlauncher.feature.settings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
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
import com.aiotvlauncher.data.drama.DramaHub
import com.aiotvlauncher.data.drama.hongguo.HgQrLogin
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.components.InputPanelHub
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 设置 → 片源接入 → 扫码登录红果。
 *
 * 二维码是官网 `/passport/web/get_qrcode/` 直接下发的 PNG data URL，所以这里不需要
 * ZXing 再编码一遍（和 B 站/网易云那种「给字符串自己画码」的浮层不同）。
 *
 * 交互照搬 [com.aiotvlauncher.feature.bili.BiliLoginPanel] 的成熟模式：
 * 1.5 秒轮询、「立即检查」可提前结束等待、倒计时、过期/已扫/确认三态、成功后自动关闭。
 * 登录成功后把 Cookie 交给 `DramaHub.importCredential()`，凭证只落应用私有存储；
 * 之后 [HgCredentialStore] 的账号凭证即可用于播放授权（含严格模式）。
 */
@Composable
fun HongguoQrLoginPanel(onDismiss: () -> Unit) {
    var nonce by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("正在申请二维码…") }
    var hint by remember { mutableStateOf("") }
    var secondsLeft by remember { mutableIntStateOf(180) }
    var finished by remember { mutableStateOf(false) }
    val checks = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val scope = rememberCoroutineScope()

    // 和其它输入浮层一样，打开时收起顶栏，避免 Tab 胶囊压住二维码
    DisposableEffect(Unit) {
        InputPanelHub.open()
        onDispose { InputPanelHub.close() }
    }

    LaunchedEffect(nonce) {
        image = null
        finished = false
        hint = ""
        secondsLeft = 180
        status = "正在申请二维码…"

        val login = HgQrLogin()
        val requested = withContext(Dispatchers.IO) { runCatching { login.start() } }
        val session = requested.getOrElse {
            status = "申请二维码失败：${friendly(it)}"
            hint = "检查网络后点「刷新二维码」重试"
            null
        }
        if (session == null) return@LaunchedEffect

        image = session.imageDataUrl
        secondsLeft = session.expiresIn
        hint = session.hint.ifBlank { "用红果 App 扫码，并在手机上点「确认登录」" }
        status = "请用红果 App 扫描二维码"

        while (isActive && !finished && secondsLeft > 0) {
            // 每 1.5 秒查一次；点「立即检查」会提前结束本次等待，不会产生并发请求
            withTimeoutOrNull(1500L) { checks.first() }
            val state = withContext(Dispatchers.IO) {
                runCatching { login.poll(session.token) }
                    .getOrElse { HgQrLogin.PollState.Failed("轮询异常：${friendly(it)}") }
            }
            when (state) {
                HgQrLogin.PollState.Waiting -> {
                    status = "请用红果 App 扫描二维码"
                }

                HgQrLogin.PollState.Scanned -> {
                    status = "已扫码，请在手机上点「确认登录」"
                    hint = "电视会自动检测；若手机已确认，可点「立即检查」"
                }

                HgQrLogin.PollState.Expired -> {
                    status = "二维码已过期"
                    hint = "点「刷新二维码」重新生成后再扫"
                    return@LaunchedEffect
                }

                is HgQrLogin.PollState.Failed -> {
                    status = state.message
                    hint = "可点「立即检查」重试，或刷新二维码"
                }

                is HgQrLogin.PollState.Confirmed -> {
                    status = "正在保存登录凭证…"
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (state.redirect.isNotBlank()) login.confirm(state.redirect)
                            if (!login.hasSession()) error("登录确认未完成，请重新扫码")
                            val account = login.profile()
                            val cookie = login.cookieHeader()
                            if (!DramaHub.importCredential(cookie)) {
                                error("登录凭证未包含 sessionid")
                            }
                            account
                        }
                    }
                    status = result.fold(
                        onSuccess = { "登录成功：${it.name}，凭证已保存" },
                        onFailure = { "登录未完成：${friendly(it)}，请重新扫码" },
                    )
                    if (result.isSuccess) {
                        hint = ""
                        finished = true
                        delay(1200)
                        onDismiss()
                        return@LaunchedEffect
                    }
                }
            }
        }
        if (!finished && secondsLeft <= 0) {
            status = "二维码可能已失效"
            hint = "点「刷新二维码」重新生成后再扫"
        }
    }

    LaunchedEffect(image, finished) {
        if (image == null) return@LaunchedEffect
        while (isActive && !finished && secondsLeft > 0) {
            delay(1000)
            secondsLeft--
        }
    }

    val bitmap = remember(image) { decodePng(image) }

    // 用 Dialog 而不是裸 Box(fillMaxSize)：
    // 这个面板是在设置页的滚动 Column 里被调用的（DramaSourcePage 内部），
    // 裸 Box 的 fillMaxSize 只能撑满那一行的高度，看起来像"内嵌在页面里"
    // 而不是悬浮窗。Dialog 是独立窗口，永远盖在最上层、占满全屏。
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
    Box(
        Modifier.fillMaxSize().background(Color(0xDD000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 560.dp),
            corner = 20.dp,
            color = Color(0xFF16161B),
            borderColor = Palette.Hairline,
        ) {
            Column(
                Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "扫码登录红果账号",
                    color = Palette.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "用手机红果 App 扫码并确认登录。凭证只保存在本机，用于播放授权与账号同步。",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(14.dp))

                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "红果登录二维码",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(210.dp)
                            .background(Color.White)
                            .padding(6.dp),
                    )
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
                    color = Palette.TextPrimary,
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
                    if (image != null && !finished) "二维码剩余 ${secondsLeft / 60}:${"%02d".format(secondsLeft % 60)}" else "",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "若手机已提示登录成功而这里没反应，点「立即检查」；仍不行就刷新二维码重扫。",
                    color = Palette.TextMuted.copy(alpha = 0.75f),
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("刷新二维码") { nonce++ }
                    SmallButton("立即检查") { scope.launch { checks.tryEmit(Unit) } }
                    SmallButton(if (finished) "完成" else "关闭", onClick = onDismiss)
                }
            }
        }
        }
    }
}

private fun decodePng(dataUrl: String?): Bitmap? {
    if (dataUrl.isNullOrBlank()) return null
    val b64 = dataUrl.substringAfter("base64,", "").trim()
    if (b64.isEmpty()) return null
    return runCatching {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

/** 只给用户看简短可操作的原因，避免把 URL/异常栈刷到界面上。 */
private fun friendly(t: Throwable): String =
    (t.message ?: t.javaClass.simpleName)
        .lineSequence().first()
        .replace(Regex("\\d{6,}"), "***")
        .take(70)
