package app.orchard.tv

import android.content.Context
import app.orchard.tv.apps.AppNames
import app.orchard.tv.apps.CustomIcons
import app.orchard.tv.apps.IconLibrary
import app.orchard.tv.apps.SourceLooks
import app.orchard.tv.apps.TileArtFactory
import app.orchard.tv.guard.KidsWatch
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.Restricted
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.Sounds
import app.orchard.tv.ui.theme.FontWarmup
import app.orchard.tv.ui.theme.canvasDensity
import app.orchard.tv.wallpaper.PhoneServer
import app.orchard.tv.wallpaper.Wallpapers
import app.orchard.tv.weather.Weather
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 上游 Aerial 桌面被"嵌进别人的 App"时需要的启动序列。
 *
 * 这些调用原本都写在 `MainActivity.startReal()` 里。我们把 HomeScreen 当普通 Composable
 * 渲染时没有那个 Activity，缺少任何一步都会在首帧崩：
 * `Wallpapers.prefs` 是 `lateinit app`，没 init 就是
 * `UninitializedPropertyAccessException: lateinit property app has not been initialized`。
 *
 * 与上游保持一致：顺序不要改（设置要在 TileArtFactory 之前，画布密度也依赖 uhd 缩放）。
 * 这里刻意跳过属于"独立桌面 App"的行为：hideSystemBars / reopenAsHome / 屏保接管 /
 * 自更新安装，这些交给宿主决定。
 */
object AerialHost {

    @Volatile
    private var ready = false

    fun init(context: Context) {
        if (ready) return
        ready = true
        val app = context.applicationContext
        runCatching { DiagLog.init(app) }
        runCatching { FontWarmup.start(app) }
        runCatching { Wallpapers.init(app) }
        runCatching { Weather.init(app) }
        // 自更新按用户要求去掉：不 init Updates（checkIfStale 是 checker?. 的空安全调用，
        // 不 init 就是彻底的 no-op；控制中心里的更新入口也会因 available == null 不出现）。
        runCatching { CustomIcons.init(app) }
        runCatching { IconLibrary.init(app) }
        runCatching { SourceLooks.init(app) }
        runCatching { AppNames.init(app) }
        // 首次接管时给一份和"原版 Aerial 装好就能看到的样子"一致的默认值：
        // 大时钟 + 磁贴下显示名字。上游这两项默认是关的，靠设置向导/用户自己打开，
        // 不种下去的话嵌进来第一眼就是个小时钟、没有名字，看着不像 Aerial。
        runCatching {
            val p = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            if (!p.contains("large_clock")) {
                p.edit()
                    .putBoolean("large_clock", true)
                    .putBoolean("show_all_names", true)
                    .apply()
            }
            // 航拍影片的画质默认给 1080p（H.264）。
            //
            // 上游默认是 Auto，会挑"解码器声称支持"的最好格式（4K HEVC / 杜比视界）。
            // 但壁纸是铺在桌面后面的一层，4K 没有任何收益，而不少设备（模拟器、
            // 老盒子）的 HEVC 解码器是"声明支持、实际报错"：
            // `wallpaper film failed (ERROR_CODE_DECODING_FAILED)`，
            // 表现就是桌面一直停在一帧静止画面上。1080p H.264 到处都能解。
            // 想要 4K 的可以在「设置 → 桌面与壁纸」里切回自动/4K。
            if (!p.contains("aerial_quality")) {
                p.edit().putString("aerial_quality", "1080p").apply()
            }
        }
        runCatching { AerialSettings.init(app) }
        runCatching { Restricted.init(app) }
        runCatching { KidsWatch.start(app) }
        // 磁贴美术的尺寸跟着"每行几个"走，必须在设置之后
        runCatching {
            TileArtFactory.useCanvasDensity(
                canvasDensity(app.resources.displayMetrics)
            )
        }
        runCatching { Sounds.init(app) }
        // 上游是在 MainActivity.onResume 里调这个的；嵌进来没有那个生命周期，
        // 不主动拉一次，时钟下面永远缺那行天气。
        runCatching { Weather.refreshIfStale(networkCameUp = true) }
        // 上游 MainActivity.startWork() 在 onStart 里用 IO 协程常驻启动手机/电脑整理页服务，
        // 嵌进来没有那个生命周期，漏了它 PhoneServer.start() 会拿不到已监听的 server、
        // 二维码就画不出来。放在末尾，不打乱上面「设置 → TileArtFactory」等既有顺序。
        // listen() 自带 @Synchronized + running 幂等判断，重复调用不会起第二个服务；
        // 加上 init() 的 ready 守卫，这里只在首次初始化时拉起一次。
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { PhoneServer.listen(app) }
        }
    }
}
