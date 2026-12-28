package com.aiotvlauncher.plugin.sdk

import android.content.Context
import android.view.View

/**
 * AioTVLauncher 功能插件契约（API v1）。
 *
 * 刻意不暴露任何 Jetpack Compose 类型，避免宿主升级 Compose 版本导致第三方插件
 * 发生二进制 ABI 不兼容（NoSuchMethodError）。插件只需提供标准 Android [View]，
 * 并通过 [AioHostContext] 复用宿主的 Media3 全屏播放器、存储、网络与焦点导航能力。
 */
interface AioFeaturePlugin {

    /** 稳定唯一标识（建议使用反向域名，如 `com.example.podcast`）。 */
    val id: String

    /** 顶部导航栏显示的简短 Tab 标题（建议 2–4 个字）。 */
    val tabLabel: String

    /** 插件版本号（如 `1.0.0`）。 */
    val version: String get() = "1.0.0"

    /** 插件作者名称。 */
    val author: String get() = "Community"

    /** 一句话功能简介（显示在插件中心）。 */
    val description: String get() = ""

    /**
     * 创建插件主界面 [View]（会被宿主全屏挂载到对应 Tab 容器中）。
     *
     * @param context 宿主提供的 Android Context
     * @param host    宿主能力桥接（播放器、吐司、持久化、顶栏焦点返回等）
     */
    fun createView(context: Context, host: AioHostContext): View

    /**
     * 遥控器/系统返回键回调。
     * @return `true` 表示插件内部已消费（例如关闭弹窗或返回上一级）；`false` 交由宿主返回顶部导航栏。
     */
    fun onBackPressed(): Boolean = false

    /** 插件 Tab 销毁或被卸载时回调，用于释放线程/网络/媒体资源。 */
    fun onDestroy() {}
}

/** 宿主向插件暴露的稳定桥接能力。 */
interface AioHostContext {

    /** 宿主当前 SDK API 版本号（用于插件向后兼容判断）。 */
    val apiVersion: Int get() = SDK_API_VERSION

    /** 当前是否处于手机/竖屏紧凑布局模式。 */
    val isCompactUi: Boolean

    /** 当前是否处于低配省内存设备档位（如 2GB 老电视盒子）。 */
    val isLowEndDevice: Boolean

    /** 拉起宿主内置 Media3 全屏播放器播放指定视频/直播流。 */
    fun openPlayer(request: AioPlayRequest)

    /** 弹出短提示 Toast。 */
    fun showToast(message: String)

    /** 主动把焦点交还宿主顶部导航栏（常用于插件顶部按方向键 ↑ 时调用）。 */
    fun returnToTopNav()

    /** 读取按插件 ID 隔离的持久化配置。 */
    fun getPreference(key: String, default: String = ""): String

    /** 写入按插件 ID 隔离的持久化配置。 */
    fun putPreference(key: String, value: String)

    companion object {
        const val SDK_API_VERSION: Int = 1
    }
}

/** 插件向宿主全屏播放器发起播放的标准化请求。 */
data class AioPlayRequest(
    val title: String,
    val url: String,
    val overview: String? = null,
    val backdropUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val episodes: List<AioEpisode> = emptyList(),
    val startEpisodeIndex: Int = 0,
    val lineName: String = "插件线路",
)

data class AioEpisode(
    val name: String,
    val url: String,
)

/** 外部插件包内 `assets/aiotv-plugin.json` 的元数据描述。 */
data class AioPluginManifest(
    val id: String,
    val tabLabel: String,
    val entryClass: String,
    val version: String = "1.0.0",
    val author: String = "Community",
    val description: String = "",
    val minApiVersion: Int = 1,
)
