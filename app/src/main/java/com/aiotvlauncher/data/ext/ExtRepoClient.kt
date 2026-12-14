package com.aiotvlauncher.data.ext

import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * 内置源的拉取 / 解析 / 可用性测试。
 *
 * 四种索引格式（见 [RepoKind]）在这里统一成 `List<ExtensionStore.Plugin>`：
 *
 * - **CloudStream**：`repo.json` 只是目录，真正的条目在 `pluginLists[]` 指向的
 *   `plugins.json` 里；条目带 `url`（.cs3 直链）。
 * - **Aniyomi / Mihon 新版 JSON**：`{ extensionList: { extensions: [...] } }`，
 *   条目用 `packageName` + `resources.apkUrl`，成人标记是 `contentWarning`。
 * - **Mihon protobuf**：gzip 过的二进制，扩展列表在**字段 101**（不是常见的 4），
 *   每条内部字段 1=名称、2=包名、3=apk、5=code、6=versionName、8=sources。
 *   这套 schema 里**没有** nsfw 字段，只能按名称/包名识别。
 * - **Zangetsu**：`{ sources: [{ id, file: "providers/x.js" }] }`，`file` 相对仓库根目录。
 *
 * 所有请求都带镜像兜底：`raw.githubusercontent.com` 在国内经常直接超时，
 * 失败后自动改走 gh-proxy / ghfast（只改写请求地址，展示给用户的仍是原始地址）。
 */
object ExtRepoClient {

    private const val TAG = "ExtRepoClient"

    /** 成人向关键词：四个仓库里只有 yuzono 有显式标记，其余靠这套词表识别。 */
    private val NSFW_WORDS = Regex(
        "(?i)(porn|hentai|nhentai|e-?hentai|adult|xxx|nsfw|18\\+|r18|erotic|milf|jav|" +
            "doujin|lewd|smut|fakku|hitomi|asmhentai|3hentai|luscious|" +
            "里番|成人|福利|无码|本子|色情|成人向)",
    )

    fun looksNsfw(vararg texts: String?): Boolean =
        texts.any { t -> !t.isNullOrBlank() && NSFW_WORDS.containsMatchIn(t) }

    data class LoadResult(
        val status: RepoStatus,
        val plugins: List<ExtensionStore.Plugin>,
    )

    // ───────────────────────────── 网络 ─────────────────────────────

    /**
     * 镜像顺序。
     *
     * `raw.githubusercontent.com` 在这个网络环境里直连经常卡满 15 秒超时才失败
     * （实测 Yūzōnō 那个 250 条的索引因此耗掉 83 秒），所以 raw 域名**先走镜像**；
     * `github.com` 本身可达，保持直连优先。每个候选都试，不会因为镜像挂了就失败。
     */
    private fun mirrors(url: String): List<String> {
        val out = ArrayList<String>(3)
        if (url.contains("raw.githubusercontent.com")) {
            out += "https://gh-proxy.com/$url"
            out += "https://ghfast.top/$url"
            out += url
        } else if (url.contains("github.com/")) {
            out += url
            out += "https://gh-proxy.com/$url"
            out += "https://ghfast.top/$url"
        } else {
            out += url
        }
        return out
    }

    private suspend fun fetchText(url: String): Pair<String, String> {
        var last: Throwable? = null
        for (m in mirrors(url)) {
            runCatching { Http.getText(m, timeoutMs = 15_000) }
                .onSuccess { return it to m }
                .onFailure { last = it }
        }
        throw last ?: IllegalStateException("拉取失败")
    }

    private suspend fun fetchBytes(url: String): Pair<ByteArray, String> {
        var last: Throwable? = null
        for (m in mirrors(url)) {
            // retries = 1：线路轮询（默认/直连/代理）由 Http.getBytes 内部负责，
            // 这里外层还有镜像循环，再叠 3 次重试会让 6 个内置源串行加载拖到几分钟。
            runCatching { Http.getBytes(m, timeoutMs = 20_000, retries = 1) }
                .onSuccess { bytes ->
                    // 文件本身可能是 gzip（index.pb 就是），OkHttp 只解 HTTP 层的压缩
                    val raw = if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                        runCatching {
                            GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                        }.getOrDefault(bytes)
                    } else bytes
                    return raw to m
                }
                .onFailure { last = it }
        }
        throw last ?: IllegalStateException("下载失败")
    }

    // ───────────────────────────── 加载 ─────────────────────────────

    /**
     * 拉取并解析一个内置源。任何异常都收敛成失败状态，绝不抛出——调用方要在 UI 上
     * 逐条显示结果，不能让一个源挂掉整页。
     */
    suspend fun load(repo: BuiltinExtRepo): LoadResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        runCatching {
            val plugins = when (repo.kind) {
                RepoKind.CLOUDSTREAM -> loadCloudStream(repo)
                RepoKind.ANIYOMI -> loadAniyomi(repo)
                RepoKind.MIYON_PB -> loadMiyonPb(repo)
                RepoKind.ZANGETSU -> loadZangetsu(repo)
            }
            val ms = System.currentTimeMillis() - started
            if (plugins.isEmpty()) {
                LoadResult(
                    RepoStatus(false, 0, ms, "索引可访问，但解析出 0 条（格式可能又变了）", repo.url),
                    emptyList(),
                )
            } else {
                val nsfw = plugins.count { it.nsfw }
                LoadResult(
                    RepoStatus(
                        ok = true,
                        count = plugins.size,
                        ms = ms,
                        message = "${plugins.size} 条（NSFW $nsfw）",
                        via = repo.url,
                    ),
                    plugins,
                )
            }
        }.getOrElse { e ->
            LoadResult(
                RepoStatus(
                    ok = false,
                    count = 0,
                    ms = System.currentTimeMillis() - started,
                    message = (e.message ?: e.javaClass.simpleName).take(120),
                    via = repo.url,
                ),
                emptyList(),
            )
        }
    }

    // ─────────────────────── CloudStream ───────────────────────

    private suspend fun loadCloudStream(repo: BuiltinExtRepo): List<ExtensionStore.Plugin> {
        // 目录地址 `…/repo` 直接 GET 会 404，补一次 index.min.json 再放弃
        val body = runCatching { fetchText(repo.url).first }.getOrElse {
            fetchText(repo.url.trimEnd('/') + "/index.min.json").first
        }
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) return parsePluginArray(trimmed, repo.id)

        val lists = runCatching { JSONObject(trimmed).optJSONArray("pluginLists") }.getOrNull()
            ?: return emptyList()
        val all = ArrayList<ExtensionStore.Plugin>()
        for (i in 0 until lists.length()) {
            val u = lists.optString(i).takeIf { it.startsWith("http") } ?: continue
            val text = runCatching { fetchText(u).first }.getOrNull() ?: continue
            all += parsePluginArray(text, repo.id)
        }
        return all
    }

    /**
     * plugins.json（数组）解析器。内置快照、自定义仓库、CloudStream 仓共用。
     *
     * @param repoId 非空表示来自内置源（未解锁时要整条隐藏）
     */
    fun parsePluginArray(text: String, repoId: String? = null): List<ExtensionStore.Plugin> {
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = ArrayList<ExtensionStore.Plugin>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.startsWith("http") } ?: continue
            val tvTypes = o.optJSONArray("tvTypes")?.let { a ->
                (0 until a.length()).joinToString("/") { a.optString(it) }
            } ?: o.optString("tvTypes")
            val authors = o.optJSONArray("authors")?.let { a ->
                (0 until a.length()).joinToString(", ") { a.optString(it) }
            } ?: o.optString("authors")
            val repoTag = o.optString("repo")
            val name = o.optString("name").ifBlank { o.optString("internalName") }
            val desc = o.optString("description") + if (repoTag.isNotBlank()) " · $repoTag" else ""
            out += ExtensionStore.Plugin(
                name = name,
                internalName = o.optString("internalName").ifBlank { name },
                version = o.optInt("version", 1),
                description = desc,
                authors = authors,
                url = url,
                tvTypes = tvTypes,
                status = o.optInt("status", 1),
                apk = o.optInt("apk", 0) > 0 || url.endsWith(".apk", true),
                nsfw = o.optInt("nsfw", 0) > 0 ||
                    (repoTag.isBlank() && looksNsfw(name, desc)),
                repoId = repoId ?: o.optString("repoId").takeIf { it.isNotBlank() },
                installable = o.optInt("installable", 1) > 0,
            )
        }
        return out
    }

    // ─────────────────────── Aniyomi / Mihon JSON ───────────────────────

    private suspend fun loadAniyomi(repo: BuiltinExtRepo): List<ExtensionStore.Plugin> {
        // 用户给的是 `…/repo`（目录，直接 GET 必然 404）：真实文件是 repo/index.json，
        // 所以**先试 index.json**，再退回原地址（用户也可能直接填了 json 文件）。
        val base = repo.url.trimEnd('/')
        val text = runCatching { fetchText("$base/index.json").first }.getOrElse { first ->
            runCatching { fetchText(repo.url).first }.getOrElse { throw first }
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
        val arr: JSONArray? = root?.optJSONObject("extensionList")?.optJSONArray("extensions")
            ?: root?.optJSONArray("extensions")
            ?: runCatching { JSONArray(text) }.getOrNull()
        if (arr == null) return emptyList()

        val out = ArrayList<ExtensionStore.Plugin>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val res = o.optJSONObject("resources")
            val pkg = o.optString("packageName").ifBlank { o.optString("pkg") }
            val apkUrl = res?.optString("apkUrl").orEmpty()
                .ifBlank { o.optString("apk").let { if (it.startsWith("http")) it else "$base/apk/$it" } }
            if (!apkUrl.startsWith("http")) continue
            val name = o.optString("name").ifBlank { pkg }
            val warn = o.optString("contentWarning")
            val sources = o.optJSONArray("sources")
            val srcNames = (0 until (sources?.length() ?: 0))
                .mapNotNull { sources?.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            out += ExtensionStore.Plugin(
                name = name,
                internalName = pkg.ifBlank { apkUrl.substringAfterLast('/').substringBefore("-v") },
                version = o.optString("versionCode").toIntOrNull() ?: o.optInt("versionCode", 1),
                description = srcNames.joinToString(" / ").ifBlank { "（无站点信息）" },
                authors = "",
                url = apkUrl,
                tvTypes = "anime",
                status = 1,
                apk = true,
                nsfw = (warn.isNotBlank() && warn != "CONTENT_WARNING_SAFE") ||
                    looksNsfw(name, pkg, srcNames.joinToString(" ")),
                repoId = repo.id,
            )
        }
        return out
    }

    // ─────────────────────── Mihon protobuf ───────────────────────

    private suspend fun loadMiyonPb(repo: BuiltinExtRepo): List<ExtensionStore.Plugin> {
        val (bytes, _) = fetchBytes(repo.url)
        val top = pbFields(bytes)
        // 官方 schema：1=名称 2=缩写 3=signingKey 4=contact 101=扩展列表
        val listBytes = top.firstOrNull { it.field == 101 && it.bytes != null }?.bytes
            ?: return emptyList()
        val entries = pbFields(listBytes).filter { it.field == 1 && it.bytes != null }
        val out = ArrayList<ExtensionStore.Plugin>(entries.size)
        for (e in entries) {
            val f = pbFields(e.bytes!!)
            val name = f.text(1)
            val pkg = f.text(2)
            val apk = f.text(3)
            val code = f.num(5)?.toInt() ?: 1
            val verName = f.text(6)
            if (pkg.isBlank()) continue
            val url = if (apk.startsWith("http")) apk
            else "https://raw.githubusercontent.com/keiyoushi/extensions/repo/apk/$apk"
            out += ExtensionStore.Plugin(
                name = name.ifBlank { pkg },
                internalName = pkg,
                version = code,
                description = if (verName.isNotBlank()) "v$verName" else "",
                authors = "",
                url = url,
                tvTypes = "manga",
                status = 1,
                apk = true,
                // 这套 pb 里没有 nsfw 字段，只能按名称识别（实测 Keiyoushi 约 117 条）
                nsfw = looksNsfw(name, pkg),
                repoId = repo.id,
            )
        }
        return out
    }

    // ─────────────────────── Zangetsu ───────────────────────

    private suspend fun loadZangetsu(repo: BuiltinExtRepo): List<ExtensionStore.Plugin> {
        val (text, _) = fetchText(repo.url)
        val arr = runCatching { JSONObject(text).optJSONArray("sources") }.getOrNull()
            ?: return emptyList()
        val base = repo.url.substringBeforeLast('/')
        val out = ArrayList<ExtensionStore.Plugin>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val file = o.optString("file").ifBlank { o.optString("url") }
            if (file.isBlank()) continue
            val url = if (file.startsWith("http")) file else "$base/${file.trimStart('/')}"
            val name = o.optString("name").ifBlank { o.optString("id") }
            val type = o.optString("type")
            out += ExtensionStore.Plugin(
                name = name,
                internalName = o.optString("id").ifBlank { name },
                version = o.optString("version").substringBefore('.').toIntOrNull() ?: 1,
                description = "Zangetsu JS provider · ${type.ifBlank { "unknown" }} · " +
                    o.optString("lang"),
                authors = "",
                url = url,
                tvTypes = type,
                status = 1,
                apk = false,
                nsfw = looksNsfw(name, o.optString("id")) || o.optBoolean("nsfw", false),
                repoId = repo.id,
                // 走 ZangetsuRuntime（getInfo/getHome/… 那套契约），可以装
                installable = true
            )
        }
        return out
    }

    // ─────────────────────── protobuf 最小实现 ───────────────────────

    private data class PbField(
        val field: Int,
        val type: Int,
        val num: Long? = null,
        val bytes: ByteArray? = null,
    )

    private fun List<PbField>.text(field: Int): String =
        firstOrNull { it.field == field && it.bytes != null }
            ?.bytes?.toString(Charsets.UTF_8).orEmpty()

    private fun List<PbField>.num(field: Int): Long? =
        firstOrNull { it.field == field && it.num != null }?.num

    private fun pbVarint(b: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var i = start
        while (i < b.size) {
            val x = b[i].toInt() and 0xff
            i++
            result = result or ((x and 0x7f).toLong() shl shift)
            if (x and 0x80 == 0) return result to i
            shift += 7
            if (shift > 63) return null
        }
        return null
    }

    /** 只解析 length-delimited / varint / 32 / 64 位四种 wire type，够读索引了。 */
    private fun pbFields(b: ByteArray): List<PbField> {
        val out = ArrayList<PbField>()
        var i = 0
        while (i < b.size) {
            val head = pbVarint(b, i) ?: break
            val key = head.first
            i = head.second
            val field = (key ushr 3).toInt()
            if (field <= 0) break
            when ((key and 7L).toInt()) {
                0 -> {
                    val v = pbVarint(b, i) ?: break
                    out += PbField(field, 0, num = v.first)
                    i = v.second
                }
                2 -> {
                    val len = pbVarint(b, i) ?: break
                    i = len.second
                    val end = (i + len.first.toInt()).coerceAtMost(b.size)
                    if (end < i) break
                    out += PbField(field, 2, bytes = b.copyOfRange(i, end))
                    i = end
                }
                5 -> {
                    if (i + 4 > b.size) break
                    out += PbField(field, 5, bytes = b.copyOfRange(i, i + 4))
                    i += 4
                }
                1 -> {
                    if (i + 8 > b.size) break
                    out += PbField(field, 1, bytes = b.copyOfRange(i, i + 8))
                    i += 8
                }
                else -> break
            }
        }
        return out
    }
}
