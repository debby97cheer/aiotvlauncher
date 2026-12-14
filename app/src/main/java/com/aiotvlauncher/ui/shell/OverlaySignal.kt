package com.aiotvlauncher.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect

/**
 * 告诉外壳「现在有一个全屏覆盖层开着」，让浮在最上面的 Tab 栏先收起。
 *
 * 背景：外壳的 Tab 栏是**在内容之后**画进同一个 Box 的（这样它才能浮在海报上），
 * 于是页面内部那些 `fillMaxSize + 0xAA000000` 的覆盖层反而被它压住——
 * 4.9 的截图里「选择播放线路」标题与「应用/影视/音乐」叠在一起就是这个。
 *
 * 用法：只在覆盖层**真的显示时才被组合**的那些 composable 里调用一次，传 `open = true` 即可；
 * 组件离开组合时自动释放，不会把导航长期藏住。
 */
@Composable
fun OverlaySignal(reason: String, open: Boolean = true) {
    LaunchedEffect(reason, open) {
        NavSignals.setOverlay(reason, open)
    }
    DisposableEffect(reason) {
        onDispose { NavSignals.setOverlay(reason, false) }
    }
}
