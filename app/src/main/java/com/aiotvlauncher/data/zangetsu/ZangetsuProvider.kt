package com.aiotvlauncher.data.zangetsu

import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.ProviderSubtitle
import com.aiotvlauncher.data.providers.SourceProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * Zangetsu provider → 本应用的 [SourceProvider]。
 *
 * 官方契约（`providers/_template.js` / `js_harness/contract.test.mjs`）：
 *
 * ```
 * getInfo()                    -> { name, lang, baseUrl, logo, type, version }
 * getHome(opts)                -> [ { title, items: [MediaItem] } ]
 * search(query, page, opts)    -> [ MediaItem ]
 * getDetail(url)               -> { ..., episodes: [Episode] }
 * getEpisodes(seriesUrl)       -> [ Episode ]
 * getVideoSources(episodeUrl)  -> [ VideoSource ]
 * ```
 *
 * 映射关系：
 * - 首页 section → 目录（`__home` 是「全部合在一起」，搜索页也会用到）
 * - MediaItem → [ProviderEntry]（`extra` 存原始 url，后续 detail / 取流都用它）
 * - Episode → 子条目（`isEpisode = true`）
 * - VideoSource → [ProviderStream]（`kind` 区分字幕/配音，`container` 决定线路标签）
 */
class ZangetsuProvider(private val entry: ZangetsuStore.Entry) : SourceProvider {

    override val key: String get() = "zg:${entry.id}"
    override val label: String get() = entry.name

    @Volatile private var cachedInfo: JSONObject? = null

    // ───────────────────────────── 契约调用 ─────────────────────────────

    private suspend fun info(): JSONObject {
        cachedInfo?.let { return it }
        if (!ZangetsuStore.ensureLoaded(entry.id)) return JSONObject()
        val raw = ZangetsuRuntime.call(entry.id, "getInfo") ?: "{}"
        val o = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        cachedInfo = o
        return o
    }

    private suspend fun callArray(name: String, args: String): JSONArray {
        if (!ZangetsuStore.ensureLoaded(entry.id)) return JSONArray()
        val raw = ZangetsuRuntime.call(entry.id, name, args) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrNull()
            ?: runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull()
            ?: JSONArray()
    }

    private suspend fun callObject(name: String, args: String): JSONObject {
        if (!ZangetsuStore.ensureLoaded(entry.id)) return JSONObject()
        val raw = ZangetsuRuntime.call(entry.id, name, args) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun args(vararg values: Any?): String =
        JSONArray().apply { values.forEach { put(it ?: JSONObject.NULL) } }.toString()

    // ───────────────────────────── 映射 ─────────────────────────────

    private fun toEntry(o: JSONObject): ProviderEntry? {
        val url = o.optString("url").ifBlank { o.optString("id") }
        if (url.isBlank()) return null
        val title = o.optString("title").ifBlank { o.optString("name") }
        if (title.isBlank()) return null
        return ProviderEntry(
            id = o.optString("id").ifBlank { url },
            title = title,
            subtitle = o.optString("year").takeIf { it.isNotBlank() },
            poster = o.optString("cover").takeIf { it.isNotBlank() },
            desc = o.optString("description").takeIf { it.isNotBlank() },
            year = o.optString("year").takeIf { it.isNotBlank() },
            group = o.optString("sourceId").takeIf { it.isNotBlank() },
            type = o.optString("type").ifBlank { "anime" },
            extra = url,
        )
    }

    private fun toEpisode(o: JSONObject, index: Int): ProviderEntry? {
        val url = o.optString("url")
        if (url.isBlank()) return null
        val num = if (o.has("number") && !o.isNull("number")) o.optInt("number", index + 1) else index + 1
        val title = o.optString("title").ifBlank { "第 $num 集" }
        return ProviderEntry(
            id = o.optString("id").ifBlank { url },
            title = title,
            subtitle = o.optString("date").takeIf { it.isNotBlank() },
            type = "episode",
            extra = url,
            isEpisode = true,
        )
    }

    private fun toStream(o: JSONObject): ProviderStream? {
        val url = o.optString("url")
        if (url.isBlank()) return null
        val container = o.optString("container").lowercase()
        val kind = o.optString("kind").lowercase()
        val tag = when {
            url.startsWith("magnet:") -> "磁力"
            container == "hls" || url.contains(".m3u8", true) -> "HLS"
            container == "mp4" || url.contains(".mp4", true) -> "直链"
            container.isNotBlank() -> container.uppercase()
            else -> "网页"
        }
        val headers = o.optJSONObject("headers")?.let { h ->
            h.keys().asSequence().associateWith { k -> h.optString(k) }
        }.orEmpty()
        val subs = ArrayList<ProviderSubtitle>()
        o.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val su = s.optString("url")
                if (su.isBlank()) continue
                subs += ProviderSubtitle(
                    label = s.optString("label").ifBlank { s.optString("lang").ifBlank { "字幕" } },
                    url = su,
                    lang = s.optString("lang").takeIf { it.isNotBlank() },
                )
            }
        }
        val name = buildString {
            append(if (kind == "dub") "配音" else if (kind == "sub") "字幕" else "线路")
            if (container.isNotBlank()) append(" · ").append(container)
            val lang = o.optString("lang")
            if (lang.isNotBlank()) append(" · ").append(lang)
        }
        return ProviderStream(
            name = name,
            url = url,
            tag = tag,
            note = o.optString("quality").takeIf { it.isNotBlank() },
            headers = headers,
            subtitles = subs,
        )
    }

    // ───────────────────────────── SourceProvider ─────────────────────────────

    override suspend fun test(): Result<String> = runCatching {
        val i = info()
        if (i.optString("name").isBlank()) error("getInfo 没有返回 name")
        val sections = runCatching { callArray("getHome", args(JSONObject())) }.getOrDefault(JSONArray())
        val items = (0 until sections.length()).sumOf { idx ->
            sections.optJSONObject(idx)?.optJSONArray("items")?.length() ?: 0
        }
        "${i.optString("name")} · ${i.optString("type").ifBlank { "anime" }} · " +
            "v${i.optString("version")} · ${sections.length()} 个首页分区 / $items 个条目"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val out = ArrayList<ProviderCatalog>()
        out += ProviderCatalog("__home", "首页推荐", searchable = true, key = "zg:${entry.id}:__home")
        val sections = runCatching { callArray("getHome", args(JSONObject())) }.getOrDefault(JSONArray())
        for (i in 0 until sections.length()) {
            val s = sections.optJSONObject(i) ?: continue
            val title = s.optString("title").ifBlank { "分区 ${i + 1}" }
            out += ProviderCatalog("sec:$i", title, searchable = false, key = "zg:${entry.id}:sec:$i")
        }
        return out
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        if (!query.isNullOrBlank()) {
            val arr = callArray("search", args(query, page, JSONObject()))
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::toEntry) }
        }
        val sections = callArray("getHome", args(JSONObject()))
        val picked: List<JSONObject> = when {
            catalog.id == "__home" -> buildList {
                for (i in 0 until sections.length()) {
                    val items = sections.optJSONObject(i)?.optJSONArray("items") ?: continue
                    for (j in 0 until items.length()) items.optJSONObject(j)?.let { add(it) }
                }
            }
            catalog.id.startsWith("sec:") -> {
                val idx = catalog.id.removePrefix("sec:").toIntOrNull() ?: 0
                val items = sections.optJSONObject(idx)?.optJSONArray("items") ?: return emptyList()
                (0 until items.length()).mapNotNull { items.optJSONObject(it) }
            }
            else -> emptyList()
        }
        return picked.mapNotNull(::toEntry).distinctBy { it.id }.take(120)
    }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        val url = entry.extra ?: entry.id
        // 先按契约调 getEpisodes；有些源只在 getDetail 里给 episodes
        var arr = runCatching { callArray("getEpisodes", args(url, JSONObject())) }.getOrDefault(JSONArray())
        if (arr.length() == 0) {
            val detail = runCatching { callObject("getDetail", args(url)) }.getOrDefault(JSONObject())
            arr = detail.optJSONArray("episodes") ?: JSONArray()
        }
        return (0 until arr.length()).mapNotNull { toEpisode(arr.optJSONObject(it) ?: return@mapNotNull null, it) }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val url = entry.extra ?: entry.id
        val arr = runCatching { callArray("getVideoSources", args(url)) }.getOrDefault(JSONArray())
        val out = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::toStream) }
        // 同一个地址可能既有字幕版又有配音版，按 url+kind 去重但保留多条线路
        return out.distinctBy { "${it.url}|${it.name}" }
    }
}
