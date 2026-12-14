package com.aiotvlauncher.feature.desktop

import android.os.Handler
import android.os.Looper
import app.orchard.tv.HomeViewModel
import com.aiotvlauncher.ui.shell.ShellChrome
import app.orchard.tv.settings.AerialSettings

/**
 * 应用页（Aerial 桌面）与外壳之间的一个小桥：只做两件上游原本写在 MainActivity 的事。
 *
 * 1. **屏保的起停**：上游在 `dispatchKeyEvent` 里做"空闲 N 分钟起屏保、任意键只负责唤醒"，
 *    屏保画面本身在 `HomeScreen` 里（`Screensaver(...)`，由 `vm.screensaverVisible` 驱动）。
 *    我们把它搬到这里：外壳收到按键 → [onUserInput] 重置计时；计时到 → [startSaverNow]；
 *    屏保中按任意键 → [wake] 返回 true，调用方 consume 掉这次按键（只唤醒，不移动焦点）。
 * 2. 上游 `onStartScreensaver`（磁贴第一排按 Back）也走 [startSaverNow]。
 *
 * 时长取上游自己的设置 `AerialSettings.screensaverMinutes`（0 = 永不），
 * 所以在 Aerial 的 Personalize 里改这个值，这里立刻跟着变。
 */
object AerialHomeBridge {

    private val handler = Handler(Looper.getMainLooper())
    private var vm: HomeViewModel? = null

    private val fire = Runnable {
        vm?.let {
            // 息屏或已切到后台/HDMI 信号源时绝不拉起屏保，避免后台抢占硬件 4K 解码器导致唤醒后卡死
            if (!it.resumed || it.screenOff) return@let
            if (!it.screensaverVisible) {
                // 屏保是整屏的：导航条不能压在上面（Aerial 自己的桌面没有条）
                ShellChrome.hide()
                it.screensaverVisible = true
            }
        }
    }

    /** 桌面进入组合时挂上；离开（切到别的 Tab）时摘掉并取消计时。 */
    fun attach(v: HomeViewModel) {
        vm = v
        if (v.resumed && !v.screenOff) reschedule() else handler.removeCallbacks(fire)
        if (pendingWallpaper) {
            pendingWallpaper = false
            runCatching { v.overlay = app.orchard.tv.Overlay.Wallpaper() }
        }
    }

    fun detach(v: HomeViewModel) {
        if (vm === v) {
            vm = null
            handler.removeCallbacks(fire)
        }
    }

    /** 息屏或退到后台/切换 HDMI 信号源时暂停空闲计时，并退出可能开启的屏保释放解码器。 */
    fun pauseIdle() {
        handler.removeCallbacks(fire)
        vm?.let {
            if (it.screensaverVisible) {
                it.screensaverVisible = false
                ShellChrome.show()
            }
        }
    }

    /** 亮屏回到前台时重新开始空闲计时。 */
    fun resumeIdle() {
        val v = vm ?: return
        if (v.resumed && !v.screenOff && !v.screensaverVisible) {
            reschedule()
        }
    }

    /** 任意按键/触摸：只要屏保没开，就把计时往后推。 */
    fun onUserInput() {
        if (vm?.screensaverVisible == false) reschedule()
    }

    /** 开机自启动测试回调（供 adb `--ez testboot true` 实机验证，不影响正常使用）。 */
    @Volatile
    private var bootTestRunner: (() -> Unit)? = null

    fun registerBootRunner(runner: (() -> Unit)?) {
        bootTestRunner = runner
    }

    fun triggerBootTargetNow() {
        handler.post { bootTestRunner?.invoke() }
    }

    /** 屏保中按键：只唤醒。返回 true 表示这次按键已被消费。 */
    fun wake(): Boolean {
        val v = vm ?: return false
        if (!v.screensaverVisible) return false
        v.screensaverVisible = false
        // 进屏保时 [fire] / [startSaverNow] 调过 ShellChrome.hide()，唤醒时必须对称恢复，
        // 否则回到应用页后导航栏一直是隐藏的（外壳在屏保期间消费了按键，不会走到
        // 自己的「任意键唤出」分支）。AUTO/SCROLL 模式下 show() 后仍会按闲置计时收起，
        // 不会因此变成常驻。
        ShellChrome.show()
        reschedule()
        return true
    }

    fun startSaverNow() {
        val v = vm ?: return
        handler.removeCallbacks(fire)
        ShellChrome.hide()
        v.screensaverVisible = true
    }

    /**
     * 打开上游的「个性化」面板（壁纸 / 布局）。
     *
     * 壁纸只能在这个面板里换：`Wallpapers` 是上游内部状态，宿主直接写
     * SharedPreferences 不会触发它重算。设置页里的「桌面与壁纸」按钮就调这里，
     * 先把 Tab 切回应用页，再让 HomeScreen 把 Overlay 换成壁纸面板。
     */
    fun openWallpaperSheet() {
        val v = vm
        if (v == null) {
            // 从设置页点进来时应用页还没挂载（vm 为 null），先记下来，
            // 等 AerialHomeHost 进入组合后再补开 —— 否则按钮点了没反应。
            pendingWallpaper = true
            return
        }
        runCatching { v.overlay = app.orchard.tv.Overlay.Wallpaper() }
    }

    /** 待打开的壁纸面板（跨"切 Tab + 挂载应用页"这段空窗期）。 */
    private var pendingWallpaper = false

    /** 当前壁纸 id（`aerial:live` = 航拍）。没挂上时返回 null。 */
    fun currentWallpaperId(): String? = runCatching {
        app.orchard.tv.wallpaper.Wallpapers.selectedId
    }.getOrNull()

    private fun reschedule() {
        handler.removeCallbacks(fire)
        val minutes = AerialSettings.screensaverMinutes
        if (minutes <= 0) return
        handler.postDelayed(fire, minutes * 60_000L)
    }
}
