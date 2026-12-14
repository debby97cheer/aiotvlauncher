package com.aiotvlauncher.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机广播。
 *
 * 只做一件事：落一个「待执行」标记。真正的拉起交给桌面首帧 ——
 * Android 10 起广播里 startActivity 基本会被系统拦掉，而桌面（HOME）开机会被
 * 系统自己拉起，由它执行既合规又稳定。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.LOCKED_BOOT_COMPLETED" &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "android.intent.action.HTC.QUICKBOOT_POWERON"
        ) return
        // 开机即尝试恢复桌面守护与后台防杀复活三件套（若设备未解锁会在后续解锁/复活阶段补齐）
        runCatching {
            if (GuardRevival.isUserUnlocked(context)) {
                GuardRevival.ensureAccessibilityEnabled(context)
                GuardRevival.ensureRevivalReady(context)
                // 同步初始化上游 Aerial 配置：若用户通过桌面长按图标设置了「电视开机时打开」，
                // 且当前处于完整开机广播且尚未被打开，主动拉起 MainActivity 交给 AerialHomeHost 执行自启。
                app.orchard.tv.AerialHost.init(context)
                if (action == Intent.ACTION_BOOT_COMPLETED &&
                    app.orchard.tv.settings.AerialSettings.hasBootTarget &&
                    app.orchard.tv.system.BootOpen.due(context)
                ) {
                    runCatching {
                        context.startActivity(
                            Intent(context, com.aiotvlauncher.MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            }
                        )
                    }
                }
            }
        }
    }
}
