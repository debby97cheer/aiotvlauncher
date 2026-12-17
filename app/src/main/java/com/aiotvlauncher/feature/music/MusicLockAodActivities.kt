package com.aiotvlauncher.feature.music

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.RadMusicPrefs

/**
 * 锁屏播放界面 Activity（100% 净室原创，兼容 Android 5.0+）：
 * - 亮屏时覆盖在系统锁屏之上呈现 16 种锁屏播放样式；
 * - 也可从播放页点击「锁屏预览 / 音乐屏保」一键直达。
 */
class MusicLockScreenActivity : ComponentActivity() {

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadMusicPrefs.init(this)
        applyLockWindowFlags()
        ContextCompat.registerReceiver(
            this,
            unlockReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setContent {
            OlbyineLockScreenContent(onUnlock = { requestUnlockAndFinish() })
        }
    }

    private fun applyLockWindowFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
    }

    private fun requestUnlockAndFinish() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km?.isKeyguardLocked == true) {
            runCatching {
                km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() { finish() }
                    override fun onDismissCancelled() {}
                })
            }.onFailure { finish() }
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(unlockReceiver) }
        super.onDestroy()
    }

    companion object {
        fun launch(context: Context) {
            val i = Intent(context, MusicLockScreenActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { context.startActivity(i) }
        }
    }
}

/**
 * 纯黑 OLED 息屏显示（AOD）Activity（100% 净室原创，兼容 Android 5.0+）：
 * - 纯黑底极低亮度，每 45 秒微移像素防烧屏；
 * - 再次按电源键真正熄屏，双击或返回唤醒。
 */
class MusicAodActivity : ComponentActivity() {

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    suppressedUntilScreenOn = true
                    finish()
                }
                Intent.ACTION_USER_PRESENT -> finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadMusicPrefs.init(this)
        isVisible = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setBrightness(0.05f)

        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setContent {
            OlbyineAodContent(
                onWake = {
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (RadMusicPrefs.lockScreenEnabled && km?.isKeyguardLocked == true) {
                        MusicLockScreenActivity.launch(this)
                    }
                    finish()
                },
                onPanelOpenChanged = { open ->
                    setBrightness(if (open) 0.22f else 0.05f)
                },
            )
        }
    }

    private fun setBrightness(v: Float) {
        window.attributes = window.attributes.apply { screenBrightness = v }
    }

    override fun onDestroy() {
        isVisible = false
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    companion object {
        @Volatile var isVisible = false
            private set
        @Volatile var suppressedUntilScreenOn = false

        fun launch(context: Context) {
            val i = Intent(context, MusicAodActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { context.startActivity(i) }
        }
    }
}

/** 熄屏/亮屏动态广播协调器（零常驻后台服务，仅在音乐播放中响应用户开启的锁屏/息屏开关）。 */
object MusicScreenGuard {
    @Volatile private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (MusicPlayer.playing && RadMusicPrefs.aodEnabled && !MusicAodActivity.isVisible && !MusicAodActivity.suppressedUntilScreenOn) {
                        MusicAodActivity.launch(context)
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    MusicAodActivity.suppressedUntilScreenOn = false
                    if (MusicPlayer.playing && RadMusicPrefs.lockScreenEnabled && !MusicAodActivity.isVisible) {
                        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        if (km?.isKeyguardLocked == true) {
                            MusicLockScreenActivity.launch(context)
                        }
                    }
                }
            }
        }
    }

    fun ensureRegistered(context: Context) {
        if (registered) return
        synchronized(this) {
            if (registered) return
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            runCatching {
                ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                registered = true
            }
        }
    }
}
