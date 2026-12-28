package com.aiotvlauncher

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.aiotvlauncher.data.tmdb.Images
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.ui.shell.NextTvApp
import com.aiotvlauncher.ui.theme.NextTvTheme
import java.util.Locale

class MainActivity : ComponentActivity() {

    /** 主动退出自身（如拒绝首次免责声明），此时 onDestroy 不触发桌面守护回拉。 */
    private var closingItself = false

    /**
     * 应用 Tab 是上游 Aerial 的桌面，它的日期/天气走系统 Locale：
     * `DateFormat.getBestDateTimePattern(locale, "MMMMdEEEE")` + `R.string.weather_clear`。
     * 模拟器与不少电视的语言是 en-US，于是桌面第一眼是 "Friday, November 6 / Clear · H:19° L:13°"。
     *
     * 这里把本应用的资源与默认 Locale 固定成简体中文：日期变「11月6日 星期五」，
     * 天气用上游自带的 values-zh（晴 / 多云 / 雨…），时间仍是 24 小时制。
     * 只作用于本进程，不改系统设置。
     */
    override fun attachBaseContext(newBase: Context) {
        val locale = Locale.SIMPLIFIED_CHINESE
        Locale.setDefault(locale)
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(locale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 真·系统壁纸透底窗口兜底：配合 themes.xml 的 windowShowWallpaper=true 彻底消除手势返回闪黑
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { (application as? AiTvApplication)?.ensureCeInitialized() }
        // 系统栏策略与顶栏位置/桌面偏好必须在窗口第一帧（setContent）之前读回来，
        // 否则平板/电视冷启动首帧会先画在默认位置，随后再跳到用户保存的位置。
        com.aiotvlauncher.data.prefs.SystemBarPrefs.init(this)
        com.aiotvlauncher.data.prefs.DevicePerf.init(this)
        com.aiotvlauncher.data.plugin.FeaturePluginManager.init(this)
        com.aiotvlauncher.data.net.PlaybackHttp.loadMode(this)
        com.aiotvlauncher.ui.shell.TopNavPrefs.init(this)
        com.aiotvlauncher.data.desktop.DesktopMusicPrefs.init(this)
        com.aiotvlauncher.data.desktop.DesktopContinuePrefs.init(this)
        // 提前预热桌面单例并拉起 HomeViewModel，让应用宫格与 Compose 首帧同步并行加载，
        // 避免壁纸先出、下方应用列表延迟一拍才出现。
        runCatching {
            app.orchard.tv.AerialHost.init(this)
            androidx.lifecycle.ViewModelProvider(this)[app.orchard.tv.HomeViewModel::class.java]
        }
        unlockOrientationOnPhone()
        // 采集站大多是简易 HTTP/1.0 服务，Android 的连接池会复用已被服务端关掉的连接，
        // 表现就是 "unexpected end of stream"。全局关掉 keep-alive 最省事。
        System.setProperty("http.keepAlive", "false")
        com.aiotvlauncher.data.net.TlsCompat.init(this)
        // 5.7.18：只有代理模式为「自动」时才去探本机代理口。
        // 默认（直连）下连这一下都不做 —— 探测本身会向 127.0.0.1:7890 发 CONNECT，
        // 代理软件没开时纯属白发，开了又会让人误以为"应用自己找了代理"。
        lifecycleScope.launch(Dispatchers.IO) {
            com.aiotvlauncher.data.net.NetProxy.detectLocal()
        }
        // 已安装的扩展插件要在进程启动时就挂回运行时（handles 是内存态），
        // 否则重启后「影视 → 源设置」里那些「扩展 · xxx」会消失。
        com.aiotvlauncher.data.ext.ExtensionLoader.init(this)
        // 仓库的「显示成人源」开关要在这里读回来，否则重启后列表又少了 74 条
        // 崩溃落盘：必须在任何业务初始化之前装，才能接住初始化期的异常
        com.aiotvlauncher.data.diag.CrashGuard.install(this)
        // 首次启动的「使用提示与免责声明」确认状态：必须在 setContent 之前读，
        // 否则第一帧可能先闪一下主界面再弹窗。
        com.aiotvlauncher.data.legal.LegalGate.init(this)
        com.aiotvlauncher.data.ext.ExtensionStore.init(this)
        // 高级功能总开关：必须在任何 Store 读配置之前初始化，
        // 否则 TvBoxStore.init 会先按「已解锁」把内置站装进来。
        com.aiotvlauncher.data.gate.HiddenGate.init(this)
        Tmdb.loadProxy(this)
        PlayerPrefs.load(this)
        com.aiotvlauncher.data.prefs.SubtitleStylePrefs.load(this)
        com.aiotvlauncher.data.translate.TranslationPrefs.load(this)
        Http.fallbackProxy = Tmdb.proxy.takeIf { it.isNotBlank() }
        // 5.7.18：不再在启动时自动探测代理。
        // 原逻辑会在「TMDB 代理为空」时后台试 127.0.0.1:7890 / 10.0.2.2:7890 并**落盘**，
        // 本意是方便模拟器，实际效果是真机上悄悄把全部请求改走本机代理 ——
        // 代理软件没开或节点失效时，用户看到的就是「什么都没配，所有源全挂」。
        // 现在代理入口统一收在「设置 → 网络 → 代理模式」，默认直连。
        com.aiotvlauncher.data.net.NetProxy.init(this)
        Images.install(this)
        handleDebugExtras(intent)
        // 只作用于本 Activity 窗口：设置页切档时由 snapshotFlow 立即重设，
        // 切后台回来 / 弹窗关闭导致窗口重新获得焦点时再补一次，避免系统把栏又放回来。
        com.aiotvlauncher.ui.shell.SystemBars.apply(
            window,
            com.aiotvlauncher.data.prefs.SystemBarPrefs.mode,
        )
        lifecycleScope.launch {
            snapshotFlow { com.aiotvlauncher.data.prefs.SystemBarPrefs.mode }
                .collect { mode -> com.aiotvlauncher.ui.shell.SystemBars.apply(window, mode) }
        }
        setContent {
            NextTvTheme {
                // 根 Surface 透明：应用 Tab 静态壁纸模式可直接透出系统 ImageWallpaper，非应用 Tab 自带不透明背景层
                Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    NextTvApp()
                }
                // 首次安装启动：先读声明才能进 App。
                // 放在 Surface 之外、独立 Dialog 窗口里 —— 背景内容在弹窗期间不可点、不可聚焦。
                if (com.aiotvlauncher.data.legal.LegalGate.loaded &&
                    !com.aiotvlauncher.data.legal.LegalGate.accepted
                ) {
                    com.aiotvlauncher.ui.components.LegalNoticeDialog(
                        onAccept = { com.aiotvlauncher.data.legal.LegalGate.accept(this@MainActivity) },
                        onExit = {
                            // 「取消」= 不进入 App：关掉整个任务并结束进程，
                            // 否则从最近任务切回来又会被弹一次，像卡在死循环里。
                            closingItself = true
                            finishAffinity()
                            android.os.Process.killProcess(android.os.Process.myPid())
                        },
                    )
                }
            }
        }
    }

    /**
     * 手机端不再锁横屏（5.7.14）。
     *
     * 清单里写死 `screenOrientation="landscape"` 是电视时代的决定：电视永远横屏，
     * 锁死能省掉遥控器够不到的转屏。装到手机上就变成了"横着拿才看得清" ——
     * 竖屏用户被强行掰成横屏，而横屏下 `screenWidthDp` 有 780+，
     * `Metrics.compact()` 永远不会命中，整套窄屏布局等于白写。
     *
     * 所以：**设备是电视就保持锁横屏（行为和之前完全一致），否则跟随系统方向**。
     * 判定用 leanback / television 系统特性 —— 手机不会声明这两个。
     * 运行时 `requestedOrientation` 优先级高于清单，不需要改清单影响电视。
     *
     * 旋转后 Activity 不会重建（清单里 `configChanges` 含 orientation|screenSize），
     * Compose 的 `LocalConfiguration` 会跟着更新 → `Metrics.compact()` 即时切换。
     *
     * 排障：电视上没法真的转屏，但**可以**验证窄屏布局：
     * ```
     * adb shell wm size 1080x1920 && adb shell wm density 480
     * adb shell am force-stop com.aiotvlauncher
     * adb shell am start -n com.aiotvlauncher/.MainActivity --ez phone true
     * ```
     * `--ez phone true` 会无视"这是电视"的判定，跟随系统方向 →
     * 360dp × 640dp，和普通手机竖屏一致，`Metrics.compact()` 命中。
     * 验证完 `wm size reset && wm density reset`。
     */
    private fun unlockOrientationOnPhone() {
        // 界面模式是持久化配置，必须在任何布局/方向决策之前读回来。
        // 5.7.16：方向规则与「设置 → 界面模式」共用 UiModePrefs.orientationFor，
        // 启动和设置页切换不会得出两个不同结论。
        com.aiotvlauncher.ui.theme.UiModePrefs.init(this)
        val forcePhone = intent?.getBooleanExtra("phone", false) == true
        runCatching {
            requestedOrientation = com.aiotvlauncher.ui.theme.UiModePrefs
                .orientationFor(this, forcePhone)
        }
    }

    override fun onResume() {
        super.onResume()
        com.aiotvlauncher.service.HomeGuardService.onHostResumed()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 从别的应用 / 最近任务切回来时，系统可能把状态栏恢复了。
        com.aiotvlauncher.ui.shell.SystemBars.apply(
            window,
            com.aiotvlauncher.data.prefs.SystemBarPrefs.mode,
        )
    }

    override fun onPause() {
        com.aiotvlauncher.service.HomeGuardService.onHostPaused()
        // 退后台、切换 HDMI 信号源或系统待机时释放常亮锁，避免干扰小米电视待机状态机
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onDestroy() {
        // 外部移除主桌面任务（如 Android 6 小米电视任务中心「清空全部」不杀进程只销毁任务，
        // PatchWall 露出却无无障碍窗口事件 — 同步 Aerial 2.26 #1946）。
        if (isFinishing && !isChangingConfigurations && !closingItself) {
            com.aiotvlauncher.data.diag.LogFacade.i("MainActivity", "主桌面被外部关闭(任务清空)，通知桌面守护复查拉回")
            com.aiotvlauncher.service.HomeGuardService.onHostHomeRemoved()
        }
        super.onDestroy()
    }

    override fun onStop() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 停止抖音后台预加载任务，避免待机/切换信号源期间继续占用网络与磁盘 IO
        runCatching { com.aiotvlauncher.data.douyin.DouyinMediaCache.cancelPreloads() }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 下拉通知栏、输入法、系统弹窗、Compose Dialog 抢焦点之后，
        // 沉浸式窗口的 flags 常被系统清掉。重新获得焦点时补设一次。
        // SHOW 档不需要干预，避免无谓地反复 show。
        if (hasFocus && com.aiotvlauncher.data.prefs.SystemBarPrefs.mode !=
            com.aiotvlauncher.data.prefs.SystemBarPrefs.Mode.SHOW
        ) {
            com.aiotvlauncher.ui.shell.SystemBars.apply(
                window,
                com.aiotvlauncher.data.prefs.SystemBarPrefs.mode,
            )
        }
    }

    /** Activity 被复用（launcher 会在 force-stop 后立刻自动重启）时也要吃到 extra；
     *  作为桌面时，遥控器在任意子页按主页键系统会发 MAIN + CATEGORY_HOME 到这里，
     *  这里把外壳切回应用页并收起浮层/播放器。 */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val hasDebugExtra = intent.getStringExtra("tab") != null ||
            intent.getStringExtra("goto") != null ||
            intent.getStringExtra("modal") != null ||
            intent.getStringExtra("selftest") != null ||
            intent.getStringExtra("diag") != null
        if (!hasDebugExtra && intent.hasCategory(android.content.Intent.CATEGORY_HOME)) {
            runCatching { app.orchard.tv.system.BootOpen.noteHomeKey(this) }
            com.aiotvlauncher.ui.shell.AppNav.goHome()
        }
        handleDebugExtras(intent)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_HOME
        ) {
            runCatching { app.orchard.tv.system.BootOpen.noteHomeKey(this) }
            com.aiotvlauncher.ui.shell.AppNav.goHome()
            return true
        }
        val hg = com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost
        if (hg != null && hg.handleHostKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val hg = com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost
        if (hg != null && hg.handleHostTouchEvent(ev)) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        val hg = com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost
        if (hg != null && hg.handleHostGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    @Deprecated("Forward SAF result to embedded Hongguo tab host")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost?.activityResult(requestCode, resultCode, data)
    }

    @Deprecated("Forward permission result to embedded Hongguo tab host")
    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost?.permissionsResult(requestCode, permissions, grantResults)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost?.trimMemory(level)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        com.hongguotv.nativeapp.HongguoEmbeddedBridge.activeHost?.configurationChanged(newConfig)
    }

    /**
     * 排障入口，只在带 extra 启动时生效：
     * ```
     * adb shell am start -n com.aiotvlauncher/.MainActivity --es selftest Anichi --es q boruto
     * adb shell am start -n com.aiotvlauncher/.MainActivity --es goto "扩展插件"
     * adb shell am start -n com.aiotvlauncher/.MainActivity --es goto "影视源" --es modal subscribe
     * adb shell am start -S -n com.aiotvlauncher/.MainActivity --es tab "影视"
     * adb shell am start -S -n com.aiotvlauncher/.MainActivity --es diag tvbox
     * adb logcat -s TvBoxDiag
     * adb pull /sdcard/Android/data/com.aiotvlauncher/files/tvbox_diagnostics.txt
     * ```
     * 用来在不依赖遥控器坐标的情况下验证设置子页、弹窗焦点与返回行为；
     * `--es diag tvbox` 导出 TVBox 运行时诊断（上下文 / 配置 / 宿主 API / XHR / 解密）。
     */
    private fun handleDebugExtras(intent: android.content.Intent?) {
        // 代理相关必须在自检/任何请求之前定好：自检是异步启动的，
        // 放到函数中段会出现「先发请求、后收到开关」的竞态。
        // 排障对照：--es noproxy true → 强制直连（连本机代理自动探测也停）。
        com.aiotvlauncher.data.net.NetProxy.forceDirect =
            intent?.getBooleanExtra("noproxy", false) == true
        if (com.aiotvlauncher.data.net.NetProxy.forceDirect) {
            com.aiotvlauncher.data.net.NetProxy.init(this)
        }
        val debugTag = intent?.getStringExtra("goto")
            ?: intent?.getStringExtra("modal")
            ?: intent?.getStringExtra("selftest")
        if (debugTag != null) com.aiotvlauncher.data.diag.LogFacade.i("UiProbe", "调试入口：$debugTag")
        intent?.getStringExtra("selftest")?.let { key ->
            val query = intent.getStringExtra("q") ?: "test"
            lifecycleScope.launch(Dispatchers.IO) {
                com.aiotvlauncher.data.ext.ExtSelfTest.run(this@MainActivity, key, query)
            }
        }
        // 网盘登录态/凭据/配置/连通性/目录列举/下载链路只读体检：--es pantest all
        intent?.getStringExtra("pantest")?.let {
            lifecycleScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(28_000)
                com.aiotvlauncher.data.tvbox.PanHealthCheck.run()
            }
        }
        // 网盘分享链接诊断：--es cloudprobe "https://pan.quark.cn/s/xxx"
        //   jar 是启动后才异步加载的，所以等一会儿再跑；结果全部写 logcat 的 CloudShare。
        // 只排障用，不进任何 UI。
        intent?.getStringExtra("cloudprobe")?.let { url ->
            lifecycleScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(28_000)
                com.aiotvlauncher.data.diag.LogFacade.i("CloudShare", "=== probe 开始 $url")
                com.aiotvlauncher.data.tvbox.CloudShareProbe.browse(url)
                val out = com.aiotvlauncher.data.tvbox.CloudShareResolver.resolve(url, "诊断")
                com.aiotvlauncher.data.diag.LogFacade.i(
                    "CloudShare",
                    "=== probe 结束 stream=${out.stream?.url} tag=${out.stream?.tag} reason=${out.reason}",
                )
                // 本地代理 URL 要真的能服务播放请求，否则拿到直链也黑屏。
                val local = out.stream?.url.orEmpty()
                if (local.startsWith("http://127.0.0.1:9978")) {
                    runCatching {
                        val resp = okhttp3.OkHttpClient.Builder()
                            .proxy(java.net.Proxy.NO_PROXY)
                            .build()
                            .newCall(okhttp3.Request.Builder().url(local).build()).execute()
                        resp.use {
                            com.aiotvlauncher.data.diag.LogFacade.i(
                                "CloudShare",
                                "=== 代理回环 code=${it.code} type=${it.header("Content-Type")} " +
                                    "len=${it.header("Content-Length")} head=" +
                                    it.body?.byteStream()?.read(ByteArray(16)),
                            )
                        }
                    }.onFailure {
                        com.aiotvlauncher.data.diag.LogFacade.w("CloudShare", "=== 代理回环失败：${it.message}")
                    }
                }
            }
        }
        // 站点体检：`--es spider "金牌"`，把目录 + 第一页跑一遍并打点，见 SpiderProbe。
        intent?.getStringExtra("spider")?.let { key ->
            lifecycleScope.launch(Dispatchers.IO) {
                com.aiotvlauncher.data.spider.SpiderProbe.run(this@MainActivity, key)
            }
        }
        // 脚本源（WeBox）自检：`--es webox test` 跑第一个，`--es webox all` 跑全部。
        // 电视上没有键盘、片源接入又是高级页面，用 extra 直接跑一遍扫描 + 端到端调用，
        // 结论只写日志（TAG WeboxProbe），不打扰界面。
        // 脚本出站代理：`--es weboxproxy "127.0.0.1:7890"`（`off` 清除）。
        // 电视上没有输入框，先用 extra 把代理写进 prefs，再跑 `--es webox all` 对比结果。
        intent?.getStringExtra("weboxproxy")?.let { v ->
            val value = if (v.equals("off", true) || v.isBlank()) "" else v.trim()
            com.aiotvlauncher.data.webox.WeboxStore.setProxy(value)
            com.aiotvlauncher.data.diag.LogFacade.i(
                "WeboxProbe",
                if (value.isBlank()) "脚本 HTTP 已改为直连" else "脚本 HTTP 代理：$value",
            )
        }
        intent?.getStringExtra("webox")?.let { mode ->            // `--es webox upload`：只把手机上传服务拉起来并打 URL，供 PC 侧 curl 验证
            // （电视上没有键盘，跑 UI 点按钮太绕）。
            if (mode.equals("upload", true)) {
                val u = com.aiotvlauncher.data.webox.WeboxUploadServer.start(this)
                com.aiotvlauncher.data.diag.LogFacade.i(
                    "WeboxProbe",
                    "上传服务：" + (u ?: ("启动失败：" + com.aiotvlauncher.data.webox.WeboxUploadServer.lastResult)),
                )
                return@let
            }
            // `--es webox restore`：清一次「已释放」标记再释放内置脚本。
            // 同名文件不覆盖，所以可反复执行；也能验证首次安装的释放逻辑。
            if (mode.equals("restore", true)) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val n = com.aiotvlauncher.data.webox.WeboxStore.restoreBundled()
                    com.aiotvlauncher.data.diag.LogFacade.i("WeboxProbe", "恢复内置脚本：当前共 $n 个")
                }
                return@let
            }
            lifecycleScope.launch(Dispatchers.IO) {
                // 命令行自检紧跟冷启动：WebView 首次初始化还没跑完，
                // QuickJsBridge 内部只等 6 秒，直接开跑会偶发「JS 引擎未就绪」。
                // UI 上点「测试」不会有这个时序问题，所以延迟只加在自检入口。
                delay(1200)
                val list = runCatching { com.aiotvlauncher.data.webox.WeboxStore.scan() }
                    .getOrElse { emptyList() }
                com.aiotvlauncher.data.diag.LogFacade.i(
                    "WeboxProbe",
                    "扫描 ${list.size} 个 · " + com.aiotvlauncher.data.webox.WeboxStore.dirLabel() + " · " +
                        list.joinToString { "${it.name}[${it.id}] v${it.version} ${if (it.ok) "ok" else it.error}" },
                )
                // `--es webox "search:关键词"`（可再配 --es weboxid 缩小到一个脚本源）：
                // 验证脚本源是否真的进了全局搜索的源表、search 目录存在、能返回影片。
                if (mode.startsWith("search:", true)) {
                    val q = mode.substringAfter(':').trim()
                    val sources = runCatching {
                        com.aiotvlauncher.data.providers.ProviderSearch.providers()
                    }.getOrDefault(emptyList())
                    val scripts = sources.filter { it.key.startsWith("webox:") }
                    com.aiotvlauncher.data.diag.LogFacade.i(
                        "WeboxProbe",
                        "搜索「$q」· 扩展源 ${sources.size} 个 · 其中脚本源 ${scripts.size} 个 · " +
                            "高级模式 ${com.aiotvlauncher.data.gate.HiddenGate.unlocked}",
                    )
                    val only = intent?.getStringExtra("weboxid")?.trim().orEmpty()
                    val targets = if (only.isBlank()) scripts else scripts.filter {
                        it.key.contains(only) || it.label.contains(only)
                    }
                    if (q.isNotEmpty()) for (p in targets) {
                        val cat = runCatching {
                            p.catalogs().firstOrNull { c -> c.type == "search" || c.id == "search" }
                        }.getOrNull()
                        val r = runCatching { cat?.let { p.entries(it, 1, q) }.orEmpty() }
                        com.aiotvlauncher.data.diag.LogFacade.i(
                            "WeboxProbe",
                            "搜索「$q」→ ${p.label}：目录 ${cat?.id ?: "无"} · " +
                                (r.getOrNull()?.size?.let { "$it 条：" + r.getOrNull()?.take(3)?.joinToString { e -> e.title } }
                                    ?: "失败 ${r.exceptionOrNull()?.message}"),
                        )
                    }
                    return@launch
                }
                val usable = list.filter { it.ok }
                if (usable.isEmpty()) {
                    com.aiotvlauncher.data.diag.LogFacade.w("WeboxProbe", "没有可用脚本")
                    return@launch
                }
                // `--es weboxid "黄果"`：只跑匹配的那一个，排查单个源不用等全量 3 分钟。
                val only = intent?.getStringExtra("weboxid")?.trim().orEmpty()
                val targets = when {
                    only.isNotEmpty() -> usable.filter { it.id.contains(only) || it.name.contains(only) }
                    mode.equals("all", true) -> usable
                    else -> usable.take(1)
                }
                var okCount = 0
                for (s in targets) {
                    val started = System.currentTimeMillis()
                    val r = runCatching { com.aiotvlauncher.data.webox.WeboxProvider(s).test() }
                        .getOrElse { Result.failure(it) }
                    val cost = System.currentTimeMillis() - started
                    val text = r.getOrNull() ?: "失败：${r.exceptionOrNull()?.message}"
                    if (r.isSuccess) okCount++
                    com.aiotvlauncher.data.diag.LogFacade.i(
                        "WeboxProbe",
                        "== ${s.name} [${s.id}] (${cost}ms) → $text",
                    )
                }
                com.aiotvlauncher.data.diag.LogFacade.i(
                    "WeboxProbe",
                    "=== 汇总：${okCount}/${targets.size} 可用 ===",
                )
            }
        }
        intent?.getStringExtra("goto")?.let { page ->
            // desktop 只是个好记的别名，真正的页面是「设置 → 桌面守护」
            com.aiotvlauncher.ui.shell.AppNav.goSettings(
                if (page == "desktop") "桌面守护" else page
            )
        }
        // 开机自启动实机验证入口：`--ez testboot true` 立即触发一次桌面「开机时打开」目标拉起
        if (intent?.getBooleanExtra("testboot", false) == true) {
            lifecycleScope.launch {
                delay(1_200)
                com.aiotvlauncher.feature.desktop.AerialHomeBridge.triggerBootTargetNow()
            }
        }
        // 直达某个 Tab：模拟器/无窗口环境下遥控器焦点很难驱动顶部胶囊，
        // 用 extra 直接切页验证各 Tab 首屏（只在带参启动时生效）。
        intent?.getStringExtra("tab")?.let { name ->
            com.aiotvlauncher.ui.shell.HomeTab.entries
                .firstOrNull { it.label == name || it.name.equals(name, ignoreCase = true) }
                ?.let { com.aiotvlauncher.ui.shell.AppNav.pendingTab = it }
        }
        // A站连通性自检：--es acfun test
        intent?.getStringExtra("acfun")?.let {
            lifecycleScope.launch(Dispatchers.IO) {
                val r = com.aiotvlauncher.data.acfun.AcFunApi.test()
                com.aiotvlauncher.data.diag.LogFacade.i(
                    "AcFunProbe",
                    r.getOrElse { "失败：${it.message}" },
                )
            }
        }
        // 系统栏档位直达：--es sysbars show | hide_status | immersive
        // 和设置页共用同一份持久化配置，方便无遥控器时验证平板的全屏效果。
        intent?.getStringExtra("sysbars")?.let { raw ->
            val target = when (raw.lowercase()) {
                "show", "system", "default" -> com.aiotvlauncher.data.prefs.SystemBarPrefs.Mode.SHOW
                "hide", "status", "hide_status" ->
                    com.aiotvlauncher.data.prefs.SystemBarPrefs.Mode.HIDE_STATUS
                "immersive", "full", "fullscreen" ->
                    com.aiotvlauncher.data.prefs.SystemBarPrefs.Mode.IMMERSIVE
                else -> null
            }
            if (target != null) com.aiotvlauncher.data.prefs.SystemBarPrefs.set(this, target)
        }
        when (intent?.getStringExtra("modal")) {
            "subscribe" -> com.aiotvlauncher.feature.media.SubscribeHub.open()
            "addsub" -> com.aiotvlauncher.feature.media.SubscribeHub.open(add = true)
        }
        // 代理回归验证：不用在设置页手工粘贴就能给扩展源挂代理。
        //   --es proxy 192.168.1.5:7890   （也接受 http://host:port）
        //   --es proxy off                （清空，复现「无代理 → 海报/播放地址都拿不到」）
        intent?.getStringExtra("proxy")?.let { raw ->
            val value = if (raw.equals("off", true) || raw.equals("none", true)) "" else raw
            com.aiotvlauncher.data.tmdb.Tmdb.saveProxy(this, value)
            com.aiotvlauncher.data.net.NetProxy.init(this)
        }
        // 门控回归验证：不用在「关于与赞助」里按秘籍就能切状态。
        //   --es gate lock   → 锁定（HGhub / 黄果 应同时从短剧页与设置页消失）
        //   --es gate unlock → 解锁（两者出现且可播）
        // 只改持久化开关；站源表的收起/补齐由 DramaHub.init 末尾的 onGateChanged 负责，
        // 所以验证时 force-stop 再启动更贴近真实升级路径。
        when (intent?.getStringExtra("gate")?.lowercase()) {
            "lock" -> com.aiotvlauncher.data.gate.HiddenGate.lock()
            "unlock" -> com.aiotvlauncher.data.gate.HiddenGate.applyUnlocked(true)
        }
        // 真机诊断：不依赖遥控器，导出上下文 / 配置 / API / XHR / 解密状态。
        intent?.getStringExtra("diag")?.let { which ->
            if (!which.equals("tvbox", true) && !which.equals("all", true)) return@let
            lifecycleScope.launch(Dispatchers.IO) {
                val report = runCatching {
                    com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeBindings
                        .diagnostics(this@MainActivity)
                }.getOrElse { "诊断生成失败：${it.stackTraceToString().take(900)}" }
                com.aiotvlauncher.data.diag.LogFacade.i("TvBoxDiag", "\n$report")
                runCatching { java.io.File(filesDir, "tvbox_diagnostics.txt").writeText(report) }
                // 外部私有目录可直接 adb pull，不需要 root / run-as
                runCatching {
                    getExternalFilesDir(null)?.let {
                        java.io.File(it, "tvbox_diagnostics.txt").writeText(report)
                    }
                }
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        "TVBox 诊断已生成（logcat: TvBoxDiag）",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }
}
