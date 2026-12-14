package com.aiotvlauncher.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.aiotvlauncher.MainActivity
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 桌面守护（无障碍服务 · 对齐 Aerial 2.26 防线）。
 *
 * ## 五路联动拦截厂商桌面（小米 PatchWall / 创维酷开 / 海信 VIDAA / TCL / 坚果 / 当贝等）
 * 1. **按键过滤（`canRequestFilterKeyEvents=true` / `capabilities=8`）**：
 *    在 `onKeyEvent` 直接拦截遥控器 `KEYCODE_HOME`，在固件拉起 `com.mitv.tvhome` 前就把 NextTV 拉回前台
 *    （长按 Home 仍打开任务中心 / 最近应用，兼容小米 `MiTVSystemUIService`）；非 Home 键直接返回 `false` 零干扰；
 * 2. **`ACTION_CLOSE_SYSTEM_DIALOGS(reason=homekey)` 广播兜底**：
 *    部分高版本小米/国产固件在按键过滤之前就消费了 Home 键并只发 `homekey` 广播，收到广播立即拉回；
 * 3. **窗口切换事件（`TYPE_WINDOW_STATE_CHANGED` + `flagDefault` + `0ms`）**：
 *    精准判断前台窗口包名/类名是否命中「固定厂商桌面名单」或「动态 HOME/COMMON_HOME/HOME.CC 查询」；
 * 4. **`UsageStatsManager` 用量统计兜底（老小米 Android 6 / 海信 VIDAA / 极光桌面）**：
 *    针对不向无障碍发送窗口事件的隐藏式原厂桌面，在后台线程每秒检查最新 `MOVE_TO_FOREGROUND` 事件
 *    （内置小米未来时间桶 `Long.MAX_VALUE` 兼容修复），命中即拉回；
 * 5. **任务中心「清空全部」外部关窗兜底（同步 Aerial 2.26 `#1946`）**：
 *    Android 6 小米电视任务中心清空会直接销毁 `MainActivity` 而不杀进程，PatchWall 露出且无窗口事件；
 *    `MainActivity.onDestroy` 通知守护等待 800ms，只要期间无真实第三方应用切到前台就主动拉回 NextTV。
 *
 * ## 隐私边界
 * - `canRetrieveWindowContent="false"`：绝不读取屏幕文本、密码或通知内容；
 * - 400ms 防抖 + 30 秒内连切超 5 次自停 60 秒，避免与异常固件互抢黑屏。
 */
class HomeGuardService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var usageThread: HandlerThread? = null
    private var usageHandler: Handler? = null

    private var launcherPackages: Set<String> = emptySet()
    private var lastLaunchAt = 0L
    private var burstCount = 0
    private var burstStartedAt = 0L
    private var suspendedUntil = 0L
    private var lastPkg: String = ""
    @Volatile private var lastWindowPkg: String = ""

    @Volatile private var screenOff = false
    private var ownHomeBroadcastAt = 0L
    private var homeHeld = false
    private var lastUsageTakenAt = 0L
    private var usagePolling = false

    private var receiversRegistered = false

    private val homeLongPress = Runnable {
        homeHeld = true
        Log.i(TAG, "长按 Home 键 → 打开最近任务中心")
        openRecents()
    }

    private val homeKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            @Suppress("DEPRECATION")
            if (intent?.action != Intent.ACTION_CLOSE_SYSTEM_DIALOGS) return
            val reason = intent.getStringExtra("reason") ?: return
            if (reason != "homekey") return
            // 忽略本服务自己发出的关面板广播
            if (SystemClock.uptimeMillis() - ownHomeBroadcastAt < 600L) return
            stockLauncherAllowedUntil = 0L
            Log.i(TAG, "收到系统 homekey 广播 → 拉回 NextTV")
            triggerPull("homekey广播", force = true)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOff = true
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOff = false
                    // 唤醒后延迟复查：部分电视待机期间会静默把原厂桌面顶回前台
                    scheduleUsageRecheck(350L)
                    scheduleUsageRecheck(1_500L)
                    restartUsagePollingIfNeeded()
                }
            }
        }
    }

    private val usagePollTask: Runnable = object : Runnable {
        override fun run() {
            if (!isRunning || !shouldPollUsageStats()) {
                usagePolling = false
                return
            }
            if (!screenOff) {
                queryFrontAndTakeOver("UsageStats轮询")
            }
            usageHandler?.postDelayed(this, USAGE_POLL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true

        // 显式确保 FLAG_REQUEST_FILTER_KEY_EVENTS 与 flagDefault 生效（capabilities=8）
        runCatching {
            val info = serviceInfo
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                info.notificationTimeout = 0L
                info.flags = info.flags or
                    AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                serviceInfo = info
            }
        }.onFailure { Log.w(TAG, "更新 serviceInfo 失败：${it.message}") }

        launcherPackages = queryHomePackages()
        screenOff = runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive == false
        }.getOrDefault(false)

        registerGuardReceivers()
        Log.i(TAG, "桌面守护已连接(capabilities=keyFilter+window)，动态桌面=$launcherPackages")

        // 启动 ADB 守护与后台防杀复活三件套（通知监听 + 同步框架）
        Thread({
            GuardRevival.ensureRevivalReady(applicationContext)
        }, "guard-revival-init").apply {
            isDaemon = true
            start()
        }

        // 启动老小米 / 海信 / 极光等无窗口事件固件的 UsageStats 前台兜底
        restartUsagePollingIfNeeded()
        scheduleUsageRecheck(400L)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ev = event ?: return false
        if (ev.keyCode != KeyEvent.KEYCODE_HOME) return false

        return when (ev.action) {
            KeyEvent.ACTION_DOWN -> {
                if (ev.repeatCount == 0) {
                    homeHeld = false
                    handler.removeCallbacks(homeLongPress)
                    handler.postDelayed(homeLongPress, HOME_LONG_PRESS_MS)
                }
                true
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(homeLongPress)
                if (!homeHeld) {
                    stockLauncherAllowedUntil = 0L
                    Log.i(TAG, "拦截到遥控器 KEYCODE_HOME → 拉回 NextTV")
                    triggerPull("KEYCODE_HOME", force = true)
                    closeVendorPanelsIfNeeded()
                }
                homeHeld = false
                true
            }
            else -> true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return

        val pkg = e.packageName?.toString().orEmpty()
        if (pkg.isNotBlank() && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastWindowPkg = pkg
        }
        if (pkg.isBlank() || pkg == packageName) return
        val cls = e.className?.toString().orEmpty()
        if (!isVendorLauncher(pkg, cls)) return

        if (pkg != lastPkg) {
            lastPkg = pkg
            Log.i(TAG, "原厂桌面弹出：$pkg / ${cls.ifBlank { "?" }} → 拉回 NextTV")
        }
        triggerPull("窗口切换:$pkg", force = false)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        isRunning = false
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        usageHandler?.removeCallbacksAndMessages(null)
        usagePolling = false
        runCatching { usageThread?.quitSafely() }
        usageThread = null
        usageHandler = null
        if (receiversRegistered) {
            runCatching { unregisterReceiver(homeKeyReceiver) }
            runCatching { unregisterReceiver(screenReceiver) }
            receiversRegistered = false
        }
        super.onDestroy()
    }

    private fun registerGuardReceivers() {
        if (receiversRegistered) return
        receiversRegistered = true
        runCatching {
            @Suppress("DEPRECATION")
            ContextCompat.registerReceiver(
                this,
                homeKeyReceiver,
                IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { Log.w(TAG, "注册 homekey 广播失败：${it.message}") }
        runCatching {
            val sf = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(this, screenReceiver, sf, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { Log.w(TAG, "注册亮灭屏广播失败：${it.message}") }
    }

    private fun shouldPollUsageStats(): Boolean {
        if (!GuardRevival.hasUsageStats(this)) return false
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.M) return true
        if (launcherPackages.isEmpty()) launcherPackages = queryHomePackages()
        return INVISIBLE_LAUNCHERS.any { it in launcherPackages || isPackageInstalled(it) }
    }

    private fun restartUsagePollingIfNeeded() {
        if (!shouldPollUsageStats()) return
        ensureUsageWorker()
        if (!usagePolling) {
            usagePolling = true
            usageHandler?.removeCallbacks(usagePollTask)
            usageHandler?.postDelayed(usagePollTask, USAGE_POLL_MS)
            Log.i(TAG, "已开启 UsageStats 前台兜底监测（兼容老小米/海信等隐藏桌面）")
        }
    }

    private fun scheduleUsageRecheck(delayMs: Long) {
        if (!GuardRevival.hasUsageStats(this)) return
        ensureUsageWorker()
        usageHandler?.postDelayed({
            if (isRunning && !screenOff) queryFrontAndTakeOver("唤醒复查")
        }, delayMs)
    }

    private fun ensureUsageWorker() {
        if (usageHandler != null) return
        val ht = HandlerThread("NextTvGuardUsage").apply { start() }
        usageThread = ht
        usageHandler = Handler(ht.looper)
    }

    /**
     * 后台线程读取最新前台 Activity（兼容小米未来时间桶：endTime 传 Long.MAX_VALUE，再丢弃超过 now+5s 的异常时间戳）。
     */
    private fun queryFrontAndTakeOver(reason: String) {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val now = System.currentTimeMillis()
        val begin = (now - USAGE_LOOKBACK_MS).coerceAtLeast(0L)
        val events = runCatching {
            val wide = usm.queryEvents(begin, Long.MAX_VALUE)
            if (wide != null && wide.hasNextEvent()) wide else usm.queryEvents(begin, now)
        }.getOrNull() ?: return

        var frontPkg = ""
        var frontCls = ""
        var frontAt = 0L
        val maxAt = now + 5_000L
        val ev = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val t = ev.timeStamp
            if (t > maxAt) continue
            @Suppress("DEPRECATION")
            val isResumed = ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED)
            if (isResumed && t >= frontAt && !ev.packageName.isNullOrBlank()) {
                frontPkg = ev.packageName
                frontCls = ev.className.orEmpty()
                frontAt = t
            }
        }
        if (frontPkg.isBlank() || frontPkg == packageName || frontAt <= lastUsageTakenAt) return
        if (!isVendorLauncher(frontPkg, frontCls)) return

        lastUsageTakenAt = frontAt
        handler.post {
            if (isRunning && !screenOff) {
                Log.i(TAG, "$reason 检出原厂桌面：$frontPkg / ${frontCls.ifBlank { "?" }} → 拉回 NextTV")
                triggerPull("$reason:$frontPkg", force = false)
            }
        }
    }

    private fun triggerPull(reason: String, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force) {
            if (now < stockLauncherAllowedUntil) return
            if (now < suspendedUntil) return
            if (now - lastLaunchAt < 350L) return
            if (now - burstStartedAt > 30_000L) {
                burstStartedAt = now
                burstCount = 0
            }
            burstCount++
            if (burstCount > 5) {
                suspendedUntil = now + 60_000L
                Log.w(TAG, "切换过于频繁（${burstCount} 次/30s · $reason），暂停自动拉回 60 秒")
                return
            }
        } else {
            // 用户主动按 Home 键直接解除连切熔断并立刻拉回
            suspendedUntil = 0L
            burstCount = 0
            if (now - lastLaunchAt < 250L) return
        }
        lastLaunchAt = now
        pullToFront()
    }

    internal fun isVendorLauncher(pkg: String, cls: String): Boolean {
        if (pkg.isBlank() || pkg == packageName) return false
        if (launcherPackages.isEmpty()) launcherPackages = queryHomePackages()
        return matchesVendorLauncher(pkg, cls, packageName, launcherPackages)
    }

    /** 立即把自家桌面拉到前台（零延迟；兼容坚果 Android 13+ 隐藏标准任务层，同步 Aerial 2.26 #1924）。 */
    private fun pullToFront() {
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= 33 && isPackageInstalled("com.jmgo.launcher")) {
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(packageName)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
            } else {
                Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
            }
            startActivity(intent)
        }.onFailure { Log.w(TAG, "切回桌面失败：${it.message}") }
    }

    /** 关闭小米设置浮层（Android < 12 且存在小米设置应用时发送，避免把当贝等其他固件杀进程）。 */
    private fun closeVendorPanelsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (!isPackageInstalled("com.xiaomi.mitv.settings")) return
        ownHomeBroadcastAt = SystemClock.uptimeMillis()
        @Suppress("DEPRECATION")
        runCatching {
            sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).putExtra("reason", "homekey"))
        }
    }

    private fun openRecents() {
        // 小米电视的任务中心是系统浮层服务，优先直调
        val xiaomi = ComponentName("com.xiaomi.mitv.systemui", "com.xiaomi.mitv.systemui.MiTVSystemUIService")
        val handled = runCatching {
            val info = packageManager.getServiceInfo(xiaomi, 0)
            if (info.enabled && info.exported) {
                startService(Intent().setComponent(xiaomi).putExtra("recent_control", 2)) != null
            } else false
        }.getOrDefault(false)
        if (!handled) {
            runCatching { performGlobalAction(GLOBAL_ACTION_RECENTS) }
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun queryHomePackages(): Set<String> = runCatching {
        val out = LinkedHashSet<String>()
        val categories = listOf(
            Intent.CATEGORY_HOME,
            "android.intent.category.COMMON_HOME",
            "android.intent.category.HOME.CC",
        )
        for (cat in categories) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(cat)
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .filter { !isSetupHome(it) }
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it != packageName }
                .forEach { out.add(it) }
        }
        out
    }.getOrDefault(emptySet())

    companion object {
        private const val TAG = "HomeGuard"
        private const val HOME_LONG_PRESS_MS = 600L
        private const val HOME_REMOVED_MS = 800L
        private const val USAGE_POLL_MS = 1_000L
        private const val USAGE_LOOKBACK_MS = 8_000L

        val COMPONENT = "com.aiotvlauncher.service.HomeGuardService"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var hostResumed: Boolean = false

        @Volatile
        private var instance: HomeGuardService? = null

        /** 用户主动打开厂商桌面内的入口（如小米儿童桌面 / 信号源壳）时临时放行截止时间戳（同步 Aerial v2.27 #1918）。 */
        @Volatile
        internal var stockLauncherAllowedUntil: Long = 0L

        fun allowStockLauncherTemporarily(durationMs: Long = 30_000L) {
            stockLauncherAllowedUntil = System.currentTimeMillis() + durationMs.coerceAtLeast(0L)
        }

        /** 固件升级/初始化向导临时注册为高优先级 Home 时不视为原厂桌面（同步 Aerial v2.27 #1916 #1917）。 */
        internal fun isSetupHome(ri: android.content.pm.ResolveInfo): Boolean =
            isSetupHome(
                priority = ri.priority,
                packageName = ri.activityInfo?.packageName.orEmpty(),
                activityName = ri.activityInfo?.name.orEmpty(),
            )

        internal fun isSetupHome(priority: Int, packageName: String, activityName: String): Boolean =
            priority > 0 && Regex("setup|provision", RegexOption.IGNORE_CASE)
                .containsMatchIn("$packageName/$activityName")

        /** 任务中心包名：清空主桌面任务时它们往往是最后一个无障碍窗口。 */
        val TASK_CENTRE_PACKAGES: Set<String> = setOf(
            "com.xiaomi.mitv.systemui",
            "com.android.systemui",
        )

        fun onHostResumed() {
            hostResumed = true
        }

        fun onHostPaused() {
            hostResumed = false
        }

        /**
         * 主桌面 Activity 被外部关闭（例如 Android 6 小米电视任务中心「清空全部」移除任务但不杀进程，
         * PatchWall 露出且无窗口切换事件、未授 UsageStats 时守护无从知晓 — 同步 Aerial 2.26 #1946）。
         * 等待 800ms：若期间 NextTV 未回到前台、未熄屏、且无真实第三方应用切到前台，则主动拉回 NextTV。
         */
        fun onHostHomeRemoved() {
            val s = instance ?: return
            val before = s.lastWindowPkg
            s.handler.postDelayed({
                if (hostResumed || s.screenOff) return@postDelayed
                val now = s.lastWindowPkg
                if (!shouldPullAfterHomeRemoved(
                        beforePkg = before,
                        nowPkg = now,
                        selfPkg = s.packageName,
                        dynamicHomes = s.launcherPackages,
                    )
                ) return@postDelayed
                Log.i(TAG, "主桌面被外部任务中心清空(窗口=${now.ifBlank { "无" }}) → 拉回 NextTV")
                s.triggerPull("任务中心清空主桌面", force = true)
            }, HOME_REMOVED_MS)
        }

        /** 已知不向无障碍发送窗口事件的厂商桌面（需启用 UsageStats 轮询兜底）。 */
        val INVISIBLE_LAUNCHERS: Set<String> = setOf(
            "com.mitv.tvhome",          // 小米 PatchWall（老 Android 6 / 部分 Android 9）
            "com.jamdeo.tv.vod",        // 海信 VIDAA 聚好看
            "com.ktcp.launcher",        // 腾讯极光盒子桌面
        )

        /** 厂商私有桌面包名（固定名单，叠加动态 HOME/COMMON_HOME/HOME.CC 查询）。 */
        val SYSTEM_LAUNCHERS: Set<String> = setOf(
            "com.mitv.tvhome",            // 小米电视 PatchWall 桌面
            "com.jamdeo.tv.vod",          // 海信 VIDAA 桌面
            "com.hisense.tv.launcher",    // 海信经典桌面
            "com.ktcp.launcher",          // 腾讯极光桌面
            "com.tianci.movieplatform",   // 创维酷开影视大厅
            "com.tianci.system",          // 创维系统壳
            "com.coocaa.aigc.home",       // 创维新版 AIGC 桌面
            "com.skyworth.officehomepage",// 创维办公首页
            "com.tcl.cyberui",            // TCL 桌面
            "com.tcl.launcher",           // TCL 经典桌面
            "com.letv.tvos.launcher",     // 乐视桌面
            "com.jmgo.launcher",          // 坚果桌面
        )

        /** 原厂首页重点 Activity 全名。 */
        val LAUNCHER_ACTIVITIES: Set<String> = setOf(
            "com.mitv.tvhome.MainActivity",
            "com.mitv.tvhome.BootActivity",
            "com.coocaa.homepage.vast.HomePageActivity",
            "com.ccos.cooui.movieplatform.MainActivity",
            "com.tianci.launcher.ShellLauncher",
            "com.coocaa.aigc.home.home.rootpage.HomeActivity",
            "com.skyworth.officehomepage.view.HomepageActivity",
        )

        fun component(): ComponentName =
            ComponentName("com.aiotvlauncher.oss", COMPONENT)

        /** 纯函数判定（供单测核验小米/创维/海信/自定义包名逻辑）。 */
        internal fun matchesVendorLauncher(
            pkg: String,
            cls: String,
            selfPkg: String,
            dynamicHomes: Set<String>,
        ): Boolean {
            if (pkg.isBlank() || pkg == selfPkg) return false
            if (pkg in SYSTEM_LAUNCHERS) return true
            if (cls.isNotBlank() && cls in LAUNCHER_ACTIVITIES) return true
            return pkg in dynamicHomes
        }

        /**
         * 纯函数判定：主桌面被外部关闭 800ms 后是否需要把 NextTV 拉回前台。
         * 只有期间确实有真实第三方应用切到前台（窗口变化且既非自身、非厂商桌面、非任务中心）才放弃拉回。
         */
        internal fun shouldPullAfterHomeRemoved(
            beforePkg: String,
            nowPkg: String,
            selfPkg: String,
            dynamicHomes: Set<String>,
        ): Boolean {
            val thirdPartyCameUp = nowPkg != beforePkg &&
                nowPkg.isNotBlank() &&
                nowPkg != selfPkg &&
                !matchesVendorLauncher(nowPkg, "", selfPkg, dynamicHomes) &&
                nowPkg !in TASK_CENTRE_PACKAGES
            return !thirdPartyCameUp
        }
    }
}
