package com.aiotvlauncher.feature.desktop

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewmodel.compose.viewModel
import app.orchard.tv.HomeViewModel
import app.orchard.tv.ui.home.HomeScreen
import app.orchard.tv.ui.theme.LocalReducedMotion
import app.orchard.tv.ui.theme.canvasDensity

/**
 * 应用 Tab = 上游 Aerial 的桌面本体（不是仿写）。
 *
 * 这里做的事只有一件：把 `app.orchard.tv.ui.home.HomeScreen` 需要的运行时环境铺好 ——
 * ViewModel、Aerial 的 960×540 画布密度、减弱动效开关，以及四个回调
 * （启动应用 / 打开 Intent / 应用信息 / 卸载）。
 *
 * 上游 Home 自带：时钟、天气、状态胶囊、玻璃搁板、GridMetrics 滚动收拢、
 * LiquidGlass 折射、TileArt 位图烘焙、控制中心、壁纸与屏保、整理/文件夹/隐藏。
 * 我们不再维护第二套桌面逻辑。
 */
@Composable
fun AerialHomeHost(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // 上游 Home 依赖一批全局单例（Wallpapers / Weather / AerialSettings / TileArtFactory…），
    // 原本在它自己的 MainActivity.onCreate 里初始化。嵌进来必须先补这一步，否则首帧就崩。
    remember { app.orchard.tv.AerialHost.init(context) }
    val vm: HomeViewModel = viewModel()
    val bootScope = rememberCoroutineScope()
    val lastBootOpenAt = remember { java.util.concurrent.atomic.AtomicLong(-60_000L) }

    /**
     * 执行「桌面应用/输入源开机自启动」（对齐上游 Aerial MainActivity.openBootSource）：
     * - 优先读上游长按图标设置的 `AerialSettings.bootApp` / `AerialSettings.bootSource`；
     * - 兼容旧版 `BootTarget`（若曾通过旧设置页配过）；
     * - 通过 `BootOpen.due()` 保证每次开机 / 待机唤醒只拉起一次，按 Home 回到桌面不会循环重开。
     */
    fun openBootTarget(reason: String, force: Boolean = false) {
        val srcId = app.orchard.tv.settings.AerialSettings.bootSource
        val appPkg = app.orchard.tv.settings.AerialSettings.bootApp
        if (srcId == null && appPkg == null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastBootOpenAt.get() < 15_000L) return
        if (!force && !app.orchard.tv.system.BootOpen.due(context)) return
        lastBootOpenAt.set(now)

        bootScope.launch {
            val pm = context.packageManager
            val direct = appPkg?.let { pkg ->
                runCatching {
                    val launch = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
                    launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        ?.let {
                            val label = runCatching {
                                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                            }.getOrDefault(pkg)
                            label to it
                        }
                }.getOrNull()
            }
            val resolved = direct ?: withTimeoutOrNull(15_000L) {
                snapshotFlow {
                    when {
                        srcId != null -> vm.sources.firstOrNull { it.id == srcId }?.let { it.label to it.intent }
                        appPkg != null -> vm.entry(appPkg)?.let { it.label to it.launchIntent() }
                        else -> null
                    }
                }.filterNotNull().first()
            }
            if (resolved == null) {
                com.aiotvlauncher.data.diag.LogFacade.w("AerialBoot", "$reason: 未找到开机自启目标 ${srcId ?: appPkg}")
                return@launch
            }
            // 应用类自启在刚开机网络尚未就绪时最多等 8 秒，避免直播类 App 启动瞬间报断网（输入源无需网络）
            if (srcId == null && !force && app.orchard.tv.system.SystemProbe.network(context).kind == app.orchard.tv.system.NetKind.Offline) {
                withTimeoutOrNull(8_000L) {
                    while (app.orchard.tv.system.SystemProbe.network(context).kind == app.orchard.tv.system.NetKind.Offline) {
                        delay(500)
                    }
                }
            }
            app.orchard.tv.system.BootOpen.noteOpened(context)
            com.aiotvlauncher.data.diag.LogFacade.i("AerialBoot", "$reason: 正在拉起开机自启目标「${resolved.first}」")
            runCatching {
                context.startActivity(
                    resolved.second.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                )
            }.onFailure {
                com.aiotvlauncher.data.diag.LogFacade.w("AerialBoot", "拉起开机自启目标失败：${it.message}")
            }
        }
    }

    // 屏保的起停 + 开机自启动测试回调：外壳按键 → 重置计时；超时 → 起上游屏保；屏保中按键 → 只唤醒。
    DisposableEffect(vm) {
        AerialHomeBridge.attach(vm)
        AerialHomeBridge.registerBootRunner { openBootTarget("manual-test", force = true) }
        onDispose {
            AerialHomeBridge.registerBootRunner(null)
            AerialHomeBridge.detach(vm)
        }
    }

    // 冷启动开机 / 待机被杀冷唤醒时检查并执行桌面「开机时打开」设置
    LaunchedEffect(vm) {
        delay(450)
        if (vm.resumed && !vm.screenOff) {
            val bootDue = app.orchard.tv.system.BootOpen.due(context)
            val procAge = if (android.os.Build.VERSION.SDK_INT >= 24) {
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()).coerceAtLeast(0L)
            } else 0L
            if (bootDue || app.orchard.tv.system.BootOpen.dueAfterColdWake(context, procAge)) {
                openBootTarget("boot/cold-wake")
            }
        }
    }

    /**
     * 把 Activity 的生命周期告诉上游 HomeViewModel。
     *
     * 上游是在 `MainActivity.onResume/onPause` 里写 `vm.resumed` 的，我们把它当普通
     * Composable 渲染，没有那两行 —— 于是 `vm.resumed` 永远是 false。
     * 而 `filmFront = resumed || homeBounce` 是航拍影片播放的总开关
     * （见 HomeViewModel.kt:152、HomeScreen.kt:622 的 `filmMoves`）：
     * 少了这一步，壁纸选了「航拍」也只会停在一帧静止画面上，视频永远不动。
     */
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    vm.resumed = true
                    vm.homeBounce = false
                    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
                    vm.screenOff = pm?.isInteractive == false
                    if (vm.screenOff) {
                        AerialHomeBridge.pauseIdle()
                    } else {
                        AerialHomeBridge.resumeIdle()
                    }
                    // 回到前台补一次网络状态（已异步执行，不阻塞主线程）
                    vm.refreshNetwork()
                    // 回到桌面补查一次「应用是否装/卸过」（已异步查变更计数，不阻塞主线程）
                    vm.reloadIfPackagesChanged()
                }
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                    vm.resumed = false
                    AerialHomeBridge.pauseIdle()
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    vm.homeBounce = false
                    vm.screensaverVisible = false
                    AerialHomeBridge.pauseIdle()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        // 组合时如果 Activity 已经在前台，就没有 ON_RESUME 可等了，直接补上。
        if (lifecycleOwner.lifecycle.currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) {
            vm.resumed = true
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.resumed = false
        }
    }

    // 上游按 960×540 设计画布，再按面板实际密度缩放；不套这个，
    // 同一个 1080p 在 320dpi 与 240dpi 的电视上大小会不一样。
    val canvas = Density(
        density = canvasDensity(context.resources.displayMetrics),
        fontScale = LocalDensity.current.fontScale,
    )

    /**
     * 右上角状态胶囊（网络 / 音量 / 输入源）的**首次填充 + 实时跟随**。
     *
     * 上游是在自己的 `MainActivity` 里做这件事的：`onCreate` 调一次 `refreshSystem()`，
     * 再注册一个 `ConnectivityManager.NetworkCallback`（onAvailable/onLost/onCapabilitiesChanged
     * → `vm.refreshNetwork()`）。我们是把 `HomeScreen` 当普通 Composable 嵌进来的，那个
     * MainActivity 根本不存在，于是：
     *
     * - `network` 永远停在 `NetworkStatus()` 的默认值 —— 也就是 **Offline**，
     *   哪怕电视明明插着网线/Wi-Fi 正常，右上角也一直画成"Wi-Fi 关着"；
     * - 插拔网线、换 Wi-Fi 也不会变（没人刷新）。
     *
     * 这里把这两步补上。回调在主线程投递（`vm.network` 是 Compose 状态）。
     */
    DisposableEffect(vm) {
        val app = context.applicationContext
        vm.refreshSystem()

        val cm = app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val refreshNetTask = Runnable { vm.refreshNetwork() }
        fun scheduleNetworkRefresh() {
            // 电视唤醒时系统会瞬间连发十几次 onCapabilitiesChanged，合并去抖避免风暴
            handler.removeCallbacks(refreshNetTask)
            handler.postDelayed(refreshNetTask, 300L)
        }
        // 默认网络的回调：只要系统默认网络变了就重算（Wi-Fi ↔ 网线、断网、VPN 都覆盖）
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = scheduleNetworkRefresh()

            override fun onLost(network: android.net.Network) = scheduleNetworkRefresh()

            override fun onCapabilitiesChanged(
                network: android.net.Network,
                caps: android.net.NetworkCapabilities,
            ) = scheduleNetworkRefresh()
        }
        // registerDefaultNetworkCallback 是 API 24 才有的：minSdk 21 的老盒子上直接调
        // 会 NoSuchMethodError（lint 的 NewApi 也指这条）。老设备没有这个回调不影响使用
        // —— 桌面天气/时间本来就会按分钟自己刷新，只是不能"网络一恢复就立刻刷新"。
        val registered = if (android.os.Build.VERSION.SDK_INT >= 24) {
            runCatching { cm?.registerDefaultNetworkCallback(callback) }.isSuccess
        } else false

        onDispose {
            handler.removeCallbacksAndMessages(null)
            if (registered) runCatching { cm?.unregisterNetworkCallback(callback) }
        }
    }

    /**
     * 装/卸应用后即时刷新桌面宫格。
     *
     * 上游是在自己的 MainActivity 里注册 `packageReceiver` + `vm.reloadIfPackagesChanged()`
     * 两件套；我们把 HomeScreen 当普通 Composable 嵌进来，这两件事都不存在，导致
     * **新装的应用要等重启或手动触发才出现**（用户反馈）。
     *
     * - 常驻广播：桌面可见期间装了/卸了应用，立刻 `reload()`；
     * - 组合时补一次 `reloadIfPackagesChanged()`：从别的 Tab 切回「应用」时，Composable
     *   重建但 ViewModel 还在（列表是旧的），靠这一步补齐。
     *
     * 注册必须带导出标志：targetSdk 34 在 Android 13+ 动态注册非系统广播时缺标志会直接抛
     * SecurityException；旧代码用 runCatching 吞掉了异常，等于广播从未注册成功。
     */
    DisposableEffect(vm, context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                vm.reload()
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
            addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
            addAction(android.content.Intent.ACTION_PACKAGE_CHANGED)
            addAction(android.content.Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        // 受保护的系统广播，用 EXPORTED（与上游一致）；API 33 以下这个重载内部会退回老接口。
        val registered = androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        ) != null
        if (registered) {
            // 组合时补一次：切回「应用」Tab 时 ViewModel 是旧的，需要按变化计数补查。
            runCatching { vm.reloadIfPackagesChanged() }
        }
        onDispose { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }

    // 跟进上游 Aerial v2.21/v2.22：
    // 1) 待机灭屏不 pause Activity 时停播航拍壁纸，避免唤醒后 elapsedRealtime 漂移卡帧（#1789）；
    // 2) 外置扩展存储（adopted USB）挂载就绪后自动重载应用宫格（#1829）。
    DisposableEffect(vm, context) {
        val wakeHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.content.Intent.ACTION_SCREEN_OFF -> {
                        vm.screenOff = true
                        vm.screensaverVisible = false
                        AerialHomeBridge.pauseIdle()
                        // 落盘息屏标记，确保亮屏唤醒（哪怕待机被系统杀进程）能重新触发开机自启应用
                        runCatching { app.orchard.tv.system.BootOpen.noteScreenOff(context) }
                    }
                    android.content.Intent.ACTION_SCREEN_ON -> {
                        vm.screenOff = false
                        if (vm.resumed) AerialHomeBridge.resumeIdle()
                        wakeHandler.removeCallbacksAndMessages(null)
                        wakeHandler.postDelayed({
                            if (vm.resumed && !vm.screenOff) openBootTarget("screen-on")
                        }, 1_500L)
                    }
                }
            }
        }
        val extAppsReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                vm.reload()
            }
        }
        val screenReg = androidx.core.content.ContextCompat.registerReceiver(
            context,
            screenReceiver,
            android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON).apply {
                addAction(android.content.Intent.ACTION_SCREEN_OFF)
            },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        ) != null
        val extReg = androidx.core.content.ContextCompat.registerReceiver(
            context,
            extAppsReceiver,
            android.content.IntentFilter(android.content.Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE).apply {
                addAction(android.content.Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
            },
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        ) != null
        onDispose {
            wakeHandler.removeCallbacksAndMessages(null)
            if (screenReg) runCatching { context.unregisterReceiver(screenReceiver) }
            if (extReg) runCatching { context.unregisterReceiver(extAppsReceiver) }
        }
    }

    Box(modifier.fillMaxSize()) {
        // 动效降级口径：
        // 1) 轻量特效（AerialSettings.lite）时一并关掉弹簧/惯性动画——
        //    磁贴的 scale/lean/push 三个 Animatable 每帧都要算，一屏几十个磁贴
        //    同时动画在弱电视上很吃 CPU，也是"卡"的一部分；
        // 2) 系统「动画时长缩放」被关掉时同样降级（上游 MainActivity 就是这个口径）。
        val effectsLite = app.orchard.tv.settings.AerialSettings.lite
        val systemAnimOff = android.provider.Settings.Global.getFloat(
            context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        CompositionLocalProvider(
            LocalReducedMotion provides (effectsLite || systemAnimOff),
            LocalDensity provides canvas,
        ) {
            HomeScreen(
                vm = vm,
                onLaunch = { app, _ ->
                    // 同步上游 Aerial v2.27 (#1918)：小米儿童桌面 / 信号源壳通过厂商桌面包启动时临时放行守护，避免 0.2s 被误拉回
                    if (app.shortcut != null || app.source != null) {
                        com.aiotvlauncher.service.HomeGuardService.allowStockLauncherTemporarily()
                    }
                    runCatching {
                        context.startActivity(
                            app.launchIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                onOpen = { intent ->
                    runCatching { context.startActivity(intent) }
                },
                onAppInfo = { pkg ->
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                onUninstall = { pkg ->
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_DELETE, Uri.fromParts("package", pkg, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                // 磁贴第一排按 Back：上游的行为是起屏保（航拍影片/照片）。接上。
                onStartScreensaver = { AerialHomeBridge.startSaverNow() },
            )
            // 应用页时钟模块旁的桌面音乐与继续观看模块（完全透明 + 随应用滚动与时钟同步隐藏）
            DesktopMusicWidget(vm = vm)
            DesktopContinueWidget(vm = vm)
        }
    }
}
