package com.aiotvlauncher.feature.music

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.RadMusicPrefs

/**
 * 锁屏 & 息屏统一遥控器物理按键处理器：
 * - 短按确定（DPAD_CENTER / ENTER）：暂停 / 播放；
 * - 长按确定（按住 >= 480ms 或 repeat >= 3）：红心收藏 / 取消收藏；
 * - 方向键 ↑ / CHANNEL_UP：上一首；
 * - 方向键 ↓ / CHANNEL_DOWN：下一首；
 * - 方向键 ← / MEDIA_REWIND：后退 10 秒；
 * - 方向键 → / MEDIA_FAST_FORWARD：快进 10 秒；
 * - 菜单键（MENU）：循环切换 16 种锁屏样式（仅锁屏）；
 * - 返回键（BACK）：解锁亮屏退出。
 */
internal class RemoteLockKeyHandler(
    private val context: Context,
    private val allowStyleCycle: Boolean,
    private val onExit: () -> Unit,
) {
    private var okDownAtMs = 0L
    private var okLongHandled = false

    fun handle(event: KeyEvent): Boolean {
        val code = event.keyCode
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        okDownAtMs = event.eventTime
                        okLongHandled = false
                    } else if (!okLongHandled && (event.isLongPress || event.eventTime - okDownAtMs >= 480L || event.repeatCount >= 4)) {
                        okLongHandled = true
                        toggleFavoriteWithHud()
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    if (!okLongHandled) {
                        if (okDownAtMs > 0L && event.eventTime - okDownAtMs >= 480L) {
                            toggleFavoriteWithHud()
                        } else {
                            val wasPlaying = MusicPlayer.playing
                            MusicPlayer.toggle()
                            LockAodHud.show(if (wasPlaying) "❚❚ 已暂停" else "▶ 继续播放")
                        }
                    }
                    okDownAtMs = 0L
                    okLongHandled = false
                    return true
                }
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val wasPlaying = MusicPlayer.playing
                    MusicPlayer.toggle()
                    LockAodHud.show(if (wasPlaying) "❚❚ 已暂停" else "▶ 继续播放")
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    MusicPlayer.prev()
                    LockAodHud.show("⏮ 上一首 · ${MusicPlayer.current?.title.orEmpty()}")
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    MusicPlayer.next()
                    LockAodHud.show("⏭ 下一首 · ${MusicPlayer.current?.title.orEmpty()}")
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    MusicPlayer.seekBy(-10_000L)
                    LockAodHud.show("⏪ 后退 10 秒 · ${formatDuration(MusicPlayer.positionMs)}")
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    MusicPlayer.seekBy(10_000L)
                    LockAodHud.show("⏩ 快进 10 秒 · ${formatDuration(MusicPlayer.positionMs)}")
                }
                return true
            }

            KeyEvent.KEYCODE_MENU -> {
                if (allowStyleCycle && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val next = RadMusicPrefs.lockScreenStyle.next()
                    RadMusicPrefs.setLockScreenStyle(context, next)
                    LockAodHud.show("锁屏样式 · ${next.label} (${next.ordinal + 1}/16)")
                    return true
                }
            }

            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    onExit()
                }
                return true
            }
        }
        return false
    }

    private fun toggleFavoriteWithHud() {
        val track = MusicPlayer.current ?: return
        val liked = MusicLibrary.toggleFavorite(track)
        LockAodHud.show(if (liked) "♥ 已红心收藏「${track.title}」" else "♡ 已取消收藏「${track.title}」")
    }
}

/**
 * 锁屏播放界面 Activity（100% 净室原创，兼容 Android 5.0+）：
 * 无突兀底部控制条，全遥控器原生按键操控，按返回键直接解锁亮屏退出。
 */
class MusicLockScreenActivity : ComponentActivity() {

    private lateinit var keyHandler: RemoteLockKeyHandler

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
        MusicLibrary.init(this)
        keyHandler = RemoteLockKeyHandler(
            context = this,
            allowStyleCycle = true,
            onExit = { requestUnlockAndFinish() },
        )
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (keyHandler.handle(event)) return true
        return super.dispatchKeyEvent(event)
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
 * 纯净无按钮栏，支持同套遥控器按键操控，返回键立即唤醒退出。
 */
class MusicAodActivity : ComponentActivity() {

    private lateinit var keyHandler: RemoteLockKeyHandler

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
        MusicLibrary.init(this)
        isVisible = true
        keyHandler = RemoteLockKeyHandler(
            context = this,
            allowStyleCycle = false,
            onExit = { wakeAndFinish() },
        )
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
        window.attributes = window.attributes.apply { screenBrightness = 0.05f }

        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setContent {
            OlbyineAodContent(onWake = { wakeAndFinish() })
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (keyHandler.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun wakeAndFinish() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (RadMusicPrefs.lockScreenEnabled && km?.isKeyguardLocked == true) {
            MusicLockScreenActivity.launch(this)
        }
        finish()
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
