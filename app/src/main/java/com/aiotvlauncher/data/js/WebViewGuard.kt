package com.aiotvlauncher.data.js

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.webkit.WebView
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * WebView 启动前安全体检哨兵。
 *
 * ## 根因现场（红米 G Pro 27U / Xiaomi beekeeper HyperOS Android 14）
 * 电视开机直达桌面时系统仍处于 Direct Boot / 刚解锁过渡期，或部分精简 TV 固件的
 * `com.android.webview` 未注册/不可访问多进程渲染服务 `SandboxedProcessService0`。
 * 此时直接 `new WebView(ctx)` 会令 Chromium 的 `Chrome_ProcessLauncherThread` 抛出：
 * `java.lang.RuntimeException: Illegal meta data value: the child service doesn't exist`，
 * 紧接着主线程在 `libwebviewchromium.so` `jni_android.cc(289)` 触发 `SIGTRAP` 强杀整个桌面。
 *
 * 本哨兵在任意 `WebView(ctx)` 构造前做两项 O(1) 轻量体检，不健康则直接返回可读错误并拒绝构造，
 * 宁可提示「WebView 暂不可用」也绝不拖垮电视桌面进程。
 */
object WebViewGuard {

    private const val TAG = "WebViewGuard"
    private const val META_NUM_SANDBOXED = "org.chromium.content.browser.NUM_SANDBOXED_SERVICES"
    private const val SANDBOXED_SERVICE_0 = "org.chromium.content.app.SandboxedProcessService0"

    @Volatile
    private var brokenReason: String? = null

    /** 当异常拦截器捕获到 Chromium 子进程致命错误时立刻熔断本会话后续 WebView 创建。 */
    fun markBroken(reason: String) {
        brokenReason = reason
        Log.e(TAG, "已触发 WebView 熔断：$reason")
    }

    /**
     * 检查当前是否安全创建 `WebView`。
     * 返回 `null` 表示健康可创建；返回非空字符串表示拦截原因。
     */
    fun blockReason(context: Context): String? {
        brokenReason?.let { return it }

        // 1) Direct Boot / 用户未解锁期绝不初始化 WebView（此时非加密感知子服务对 PM 不可见）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val unlocked = runCatching {
                val um = context.getSystemService(UserManager::class.java)
                um?.isUserUnlocked != false
            }.getOrDefault(true)
            if (!unlocked) {
                return "系统尚未完成开机解锁，暂缓初始化 WebView"
            }
        }

        // 2) 检查当前系统 WebView 提供方是否存在且多进程子服务可解析
        val pm = context.packageManager ?: return null
        val wvPkg = resolveWebViewPackageName()
        if (wvPkg.isNullOrBlank()) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                "系统未配置可用 WebView 提供方"
            } else {
                null
            }
        }

        val appInfo = runCatching {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(wvPkg, PackageManager.GET_META_DATA)
        }.getOrNull() ?: return "系统 WebView($wvPkg) 不可用或未就绪"

        if (!appInfo.enabled) {
            return "系统 WebView($wvPkg) 已被停用"
        }

        val numSandboxed = appInfo.metaData?.getInt(META_NUM_SANDBOXED, 0) ?: 0
        if (numSandboxed > 0) {
            val svcOk = runCatching {
                val info = pm.getServiceInfo(ComponentName(wvPkg, SANDBOXED_SERVICE_0), 0)
                info.enabled
            }.getOrDefault(false)
            if (!svcOk) {
                return "系统 WebView($wvPkg) 子进程服务不可用（请等待开机完成或升级系统 WebView）"
            }
        }
        return null
    }

    /** 纯函数判定：给定异常是否属于 Chromium WebView 子进程缺失崩溃（供 CrashGuard 与单测共用）。 */
    internal fun isChromiumChildServiceCrash(threadName: String?, error: Throwable?): Boolean {
        val tName = threadName.orEmpty()
        val msg = error?.message.orEmpty()
        if (msg.contains("child service doesn't exist", ignoreCase = true)) return true
        if (tName.contains("Chrome_ProcessLauncher", ignoreCase = true)) return true
        val stack = error?.stackTrace?.take(6)?.joinToString("\n") { it.className }.orEmpty()
        return stack.contains("ChildProcessLauncherHelper", ignoreCase = true)
    }

    private fun resolveWebViewPackageName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return runCatching { WebView.getCurrentWebViewPackage()?.packageName }.getOrNull()
        }
        return null
    }
}
