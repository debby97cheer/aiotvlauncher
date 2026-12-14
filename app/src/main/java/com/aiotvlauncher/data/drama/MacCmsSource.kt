package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.net.TlsCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 苹果CMS（MacCMS v10）站源适配器。
 *
 * ## 为什么单独做这一种
 * 「韩小圈 / 青空 / 鬼片 / 黄豆 / 剧果 / 野果…」这类站点没有统一的私有 API，
 * 但它们之中相当一部分（以及大量同类影视站）跑的是**苹果CMS v10**，
 * 其 JSON 接口是公开且稳定的规范：
 *
 * ```
 * 列表   /api.php/provide/vod/?ac=list&pg=1&t=<分类id>
 * 详情   /api.php/provide/vod/?ac=detail&ids=<vod_id>
 * 搜索   /api.php/provide/vod/?ac=detail&wd=<关键词>
 * 分集   vod_play_url = "第1集$http://a#第2集$http://b"
 *        vod_play_from = "lzm3u8$$$bfzym3u8"（多线路用 $$$ 分隔）
 * ```
 *
 * 所以「扩到那类站点」的落地方式是：**把这个规范做对**，
 * 用户填一个域名就能接一个新站，而不是为每个站硬写一套解析。
 *
 * ## 和 [CustomDramaSource] 的分工
 * - 这个是「已知规范」：字段名固定，只需要域名
 * - 那个是「未知规范」：字段名、路径、鉴权全让用户填
 *
 * 两者都实现 [DramaSource]，上层（短剧页、连播、下载）完全不区分。
 */
class MacCmsSource(private val config: DramaConfig) : DramaSource {

    override val label: String get() = config.name.ifBlank { "苹果CMS" }

    private val root: String get() = config.baseUrl.trimEnd('/')

    /** 接口路径。默认 `/api.php/provide/vod/`，部分站点挂在别处可改。 */
    private val api: String get() = config.browsePath.ifBlank { "/api.php/provide/vod/" }

    private val http: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    // ───────────────────── 契约 ─────────────────────

    override suspend fun test(): Result<String> = runCatching {
        val page = fetchPage(ac = "list", extra = emptyMap())
        val n = page.optJSONArray("list")?.length() ?: 0
        if (n == 0) throw DramaException("接口通了但列表为空，可能不是苹果CMS或域名填错")
        "连接成功 · 首屏 $n 条"
    }

    override suspend fun channels(): List<DramaChannel> = withContext(Dispatchers.IO) {
        // 用户手填过分类就以用户为准（有些站的 class 接口不下发）
        val manual = config.channelsRaw.channelsFromRaw()
        if (manual.isNotEmpty()) return@withContext manual

        runCatching {
            val root0 = fetchPage(ac = "list", extra = emptyMap())
            val arr = root0.optJSONArray("class") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("type_id")
                val name = o.optString("type_name")
                if (id.isBlank() || name.isBlank()) null
                else DramaChannel(id = id, name = name, param = id)
            }
        }.getOrElse {
            Log.w(TAG, "取分类失败：${it.message}")
            emptyList()
        }
    }

    override suspend fun browse(
        channel: DramaChannel,
        page: Int,
        cursor: String?,
    ): DramaPage = withContext(Dispatchers.IO) {
        val extra = buildMap {
            put("pg", page.toString())
            if (channel.param?.isNotBlank() == true) put("t", channel.param!!)
        }
        val rootObj = fetchPage(ac = "list", extra = extra)
        val list = rootObj.optJSONArray("list") ?: JSONArray()
        val items = (0 until list.length()).mapNotNull { i ->
            list.optJSONObject(i)?.toSummary()
        }
        val pageCount = rootObj.optInt("pagecount", 0)
        DramaPage(
            items = items,
            hasMore = pageCount > 0 && page < pageCount,
            total = rootObj.optInt("total", 0).takeIf { it > 0 },
        )
    }

    override suspend fun search(
        query: String,
        page: Int,
        filters: DramaFilters,
    ): DramaPage = withContext(Dispatchers.IO) {
        // ac=detail + wd 一次拿回 play_url，搜索后点进详情不用再请求
        val rootObj = fetchPage(
            ac = "detail",
            extra = buildMap {
                put("wd", query)
                if (page > 1) put("pg", page.toString())
            },
        )
        val list = rootObj.optJSONArray("list") ?: JSONArray()
        val items = (0 until list.length()).mapNotNull { i ->
            list.optJSONObject(i)?.toSummary()
        }
        DramaPage(items = items, hasMore = false)
    }

    override suspend fun detail(seriesId: String): DramaSeries = withContext(Dispatchers.IO) {
        val o = fetchOne(seriesId) ?: throw DramaException("没找到这部剧，可能已下架")
        DramaSeries(
            id = seriesId,
            title = o.optString("vod_name").ifBlank { "未命名" },
            cover = o.optString("vod_pic").takeIf { it.isNotBlank() },
            description = o.optString("vod_content")
                .replace(Regex("<[^>]+>"), "")
                .trim()
                .takeIf { it.isNotBlank() },
            episodeCount = o.optString("vod_total").toIntOrNull()
                ?: parseEpisodes(o).size,
            author = o.optString("vod_actor").takeIf { it.isNotBlank() },
            category = o.optString("type_name").takeIf { it.isNotBlank() },
            status = o.optString("vod_remarks").takeIf { it.isNotBlank() },
            sourceKey = SOURCE_KEY,
        )
    }

    override suspend fun episodes(seriesId: String): List<DramaEpisode> =
        withContext(Dispatchers.IO) {
            val o = fetchOne(seriesId) ?: throw DramaException("没找到这部剧")
            val title = o.optString("vod_name").ifBlank { "未命名" }
            parseEpisodes(o).mapIndexed { idx, e ->
                DramaEpisode(
                    id = "$seriesId|${e.lineIndex}|$idx",
                    seriesId = seriesId,
                    number = idx + 1,
                    title = e.name.ifBlank { "第 ${idx + 1} 集" },
                    playable = e.url.startsWith("http", true),
                    cover = o.optString("vod_pic").takeIf { it.isNotBlank() },
                ).also { Log.v(TAG, "$title 第 ${idx + 1} 集") }
            }
        }

    override suspend fun resolve(episodeId: String): List<DramaStream> =
        withContext(Dispatchers.IO) {
            // episodeId = "<vod_id>|<线路序号>|<集序号>"
            val parts = episodeId.split('|')
            if (parts.size != 3) throw DramaException("分集标识不合法：$episodeId")
            val vodId = parts[0]
            val lineIdx = parts[1].toIntOrNull() ?: 0
            val epIdx = parts[2].toIntOrNull() ?: 0

            val o = fetchOne(vodId) ?: throw DramaException("没找到这部剧")
            val all = parseEpisodes(o)
            // 先给同线路的同集，作为首选清晰度；同剧其它线路的同集也一并给出，
            // 播放器的「换线路」就能用（苹果CMS 的线路其实就是不同 CDN）
            val same = all.filter { it.lineIndex == lineIdx }
            val chosen = same.getOrNull(epIdx)
                ?: throw DramaException("这一集没有播放地址")
            val others = all.filter { it.lineIndex != lineIdx && it.name == chosen.name }

            listOf(chosen) .plus(others)
                .distinctBy { it.url }
                .map { e ->
                    DramaStream(
                        quality = if (e.lineName.isBlank()) "线路 ${e.lineIndex + 1}" else e.lineName,
                        url = e.url,
                        hls = e.url.contains(".m3u8", true),
                    )
                }
        }

    // ───────────────────── HTTP ─────────────────────

    private suspend fun fetchPage(ac: String, extra: Map<String, String>): JSONObject {
        if (root.isBlank()) throw DramaException("还没填站点地址", configError = true)
        val url = buildString {
            append(root)
            append(if (api.startsWith("/")) api else "/$api")
            append(if (url().contains('?')) "" else "?")
            append("ac=").append(ac)
            config.params.forEach { (k, v) -> if (k.isNotBlank()) append("&").append(k).append("=").append(v) }
            extra.forEach { (k, v) -> append("&").append(k).append("=").append(enc(v)) }
        }
        return requestJson(url)
    }

    private fun url() = root + api

    private suspend fun fetchOne(vodId: String): JSONObject? {
        val obj = fetchPage(ac = "detail", extra = mapOf("ids" to vodId))
        return obj.optJSONArray("list")?.optJSONObject(0)
    }

    private suspend fun requestJson(url: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .apply {
                // 这类站点普遍校验 Referer/UA，不带给 403
                header("User-Agent", UA)
                header("Referer", root + "/")
                config.headers.forEach { (k, v) -> if (k.isNotBlank()) header(k, v) }
            }
            .build()

        val text = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw DramaException(
                            when (resp.code) {
                                401, 403 -> "站点拒绝访问（${resp.code}），可能需要 Referer 或已开启防盗链"
                                404 -> "接口路径不存在（404），请在站源设置里改接口路径"
                                429 -> "请求太频繁被限流，稍后再试"
                                else -> "站点返回 ${resp.code}"
                            },
                            retryable = resp.code == 429 || resp.code >= 500,
                            configError = resp.code == 404,
                        )
                    }
                    resp.body?.string().orEmpty()
                }
            }
        } ?: throw DramaException("请求超时（${TIMEOUT_MS / 1000} 秒）", retryable = true)

        if (text.isBlank()) throw DramaException("站点返回了空内容")
        return runCatching { JSONObject(text) }.getOrElse {
            throw DramaException(
                "返回的不是 JSON（可能是网页或被拦截）。片段：${text.take(120)}",
                configError = true,
            )
        }
    }

    // ───────────────────── 解析 ─────────────────────

    /**
     * 把 `vod_play_from` + `vod_play_url` 拆成扁平的分集列表。
     *
     * 格式：线路之间用 `$$$` 分隔，线路内各集用 `#` 分隔，每集是 `名称$地址`。
     * 少数站点会漏掉名称，这时用「第 N 集」兜底。
     */
    private fun parseEpisodes(o: JSONObject): List<RawEpisode> {
        val froms = o.optString("vod_play_from").split("$$$")
        val urls = o.optString("vod_play_url").split("$$$")
        val out = ArrayList<RawEpisode>()
        urls.forEachIndexed { lineIdx, chunk ->
            if (chunk.isBlank()) return@forEachIndexed
            val lineName = froms.getOrNull(lineIdx)?.trim().orEmpty()
            chunk.split('#').forEachIndexed { idx, seg ->
                if (seg.isBlank()) return@forEachIndexed
                val bits = seg.split('$')
                val name = bits.getOrNull(0)?.trim().orEmpty()
                val url = (bits.getOrNull(1) ?: bits.getOrNull(0))?.trim().orEmpty()
                if (!url.startsWith("http", true)) return@forEachIndexed
                out.add(
                    RawEpisode(
                        lineIndex = lineIdx,
                        lineName = lineName,
                        name = name.ifBlank { "第 ${idx + 1} 集" },
                        url = url,
                    )
                )
            }
        }
        return out
    }

    private fun JSONObject.toSummary(): DramaSummary = DramaSummary(
        id = optString("vod_id"),
        title = optString("vod_name").ifBlank { "未命名" },
        cover = optString("vod_pic").takeIf { it.isNotBlank() },
        description = optString("vod_blurb")
            .ifBlank { optString("vod_content").replace(Regex("<[^>]+>"), "") }
            .trim()
            .takeIf { it.isNotBlank() },
        episodeCount = optString("vod_total").toIntOrNull(),
        author = optString("vod_actor").takeIf { it.isNotBlank() },
        category = optString("type_name").takeIf { it.isNotBlank() },
        sourceKey = SOURCE_KEY,
    )

    private data class RawEpisode(
        val lineIndex: Int,
        val lineName: String,
        val name: String,
        val url: String,
    )

    private fun String.channelsFromRaw(): List<DramaChannel> =
        split(',', '，').mapNotNull { part ->
            val t = part.trim()
            if (t.isBlank()) return@mapNotNull null
            val bits = t.split('|', '｜')
            if (bits.size >= 2) DramaChannel(bits[0].trim(), bits[1].trim(), bits[0].trim())
            else DramaChannel(t, t, t)
        }

    private fun enc(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val TAG = "MacCms"
        private const val TIMEOUT_MS = 12_000L
        const val SOURCE_KEY = "drama:maccms"
        private const val UA =
            "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
