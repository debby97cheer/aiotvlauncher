package com.aiotvlauncher.data.webox

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.File

/**
 * WeBox 脚本目录。
 *
 * ## 与 WeBox 的差异
 * WeBox 用的是应用私有目录 `files/library/scripts/` + `library/modules.json` 登记表，
 * 用户只能通过系统文件选择器一个个导入。本工程改成一个**可直接往里丢文件**的外部目录：
 *
 * ```
 * /sdcard/NextTV/webox/    ← 放 *.webox.js
 * ```
 *
 * 这样做的两个理由：
 * 1. 电视盒子上没有好用的文件选择器，用 adb push / 局域网文件管理器丢进去最省事；
 * 2. 「同一文件夹下多个 js 一起生效」这件事本身是**扫描**语义，而不是导入语义 ——
 *    清单文件一旦和磁盘不同步（删了文件没删清单），就会出现「列表里有、点开报错」。
 *    直接以磁盘为准，永远不会有这种不一致。
 *
 * 应用私有目录 `filesDir/webox` 作为兜底：没有存储权限时仍然能读。
 */
object WeboxStore {

    private const val TAG = "WeboxStore"
    private const val PREF = "nexttv_webox"
    private const val K_DISABLED = "disabled_ids"
    /** 内置脚本只释放一次；升级内置包时改版本号才会补装新的。 */
    private const val K_BUNDLED = "bundled_v1"
    private const val BUNDLED_ASSET_DIR = "webox/scripts"
    private const val BUNDLED_INDEX = "manifest.txt"

    /** 支持明文 .webox.js / .js，以及 WBXJS1. 加密的 .webox.enc / .enc（配合 webox-script-keys.json 自动解密）。 */
    private val SUFFIXES = listOf(".webox.js", ".js", ".webox.enc", ".enc")

    @Volatile
    private var app: Context? = null

    @Volatile
    var lastError: String? = null
        private set

    var scripts by androidx.compose.runtime.mutableStateOf<List<WeboxScript>>(emptyList())
        private set

    fun init(context: Context) {
        // 避免外置插件反射传入 pluginCtx 覆盖宿主 ApplicationContext
        if (app == null) {
            var base: Context = context
            var guard = 0
            while (base is android.content.ContextWrapper &&
                base.applicationContext === base &&
                guard < 6
            ) {
                base = base.baseContext ?: break
                guard++
            }
            app = base.applicationContext
        }
        val hostCtx = app ?: context.applicationContext
        com.aiotvlauncher.data.js.QuickJsBridge.init(hostCtx)
        WeboxHost.init(hostCtx)
        // 冷启动在后台做两件事：首次把内置脚本释放到脚本目录，再扫一次。
        // 影视页「源设置」直接读 scripts 构造源列表，不能等用户先进设置页才出现。
        Thread({
            runCatching { installBundled(context.applicationContext) }
            runCatching { scan() }
        }, "webox-init-scan").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 首次启动把 assets 里的内置脚本释放到 [dir]。
     *
     * 三条约定（和工程其它「内置源」一致）：
     * 1. **只装一次**：用 `K_BUNDLED` 打标记，用户之后删掉某个内置脚本，
     *    重启不会偷偷复活 —— 删了就是删了；
     * 2. **不覆盖**：目标已存在（用户自己放过 / 改过同名文件）就跳过；
     * 3. 释放与「能不能看见」无关，可见性统一由 `HiddenGate` 高级模式门控。
     *
     * assets 里用 ASCII 文件名（中文 assets 名在 aapt/Windows 上容易出兼容问题），
     * 真正的显示名由 `manifest.txt` 映射，脚本自己的 name 仍取自 `WeBox.define`。
     */
    /** 开源空壳版不释放内置脚本，仅扫描用户自行放入或扫码上传的脚本文件。 */
    private fun installBundled(ctx: Context) = Unit

    /** 开源空壳版无内置脚本，仅重新扫描脚本目录。 */
    fun restoreBundled(): Int = scan().size

    /** 首选独立外部目录（与私有版 NextTV/webox 彻底隔离）；不可写时退回私有目录。 */
    fun dir(): File {
        val ctx = app ?: error("WeboxStore 未初始化")
        val external = runCatching {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStorageDirectory(), "aiotvlauncher/webox")
        }.getOrNull()
        if (external != null && (external.isDirectory || external.mkdirs() || external.canWrite())) {
            return external
        }
        return File(ctx.filesDir, "webox").also { it.mkdirs() }
    }

    fun dirLabel(): String = dir().absolutePath

    /** 读取脚本源码；若为 WBXJS1. 加密容器则自动通过 webox-script-keys.json 解密。 */
    fun readSource(file: File): WeboxEncCodec.ReadResult {
        val searchDirs = buildList {
            runCatching { dir() }.getOrNull()?.let { add(it) }
            app?.let { add(File(it.filesDir, "webox")) }
        }
        return WeboxEncCodec.readScriptSource(file, searchDirs, app)
    }

    /** 当前已加载的解密密钥 id 列表（来自目录或应用私有目录的 webox-script-keys.json）。 */
    fun loadedKeyIds(): List<Int> {
        val searchDirs = buildList {
            runCatching { dir() }.getOrNull()?.let { add(it) }
            app?.let { add(File(it.filesDir, "webox")) }
        }
        return WeboxEncCodec.loadKeys(searchDirs, app).keys.sorted()
    }

    fun keyStatusSummary(): String {
        val ids = loadedKeyIds()
        return if (ids.isEmpty()) {
            "未配置（扫码上传或放入 ${WeboxEncCodec.KEYS_FILE_NAME} 即可直接导入 .webox.enc）"
        } else {
            "已就绪（key_id: ${ids.joinToString(", ")}，支持直接导入 .webox.enc）"
        }
    }

    /** 扫描目录。IO 线程调用。 */
    fun scan(): List<WeboxScript> {
        lastError = null
        val root = runCatching { dir() }.getOrElse {
            lastError = "取不到脚本目录：${it.message}"
            return emptyList()
        }
        val files = runCatching {
            root.listFiles { f -> f.isFile && SUFFIXES.any { f.name.endsWith(it, ignoreCase = true) } }
                ?.sortedBy { it.name.lowercase() }
                .orEmpty()
        }.getOrElse {
            lastError = "读取目录失败：${it.message}"
            emptyList()
        }
        val parsed = files.map { f ->
            runCatching {
                when (val res = readSource(f)) {
                    is WeboxEncCodec.ReadResult.Plain ->
                        WeboxScript.parse(f, res.source, encrypted = res.encrypted)
                    is WeboxEncCodec.ReadResult.Failure -> {
                        val baseName = f.name.removeSuffix(".webox.enc").removeSuffix(".enc")
                        WeboxScript(
                            file = f,
                            id = "",
                            name = baseName.ifBlank { f.name },
                            version = "WBXJS1",
                            api = "enc",
                            encrypted = true,
                            error = res.reason,
                        )
                    }
                }
            }.getOrElse { WeboxScript(f, "", f.name, "", "", error = "读取失败：${it.message}") }
        }
        // 同一个 id 出现两次时只留第一个：两份实现的同一源，行为不可预测
        val seen = mutableSetOf<String>()
        val dedup = parsed.filter { s ->
            s.id.isBlank() || seen.add(s.id)
        }
        scripts = dedup
        Log.i(TAG, "扫描 ${root.absolutePath}：${dedup.size} 个脚本（可用 ${dedup.count { it.ok }}）")
        return dedup
    }

    fun enabled(script: WeboxScript): Boolean {
        val ids = disabledIds()
        return script.ok && script.id !in ids
    }

    fun setEnabled(script: WeboxScript, on: Boolean) {
        val ctx = app ?: return
        val ids = disabledIds().toMutableSet()
        if (on) ids.remove(script.id) else ids.add(script.id)
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putStringSet(K_DISABLED, ids).apply()
        // scripts 是 Compose state，换一份引用才能让影视页「源设置」立刻
        // 加上/摘掉这个源，而不是要等下次扫描或重启。
        scripts = scripts.toList()
    }

    private fun disabledIds(): Set<String> {
        val ctx = app ?: return emptySet()
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getStringSet(K_DISABLED, emptySet()).orEmpty()
    }

    /** 可用（解析成功且未被停用）的脚本。 */
    fun active(): List<WeboxScript> = scripts.filter { enabled(it) }

    fun delete(script: WeboxScript): Boolean {
        val deleted = runCatching { !script.file.exists() || script.file.delete() }.getOrDefault(false)
        if (deleted) {
            app?.let { ctx ->
                if (script.id.isNotBlank()) {
                    val ids = disabledIds().toMutableSet()
                    if (ids.remove(script.id)) {
                        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                            .putStringSet(K_DISABLED, ids).apply()
                    }
                }
            }
            scripts = scripts.filterNot { it.file.absolutePath == script.file.absolutePath }
        }
        return deleted
    }

    /** 一键清空目录下全部 WeBox 脚本文件并刷新列表。 */
    fun clearAll(): Int {
        var count = 0
        scripts.forEach { s ->
            if (runCatching { s.file.delete() }.getOrDefault(false)) count++
        }
        app?.getSharedPreferences(PREF, Context.MODE_PRIVATE)?.edit()?.remove(K_DISABLED)?.apply()
        scripts = emptyList()
        return count
    }

    // ───────────────────── 脚本级设置 / 持久化 store ─────────────────────

    /**
     * 对应 WeBox 的 `ctx.settings` 与 `ctx.store`。
     *
     * 前者是用户在「设置」里填的值（脚本 manifest 的 `settings.fields` 给了默认值，
     * 默认值在 JS 侧合并，这里只存用户显式改过的）；
     * 后者是脚本自己的键值存储 —— `瓜子` 把 deviceId/token 写进去，
     * `one一个` 把会话写进去，**下一次调用要读得回来**。
     *
     * 这两样都必须落在磁盘上：本宿主是「一次调用一个 JS 引擎」，
     * 内存里的东西在 [WeboxHost.run] 返回时就没了。
     */
    private val stateLock = Any()

    fun settingsJson(scriptId: String): String {
        val ctx = app ?: return "{}"
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString("settings:$scriptId", "{}") ?: "{}"
    }

    fun saveSettings(scriptId: String, json: String) {
        val ctx = app ?: return
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("settings:$scriptId", json).apply()
    }

    fun stateJson(scriptId: String): String {
        val ctx = app ?: return "{}"
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString("state:$scriptId", "{}") ?: "{}"
    }

    // ───────────────────── 出站代理 ─────────────────────

    /**
     * 脚本 HTTP 的出站代理，形如 `127.0.0.1:7890` 或 `192.168.1.10:7890`；空串表示直连。
     *
     * 为什么需要它：这些源大多在墙外，直连的表现是「域名解析到 0.0.0.0」
     * 或「TLS 被 reset」，脚本只能报 NETWORK，看不出是网络环境问题。
     * 电视盒子上装代理客户端很麻烦，更常见的做法是让盒子走 PC 上的代理：
     * 填 PC 的**局域网地址**（例如 `192.168.1.5:7890`），前提是代理软件监听 0.0.0.0
     * 且允许局域网接入。实测这比 `adb reverse tcp:7890 tcp:7890` 稳 —— 盒子上的
     * 7890 常被别的程序占用，换端口后 reverse 的 CONNECT 又拿不到响应。
     */
    fun proxy(): String {
        val ctx = app ?: return ""
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString("proxy", "") ?: ""
    }

    fun setProxy(value: String) {
        val ctx = app ?: return
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("proxy", value.trim()).apply()
    }

    /** 写入一个键。[value] 是该值的 JSON 文本；传 null 表示删除。 */
    fun stateSet(scriptId: String, key: String, value: String?) {
        val ctx = app ?: return
        synchronized(stateLock) {
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val o = runCatching { org.json.JSONObject(prefs.getString("state:$scriptId", "{}") ?: "{}") }
                .getOrElse { org.json.JSONObject() }
            if (value.isNullOrEmpty()) {
                o.remove(key)
            } else {
                // 存进去的是「解析后的值」，不是字符串：nextValue 把 "abc" / {..} / 12 都还原
                val parsed = runCatching { org.json.JSONTokener(value).nextValue() }.getOrNull()
                if (parsed == null) o.remove(key) else o.put(key, parsed)
            }
            prefs.edit().putString("state:$scriptId", o.toString()).apply()
        }
    }
}
