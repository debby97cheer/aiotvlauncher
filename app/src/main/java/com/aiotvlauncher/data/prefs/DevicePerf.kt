package com.aiotvlauncher.data.prefs

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 设备性能档位：按物理内存、堆上限与 CPU 核数自动分级，也允许用户在设置中手动覆盖。
 *
 * - [LOW]：≤2.4GB RAM、低内存标记、堆≤192MB 或老旧四核盒子/电视 —— 极致省内存，防 OOM/卡死；
 * - [BALANCED]：3~4GB 电视/盒子/中端平板 —— 平衡画质与内存占用；
 * - [HIGH]：≥5GB RAM 且 ≥6 核的高配平板/手机/旗舰电视 —— 满血缓存与流畅动效。
 */
enum class PerfTier(val label: String, val hint: String) {
    LOW("流畅省内存", "适用 1–2GB 老盒子/电视：收紧图片与播放缓冲、启用 RGB_565、关闭过渡动画"),
    BALANCED("均衡模式", "适用 3–4GB 主流电视/盒子：适中图片缓存与缓冲预算，兼顾流畅与画质"),
    HIGH("高配全特效", "适用 6GB+ 平板/手机/旗舰电视：大内存图片缓存、大播放缓冲、完整过渡动效"),
}

enum class PerfMode(val key: String, val label: String, val hint: String) {
    AUTO("auto", "自动（按硬件性能）", "根据设备内存与 CPU 自动匹配最佳策略，绝大多数设备保持此项即可。"),
    LOW("low", "流畅省内存", "强制按低配设备优化：大幅降低内存占用，防止老电视卡顿或闪退。"),
    BALANCED("balanced", "均衡模式", "强制按主流设备优化：图片缓存、播放缓冲与动效保持平衡。"),
    HIGH("high", "高配全特效", "强制按旗舰设备优化：更大内存与磁盘缓存、更长回退缓冲与完整动效。");

    companion object {
        fun of(key: String?): PerfMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

data class DeviceHardwareInfo(
    val totalRamMb: Int,
    val memoryClassMb: Int,
    val cpuCores: Int,
    val lowRamFlag: Boolean,
    val autoTier: PerfTier,
)

object DevicePerf {

    private const val PREF = "nexttv_device_perf"
    private const val K_MODE = "perf_mode"

    var mode by mutableStateOf(PerfMode.AUTO)
        private set

    @Volatile
    private var initialized = false

    @Volatile
    private var cachedHw: DeviceHardwareInfo? = null

    /** 无 Context 数据层快速查询当前是否处于低配档（在 MainActivity.onCreate 调用 init 后即生效）。 */
    fun isLowEndCached(): Boolean = when (mode) {
        PerfMode.LOW -> true
        PerfMode.BALANCED, PerfMode.HIGH -> false
        PerfMode.AUTO -> cachedHw?.autoTier == PerfTier.LOW
    }

    fun searchConcurrencyCached(): Int = if (isLowEndCached()) 4 else 10

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val app = context.applicationContext
            val raw = runCatching {
                app.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_MODE, null)
            }.getOrNull()
            mode = PerfMode.of(raw)
            hardwareInfo(app)
            initialized = true
        }
    }

    fun set(context: Context, next: PerfMode) {
        mode = next
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(K_MODE, next.key)
                .apply()
        }
        // 性能档位切换后重建 Coil 图片加载器，让内存缓存比例与淡入配置立即生效
        runCatching { com.aiotvlauncher.data.tmdb.Images.install(context.applicationContext) }
    }

    fun hardwareInfo(context: Context): DeviceHardwareInfo = cachedHw ?: runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalMb = (mi.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
        val memClass = am.memoryClass
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val lowFlag = am.isLowRamDevice
        val tier = when {
            lowFlag ||
                memClass <= 192 ||
                (totalMb in 1..2450) ||
                (cores <= 4 && Build.VERSION.SDK_INT < Build.VERSION_CODES.P && totalMb <= 3200) -> PerfTier.LOW
            totalMb >= 5000 && cores >= 6 && memClass >= 256 -> PerfTier.HIGH
            else -> PerfTier.BALANCED
        }
        DeviceHardwareInfo(
            totalRamMb = totalMb,
            memoryClassMb = memClass,
            cpuCores = cores,
            lowRamFlag = lowFlag,
            autoTier = tier,
        )
    }.getOrElse {
        DeviceHardwareInfo(
            totalRamMb = 0,
            memoryClassMb = 256,
            cpuCores = 4,
            lowRamFlag = false,
            autoTier = PerfTier.BALANCED,
        )
    }.also { cachedHw = it }

    fun effectiveTier(context: Context): PerfTier {
        if (!initialized) init(context)
        return when (mode) {
            PerfMode.AUTO -> hardwareInfo(context).autoTier
            PerfMode.LOW -> PerfTier.LOW
            PerfMode.BALANCED -> PerfTier.BALANCED
            PerfMode.HIGH -> PerfTier.HIGH
        }
    }

    fun isLowEnd(context: Context): Boolean = effectiveTier(context) == PerfTier.LOW

    fun coilMemoryPercent(context: Context): Double = when (effectiveTier(context)) {
        PerfTier.LOW -> 0.07
        PerfTier.BALANCED -> 0.14
        PerfTier.HIGH -> 0.24
    }

    fun coilCrossfadeMs(context: Context): Int = when (effectiveTier(context)) {
        PerfTier.LOW -> 0
        PerfTier.BALANCED -> 120
        PerfTier.HIGH -> 200
    }

    fun coilAllowRgb565(context: Context): Boolean = effectiveTier(context) == PerfTier.LOW

    fun playerTargetBufferBytes(context: Context): Int = when (effectiveTier(context)) {
        PerfTier.LOW -> 18 * 1024 * 1024
        PerfTier.BALANCED -> 36 * 1024 * 1024
        PerfTier.HIGH -> 64 * 1024 * 1024
    }

    fun playerMaxBufferMs(context: Context, policyMaxMs: Int): Int = when (effectiveTier(context)) {
        PerfTier.LOW -> policyMaxMs.coerceAtMost(60_000)
        PerfTier.BALANCED -> policyMaxMs.coerceAtMost(120_000)
        PerfTier.HIGH -> policyMaxMs
    }

    fun playerBackBufferMs(context: Context): Int = when (effectiveTier(context)) {
        PerfTier.LOW -> 5_000
        PerfTier.BALANCED -> 12_000
        PerfTier.HIGH -> 25_000
    }

    fun douyinCacheBytes(context: Context): Long = when (effectiveTier(context)) {
        PerfTier.LOW -> 48L * 1024 * 1024
        PerfTier.BALANCED -> 128L * 1024 * 1024
        PerfTier.HIGH -> 256L * 1024 * 1024
    }

    fun hardwareSummary(context: Context): String {
        val hw = hardwareInfo(context)
        val ramText = if (hw.totalRamMb >= 1024) {
            String.format(java.util.Locale.US, "%.1fGB", hw.totalRamMb / 1024f)
        } else if (hw.totalRamMb > 0) {
            "${hw.totalRamMb}MB"
        } else {
            "未知"
        }
        return "$ramText · ${hw.cpuCores}核"
    }
}
