package com.aiotvlauncher.feature.hongguo

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.hongguotv.nativeapp.HongguoEmbeddedBridge
import com.hongguotv.nativeapp.HongguoViewHost

/**
 * 独立「红果」导航 Tab（纯内嵌模式，类似「动漫」「B站」Tab）：
 *
 * - 直接在 NextTV 窗口内渲染 `jycao2/hongguoTV` 的完整原生视图树（首页/榜单/自由刷剧/独立搜索/
 *   独立设置/弹幕/账号同步/NAS/三方源/手机遥控等全部功能 100% 保留），顶部无缝衔接 NextTV 导航栏；
 * - 仅在进入红果全屏播放器或屏保时通过 [NavSignals.setOverlay] 自动收起 NextTV 顶栏，退出播放立即恢复；
 * - 按返回键或红果顶行按 ↑ 顺滑回到 NextTV 顶栏，绝不弹出「猜你喜欢 / 再看一会儿」独立应用退出框；
 * - 在红果设置里切换主题/语言/缩放时，通过 [recreateKey] 在 Tab 内原地重建视图，不重启 NextTV。
 */
@Composable
fun HongguoTabScreen(
    modifier: Modifier = Modifier,
    onReturnToNav: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val returnToNavLatest by rememberUpdatedState(onReturnToNav)
    var recreateKey by remember { mutableIntStateOf(0) }
    val contentFocus = remember { FocusRequester() }

    if (activity == null) {
        Box(modifier.fillMaxSize())
        return
    }

    val density = LocalDensity.current
    val topBarInsetPx = with(density) {
        if (ShellChrome.topBarVisible && !TopNavPrefs.navPos.atBottom) 66.dp.roundToPx() else 0
    }

    key(recreateKey) {
        val host = remember(activity, recreateKey) {
            HongguoViewHost(
                hostActivity = activity,
                onFullscreenChanged = { fs -> NavSignals.setOverlay("hongguo_player", fs) },
                onReturnToHostNav = { returnToNavLatest() },
                onRequestRecreate = { recreateKey++ },
            ).also {
                it.setHostTopInsetPx(topBarInsetPx)
                it.create()
                it.resume()
            }
        }

        LaunchedEffect(host, topBarInsetPx) {
            host.setHostTopInsetPx(topBarInsetPx)
        }

        DisposableEffect(host, lifecycleOwner) {
            HongguoEmbeddedBridge.activeHost = host
            NavSignals.registerContentFocus(contentFocus)
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> host.resume()
                    Lifecycle.Event.ON_PAUSE -> host.pause()
                    Lifecycle.Event.ON_STOP -> host.stop()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                NavSignals.unregisterContentFocus(contentFocus)
                NavSignals.setOverlay("hongguo_player", false)
                if (HongguoEmbeddedBridge.activeHost === host) {
                    HongguoEmbeddedBridge.activeHost = null
                }
                runCatching { host.pause() }
                runCatching { host.stop() }
                runCatching { host.destroy() }
            }
        }

        AndroidView(
            factory = { host.containerView },
            modifier = modifier
                .fillMaxSize()
                .focusRequester(contentFocus)
                .onFocusChanged { state ->
                    if (state.isFocused && !host.hasFocusInside()) {
                        host.requestInitialFocus()
                    }
                },
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
