package com.aiotvlauncher

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Looper
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.imageLoader
import com.aiotvlauncher.data.net.TlsCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用入口。
 *
 * 1. **Coil 的图片客户端**：`AsyncImage` 默认自己建一个 OkHttpClient，
 *    既没有我们的 TLS 兜底（Android 6 上 Let's Encrypt 站点直接握手失败），
 *    也不保证拿到系统代理 —— 表现就是"列表能搜到、封面一片空白"。
 *    具体定义在 [com.aiotvlauncher.data.tmdb.Images.build]，本类只做委托，
 *    原因见 [newImageLoader] 的注释。
 *
 * 2. **弱机型的图片预算**（N1 这类 2GB + Mali-450 + 1080p 的机器）：
 *    系统给的 Java 堆上限只有 256MB（`dalvik.vm.heapgrowthlimit`），一张 1080p
 *    的 ARGB_8888 位图就占 8.3MB。海报墙一屏十几张，堆很快顶到上限，GC 每几百
 *    毫秒一次，表现就是"滑动一顿一顿、焦点动画掉帧"。
 *    曾经这里配过 RGB_565 / 关 crossfade / 缓存降到 12%，但那套设置被
 *    `Images.install()` 的 `setImageLoader()` 全覆盖掉了、从未真正生效，
 *    留着只会误导后来人，已删。要调图片内存策略请改 `Images.build`。
 *
 * 3. **第三方代码兜底**：spider.jar / 扩展会在自己的线程里抛异常
 *    （典型是 NoClassDefFoundError）。Android 默认行为是**整个进程退出**，
 *    用户看到的就是"点了某个站点 App 直接闪退"。这里只兜非主线程：
 *    主线程仍然照常崩（UI 已经处于半死状态，硬撑反而更糟）。
 */
class AiTvApplication : Application(), ImageLoaderFactory, ComponentCallbacks2 {

    private val ceInitialized = AtomicBoolean(false)

    private fun isUserUnlockedSafe(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        val um = getSystemService(UserManager::class.java)
        return um == null || um.isUserUnlocked
    }

    /**
     * 幂等初始化所有依赖 CE（Credential Encrypted）存储的组件（普通 SharedPreferences / filesDir / Room）。
     * 在 Android 14 Direct Boot（开机解锁前）阶段会被延迟到 ACTION_USER_UNLOCKED 广播后再执行，
     * 彻底避免 `SharedPreferences in credential encrypted storage are not available until after user is unlocked` 崩溃。
     */
    fun ensureCeInitialized() {
        if (!isUserUnlockedSafe()) return
        if (!ceInitialized.compareAndSet(false, true)) return
        // 界面模式要在任何一帧布局之前读回来（MainActivity 里还有一次幂等兜底）
        runCatching { com.aiotvlauncher.ui.theme.UiModePrefs.init(this) }
        // TMDB key/proxy 为单次轻量 SP 读取，供后续 Douban.init 使用
        runCatching { com.aiotvlauncher.data.tmdb.Tmdb.loadProxy(this) }

        // 其余全部非首帧必需的磁盘扫描/索引/守护初始化统一下沉至低优先级后台线程，
        // 彻底避免阻塞 Application.onCreate 主线程拖慢冷启动白屏/首帧时间。
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            runCatching {
                com.aiotvlauncher.data.diag.DiagLog.event(
                    "app",
                    "启动 ${Build.MANUFACTURER} ${Build.MODEL} " +
                        "Android ${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) " +
                        "v${packageManager.getPackageInfo(packageName, 0).versionName}",
                )
            }
            runCatching { com.aiotvlauncher.data.spider.SpiderCrashGuard.init(this) }
            runCatching { com.aiotvlauncher.data.spider.SiteIssues.init(this) }
            runCatching { com.aiotvlauncher.data.db.PlayLinkCache.init(this) }
            runCatching { com.aiotvlauncher.data.drama.DramaAutoNext.init(this) }
            runCatching { com.aiotvlauncher.data.tmdb.Douban.init(this) }
            runCatching { com.aiotvlauncher.data.webox.WeboxStore.init(this) }
            runCatching { com.aiotvlauncher.feature.player.UnlimitedDiskCache.purgeIfExpired(this) }
            runCatching { com.aiotvlauncher.service.GuardRevival.ensureRevivalReady(this) }
        }, "app-ce-init").apply {
            isDaemon = true
            start()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 幂等；MainActivity 里还会再调一次（低版本上 Activity 可能先于本方法被拉起）
        TlsCompat.init(this)
        // 蜘蛛网络层：调试包逐条打请求，正式包只打失败/空 body（站点打不开时唯一的现场）
        com.aiotvlauncher.data.spider.HostBridge.setDebuggable(
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
        CrashGuard.install()

        if (isUserUnlockedSafe()) {
            ensureCeInitialized()
        } else {
            // Direct Boot 解锁前：延迟全部 CE 存储初始化，待系统发出 ACTION_USER_UNLOCKED 后立即补齐
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    runCatching { unregisterReceiver(this) }
                    ensureCeInitialized()
                }
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    receiver,
                    IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }
        }
    }

    /**
     * 图片加载器。
     *
     * 真正的定义在 [com.aiotvlauncher.data.tmdb.Images.build]：`MainActivity` 会用
     * `Coil.setImageLoader()` 把它装上，覆盖掉这里返回的实例。所以这里只做委托，
     * 不再自己拼一套 —— 曾经两边各写一份，Application 那份的封面解密组件被悄悄
     * 覆盖掉，症状是「短剧海报全是空白灰块，Coil 连错误都不打」。
     */
    // ─────────── 系统内存回调（5.7.99）───────────
    //
    // 之前整个工程没有实现 onTrimMemory：系统发 RUNNING_CRITICAL 时只有 Java 堆
    // 被回收，图片位图、WebView/QuickJS 上下文、目录缓存都留在原生堆里不吐。
    // N1 实测 50MB 原生位图只回落 7MB。这里按压力级别主动释放，并做节流，
    // 免得系统连发回调时海报被反复清空、界面一直重新解码反而更卡。
    @Volatile private var lastLightTrimAt = -60_000L
    @Volatile private var lastHeavyTrimAt = -60_000L

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val now = android.os.SystemClock.elapsedRealtime()
        // RUNNING_LOW(10) 及以上、以及所有后台级别（20/40/60/80）都算重压。
        val heavy = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        if (heavy) {
            if (now - lastHeavyTrimAt < 30_000L) return
            lastHeavyTrimAt = now
            lastLightTrimAt = now
        } else {
            if (now - lastLightTrimAt < 10_000L) return
            lastLightTrimAt = now
        }
        releaseCaches(level, heavy)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        val now = android.os.SystemClock.elapsedRealtime()
        lastHeavyTrimAt = now
        lastLightTrimAt = now
        releaseCaches(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, heavy = true)
    }

    private fun releaseCaches(level: Int, heavy: Boolean) {
        // 1) 图片位图：前台轻压交给 Coil 按系统级别裁剪，重压全清；磁盘缓存始终保留。
        //    Coil 2.6 的 MemoryCache 只有 trimMemory(level)，没有 trimToSize。
        runCatching {
            val mem = imageLoader.memoryCache
            if (mem != null) {
                if (heavy) mem.clear() else mem.trimMemory(level)
            }
        }.onFailure { t: Throwable -> Log.w(TAG, "图片缓存回收失败：${t.message}") }
        // 2) 纯内存缓存，清掉不影响任何用户数据，需要时按 lazy 重建。
        runCatching { com.aiotvlauncher.data.drama.hongguo.HgWebCatalog.clearMemoryCaches() }
        runCatching { com.aiotvlauncher.data.tmdb.Douban.clear() }
        runCatching { com.aiotvlauncher.data.reader.ChapterCache.clearMemory() }
        runCatching { com.aiotvlauncher.data.reader.ReaderBrowseCache.clear() }
        // 同步释放上游 Aerial 桌面的壁纸缩略图与磁贴位图缓存（之前只在未使用的上游 MainActivity 中调用，
        // 电视长时间待机/后台运行数天后原生位图会持续堆积触发卡顿/ANR）
        runCatching { app.orchard.tv.wallpaper.Wallpapers.trimMemory() }
        runCatching { app.orchard.tv.ui.home.TileFaces.trimMemory() }
        runCatching { com.aiotvlauncher.data.douyin.DouyinMediaCache.cancelPreloads() }
        // 3) WebView / 闲置 QuickJS 上下文与后台插件 View 池是原生内存大户，重压时立刻释放。
        if (heavy) {
            runCatching { com.aiotvlauncher.feature.plugin.PluginViewPool.clearAll() }
            runCatching { com.aiotvlauncher.data.js.QuickJsBridge.destroyAll() }
            runCatching { com.aiotvlauncher.data.js.JsRuntime.destroy() }
            runCatching { com.aiotvlauncher.data.zangetsu.ZangetsuRuntime.destroy() }
            runCatching { com.aiotvlauncher.data.drama.DramaHub.trimIdleQuangeSources() }
        }
        Log.i(TAG, "内存回收 level=$level heavy=$heavy：图片/目录/阅读缓存已释放")
    }

    private companion object {
        const val TAG = "MemoryTrim"
    }

    override fun newImageLoader(): ImageLoader =
        com.aiotvlauncher.data.tmdb.Images.build(this)
}
