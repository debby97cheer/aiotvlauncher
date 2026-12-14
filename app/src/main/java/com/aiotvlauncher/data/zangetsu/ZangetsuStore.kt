package com.aiotvlauncher.data.zangetsu

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 已安装的 Zangetsu provider（`files/zangetsu/<id>.js` + `<id>.json` 元数据）。
 *
 * 为什么不塞进 `files/extensions/`：那里是 .cs3 / .apk 的 dex 容器，`ExtensionLoader`
 * 会把它们当 ABI 包去解析；Zangetsu 的源是纯文本 JS，走的是完全不同的运行时
 * （[ZangetsuRuntime]），混在一起会让「已装列表」和加载路径互相干扰。
 */
object ZangetsuStore {

    data class Entry(
        val id: String,
        val name: String,
        val url: String,
        val type: String,
        val version: String,
    )

    var entries by mutableStateOf<List<Entry>>(emptyList())
        private set
    var status by mutableStateOf("未加载")
    var error by mutableStateOf<String?>(null)
    /** 正在安装/加载的 provider id。 */
    var busy by mutableStateOf<String?>(null)
        private set

    val installedIds: Set<String> get() = entries.map { it.id }.toSet()

    fun dir(context: Context): File = File(context.filesDir, "zangetsu").apply { mkdirs() }
    fun fileOf(context: Context, id: String): File = File(dir(context), "$id.js")
    private fun metaOf(context: Context, id: String): File = File(dir(context), "$id.json")

    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
        ZangetsuRuntime.init(context)
        entries = scan(context)
        status = if (entries.isEmpty()) "未安装 Zangetsu 源" else "已安装 ${entries.size} 个 Zangetsu 源（按需加载）"
    }

    /** 按需把单个 Zangetsu provider 脚本装入运行时（避免冷启动拉起 WebView 占用百兆内存或触发早启崩溃）。 */
    suspend fun ensureLoaded(id: String): Boolean {
        if (ZangetsuRuntime.isLoaded(id)) return true
        val ctx = appCtx ?: return false
        val f = fileOf(ctx, id)
        if (!f.exists()) return false
        return runCatching {
            val code = withContext(Dispatchers.IO) { f.readText() }
            ZangetsuRuntime.load(id, code).isSuccess
        }.getOrDefault(false)
    }

    fun scan(context: Context): List<Entry> = dir(context).listFiles { f -> f.extension == "json" }
        ?.mapNotNull { f ->
            runCatching {
                val o = JSONObject(f.readText())
                val id = o.optString("id").ifBlank { f.nameWithoutExtension }
                if (!fileOf(context, id).exists()) return@runCatching null
                Entry(
                    id = id,
                    name = o.optString("name").ifBlank { id },
                    url = o.optString("url"),
                    type = o.optString("type"),
                    version = o.optString("version"),
                )
            }.getOrNull()
        }
        ?.sortedBy { it.name.lowercase() }
        .orEmpty()

    /**
     * 安装一个 provider：下载 js → 落盘 → 装进运行时 → 调 getInfo 验证。
     *
     * 验证这一步是刻意的：仓库里偶尔有语法过时/依赖缺失的源，装完直接标「可用」
     * 会让用户在浏览页才发现打不开。getInfo 失败就删文件、如实报错。
     */
    suspend fun install(
        context: Context,
        id: String,
        name: String,
        url: String,
        code: String? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        busy = id
        runCatching {
            require(id.isNotBlank()) { "provider id 为空" }
            require(url.startsWith("http")) { "地址无效" }
            // 这些 provider 的 .js 也躺在 GitHub 上，raw 直连在国内同样被 RST。
            // 逐个镜像试，别让「装 Zangetsu 源」这条路上留一个单点失败。
            val js = code ?: run {
                var last: Throwable? = null
                var text: String? = null
                for (m in com.aiotvlauncher.data.ext.GitHubMirror.candidates(url)) {
                    runCatching { Http.getText(m, timeoutMs = 25_000) }
                        .onSuccess { text = it }
                        .onFailure { last = it }
                    if (text != null) break
                }
                text ?: throw (last ?: IllegalStateException("下载脚本失败 $url"))
            }.also {
                if (it.length < 200) error("脚本内容过小（${it.length} 字节）")
            }
            // 有些源写法依赖文件末尾换行，补一个无害
            fileOf(context, id).writeText(if (js.endsWith("\n")) js else "$js\n")

            ZangetsuRuntime.init(context)
            ZangetsuRuntime.load(id, js).getOrThrow()
            val infoRaw = ZangetsuRuntime.call(id, "getInfo")
                ?: error("getInfo 没有返回内容")
            val info = runCatching { JSONObject(infoRaw) }.getOrElse { error("getInfo 返回的不是对象") }
            val realName = info.optString("name").ifBlank { name }
            if (info.optString("name").isBlank()) error("getInfo 缺少 name 字段")

            metaOf(context, id).writeText(
                JSONObject()
                    .put("id", id)
                    .put("name", realName)
                    .put("url", url)
                    .put("type", info.optString("type"))
                    .put("version", info.optString("version"))
                    .toString(),
            )
            entries = scan(context)
            status = "已安装 ${entries.size} 个 Zangetsu 源"
            error = null
            "已安装 $realName（${info.optString("type")} · v${info.optString("version")}）"
        }.onFailure {
            runCatching { fileOf(context, id).delete() }
            error = "安装失败：${it.message}"
        }.also { busy = null }
    }

    fun remove(context: Context, id: String): Boolean = runCatching {
        fileOf(context, id).delete()
        metaOf(context, id).delete()
        entries = scan(context)
        status = if (entries.isEmpty()) "未安装 Zangetsu 源" else "已安装 ${entries.size} 个 Zangetsu 源"
        true
    }.getOrDefault(false)

    /** 冷启动把所有已装的源装进运行时（逐个，失败不影响其它）。 */
    suspend fun loadAll(context: Context): Int {
        ZangetsuRuntime.init(context)
        var ok = 0
        for (e in scan(context)) {
            val f = fileOf(context, e.id)
            if (!f.exists()) continue
            runCatching { ZangetsuRuntime.load(e.id, f.readText()) }.onSuccess { ok++ }
        }
        entries = scan(context)
        return ok
    }

    fun providers(): List<ZangetsuProvider> =
        entries.map { ZangetsuProvider(it) }
}
