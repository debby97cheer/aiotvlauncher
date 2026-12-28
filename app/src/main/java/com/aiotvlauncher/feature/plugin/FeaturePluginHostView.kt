package com.aiotvlauncher.feature.plugin

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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

    val topInset = if (ShellChrome.topBarVisible && !TopNavPrefs.navPos.atBottom) {
        if (compact) 58.dp else 76.dp
    } else 0.dp
    val bottomInset = if (ShellChrome.topBarVisible && TopNavPrefs.navPos.atBottom) 76.dp else 0.dp

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D14))
            .padding(top = topInset, bottom = bottomInset),
    ) {
        key(plugin.id) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> plugin.createView(ctx, hostContext) },
            )
        }
    }
}
