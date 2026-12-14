package com.aiotvlauncher.feature.douyin

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aiotvlauncher.data.douyin.DouyinApi
import com.aiotvlauncher.data.douyin.DouyinCookie
import com.aiotvlauncher.data.douyin.DouyinCookiePairingServer
import com.aiotvlauncher.data.douyin.DouyinWebProfile
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class DouyinLoginMode(val label: String) {
    LAN_PAIRING("局域网扫码推 Cookie（推荐）"),
    WEB_QR("网页扫码登录"),
    MANUAL("手动粘贴 Cookie"),
}

/**
 * 抖音三合一登录浮层（参考 `yangyu2004/myDV` 与 `mytv-android/myDV`）：
 * 1. 局域网手机扫码推 Cookie（不依赖老 TV WebView 内核，N1/小米平板通吃）；
 * 2. 网页扫码登录（内置 WebView 打开 `sso.douyin.com` 自动轮询登录态 Cookie）；
 * 3. 手动粘贴 Cookie。
 */
@Composable
fun DouyinLoginOverlay(
    onSuccess: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(DouyinLoginMode.LAN_PAIRING) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showManualInput by remember { mutableStateOf(false) }

    BackHandler { onDismiss() }

    fun submitCookie(raw: String) {
        if (busy) return
        busy = true
        status = "正在校验抖音登录凭证…"
        scope.launch {
            val res = DouyinApi.loginWithCookie(raw)
            busy = false
            res.fold(
                onSuccess = { profile ->
                    onSuccess("已登录抖音：${profile.nickname}")
                    onDismiss()
                },
                onFailure = { e ->
                    status = "登录失败：${e.message ?: "请检查 Cookie 是否有效"}"
                },
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE60B0C10))
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF161820))
                .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(20.dp))
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("登录抖音账号", color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                SmallButton("关闭") { onDismiss() }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "不登录也可直接刷推荐与热搜；登录后解锁「关注直播 / 喜欢 / 收藏 / 观看历史 / 点赞与关注同步」。",
                color = Palette.TextMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(14.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DouyinLoginMode.entries.forEach { m ->
                    val selected = m == mode
                    FocusableTile(
                        corner = 14.dp,
                        focusedScale = 1.04f,
                        baseColor = if (selected) Palette.TextPrimary else Color(0x16FFFFFF),
                        focusedColor = if (selected) Palette.TextPrimary else Color(0x28FFFFFF),
                        borderColor = Color.Transparent,
                        focusedBorderColor = Palette.FocusRing,
                        onClick = {
                            mode = m
                            if (m == DouyinLoginMode.MANUAL) showManualInput = true
                        },
                    ) {
                        Text(
                            m.label,
                            color = if (selected) Palette.Ink else Palette.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            when (mode) {
                DouyinLoginMode.LAN_PAIRING -> {
                    LanCookiePairingContent(
                        onCookiePushed = { submitCookie(it) },
                    )
                }
                DouyinLoginMode.WEB_QR -> {
                    WebQrLoginContent(
                        onAuthenticatedCookie = { submitCookie(it) },
                        onSwitchLan = { mode = DouyinLoginMode.LAN_PAIRING },
                    )
                }
                DouyinLoginMode.MANUAL -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF101218))
                            .padding(18.dp),
                    ) {
                        Text(
                            "在电脑或手机浏览器登录 douyin.com 后，复制完整 Cookie（含 sessionid / ttwid）粘贴导入。",
                            color = Palette.TextSecondary,
                            fontSize = 13.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        SmallButton("打开 Cookie 输入框") { showManualInput = true }
                    }
                }
            }

            status?.let { msg ->
                Spacer(Modifier.height(12.dp))
                Text(msg, color = Color(0xFFFBBF24), fontSize = 12.5.sp)
            }
        }
    }

    if (showManualInput) {
        TextInputPanel(
            title = "粘贴抖音 Cookie",
            hint = "粘贴完整 Cookie 字符串（例如 ttwid=...; sessionid=...）",
            label = "抖音 Cookie",
            initial = "",
            multiLine = true,
            onDismiss = { showManualInput = false },
            onSubmit = { raw ->
                showManualInput = false
                submitCookie(raw)
            },
        )
    }
}

@Composable
private fun LanCookiePairingContent(onCookiePushed: (String) -> Unit) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var pairingUrl by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        val server = DouyinCookiePairingServer { raw ->
            mainHandler.post { onCookiePushed(raw) }
        }
        runCatching {
            pairingUrl = server.start()
        }.onFailure {
            error = "启动本地配对服务失败：${it.message}"
        }
        onDispose { server.stop() }
    }

    val qrBitmap = remember(pairingUrl) {
        if (pairingUrl.isBlank()) null else generateQrBitmap(pairingUrl, 320)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF101218))
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (qrBitmap != null) {
            Box(
                modifier = Modifier
                    .size(180.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(10.dp),
            ) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "局域网扫码配对二维码",
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(180.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x18FFFFFF)),
                contentAlignment = Alignment.Center,
            ) {
                Text(error ?: "正在启动服务…", color = Palette.TextMuted, fontSize = 12.sp)
            }
        }
        Spacer(Modifier.width(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text("手机与电视连同一 Wi-Fi，扫码推送 Cookie", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                "1. 手机相机/浏览器扫描左侧二维码，或直接访问下方地址；\n" +
                    "2. 在手机网页中粘贴已登录 douyin.com 的 Cookie 并点击「推送到电视登录」；\n" +
                    "3. 本服务仅在当前弹窗打开期间运行，带一次性令牌，关闭即销毁。",
                color = Palette.TextSecondary,
                fontSize = 12.5.sp,
                lineHeight = 20.sp,
            )
            if (pairingUrl.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(pairingUrl, color = Color(0xFF60A5FA), fontSize = 12.sp)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebQrLoginContent(
    onAuthenticatedCookie: (String) -> Unit,
    onSwitchLan: () -> Unit,
) {
    var reloadNonce by remember { mutableIntStateOf(0) }
    var submitted by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("正在加载抖音登录页，请用手机抖音扫码确认…") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(reloadNonce) {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return@LaunchedEffect
        cm.setAcceptCookie(true)
        while (!submitted) {
            val main = runCatching { cm.getCookie("https://www.douyin.com") }.getOrNull().orEmpty()
            val sso = runCatching { cm.getCookie("https://sso.douyin.com/") }.getOrNull().orEmpty()
            val merged = listOf(main, sso).filter { it.isNotBlank() }.joinToString("; ")
            val parsed = runCatching { DouyinCookie.parse(merged) }.getOrNull()
            if (parsed != null && parsed.isAuthenticated) {
                submitted = true
                hint = "已捕获登录态，正在同步账号…"
                onAuthenticatedCookie(parsed.toRequestHeader())
                return@LaunchedEffect
            }
            delay(900L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(hint, color = Palette.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
            SmallButton("刷新页面") {
                reloadNonce++
                webViewRef?.reload()
            }
            Spacer(Modifier.width(8.dp))
            SmallButton("改用局域网推 Cookie") { onSwitchLan() }
        }
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(330.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        webViewRef = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        settings.userAgentString = DouyinWebProfile.USER_AGENT
                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                hint = "请使用手机抖音扫描二维码登录（老盒子若白屏请切回「局域网扫码推 Cookie」）"
                            }
                        }
                        loadUrl("https://sso.douyin.com/")
                    }
                },
            )
        }
    }
}

internal fun generateQrBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
    for (x in 0 until sizePx) {
        for (y in 0 until sizePx) {
            bmp.setPixel(x, y, if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    bmp
}.getOrNull()
