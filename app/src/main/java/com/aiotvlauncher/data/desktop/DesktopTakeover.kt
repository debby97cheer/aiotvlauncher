package com.aiotvlauncher.data.desktop

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.text.TextUtils

/**
 * 一个「也在抢桌面」的应用，以及它的桌面守护（无障碍服务）现在开没开。
 *
 * @param guards 已开启的无障碍服务标签（没有守护就是空列表）
 */
data class Rival(
    val pkg: String,
    val label: String,
    val guards: List<String>,
    val isAerial: Boolean,
) {
    val guardOn: Boolean get() = guards.isNotEmpty()
}

/**
 * 桌面接管：谁在抢、怎么抢回来。
 *
 * 背景（N1 实测）：装了带守护的第三方桌面时，任何应用切到前台约 2 秒就被它拉回去，
 * 本应用还会因此收到 `Activity pause timeout → Force finishing`——主线程若是正忙，
 * 系统直接强杀 Activity。用户看到的现象是「刚打开就被弹回旧桌面」。
 *
 * 要真正接管，顺序必须是：
 *   1. 先让**对方**的守护停下（无障碍服务是系统级，只能由用户在系统设置里关）；
 *   2. 再把本应用设为默认桌面；
 *   3. 最后打开本应用自己的守护，防止被固件桌面 / 第三方桌面抢回去。
 *
 * 本对象只负责「读状态」与「给出该去哪一步」，不替用户改系统设置——
 * 无障碍开关只能用户亲手点，App 无权代劳。
 */
object DesktopTakeover {

    /** 过渡期要交接的旧桌面；aiotv 完善后这里会删掉。 */
    const val AERIAL_PKG = "app.orchard.tv"

    /**
     * 当前已开启的无障碍服务，按包名分组。
     *
     * 直接读 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 而不是去 bind 服务：
     * 用户在系统设置里关掉后这个值立刻变，读它才准；也不会拉起对方进程。
     */
    fun enabledGuardLabels(context: Context): Map<String, List<String>> = runCatching {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        if (raw.isNullOrBlank()) return emptyMap()

        val pm = context.packageManager
        val out = LinkedHashMap<String, MutableList<String>>()
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(raw)
        for (item in splitter) {
            val cn = ComponentName.unflattenFromString(item) ?: continue
            val label = runCatching {
                @Suppress("DEPRECATION")
                pm.getServiceInfo(cn, 0).loadLabel(pm).toString()
            }.getOrDefault(cn.className.substringAfterLast('.'))
            out.getOrPut(cn.packageName) { mutableListOf() }.add(label)
        }
        out
    }.getOrDefault(emptyMap())

    /**
     * 所有能当桌面、但不是本应用的应用，附上各自守护的开关状态。
     *
     * 用来在设置页直说「谁在抢」——只显示应用名不够，用户需要知道是哪一个守护在起作用。
     */
    fun rivals(context: Context): List<Rival> {
        val guards = enabledGuardLabels(context)
        return LauncherSetup.homeCandidates(context)
            .filter { it.second != context.packageName }
            .map { (label, pkg) ->
                Rival(
                    pkg = pkg,
                    label = label,
                    guards = guards[pkg].orEmpty(),
                    isAerial = pkg == AERIAL_PKG,
                )
            }
    }

    /** 守护正在生效的对手：这些才是真正会把 aiotv 顶掉的。 */
    fun blocking(context: Context): List<Rival> = rivals(context).filter { it.guardOn }

    fun isInstalled(context: Context, pkg: String): Boolean = runCatching {
        context.packageManager.getApplicationInfo(pkg, 0)
        true
    }.getOrDefault(false)

    /** 打开另一个桌面（过渡期回退用）。返回是否成功拉起。 */
    fun launch(context: Context, pkg: String): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /**
     * 一行结论，给设置页顶部做「当前能不能接管」的判断。
     */
    fun summary(context: Context, isHome: Boolean, guardOn: Boolean): String {
        val blockers = blocking(context)
        return when {
            blockers.isNotEmpty() && !isHome ->
                "先关闭 ${blockers.first().label} 的桌面守护，再设为默认桌面"
            !isHome -> "还不是默认桌面，按主页键选择「aiotv 桌面」并选「始终」"
            !guardOn -> "已是默认桌面，建议打开 aiotv 自己的守护，防止被固件桌面抢回"
            else -> "已接管：默认桌面 + 守护都已就绪"
        }
    }
}
