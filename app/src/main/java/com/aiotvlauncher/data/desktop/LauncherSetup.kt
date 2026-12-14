package com.aiotvlauncher.data.desktop

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils

/**
 * 「把本应用设成电视桌面」相关的系统交互。
 *
 * 参考 aerial-tv 的接管方式，分三层，逐层降级：
 *
 * 1. **声明 HOME intent-filter**（见 AndroidManifest）：系统按主页键时会把本应用
 *    列进候选，用户选「始终」即成为默认桌面。原生 Android TV 与多数盒子走到这里就够。
 * 2. **RoleManager.ROLE_HOME 请求**（Android 10+）：一键弹出系统授权框，比让用户
 *    自己去系统设置里翻「默认应用」直观得多。部分电视固件把 ROLE_HOME 关掉了，
 *    这时会抛异常，落到第 3 层。
 * 3. **打开系统的「主屏幕」设置**：兜底，让用户自己选。
 *
 * 国产电视常见的「开机先进自家桌面」是固件行为，只能靠无障碍守护（HomeGuardService）
 * 把前台抢回来。这里只负责检测它开没开、以及把用户带到系统开关页面。
 */
object LauncherSetup {

    /**
     * 本应用是不是当前的默认桌面。
     *
     * 优先问 RoleManager：`resolveActivity(MATCH_DEFAULT_ONLY)` 在没有"默认桌面"设置时
     * 会退回第一个候选项，导致**从没设过也显示"已是默认桌面"**（模拟器上一次就是如此）。
     * RoleManager 不可用（部分电视固件）时才退回比较包名。
     */
    fun isDefaultHome(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val held = runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    rm.isRoleHeld(RoleManager.ROLE_HOME)
                } else null
            }.getOrNull()
            if (held != null) return held
        }
        return resolveHome(context) == context.packageName
    }

    /** 当前默认桌面的包名（没有则返回 null）。 */
    fun currentHomePackage(context: Context): String? = resolveHome(context)

    private fun resolveHome(context: Context): String? = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        info?.activityInfo?.packageName
    }.getOrNull()

    /** 设备上所有能当桌面的应用（含本应用），用于在设置页说明「还有谁在抢」。 */
    fun homeCandidates(context: Context): List<Pair<String, String>> = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        val list = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        list.mapNotNull { it.activityInfo?.packageName }
            .distinct()
            .map { pkg ->
                val label = runCatching {
                    context.packageManager.getApplicationLabel(
                        context.packageManager.getApplicationInfo(pkg, 0)
                    ).toString()
                }.getOrDefault(pkg)
                label to pkg
            }
    }.getOrDefault(emptyList())

    /**
     * 请求成为默认桌面。
     *
     * @return 实际走的是哪条路径，供设置页显示（`role` / `home-settings` / `settings`）。
     */
    fun requestDefaultHome(context: Context): String {
        if (isDefaultHome(context)) return "already"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ok = runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) &&
                    !rm.isRoleHeld(RoleManager.ROLE_HOME)
                ) {
                    context.startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_HOME))
                    true
                } else false
            }.getOrDefault(false)
            if (ok) return "role"
        }

        val home = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
        if (home) return "home-settings"

        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        return "settings"
    }

    // ───────────────────────── 桌面守护（无障碍） ─────────────────────────

    private fun guardComponent(context: Context): ComponentName =
        ComponentName(context.packageName, "com.aiotvlauncher.service.HomeGuardService")

    /**
     * 桌面守护有没有开启。
     *
     * 只读 Settings.Secure 里的服务列表，不去 bind 服务——
     * 从电视上「设置 → 无障碍」关掉之后这个值会立刻变，检测才准。
     */
    fun isGuardEnabled(context: Context): Boolean = runCatching {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val target = guardComponent(context)
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        var found = false
        for (item in splitter) {
            val parsed = ComponentName.unflattenFromString(item) ?: continue
            if (parsed == target) {
                found = true
                break
            }
        }
        if (!found) return false
        // 有些固件「列表里有但总开关是关的」，两个都要看
        val master = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        )
        master == 1
    }.getOrDefault(false)

    /**
     * 打开系统的无障碍设置页。
     *
     * 不同固件的页面路径不一样：优先直连「无障碍」，失败退到「无障碍 → 已下载的服务」，
     * 再失败退到应用详情页——至少让用户能从这里找到入口。
     *
     * 创维酷开 9（Android 10）等固件**阉割了无障碍设置页**：Intent 能构造出来，
     * startActivity 却抛 ActivityNotFoundException。所以这里先做 resolve 预检，
     * 只启动真正存在的页面，避免连续抛 3 次异常、也避免把用户甩到无关页面。
     *
     * 注意：这是**用户主动点按钮**才走的路径，服务启动/运行过程中不会自动跳转
     * （无障碍服务里没有任何 ACTION_ACCESSIBILITY_SETTINGS 调用）。
     */
    fun openAccessibilitySettings(context: Context) {
        val tries = listOf(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent("android.settings.ACCESSIBILITY_SETTINGS"),
            Intent(Settings.ACTION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.parse("package:${context.packageName}")),
        )
        for (intent in tries) {
            val exists = runCatching {
                context.packageManager.resolveActivity(intent, 0) != null
            }.getOrDefault(false)
            if (!exists) continue
            if (runCatching {
                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            ) return
        }
        // 全都不存在（极少数阉割固件连应用详情页都没有）：给一句可操作提示，不静默失败
        runCatching {
            android.widget.Toast.makeText(
                context,
                "本机系统没有开放无障碍设置页，请在「设置 → 辅助功能」里手动开启桌面守护",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** 打开系统的「默认应用 / 主屏幕」设置。 */
    fun openHomeSettings(context: Context) {
        val tries = listOf(
            Intent(Settings.ACTION_HOME_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in tries) {
            if (runCatching {
                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            ) return
        }
    }
}
