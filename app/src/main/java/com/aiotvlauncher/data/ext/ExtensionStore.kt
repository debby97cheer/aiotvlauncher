package com.aiotvlauncher.data.ext

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.gate.HiddenGate
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * CloudStream 扩展仓库（repo.json → plugins.json → .cs3）。
 *
 * 以前只能填一个 .cs3 直链，用户根本不知道该填什么。这里按 CloudStream 的约定实现：
 *
 * ```
 * {repo}/repo.json      → { "pluginLists": ["…/plugins.json", …] }
 * {plugins.json}        → [ { name, internalName, version, description, authors,
 *                            url: "…/X.cs3", iconUrl, tvTypes, status } … ]
 * ```
 *
 * 安装 = 下载 .cs3 到 `files/extensions/<internalName>.cs3`，再交给 ExtensionLoader.loadFile()
 * 加载成独立 handle。装多个就多几个源，互不覆盖。
 */
object ExtensionStore {

    private const val PREFS = "ext_repo"
    private const val KEY_REPO = "repo_url"

    /**
     * 默认仓库。之前用的是 recloudstream 官方 `master/repo.json`，它的 pluginLists
     * 只指向一个 5 条的 plugins.json —— 这就是「插件列表只剩 5 个」的根因。
     * 换成社区综合仓（约 87 条 .cs3），再加上随包内置的 120 条快照，
     * 冷启动就有约百个可用插件，刷新也只会合并、不会把内置列表冲掉。
     */
    /** 开源空壳版不预置任何第三方扩展仓库地址，由用户自行填写。 */
    val DEFAULT_REPO = ""
    const val OFFICIAL_REPO = ""
    private const val BUILTIN_ASSET = "extensions/builtin_plugins.json"

    data class Plugin(
        val name: String,
        val internalName: String,
        val version: Int,
        val description: String,
        val authors: String,
        val url: String,
        val tvTypes: String,
        val status: Int,
        /** Aniyomi / Mihon 的扩展是 .apk；CloudStream 是 .cs3。 */
        val apk: Boolean = false,
        /** 索引里 nsfw=1：成人内容。默认不展示，可在页面上打开开关。 */
        val nsfw: Boolean = false,
        /**
         * 来自哪个**内置源**（BuiltinExtRepos.id）；自定义仓库 / 内置快照旧条目为 null。
         *
         * 非空即代表「内置源条目」：这些仓库都是成人向，未解锁高级功能时整条隐藏，
         * 连仓库行都不显示（见 [visible] 与 ExtensionStorePage 的内置源区块）。
         */
        val repoId: String? = null,
        /** Zangetsu 的 JS provider 与 drpy 约定不兼容，只做索引，不提供安装。 */
        val installable: Boolean = true,
    ) {
        val key: String get() = internalName.ifBlank { name }
        val ext: String get() = when {
            apk -> "apk"
            url.endsWith(".js", true) -> "js"   // Zangetsu provider：纯文本 JS
            else -> "cs3"
        }
        /** 内置源条目的来源名，UI 上标一行小字。 */
        val repoName: String? get() = repoId?.let { BuiltinExtRepos.byId(it)?.name }
    }

    var plugins by mutableStateOf<List<Plugin>>(emptyList()); private set

    /** 随 APK 打包的内置插件快照条数（设置页展示用）。 */
    var builtinCount by mutableStateOf(0); private set
    private var builtinPlugins: List<Plugin> = emptyList()

    /** 6 个内置源解析出来的条目（解锁后才加载/展示）。 */
    private var repoPlugins: List<Plugin> = emptyList()

    /** 当前自定义 / 默认仓库拉回来的条目。 */
    private var remotePlugins: List<Plugin> = emptyList()

    /** 每个内置源的可用性测试结果（设置页逐条显示）。 */
    var repoStatus by mutableStateOf<Map<String, RepoStatus>>(emptyMap()); private set

    /** 正在测试的源 id，UI 上显示「测试中…」。 */
    var testingRepos by mutableStateOf<Set<String>>(emptySet()); private set

    /** 内置源最近一次全部测试完成的时刻（0 = 还没测过）。 */
    var reposTestedAt by mutableStateOf(0L); private set

    /** 已安装插件的可用性测试结果（key -> 结果）。 */
    data class InstalledTestResult(val ok: Boolean, val message: String, val ms: Long)
    var installedTestStatus by mutableStateOf<Map<String, InstalledTestResult>>(emptyMap()); private set

    /** 正在测试的已安装插件 key 集合。 */
    var testingInstalled by mutableStateOf<Set<String>>(emptySet()); private set

    /**
     * 三份列表按 key 合并，后者覆盖前者（远端最新）：
     * 内置快照 → 内置源实时结果 → 自定义/默认仓库。
     *
     * **但 repoId 不能被洗掉**：默认仓库本身就是内置源之一，刷新后同名条目会以
     * `repoId = null` 覆盖内置版本，那样未解锁时又能在列表里看到它 —— 门控就漏了。
     * 所以后到的条目如果丢了 repoId、而先前那条带，则沿用先前的标记。
     */
    private fun rebuild() {
        val byKey = LinkedHashMap<String, Plugin>()
        for (p in builtinPlugins + repoPlugins + remotePlugins) {
            val prev = byKey[p.key]
            byKey[p.key] = if (prev != null && p.repoId == null && prev.repoId != null) {
                p.copy(repoId = prev.repoId, nsfw = p.nsfw || prev.nsfw)
            } else {
                p
            }
        }
        plugins = byKey.values.sortedBy { it.name.lowercase() }
    }

    /**
     * 是否展示成人（nsfw）源。
     *
     * 为什么要有：仓库索引里 nsfw=1 的条目占了不少（yuzono/anime-repo 250 条里
     * 有 74 条是 nsfw），以前直接在解析时丢掉，用户看到的列表永远少一截，
     * 也不知道"缺失的 nsfw 源"其实就在同一个仓库里。
     * 现在默认仍然隐藏（合规、也不打扰），需要的人自己打开。
     */
    var showNsfw by mutableStateOf(false); private set

    const val K_NSFW = "show_nsfw"

    fun setShowNsfw(context: Context, on: Boolean) {
        showNsfw = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(K_NSFW, on).apply()
    }

    /**
     * UI 实际渲染的列表。
     *
     * 两道门：
     * 1. **内置源**（[Plugin.repoId] 非空）只有解锁高级功能后才出现——这 6 个仓库
     *    都是成人向，未解锁时连条目带仓库行一起消失，不是「灰掉」。
     * 2. 普通 nsfw 条目（自定义仓库里 nsfw=1 的）需要解锁 + 打开开关。
     */
    val visible: List<Plugin>
        get() = plugins.filter { p ->
            when {
                p.nsfw -> HiddenGate.unlocked && showNsfw
                p.repoId != null -> HiddenGate.unlocked
                else -> true
            }
        }
    var loading by mutableStateOf(false); private set
    /** 这一轮刷新从什么时候开始（配合 watchdog，避免"刷新中…"永久卡住）。 */
    var loadingSince by mutableStateOf(0L); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null)
    /** 下载中 / 已安装的插件名，UI 用。 */
    var busy by mutableStateOf<String?>(null); private set
    var installed by mutableStateOf<Set<String>>(emptySet()); private set

    /** 冷启动读回开关 + 装载随包内置插件列表（不依赖网络，装完就有约百个）。 */
    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        showNsfw = p.getBoolean(K_NSFW, false)
        builtinPlugins = runCatching {
            val text = context.assets.open(BUILTIN_ASSET)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            ExtRepoClient.parsePluginArray(text)
        }.getOrDefault(emptyList())
        builtinCount = builtinPlugins.size
        rebuild()
        refreshInstalled(context)
    }

    /** 丢弃远端结果，只留内置快照（页面上的「恢复内置列表」）。 */
    fun restoreBuiltin(context: Context) {
        remotePlugins = emptyList()
        repoPlugins = emptyList()
        repoStatus = emptyMap()
        rebuild()
        error = null
        notice = "已恢复内置插件列表（$builtinCount 个）"
        refreshInstalled(context)
    }

    // ───────────────────── 内置源：加载 / 可用性测试 ─────────────────────

    /**
     * 测一个内置源：拉索引 → 解析 → 记录条数/耗时/失败原因，成功后把条目并入列表。
     *
     * 「可用性」判定 = 能拉到 + 能解析出 > 0 条；失败时把真实异常写进状态，
     * 而不是笼统显示「加载失败」。
     */
    suspend fun testRepo(context: Context, repo: BuiltinExtRepo): RepoStatus = withContext(Dispatchers.IO) {
        testingRepos = testingRepos + repo.id
        val result = ExtRepoClient.load(repo)
        repoStatus = repoStatus + (repo.id to result.status)
        if (result.status.ok) {
            repoPlugins = repoPlugins.filterNot { it.repoId == repo.id } + result.plugins
            rebuild()
        }
        testingRepos = testingRepos - repo.id
        reposTestedAt = System.currentTimeMillis()
        result.status
    }

    /** 逐个测全部内置源，返回通过的个数。串行执行，避免 6 个仓同时下载把带宽打满。 */
    suspend fun testAllRepos(context: Context): Int {
        var ok = 0
        for (repo in BuiltinExtRepos.ALL) {
            if (testRepo(context, repo).ok) ok++
        }
        notice = "内置源检测完成：$ok / ${BuiltinExtRepos.ALL.size} 可用，" +
            "共 ${repoPlugins.size} 条（NSFW ${repoPlugins.count { it.nsfw }}）"
        return ok
    }

    /** 解锁后首次进页面自动加载一次；已测过就不重复拉。 */
    suspend fun ensureRepos(context: Context) {
        if (!HiddenGate.unlocked) return
        if (repoPlugins.isNotEmpty() || repoStatus.isNotEmpty()) return
        for (repo in BuiltinExtRepos.ALL) testRepo(context, repo)
    }

    /**
     * 解锁状态变化时调用。
     *
     * - 解锁：顺手把「显示成人源」打开——内置源本身就是成人向仓库，不打开开关
     *   用户会觉得「解锁了还是什么都没有」；开关仍可随时关掉。
     * - 锁定：清空内置源结果，保证未解锁时列表里一条都不剩。
     */
    fun onGateChanged(context: Context) {
        if (!HiddenGate.unlocked) {
            repoPlugins = emptyList()
            repoStatus = emptyMap()
            reposTestedAt = 0L
            rebuild()
            return
        }
        if (!showNsfw) {
            setShowNsfw(context, true)
            notice = "内置源与成人源已显示，可用下方开关关闭"
        }
    }

    /** plugins.json / 内置快照共用 [ExtRepoClient.parsePluginArray]，这里只做转发。 */
    private fun parsePlugins(text: String): List<Plugin> = ExtRepoClient.parsePluginArray(text)

    fun repoUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_REPO, null)
            ?: DEFAULT_REPO

    fun saveRepo(context: Context, url: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_REPO, url.trim()).apply()
    }

    fun dir(context: Context): File = File(context.filesDir, "extensions").apply { mkdirs() }

    private fun fileOf(context: Context, plugin: Plugin): File =
        File(dir(context), "${plugin.key}.${plugin.ext}")

    /** 「已装」判定要连 Zangetsu 源一起算，否则 js 装完了按钮还显示「安装」。 */
    val installedAll: Set<String>
        get() = installed + com.aiotvlauncher.data.zangetsu.ZangetsuStore.installedIds

    fun refreshInstalled(context: Context) {
        installed = dir(context).listFiles { f ->
            f.extension == "cs3" || f.extension == "apk" || f.extension == "jar"
        }?.map { it.nameWithoutExtension }?.toSet().orEmpty()
    }

    /**
     * Aniyomi / Mihon 的索引是**一个数组**，apk 放在 `<repo>/apk/` 下。
     * 用户可能填 `…/repo` 也可能填 `…/repo/index.min.json`，两种都归一化。
     */
    private fun apkBase(repo: String): String {
        var base = repo.trim().trimEnd('/')
        if (base.endsWith("index.min.json")) base = base.removeSuffix("/index.min.json")
        else if (base.endsWith("index.json")) base = base.removeSuffix("/index.json")
        return base
    }


    /**
     * 多线路候选（见 [GitHubMirror]）。
     *
     * 真机上「安装 kav guru」报 `connection closed` 就是这一段的问题：
     * raw / objects.githubusercontent.com 在国内会被 RST，TLS 刚建好就被对端关掉，
     * OkHttp 只会转述成一句 `Connection closed`。以前只有 gh-proxy / ghfast 两个镜像，
     * 两个同时抽风就整条路死；挂梯子也没用，因为**二进制下载从来没走过设置里那个代理**
     * （[Http.getBytes] 现已补上"默认 → 直连 → 用户代理"三线路）。
     */
    private fun mirrors(url: String): List<String> = GitHubMirror.candidates(url)

    private suspend fun fetch(url: String): String {
        var last: Throwable? = null
        for (m in mirrors(url)) {
            // 索引可能有几百条（aniyomi 官方仓库 249 条 > 1MB），12s 在高延迟链路上会超时
            runCatching { Http.getText(m, timeoutMs = 30_000) }
                .onSuccess { return it }
                .onFailure { last = it }
        }
        throw last ?: IllegalStateException("拉取失败")
    }

    /**
     * 下载扩展包，返回「字节 + 命中的线路」。
     *
     * 与 [fetch] 的区别：这里必须**校验内容**。镜像站点被墙/限流时经常回一个
     * HTTP 200 的 HTML 错误页或 JSON 报错，OkHttp 不会报错，字节数也不小，
     * 于是错误被推迟到 dex 加载阶段，用户看到的是一句莫名其妙的 `ZipException`。
     * 现在就地识别，把"这个地址回的是网页"直接写成失败原因。
     */
    private suspend fun fetchBytes(url: String, expectZip: Boolean = true): Pair<ByteArray, String> {
        val tried = ArrayList<String>(4)
        var last: Throwable? = null
        for (m in mirrors(url)) {
            val host = runCatching { java.net.URI(m).host }.getOrNull()?.removePrefix("www.") ?: m
            tried += host
            val bytes = try {
                Http.getBytes(m, timeoutMs = 60_000, retries = 2)
            } catch (e: Throwable) {
                last = e
                com.aiotvlauncher.data.diag.LogFacade.w("ExtensionStore", "下载失败 $m: ${e.message}")
                continue
            }
            val problem = validatePayload(bytes, expectZip)
            if (problem != null) {
                last = IllegalStateException("$host $problem")
                com.aiotvlauncher.data.diag.LogFacade.w("ExtensionStore", "内容异常 $m: $problem（${bytes.size} 字节）")
                continue
            }
            com.aiotvlauncher.data.diag.LogFacade.i("ExtensionStore", "下载成功 $host（${bytes.size} 字节，共试 ${tried.size} 个地址）")
            return bytes to host
        }
        // 把所有失败地址拼进错误里：用户截图就能看出是"全被墙"还是"镜像返回垃圾"
        throw java.io.IOException(
            "下载失败（试过 ${tried.joinToString("/")}）：${last?.message ?: "无响应"}",
        )
    }

    /**
     * 校验下载内容是不是真的扩展包。
     *
     * - `.cs3` / `.apk` 都是 zip（jar 也是 zip），首两字节必为 `PK`；
     * - 命中镜像的错误页一般是 `<!DOCTYPE html>` / `<html>` / `{"message":…}`；
     * - 其它无法判定的字节不拦，交给 [ExtensionLoader] 报它自己的错。
     */
    private fun validatePayload(bytes: ByteArray, expectZip: Boolean): String? {
        if (bytes.size < 256) return "只回了 ${bytes.size} 字节，不是完整文件"
        if (!expectZip) return null
        if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) return null
        val head = String(bytes, 0, minOf(bytes.size, 240), Charsets.UTF_8).trim()
        return when {
            head.startsWith("<") -> "回的是网页而不是扩展包（被镜像拦截或 404 页）"
            head.startsWith("{") || head.startsWith("[") -> "回的是 JSON 报错而不是扩展包"
            else -> null
        }
    }

    suspend fun refresh(context: Context): Result<Int> = withContext(Dispatchers.IO) {
        if (loading) {
            // 上一轮超过 60 秒还挂着，视为已经死掉（比如页面切走时协程被取消），
            // 允许这次重来；否则按钮会永远停在「刷新中…」且点不动。
            if (System.currentTimeMillis() - loadingSince < 60_000) {
                return@withContext Result.success(plugins.size)
            }
        }
        loading = true
        loadingSince = System.currentTimeMillis()
        error = null
        runCatching {
            val repo = repoUrl(context)
            // 有人填 `…/repo`（目录式地址），有人填 `…/repo/index.min.json`（文件式）。
            // 目录式的直接 GET 会 404，所以失败后再补一次 index.min.json。
            val repoText = runCatching { fetch(repo) }.getOrElse { first ->
                val alt = repo.trimEnd('/') + "/index.min.json"
                runCatching { fetch(alt) }.getOrElse { throw first }
            }

            // Aniyomi / Mihon 索引：数组，元素带 apk 字段
            if (repoText.trim().startsWith("[")) {
                val arr = runCatching { JSONArray(repoText) }.getOrNull()
                val base = apkBase(repo)
                val looksAniyomi = arr != null && arr.length() > 0 &&
                    arr.optJSONObject(0)?.has("apk") == true
                if (looksAniyomi) {
                    val list = ArrayList<Plugin>()
                    for (i in 0 until arr!!.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val apk = o.optString("apk").takeIf { it.isNotBlank() } ?: continue
                        val sources = o.optJSONArray("sources")
                        val srcNames = (0 until (sources?.length() ?: 0))
                            .mapNotNull { sources?.optJSONObject(it)?.optString("name") }
                            .filter { it.isNotBlank() }
                        list += Plugin(
                            name = o.optString("name").ifBlank { apk },
                            internalName = o.optString("pkg").ifBlank { apk.substringBefore("-v") },
                            version = o.optInt("code", 1),
                            description = srcNames.joinToString(" / ").ifBlank { "（无站点信息）" },
                            authors = "",
                            url = "$base/apk/$apk",
                            tvTypes = "anime",
                            status = 1,
                            apk = true,
                            nsfw = o.optInt("nsfw", 0) > 0,
                        )
                    }
                    remotePlugins = list
                    rebuild()
                    refreshInstalled(context)
                    return@withContext Result.success(list.size)
                }
            }
            val lists = runCatching {
                JSONObject(repoText).optJSONArray("pluginLists")
            }.getOrNull()
            // 也允许直接把 plugins.json 地址填进来
            val urls = when {
                lists != null -> (0 until lists.length()).mapNotNull { lists.optString(it) }
                repoText.trim().startsWith("[") -> listOf(repo)
                else -> emptyList()
            }
            if (urls.isEmpty()) error("repo.json 里没有 pluginLists")

            val all = ArrayList<Plugin>()
            for (u in urls) {
                val text = runCatching { fetch(u) }.getOrNull() ?: continue
                all += parsePlugins(text)
            }
            // 关键：与内置快照**合并**，不是覆盖。
            // 以前远端只回 5 条就把整张列表换成 5 条，用户看到的正是「插件只剩 5 个」。
            remotePlugins = all
            rebuild()
            refreshInstalled(context)
            plugins.size
        }.onFailure { error = it.message ?: "仓库读取失败" }.also { loading = false }
    }

    suspend fun install(context: Context, plugin: Plugin): Result<String> = withContext(Dispatchers.IO) {
        busy = plugin.key
        // Zangetsu 的源是纯文本 JS，走独立运行时，不经过 dex 容器
        if (plugin.ext == "js") {
            val r = com.aiotvlauncher.data.zangetsu.ZangetsuStore
                .install(context, plugin.key, plugin.name, plugin.url)
            busy = null
            r.onSuccess { notice = it; error = null }
                .onFailure { error = it.message; notice = null }
            return@withContext r
        }
        runCatching {
            ExtensionLoader.init(context)
            val target = fileOf(context, plugin)
            if (target.exists()) { target.setWritable(true); target.delete() }
            val (bytes, via) = fetchBytes(plugin.url, expectZip = plugin.ext != "js")
            target.writeBytes(bytes)
            // 加载失败就把文件删掉：否则下次进页面 refreshInstalled 会把这份下载坏了（或 ABI 不匹配）
            // 的包当成"已安装"，按钮显示「移除」，用户以为装上了却一直用不了。
            val handle = runCatching { ExtensionLoader.loadFile(target, plugin.key).getOrThrow() }
                .getOrElse { e ->
                    runCatching { target.delete() }
                    throw e
                }
            refreshInstalled(context)
            // 把「经哪条线路下到的」也写出来：下次失败时用户能据此判断是镜像问题还是插件问题
            notice = "已安装 ${plugin.name}（${handle.abi.label} · ${bytes.size / 1024} KB · 经 $via）"
            error = null
            notice!!
        }.onFailure {
            error = "安装 ${plugin.name} 失败：${it.message ?: it.javaClass.simpleName}"
            notice = null
        }.also { busy = null }
    }

    /**
     * 安装 Aniyomi / Mihon 的 **APK 扩展**（这类扩展不是 .cs3，而是一个完整 apk，
     * 里面只有 classes.dex）。下载后直接交给 ExtensionLoader 当 dex 容器加载。
     */
    suspend fun installApk(context: Context, url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = url.trim()
            require(clean.startsWith("http")) { "请输入 http(s) 地址" }
            val name = clean.substringAfterLast('/').substringBefore('?').ifBlank { "extension.apk" }
            val dir = File(context.filesDir, "extensions").apply { mkdirs() }
            val target = File(dir, name)
            val (bytes, via) = fetchBytes(clean, expectZip = true)
            require(bytes.size > 1024) { "下载内容太小（${bytes.size}B），可能不是 apk" }
            if (target.exists()) { target.setWritable(true); target.delete() }
            target.writeBytes(bytes)
            val handle = runCatching { ExtensionLoader.loadFile(target, target.nameWithoutExtension).getOrThrow() }
                .getOrElse { e ->
                    runCatching { target.setWritable(true); target.delete() }
                    throw e
                }
            refreshInstalled(context)
            notice = "已安装 ${handle.simpleName}（${handle.abi.label} · 经 $via）"
            error = null
            "${handle.simpleName}（${handle.abi.label}）"
        }.onFailure {
            error = it.message ?: "安装失败"
        }
    }

    fun remove(context: Context, plugin: Plugin): Boolean =
        removeByKey(context, plugin.key, plugin.name, isZangetsu = plugin.ext == "js")

    /** 按 key 移除任意已安装扩展（覆盖仓库装的、手动导入 APK、Zangetsu JS 源）。 */
    fun removeByKey(
        context: Context,
        key: String,
        displayName: String = key,
        isZangetsu: Boolean = false,
    ): Boolean = runCatching {
        if (isZangetsu) {
            com.aiotvlauncher.data.zangetsu.ZangetsuStore.remove(context, key)
        } else {
            for (ext in listOf("cs3", "apk", "jar")) {
                val f = File(dir(context), "$key.$ext")
                if (f.exists()) { f.setWritable(true); f.delete() }
            }
            ExtensionLoader.forget(key)
            refreshInstalled(context)
        }
        installedTestStatus = installedTestStatus - key
        notice = "已移除 $displayName"
        error = null
        true
    }.getOrDefault(false)

    /** 对单个已安装插件做真实接口连通性测试（调用对应 SourceProvider.test）。 */
    suspend fun testInstalled(
        context: Context,
        key: String,
        isZangetsu: Boolean,
    ): InstalledTestResult = withContext(Dispatchers.IO) {
        testingInstalled = testingInstalled + key
        val start = System.currentTimeMillis()
        val result = try {
            val provider = if (isZangetsu) {
                com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(context)
                val entry = com.aiotvlauncher.data.zangetsu.ZangetsuStore.entries
                    .firstOrNull { it.id == key }
                    ?: error("未找到已安装的 Zangetsu 插件：$key")
                com.aiotvlauncher.data.zangetsu.ZangetsuProvider(entry)
            } else {
                ExtensionLoader.init(context)
                ExtensionLoader.awaitReady(6_000)
                var handle = ExtensionLoader.handles.firstOrNull {
                    it.sourceKey.equals(key, ignoreCase = true) ||
                        it.simpleName.equals(key, ignoreCase = true) ||
                        it.className.contains(key, ignoreCase = true)
                }
                if (handle == null) {
                    val file = listOf("cs3", "apk", "jar")
                        .map { File(dir(context), "$key.$it") }
                        .firstOrNull { it.exists() }
                    if (file != null) {
                        handle = ExtensionLoader.loadFile(file, key).getOrThrow()
                    }
                }
                val loaded = handle ?: error("插件尚未加载到内存（可能不兼容当前宿主）")
                ExtensionHub.providerFor(loaded)
            }
            val msg = kotlinx.coroutines.withTimeout(20_000L) { provider.test().getOrThrow() }
            InstalledTestResult(true, msg, System.currentTimeMillis() - start)
        } catch (e: Throwable) {
            InstalledTestResult(
                ok = false,
                message = e.message?.take(120) ?: e.javaClass.simpleName,
                ms = System.currentTimeMillis() - start,
            )
        }
        installedTestStatus = installedTestStatus + (key to result)
        testingInstalled = testingInstalled - key
        result
    }

    /** 依次测试所有已安装的 Dex 与 Zangetsu 插件。 */
    suspend fun testAllInstalled(context: Context) = withContext(Dispatchers.IO) {
        refreshInstalled(context)
        com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(context)
        val dexKeys = installed.toList()
        val zanIds = com.aiotvlauncher.data.zangetsu.ZangetsuStore.entries.map { it.id }
        var okCount = 0
        for (k in dexKeys) {
            if (testInstalled(context, k, isZangetsu = false).ok) okCount++
        }
        for (id in zanIds) {
            if (testInstalled(context, id, isZangetsu = true).ok) okCount++
        }
        val total = dexKeys.size + zanIds.size
        notice = if (total == 0) "当前没有已安装的扩展插件" else "已测 $total 个插件：$okCount 个正常"
        error = null
    }
}
