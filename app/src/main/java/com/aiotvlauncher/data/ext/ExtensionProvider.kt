package com.aiotvlauncher.data.ext

import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * 扩展 ABI → SourceProvider 的适配骨架。
 *
 * 用方法名 duck typing：能实例化、且方法返回 JSON 字符串的扩展（本仓库的 mock 扩展）
 * 走完整链路 catalogs → entries → expand → streams → 播放。
 * 真实扩展依赖各自宿主 API 类型，实例化会失败，ExtensionLoader 会如实标注缺依赖；
 * 补上宿主 api 包后在这里加一组类型映射即可，UI 层不用改。
 */
class ExtensionProvider(private val handle: ExtensionLoader.Handle) : SourceProvider {

    override val key: String get() = "ext:${handle.simpleName}"
    override val label: String get() = handle.meta["Name"] ?: handle.simpleName

    @Volatile private var cached: Pair<String, List<Episode>>? = null
    private data class Episode(val name: String, val url: String)

    override suspend fun test(): Result<String> = runCatching {
        if (handle.instance == null) error(handle.note ?: "扩展无法实例化")
        val raw = mainPage() ?: error("getMainPage 没有返回内容")
        val root = JSONObject(raw)
        "${handle.abi.label} · ${ExtensionLoader.describe(handle)} · " +
            "${arrayOf(root, "list").length()} 个条目"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val raw = mainPage() ?: return listOf(
            ProviderCatalog("all", "全部", searchable = true, key = "$key:all"),
            ProviderCatalog("search", "搜索", type = "search", searchable = true, key = "$key:search"),
        )
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val out = ArrayList<ProviderCatalog>()
        out += ProviderCatalog("all", "首页推荐", searchable = true, key = "$key:all")
        val cats = arrayOf(root, "class")
        for (i in 0 until cats.length()) {
            val o = cats.optJSONObject(i) ?: continue
            val id = o.str("type_id") ?: o.str("id") ?: continue
            out += ProviderCatalog(id, o.str("type_name") ?: o.str("name") ?: id, searchable = true, key = "$key:$id")
        }
        out += ProviderCatalog("search", "搜索", type = "search", searchable = true, key = "$key:search")
        return out
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        val raw = when {
            !query.isNullOrBlank() -> ExtensionLoader.call(
                handle, listOf("search", "searchContent"), arrayOf(query.trim()),
            )
            catalog.id != "all" -> ExtensionLoader.call(
                handle, listOf("categoryContent", "getCategory"), arrayOf(catalog.id, page.toString()),
            ) ?: mainPage()
            else -> ExtensionLoader.call(handle, listOf("getMainPage"), arrayOf(page.toString())) ?: mainPage()
        } ?: return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        return parseList(arrayOf(root, "list"))
    }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        val eps = load(entry.id)
        cached = entry.id to eps
        if (eps.size <= 1) return emptyList()
        return eps.mapIndexed { index, ep ->
            ProviderEntry(
                id = entry.id,
                title = entry.title,
                subtitle = ep.name,
                poster = entry.poster,
                backdrop = entry.backdrop,
                desc = entry.desc,
                type = "ext",
                extra = ep.url,
                isEpisode = true,
                group = "第 ${index + 1} 集",
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val target = if (entry.isEpisode) entry.extra.orEmpty()
        else cached?.takeIf { it.first == entry.id }?.second?.firstOrNull()?.url
            ?: load(entry.id).firstOrNull()?.url
            ?: return emptyList()
        val raw = ExtensionLoader.call(handle, listOf("loadLinks", "getVideoList", "streams"), arrayOf(target))
            ?: return listOf(
                ProviderStream(
                    name = handle.abi.label,
                    url = target,
                    tag = if (target.contains(".m3u8", true)) "HLS" else "直链",
                    note = "${handle.abi.label} · 直连",
                )
            )
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val arr = root.optJSONArray("streams") ?: root.optJSONArray("list") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.str("url") ?: return@mapNotNull null
            ProviderStream(
                name = o.str("name") ?: handle.abi.label,
                url = url,
                tag = o.str("tag") ?: if (url.contains(".m3u8", true)) "HLS" else "直链",
                note = "${handle.abi.label} · loadLinks",
            )
        }
    }

    private fun mainPage(): String? =
        ExtensionLoader.call(handle, listOf("getMainPage"), arrayOf("1"))
            ?: ExtensionLoader.call(handle, listOf("getMainPage"))

    private fun load(id: String): List<Episode> {
        val raw = ExtensionLoader.call(handle, listOf("load", "detailContent", "getDetail"), arrayOf(id))
            ?: return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val arr = arrayOf(root, "list").takeIf { it.length() > 0 }
            ?: root.optJSONArray("episodes") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.str("url") ?: return@mapNotNull null
            Episode(o.str("name") ?: "正片", url)
        }
    }

    private fun parseList(arr: JSONArray): List<ProviderEntry> =
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.str("vod_id") ?: o.str("id") ?: return@mapNotNull null
            val name = o.str("vod_name") ?: o.str("name") ?: o.str("title") ?: return@mapNotNull null
            ProviderEntry(
                id = id,
                title = name,
                subtitle = o.str("vod_remarks") ?: o.str("year"),
                poster = o.str("vod_pic") ?: o.str("poster") ?: o.str("pic"),
                desc = o.str("vod_content") ?: o.str("desc"),
                rating = o.str("vod_score")?.toDoubleOrNull(),
                year = o.str("vod_year") ?: o.str("year"),
                group = o.str("type_name"),
                type = "ext",
            )
        }

    private fun arrayOf(root: JSONObject, key: String): JSONArray {
        root.optJSONArray(key)?.let { return it }
        root.optJSONObject("data")?.optJSONArray(key)?.let { return it }
        return JSONArray()
    }

    private fun JSONObject.str(key: String): String? =
        if (!has(key) || isNull(key)) null
        else optString(key).takeIf { it.isNotBlank() && it != "null" }
}
