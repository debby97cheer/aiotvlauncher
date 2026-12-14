package com.aiotvlauncher.service

import android.Manifest
import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.AppOpsManager
import android.app.Service
import android.content.AbstractThreadedSyncAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SyncResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 桌面守护后台防杀复活与自愈核心（对齐 Aerial 2.25 方案）。
 *
 * 为什么需要三件套：
 * - 小米等电视待机时会 force-stop 第三方应用，Android 会顺手把被强杀应用的无障碍服务从
 *   `enabled_accessibility_services` 中摘除；
 * - 通知监听服务（[RevivalListener]）被强杀后系统仍保留授权并自动重绑，重绑即自动拉活进程、
 *   利用 `WRITE_SECURE_SETTINGS` 写回无障碍开关；
 * - 低内存（`ro.config.low_ram=true`）小米电视上 Android 9 拒绝绑定通知监听，
 *   此时由同步适配器（[RevivalSyncService] + [RevivalAccountService]）在系统改写 `settings`
 *   （例如摘除无障碍或关闭 ADB）后约 30 秒由 SyncManager 自动拉起进程并自愈。
 */
object GuardRevival {

    private const val TAG = "GuardRevival"
    private const val SETTINGS_AUTHORITY = "settings"
    private const val ENABLED_LISTENERS = "enabled_notification_listeners"
    private const val ACCOUNT_NAME = "NextTV"
    private const val REBIND_COOLDOWN_MS = 60_000L

    @Volatile
    private var lastRebindAt = Long.MIN_VALUE / 2

    fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        return runCatching {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            um?.isUserUnlocked ?: true
        }.getOrDefault(true)
    }

    fun hasSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /** 是否已授予 PACKAGE_USAGE_STATS（老小米 Android 6 / 海信 VIDAA 兜底前台探测所需）。 */
    fun hasUsageStats(context: Context): Boolean = runCatching {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val me = ComponentName(context.packageName, RevivalListener::class.java.name).flattenToString()
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, ENABLED_LISTENERS).orEmpty()
        }.getOrDefault("")
        return containsComponent(raw, me)
    }

    fun isSyncAccountReady(context: Context): Boolean {
        if (!isUserUnlocked(context)) return false
        return runCatching {
            val am = AccountManager.get(context)
            am.getAccountsByType(context.packageName).isNotEmpty()
        }.getOrDefault(false)
    }

    /** 若已授予 WRITE_SECURE_SETTINGS 且无障碍被系统摘除，则自动写回并打开无障碍总开关。 */
    fun ensureAccessibilityEnabled(context: Context): Boolean {
        if (!isUserUnlocked(context) || !hasSecureSettings(context)) return false
        val me = HomeGuardService.component().flattenToString()
        val resolver = context.contentResolver
        return runCatching {
            val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val added = !containsComponent(current, me)
            if (added) {
                val updated = appendComponent(current, me)
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                Log.i(TAG, "检测到桌面守护被系统关闭，已自动写回启用")
            }
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            added
        }.onFailure { Log.w(TAG, "写回无障碍服务失败：${it.message}") }.getOrDefault(false)
    }

    /** 无障碍已在列表里但系统卡死未绑定时，先摘除再延迟 500ms 写回触发系统重绑。 */
    fun rebindIfStalled(context: Context) {
        if (HomeGuardService.isRunning) return
        if (!isUserUnlocked(context) || !hasSecureSettings(context)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRebindAt < REBIND_COOLDOWN_MS) return
        val me = HomeGuardService.component().flattenToString()
        val resolver = context.contentResolver
        val current = runCatching {
            Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        }.getOrDefault("")
        if (!containsComponent(current, me)) {
            ensureAccessibilityEnabled(context)
            return
        }
        lastRebindAt = now
        val app = context.applicationContext
        runCatching {
            val without = removeComponent(current, me)
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without)
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching {
                    val fresh = Settings.Secure.getString(
                        app.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    ).orEmpty()
                    Settings.Secure.putString(
                        app.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        appendComponent(fresh, me),
                    )
                    Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                    Log.i(TAG, "已触发无障碍服务重绑")
                }
            }, 500L)
        }.onFailure { Log.w(TAG, "重绑无障碍失败：${it.message}") }
    }

    /** 若已授予 WRITE_SECURE_SETTINGS，自动把 RevivalListener 写入通知监听白名单（不碰通知内容）。 */
    fun ensureNotificationListenerEnabled(context: Context): Boolean {
        if (!isUserUnlocked(context) || !hasSecureSettings(context)) return false
        val me = ComponentName(context.packageName, RevivalListener::class.java.name).flattenToString()
        val resolver = context.contentResolver
        return runCatching {
            val current = Settings.Secure.getString(resolver, ENABLED_LISTENERS).orEmpty()
            if (containsComponent(current, me)) return true
            Settings.Secure.putString(resolver, ENABLED_LISTENERS, appendComponent(current, me))
            Log.i(TAG, "已自动启用后台复活通知监听 RevivalListener")
            true
        }.onFailure { Log.w(TAG, "自动启用通知监听失败：${it.message}") }.getOrDefault(false)
    }

    /** 注册本应用空账户并挂到 settings authority 自动同步，供低内存电视强杀后复活。 */
    fun ensureSyncRevival(context: Context): Boolean {
        if (!isUserUnlocked(context)) return false
        return runCatching {
            val accountType = context.packageName
            val am = AccountManager.get(context)
            val account = am.getAccountsByType(accountType).firstOrNull()
                ?: Account(ACCOUNT_NAME, accountType).also { acc ->
                    if (!am.addAccountExplicitly(acc, null, null)) return false
                    Log.i(TAG, "已注册防杀复活同步账户")
                }
            if (ContentResolver.getIsSyncable(account, SETTINGS_AUTHORITY) <= 0) {
                ContentResolver.setIsSyncable(account, SETTINGS_AUTHORITY, 1)
            }
            if (!ContentResolver.getSyncAutomatically(account, SETTINGS_AUTHORITY)) {
                ContentResolver.setSyncAutomatically(account, SETTINGS_AUTHORITY, true)
            }
            true
        }.onFailure { Log.w(TAG, "注册复活同步适配器失败：${it.message}") }.getOrDefault(false)
    }

    /** 一键就绪复活三件套 + ADB 守护（安全幂等，可在后台线程重复调用）。 */
    fun ensureRevivalReady(context: Context) {
        val app = context.applicationContext
        runCatching { ensureNotificationListenerEnabled(app) }
        runCatching { ensureSyncRevival(app) }
        runCatching { AdbGuard.start(app) }
    }

    fun openUsageAccessSettings(context: Context): Boolean = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrElse {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    fun openNotificationListenerSettings(context: Context): Boolean = runCatching {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
        } else {
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"
        }
        context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrElse {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    /** 冒号分隔组件列表纯函数工具（兼容缩写与全类名，便于单测）。 */
    internal fun containsComponent(list: String, targetFlat: String): Boolean {
        val targetNorm = normalizeFlat(targetFlat)
        return list.split(':').any { entry ->
            entry.isNotBlank() && normalizeFlat(entry) == targetNorm
        }
    }

    internal fun appendComponent(list: String, targetFlat: String): String {
        val entries = list.split(':').filter { it.isNotBlank() }
        if (containsComponent(list, targetFlat)) return entries.joinToString(":")
        return (entries + targetFlat).joinToString(":")
    }

    internal fun removeComponent(list: String, targetFlat: String): String {
        val targetNorm = normalizeFlat(targetFlat)
        return list.split(':')
            .filter { it.isNotBlank() && normalizeFlat(it) != targetNorm }
            .joinToString(":")
    }

    private fun normalizeFlat(raw: String): String {
        val s = raw.trim()
        val slash = s.indexOf('/')
        if (slash <= 0 || slash == s.lastIndex) return s
        val pkg = s.substring(0, slash)
        val cls = s.substring(slash + 1)
        val fullCls = if (cls.startsWith('.')) pkg + cls else cls
        return "$pkg/$fullCls"
    }
}

/**
 * 通知监听复活服务（绝不读取/修改任何通知内容）：
 * 仅利用系统在强杀后自动重绑 NotificationListenerService 的特性，把被固件关掉的桌面守护写回启用。
 */
class RevivalListener : NotificationListenerService() {

    private val handler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var recovering = false
    private var attempt = 0
    private var watchingUnlock = false

    private val unlockedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            startRecovery("user unlocked")
        }
    }

    private val checkTask = Runnable { checkGuard() }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                registerReceiver(unlockedReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
                watchingUnlock = true
            }
        }
        startRecovery("service created")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (destroyed) return
        Log.i(TAG, "RevivalListener 已绑定：检查并恢复桌面守护")
        if (GuardRevival.isUserUnlocked(this)) {
            GuardRevival.ensureAccessibilityEnabled(this)
            GuardRevival.ensureSyncRevival(this)
            runCatching { AdbGuard.start(applicationContext) }
        }
        startRecovery("listener connected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // 绝不读取通知内容；仅在桌面守护意外掉线时顺手唤醒恢复检查
        if (!destroyed && !HomeGuardService.isRunning && GuardRevival.isUserUnlocked(this)) {
            startRecovery("notification pulse")
        }
    }

    private fun startRecovery(reason: String) {
        if (destroyed || recovering || HomeGuardService.isRunning) return
        recovering = true
        attempt = 0
        Log.d(TAG, "开始复活检查：$reason")
        handler.postDelayed(checkTask, RETRY_DELAYS_MS[0])
    }

    private fun checkGuard() {
        if (destroyed || !recovering) return
        if (HomeGuardService.isRunning) {
            recovering = false
            return
        }
        if (attempt >= RETRY_DELAYS_MS.size) {
            recovering = false
            return
        }
        attempt++
        if (GuardRevival.isUserUnlocked(this)) {
            GuardRevival.ensureAccessibilityEnabled(this)
            GuardRevival.rebindIfStalled(this)
        }
        val nextDelay = RETRY_DELAYS_MS.getOrElse(attempt) { 5_000L }
        handler.postDelayed(checkTask, nextDelay)
    }

    override fun onDestroy() {
        destroyed = true
        recovering = false
        handler.removeCallbacks(checkTask)
        if (watchingUnlock) {
            runCatching { unregisterReceiver(unlockedReceiver) }
            watchingUnlock = false
        }
        super.onDestroy()
    }

    private companion object {
        const val TAG = "RevivalListener"
        val RETRY_DELAYS_MS = longArrayOf(5_000L, 5_000L, 10_000L, 15_000L, 30_000L)
    }
}

/**
 * 同步框架复活服务（适配低内存小米电视 `ro.config.low_ram=true` 无法绑定通知监听的场景）：
 * 不同步任何外部数据，仅在系统 settings 变更拉起本服务时恢复桌面守护与 ADB 守护。
 */
class RevivalSyncService : Service() {

    private val adapter by lazy { Adapter(applicationContext) }

    override fun onBind(intent: Intent?): IBinder = adapter.syncAdapterBinder

    private class Adapter(context: Context) : AbstractThreadedSyncAdapter(context, false) {
        override fun onPerformSync(
            account: Account,
            extras: Bundle,
            authority: String,
            provider: ContentProviderClient,
            syncResult: SyncResult,
        ) {
            if (!GuardRevival.isUserUnlocked(context)) return
            runCatching { AdbGuard.start(context) }
            val reEnabled = GuardRevival.ensureAccessibilityEnabled(context)
            if (HomeGuardService.isRunning) return
            if (reEnabled) {
                Log.i("RevivalSync", "同步框架已唤醒并写回桌面守护")
            }
            Handler(Looper.getMainLooper()).postDelayed({
                GuardRevival.rebindIfStalled(context)
            }, 5_000L)
        }
    }
}

/** [RevivalSyncService] 所需的本地空账户认证器，不登录任何账号。 */
class RevivalAccountService : Service() {

    private val authenticator by lazy { Authenticator(this) }

    override fun onBind(intent: Intent?): IBinder = authenticator.iBinder

    private class Authenticator(context: Context) : AbstractAccountAuthenticator(context) {
        override fun editProperties(r: AccountAuthenticatorResponse?, t: String?) = null
        override fun addAccount(
            r: AccountAuthenticatorResponse?,
            t: String?,
            a: String?,
            f: Array<out String>?,
            o: Bundle?,
        ) = null
        override fun confirmCredentials(r: AccountAuthenticatorResponse?, a: Account?, o: Bundle?) = null
        override fun getAuthToken(r: AccountAuthenticatorResponse?, a: Account?, t: String?, o: Bundle?) = null
        override fun getAuthTokenLabel(t: String?) = null
        override fun updateCredentials(r: AccountAuthenticatorResponse?, a: Account?, t: String?, o: Bundle?) = null
        override fun hasFeatures(
            r: AccountAuthenticatorResponse?,
            a: Account?,
            f: Array<out String>?,
        ): Bundle = Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }
    }
}
