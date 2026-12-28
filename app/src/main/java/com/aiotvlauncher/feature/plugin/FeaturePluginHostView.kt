package com.aiotvlauncher.feature.plugin

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.prefs.DevicePerf
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.aiotvlauncher.ui.theme.Metrics

/**
 * 外部第三方 [AioFeaturePlugin] 的宿主全屏承载容器。
 *
 * 将插件提供的原生 Android [android.view.View] 无缝挂载到顶栏 Tab 中，
 * 并通过 [AioHostContext] 把宿主的 Media3 全屏播放器、持久化存储、主题与焦点回跳能力桥接给插件。
 */
@Composable
fun FeaturePluginHostView(
    plugin: AioFeaturePlugin,
    onReturnToNav: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val compact = Metrics.compact()
    val lowEnd = remember(context) { DevicePerf.isLowEnd(context) }

    val hostContext = remember(plugin.id, compact, lowEnd) {
        object : AioHostContext {
            override val isCompactUi: Boolean get() = compact
            override val isLowEndDevice: Boolean get() = lowEnd

            override fun openPlayer(request: AioPlayRequest) {
                val eps = if (request.episodes.isNotEmpty()) {
                    request.episodes.map { CmsApi.Episode(name = it.name, url = it.url) }
                } else {
                    listOf(CmsApi.Episode(name = request.title, url = request.url))
                }
                PlaybackHub.open(
                    PlaybackHub.Request(
                        title = request.title,
                        overview = request.overview,
                        backdrop = request.backdropUrl,
                        lines = listOf(CmsApi.Line(name = request.lineName, episodes = eps)),
                        lineIndex = 0,
                        episodeIndex = request.startEpisodeIndex.coerceIn(0, (eps.size - 1).coerceAtLeast(0)),
                        libraryId = "plugin:${plugin.id}:${request.title.hashCode()}",
                        kind = if (request.isLive) MediaKind.LIVE else MediaKind.VIDEO,
                        headers = request.headers,
                    )
                )
            }

            override fun showToast(message: String) {
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }

            override fun returnToTopNav() {
                onReturnToNav()
            }

            override fun getPreference(key: String, default: String): String =
                context.applicationContext
                    .getSharedPreferences("aiotv_plug_${plugin.id}", android.content.Context.MODE_PRIVATE)
                    .getString(key, default) ?: default

            override fun putPreference(key: String, value: String) {
                context.applicationContext
                    .getSharedPreferences("aiotv_plug_${plugin.id}", android.content.Context.MODE_PRIVATE)
                    .edit()
                    .putString(key, value)
                    .apply()
            }
        }
    }

    BackHandler {
        if (!plugin.onBackPressed()) {
            onReturnToNav()
        }
    }

    DisposableEffect(plugin.id) {
        onDispose {
            runCatching { plugin.onDestroy() }
        }
    }

    // 导航栏虚拟安全区：
    // - 动漫 / 音乐 / B站 / 红果 自身已按沉浸式全屏 Hero 预留顶部留白，宿主不再重复垫高；
    // - 商店 / 直播 / A站 / 抖音 / 阅读 / 短剧 以及所有第三方社区插件一律强制受宿主虚拟安全区保护，
    //   内容区严格限制在导航栏安全区以内，绝不与导航栏重叠；顶栏隐藏时自动收缩为 0dp 还原全屏。
    val selfManagedImmersive = plugin.id in SELF_MANAGED_IMMERSIVE_PLUGINS
    val navPos = TopNavPrefs.navPos
    val navCfg = androidx.compose.ui.platform.LocalConfiguration.current
    val navUsePortrait = compact || (navCfg.screenHeightDp > navCfg.screenWidthDp)
    val rawOffsetY = TopNavPrefs.offsetY(navUsePortrait)
    val navPushInset = if (navPos.atBottom) {
        (-rawOffsetY).coerceAtLeast(0f).dp
    } else {
        rawOffsetY.coerceAtLeast(0f).dp
    }
    val baseSafeZone = if (compact) 54.dp else 72.dp
    val virtualSafeZone by animateDpAsState(
        targetValue = if (!selfManagedImmersive && ShellChrome.topBarVisible) {
            baseSafeZone + navPushInset
        } else {
            0.dp
        },
        animationSpec = if (lowEnd) snap() else tween(180),
        label = "pluginNavSafeZone",
    )
    val safeTop = if (navPos.atBottom) 0.dp else virtualSafeZone
    val safeBottom = if (navPos.atBottom) virtualSafeZone else 0.dp

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(if (selfManagedImmersive) Color.Transparent else Color(0xFF0A0D14))
            .padding(top = safeTop, bottom = safeBottom),
    ) {
        key(plugin.id) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> plugin.createView(ctx, hostContext) },
            )
        }
    }
}

private val SELF_MANAGED_IMMERSIVE_PLUGINS = setOf(
    "official.anime",
    "official.music",
    "official.bili",
    "official.hongguo",
)
