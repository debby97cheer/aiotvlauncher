package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Stremio 插件协议（纯 HTTP JSON，不需要任何本地运行时）。
 *
 *   {base}/manifest.json
 *   {base}/catalog/{type}/{id}.json
 *   {base}/catalog/{type}/{id}/search=关键词&skip=20.json
 *   {base}/meta/{type}/{id}.json        （剧集：videos[]）
 *   {base}/stream/{type}/{id}.json      （剧集 id 形如 tt123:1:1）
 *
 * 一个插件地址一个实例。manifest 会缓存，设置页的「测试连接」和浏览页共用。
 * 只把带 http url 的流送进播放器；磁力 / YouTube / 外部链接照实列出但标注不可直播。
 */
class StremioProvider(addonUrl: String) : SourceProvider {

    val base: String = normalize(addonUrl)

    override val key: String get() = "stremio:$base"
    override val label: String get() = base.substringAfter("://").substringBefore('/')

    private data class Catalog(
        val id: String,
        val name: String,
        val type: String,
        val searchable: Boolean,
    )

    private data class Manifest(
        val name: String,
        val version: String,
        val catalogs: List<Catalog>,
        val resources: List<String>,
    ) {
        val hasSubtitles: Boolean get() = resources.any { it.equals("subtitles", ignoreCase = true) }
    }

    private var cached: Manifest? = null
    private val mutex = Mutex()

    companion object {
        const val PAGE_SIZE = 20

        /** 用户可能填 manifest.json 全址，也可能只填插件根地址。 */
        fun normalize(input: String): String {
            var raw = input.trim().substringBefore('?').trimEnd('/')
            if (raw.endsWith("/manifest.json", ignoreCase = true)) {
                raw = raw.removeSuffix("/manifest.json")
            } else if (raw.equals("manifest.json", ignoreCase = true)) {
                raw = ""
            }
            return raw.trimEnd('/')
        }

        /** org.json 对 JSON null 会返回字符串 "null"，拼图片地址会变成 404。 */
        private fun JSONObject.str(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

        private fun strings(arr: JSONArray?): List<String> =
            (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                arr?.optString(i)?.takeIf { it.isNotBlank() && it != "null" }
            }
    }

    private suspend fun manifest(): Manifest {
        cached?.let { return it }
        return mutex.withLock {
            cached ?: fetchManifest().also { cached = it }
        }
    }

    /**
     * 取插件 JSON：走 [Http.getJson] 挡掉「200 + 登录页/HTML 被当 JSON」，
     * 并把底层连接异常翻译成可操作的中文提示，不把 `connection closed` 原样丢给 UI。
     */
    private suspend fun fetchJson(url: String): JSONObject =
        runCatching { Http.getJson(url) }.getOrElse { e ->
            val msg = e.message.orEmpty()
            // getJson 已经给了可操作的中文提示（空响应 / 非 JSON），别覆盖它
            if (msg.startsWith("服务器返回")) throw e
            if (isTransportError(e)) {
                throw IllegalStateException(
                    "无法连接插件服务，请检查插件地址是否正确、协议(http/https)是否匹配、" +
                        "端口是否开放，以及是否被系统代理/VPN 拦截（可在「设置 → 网络 → 代理模式」改为直连后重试）。" +
                        "原始错误：${e.javaClass.simpleName}: ${e.message}",
                    e,
                )
            }
            throw e
        }

    /** connection closed / SSL / EOF / 连接被拒这类底层异常，与业务错误区分开。 */
    private fun isTransportError(e: Throwable): Boolean {
        val msg = (e.message ?: "").lowercase()
        val name = e.javaClass.simpleName.lowercase()
        val keywords = listOf(
            "connection closed", "failed to connect", "ssl", "eof", "econn",
            "timed out", "timeout", "connection reset", "broken pipe",
            "unable to resolve host", "no address associated", "handshake",
            "unexpected end of stream", "connection refused", "unreachable",
            "socket", "protocolexception", "bad gateway", "refused",
        )
        if (keywords.any { msg.contains(it) || name.contains(it) }) return true
        return e is java.io.IOException
    }

    private suspend fun fetchManifest(): Manifest {
        val root = fetchJson("$base/manifest.json")
        val catalogs = (0 until (root.optJSONArray("catalogs")?.length() ?: 0)).mapNotNull { i ->
            val o = root.optJSONArray("catalogs")!!.optJSONObject(i) ?: return@mapNotNull null
            val extras = o.optJSONArray("extra")
            val searchable = (0 until (extras?.length() ?: 0)).any { j ->
                val extra = extras!!.optJSONObject(j)
                extra?.optString("name") == "search"
            } || (0 until (extras?.length() ?: 0)).any { j ->
                extras?.optString(j) == "search"
            }
            Catalog(
                id = o.str("id") ?: return@mapNotNull null,
                name = o.str("name") ?: o.str("id") ?: "目录",
                type = o.str("type") ?: "movie",
                searchable = searchable,
            )
        }
        return Manifest(
            name = root.str("name") ?: root.str("id") ?: label,
            version = root.str("version") ?: "?",
            catalogs = catalogs,
            resources = strings(root.optJSONArray("resources")),
        )
    }

    suspend fun describe(): String = runCatching {
        val m = manifest()
        "${m.name} v${m.version} · ${m.catalogs.size} 个目录 · ${m.resources.joinToString("/")}"
    }.getOrElse { it.message ?: "连接失败" }

    override suspend fun test(): Result<String> = runCatching {
        val m = manifest()
        if (m.catalogs.isEmpty() && !m.resources.contains("stream")) {
            error("插件没有可用的 catalog / stream 资源")
        }
        "${m.name} v${m.version} · ${m.catalogs.size} 个目录"
    }

    override suspend fun catalogs(): List<ProviderCatalog> = manifest().catalogs.map {
        ProviderCatalog(
            id = it.id,
            name = it.name,
            type = it.type,
            searchable = it.searchable,
            key = "${it.type}:${it.id}",
        )
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        val extras = mutableListOf<String>()
        if (!query.isNullOrBlank()) {
            if (catalog.searchable) {
                extras += "search=" + URLEncoder.encode(query.trim(), "UTF-8")
            } else {
                return emptyList()
            }
        }
        if (page > 1) extras += "skip=${(page - 1) * PAGE_SIZE}"
        val path = if (extras.isEmpty()) {
            "$base/catalog/${catalog.type}/${catalog.id}.json"
        } else {
            "$base/catalog/${catalog.type}/${catalog.id}/${extras.joinToString("&")}.json"
        }
        val root = fetchJson(path)
        val metas = root.optJSONArray("metas") ?: root.optJSONArray("list") ?: JSONArray()
        return (0 until metas.length()).mapNotNull { i -> parseMeta(metas.optJSONObject(i), catalog.type) }
    }

    private fun parseMeta(o: JSONObject?, fallbackType: String): ProviderEntry? {
        o ?: return null
        val id = o.str("id") ?: return null
        val name = o.str("name") ?: return null
        val year = o.str("year") ?: o.str("releaseInfo")
        return ProviderEntry(
            id = id,
            title = name,
            subtitle = listOfNotNull(year, o.str("runtime")).joinToString(" · ").ifBlank { null },
            poster = o.str("poster") ?: o.str("thumbnail"),
            backdrop = o.str("background") ?: o.str("poster"),
            desc = o.str("description") ?: o.str("overview"),
            rating = o.str("imdbRating")?.toDoubleOrNull(),
            year = year,
            group = strings(o.optJSONArray("genres")).joinToString(" / ").ifBlank { null },
            type = o.str("type") ?: fallbackType,
        )
    }

    /** 剧集：先取 meta 里的 videos[]，展开成分集列表。 */
    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        if (entry.isEpisode || entry.type == "movie") return emptyList()
        val root = runCatching {
            JSONObject(Http.getText("$base/meta/${entry.type}/${entry.id}.json"))
        }.getOrDefault(JSONObject())
        val meta = root.optJSONObject("meta") ?: root
        val videos = meta.optJSONArray("videos") ?: return emptyList()
        return (0 until videos.length()).mapNotNull { i ->
            val v = videos.optJSONObject(i) ?: return@mapNotNull null
            val vid = v.str("id") ?: return@mapNotNull null
            val season = v.str("season")
            val episode = v.str("episode")
            val label = v.str("name") ?: v.str("title")
                ?: listOfNotNull(season?.let { "S$it" }, episode?.let { "E$it" }).joinToString("")
            ProviderEntry(
                id = vid,
                title = entry.title,
                subtitle = label.ifBlank { "第 ${i + 1} 集" },
                poster = v.str("thumbnail") ?: entry.poster,
                backdrop = entry.backdrop,
                desc = v.str("overview") ?: entry.desc,
                type = entry.type,
                extra = vid,
                isEpisode = true,
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val videoId = if (entry.isEpisode) entry.extra ?: entry.id else entry.id
        val root = fetchJson("$base/stream/${entry.type}/$videoId.json")
        val streams = root.optJSONArray("streams") ?: JSONArray()
        // 字幕是插件级资源：manifest 声明了 subtitles 才打这个请求，不声明就不浪费一次往返
        val externalSubs = fetchSubtitles(entry.type, videoId)
        val out = ArrayList<ProviderStream>(streams.length())
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val name = s.str("title") ?: s.str("name") ?: "线路 ${i + 1}"
            val note = s.str("description") ?: s.str("name")
            val inlineSubs = parseSubs(s.optJSONArray("subtitles"))
            val subs = (inlineSubs + externalSubs).distinctBy { it.url }
            when {
                !s.str("url").isNullOrBlank() -> {
                    val url = s.str("url")!!
                    out += ProviderStream(
                        name = name,
                        url = url,
                        tag = if (url.contains(".m3u8", ignoreCase = true)) "HLS" else "直链",
                        note = note,
                        subtitles = subs,
                    )
                }
                !s.str("infoHash").isNullOrBlank() -> out += ProviderStream(
                    name = name, url = null, tag = "磁力",
                    note = "需要 Torrent 客户端：${s.str("infoHash")}",
                )
                !s.str("ytId").isNullOrBlank() -> out += ProviderStream(
                    name = name, url = null, tag = "YouTube", note = "yt:${s.str("ytId")}",
                )
                !s.str("externalUrl").isNullOrBlank() -> out += ProviderStream(
                    name = name, url = null, tag = "网页", note = s.str("externalUrl"),
                )
            }
        }
        return out
    }

    /** Stremio 的 subtitles 资源：{base}/subtitles/{type}/{id}.json。 */
    private suspend fun fetchSubtitles(type: String, videoId: String): List<ProviderSubtitle> {
        if (!manifest().hasSubtitles) return emptyList()
        val root = runCatching {
            JSONObject(Http.getText("$base/subtitles/$type/$videoId.json"))
        }.getOrNull() ?: return emptyList()
        return parseSubs(root.optJSONArray("subtitles"))
    }

    /** 也兼容把字幕直接塞在 stream 对象里的插件。 */
    private fun parseSubs(arr: JSONArray?): List<ProviderSubtitle> =
        (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val o = arr?.optJSONObject(i) ?: return@mapNotNull null
            val url = o.str("url") ?: return@mapNotNull null
            val lang = o.str("lang")
            ProviderSubtitle(
                label = o.str("name") ?: lang?.let { "$it 字幕" } ?: "外挂字幕",
                url = url,
                lang = lang,
            )
        }
}
