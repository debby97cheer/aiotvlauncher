package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.DramaEpisode
import com.aiotvlauncher.data.drama.DramaSeries
import com.aiotvlauncher.data.net.DohDns
import com.aiotvlauncher.data.drama.hongguo.v5.V5Device
import com.aiotvlauncher.data.drama.hongguo.v5.V5Signer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 红果短剧**原生详情与完整分集目录引擎**（绕开 `openhongguo` SDK 报 `code 110001 unknown`）：
 *
 * 1. **官网 SSR 元数据**（`https://hongguoduanju.com/detail?series_id=<id>`）：
 *    直取 `window._ROUTER_DATA` 中的 `seriesDetail`（片名/封面/简介/标签/演员/总集数）；
 *    若页面 `vid_list` 已给出全部纯数字分集 ID，直接返回。
 * 2. **V5 签名详情预加载接口**（`POST /novel/player/multi_video_detail/preload/v1`，对齐 `aston314/hongguo-tv e1e3742` 2026-12-04 实测方案）：
 *    复用已验证的 `V5Signer(mobileV5 = true)`（`7.4.7.32` + `field21=369` + 全零 `flags`），一次返回完整全集数字 `vid` 目录。
 * 3. **V5 目录兜底接口**（`GET /reading/bookapi/directory/all_items/v/`，对齐 `hongguoTV-livingroom 1b36da0` 2026-12-03 方案）：
 *    按 `book_id` 拉取完整有序 `item_data_list` 数字 `item_id`，与官网元数据拼装成完整剧集。
 */
internal class HgDetailV5(context: Context) {

    data class Bundle(
        val series: DramaSeries,
        val episodes: List<DramaEpisode>,
        val fetchedAt: Long = System.currentTimeMillis(),
    )

    private val appCtx = context.applicationContext
    private val devices = HgDeviceStore(appCtx)
    private val v5MobileSigner = V5Signer(mobileV5 = true)
    private val v5LegacySigner = V5Signer(mobileV5 = false)

    @Volatile
    private var cachedDevice: HgDeviceStore.Device? = null

    private val bundleCache = ConcurrentHashMap<String, Bundle>()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DohDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    fun fetch(seriesId: String): Bundle? {
        val sid = seriesId.trim()
        if (sid.isEmpty() || !sid.all(Char::isDigit)) return null
        val now = System.currentTimeMillis()
        bundleCache[sid]?.takeIf { now - it.fetchedAt < CACHE_TTL_MS && it.episodes.isNotEmpty() }?.let {
            return it
        }

        // 1) 先取官网 SSR 详情（片名/封面/简介/演员最全，且零签名风险）
        val web = runCatching { fetchWebDetail(sid) }
            .onFailure { Log.w(TAG, "官网详情读取失败 sid=$sid：${it.message}") }
            .getOrNull()

        if (web != null && web.episodes.isNotEmpty() && web.episodes.size >= web.series.episodeCount.coerceAtLeast(1)) {
            cache(sid, web)
            return web
        }

        // 2) V5 签名 POST /novel/player/multi_video_detail/preload/v1（2026-12-04 实测直出完整目录）
        val device = cachedDevice?.takeIf { it.fresh() } ?: devices.register()?.also { cachedDevice = it }
        if (device != null) {
            val preload = runCatching { fetchPreloadDetail(sid, device) }
                .onFailure { Log.w(TAG, "V5 preload 目录失败 sid=$sid：${it.message}") }
                .getOrNull()
            if (preload != null && preload.episodes.isNotEmpty()) {
                val merged = mergeBundle(sid, web, preload)
                cache(sid, merged)
                return merged
            }
        }

        // 3) V5 签名 GET /reading/bookapi/directory/all_items/v/ 兜底完整分集 ID
        val expected = web?.series?.episodeCount ?: 0
        val dirIds = runCatching { fetchDirectoryItemIds(sid, expected) }
            .onFailure { Log.w(TAG, "V5 directory 目录失败 sid=$sid：${it.message}") }
            .getOrDefault(emptyList())
        if (dirIds.isNotEmpty()) {
            val cover = web?.series?.cover
            val eps = dirIds.mapIndexed { idx, vid ->
                DramaEpisode(
                    id = vid,
                    seriesId = sid,
                    number = idx + 1,
                    title = "第 ${idx + 1} 集",
                    playable = true,
                    cover = cover,
                )
            }
            val baseSeries = web?.series ?: DramaSeries(
                id = sid,
                title = "红果短剧 #$sid",
                episodeCount = eps.size,
                sourceKey = "drama:ohg",
            )
            val bundle = Bundle(
                series = baseSeries.copy(episodeCount = maxOf(baseSeries.episodeCount, eps.size)),
                episodes = eps,
            )
            cache(sid, bundle)
            return bundle
        }

        // 若官网至少拿到了部分可播数字分集（极少数老剧），保底返回
        if (web != null && web.episodes.isNotEmpty()) {
            cache(sid, web)
            return web
        }
        return null
    }

    private fun cache(sid: String, bundle: Bundle) {
        if (bundleCache.size > 48) bundleCache.clear()
        bundleCache[sid] = bundle
    }

    private fun mergeBundle(sid: String, web: Bundle?, app: Bundle): Bundle {
        if (web == null) return app
        val ws = web.series
        val aser = app.series
        val mergedSeries = DramaSeries(
            id = sid,
            title = ws.title.ifBlank { aser.title },
            cover = ws.cover?.takeIf { it.isNotBlank() } ?: aser.cover,
            description = ws.description?.takeIf { it.isNotBlank() } ?: aser.description,
            episodeCount = maxOf(ws.episodeCount, aser.episodeCount, app.episodes.size),
            author = ws.author?.takeIf { it.isNotBlank() } ?: aser.author,
            category = ws.category?.takeIf { it.isNotBlank() } ?: aser.category,
            sourceKey = "drama:ohg",
        )
        return Bundle(mergedSeries, app.episodes)
    }

    // ───────────────────── 1) 官网 SSR 详情 ─────────────────────

    private fun fetchWebDetail(seriesId: String): Bundle? {
        val req = Request.Builder()
            .url("https://hongguoduanju.com/detail?series_id=$seriesId")
            .header("User-Agent", WEB_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        val html = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            r.body?.string().orEmpty()
        }
        return parseWebDetailHtml(html, seriesId)
    }

    // ───────────────────── 2) V5 POST multi_video_detail/preload/v1 ─────────────────────

    private fun fetchPreloadDetail(seriesId: String, device: HgDeviceStore.Device): Bundle? {
        val values = linkedMapOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to "74732", "version_name" to "7.4.7.32",
            "update_version_code" to "74732", "manifest_version_code" to "74732",
            "os" to "android", "ssmix" to "a", "channel" to "update_64",
            "device_platform" to "android", "device_type" to "25053RT47C",
            "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
            "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
            "iid" to device.installId, "cdid" to device.cdid, "device_id" to device.deviceId,
        )
        val payload = JSONObject()
            .put("dr_scene", "preload")
            .put("series_id", seriesId)
            .put(
                "biz_param",
                JSONObject()
                    .put("detail_page_version", 0)
                    .put("disable_digg_stat", false)
                    .put("disable_video_relate_book", false)
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("source", 7)
                    .put("use_os_player", false)
                    .put("use_server_dns", false),
            )
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)

        for (host in PRELOAD_HOSTS) {
            val now = System.currentTimeMillis()
            val signed = v5MobileSigner.signPlayback(
                "https://$host/novel/player/multi_video_detail/preload/v1",
                values,
                bodyBytes,
                now,
            )
            val rb = Request.Builder().url(signed.url)
            signed.headers.forEach { (k, v) -> rb.header(k, v) }
            rb.header("User-Agent", System.getProperty("http.agent") ?: "okhttp/4.12.0")
            rb.header("Accept", "application/json")
            if (device.cookie.isNotBlank()) rb.header("Cookie", device.cookie)
            rb.post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))

            val text = runCatching {
                http.newCall(rb.build()).execute().use { r ->
                    if (!r.isSuccessful) "" else r.body?.string().orEmpty()
                }
            }.getOrDefault("")
            if (text.isBlank()) {
                Log.w(TAG, "V5 preload[${host.substringBefore('.')}] 返回空体 sid=$seriesId")
                continue
            }
            val parsed = parsePreloadDetailJson(text, seriesId)
            if (parsed != null && parsed.episodes.isNotEmpty()) {
                Log.i(TAG, "V5 preload[${host.substringBefore('.')}] 成功：${parsed.series.title} (${parsed.episodes.size} 集)")
                return parsed
            }
        }
        return null
    }

    // ───────────────────── 3) V5 GET directory/all_items/v/ ─────────────────────

    private fun fetchDirectoryItemIds(seriesId: String, expectedCount: Int): List<String> {
        val params = LinkedHashMap(V5Device.device).apply {
            put("book_id", seriesId)
            put("need_version", "true")
        }
        for (host in DIR_HOSTS) {
            val signed = v5LegacySigner.sign(
                "https://$host/reading/bookapi/directory/all_items/v/",
                params,
            )
            val rb = Request.Builder().url(signed.url).get()
            signed.headers.forEach { (k, v) -> rb.header(k, v) }
            val text = runCatching {
                http.newCall(rb.build()).execute().use { r ->
                    if (!r.isSuccessful) "" else r.body?.string().orEmpty()
                }
            }.getOrDefault("")
            if (text.isBlank()) continue
            val ids = parseDirectoryItemIds(text, seriesId)
            if (ids.isNotEmpty() && (expectedCount <= 0 || ids.size >= expectedCount)) {
                Log.i(TAG, "V5 directory[${host.substringBefore('.')}] 成功：${ids.size} 集")
                return ids
            }
        }
        return emptyList()
    }

    companion object {
        private const val TAG = "DramaOHG"
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val PRELOAD_HOSTS = listOf(
            "reading.snssdk.com",
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )
        private val DIR_HOSTS = listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
        )

        private fun isNumericId(s: String): Boolean =
            s.length in 1..32 && s != "0" && s.all(Char::isDigit)

        /** 解析官网 `/detail?series_id=...` 页面内的 `seriesDetail` JSON（纯函数，便于单测）。 */
        internal fun parseWebDetailHtml(html: String, seriesId: String): Bundle? {
            if (html.isBlank()) return null
            val marker = "\"seriesDetail\":{"
            val idx = html.indexOf(marker)
            if (idx < 0) return null
            val objStart = idx + marker.length - 1
            val objEnd = findBalancedObjectEnd(html, objStart)
            if (objEnd <= objStart) return null
            val obj = runCatching { JSONObject(html.substring(objStart, objEnd + 1)) }.getOrNull() ?: return null
            val gotId = obj.optString("series_id").trim()
            if (gotId.isNotEmpty() && gotId != seriesId) return null

            val title = obj.optString("series_name").trim().ifEmpty { "红果短剧 #$seriesId" }
            val cover = obj.optString("series_cover").trim().ifBlank { null }
            val intro = obj.optString("series_intro").trim().ifBlank { null }
            val epCount = maxOf(
                obj.optInt("episode_cnt", 0),
                obj.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0,
            )
            val tags = obj.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { t -> t.isNotEmpty() } }
                    .take(3).joinToString(" · ").ifBlank { null }
            }
            val actors = obj.optJSONArray("celebrities")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("nickname")?.trim()?.takeIf { n -> n.isNotEmpty() } }
                    .take(4).joinToString(" / ").ifBlank { null }
            }

            // 官网 vid_list 有时只含前 5 集的 v1_ 预览 token，只接受全部纯数字 App video_id
            val webVids = obj.optJSONArray("vid_list")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it).trim() }
            }.orEmpty()
            val episodes = if (webVids.isNotEmpty() && webVids.all(::isNumericId)) {
                webVids.mapIndexed { i, vid ->
                    DramaEpisode(
                        id = vid,
                        seriesId = seriesId,
                        number = i + 1,
                        title = "第 ${i + 1} 集",
                        playable = true,
                        cover = cover,
                    )
                }
            } else {
                emptyList()
            }

            return Bundle(
                series = DramaSeries(
                    id = seriesId,
                    title = title,
                    cover = cover,
                    description = intro,
                    episodeCount = maxOf(epCount, episodes.size),
                    author = actors,
                    category = tags,
                    sourceKey = "drama:ohg",
                ),
                episodes = episodes,
            )
        }

        /** 解析 `POST /novel/player/multi_video_detail/preload/v1` 返回的完整目录 JSON（纯函数）。 */
        internal fun parsePreloadDetailJson(raw: String, seriesId: String): Bundle? {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (root.optInt("code", root.optInt("Code", -1)) != 0) return null
            val data = root.optJSONObject("data") ?: return null
            val entry = data.optJSONObject(seriesId) ?: return null
            val video = entry.optJSONObject("video_data") ?: return null
            val gotSid = video.optString("series_id_str").ifBlank { video.optString("series_id") }.trim()
            if (gotSid.isNotEmpty() && gotSid != seriesId) return null

            val title = video.optString("series_name").ifBlank { video.optString("title") }
                .trim().ifEmpty { "红果短剧 #$seriesId" }
            val cover = video.optString("series_cover").ifBlank { video.optString("cover_url") }.trim().ifBlank { null }
            val intro = video.optString("series_intro").ifBlank { video.optString("abstract") }.trim().ifBlank { null }
            val rows = video.optJSONArray("video_list") ?: return null
            val episodes = ArrayList<DramaEpisode>(rows.length())
            val seen = HashSet<String>()
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                val vid = r.optString("vid").ifBlank { r.optString("item_id") }.trim()
                if (!isNumericId(vid) || !seen.add(vid)) continue
                val num = r.optInt("vid_index", i + 1).coerceAtLeast(1)
                val disablePlay = r.optBoolean("disable_play", false) || r.optInt("disable_play", 0) == 1
                val rawDur = r.optLong("duration", r.optLong("video_duration", 0L))
                val durMs = when {
                    rawDur <= 0L -> 0L
                    rawDur <= 3_600L -> rawDur * 1000L
                    else -> rawDur
                }
                episodes += DramaEpisode(
                    id = vid,
                    seriesId = seriesId,
                    number = num,
                    title = r.optString("title").trim().ifEmpty { "第 $num 集" },
                    playable = !disablePlay,
                    cover = cover,
                    durationMs = durMs,
                )
            }
            if (episodes.isEmpty()) return null
            episodes.sortBy { it.number }
            val epCount = maxOf(video.optInt("episode_cnt", 0), episodes.size)
            return Bundle(
                series = DramaSeries(
                    id = seriesId,
                    title = title,
                    cover = cover,
                    description = intro,
                    episodeCount = epCount,
                    category = video.optString("category_name").trim().ifBlank { null },
                    sourceKey = "drama:ohg",
                ),
                episodes = episodes,
            )
        }

        /** 解析 `GET /reading/bookapi/directory/all_items/v/` 的全集数字 ID 列表（纯函数）。 */
        internal fun parseDirectoryItemIds(raw: String, seriesId: String): List<String> {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
            if (root.optInt("code", root.optInt("Code", -1)) != 0) return emptyList()
            val data = root.optJSONObject("data") ?: return emptyList()
            val bookId = data.optString("book_id").trim()
            if (bookId.isNotEmpty() && bookId != seriesId) return emptyList()
            val rows = data.optJSONArray("item_data_list") ?: JSONArray()
            val out = ArrayList<String>(rows.length())
            val seen = HashSet<String>()
            for (i in 0 until rows.length()) {
                val id = rows.optJSONObject(i)?.optString("item_id").orEmpty().trim()
                if (isNumericId(id) && seen.add(id)) out += id
            }
            return out
        }

        private fun findBalancedObjectEnd(text: String, start: Int): Int {
            if (start !in text.indices || text[start] != '{') return -1
            var depth = 0
            var inStr = false
            var i = start
            while (i < text.length) {
                val c = text[i]
                if (inStr) {
                    if (c == '\\') { i += 2; continue }
                    if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> if (--depth == 0) return i
                    }
                }
                i++
            }
            return -1
        }
    }
}
