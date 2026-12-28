package com.aiotvlauncher.data.plugin

import android.content.Context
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 功能插件统一管理器（开源版插件化基座核心）。
 *
 * 统一管理两类功能扩展：
 * 1. **官方可选功能模块**（动漫、音乐、B站、A站、抖音、短剧、红果、阅读、直播）：
 *    主包核心默认只开启「应用、影视、我的、商店、设置」，其余模块按需在「插件中心」一键安装（启用）或卸载（禁用）；
 *    未安装的模块不出现在顶栏、也不占用运行内存。
 * 2. **外部第三方功能插件（`.apk` / `.dex`）**：
 *    从 `/sdcard/NextTV/plugins/` 或 `filesDir/feature_plugins/` 自动扫描，读取包内 `assets/aiotv-plugin.json`，
 *    通过 `DexClassLoader` 动态实例化实现了 [AioFeaturePlugin] 的入口类，并直接挂载为独立顶栏 Tab。
 */
object FeaturePluginManager {

    private const val TAG = "FeaturePlugins"
    private const val PREF = "aiotv_feature_plugins"
    private const val K_INITIALIZED = "initialized_v1"
    private const val K_ENABLED_MODULES = "enabled_modules"
    private const val K_DISABLED_EXTERNAL = "disabled_external"
    private const val MANIFEST_ENTRY = "assets/aiotv-plugin.json"

    /** 核心底座常驻 Tab（不可卸载）。 */
    val CORE_TABS: Set<HomeTab> = setOf(
        HomeTab.APPS,
        HomeTab.MEDIA,
        HomeTab.LIBRARY,
        HomeTab.STORE,
        HomeTab.SETTINGS,
    )

    /** 官方可选功能模块目录（均支持按需安装/卸载）。 */
    data class OfficialModule(
        val tab: HomeTab,
        val id: String,
        val name: String,
        val summary: String,
        val category: String,
    )

    val OFFICIAL_MODULES: List<OfficialModule> = listOf(
        OfficialModule(HomeTab.ANIME, "official.anime", "动漫", "Bangumi 番剧目录、追番时间表与多源看番", "影音"),
        OfficialModule(HomeTab.LIVE, "official.live", "直播", "M3U/TXT 电视直播源、自定义 UA 与后台测速", "影音"),
        OfficialModule(HomeTab.MUSIC, "official.music", "音乐", "沉浸歌词、动态封面、多音源与锁屏播放", "影音"),
        OfficialModule(HomeTab.BILI, "official.bili", "B站", "哔哩哔哩热门分区、弹幕与高清直连播放", "社区"),
        OfficialModule(HomeTab.ACFUN, "official.acfun", "A站", "AcFun 热门稿件与弹幕播放", "社区"),
        OfficialModule(HomeTab.DOUYIN, "official.douyin", "抖音", "竖屏/大屏短视频刷流与预加载", "社区"),
        OfficialModule(HomeTab.HONGGUO, "official.hongguo", "红果", "红果短剧榜单、多维筛选与全集连播", "短剧"),
        OfficialModule(HomeTab.DRAMA, "official.drama", "短剧", "自定义苹果CMS / JSON 短剧站源聚合", "短剧"),
        OfficialModule(HomeTab.READER, "official.reader", "阅读", "Legado 书源、本地 TXT / EPUB / CBZ 漫画阅读", "阅读"),
    )

    data class ExternalPluginEntry(
        val manifest: AioPluginManifest,
        val filePath: String,
        val enabled: Boolean,
        val loadError: String? = null,
    )

    /** 当前已安装（启用）的官方可选功能模块集合。 */
    var enabledModules by mutableStateOf<Set<HomeTab>>(emptySet())
        private set

    /** 当前已扫描到的外部第三方功能插件列表。 */
    var externalPlugins by mutableStateOf<List<ExternalPluginEntry>>(emptyList())
        private set

    /** 已实例化的外部插件对象表（id -> AioFeaturePlugin）。 */
    private val instances = LinkedHashMap<String, AioFeaturePlugin>()

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var inited = false

    fun init(context: Context) {
        if (inited) return
        synchronized(this) {
            if (inited) return
            val app = context.applicationContext
            appCtx = app
            val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            if (!sp.getBoolean(K_INITIALIZED, false)) {
                // 新装默认保持极简核心（应用 + 影视 + 我的 + 商店 + 设置），其他功能按需在插件中心安装
                enabledModules = emptySet()
                sp.edit()
                    .putBoolean(K_INITIALIZED, true)
                    .putString(K_ENABLED_MODULES, "")
                    .apply()
            } else {
                val raw = sp.getString(K_ENABLED_MODULES, "").orEmpty()
                enabledModules = raw.split(',')
                    .mapNotNull { name -> HomeTab.entries.firstOrNull { it.name == name.trim() } }
                    .filterNot { it in CORE_TABS }
                    .toSet()
            }
            inited = true
            runCatching { scanExternalPlugins(app) }
        }
    }

    /** 某内置 Tab 当前是否已安装（核心 Tab 恒为 true）。 */
    fun isTabInstalled(tab: HomeTab): Boolean = tab in CORE_TABS || tab in enabledModules

    /** 一键安装（启用）或卸载（禁用）官方可选功能模块。 */
    fun setModuleInstalled(context: Context, tab: HomeTab, installed: Boolean) {
        if (tab in CORE_TABS) return
        init(context)
        val next = if (installed) enabledModules + tab else enabledModules - tab
        enabledModules = next
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(K_ENABLED_MODULES, next.joinToString(",") { it.name })
            .apply()
    }

    /** 一键全部安装或恢复极简核心。 */
    fun setAllOfficialModules(context: Context, installed: Boolean) {
        init(context)
        val next = if (installed) OFFICIAL_MODULES.map { it.tab }.toSet() else emptySet()
        enabledModules = next
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(K_ENABLED_MODULES, next.joinToString(",") { it.name })
            .apply()
    }

    /** 外部插件存放目录：优先 `/sdcard/NextTV/plugins`，不可写时退回 `filesDir/feature_plugins`。 */
    fun pluginDir(context: Context): File {
        val ext = runCatching {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStorageDirectory(), "NextTV/plugins")
        }.getOrNull()
        if (ext != null && (ext.isDirectory || ext.mkdirs() || ext.canWrite())) return ext
        return File(context.applicationContext.filesDir, "feature_plugins").also { it.mkdirs() }
    }

    /** 获取当前已启用且加载成功的外部插件实例列表（用于动态挂载顶栏 Tab）。 */
    fun activeExternalPlugins(): List<AioFeaturePlugin> = synchronized(instances) {
        externalPlugins.filter { it.enabled && it.loadError == null }.mapNotNull { instances[it.manifest.id] }
    }

    fun externalPluginById(id: String): AioFeaturePlugin? = synchronized(instances) { instances[id] }

    /** 扫描本地插件目录并动态加载符合 SDK v1 契约的 `.apk` 插件包。 */
    fun scanExternalPlugins(context: Context): List<ExternalPluginEntry> {
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val disabled = sp.getString(K_DISABLED_EXTERNAL, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val dirs = listOfNotNull(
            runCatching { pluginDir(app) }.getOrNull(),
            File(app.filesDir, "feature_plugins").also { it.mkdirs() },
        ).distinctBy { it.absolutePath }

        val files = dirs.flatMap { d ->
            d.listFiles { f -> f.isFile && (f.name.endsWith(".apk", true) || f.name.endsWith(".aiotv-plug", true)) }
                ?.toList().orEmpty()
        }.distinctBy { it.name.lowercase() }

        val entries = ArrayList<ExternalPluginEntry>()
        val loaded = LinkedHashMap<String, AioFeaturePlugin>()

        for (file in files) {
            val manifest = readManifest(file) ?: continue
            val isEnabled = manifest.id !in disabled
            if (!isEnabled) {
                entries += ExternalPluginEntry(manifest, file.absolutePath, enabled = false)
                continue
            }
            val instanceRes = runCatching { instantiatePlugin(app, file, manifest) }
            val instance = instanceRes.getOrNull()
            if (instance != null) {
                loaded[manifest.id] = instance
                entries += ExternalPluginEntry(manifest, file.absolutePath, enabled = true, loadError = null)
            } else {
                val err = instanceRes.exceptionOrNull()?.message ?: "加载失败"
                Log.w(TAG, "加载外部功能插件 ${manifest.id} 失败：$err")
                entries += ExternalPluginEntry(manifest, file.absolutePath, enabled = true, loadError = err)
            }
        }

        synchronized(instances) {
            instances.values.forEach { old -> if (old.id !in loaded) runCatching { old.onDestroy() } }
            instances.clear()
            instances.putAll(loaded)
        }
        externalPlugins = entries
        Log.i(TAG, "扫描外部功能插件完成：共 ${entries.size} 个，已激活 ${loaded.size} 个")
        return entries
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

    fun uninstallExternal(context: Context, pluginId: String): Boolean {
        val target = externalPlugins.firstOrNull { it.manifest.id == pluginId } ?: return false
        runCatching { File(target.filePath).delete() }
        scanExternalPlugins(context)
        return true
    }

    /** 从直链 URL 下载安装外部功能插件 APK，校验 `assets/aiotv-plugin.json` 后立即激活。 */
    suspend fun installFromUrl(context: Context, url: String): Result<AioPluginManifest> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = url.trim()
            require(clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                "请输入以 http:// 或 https:// 开头的插件包地址"
            }
            val app = context.applicationContext
            val client = TlsCompat.builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
            val tmp = File(app.cacheDir, "plugin_dl_${System.currentTimeMillis()}.apk")
            try {
                val req = Request.Builder().url(clean).get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("下载失败（HTTP ${resp.code}）")
                    val body = resp.body ?: error("响应体为空")
                    tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                }
                val manifest = readManifest(tmp)
                    ?: error("该文件不是有效的 AioTV 功能插件（缺少 assets/aiotv-plugin.json）")
                val safeName = manifest.id.replace(Regex("[^a-zA-Z0-9._-]"), "_") + ".apk"
                val dest = File(pluginDir(app), safeName)
                tmp.copyTo(dest, overwrite = true)
                scanExternalPlugins(app)
                manifest
            } finally {
                runCatching { tmp.delete() }
            }
        }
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

    private fun instantiatePlugin(
        app: Context,
        file: File,
        manifest: AioPluginManifest,
    ): AioFeaturePlugin {
        // Android 14+ 要求动态加载的 DEX/APK 必须为只读文件，先拷到私有只读缓存目录再加载
        val safeDir = File(app.codeCacheDir, "feature_plug_dex").apply { mkdirs() }
        val safeCopy = File(safeDir, "${manifest.id.hashCode()}_${file.lastModified()}.apk")
        if (!safeCopy.exists() || safeCopy.length() != file.length()) {
            safeCopy.setWritable(true)
            file.copyTo(safeCopy, overwrite = true)
        }
        safeCopy.setReadOnly()
        val optDir = File(app.codeCacheDir, "feature_plug_opt").apply { mkdirs() }
        val loader = DexClassLoader(safeCopy.absolutePath, optDir.absolutePath, null, app.classLoader)
        val clazz = loader.loadClass(manifest.entryClass)
        val obj = clazz.getDeclaredConstructor().newInstance()
        return obj as? AioFeaturePlugin
            ?: error("${manifest.entryClass} 未实现 AioFeaturePlugin 接口")
    }
}
