package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.hongguo.v5.V5Signer
import com.aiotvlauncher.data.net.DohDns
import com.aiotvlauncher.feature.player.DanmakuConfig
import com.aiotvlauncher.feature.player.DanmakuItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 红果短剧**原生时间轴弹幕引擎**（匿名只读，无需登录态）。
 *
 * 协议对齐 `N3urda/hongguoTV`（`TimedComments` / `CommentTransport`）与 `beilunyang/openhongguo`
 * （`internal/protocol/danmaku.go`）：
 * - 接口：`POST /novel/commentapi/comment/list/{episodeId}/v1/`（`comment_source=601`、`server_channel=1000`、
 *   `comment_type=20`、`group_type=30`）；
 * - 签名：复用本工程已验证的 `HgDeviceStore` 匿名设备会话 + `V5Signer(mobileV5 = true)`（`7.4.7.32`）；
 * - 分页：按播放时间窗口（`start_offset_time` → `next_query_danmaku_list_time` + `cursor`）顺次翻页，
 *   自动去重、过滤刷屏并按毫秒时间轴排序，供 `DanmakuOverlay` 原生 60–120fps 渲染。
 */
internal class HgDanmaku(context: Context) {

    internal data class RawEntry(
        val id: String,
        val text: String,
        val offsetMs: Long,
        val diggCount: Long = 0L,
        val addOneCount: Long = 0L,
    )

    internal data class WindowPage(
        val items: List<RawEntry>,
        val hasMore: Boolean,
        val nextMs: Long,
        val cursor: String,
        val total: Long = 0L,
    )

    private data class CachedList(
        val items: List<DanmakuItem>,
        val fetchedAt: Long,
        val ttlMs: Long,
    )

    private val appCtx = context.applicationContext
    private val devices = HgDeviceStore(appCtx)
    private val v5Signer = V5Signer(mobileV5 = true)

    @Volatile
    private var cachedDevice: HgDeviceStore.Device? = null

    private val cache = ConcurrentHashMap<String, CachedList>()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DohDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    /** 拉取单集完整时间轴弹幕（后台 IO 执行，任何异常兜底返回空列表，绝不影响播放）。 */
    suspend fun fetch(seriesId: String, episodeId: String, durationMs: Long = 0L): List<DanmakuItem> =
        withContext(Dispatchers.IO) {
            val sid = seriesId.trim()
            val eid = episodeId.trim()
            if (!isNumericId(sid) || !isNumericId(eid)) return@withContext emptyList()

            val key = "$sid:$eid"
            val now = System.currentTimeMillis()
            cache[key]?.takeIf { now - it.fetchedAt < it.ttlMs }?.let { return@withContext it.items }

            var device = cachedDevice?.takeIf { it.fresh() } ?: devices.register()?.also { cachedDevice = it }
            if (device == null) {
                Log.w(TAG, "弹幕跳过：匿名设备注册失败 sid=$sid eid=$eid")
                return@withContext emptyList()
            }

            val effectiveDuration = if (durationMs > 5_000L) {
                (durationMs + 1_000L).coerceIn(15_000L, MAX_DURATION_MS)
            } else {
                DEFAULT_DURATION_MS
            }

            var collected = fetchAllWindows(sid, eid, effectiveDuration, device)
            // 首次完全无响应时刷新一次匿名设备重试，应对临时风控空包
            if (collected == null) {
                device = devices.register()?.also { cachedDevice = it }
                if (device != null) {
                    collected = fetchAllWindows(sid, eid, effectiveDuration, device)
                }
            }

            val items = toDanmakuItems(collected.orEmpty())
            if (cache.size > MAX_CACHE_ENTRIES) cache.clear()
            cache[key] = CachedList(
                items = items,
                fetchedAt = System.currentTimeMillis(),
                ttlMs = if (items.isNotEmpty()) CACHE_TTL_MS else EMPTY_CACHE_TTL_MS,
            )
            Log.i(TAG, "红果弹幕拉取完成 sid=$sid eid=$eid dur=${effectiveDuration}ms -> ${items.size} 条")
            items
        }

    /** 返回 null 表示请求未成功拿到有效 JSON；返回空列表表示接口成功但本集暂无弹幕。 */
    private fun fetchAllWindows(
        seriesId: String,
        episodeId: String,
        durationMs: Long,
        device: HgDeviceStore.Device,
    ): List<RawEntry>? {
        val out = ArrayList<RawEntry>()
        val seenIds = HashSet<String>()
        var startMs = 0L
        var cursor = ""
        var anySuccess = false
        var emptyStreak = 0

        for (pageIdx in 0 until MAX_PAGES) {
            if (startMs >= durationMs || out.size >= MAX_ITEMS) break
            val payload = buildRequestPayload(
                seriesId = seriesId,
                episodeId = episodeId,
                startMs = startMs,
                durationMs = durationMs,
                count = PAGE_SIZE,
                cursor = cursor,
            )
            val page = requestSingleWindow(episodeId, payload, startMs, durationMs, device)
            if (page == null) {
                if (pageIdx == 0) return null
                break
            }
            anySuccess = true
            var addedThisPage = 0
            for (item in page.items) {
                if (seenIds.add(item.id)) {
                    out.add(item)
                    addedThisPage++
                }
            }
            if (addedThisPage == 0) {
                emptyStreak++
            } else {
                emptyStreak = 0
            }
            if (!page.hasMore || page.nextMs <= startMs || page.nextMs >= durationMs || emptyStreak >= 3) {
                break
            }
            startMs = page.nextMs
            cursor = page.cursor
        }
        return if (anySuccess) out else null
    }

    private fun requestSingleWindow(
        episodeId: String,
        payloadJson: String,
        startMs: Long,
        durationMs: Long,
        device: HgDeviceStore.Device,
    ): WindowPage? {
        val values = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to "74732",
            "version_name" to "7.4.7.32",
            "update_version_code" to "74732",
            "manifest_version_code" to "74732",
            "pv_player" to "74732",
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to device.installId,
            "cdid" to device.cdid,
            "device_id" to device.deviceId,
        )
        val bodyBytes = payloadJson.toByteArray(Charsets.UTF_8)

        for (host in DANMAKU_HOSTS) {
            val now = System.currentTimeMillis()
            val baseUrl = "https://$host/novel/commentapi/comment/list/$episodeId/v1/"
            val signed = v5Signer.signPlayback(baseUrl, values, bodyBytes, now)
            val rb = Request.Builder().url(signed.url)
            signed.headers.forEach { (k, v) -> rb.header(k, v) }
            rb.header("User-Agent", APP_UA)
            rb.header("Accept", "application/json")
            rb.header("X-XS-From-Web", "0")
            rb.header("Sdk-Version", "2")
            rb.header("Comment-Source", "601")
            rb.header("Server-Channel", "1000")
            if (device.cookie.isNotBlank()) rb.header("Cookie", device.cookie)
            rb.post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))

            val raw = runCatching {
                http.newCall(rb.build()).execute().use { r ->
                    if (!r.isSuccessful) "" else r.body?.string().orEmpty()
                }
            }.onFailure {
                Log.w(TAG, "弹幕请求异常[${host.substringBefore('.')}] eid=$episodeId：${it.message}")
            }.getOrDefault("")

            if (raw.isBlank()) continue
            val parsed = parseWindowResponse(raw, episodeId, startMs, durationMs)
            if (parsed != null) return parsed
        }
        return null
    }

    companion object {
        private const val TAG = "HgDanmaku"
        private const val PAGE_SIZE = 90
        private const val MAX_PAGES = 8
        private const val MAX_ITEMS = 400
        private const val DEFAULT_DURATION_MS = 180_000L
        private const val MAX_DURATION_MS = 600_000L
        private const val CACHE_TTL_MS = 15 * 60 * 1000L
        private const val EMPTY_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val MAX_CACHE_ENTRIES = 64

        private const val APP_UA =
            "com.phoenix.read/74732 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"

        private val DANMAKU_HOSTS = listOf(
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "reading.snssdk.com",
        )

        private val CTRL_CHARS = Regex("[\\p{Cc}\\u2028\\u2029]+")
        private val MULTI_SPACE = Regex("\\s+")

        private fun isNumericId(s: String): Boolean =
            s.length in 6..32 && s.all(Char::isDigit)

        /** 构造红果官方时间轴弹幕请求体（纯函数，便于单测）。 */
        internal fun buildRequestPayload(
            seriesId: String,
            episodeId: String,
            startMs: Long,
            durationMs: Long,
            count: Int = PAGE_SIZE,
            cursor: String = "",
        ): String {
            val safeDuration = if (durationMs > 0L) durationMs else DEFAULT_DURATION_MS
            val safeCount = if (count > 0) count else PAGE_SIZE
            return JSONObject()
                .put("aid", 8662)
                .put("comment_source", 601)
                .put("server_channel", 1000)
                .put("comment_type", 20)
                .put("compliance_status", 0)
                .put("count", safeCount)
                .put("cursor", cursor)
                .put("group_id", episodeId)
                .put("group_type", 30)
                .put("sort", 1)
                .put(
                    "business_param",
                    JSONObject()
                        .put("book_id", seriesId)
                        .put("start_offset_time", startMs.coerceAtLeast(0L))
                        .put("playlet_item_duration", safeDuration)
                        .put("need_danmaku_guide_type", JSONArray(listOf(1, 3, 4, 2))),
                )
                .toString()
        }

        /** 解析单页红果弹幕响应（纯函数，便于单测）。 */
        internal fun parseWindowResponse(
            raw: String,
            episodeId: String,
            startMs: Long,
            durationMs: Long,
        ): WindowPage? {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val codeStr = root.optString("code", "").trim()
            if (codeStr.isNotEmpty() && codeStr != "0") return null
            val data = root.optJSONObject("data") ?: return null
            val info = data.optJSONObject("common_list_info")
            val cursor = info?.optString("cursor").orEmpty()
            val hasMore = info?.optBoolean("has_more", false) ?: false
            val extra = data.optJSONObject("extra")
            var nextMs = extra?.optLong("next_query_danmaku_list_time", 0L) ?: 0L
            var total = 0L
            if (cursor.isNotBlank()) {
                runCatching { JSONObject(cursor) }.getOrNull()?.let { curObj ->
                    total = curObj.optLong("danmaku_count", 0L)
                    if (nextMs <= 0L) {
                        nextMs = curObj.optLong("end_offset_time", 0L)
                    }
                }
            }

            val rows = data.optJSONArray("data_list")
            val items = ArrayList<RawEntry>()
            val seen = HashSet<String>()
            if (rows != null) {
                val limit = minOf(rows.length(), 300)
                for (i in 0 until limit) {
                    val comment = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                    val common = comment.optJSONObject("common") ?: continue
                    val expand = comment.optJSONObject("expand") ?: continue

                    val rowGroup = common.optString("group_id", "").trim()
                    if (rowGroup.isNotEmpty() && rowGroup != episodeId) continue
                    val status = common.optInt("status", 1)
                    if (status != 1) continue

                    if (!expand.has("offset_time") || expand.isNull("offset_time")) continue
                    val offsetMs = expand.optLong("offset_time", -1L)
                    if (offsetMs < 0L || (durationMs > 0L && offsetMs > durationMs + 5_000L)) continue

                    val id = comment.optString("comment_id", "").trim()
                        .ifEmpty { "${offsetMs}_$i" }
                        .take(120)
                    val text = common.optJSONObject("content")?.optString("text").orEmpty()
                        .replace(CTRL_CHARS, " ")
                        .replace(MULTI_SPACE, " ")
                        .trim()
                        .take(80)
                    if (text.isEmpty() || !seen.add(id)) continue

                    val stat = comment.optJSONObject("stat")
                    val digg = stat?.optLong("digg_count", 0L) ?: 0L
                    val plusOne = stat?.optLong("add_one_count", 0L) ?: 0L
                    items.add(RawEntry(id = id, text = text, offsetMs = offsetMs, diggCount = digg, addOneCount = plusOne))
                }
            }
            items.sortBy { it.offsetMs }
            return WindowPage(
                items = items,
                hasMore = hasMore && nextMs > startMs && (durationMs <= 0L || nextMs < durationMs),
                nextMs = nextMs,
                cursor = cursor,
                total = total,
            )
        }

        /** 将红果弹幕转换为播放器 `DanmakuItem` 列表：去刷屏重复、热评微高亮、按时间轴排序。 */
        internal fun toDanmakuItems(raw: List<RawEntry>): List<DanmakuItem> {
            if (raw.isEmpty()) return emptyList()
            val sorted = raw.sortedBy { it.offsetMs }
            val out = ArrayList<DanmakuItem>(sorted.size)
            val seenBuckets = HashSet<String>()
            for (entry in sorted) {
                // 同一 2 秒时间桶内过滤完全相同的刷屏弹幕
                val bucketKey = "${entry.offsetMs / 2_000L}:${entry.text.lowercase()}"
                if (!seenBuckets.add(bucketKey)) continue
                val hot = entry.diggCount >= 50L || entry.addOneCount >= 10L
                val color = if (hot) 0xFFFFE082.toInt() else 0xFFFFFFFF.toInt()
                out.add(
                    DanmakuItem(
                        timeMs = entry.offsetMs,
                        text = entry.text,
                        color = color,
                        fontSize = 25,
                        mode = 1,
                    )
                )
            }
            return out
        }
    }
}

/**
 * 红果短剧弹幕偏好持久化（默认开启，独立于 B 站 / A 站弹幕偏好，避免相互干扰）。
 */
object DramaDanmakuPrefs {

    private const val PREF = "nexttv_drama_danmaku"
    private const val K_ENABLED = "enabled"
    private const val K_FONT_SCALE = "font_scale"
    private const val K_OPACITY = "opacity"
    private const val K_LANES = "lanes"
    private const val K_SPEED_MS = "speed_ms"
    private const val K_AREA = "area"
    private const val K_SHOW_TOP = "show_top"
    private const val K_SHOW_BOTTOM = "show_bottom"
    private const val K_BLOCK_COLORFUL = "block_colorful"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(K_ENABLED, on).apply()
    }

    fun config(ctx: Context): DanmakuConfig {
        val p = prefs(ctx)
        return DanmakuConfig(
            lanes = p.getInt(K_LANES, 8).coerceIn(3, 14),
            maxOnScreen = 36,
            durationMs = p.getInt(K_SPEED_MS, 8_000).coerceIn(4_000, 16_000).toFloat(),
            fontScale = p.getFloat(K_FONT_SCALE, 0.78f).coerceIn(0.55f, 1.45f),
            opacity = p.getFloat(K_OPACITY, 0.90f).coerceIn(0.35f, 1f),
            area = p.getFloat(K_AREA, 0.50f).coerceIn(0.25f, 1f),
            showTop = p.getBoolean(K_SHOW_TOP, true),
            showBottom = p.getBoolean(K_SHOW_BOTTOM, false),
            blockColorful = p.getBoolean(K_BLOCK_COLORFUL, false),
        )
    }

    fun saveConfig(ctx: Context, cfg: DanmakuConfig) {
        prefs(ctx).edit()
            .putFloat(K_FONT_SCALE, cfg.fontScale.coerceIn(0.55f, 1.45f))
            .putFloat(K_OPACITY, cfg.opacity.coerceIn(0.35f, 1f))
            .putInt(K_LANES, cfg.lanes.coerceIn(3, 14))
            .putInt(K_SPEED_MS, cfg.durationMs.toInt().coerceIn(4_000, 16_000))
            .putFloat(K_AREA, cfg.area.coerceIn(0.25f, 1f))
            .putBoolean(K_SHOW_TOP, cfg.showTop)
            .putBoolean(K_SHOW_BOTTOM, cfg.showBottom)
            .putBoolean(K_BLOCK_COLORFUL, cfg.blockColorful)
            .apply()
    }
}
