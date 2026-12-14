package com.aiotvlauncher.data.reader.ln

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * LNReader 扩展仓库（轻小说生态）。
 *
 * ## 和另外三种生态的关系
 * | 生态 | 分发物 | 宿主 |
 * |---|---|---|
 * | CloudStream | `.cs3`（dex） | [com.aiotvlauncher.data.ext.CloudStreamProvider] |
 * | Aniyomi / Mihon | `.apk`（dex） | [com.aiotvlauncher.data.ext.AnimeSourceProvider] |
 * | Stremio | addon manifest（HTTP） | [com.aiotvlauncher.data.providers.StremioProvider] |
 * | **LNReader** | **`.js`（CommonJS）** | [LnReaderSource] + WebView |
 *
 * LNReader 的插件是**纯 JS**，不需要 dex：索引是一份 `plugins.min.json` 数组，
 * 每个元素的 `url` 指向一个 `.js`。装 = 下载到 `files/lnreader/<id>.js`，
 * 用 = 在 WebView 里 `require` 一遍（垫片见 `assets/ln_prelude.js`）。
 *
 * 索引地址官方只有一个：
 * `https://raw.githubusercontent.com/LNReader/lnreader-plugins/plugins/v3.0.0/.dist/plugins.min.json`
 * 但国内 raw 经常连不上，所以和「扩展插件」一样走一次 gh-proxy 镜像兜底。
 */
object LnRepo {

    const val DEFAULT_REPO =
        "https://raw.githubusercontent.com/LNReader/lnreader-plugins/plugins/v3.0.0/.dist/plugins.min.json"

    private const val PREF = "ln_repo"
    private const val K_REPO = "repo_url"
    private const val META = "installed.json"

    /** 索引里的一条插件。 */
    data class Item(
        val id: String,
        val name: String,
        val lang: String,
        val version: String,
        val site: String,
        val url: String,
        val icon: String = "",
    ) {
        val chinese: Boolean get() = lang.contains("中文") || lang.contains("汉语")
    }

    var items by mutableStateOf<List<Item>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null)
    var busy by mutableStateOf<String?>(null); private set
    var installed by mutableStateOf<List<Item>>(emptyList()); private set

    fun repoUrl(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_REPO, null)
            ?: DEFAULT_REPO

    fun saveRepo(context: Context, url: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_REPO, url.trim()).apply()
    }

    fun dir(context: Context): File = File(context.filesDir, "lnreader").apply { mkdirs() }

    fun fileOf(context: Context, id: String): File = File(dir(context), "$id.js")

    fun isInstalled(context: Context, id: String): Boolean = fileOf(context, id).exists()

    /** 插件在 WebView 里的命名空间 key（与 ReaderHub 的 Entry.key 一致）。 */
    fun keyOf(id: String): String = "ln:$id"

    fun idOf(key: String): String = key.removePrefix("ln:")

    // ───────────────────── 已安装清单 ─────────────────────

    /** 读安装清单；文件在但清单里没有的，用 id 兜底造一条（升级/手动拷贝的遗留）。 */
    fun loadInstalled(context: Context): List<Item> {
        val meta = File(dir(context), META)
        val fromFile = runCatching {
            val arr = JSONArray(meta.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Item(
                    id = id,
                    name = o.optString("name").ifBlank { id },
                    lang = o.optString("lang"),
                    version = o.optString("version"),
                    site = o.optString("site"),
                    url = o.optString("url"),
                    icon = o.optString("icon"),
                )
            }
        }.getOrDefault(emptyList())

        val onDisk = dir(context).listFiles { f -> f.extension == "js" }
            ?.map { it.nameWithoutExtension }.orEmpty()
        val known = fromFile.filter { it.id in onDisk }
        val extra = onDisk.filter { id -> known.none { it.id == id } }.map { id ->
            Item(id = id, name = id, lang = "", version = "", site = "", url = "")
        }
        return (known + extra).sortedBy { it.name.lowercase() }.also { installed = it }
    }

    private fun saveInstalled(context: Context, list: List<Item>) {
        val arr = JSONArray()
        list.forEach { i ->
            arr.put(
                JSONObject()
                    .put("id", i.id).put("name", i.name).put("lang", i.lang)
                    .put("version", i.version).put("site", i.site).put("url", i.url)
                    .put("icon", i.icon)
            )
        }
        File(dir(context), META).writeText(arr.toString())
        installed = list
    }

    // ───────────────────── 网络 ─────────────────────

    private fun mirrors(url: String): List<String> =
        if (url.contains("raw.githubusercontent.com")) {
            listOf(url, "https://gh-proxy.com/" + url, "https://ghfast.top/" + url)
        } else {
            listOf(url)
        }

    private suspend fun fetch(url: String, timeoutMs: Int = 15_000): String {
        var last: Throwable? = null
        for (m in mirrors(url)) {
            runCatching { Http.getText(m, timeoutMs = timeoutMs) }
                .onSuccess { if (it.isNotBlank()) return it }
                .onFailure { last = it }
        }
        throw last ?: IllegalStateException("拉取失败")
    }

    // ───────────────────── 索引 ─────────────────────

    suspend fun refresh(context: Context): Result<Int> = withContext(Dispatchers.IO) {
        if (loading) return@withContext Result.success(items.size)
        loading = true
        error = null
        runCatching {
            val text = fetch(repoUrl(context), 20_000)
            val arr = runCatching { JSONArray(text) }
                .getOrElse { error("索引不是 JSON 数组，确认填的是 plugins.min.json 地址"); return@runCatching 0 }
            val list = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").takeIf { it.startsWith("http") } ?: continue
                val id = o.optString("id").ifBlank { url.substringAfterLast('/').removeSuffix(".js") }
                if (id.isBlank()) continue
                list += Item(
                    id = id,
                    name = o.optString("name").ifBlank { id },
                    lang = o.optString("lang"),
                    version = o.optString("version"),
                    site = o.optString("site"),
                    url = url,
                    icon = o.optString("iconUrl"),
                )
            }
            // 中文源排前面：这是给中文用户看的列表
            items = list.sortedWith(compareBy({ if (it.chinese) 0 else 1 }, { it.name.lowercase() }))
            loadInstalled(context)
            items.size
        }.onFailure {
            error = "仓库读取失败：${it.message}"
        }.also { loading = false }
    }

    // ───────────────────── 安装 / 卸载 ─────────────────────

    /**
     * 安装一个插件。
     *
     * **装之前先跑一遍**：把这坨 JS 交给 WebView 做一次模块求值，跑不起来就不落盘。
     * 装完才发现"点进去报错"比装不上更让人恼火。
     */
    suspend fun install(context: Context, item: Item): Result<String> = withContext(Dispatchers.IO) {
        busy = item.id
        error = null
        runCatching {
            val text = fetch(item.url, 30_000)
            require(text.length > 200) { "插件内容过小（${text.length} 字节），可能不是有效的 .js" }
            val key = keyOf(item.id)
            val info = com.aiotvlauncher.data.js.JsRuntime.lnInstall(key, text).getOrThrow()
            val methods = info.optJSONArray("methods")?.let { a ->
                (0 until a.length()).map { a.optString(it) }
            }.orEmpty()
            require(methods.any { it == "parseNovel" || it == "parseChapter" || it == "popularNovels" }) {
                "这个 JS 不是 LNReader 插件（没有 parseNovel / popularNovels）"
            }
            fileOf(context, item.id).writeText(text)
            val merged = loadInstalled(context).filterNot { it.id == item.id } + item.copy(
                name = info.optString("name").ifBlank { item.name },
                site = info.optString("site").ifBlank { item.site },
            )
            saveInstalled(context, merged.sortedBy { it.name.lowercase() })
            ReaderHub.syncLnSources(context)
            val can = buildList {
                add("目录")
                if ("searchNovels" in methods) add("搜索")
                if ("parseChapter" in methods) add("正文")
            }.joinToString("/")
            notice = "已安装「${item.name}」· 支持 $can"
            notice!!
        }.onFailure {
            error = "安装「${item.name}」失败：${it.message}"
        }.also { busy = null }
    }

    fun remove(context: Context, id: String): Boolean = runCatching {
        val f = fileOf(context, id)
        if (f.exists()) { f.setWritable(true); f.delete() }
        saveInstalled(context, loadInstalled(context).filterNot { it.id == id })
        ReaderHub.syncLnSources(context)
        notice = "已移除「$id」"
        true
    }.getOrDefault(false)

    /** 读出插件源码，交给运行时。 */
    fun codeOf(context: Context, id: String): String? =
        runCatching { fileOf(context, id).takeIf { it.exists() }?.readText() }.getOrNull()
}
