package com.aiotvlauncher.data.webox

import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 把一个 WeBox 脚本包装成工程内的 [SourceProvider]。
 *
 * ## 映射关系（与 WeBox runtime/webox.js 的 `__wbList/__wbDetail/__wbPlay` 对齐）
 * | WeBox | 本工程 |
 * |---|---|
 * | `list/search(ctx,{filters,cursor,limit,query})` → `{items,nextCursor}` | `entries()` |
 * | `detail(ctx,{id})` → `{id,title,groups[].episodes[]}` | `expand()` / `episodesOf()` |
 * | `play(ctx,{contentId,groupId,episodeId,purpose})` → `{sources[]}` | `streams()` |
 *
 * ## 关键点：`play` 的参数不是列表里的 id
 * WeBox 的 runtime 在 `__wbPlay` 里做的是 `identity(p.link)`：
 * 从条目链接里解出 `{contentId, groupId, episodeId, live}`。
 * 也就是说**必须先走 detail**，拿到「内容 id + 分组 id + 集 id」三件套，
 * 才能调 play。之前直接 `play({id})`，4k影视 / ONE一个 / SupJAV 都因此失败
 * （分别报「内容标识无效」「reading 'category'」「选集参数无效」）。
 */
class WeboxProvider(private val script: WeboxScript) : SourceProvider {

    override val key: String = "webox:${script.id}"
    override val label: String = script.name

    /** 自检：list → detail → play 三段都跑，报出断在哪一段。 */
    override suspend fun test(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val list = entries(catalogs().first(), 1, null)
            if (list.isEmpty()) return@runCatching "list 返回 0 条（脚本可执行，但没有数据）"
            val first = list.first()
            val detailNote = runCatching { episodesOf(first.id) }.fold(
                onSuccess = { eps ->
                    when {
                        eps.isEmpty() -> "detail 无剧集"
                        eps.size == 1 -> "detail 1 集「${eps.first().title}」"
                        else -> "detail ${eps.size} 集（首集「${eps.first().title}」）"
                    }
                },
                onFailure = { "detail 失败：${it.message}" },
            )
            val streams = runCatching { streams(first) }
            buildString {
                append("list ").append(list.size).append(" 条 · 首条「").append(first.title).append("」· ")
                append(detailNote)
                append(" · ")
                val ok = streams.getOrNull().orEmpty()
                if (ok.isEmpty()) {
                    append("play 没取到可用线路")
                    streams.exceptionOrNull()?.let { append("（").append(it.message).append("）") }
                } else {
                    append(ok.size).append(" 条线路（").append(ok.first().name).append(" → ")
                    append(ok.first().url?.take(60)?.substringBefore('?')).append("…）")
                    // 内存 HLS 线路要额外验一次本地代理：只报「有线路」不足以说明能播。
                    ok.first().url?.takeIf { it.contains("/webox/", true) }?.let {
                        append(" · ").append(WeboxMediaProxy.selfCheck(it))
                    }
                }
            }
        }
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        // api 1.3 起脚本可以声明 category: podcast / radio，这类要进音乐列表，
        // 否则拿视频播放器去放音频流，选集浮层和进度上报都会不对。
        val kind = when (script.category) {
            "podcast", "radio" -> MediaKind.MUSIC
            else -> MediaKind.VIDEO
        }
        return buildList {
            add(ProviderCatalog(id = "library", name = script.name, kind = kind))
            // 全局搜索（ProviderSearch.searchCatalogOf）只认 id/type == "search" 的目录。
            // 脚本声明了 search handler 就补一个，否则搜片时整个源会被跳过。
            if ("search" in script.handlers) {
                add(ProviderCatalog(id = "search", name = "搜索", type = "search", kind = kind))
            }
        }
    }

    /**
     * 专供直播 Tab 拉取 WeBox 直播脚本全量频道：
     * - 若脚本声明了 `filters`（如咪咕直播的 `group` 分组下拉），依次拉取前 8 个分组并打上真实分组名；
     * - 否则回退到 `category=all` / 空筛选并沿 `nextCursor` 翻页。
     */
    suspend fun liveEntries(maxPages: Int = 8): List<ProviderEntry> = withContext(Dispatchers.IO) {
        val all = ArrayList<ProviderEntry>()
        val seenIds = LinkedHashSet<String>()
        // 优先探测 filters 分组（适配咪咕直播等按 group 分组的直播脚本）
        if ("filters" in script.handlers) {
            val rawFilters = runCatching {
                WeboxHost.run(script, "filters", JSONObject().put("refresh", false).put("settings", JSONObject()))
            }.getOrNull()
            val groupOpts = parseLiveFilterGroups(rawFilters)
            if (groupOpts.isNotEmpty()) {
                for ((filterKey, optVal, optLabel) in groupOpts.take(8)) {
                    var cursor: String? = null
                    var pageCount = 0
                    while (pageCount < maxPages) {
                        pageCount++
                        val req = JSONObject()
                            .put("cursor", cursor ?: JSONObject.NULL)
                            .put("limit", 60)
                            .put("filters", JSONObject().put(filterKey, optVal))
                            .put("refresh", false)
                            .put("settings", JSONObject())
                        val raw = runCatching { WeboxHost.run(script, "list", req) }.getOrNull() ?: break
                        val (items, next) = parseList(raw)
                        if (items.isEmpty()) break
                        for (item in items) {
                            if (seenIds.add(item.id)) {
                                all += if (item.group.isNullOrBlank()) item.copy(group = optLabel) else item
                            }
                        }
                        if (next.isNullOrBlank() || next == cursor) break
                        cursor = next
                    }
                }
                if (all.isNotEmpty()) return@withContext all
            }
        }
        val filterCandidates = listOf(JSONObject().put("category", "all"), JSONObject())
        for (filters in filterCandidates) {
            var cursor: String? = null
            var pageCount = 0
            while (pageCount < maxPages) {
                pageCount++
                val req = JSONObject()
                    .put("cursor", cursor ?: JSONObject.NULL)
                    .put("limit", 120)
                    .put("filters", filters)
                    .put("refresh", false)
                    .put("settings", JSONObject())
                val raw = runCatching { WeboxHost.run(script, "list", req) }.getOrNull() ?: break
                val (items, next) = parseList(raw)
                if (items.isEmpty()) break
                for (item in items) {
                    if (seenIds.add(item.id)) all += item
                }
                if (next.isNullOrBlank() || next == cursor) break
                cursor = next
            }
            if (all.isNotEmpty()) break
        }
        all
    }

    private fun parseLiveFilterGroups(raw: String?): List<Triple<String, String, String>> {
        val text = raw?.trim().orEmpty()
        if (!text.startsWith("[")) return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val key = f.optString("key").trim()
            if (key !in setOf("group", "category", "type")) continue
            val opts = f.optJSONArray("options") ?: continue
            val out = ArrayList<Triple<String, String, String>>()
            for (j in 0 until opts.length()) {
                val o = opts.optJSONObject(j) ?: continue
                val value = o.optString("value").trim()
                val label = o.optString("label").trim().ifBlank { value }
                if (value.isNotEmpty()) out += Triple(key, value, label)
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = withContext(Dispatchers.IO) {
        val handler = if (!query.isNullOrBlank() && "search" in script.handlers) "search" else "list"
        // WeBox 的分页是**游标式**：首页传 cursor:null，后续传上一页的 nextCursor。
        val cursorKey = "$key#${catalog.id}#${page}"
        val cursor = if (page <= 1) null else CURSORS[cursorKey]
        val req = JSONObject()
            .put("cursor", cursor ?: JSONObject.NULL)
            // runtime 的 browse() 每次都带这些：limit 固定 30、filters 是筛选值（无 UI 时是空对象）、
            // refresh 表示绕过缓存。**filters 必须是对象而不是 undefined** ——
            // 脚本里 `req.filters.category` 读的是它，缺了就是
            // 「Cannot read properties of undefined (reading 'category')」。
            .put("limit", 30)
            .put("filters", JSONObject())
            .put("refresh", false)
            .put("settings", JSONObject())
        if (handler == "search") {
            // 真实脚本读 req.query；老式/示例脚本读 req.keyword。两个都给。
            req.put("query", query)
            req.put("keyword", query)
        }
        val raw = WeboxHost.run(script, handler, req)
        val (items, next) = parseList(raw)
        if (next != null) CURSORS["$key#${catalog.id}#${page + 1}"] = next
        items
    }

    /**
     * 展开剧集。只有一集时返回空 —— 电影/单集不该多一次「选集」点击，
     * 此时 [streams] 会自己走 detail（结果已缓存，不会多发一次请求）。
     */
    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> =
        withContext(Dispatchers.IO) {
            val eps = runCatching { episodesOf(entry.id) }.getOrDefault(emptyList())
            if (eps.size <= 1) emptyList() else eps
        }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> =
        withContext(Dispatchers.IO) {
            val req = episodeRef(entry)
                ?: run {
                    // 没有剧集引用（电影、或 expand 只拿到一集）：先 detail 拿三件套
                    if ("detail" in script.handlers) {
                        val eps = episodesOf(entry.id)
                        if (eps.isEmpty()) {
                            throw IllegalStateException("该内容暂未提供可播视频线路（可能为图文/预览或已下架）")
                        }
                        episodeRef(eps.first())
                    } else {
                        null
                    }
                }
                ?: JSONObject()
                    // 兜底：脚本未声明 detail，按老写法试着直接播。
                    .put("contentId", entry.id)
                    .put("id", entry.id)
                    .put("link", entry.id)

            req.put("purpose", "playback")
            req.put("refresh", false)
            req.put("filters", JSONObject())
            req.put("settings", JSONObject())
            val raw = WeboxHost.run(script, "play", req)
            parseStreams(raw)
        }

    // ───────────────────── detail ─────────────────────

    /**
     * 调 `detail(ctx,{id})` 并把 `groups[].episodes[]` 摊平成条目。
     *
     * 结果按脚本 + 内容 id 缓存 5 分钟：`expand()` 拿到多集时界面会再点一次，
     * `streams()` 又要用同一份 detail，不缓存就要对站点发两遍同样的请求。
     */
    private fun episodesOf(contentId: String): List<ProviderEntry> {
        val cacheKey = "$key#$contentId"
        val now = System.currentTimeMillis()
        DETAIL_CACHE[cacheKey]?.let { (at, detail) ->
            if (now - at < DETAIL_TTL_MS) return parseEpisodes(detail, contentId)
        }
        val id = stripPrefix(contentId)
        // 真实脚本读 req.id；本工程的示例脚本（docs/samples）读 req.link。两个都给。
        val raw = WeboxHost.run(
            script,
            "detail",
            JSONObject()
                .put("id", id)
                .put("link", id)
                .put("refresh", false)
                .put("filters", JSONObject())
                .put("settings", JSONObject()),
        )
        val detail = runCatching { JSONObject(raw) }.getOrElse {
            throw IllegalStateException("detail 返回的不是对象：${raw.take(120)}")
        }
        DETAIL_CACHE[cacheKey] = now to detail
        if (DETAIL_CACHE.size > 64) {
            DETAIL_CACHE.entries.sortedBy { it.value.first }.take(16).forEach { DETAIL_CACHE.remove(it.key) }
        }
        return parseEpisodes(detail, contentId)
    }

    private fun parseEpisodes(detail: JSONObject, fallbackId: String): List<ProviderEntry> {
        val contentId = detail.optString("id").ifBlank { stripPrefix(fallbackId) }
        val kindText = detail.optString("kind")
        val live = kindText == "live" || script.category == "podcast" || script.category == "radio"
        val poster = posterOf(detail)
        val groups = detail.optJSONArray("groups") ?: return emptyList()
        val out = mutableListOf<ProviderEntry>()
        for (gi in 0 until groups.length()) {
            val g = groups.optJSONObject(gi) ?: continue
            val gid = g.optString("id").ifBlank { "g$gi" }
            val gname = g.optString("name").ifBlank { "线路" }
            val eps = g.optJSONArray("episodes") ?: continue
            for (ei in 0 until eps.length()) {
                val e = eps.optJSONObject(ei) ?: continue
                val eid = e.optString("id").ifBlank { "e$ei" }
                val name = e.optString("name").ifBlank { "第 ${ei + 1} 集" }
                val ref = JSONObject()
                    .put("contentId", contentId)
                    .put("groupId", gid)
                    .put("episodeId", eid)
                    .put("live", live)
                out += ProviderEntry(
                    id = "$contentId#$gid#$eid",
                    title = name,
                    subtitle = gname,
                    poster = posterOf(e) ?: poster,
                    desc = e.optString("subtitle").takeIf { it.isNotBlank() },
                    isEpisode = true,
                    extra = ref.toString(),
                    kind = if (live) MediaKind.LIVE else MediaKind.VIDEO,
                )
            }
        }
        return out
    }

    private fun episodeRef(entry: ProviderEntry): JSONObject? {
        val extra = entry.extra?.takeIf { it.startsWith("{") } ?: return null
        val o = runCatching { JSONObject(extra) }.getOrNull() ?: return null
        if (!o.has("contentId") && !o.has("episodeId")) return null
        return JSONObject()
            .put("contentId", o.optString("contentId"))
            .put("groupId", o.optString("groupId"))
            .put("episodeId", o.optString("episodeId"))
    }

    // ───────────────────── 解析 ─────────────────────

    /**
     * list / search 的两种返回形态都要认：
     * - 纯数组（简易脚本、示例脚本）
     * - `{ items: [...], nextCursor: "2" }`（真实脚本，游标式分页）
     */
    private fun parseList(raw: String): Pair<List<ProviderEntry>, String?> {
        val text = raw.trim()
        if (text.startsWith("[")) return parseArray(JSONArray(text)) to null
        val obj = runCatching { JSONObject(text) }.getOrNull()
            ?: return emptyList<ProviderEntry>() to null
        val arr = obj.optJSONArray("items")
            ?: obj.optJSONArray("data")
            ?: JSONArray()
        val next = if (obj.isNull("nextCursor")) {
            null
        } else {
            obj.optString("nextCursor").takeIf { it.isNotBlank() }
        }
        return parseArray(arr) to next
    }

    private fun parseArray(arr: JSONArray): List<ProviderEntry> {
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val title = o.optString("title").ifBlank { o.optString("name") }
            if (title.isBlank()) return@mapNotNull null
            val link = o.optString("link").ifBlank { o.optString("id") }
            // 卡片字段来自 runtime 的 card()：id / title / kind / poster / subtitle / rating。
            // subtitle 是「副标题」，description 只在播放层出现 —— 之前只读 description，
            // 列表里第二行永远是空的。
            val rating = o.optJSONObject("rating")?.let { r ->
                val v = r.optDouble("value", Double.NaN)
                val scale = r.optDouble("scale", 10.0)
                if (v.isNaN() || scale <= 0) null else v / scale * 10.0
            } ?: o.optDouble("rating", Double.NaN).takeIf { !it.isNaN() }
            val subtitle = o.optString("subtitle").ifBlank { null }
            val explicitGroup = o.optString("group").ifBlank { null }
            val inferredGroup = explicitGroup ?: subtitle
                ?.substringBefore('·')
                ?.trim()
                ?.takeIf { it.length in 1..12 && (it == "CCTV" || it == "卫视" || it == "直播" || it.endsWith("台")) }
            ProviderEntry(
                id = stripPrefix(link),
                title = title,
                subtitle = subtitle,
                group = inferredGroup,
                poster = posterOf(o),
                backdrop = firstHttp(o, "backdrop", "fanart"),
                desc = o.optString("description").ifBlank { null },
                year = o.optString("year").ifBlank { null },
                rating = rating,
                // extra 只在「剧集引用」时才是 JSON；卡片这里留空，
                // 由 detail 决定播哪一集（电影/单集/多集都走同一条路）。
                extra = null,
                kind = if (o.optString("kind") == "live") MediaKind.LIVE else MediaKind.VIDEO,
            )
        }
    }

    /**
     * play 的返回是 `{sources:[...]}`（runtime 的 `play()` 校验的就是这个形状），
     * 只有简易脚本才会直接返回数组。之前只认数组，真实脚本的结果全被丢掉，
     * 表现是「脚本跑成功了但一条线路都没有」。
     */
    private fun parseStreams(raw: String): List<ProviderStream> {
        val text = raw.trim()
        val arr = when {
            text.startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()
            else -> runCatching { JSONObject(text) }.getOrNull()
                ?.let { it.optJSONArray("sources") ?: it.optJSONArray("data") }
        } ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val headers = mutableMapOf<String, String>()
            o.optJSONObject("headers")?.let { h ->
                h.keys().forEach { k -> h.optString(k)?.takeIf { it.isNotBlank() }?.let { headers[k] = it } }
            }
            var url = o.optString("url").takeIf { it.startsWith("http", true) }
            if (url == null && o.has("manifest")) {
                // WeBox 的 memoryHls：清单留在 JS 内存里，返回项没有 url。
                // 注册成本地代理会话，播放器照常按 HLS 加载，分片由代理回源并解伪装 PNG。
                url = WeboxMediaProxy.publish(
                    manifest = o.optString("manifest"),
                    baseUrl = o.optString("baseUrl").ifBlank { o.optString("url") },
                    headers = headers,
                )
                if (url == null) {
                    com.aiotvlauncher.data.diag.LogFacade.w("WeboxProbe", "内存 HLS 本地代理未启动")
                    return@mapNotNull null
                }
            }
            val playUrl = url ?: return@mapNotNull null
            val mime = o.optString("mime").ifBlank { null }
            ProviderStream(
                name = o.optString("name").ifBlank { "线路 ${i + 1}" },
                url = playUrl,
                tag = when {
                    playUrl.contains(".m3u8", true) -> "HLS"
                    mime?.contains("dash", true) == true -> "DASH"
                    else -> "直链"
                },
                note = o.optString("summary").ifBlank { mime },
                headers = headers,
            )
        }
    }

    /** 卡片/详情的 poster 既可能是字符串，也可能是 `{url, decode}`（api 1.4 加密封面）。 */
    private fun posterOf(o: JSONObject): String? {
        o.optString("poster").takeIf { it.startsWith("http", true) }?.let { return it }
        o.optJSONObject("poster")?.optString("url")?.takeIf { it.startsWith("http", true) }?.let { return it }
        return firstHttp(o, "image", "pic", "cover")
    }

    private fun firstHttp(o: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> o.optString(k).takeIf { it.startsWith("http", true) } }

    /** 卡片 id 不会带协议前缀；`webox:content:` 只在 runtime 内部用。 */
    private fun stripPrefix(id: String): String =
        if (id.startsWith("webox:content:")) {
            runCatching { java.net.URLDecoder.decode(id.removePrefix("webox:content:"), "UTF-8") }.getOrDefault(id)
        } else {
            id
        }

    private companion object {
        const val DETAIL_TTL_MS = 5 * 60 * 1000L
    }
}

/** 分页游标缓存：key = 脚本 key + 目录 + 页码，value = 该页要用的 cursor。 */
private val CURSORS = ConcurrentHashMap<String, String>()

/** detail 缓存：key = 脚本 key + 内容 id，value = 取到的时间 + detail 对象。 */
private val DETAIL_CACHE = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
