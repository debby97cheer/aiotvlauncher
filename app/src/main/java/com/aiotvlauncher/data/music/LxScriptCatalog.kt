package com.aiotvlauncher.data.music

import android.content.Context
import com.aiotvlauncher.data.tvbox.Http
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 随包内置的洛雪（LX-Music v2）音源脚本条目（来自 `pdone/lx-music-source` 与 `xzh767/lxmusic-source-all`）。
 */
data class LxScriptEntry(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val repo: String,
    val file: String,
    val recommended: Boolean,
)

/**
 * 内置洛雪 v2 脚本目录加载与缓存。
 *
 * `assets/music_sources/manifest.json` 仅在 [init] 读取一次（< 15KB），
 * 各 `.js` 脚本内容按需惰性读取，不在冷启动阶段占用内存。
 */
object LxScriptCatalog {

    private var appContext: Context? = null

    @Volatile
    var entries: List<LxScriptEntry> = emptyList()
        private set

    private val codeCache = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (entries.isNotEmpty()) return
        val raw = runCatching {
            ctx.assets.open("music_sources/manifest.json").bufferedReader().use { it.readText() }
        }.getOrNull().orEmpty()
        if (raw.isNotBlank()) {
            entries = parseManifestJson(raw)
        }
    }

    /** 转换为 [MusicSourceDef] 列表，供 [MusicSourceStore] 合并进内置音源。 */
    fun toSourceDefs(): List<MusicSourceDef> = entries.map { e ->
        MusicSourceDef(
            key = "lx_${e.id}",
            name = e.name,
            kind = MusicSourceKind.LX_SCRIPT,
            url = "asset://music_sources/${e.file}",
            upstream = e.repo,
            builtin = true,
            enabled = true,
        )
    }

    fun isRecommendedKey(key: String): Boolean {
        val id = key.removePrefix("lx_")
        return entries.any { it.id == id && it.recommended }
    }

    /** 按 [MusicSourceDef] 读取脚本源码：优先读资产与内存缓存，远程 `.js` 走网络并落盘缓存。 */
    suspend fun loadCode(def: MusicSourceDef): String {
        codeCache[def.key]?.let { return it }
        val url = def.url.trim()
        val code = if (url.startsWith("asset://", ignoreCase = true)) {
            val ctx = appContext ?: error("LxScriptCatalog 未初始化")
            val assetPath = url.removePrefix("asset://").trimStart('/')
            ctx.assets.open(assetPath).bufferedReader().use { it.readText() }
        } else {
            val disk = appContext?.let { ctx ->
                File(File(ctx.filesDir, "lx_scripts").apply { mkdirs() }, "${def.key}.js")
            }
            val net = runCatching { Http.getText(url, timeoutMs = 15_000) }.getOrNull()
            if (!net.isNullOrBlank()) {
                runCatching { disk?.writeText(net, Charsets.UTF_8) }
                net
            } else if (disk != null && disk.isFile) {
                disk.readText(Charsets.UTF_8)
            } else {
                error("无法下载脚本：$url")
            }
        }
        require(code.isNotBlank()) { "音源脚本为空：${def.name}" }
        codeCache[def.key] = code
        return code
    }

    /** 纯 JVM 可测试的清单解析（基于 Gson，R8 安全）。 */
    fun parseManifestJson(raw: String): List<LxScriptEntry> = runCatching {
        val arr = JsonParser.parseString(raw).asJsonArray
        arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            fun str(k: String) = if (o.has(k) && !o.get(k).isJsonNull) o.get(k).asString else ""
            val id = str("id").trim()
            val file = str("file").trim()
            if (id.isBlank() || file.isBlank()) return@mapNotNull null
            LxScriptEntry(
                id = id,
                name = str("name").ifBlank { id },
                version = str("version"),
                author = str("author"),
                description = str("description"),
                repo = str("repo"),
                file = file,
                recommended = o.has("recommended") && !o.get("recommended").isJsonNull && o.get("recommended").asBoolean,
            )
        }
    }.getOrDefault(emptyList())
}
