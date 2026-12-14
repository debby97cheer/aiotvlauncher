package com.aiotvlauncher.data.legal

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 「使用提示与免责声明」的确认状态。
 *
 * 首次安装启动 → 弹出提示窗，必须等 30 秒倒计时走完、点「我已阅读并明白」才能进 App；
 * 点「取消」直接退出。确认过一次后永久记住，不再打扰。
 *
 * 为什么放在 Application 级单例：MainActivity 可能被系统重建（旋转/内存回收），
 * 状态存这里才不会每次重建都重新弹一遍。
 */
object LegalGate {

    private const val PREF = "nexttv_legal"
    private const val K_ACCEPTED = "notice_accepted"

    /** 是否已经确认过。默认 true，避免 [init] 之前那一帧闪一下弹窗。 */
    var accepted by mutableStateOf(true)
        private set

    /** [init] 是否跑过（没跑过不弹窗，防止误弹）。 */
    var loaded by mutableStateOf(false)
        private set

    fun init(context: Context) {
        if (loaded) return
        val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        accepted = p.getBoolean(K_ACCEPTED, false)
        loaded = true
    }

    fun accept(context: Context) {
        accepted = true
        context.applicationContext
            .getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(K_ACCEPTED, true)
            .apply()
    }

    /** 调试用：抹掉确认状态，下次启动重新弹窗。 */
    fun reset(context: Context) {
        accepted = false
        context.applicationContext
            .getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .remove(K_ACCEPTED)
            .apply()
    }
}
