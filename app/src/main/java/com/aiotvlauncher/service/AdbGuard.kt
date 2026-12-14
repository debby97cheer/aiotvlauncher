package com.aiotvlauncher.service

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * ADB 守护：把调试通道「按着不让关」。
 *
 * 为什么需要：电视盒子装好后往往只靠 adb 远程维护（尤其创维这类固件把开发者
 * 选项藏得很深），但固件升级、恢复出厂、或者家里小孩乱点都可能把
 * `adb_enabled` / `adb_wifi_enabled` 置回 0，之后就再也连不上了。
 *
 * ## 工作方式（两层保险）
 * 1. **ContentObserver**：监听 `Settings.Global` 里这两个键，一旦被改成 0 立刻写回 1；
 * 2. **定时兜底**：每 60 秒查一次（有些固件改值不发通知，观察者收不到）。
 *
 * ## 权限现实（很重要）
 * 写 `Settings.Global` 需要 `WRITE_SECURE_SETTINGS`，这是系统级权限，
 * 普通安装**拿不到**。所以：
 * - 拿到权限：真正能纠偏，日志显示「已纠偏」；
 * - 没拿到权限：降级成「只读监测」，只记录当前值，不反复抛异常、不影响其它功能。
 *
 * 授予方式（一次性，重启后仍有效）：
 * ```
 * adb shell pm grant com.aiotvlauncher android.permission.WRITE_SECURE_SETTINGS
 * ```
 *
 * ## 与桌面守护的关系
 * 两者互不依赖：HomeGuardService 连上时会顺手把本守护拉起（见 onServiceConnected），
 * 但本守护自己也做了幂等启动，App 启动时（AiTvApplication）也会调一次，
 * 因此**即使无障碍服务没启用，ADB 守护照常工作**。
 */
object AdbGuard {

    private const val TAG = "AdbGuard"

    /** Settings.Global 里这两个键是 @hide，SDK 没有公开常量，只能写字面量。 */
    private const val KEY_ADB = "adb_enabled"
    private const val KEY_ADB_WIFI = "adb_wifi_enabled"

    /** 定时兜底检查间隔：太频繁浪费电，太慢又可能被固件改掉很久才发现。 */
    private const val CHECK_INTERVAL_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchJob: Job? = null
    private var observer: ContentObserver? = null

    @Volatile private var started = false

    /** 供设置页显示：当前状态一句话（null 表示还没跑过）。 */
    var status by mutableStateOf<String?>(null)
        private set

    /**
     * 启动守护。幂等：重复调用不会有额外开销。
     *
     * @return 是否真正具备写权限（false 表示只读监测）
     */
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        if (started) return hasWritePermission(app)
        started = true
        appContext = app

        val writable = hasWritePermission(app)
        // 先纠偏一次，不用等第一次定时
        enforce(app, writable, reason = "启动检查")

        // 1) 内容观察者：被改成 0 立刻切到 IO 线程写回，绝不在主线程同步做 SettingsProvider Binder IPC
        runCatching {
            val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    scope.launch {
                        runCatching { enforce(app, writable, reason = "监听到变更") }
                    }
                }
            }
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(KEY_ADB), false, o,
            )
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(KEY_ADB_WIFI), false, o,
            )
            observer = o
        }.onFailure { Log.w(TAG, "注册观察者失败：${it.message}") }

        // 2) 定时兜底
        watchJob = scope.launch {
            while (isActive) {
                delay(CHECK_INTERVAL_MS)
                enforce(app, writable, reason = "定时检查")
            }
        }

        Log.i(
            TAG,
            if (writable) "ADB 守护已启动（可写，发现被关会写回 1）"
            else "ADB 守护已启动（只读监测：未授予 WRITE_SECURE_SETTINGS）",
        )
        return writable
    }

    @Volatile private var appContext: Context? = null

    fun stop() {
        started = false
        watchJob?.cancel(); watchJob = null
        observer?.let { o ->
            appContext?.let { ctx -> runCatching { ctx.contentResolver.unregisterContentObserver(o) } }
        }
        observer = null
    }

    fun hasWritePermission(context: Context): Boolean = runCatching {
        // ContextCompat 内部按版本分流（API<23 走 PackageManager.checkPermission）：
        // 直接调 context.checkSelfPermission 在 API 21/22 上不存在（lint NewApi）。
        androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            "android.permission.WRITE_SECURE_SETTINGS",
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** 读一次当前值（不需要权限），给设置页展示用。 */
    fun snapshot(context: Context): Pair<Boolean, Boolean> {
        val cr = context.contentResolver
        val adb = runCatching { Settings.Global.getInt(cr, KEY_ADB, 0) == 1 }.getOrDefault(false)
        val wifi = runCatching { Settings.Global.getInt(cr, KEY_ADB_WIFI, 0) == 1 }.getOrDefault(false)
        return adb to wifi
    }

    /**
     * 检查并纠偏一次。
     *
     * @param writable 是否持有写权限（只在启动时算一次，避免每次多一次权限查询）
     * @param reason 触发原因，仅用于日志
     */
    private fun enforce(context: Context, writable: Boolean, reason: String) {
        val cr = context.contentResolver
        val adb = readFlag(cr, KEY_ADB)
        val wifi = readFlag(cr, KEY_ADB_WIFI)

        if (!writable) {
            status = describe(adb, wifi) + "（只读：需 adb 授予 WRITE_SECURE_SETTINGS）"
            return
        }

        // 关键：明确读到 0 = 调试通道真的被关了，必须**立即**写回 1，
        // 绝不能被节流挡住（那正是守护存在意义）。
        // 只有「读不到」(-1，某些系统版本对普通应用隐藏该键)才用节流兜底写，
        // 避免每 60 秒无脑写一次刷日志、反复触发全局 settings 观察者。
        var corrected = false
        if (adb == 0 || (adb < 0 && shouldWrite(KEY_ADB))) {
            writeGlobal(context, KEY_ADB, "adb_enabled", reason)
            corrected = true
        }
        if (wifi == 0 || (wifi < 0 && shouldWrite(KEY_ADB_WIFI))) {
            writeGlobal(context, KEY_ADB_WIFI, "adb_wifi_enabled", reason)
            corrected = true
        }
        status = if (adb == 1 && wifi == 1) describe(adb, wifi) + "（已守护）"
                 else describe(adb, wifi) + if (corrected) "（已纠偏）" else "（已守护）"
    }

    /**
     * 读一个布尔型 global 键。
     * @return 1=开，0=明确读到的关，-1=读不到（键对普通应用不可见）
     */
    private fun readFlag(cr: android.content.ContentResolver, key: String): Int = runCatching {
        Settings.Global.getString(cr, key)?.trim()?.toIntOrNull() ?: -1
    }.getOrDefault(-1)

    private fun describe(adb: Int, wifi: Int): String {
        fun one(v: Int, name: String) = when (v) {
            1 -> "$name=开"
            0 -> "$name=关"
            else -> "$name=未知"
        }
        return one(adb, "adb") + " · " + one(wifi, "adb_wifi")
    }

    /** 同一个键最多 5 分钟写一次，避免「读不到」时每轮都写。 */
    private val lastWrite = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun shouldWrite(key: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastWrite[key] ?: 0L
        if (now - prev < 5 * 60_000L) return false
        lastWrite[key] = now
        return true
    }

    private fun writeGlobal(context: Context, key: String, label: String, reason: String) {
        runCatching { Settings.Global.putInt(context.contentResolver, key, 1) }
            .onSuccess { Log.w(TAG, "$reason：$label 非开启状态，已写回 1") }
            .onFailure { Log.w(TAG, "$reason：写 $label 失败（${it.javaClass.simpleName}）") }
    }
}
