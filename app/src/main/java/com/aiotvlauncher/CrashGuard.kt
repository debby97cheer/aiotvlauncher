package com.aiotvlauncher

import android.os.Looper
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 非主线程崩溃兜底。
 *
 * 第三方 dex（spider.jar / 扩展）会在自己起的线程里抛异常：缺类、ABI 不匹配、
 * 加固校验失败都会。Android 的默认行为是**整个进程退出**，用户看到的就是
 * 「点一下某个站点，App 直接没了」—— 而这条线程本来和 UI 无关。
 *
 * 规则：
 *  - **非主线程**：只记日志，让那条线程死掉，进程继续活着；
 *  - **主线程**：仍然交给系统（[previous]）。主线程崩了之后 Compose 的状态树
 *    已经不一致，硬撑只会变成「点了没反应」这种更难排查的形态。
 *
 * ## 为什么要能重复安装
 *
 * 部分 spider.jar 的 `Init` 会自己 `Thread.setDefaultUncaughtExceptionHandler(...)`
 * （崩溃上报那一套），把宿主的兜底**覆盖掉**。所以每加载完一个 jar 都要再装一次；
 * [install] 幂等，重复调用不会形成链式转发。
 */
object CrashGuard {

    private const val TAG = "Crash"

    @Volatile
    private var previous: Thread.UncaughtExceptionHandler? = null

    private val ours = Thread.UncaughtExceptionHandler { thread, error ->
        val onMain = thread === Looper.getMainLooper().thread
        Log.e(
            TAG,
            "未捕获异常 thread=${thread.name} main=$onMain " +
                "${error.javaClass.name}: ${error.message}",
            error,
        )
        com.aiotvlauncher.data.diag.CrashGuard.recordIfReady(thread, error)
        if (com.aiotvlauncher.data.js.WebViewGuard.isChromiumChildServiceCrash(thread.name, error)) {
            com.aiotvlauncher.data.js.WebViewGuard.markBroken(
                "检测到系统 WebView 子进程异常（${error.message ?: thread.name}），已禁用本会话 WebView 以防桌面崩溃",
            )
        }
        if (onMain) {
            previous?.uncaughtException(thread, error)
                ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /** 幂等安装：当前默认处理器不是我们就换回来。 */
    fun install() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current === ours) return
        // 只在第一次记住「系统原始处理器」；jar 装的处理器不能当成 previous，
        // 否则主线程崩溃时会把控制权交给 jar 的上报逻辑。
        if (previous == null) previous = current
        Thread.setDefaultUncaughtExceptionHandler(ours)
    }
}
