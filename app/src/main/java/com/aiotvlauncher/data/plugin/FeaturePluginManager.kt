package com.aiotvlauncher.data.plugin

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioPluginManifest
import com.aiotvlauncher.ui.shell.HomeTab
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 功能插件统一管理器（v1.3.0 真·外置插件化引擎）。
 *
 * - **主壳极简底座**：仅保留 `应用 / 影视 / 设置` 3 个核心 Tab；商店、动漫、直播、音乐、B站、A站、
 *   抖音、红果、短剧、阅读全部剥离至独立 GitHub 插件仓库（`debby97cheer/aiotv-plugins`），
 *   本地 APK 不再内置这些功能代码。
 * - **在线安装与网络自适应**：拉取 `registry.json` 与下载 `.apk` 插件包时，自动在「GitHub 直连」与
 *   多条国内加速镜像（`gh-proxy.com` / `ghfast.top` / `mirror.ghproxy.com`）间探测并记住最快可用线路。
 * - **动态加载与真实卸载**：校验 SHA-256 与 `assets/aiotv-plugin.json` 后落盘至私有目录，
 *   在 Android 14+ 以只读副本交给 `DexClassLoader` 实例化 [AioFeaturePlugin] 并动态挂载顶栏 Tab；
 *   卸载时直接删除磁盘 `.apk` 与 dex 缓存。
 */
object FeaturePluginManager {

    private const val TAG = "FeaturePlugins"
    private const val PREF = "aiotv_feature_plugins"
    private const val K_DISABLED_EXTERNAL = "disabled_external"
    private const val K_EXTERNAL_ORDER = "external_order"
    private const val K_REGISTRY_URL = "registry_url"
    private const val K_PLUGIN_SOURCES = "plugin_github_sources"
    private const val MANIFEST_ENTRY = "assets/aiotv-plugin.json"
    /** 小于 4MB 的轻量插件可在冷启动首屏稳定后低优先级后台静默预热，实现点击 0ms 秒开。 */
    private const val LIGHT_PLUGIN_PREWARM_MAX_BYTES = 4L * 1024L * 1024L

    const val DEFAULT_REGISTRY_URL =
        "https://raw.githubusercontent.com/debby97cheer/aiotv-plugins/main/registry.json"

    /** 网络路由候选前缀：优先国内高速镜像，直连自动兜底；命中后记住当前最优通道，慢镜自动切换。 */
    private val MIRROR_PREFIXES = listOf(
        "https://gh-proxy.com/",
        "https://gh-proxy.org/",
        "https://hk.gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
        "https://mirror.ghproxy.com/",
        "", // GitHub 直连
    )

    /** 单个插件下载任务状态。 */
    enum class DownloadStatus { DOWNLOADING, PAUSED, INSTALLING, FAILED }

    data class PluginDownloadTask(
        val info: RemotePluginInfo,
        val status: DownloadStatus,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = info.sizeBytes,
        val speedBytesPerSec: Long = 0L,
        val channelLabel: String = "",
        val currentPrefix: String = "",
        val error: String? = null,
    ) {
        val progress: Int
            get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99) else -1
    }

    /** 核心底座常驻 Tab（极简默认保留：应用、影视、我的、设置）。 */
    val CORE_TABS: Set<HomeTab> = setOf(
        HomeTab.APPS,
        HomeTab.MEDIA,
        HomeTab.LIBRARY,
        HomeTab.SETTINGS,
    )

    /** 远程在线插件目录条目（来自 GitHub 插件仓库 `registry.json`）。 */
    data class RemotePluginInfo(
        val id: String,
        val name: String,
        val tabLabel: String,
        val category: String,
        val version: String,
        val description: String,
        val author: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String,
        val minApiVersion: Int = 1,
    )

    /** 全 GitHub 搜索发现的第三方社区插件仓库信息。 */
    data class CommunityRepoInfo(
        val fullName: String,
        val name: String,
        val owner: String,
        val description: String,
        val stars: Int,
        val defaultBranch: String,
        val updatedAt: String,
        val htmlUrl: String,
    )

    data class ExternalPluginEntry(
        val manifest: AioPluginManifest,
        val filePath: String,
        val enabled: Boolean,
        val loadError: String? = null,
    )

    /** 本地已安装并扫描到的功能插件列表（含官方在线安装与第三方侧载）。 */
    var externalPlugins by mutableStateOf<List<ExternalPluginEntry>>(emptyList())
        private set

    /** 从在线 GitHub 插件仓库拉取的官方/社区插件市场清单。 */
    var remoteCatalog by mutableStateOf<List<RemotePluginInfo>>(emptyList())
        private set

    /** 全 GitHub 搜索发现的社区插件仓库列表。 */
    var communityRepos by mutableStateOf<List<CommunityRepoInfo>>(emptyList())
        private set

    /** 第三方社区插件检测到的新版本映射（pluginId -> RemotePluginInfo）。 */
    var communityUpdates by mutableStateOf<Map<String, RemotePluginInfo>>(emptyMap())
        private set

    /** 社区发现搜索状态/错误提示。 */
    var communityError by mutableStateOf<String?>(null)
        private set

    /** 当前生效的网络通道名称（如「国内镜像 gh-proxy.com」或「GitHub 直连」）。 */
    var activeChannelLabel by mutableStateOf("未连接")
        private set

    /** 最近一次拉取在线仓库的状态或错误信息。 */
    var registryError by mutableStateOf<String?>(null)
        private set

    /** 当前正在下载安装的插件 ID 与进度（兼容旧调用方，并发下载以 [downloadTasks] 为准）。 */
    var downloadingPluginId by mutableStateOf<String?>(null)
        private set
    var downloadProgress by mutableStateOf(0)
        private set

    /** 多插件并发下载任务表（pluginId -> PluginDownloadTask），支持同时下载多个插件、暂停续传、换源与取消。 */
    var downloadTasks by mutableStateOf<Map<String, PluginDownloadTask>>(emptyMap())
        private set

    private val downloadTaskLock = Any()
    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val activeDownloadCalls = ConcurrentHashMap<String, okhttp3.Call>()
    private val pausedPluginIds = ConcurrentHashMap<String, Boolean>()
    private val skippedMirrorPrefixes = ConcurrentHashMap<String, MutableSet<String>>()
    private val pluginDlScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sharedDownloadClient: okhttp3.OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 当前配置的插件仓库地址。 */
    var registryUrl by mutableStateOf(DEFAULT_REGISTRY_URL)
        private set

    @Volatile
    private var preferredPrefix: String = MIRROR_PREFIXES.first()

    /** 已实例化的插件对象表（id -> AioFeaturePlugin）及其 APK 路径 / 类加载器，供挂载独立资源与 .so 使用。 */
    private val instances = LinkedHashMap<String, AioFeaturePlugin>()
    private val pluginApkPaths = LinkedHashMap<String, String>()
    private val pluginClassLoaders = LinkedHashMap<String, ClassLoader>()
    private val pluginResourcesCache = LinkedHashMap<String, Pair<AssetManager, Resources>>()
    /** 并发加载去重表：预热与用户点击命中同一插件时共用同一个 Deferred，绝不重复跑 DexClassLoader。 */
    private val inFlightLoads = ConcurrentHashMap<String, Deferred<Result<AioFeaturePlugin>>>()
    @Volatile
    private var idlePrewarmJob: Job? = null

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var inited = false

    private val pluginIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        if (inited) return
        synchronized(this) {
            if (inited) return
            val app = context.applicationContext
            appCtx = app
            val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            registryUrl = sp.getString(K_REGISTRY_URL, DEFAULT_REGISTRY_URL)
                ?.trim()?.ifBlank { DEFAULT_REGISTRY_URL } ?: DEFAULT_REGISTRY_URL
            inited = true
        }
        // 后台 IO 线程异步扫描、解压 .so 与 DexClassLoader 实例化，绝不阻塞主线程引发重型插件冷启动 ANR
        val app = context.applicationContext
        pluginIoScope.launch {
            runCatching { scanExternalPlugins(app) }
        }
    }

    /** 仅核心底座 Tab（应用、影视、设置）常驻内置顶栏；其余全部由外置在线插件动态挂载。 */
    fun isTabInstalled(tab: HomeTab): Boolean = tab in CORE_TABS

    /** 历史 Tab 枚举到官方外置插件 ID 的映射（供全局搜索/旧深链兼容跳转）。 */
    fun pluginIdForLegacyTab(tab: HomeTab): String? = when (tab) {
        HomeTab.STORE -> "official.store"
        HomeTab.ANIME -> "official.anime"
        HomeTab.LIVE -> "official.live"
        HomeTab.MUSIC -> "official.music"
        HomeTab.BILI -> "official.bili"
        HomeTab.ACFUN -> "official.acfun"
        HomeTab.DOUYIN -> "official.douyin"
        HomeTab.HONGGUO -> "official.hongguo"
        HomeTab.DRAMA -> "official.drama"
        HomeTab.READER -> "official.reader"
        else -> null
    }

    fun setRegistryUrl(context: Context, url: String) {
        val clean = url.trim().ifBlank { DEFAULT_REGISTRY_URL }
        registryUrl = clean
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(K_REGISTRY_URL, clean).apply()
    }

    /** 外部插件存放目录：优先应用私有 `filesDir/feature_plugins`（免存储权限、卸载干净），同时兼容扫描 `/sdcard/NextTV/plugins`。 */
    fun internalPluginDir(context: Context): File =
        File(context.applicationContext.filesDir, "feature_plugins").also { it.mkdirs() }

    fun externalSdcardPluginDir(): File? = runCatching {
        @Suppress("DEPRECATION")
        File(Environment.getExternalStorageDirectory(), "NextTV/plugins")
    }.getOrNull()

    /** 仅返回顶栏展示所需的 `(id, tabLabel)` 列表，不触发 DexClassLoader 实例化（冷启动 15ms 秒出）。 */
    fun activeExternalTabPairs(): List<Pair<String, String>> =
        externalPlugins.filter { it.enabled && it.loadError == null }
            .map { it.manifest.id to it.manifest.tabLabel }

    fun hasEnabledPlugin(pluginId: String): Boolean =
        externalPlugins.any { it.manifest.id == pluginId && it.enabled && it.loadError == null }

    /**
     * 检查插件是否已安装（不要求在顶栏显示）：
     * 适用于 `official.asr` 等后台能力型插件，用户可隐藏顶栏 Tab 但依然在播放器中使用离线语音字幕。
     */
    fun hasInstalledPlugin(pluginId: String): Boolean =
        externalPlugins.any { it.manifest.id == pluginId && it.loadError == null }

    /**
     * 同步按需加载并返回指定已安装插件的 ClassLoader（含 `.so` 原生库路径），
     * 供宿主后台能力模块（如离线语音字幕）无耦合调用插件引擎。
     */
    fun loadPluginClassLoaderSync(context: Context, pluginId: String): Result<ClassLoader> {
        synchronized(instances) { pluginClassLoaders[pluginId] }?.let { return Result.success(it) }
        val app = context.applicationContext
        if (externalPlugins.isEmpty()) {
            runCatching { scanExternalPlugins(app) }
        }
        val entry = externalPlugins.firstOrNull { it.manifest.id == pluginId && it.loadError == null }
            ?: return Result.failure(IllegalStateException("未安装插件 $pluginId"))
        val file = File(entry.filePath)
        if (!file.isFile) {
            return Result.failure(IllegalStateException("插件文件不存在：${file.name}"))
        }
        return runCatching {
            val inst = instantiatePlugin(app, file, entry.manifest)
            synchronized(instances) {
                instances[pluginId] = inst
                pluginClassLoaders[pluginId]
            } ?: error("插件 $pluginId 类加载器初始化失败")
        }
    }

    fun pluginTabLabel(pluginId: String): String =
        externalPlugins.firstOrNull { it.manifest.id == pluginId }?.manifest?.tabLabel ?: pluginId

    fun activeExternalPlugins(): List<AioFeaturePlugin> = synchronized(instances) {
        externalPlugins.filter { it.enabled && it.loadError == null }.mapNotNull { instances[it.manifest.id] }
    }

    fun externalPluginById(id: String): AioFeaturePlugin? = synchronized(instances) { instances[id] }

    /**
     * 按需懒加载单个插件实例（带并发去重）：
     * - 命中内存缓存：0ms 立即返回；
     * - 若后台预热/悬停预热正在加载同一插件：直接复用并等待其完成，绝不重复执行 DexClassLoader；
     * - 首次点进该 Tab：在后台 IO 线程单独执行 DexClassLoader + .so 缓存校验 + 反射实例化。
     */
    suspend fun ensurePluginInstance(context: Context, pluginId: String): Result<AioFeaturePlugin> {
        synchronized(instances) { instances[pluginId] }?.let { return Result.success(it) }
        val app = context.applicationContext
        val deferred = inFlightLoads.computeIfAbsent(pluginId) {
            pluginIoScope.async {
                try {
                    synchronized(instances) { instances[pluginId] }?.let { return@async Result.success(it) }
                    val entry = externalPlugins.firstOrNull { it.manifest.id == pluginId && it.enabled }
                        ?: return@async Result.failure(IllegalStateException("插件 $pluginId 未安装或已停用"))
                    val file = File(entry.filePath)
                    if (!file.isFile) {
                        return@async Result.failure(IllegalStateException("插件文件不存在：${file.name}"))
                    }
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    ensureLegacyBridgeInit(app, pluginId)
                    val res = runCatching { instantiatePlugin(app, file, entry.manifest) }
                    res.onSuccess { inst ->
                        synchronized(instances) { instances[pluginId] = inst }
                        Log.i(TAG, "插件 $pluginId 加载完成，耗时 ${android.os.SystemClock.elapsedRealtime() - t0}ms")
                    }.onFailure { err ->
                        Log.w(TAG, "按需加载功能插件 $pluginId 失败：${err.message}", err)
                    }
                    res
                } finally {
                    inFlightLoads.remove(pluginId)
                }
            }
        }
        return deferred.await()
    }

    /**
     * 悬停/预判预热：当遥控器焦点移到顶栏某个插件胶囊上时，提前在后台 IO 线程启动加载，
     * 等用户按下确认键时直接命中缓存或只剩极短尾程耗时。
     */
    fun prewarmPlugin(context: Context, pluginId: String) {
        if (synchronized(instances) { instances.containsKey(pluginId) }) return
        if (inFlightLoads.containsKey(pluginId)) return
        val app = context.applicationContext
        pluginIoScope.launch {
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                ensurePluginInstance(app, pluginId)
            }
        }
    }

    /** 已按需完成桥接初始化的官方插件 ID 集合（每个进程生命周期最多初始化一次）。 */
    private val legacyBridgeInited = ConcurrentHashMap.newKeySet<String>()

    /**
     * 按需懒初始化老官方插件复用的宿主数据层（原在冷启动时全量初始化，导致冷启动额外读盘与发网）。
     * 只有当用户实际加载对应插件时才初始化一次。
     */
    private fun ensureLegacyBridgeInit(app: Context, pluginId: String) {
        if (!legacyBridgeInited.add(pluginId)) return
        runCatching {
            when (pluginId) {
                "official.bili" -> {
                    com.aiotvlauncher.data.bili.BiliApi.init(app)
                    pluginIoScope.launch { runCatching { com.aiotvlauncher.data.bili.BiliApi.warmup() } }
                }
                "official.acfun" -> {
                    com.aiotvlauncher.data.acfun.AcFunApi.init(app)
                    pluginIoScope.launch { runCatching { com.aiotvlauncher.data.acfun.AcFunApi.ensureVisitor() } }
                }
                "official.douyin" -> {
                    com.aiotvlauncher.data.douyin.DouyinApi.init(app)
                    pluginIoScope.launch { runCatching { com.aiotvlauncher.data.douyin.DouyinApi.ensureSession() } }
                }
                "official.music" -> {
                    com.aiotvlauncher.data.music.LxScriptCatalog.init(app)
                    com.aiotvlauncher.data.music.MusicSourceStore.init(app)
                    com.aiotvlauncher.data.music.MusicLibrary.init(app)
                    com.aiotvlauncher.data.music.MusicPlayer.init(app)
                    com.aiotvlauncher.data.music.NeteaseStore.init(app)
                    com.aiotvlauncher.data.music.RadMusicPrefs.init(app)
                }
                "official.reader" -> {
                    com.aiotvlauncher.data.reader.ReaderSettings.init(app)
                    com.aiotvlauncher.data.reader.ReaderHub.init(app)
                    com.aiotvlauncher.data.reader.ChapterCache.init(app)
                    runCatching { com.aiotvlauncher.data.reader.BuiltinSources.ensureImported(app) }
                }
                "official.drama", "official.hongguo" -> {
                    com.aiotvlauncher.data.drama.DramaHub.init(app)
                    com.aiotvlauncher.data.drama.DramaDownloader.init(app)
                }
                "official.store" -> {
                    com.aiotvlauncher.data.store.StoreMirrors.init(app)
                }
                "official.anime" -> {
                    com.aiotvlauncher.data.anime.AnimeSettings.init(app)
                }
            }
        }
    }

    /**
     * 冷启动首屏稳定后的低优先级错峰预热：
     * - 对 ≤4MB 的轻量插件逐个静默预热 DexClassLoader，避免内存峰值且点击秒开；
     * - 对 >4MB 的重型插件（如 28MB KTV）仅提前准备好 `.so` 与缓存目录，避免冷启动吃爆低配机内存。
     */
    private fun scheduleIdlePrewarm(app: Context, entries: List<ExternalPluginEntry>) {
        idlePrewarmJob?.cancel()
        val enabledList = entries.filter { it.enabled && it.loadError == null }
        if (enabledList.isEmpty()) return
        idlePrewarmJob = pluginIoScope.launch {
            delay(3_500)
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            for (entry in enabledList) {
                val id = entry.manifest.id
                if (synchronized(instances) { instances.containsKey(id) }) continue
                val file = File(entry.filePath)
                if (!file.isFile) continue
                if (file.length() <= LIGHT_PLUGIN_PREWARM_MAX_BYTES) {
                    runCatching { ensurePluginInstance(app, id) }
                    delay(250)
                } else {
                    // 重型插件先静默做好 .so 解压与（仅 API 34+）只读副本，点开时省掉全部磁盘 I/O
                    runCatching {
                        val cacheKey = "${id.hashCode()}_${file.lastModified()}"
                        val loadFile = prepareLoadableApk(app, file, cacheKey)
                        extractNativeLibs(app, loadFile, cacheKey)
                    }
                    delay(250)
                }
            }
        }
    }

    /**
     * 拉取在线插件仓库清单（自动在直连 GitHub 与多个国内镜像间按网络情况切换）。
     */
    suspend fun fetchRemoteCatalog(context: Context): Result<List<RemotePluginInfo>> = withContext(Dispatchers.IO) {
        init(context)
        val rawUrl = registryUrl.ifBlank { DEFAULT_REGISTRY_URL }
        val candidates = buildCandidateUrls(rawUrl)
        val client = buildHttpClient(connectSec = 8, readSec = 15)
        var lastErr = "无法连接插件仓库"
        for ((prefix, targetUrl) in candidates) {
            try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "AioTVLauncher-PluginClient/1.3")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code} ($targetUrl)"
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    val list = parseRegistryJson(body)
                    if (list.isNotEmpty()) {
                        preferredPrefix = prefix
                        activeChannelLabel = labelForPrefix(prefix)
                        remoteCatalog = list
                        registryError = null
                        Log.i(TAG, "拉取在线插件仓库成功：${list.size} 个插件（通道：$activeChannelLabel）")
                        return@withContext Result.success(list)
                    } else {
                        lastErr = "插件清单为空"
                    }
                }
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}: ${t.message}"
                Log.w(TAG, "拉取插件清单失败 [$targetUrl]：$lastErr")
            }
        }
        registryError = lastErr
        Result.failure(IllegalStateException(lastErr))
    }

    private fun partFileFor(app: Context, pluginId: String): File =
        File(app.cacheDir, "plug_dl_${pluginId.hashCode()}.apk.part")

    private fun updateDownloadTask(pluginId: String, task: PluginDownloadTask?) {
        synchronized(downloadTaskLock) {
            val next = LinkedHashMap(downloadTasks)
            if (task == null) next.remove(pluginId) else next[pluginId] = task
            downloadTasks = next
            val active = next.values.firstOrNull {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.INSTALLING
            }
            downloadingPluginId = active?.info?.id
            downloadProgress = active?.progress ?: 0
        }
    }

    /**
     * 启动或继续下载指定插件（支持多插件并发下载、HTTP Range 断点续传、实时测速与低速自动切镜）。
     */
    fun startOrResumeDownload(
        context: Context,
        info: RemotePluginInfo,
        onComplete: ((Result<AioPluginManifest>) -> Unit)? = null,
    ) {
        val app = context.applicationContext
        val existing = downloadTasks[info.id]
        if (existing != null && (existing.status == DownloadStatus.DOWNLOADING || existing.status == DownloadStatus.INSTALLING)) {
            return
        }
        pausedPluginIds.remove(info.id)
        activeDownloadJobs.remove(info.id)?.cancel()
        activeDownloadCalls.remove(info.id)?.cancel()

        val partFile = partFileFor(app, info.id)
        val initialBytes = if (partFile.isFile) partFile.length() else 0L
        updateDownloadTask(
            info.id,
            PluginDownloadTask(
                info = info,
                status = DownloadStatus.DOWNLOADING,
                downloadedBytes = initialBytes,
                totalBytes = info.sizeBytes.coerceAtLeast(initialBytes),
                channelLabel = "测速选源中…",
            ),
        )

        val job = pluginDlScope.launch {
            val res = executeResumableDownload(app, info)
            if (pausedPluginIds[info.id] == true) return@launch
            if (res.isSuccess) {
                skippedMirrorPrefixes.remove(info.id)
                updateDownloadTask(info.id, null)
            } else {
                val errMsg = res.exceptionOrNull()?.message ?: "下载失败"
                val cur = downloadTasks[info.id]
                if (cur != null) {
                    updateDownloadTask(
                        info.id,
                        cur.copy(
                            status = DownloadStatus.FAILED,
                            speedBytesPerSec = 0L,
                            error = errMsg,
                        ),
                    )
                }
            }
            if (onComplete != null) {
                withContext(Dispatchers.Main) { onComplete(res) }
            }
        }
        activeDownloadJobs[info.id] = job
    }

    /** 暂停下载：立即中断当前网络流，保留 `.part` 临时文件供后续 HTTP Range 断点续传。 */
    fun pauseDownload(pluginId: String) {
        pausedPluginIds[pluginId] = true
        activeDownloadCalls.remove(pluginId)?.cancel()
        activeDownloadJobs.remove(pluginId)?.cancel()
        val cur = downloadTasks[pluginId] ?: return
        if (cur.status == DownloadStatus.DOWNLOADING) {
            updateDownloadTask(
                pluginId,
                cur.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, error = null),
            )
        }
    }

    /** 取消下载：立即中断网络流、清理 `.part` 临时文件并移除下载任务。 */
    fun cancelDownload(context: Context, pluginId: String) {
        pausedPluginIds.remove(pluginId)
        skippedMirrorPrefixes.remove(pluginId)
        activeDownloadCalls.remove(pluginId)?.cancel()
        activeDownloadJobs.remove(pluginId)?.cancel()
        runCatching { partFileFor(context.applicationContext, pluginId).delete() }
        updateDownloadTask(pluginId, null)
    }

    /** 手动跳过当前慢速镜像，保留已下载进度并立即切换下一个候选镜像断点续传。 */
    fun switchMirrorAndRetry(
        context: Context,
        pluginId: String,
        onComplete: ((Result<AioPluginManifest>) -> Unit)? = null,
    ) {
        val cur = downloadTasks[pluginId] ?: return
        val skipped = skippedMirrorPrefixes.getOrPut(pluginId) { ConcurrentHashMap.newKeySet() }
        if (cur.currentPrefix.isNotEmpty() || cur.channelLabel.isNotBlank()) {
            skipped += cur.currentPrefix
        }
        if (skipped.size >= MIRROR_PREFIXES.size) skipped.clear()
        pausedPluginIds.remove(pluginId)
        activeDownloadCalls.remove(pluginId)?.cancel()
        activeDownloadJobs.remove(pluginId)?.cancel()
        updateDownloadTask(
            pluginId,
            cur.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, error = null),
        )
        startOrResumeDownload(context, cur.info, onComplete)
    }

    /**
     * 从在线插件仓库下载并安装指定插件（挂起兼容入口，内部复用可断点续传/自动切镜引擎）。
     */
    suspend fun installRemotePlugin(
        context: Context,
        info: RemotePluginInfo,
    ): Result<AioPluginManifest> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        pausedPluginIds.remove(info.id)
        val partFile = partFileFor(app, info.id)
        val initialBytes = if (partFile.isFile) partFile.length() else 0L
        updateDownloadTask(
            info.id,
            PluginDownloadTask(
                info = info,
                status = DownloadStatus.DOWNLOADING,
                downloadedBytes = initialBytes,
                totalBytes = info.sizeBytes.coerceAtLeast(initialBytes),
                channelLabel = "连接中…",
            ),
        )
        try {
            val res = executeResumableDownload(app, info)
            if (res.isSuccess) {
                skippedMirrorPrefixes.remove(info.id)
                updateDownloadTask(info.id, null)
            } else if (pausedPluginIds[info.id] != true) {
                updateDownloadTask(info.id, null)
            }
            res
        } finally {
            activeDownloadCalls.remove(info.id)
        }
    }

    private suspend fun executeResumableDownload(
        app: Context,
        info: RemotePluginInfo,
    ): Result<AioPluginManifest> {
        val allCandidates = buildCandidateUrls(info.downloadUrl)
        val skipped = skippedMirrorPrefixes[info.id].orEmpty()
        val candidates = allCandidates.filterNot { it.first in skipped }.ifEmpty {
            skippedMirrorPrefixes.remove(info.id)
            allCandidates
        }
        val partFile = partFileFor(app, info.id)
        var lastErr = "所有镜像与直连均下载失败"

        for ((idx, pair) in candidates.withIndex()) {
            val (prefix, url) = pair
            if (pausedPluginIds[info.id] == true) {
                return Result.failure(IllegalStateException("已暂停"))
            }
            val channelName = labelForPrefix(prefix)
            val existingLen = if (partFile.isFile) partFile.length() else 0L
            // 若已有完整文件直接走校验，免去无意义 Range 416
            if (info.sizeBytes > 0L && existingLen == info.sizeBytes) {
                val quickInstall = verifyAndInstallPart(app, info, partFile, prefix)
                if (quickInstall.isSuccess) return quickInstall
                runCatching { partFile.delete() }
            }
            val resumeFrom = if (partFile.isFile && (info.sizeBytes <= 0L || partFile.length() < info.sizeBytes)) {
                partFile.length()
            } else {
                0L
            }
            updateDownloadTask(
                info.id,
                PluginDownloadTask(
                    info = info,
                    status = DownloadStatus.DOWNLOADING,
                    downloadedBytes = resumeFrom,
                    totalBytes = info.sizeBytes.coerceAtLeast(resumeFrom),
                    speedBytesPerSec = 0L,
                    channelLabel = channelName,
                    currentPrefix = prefix,
                ),
            )
            try {
                val rb = Request.Builder()
                    .url(url)
                    .header("User-Agent", "AioTVLauncher-PluginClient/1.3")
                    .get()
                if (resumeFrom > 0L) {
                    rb.header("Range", "bytes=$resumeFrom-")
                }
                val call = sharedDownloadClient.newCall(rb.build())
                activeDownloadCalls[info.id] = call
                call.execute().use { resp ->
                    if (resp.code == 416) {
                        // 本地 .part 超过远端长度，删掉从头重下
                        runCatching { partFile.delete() }
                        lastErr = "断点偏移失效，已自动重置"
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code} ($channelName)"
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastErr = "空响应体 ($channelName)"
                        return@use
                    }
                    val isPartial = resp.code == 206 && resumeFrom > 0L
                    val contentLen = body.contentLength()
                    val total = when {
                        isPartial && contentLen > 0L -> resumeFrom + contentLen
                        contentLen > 0L -> contentLen
                        else -> info.sizeBytes
                    }
                    var copied = if (isPartial) resumeFrom else 0L
                    var lastTickAt = android.os.SystemClock.elapsedRealtime()
                    var lastTickBytes = copied
                    var slowStreakMs = 0L
                    val startedAt = lastTickAt
                    val hasMoreMirrors = idx < candidates.lastIndex

                    body.byteStream().use { input ->
                        java.io.FileOutputStream(partFile, isPartial).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                if (pausedPluginIds[info.id] == true) {
                                    out.flush()
                                    return Result.failure(IllegalStateException("已暂停"))
                                }
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                val now = android.os.SystemClock.elapsedRealtime()
                                val dt = now - lastTickAt
                                if (dt >= 500L) {
                                    val deltaBytes = (copied - lastTickBytes).coerceAtLeast(0L)
                                    val speed = (deltaBytes * 1000L) / dt.coerceAtLeast(1L)
                                    lastTickAt = now
                                    lastTickBytes = copied
                                    updateDownloadTask(
                                        info.id,
                                        PluginDownloadTask(
                                            info = info,
                                            status = DownloadStatus.DOWNLOADING,
                                            downloadedBytes = copied,
                                            totalBytes = total.coerceAtLeast(copied),
                                            speedBytesPerSec = speed,
                                            channelLabel = channelName,
                                            currentPrefix = prefix,
                                        ),
                                    )
                                    // 低速自动切镜：建立连接 4 秒后，若连续 6 秒均速 < 40 KB/s 且仍有备用镜像，自动切下一条线路断点续传
                                    if (hasMoreMirrors && now - startedAt > 4_000L) {
                                        if (speed < 40L * 1024L) {
                                            slowStreakMs += dt
                                            if (slowStreakMs >= 6_000L) {
                                                out.flush()
                                                call.cancel()
                                                throw java.io.IOException("节点限速(${speed / 1024}KB/s)，自动切换更快镜像")
                                            }
                                        } else {
                                            slowStreakMs = 0L
                                        }
                                    }
                                }
                            }
                            out.flush()
                        }
                    }

                    updateDownloadTask(
                        info.id,
                        PluginDownloadTask(
                            info = info,
                            status = DownloadStatus.INSTALLING,
                            downloadedBytes = copied,
                            totalBytes = total.coerceAtLeast(copied),
                            speedBytesPerSec = 0L,
                            channelLabel = channelName,
                            currentPrefix = prefix,
                        ),
                    )
                    val installed = verifyAndInstallPart(app, info, partFile, prefix)
                    if (installed.isSuccess) {
                        return installed
                    } else {
                        lastErr = installed.exceptionOrNull()?.message ?: "校验失败"
                        runCatching { partFile.delete() }
                    }
                }
            } catch (t: Throwable) {
                if (pausedPluginIds[info.id] == true || t is kotlinx.coroutines.CancellationException) {
                    return Result.failure(IllegalStateException("已暂停"))
                }
                lastErr = "$channelName: ${t.message ?: t.javaClass.simpleName}"
                Log.w(TAG, "下载插件 ${info.id} 失败 [$url]：$lastErr")
            } finally {
                activeDownloadCalls.remove(info.id)
            }
        }
        return Result.failure(IllegalStateException(lastErr))
    }

    private fun verifyAndInstallPart(
        app: Context,
        info: RemotePluginInfo,
        partFile: File,
        prefix: String,
    ): Result<AioPluginManifest> {
        if (info.sha256.isNotBlank()) {
            val digest = MessageDigest.getInstance("SHA-256")
            partFile.inputStream().use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(info.sha256, ignoreCase = true)) {
                return Result.failure(IllegalStateException("SHA-256 校验不匹配"))
            }
        }
        val manifest = readManifest(partFile)
            ?: return Result.failure(IllegalStateException("无效的插件包（缺少 assets/aiotv-plugin.json）"))
        val safeName = manifest.id.replace(Regex("[^a-zA-Z0-9._-]"), "_") + ".apk"
        val dest = File(internalPluginDir(app), safeName)
        partFile.copyTo(dest, overwrite = true)
        runCatching { partFile.delete() }
        // 覆盖更新已有插件时清掉旧的懒加载实例与 View 缓存池，主线程去重销毁，下次打开加载新版本
        releasePluginResources(listOf(manifest.id), clearClassLoader = true)
        preferredPrefix = prefix
        activeChannelLabel = labelForPrefix(prefix)
        removeDisabledFlag(app, manifest.id)
        scanExternalPlugins(app)
        Log.i(TAG, "在线安装插件成功：${manifest.id} v${manifest.version}（通道：$activeChannelLabel）")
        return Result.success(manifest)
    }

    /**
     * 轻量扫描本地私有目录与 `/sdcard/NextTV/plugins`：
     * **仅读取每个 APK 内的 `assets/aiotv-plugin.json`（~500 字节），绝不在冷启动时执行 DexClassLoader！**
     * 所有插件 Tab 在启动 15ms 内即刻显示在顶栏，真正点击进入某个插件时再由 [ensurePluginInstance] 按需加载。
     */
    fun scanExternalPlugins(context: Context): List<ExternalPluginEntry> {
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val disabled = sp.getString(K_DISABLED_EXTERNAL, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val dirs = listOfNotNull(
            internalPluginDir(app),
            externalSdcardPluginDir()?.takeIf { it.isDirectory },
        ).distinctBy { it.absolutePath }

        val files = dirs.flatMap { d ->
            d.listFiles { f -> f.isFile && (f.name.endsWith(".apk", true) || f.name.endsWith(".aiotv-plug", true)) }
                ?.toList().orEmpty()
        }.distinctBy { it.name.lowercase() }

        val entries = ArrayList<ExternalPluginEntry>(files.size)
        val activeIds = HashSet<String>()

        for (file in files) {
            val manifest = readManifest(file) ?: continue
            val isEnabled = manifest.id !in disabled
            entries += ExternalPluginEntry(manifest, file.absolutePath, enabled = isEnabled, loadError = null)
            if (isEnabled) activeIds += manifest.id
        }

        val savedOrder = sp.getString(K_EXTERNAL_ORDER, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val orderRank = savedOrder.withIndex().associate { (i, id) -> id to i }
        val sortedEntries = entries.sortedWith(
            compareBy<ExternalPluginEntry> { orderRank[it.manifest.id] ?: Int.MAX_VALUE }
                .thenBy { it.manifest.tabLabel },
        )

        // 仅清理已卸载或被停用的旧实例；已按需加载且仍启用的实例继续复用
        val stale = synchronized(instances) { instances.keys.filter { it !in activeIds } }
        if (stale.isNotEmpty()) {
            releasePluginResources(stale, clearClassLoader = true)
        }
        externalPlugins = sortedEntries
        Log.i(TAG, "轻量扫描功能插件完成：共 ${sortedEntries.size} 个，已启用 ${activeIds.size} 个（按需懒加载 + 空闲预热）")
        // 若用户将某个扩展插件设为「启动默认页面」，第一时间最高优先级抢跑预热，打开 App 秒进
        val startupExtId = com.aiotvlauncher.ui.shell.TopNavPrefs.startExternalPluginId()
        if (startupExtId != null && startupExtId in activeIds) {
            prewarmPlugin(app, startupExtId)
        }
        scheduleIdlePrewarm(app, sortedEntries)
        return sortedEntries
    }

    /** 调整扩展插件在顶部导航栏中的排列顺序（delta = -1 上移 / +1 下移），实时生效并持久化。 */
    fun moveExternalPlugin(context: Context, pluginId: String, delta: Int) {
        val list = externalPlugins.toMutableList()
        val from = list.indexOfFirst { it.manifest.id == pluginId }
        if (from < 0) return
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return
        val moved = list.removeAt(from)
        list.add(to, moved)
        externalPlugins = list
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(K_EXTERNAL_ORDER, list.joinToString(",") { it.manifest.id })
            .apply()
    }

    /** 恢复扩展插件默认排序。 */
    fun resetExternalOrder(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .remove(K_EXTERNAL_ORDER)
            .apply()
        externalPlugins = externalPlugins.sortedBy { it.manifest.tabLabel }
    }

    fun setExternalEnabled(context: Context, pluginId: String, enabled: Boolean) {
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val current = sp.getString(K_DISABLED_EXTERNAL, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        if (enabled) current.remove(pluginId) else current.add(pluginId)
        sp.edit().putString(K_DISABLED_EXTERNAL, current.joinToString(",")).apply()
        scanExternalPlugins(app)
    }

    /**
     * 释放单个非复用插件实例（保留其 ClassLoader 以加速下次进入），并在主线程安全调用一次 onDestroy()。
     */
    fun releaseInstance(pluginId: String) {
        releasePluginResources(listOf(pluginId), clearClassLoader = false)
    }

    private fun releasePluginResources(pluginIds: Collection<String>, clearClassLoader: Boolean) {
        if (pluginIds.isEmpty()) return
        val toDestroy = LinkedHashSet<AioFeaturePlugin>()
        pluginIds.forEach { id ->
            runCatching { com.aiotvlauncher.feature.plugin.PluginViewPool.evictWithoutDestroy(id) }
                .getOrNull()?.let { toDestroy += it }
            if (clearClassLoader) {
                inFlightLoads.remove(id)?.cancel()
            }
        }
        synchronized(instances) {
            pluginIds.forEach { id ->
                instances.remove(id)?.let { toDestroy += it }
                if (clearClassLoader) {
                    pluginApkPaths.remove(id)
                    pluginClassLoaders.remove(id)
                    pluginResourcesCache.remove(id)
                }
            }
        }
        if (toDestroy.isEmpty()) return
        val list = toDestroy.toList()
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            list.forEach { runCatching { it.onDestroy() } }
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                list.forEach { runCatching { it.onDestroy() } }
            }
        }
    }

    fun uninstallExternal(context: Context, pluginId: String): Boolean {
        val app = context.applicationContext
        val target = externalPlugins.firstOrNull { it.manifest.id == pluginId } ?: return false
        inFlightLoads.remove(pluginId)?.cancel()
        releasePluginResources(listOf(pluginId), clearClassLoader = true)
        runCatching { File(target.filePath).delete() }
        // 清理只读 dex 与 native so 缓存
        val prefix = "${pluginId.hashCode()}_"
        File(app.codeCacheDir, "feature_plug_dex")
            .listFiles { f -> f.name.startsWith(prefix) }?.forEach {
                runCatching {
                    it.setWritable(true)
                    it.delete()
                }
            }
        File(app.codeCacheDir, "feature_plug_lib")
            .listFiles { f -> f.name.startsWith(prefix) }?.forEach {
                runCatching { it.deleteRecursively() }
            }
        scanExternalPlugins(app)
        return true
    }

    /**
     * 从任意直链 URL、GitHub 仓库主页（`github.com/owner/repo`）、Release 页面（`releases/latest` 或
     * `releases/tag/vX.Y.Z`）或 `owner/repo` 简写智能识别并安装功能插件 APK。
     * 全程自动走国内多镜像 + GitHub 直连，API 限流时自动降级解析 Release 网页提取附件。
     */
    suspend fun installFromUrl(context: Context, rawInput: String): Result<AioPluginManifest> {
        val clean = rawInput.trim()
        if (clean.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入插件包直链或 GitHub 仓库/Release 链接"))
        }

        // 1. 解析是否为 GitHub 仓库/Release 链接（或 owner/repo 简写）
        val ghRef = parseGithubRepoOrRelease(clean)
        if (ghRef != null) {
            return installFromGithubRepo(context, ghRef.owner, ghRef.repo, ghRef.tag)
        }

        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
            return Result.failure(IllegalArgumentException("请输入 http(s):// 直链，或 GitHub 仓库地址（如 owner/repo）"))
        }
        val dummy = RemotePluginInfo(
            id = "custom_${clean.hashCode()}",
            name = "自定义插件",
            tabLabel = "插件",
            category = "第三方",
            version = "",
            description = "",
            author = "Community",
            downloadUrl = clean,
            sizeBytes = 0L,
            sha256 = "",
        )
        return installRemotePlugin(context, dummy)
    }

    /** 全 GitHub 搜索仓库名含 `aiotv-plugin` / `aiotv-plugins` 或带 `aiotv-plugin` 标签的社区插件项目（支持国内直连与镜像自动回退）。 */
    suspend fun discoverCommunityRepos(
        context: Context,
        keyword: String = "aiotv-plugin",
    ): Result<List<CommunityRepoInfo>> = withContext(Dispatchers.IO) {
        init(context)
        communityError = null
        val q = java.net.URLEncoder.encode("$keyword OR aiotv-plugins OR topic:aiotv-plugin archived:false", "UTF-8")
        val rawApi = "https://api.github.com/search/repositories?q=$q&sort=updated&order=desc&per_page=30"
        val bodyRes = fetchGithubText(rawApi)
        val body = bodyRes.getOrElse { err ->
            communityError = err.message ?: "搜索失败"
            return@withContext Result.failure(err)
        }
        runCatching {
            val root = JSONObject(body)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val out = ArrayList<CommunityRepoInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fullName = o.optString("full_name").trim()
                if (fullName.isEmpty()) continue
                // 排除官方底座与官方主插件库，避免重复
                if (fullName.equals("debby97cheer/aiotv-plugins", ignoreCase = true) ||
                    fullName.equals("debby97cheer/aiotvlauncher", ignoreCase = true)
                ) continue
                val ownerObj = o.optJSONObject("owner")
                val owner = ownerObj?.optString("login").orEmpty().ifBlank { fullName.substringBefore('/') }
                out += CommunityRepoInfo(
                    fullName = fullName,
                    name = o.optString("name").ifBlank { fullName.substringAfter('/') },
                    owner = owner,
                    description = o.optString("description").takeIf { it.isNotBlank() && it != "null" }
                        ?: "社区开发者共享的 AioTVLauncher 插件项目",
                    stars = o.optInt("stargazers_count", 0),
                    defaultBranch = o.optString("default_branch").ifBlank { "main" },
                    updatedAt = o.optString("updated_at").take(10),
                    htmlUrl = o.optString("html_url").ifBlank { "https://github.com/$fullName" },
                )
            }
            communityRepos = out
            Log.i(TAG, "全 GitHub 社区插件搜索完成：共发现 ${out.size} 个项目（通道：$activeChannelLabel）")
            out
        }.onFailure { err ->
            communityError = err.message ?: "解析社区仓库列表失败"
        }
    }

    /** 从指定 GitHub 仓库（可选指定 tag）自动识别最新 Release 的插件 APK（或根目录 registry.json）并安装。 */
    suspend fun installFromGithubRepo(
        context: Context,
        owner: String,
        repo: String,
        tag: String? = null,
        defaultBranch: String = "main",
    ): Result<AioPluginManifest> = withContext(Dispatchers.IO) {
        init(context)
        val fullName = "$owner/$repo"
        val resolved = resolveGithubReleaseAsset(owner, repo, tag)
        if (resolved != null) {
            val dummy = RemotePluginInfo(
                id = "gh_${fullName.lowercase()}",
                name = repo,
                tabLabel = repo.take(6),
                category = "社区",
                version = resolved.version,
                description = "GitHub: $fullName",
                author = owner,
                downloadUrl = resolved.downloadUrl,
                sizeBytes = resolved.sizeBytes,
                sha256 = "",
            )
            val installRes = installRemotePlugin(context, dummy)
            installRes.onSuccess { manifest ->
                savePluginGithubSource(context, manifest.id, fullName)
                communityUpdates = communityUpdates - manifest.id
            }
            return@withContext installRes
        }

        // 兜底：若仓库无 Release 附件，尝试探测根目录 registry.json（多插件合集库）
        val regRaw = "https://raw.githubusercontent.com/$owner/$repo/$defaultBranch/registry.json"
        val regBody = fetchGithubText(regRaw).getOrNull()
        if (!regBody.isNullOrBlank()) {
            val list = runCatching { parseRegistryJson(regBody) }.getOrDefault(emptyList())
            val first = list.firstOrNull()
            if (first != null) {
                val res = installRemotePlugin(context, first)
                res.onSuccess { manifest ->
                    savePluginGithubSource(context, manifest.id, fullName)
                }
                return@withContext res
            }
        }
        Result.failure(IllegalStateException("未在 $fullName 的 Release 中找到可安装的 .apk / .aiotv-plug 插件包"))
    }

    /** 检查本地已安装且记录了 GitHub 来源仓库的第三方插件是否有新 Release 版本。 */
    suspend fun checkCommunityUpdates(context: Context): Map<String, RemotePluginInfo> = withContext(Dispatchers.IO) {
        init(context)
        val sources = loadPluginGithubSources(context)
        if (sources.isEmpty()) return@withContext emptyMap()
        val installedById = externalPlugins.associateBy { it.manifest.id }
        val found = LinkedHashMap<String, RemotePluginInfo>()
        for ((pluginId, fullName) in sources) {
            val local = installedById[pluginId] ?: continue
            val parts = fullName.split('/')
            if (parts.size != 2) continue
            val resolved = runCatching { resolveGithubReleaseAsset(parts[0], parts[1], null) }.getOrNull() ?: continue
            val remoteVer = resolved.version.removePrefix("v").removePrefix("V").trim()
            val localVer = local.manifest.version.removePrefix("v").removePrefix("V").trim()
            if (remoteVer.isNotBlank() && !remoteVer.equals(localVer, ignoreCase = true)) {
                found[pluginId] = RemotePluginInfo(
                    id = pluginId,
                    name = local.manifest.tabLabel,
                    tabLabel = local.manifest.tabLabel,
                    category = "社区",
                    version = remoteVer,
                    description = "来自 GitHub $fullName 最新 Release",
                    author = parts[0],
                    downloadUrl = resolved.downloadUrl,
                    sizeBytes = resolved.sizeBytes,
                    sha256 = "",
                )
            }
        }
        communityUpdates = found
        found
    }

    private data class GithubRef(val owner: String, val repo: String, val tag: String?)
    private data class ResolvedGithubAsset(val downloadUrl: String, val version: String, val sizeBytes: Long)

    private fun parseGithubRepoOrRelease(input: String): GithubRef? {
        val s = input.trim().removeSuffix("/")
        // 已是 Release 附件直链（.apk / .aiotv-plug），直接走直链下载
        if (s.contains("/releases/download/", ignoreCase = true) &&
            (s.endsWith(".apk", true) || s.endsWith(".aiotv-plug", true))
        ) return null
        // 支持 owner/repo 简写
        val shortMatch = Regex("^([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)$").matchEntire(s)
        if (shortMatch != null) {
            return GithubRef(shortMatch.groupValues[1], shortMatch.groupValues[2].removeSuffix(".git"), null)
        }
        // 支持完整 github.com 链接（含国内镜像前缀）
        val cleaned = s
            .replace(Regex("^https?://(?:gh-proxy\\.com|ghfast\\.top|mirror\\.ghproxy\\.com)/+"), "")
        val tagMatch = Regex("^https?://github\\.com/([^/]+)/([^/]+)/releases/tag/([^/?#]+)").find(cleaned)
        if (tagMatch != null) {
            return GithubRef(tagMatch.groupValues[1], tagMatch.groupValues[2].removeSuffix(".git"), tagMatch.groupValues[3])
        }
        val repoMatch = Regex("^https?://github\\.com/([^/]+)/([^/?#]+)(?:/releases(?:/latest)?)?(?:[?#].*)?$").matchEntire(cleaned)
        if (repoMatch != null) {
            return GithubRef(repoMatch.groupValues[1], repoMatch.groupValues[2].removeSuffix(".git"), null)
        }
        return null
    }

    private fun resolveGithubReleaseAsset(owner: String, repo: String, tag: String?): ResolvedGithubAsset? {
        // 路径 1：GitHub Releases API（直连 + 国内镜像自动轮询）
        val apiUrl = if (tag.isNullOrBlank()) {
            "https://api.github.com/repos/$owner/$repo/releases/latest"
        } else {
            "https://api.github.com/repos/$owner/$repo/releases/tags/$tag"
        }
        val apiBody = fetchGithubText(apiUrl).getOrNull()
        if (!apiBody.isNullOrBlank()) {
            val parsed = runCatching {
                val obj = JSONObject(apiBody)
                val tagName = obj.optString("tag_name").removePrefix("v").removePrefix("V").trim()
                val assets = obj.optJSONArray("assets") ?: return@runCatching null
                val candidates = ArrayList<Triple<String, String, Long>>()
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    val dl = a.optString("browser_download_url")
                    val sz = a.optLong("size", 0L)
                    if (dl.isNotBlank() && (name.endsWith(".apk", true) || name.endsWith(".aiotv-plug", true))) {
                        candidates += Triple(name, dl, sz)
                    }
                }
                val best = pickBestPluginAsset(candidates) ?: return@runCatching null
                ResolvedGithubAsset(best.second, tagName, best.third)
            }.getOrNull()
            if (parsed != null) return parsed
        }

        // 路径 2：API 被限流或不可达时，降级通过国内镜像解析 GitHub Release 网页 HTML 提取 .apk 附件直链
        val pageUrl = if (tag.isNullOrBlank()) {
            "https://github.com/$owner/$repo/releases/latest"
        } else {
            "https://github.com/$owner/$repo/releases/tag/$tag"
        }
        val html = fetchGithubText(pageUrl).getOrNull().orEmpty()
        // 尝试从跳转后的 tag 拉取 expanded_assets 片段
        val resolvedTag = tag ?: Regex("/$owner/$repo/releases/tag/([^\"'?#\\s<]+)", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
        val assetsHtml = if (!resolvedTag.isNullOrBlank()) {
            fetchGithubText("https://github.com/$owner/$repo/releases/expanded_assets/$resolvedTag").getOrNull() ?: html
        } else html

        val apkRegex = Regex("href=\"(/$owner/$repo/releases/download/[^\"]+\\.(?:apk|aiotv-plug))\"", RegexOption.IGNORE_CASE)
        val webCandidates = apkRegex.findAll(assetsHtml).map { m ->
            val relPath = m.groupValues[1]
            val name = relPath.substringAfterLast('/')
            Triple(name, "https://github.com$relPath", 0L)
        }.distinctBy { it.second }.toList()
        val bestWeb = pickBestPluginAsset(webCandidates) ?: return null
        val ver = resolvedTag?.removePrefix("v")?.removePrefix("V").orEmpty()
        return ResolvedGithubAsset(bestWeb.second, ver, 0L)
    }

    private fun pickBestPluginAsset(candidates: List<Triple<String, String, Long>>): Triple<String, String, Long>? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        return candidates.maxByOrNull { (name, _, _) ->
            val low = name.lowercase()
            var score = 0
            if (low.contains("plugin") || low.endsWith(".aiotv-plug")) score += 50
            if (abi.isNotBlank() && low.contains(abi.lowercase())) score += 30
            if (low.contains("universal") || low.contains("all")) score += 15
            if (low.contains("debug")) score -= 20
            score
        }
    }

    private fun fetchGithubText(rawUrl: String): Result<String> {
        val client = buildHttpClient(connectSec = 10, readSec = 18)
        val candidates = buildCandidateUrls(rawUrl)
        var lastErr: Throwable? = null
        for ((prefix, url) in candidates) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "AioTVLauncher-PluginClient/1.3")
                    .header("Accept", "application/vnd.github+json, text/html, */*")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastErr = IllegalStateException("HTTP ${resp.code} (${labelForPrefix(prefix)})")
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    if (body.isNotBlank()) {
                        preferredPrefix = prefix
                        activeChannelLabel = labelForPrefix(prefix)
                        return Result.success(body)
                    }
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        return Result.failure(lastErr ?: IllegalStateException("所有国内镜像与 GitHub 直连均不可达"))
    }

    private fun loadPluginGithubSources(context: Context): Map<String, String> {
        val sp = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val raw = sp.getString(K_PLUGIN_SOURCES, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k).trim()
                if (v.isNotEmpty()) map[k] = v
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun savePluginGithubSource(context: Context, pluginId: String, fullName: String) {
        val sp = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val map = loadPluginGithubSources(context).toMutableMap()
        map[pluginId] = fullName
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        sp.edit().putString(K_PLUGIN_SOURCES, obj.toString()).apply()
    }

    private fun removeDisabledFlag(app: Context, pluginId: String) {
        val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val current = sp.getString(K_DISABLED_EXTERNAL, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        if (current.remove(pluginId)) {
            sp.edit().putString(K_DISABLED_EXTERNAL, current.joinToString(",")).apply()
        }
    }

    private fun buildCandidateUrls(rawUrl: String): List<Pair<String, String>> {
        val isGithub = rawUrl.startsWith("https://github.com/", true) ||
            rawUrl.startsWith("https://raw.githubusercontent.com/", true) ||
            rawUrl.startsWith("https://api.github.com/", true)
        if (!isGithub) return listOf("" to rawUrl)
        // api.github.com 优先直连（部分镜像不反代 API），失败再尝试镜像；普通下载与 raw 优先国内镜像
        val baseOrder = if (rawUrl.startsWith("https://api.github.com/", true)) {
            listOf("", "https://gh-proxy.com/", "https://ghfast.top/")
        } else {
            buildList {
                add(preferredPrefix)
                MIRROR_PREFIXES.forEach { if (it != preferredPrefix) add(it) }
            }
        }
        return baseOrder.distinct().map { prefix -> prefix to (if (prefix.isEmpty()) rawUrl else prefix + rawUrl) }
    }

    private fun labelForPrefix(prefix: String): String = when {
        prefix.isEmpty() -> "GitHub 直连"
        prefix.contains("gh-proxy.com") -> "镜像 gh-proxy.com"
        prefix.contains("ghfast.top") -> "镜像 ghfast.top"
        prefix.contains("mirror.ghproxy.com") -> "镜像 ghproxy"
        else -> prefix
    }

    private fun buildHttpClient(connectSec: Long, readSec: Long) = TlsCompat.builder()
        .connectTimeout(connectSec, TimeUnit.SECONDS)
        .readTimeout(readSec, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun parseRegistryJson(text: String): List<RemotePluginInfo> {
        val root = JSONObject(text)
        val arr: JSONArray = root.optJSONArray("plugins") ?: return emptyList()
        val out = ArrayList<RemotePluginInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val url = o.optString("downloadUrl").trim()
            if (id.isEmpty() || url.isEmpty()) continue
            out += RemotePluginInfo(
                id = id,
                name = o.optString("name").ifBlank { o.optString("tabLabel", id) },
                tabLabel = o.optString("tabLabel").ifBlank { o.optString("name", id) },
                category = o.optString("category", "扩展"),
                version = o.optString("version", "1.0.0"),
                description = o.optString("description", ""),
                author = o.optString("author", "AioTV Official"),
                downloadUrl = url,
                sizeBytes = o.optLong("sizeBytes", 0L),
                sha256 = o.optString("sha256", "").trim(),
                minApiVersion = o.optInt("minApiVersion", 1),
            )
        }
        return out
    }

    private fun readManifest(file: File): AioPluginManifest? = runCatching {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(MANIFEST_ENTRY) ?: return@use null
            val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            val o = JSONObject(text)
            val id = o.optString("id").trim()
            val label = o.optString("tabLabel").trim()
            val entryClass = o.optString("entryClass").trim()
            if (id.isEmpty() || label.isEmpty() || entryClass.isEmpty()) return@use null
            AioPluginManifest(
                id = id,
                tabLabel = label,
                entryClass = entryClass,
                version = o.optString("version", "1.0.0").ifBlank { "1.0.0" },
                author = o.optString("author", "Community").ifBlank { "Community" },
                description = o.optString("description", ""),
                minApiVersion = o.optInt("minApiVersion", 1),
            )
        }
    }.getOrNull()

    /**
     * 为需要读取自身 `assets/`、`res/` 与 `.so` 原生库的重型插件构造隔离的 [ContextWrapper]。
     * - `assets` / `resources` 合并了插件 APK 路径，插件内部 `assets.open(...)` 与 `R.drawable.*` 均原生生效；
     * - `applicationContext` 返回自身，防止插件通过 `context.applicationContext.assets` 读错到宿主资产；
     * - 系统服务、数据库路径、文件目录与 Theme 全部安全委托给宿主。
     */
    fun createPluginContext(base: Context, pluginId: String): Context {
        val apkPath = synchronized(instances) { pluginApkPaths[pluginId] } ?: return base
        val loader = synchronized(instances) { pluginClassLoaders[pluginId] } ?: base.classLoader
        val pair = synchronized(instances) {
            pluginResourcesCache[pluginId] ?: runCatching {
                val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
                val addAssetPath = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                // 仅挂载插件 APK 路径，避免与宿主 APK 的 0x7f 资源 ID 发生碰撞；
                // 同时通过 PluginFallbackResources 在插件内未命中时自动回退到宿主 Resources，
                // 防止创维等开启无障碍/语音服务的电视触发 Compose 无障碍 delegate 读取宿主 R.string.* 报 Resources$NotFoundException 闪退。
                addAssetPath.invoke(am, apkPath)
                val res = PluginFallbackResources(am, base.applicationContext.resources)
                (am to res).also { pluginResourcesCache[pluginId] = it }
            }.getOrNull()
        } ?: return base
        val (pluginAssets, pluginRes) = pair
        return object : ContextWrapper(base) {
            private var pluginTheme: Resources.Theme? = null
            override fun getAssets(): AssetManager = pluginAssets
            override fun getResources(): Resources = pluginRes
            override fun getClassLoader(): ClassLoader = loader
            override fun getApplicationContext(): Context = this
            override fun registerComponentCallbacks(callback: android.content.ComponentCallbacks?) {
                if (callback != null) base.applicationContext.registerComponentCallbacks(callback)
            }
            override fun unregisterComponentCallbacks(callback: android.content.ComponentCallbacks?) {
                if (callback != null) base.applicationContext.unregisterComponentCallbacks(callback)
            }
            override fun getTheme(): Resources.Theme {
                return pluginTheme ?: pluginRes.newTheme().also {
                    pluginTheme = it
                }
            }
        }
    }

    private fun extractNativeLibs(app: Context, apkFile: File, cacheKey: String): String? {
        val libDir = File(app.codeCacheDir, "feature_plug_lib/$cacheKey")
        val stampFile = File(libDir, ".stamp")
        // 命中已完成标记：0ms 直接返回，避免每次冷启动重扫 28MB APK 的 ZipFile 全部条目
        if (stampFile.isFile) {
            val mark = runCatching { stampFile.readText().trim() }.getOrNull()
            if (mark == "has_so") return libDir.absolutePath
            if (mark == "no_so") return null
        }
        var extracted = false
        runCatching {
            ZipFile(apkFile).use { zip ->
                val abis = Build.SUPPORTED_ABIS.toList()
                val matchedAbi = abis.firstOrNull { abi ->
                    val prefix = "lib/$abi/"
                    zip.entries().asSequence().any { !it.isDirectory && it.name.startsWith(prefix) && it.name.endsWith(".so") }
                }
                if (matchedAbi == null) {
                    libDir.mkdirs()
                    runCatching { stampFile.writeText("no_so") }
                    return@use
                }
                libDir.mkdirs()
                val prefix = "lib/$matchedAbi/"
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || !e.name.startsWith(prefix) || !e.name.endsWith(".so")) continue
                    val soName = e.name.substringAfterLast('/')
                    val outFile = File(libDir, soName)
                    if (!outFile.exists() || outFile.length() != e.size) {
                        zip.getInputStream(e).use { input ->
                            outFile.outputStream().use { out -> input.copyTo(out) }
                        }
                        outFile.setReadable(true, false)
                        outFile.setExecutable(true, false)
                    }
                    extracted = true
                }
                runCatching { stampFile.writeText(if (extracted) "has_so" else "no_so") }
            }
        }
        return if (extracted) libDir.absolutePath else null
    }

    /**
     * Android 14 (API 34+) 强制要求动态加载的 APK 必须为只读文件，需拷贝到 codeCacheDir 并 setReadOnly；
     * Android 13 及以下（含 N1 Android 9）对私有目录内 APK 零拷贝直接加载，省掉 28MB 磁盘复制。
     */
    private fun prepareLoadableApk(app: Context, file: File, cacheKey: String): File {
        val inInternalDir = file.absolutePath.startsWith(app.filesDir.absolutePath)
        if (Build.VERSION.SDK_INT < 34 && inInternalDir) {
            return file
        }
        val safeDir = File(app.codeCacheDir, "feature_plug_dex").apply { mkdirs() }
        val safeCopy = File(safeDir, "$cacheKey.apk")
        if (!safeCopy.exists() || safeCopy.length() != file.length()) {
            safeCopy.setWritable(true)
            file.copyTo(safeCopy, overwrite = true)
        }
        safeCopy.setReadOnly()
        return safeCopy
    }

    private fun instantiatePlugin(
        app: Context,
        file: File,
        manifest: AioPluginManifest,
    ): AioFeaturePlugin {
        val cacheKey = "${manifest.id.hashCode()}_${file.lastModified()}"
        val loadApk = prepareLoadableApk(app, file, cacheKey)
        val optDir = File(app.codeCacheDir, "feature_plug_opt").apply { mkdirs() }
        val nativeLibDir = extractNativeLibs(app, loadApk, cacheKey)
        val loader = DexClassLoader(loadApk.absolutePath, optDir.absolutePath, nativeLibDir, app.classLoader)
        val clazz = loader.loadClass(manifest.entryClass)
        val obj = clazz.getDeclaredConstructor().newInstance()
        val plugin = obj as? AioFeaturePlugin
            ?: error("${manifest.entryClass} 未实现 AioFeaturePlugin 接口")
        synchronized(instances) {
            pluginApkPaths[manifest.id] = loadApk.absolutePath
            pluginClassLoaders[manifest.id] = loader
            pluginResourcesCache.remove(manifest.id)
        }
        return plugin
    }
}

/**
 * 插件专属 Resources 包装器：
 * 优先查找外置插件 APK 自身资源；若未命中（抛出 [Resources.NotFoundException]），
 * 自动无缝回退至宿主 [hostRes]（解决 Compose 无障碍 delegate、Material3、AppCompat
 * 在创维等开启无障碍/语音服务的电视上通过插件 Context 读取宿主 R.string.* 崩溃的问题）。
 */
@Suppress("DEPRECATION")
private class PluginFallbackResources(
    pluginAssets: AssetManager,
    private val hostRes: Resources,
) : Resources(pluginAssets, hostRes.displayMetrics, hostRes.configuration) {

    private inline fun <T> withFallback(primary: () -> T, fallback: () -> T): T =
        try {
            primary()
        } catch (_: NotFoundException) {
            fallback()
        }

    override fun getText(id: Int): CharSequence =
        withFallback({ super.getText(id) }, { hostRes.getText(id) })

    override fun getText(id: Int, def: CharSequence?): CharSequence? =
        withFallback({ super.getText(id, def) }, { hostRes.getText(id, def) })

    override fun getString(id: Int): String =
        withFallback({ super.getString(id) }, { hostRes.getString(id) })

    override fun getString(id: Int, vararg formatArgs: Any?): String =
        withFallback({ super.getString(id, *formatArgs) }, { hostRes.getString(id, *formatArgs) })

    override fun getQuantityText(id: Int, quantity: Int): CharSequence =
        withFallback({ super.getQuantityText(id, quantity) }, { hostRes.getQuantityText(id, quantity) })

    override fun getQuantityString(id: Int, quantity: Int): String =
        withFallback({ super.getQuantityString(id, quantity) }, { hostRes.getQuantityString(id, quantity) })

    override fun getQuantityString(id: Int, quantity: Int, vararg formatArgs: Any?): String =
        withFallback(
            { super.getQuantityString(id, quantity, *formatArgs) },
            { hostRes.getQuantityString(id, quantity, *formatArgs) },
        )

    override fun getTextArray(id: Int): Array<CharSequence> =
        withFallback({ super.getTextArray(id) }, { hostRes.getTextArray(id) })

    override fun getStringArray(id: Int): Array<String> =
        withFallback({ super.getStringArray(id) }, { hostRes.getStringArray(id) })

    override fun getIntArray(id: Int): IntArray =
        withFallback({ super.getIntArray(id) }, { hostRes.getIntArray(id) })

    override fun getBoolean(id: Int): Boolean =
        withFallback({ super.getBoolean(id) }, { hostRes.getBoolean(id) })

    override fun getInteger(id: Int): Int =
        withFallback({ super.getInteger(id) }, { hostRes.getInteger(id) })

    override fun getDimension(id: Int): Float =
        withFallback({ super.getDimension(id) }, { hostRes.getDimension(id) })

    override fun getDimensionPixelOffset(id: Int): Int =
        withFallback({ super.getDimensionPixelOffset(id) }, { hostRes.getDimensionPixelOffset(id) })

    override fun getDimensionPixelSize(id: Int): Int =
        withFallback({ super.getDimensionPixelSize(id) }, { hostRes.getDimensionPixelSize(id) })

    override fun getFraction(id: Int, base: Int, pbase: Int): Float =
        withFallback({ super.getFraction(id, base, pbase) }, { hostRes.getFraction(id, base, pbase) })

    override fun getColor(id: Int): Int =
        withFallback({ super.getColor(id) }, { hostRes.getColor(id) })

    override fun getColor(id: Int, theme: Theme?): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            withFallback({ super.getColor(id, theme) }, { hostRes.getColor(id, theme) })
        } else {
            getColor(id)
        }

    override fun getColorStateList(id: Int): android.content.res.ColorStateList =
        withFallback({ super.getColorStateList(id) }, { hostRes.getColorStateList(id) })

    override fun getColorStateList(id: Int, theme: Theme?): android.content.res.ColorStateList =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            withFallback({ super.getColorStateList(id, theme) }, { hostRes.getColorStateList(id, theme) })
        } else {
            getColorStateList(id)
        }

    override fun getDrawable(id: Int): android.graphics.drawable.Drawable =
        withFallback({ super.getDrawable(id) }, { hostRes.getDrawable(id) })

    override fun getDrawable(id: Int, theme: Theme?): android.graphics.drawable.Drawable =
        withFallback({ super.getDrawable(id, theme) }, { hostRes.getDrawable(id, theme) })

    override fun getDrawableForDensity(id: Int, density: Int): android.graphics.drawable.Drawable? =
        withFallback({ super.getDrawableForDensity(id, density) }, { hostRes.getDrawableForDensity(id, density) })

    override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): android.graphics.drawable.Drawable? =
        withFallback(
            { super.getDrawableForDensity(id, density, theme) },
            { hostRes.getDrawableForDensity(id, density, theme) },
        )

    override fun getXml(id: Int): android.content.res.XmlResourceParser =
        withFallback({ super.getXml(id) }, { hostRes.getXml(id) })

    override fun getLayout(id: Int): android.content.res.XmlResourceParser =
        withFallback({ super.getLayout(id) }, { hostRes.getLayout(id) })

    override fun getAnimation(id: Int): android.content.res.XmlResourceParser =
        withFallback({ super.getAnimation(id) }, { hostRes.getAnimation(id) })

    override fun openRawResource(id: Int): java.io.InputStream =
        withFallback({ super.openRawResource(id) }, { hostRes.openRawResource(id) })

    override fun openRawResource(id: Int, value: android.util.TypedValue?): java.io.InputStream =
        withFallback({ super.openRawResource(id, value) }, { hostRes.openRawResource(id, value) })

    override fun getValue(id: Int, outValue: android.util.TypedValue?, resolveRefs: Boolean) {
        withFallback({ super.getValue(id, outValue, resolveRefs) }, { hostRes.getValue(id, outValue, resolveRefs) })
    }

    override fun getValueForDensity(id: Int, density: Int, outValue: android.util.TypedValue?, resolveRefs: Boolean) {
        withFallback(
            { super.getValueForDensity(id, density, outValue, resolveRefs) },
            { hostRes.getValueForDensity(id, density, outValue, resolveRefs) },
        )
    }

    override fun getResourceName(resid: Int): String =
        withFallback({ super.getResourceName(resid) }, { hostRes.getResourceName(resid) })

    override fun getResourcePackageName(resid: Int): String =
        withFallback({ super.getResourcePackageName(resid) }, { hostRes.getResourcePackageName(resid) })

    override fun getResourceTypeName(resid: Int): String =
        withFallback({ super.getResourceTypeName(resid) }, { hostRes.getResourceTypeName(resid) })

    override fun getResourceEntryName(resid: Int): String =
        withFallback({ super.getResourceEntryName(resid) }, { hostRes.getResourceEntryName(resid) })
}
