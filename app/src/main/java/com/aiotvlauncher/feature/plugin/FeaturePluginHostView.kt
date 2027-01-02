package com.aiotvlauncher.feature.plugin

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.prefs.DevicePerf
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.shell.ShellChrome
import com.aiotvlauncher.ui.shell.TopNavPrefs
import com.aiotvlauncher.ui.theme.Metrics

/**
 * 按需懒加载宿主容器：
 * 首次点进某插件 Tab 时在后台 IO 线程完成单插件 DexClassLoader 实例化，
 * 已缓存过的插件 0ms 秒开；彻底避免冷启动一次性加载所有插件导致的 N1 ANR / OOM。
 */
@Composable
fun LazyFeaturePluginHostView(
    pluginId: String,
    tabLabel: String,
    onReturnToNav: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var loaded by remember(pluginId) {
        mutableStateOf(com.aiotvlauncher.data.plugin.FeaturePluginManager.externalPluginById(pluginId))
    }
    var loadErr by remember(pluginId) { mutableStateOf<String?>(null) }

    LaunchedEffect(pluginId) {
        if (loaded == null) {
            loadErr = null
            val res = com.aiotvlauncher.data.plugin.FeaturePluginManager.ensurePluginInstance(context, pluginId)
            res.onSuccess { loaded = it }
                .onFailure { loadErr = it.message ?: it.javaClass.simpleName }
        }
    }

    val inst = loaded
    if (inst != null) {
        FeaturePluginHostView(
            plugin = inst,
            onReturnToNav = onReturnToNav,
            modifier = modifier,
        )
    } else {
        BackHandler { onReturnToNav() }
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(com.aiotvlauncher.ui.theme.Palette.Ink),
            contentAlignment = Alignment.Center,
        ) {
            if (loadErr != null) {
                Text(
                    text = "插件「$tabLabel」加载失败：$loadErr",
                    color = Color(0xFFFCA5A5),
                    fontSize = 15.sp,
                    modifier = Modifier.padding(32.dp),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(30.dp),
                        color = com.aiotvlauncher.ui.theme.Palette.FocusGreen,
                        strokeWidth = 2.6.dp,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "正在加载「$tabLabel」…",
                        color = com.aiotvlauncher.ui.theme.Palette.TextSecondary,
                        fontSize = 15.sp,
                    )
                }
            }
        }
    }
}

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

    val containerHolder = remember(plugin.id) { arrayOfNulls<PluginFocusHostLayout>(1) }
    val reusableView = remember(plugin.id) { PluginViewPool.isReusable(plugin.id) }

    DisposableEffect(plugin.id) {
        val focusHandler: () -> Boolean = {
            val hostLayout = containerHolder[0]
            if (hostLayout != null) hostLayout.focusFirstChild() else false
        }
        NavSignals.registerViewContentFocus(focusHandler)
        onDispose {
            NavSignals.unregisterViewContentFocus(focusHandler)
            val hostLayout = containerHolder[0]
            containerHolder[0] = null
            ShellChrome.show()
            if (reusableView && hostLayout != null) {
                // 浏览/目录类插件切走时保活 View 树进 LRU 池，切回 0ms 秒开且保留滚动位置与页面状态
                (hostLayout.parent as? ViewGroup)?.removeView(hostLayout)
                PluginViewPool.put(plugin.id, plugin, hostLayout, maxSize = if (lowEnd) 2 else 4)
            } else {
                // 持续音视频/直播类插件切走时立即释放播放器并从实例表摘除，避免下次进入复用已 onDestroy 的实例
                com.aiotvlauncher.data.plugin.FeaturePluginManager.releaseInstance(plugin.id)
            }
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
            .background(if (selfManagedImmersive) Color.Transparent else com.aiotvlauncher.ui.theme.Palette.Ink)
            .padding(top = safeTop, bottom = safeBottom),
    ) {
        key(plugin.id) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val cached = if (reusableView) PluginViewPool.take(plugin.id) else null
                    val wrapper = if (cached != null) {
                        (cached.parent as? ViewGroup)?.removeView(cached)
                        cached.onReturnToNavCallback = onReturnToNav
                        cached
                    } else {
                        val fresh = PluginFocusHostLayout(ctx) {
                            onReturnToNav()
                        }
                        val pluginCtx = com.aiotvlauncher.data.plugin.FeaturePluginManager.createPluginContext(ctx, plugin.id)
                        val child = runCatching { plugin.createView(pluginCtx, hostContext) }.getOrElse { err ->
                            android.util.Log.e("FeaturePluginHost", "Plugin ${plugin.id} createView failed", err)
                            android.widget.TextView(ctx).apply {
                                setTextColor(android.graphics.Color.parseColor("#FCA5A5"))
                                textSize = 14f
                                setPadding(48, 48, 48, 48)
                                text = "插件「${plugin.tabLabel}」启动失败：\n${err.javaClass.name}: ${err.message}\n\n${err.cause?.let { "Caused by: ${it.javaClass.name}: ${it.message}" }.orEmpty()}"
                            }
                        }
                        fresh.addView(
                            child,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        fresh
                    }
                    containerHolder[0] = wrapper
                    wrapper
                },
            )
        }
    }
}

/**
 * 浏览/目录型外置插件的 View 树 LRU 复用池：
 * 切走 Tab 时将已构建的 View 树 detach 保活，切回时 0ms 秒出原页面与滚动位置；
 * 仅对持续音视频播放型插件（电视直播 / KTV / 直播 / 抖音）禁用复用，确保离页立即停播释放解码器；
 * 系统内存吃紧（onTrimMemory）或插件更新/卸载时立即清空释放。
 */
object PluginViewPool {
    private val NON_REUSABLE = setOf(
        "official.tv",
        "official.ktv",
        "official.live",
        "official.douyin",
    )

    private data class Entry(
        val plugin: AioFeaturePlugin,
        val view: PluginFocusHostLayout,
    )

    private val lru = LinkedHashMap<String, Entry>(4, 0.75f, true)

    fun isReusable(pluginId: String): Boolean = pluginId !in NON_REUSABLE

    @Synchronized
    internal fun take(pluginId: String): PluginFocusHostLayout? = lru.remove(pluginId)?.view

    @Synchronized
    internal fun put(pluginId: String, plugin: AioFeaturePlugin, view: PluginFocusHostLayout, maxSize: Int) {
        lru.remove(pluginId)
        lru[pluginId] = Entry(plugin, view)
        while (lru.size > maxSize.coerceAtLeast(1)) {
            val eldest = lru.entries.iterator().next()
            lru.remove(eldest.key)
            runCatching { eldest.value.plugin.onDestroy() }
        }
    }

    @Synchronized
    internal fun evictWithoutDestroy(pluginId: String): AioFeaturePlugin? = lru.remove(pluginId)?.plugin

    @Synchronized
    fun evict(pluginId: String) {
        val removed = lru.remove(pluginId) ?: return
        val plugin = removed.plugin
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            runCatching { plugin.onDestroy() }
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { plugin.onDestroy() }
            }
        }
    }

    @Synchronized
    fun clearAll() {
        val items = lru.values.map { it.plugin }
        lru.clear()
        if (items.isEmpty()) return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            items.forEach { runCatching { it.onDestroy() } }
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                items.forEach { runCatching { it.onDestroy() } }
            }
        }
    }
}

/**
 * 宿主与外置插件（无论是纯 View 还是嵌套 ComposeView）之间的 D-Pad 双向焦点桥：
 * - 顶栏按 ↓ 时通过 [focusFirstChild] 精准落入插件首个可聚焦控件，避免跳焦或卡死在顶栏；
 * - 插件内部在最顶部按 ↑ 时若插件内已无上方可聚焦控件，自动将焦点平滑交回宿主顶栏。
 */
internal class PluginFocusHostLayout(
    context: Context,
    var onReturnToNavCallback: () -> Unit,
) : FrameLayout(context) {

    init {
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        isFocusable = false
    }

    fun focusFirstChild(): Boolean {
        val first = findFirstFocusable(this)
        if (first != null && first.requestFocus()) return true
        return requestFocus(View.FOCUS_DOWN)
    }

    private fun findFirstFocusable(view: View): View? {
        if (!view.isShown) return null
        if (view !== this && view.isFocusable && view.width > 0 && view.height > 0) {
            // 嵌套 ComposeView 自身不可直接算叶子节点，尝试让其内部寻找焦点
            if (view is ViewGroup && view.childCount > 0) {
                for (i in 0 until view.childCount) {
                    val found = findFirstFocusable(view.getChildAt(i))
                    if (found != null) return found
                }
            }
            return view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findFirstFocusable(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        val next = super.focusSearch(focused, direction)
        if (direction == View.FOCUS_UP && (next == null || !isDescendant(next))) {
            post {
                clearFocus()
                onReturnToNavCallback()
            }
            return focused
        }
        return next
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val dir = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                else -> 0
            }
            if (dir != 0) {
                val prevFocus = findFocus()
                // 若当前焦点在纯原生 View（如壁纸等 SDK v1 纯 View 插件，非嵌套 ComposeView），
                // 由容器亲自执行一次精准 focusSearch 并消费事件返回 true，彻底杜绝 Compose 与 View 双重移焦导致按一次跳两格！
                val isNativeViewLeaf = prevFocus != null &&
                    !prevFocus.javaClass.name.contains("ComposeView", ignoreCase = true)
                if (isNativeViewLeaf) {
                    val next = super.focusSearch(prevFocus, dir)
                    if (next != null && isDescendant(next) && next !== prevFocus) {
                        if (next.requestFocus()) return true
                    }
                    if (dir == View.FOCUS_UP && (next == null || !isDescendant(next))) {
                        clearFocus()
                        onReturnToNavCallback()
                        return true
                    }
                    // 边界处直接消费，避免冒泡给外层 Compose 乱跳焦点
                    return true
                }

                // 嵌套 ComposeView 插件（动漫 / B站 / 红果 / 资源库等）
                val handled = super.dispatchKeyEvent(event)
                if (!handled && dir == View.FOCUS_UP) {
                    clearFocus()
                    onReturnToNavCallback()
                    return true
                }
                return handled
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isDescendant(view: View): Boolean {
        var cur: Any? = view
        while (cur is View) {
            if (cur === this) return true
            cur = cur.parent
        }
        return false
    }
}

private val SELF_MANAGED_IMMERSIVE_PLUGINS = setOf(
    "official.anime",
    "official.music",
    "official.bili",
    "official.hongguo",
    "official.ktv",
    "official.tv",
)
