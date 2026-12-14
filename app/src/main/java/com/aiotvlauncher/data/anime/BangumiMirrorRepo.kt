package com.aiotvlauncher.data.anime

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.aiotvlauncher.data.net.TlsCompat
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Bangumi 镜像清单与端点管理（参考 GrahamZen/izuko-tv 的 `bangumi-mirrors.json`）。
 *
 * - 内置 `fxbgm.tv`（单域反代 `/p1`、`/v0`、`/calendar` + `lain.fxbgm.tv` 封面图镜像）；
 * - 每日自动拉取 `GrahamZen/izuko-tv/main/bangumi-mirrors.json`（含国内 GitHub 镜像加速兜底），
 *   按通配子域换算 `next.<root>/p1`、`api.<root>`、`lain.<root>`，无需发版即可跟进新镜像；
 * - 负责将 Bangumi 返回的 `lain.bgm.tv` 封面/头像地址改写到当前镜像的 `lain.<mirror>`，
 *   让无代理设备不仅能拿到元数据，海报也能直连加载。
 */
object BangumiMirrorRepo {

    private const val PREF = "nexttv_anime"
    private const val KEY_REMOTE_MIRRORS = "bangumi_remote_mirrors_json"
    private const val KEY_REMOTE_SYNC_AT = "bangumi_remote_mirrors_sync_at"
    private const val SYNC_INTERVAL_MS = 24 * 60 * 60 * 1000L

    private const val RAW_MIRRORS_URL =
        "https://raw.githubusercontent.com/GrahamZen/izuko-tv/main/bangumi-mirrors.json"

    private val MIRROR_LIST_URLS = listOf(
        RAW_MIRRORS_URL,
        "https://gh-proxy.org/$RAW_MIRRORS_URL",
        "https://gh-proxy.com/$RAW_MIRRORS_URL",
        "https://ghfast.top/$RAW_MIRRORS_URL",
    )

    /** 兜底默认社区镜像根域名（与 izuko-tv bangumi-mirrors.json 同步）。 */
    private val DEFAULT_COMMUNITY_ROOTS = listOf("bangumi.lat", "bangumi.vip")

    /** 已知使用单域 Cloudflare Workers 反代 `/p1` 与 `/v0`、但封面在 `lain.<root>` 的镜像。 */
    private val SINGLE_HOST_MIRRORS = setOf("fxbgm.tv")

    data class BangumiEndpoint(
        val id: String,
        val label: String,
        val p1Base: String,
        val v0Base: String,
        val imageHost: String?,
        val useProxy: Boolean,
    )

    val OFFICIAL = BangumiEndpoint(
        id = "official",
        label = "Bangumi 官方",
        p1Base = "https://next.bgm.tv/p1",
        v0Base = "https://api.bgm.tv",
        imageHost = null,
        useProxy = true,
    )

    val FXBGM = BangumiEndpoint(
        id = "fxbgm.tv",
        label = "镜像 fxbgm.tv",
        p1Base = "https://fxbgm.tv/p1",
        v0Base = "https://fxbgm.tv",
        imageHost = "lain.fxbgm.tv",
        useProxy = false,
    )

    var communityRoots by mutableStateOf<List<String>>(DEFAULT_COMMUNITY_ROOTS)
        private set

    var lastSyncAtMs by mutableStateOf(0L)
        private set

    @Volatile
    private var initialized = false

    private val syncClient: OkHttpClient by lazy {
        TlsCompat.builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val cached = p.getString(KEY_REMOTE_MIRRORS, null)
            lastSyncAtMs = p.getLong(KEY_REMOTE_SYNC_AT, 0L)
            if (!cached.isNullOrBlank()) {
                val parsed = parseMirrorsJson(cached)
                if (parsed.isNotEmpty()) communityRoots = parsed
            }
            initialized = true
        }
    }

    /** 若距离上次同步超过 24 小时，后台拉取一次 `izuko-tv/bangumi-mirrors.json`。 */
    suspend fun refreshIfStale(context: Context, force: Boolean = false): Result<List<String>> {
        init(context)
        val now = System.currentTimeMillis()
        if (!force && lastSyncAtMs > 0L && (now - lastSyncAtMs) < SYNC_INTERVAL_MS) {
            return Result.success(communityRoots)
        }
        return withContext(Dispatchers.IO) {
            var lastErr: Throwable? = null
            for (url in MIRROR_LIST_URLS) {
                val res = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "NextTV/6.2")
                        .header("Accept", "application/json")
                        .get()
                        .build()
                    syncClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val body = resp.body?.string().orEmpty()
                        val parsed = parseMirrorsJson(body)
                        if (parsed.isEmpty()) error("mirrors 为空")
                        body to parsed
                    }
                }
                if (res.isSuccess) {
                    val (rawJson, parsed) = res.getOrThrow()
                    communityRoots = parsed
                    lastSyncAtMs = System.currentTimeMillis()
                    context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit {
                        putString(KEY_REMOTE_MIRRORS, rawJson)
                        putLong(KEY_REMOTE_SYNC_AT, lastSyncAtMs)
                    }
                    return@withContext Result.success(parsed)
                }
                lastErr = res.exceptionOrNull()
            }
            Result.failure(lastErr ?: IllegalStateException("镜像清单拉取失败"))
        }
    }

    /** 解析 `bangumi-mirrors.json`（格式：`{"mirrors": ["bangumi.lat", "bangumi.vip"]}`）。 */
    fun parseMirrorsJson(raw: String): List<String> = runCatching {
        val root = JsonParser.parseString(raw).asJsonObject
        val arr = root.get("mirrors")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            runCatching { el.asString.trim().lowercase() }.getOrNull()
                ?.removePrefix("https://")
                ?.removePrefix("http://")
                ?.substringBefore('/')
                ?.takeIf { it.contains('.') && !it.contains(' ') }
        }.distinct()
    }.getOrDefault(emptyList())

    /**
     * 将用户输入或社区根域名规范化为 [BangumiEndpoint]。
     *
     * 支持：
     * - 完整地址：`https://fxbgm.tv`、`https://fxbgm.tv/p1`、`https://my-proxy.example.com/p1`
     * - 根域名：`fxbgm.tv`（单域反代）、`bangumi.lat`（通配子域 `next.` / `api.` / `lain.`）
     */
    fun buildEndpoint(raw: String, labelPrefix: String = "镜像"): BangumiEndpoint? {
        val clean = raw.trim().trimEnd('/')
        if (clean.isBlank()) return null

        if (clean.startsWith("http://") || clean.startsWith("https://")) {
            val host = runCatching { URI(clean).host?.lowercase() }.getOrNull().orEmpty()
            if (host.isBlank()) return null
            val rootHost = host
                .removePrefix("next.")
                .removePrefix("api.")
                .removePrefix("lain.")
            val isOfficial = rootHost == "bgm.tv" || rootHost == "bangumi.tv" || rootHost == "chii.in"
            val p1Base = if (clean.endsWith("/p1")) clean else "$clean/p1"
            val v0Base = clean.removeSuffix("/p1")
            val imageHost = if (isOfficial) null else "lain.$rootHost"
            return BangumiEndpoint(
                id = "custom:$host",
                label = "$labelPrefix $host",
                p1Base = p1Base,
                v0Base = v0Base,
                imageHost = imageHost,
                useProxy = isOfficial,
            )
        }

        val root = clean.lowercase().substringBefore('/')
        if (!root.contains('.')) return null
        if (root in SINGLE_HOST_MIRRORS) {
            return BangumiEndpoint(
                id = root,
                label = "$labelPrefix $root",
                p1Base = "https://$root/p1",
                v0Base = "https://$root",
                imageHost = "lain.$root",
                useProxy = false,
            )
        }
        return BangumiEndpoint(
            id = root,
            label = "$labelPrefix $root",
            p1Base = "https://next.$root/p1",
            v0Base = "https://api.$root",
            imageHost = "lain.$root",
            useProxy = false,
        )
    }

    /** 返回去重后的直连镜像候选列表：自定义镜像（若有）→ `fxbgm.tv` → `izuko-tv` 社区镜像清单。 */
    fun directMirrors(customUrl: String = AnimeSettings.bangumiMirrorUrl): List<BangumiEndpoint> {
        val out = LinkedHashMap<String, BangumiEndpoint>()
        buildEndpoint(customUrl, labelPrefix = "自定义镜像")?.let { out[it.p1Base] = it }
        out.putIfAbsent(FXBGM.p1Base, FXBGM)
        for (root in communityRoots) {
            val ep = buildEndpoint(root) ?: continue
            out.putIfAbsent(ep.p1Base, ep)
        }
        return out.values.toList()
    }

    /**
     * 将 `lain.bgm.tv` / `lain.bangumi.tv` 图片地址改写为当前镜像的 `lain.<mirror>`，
     * 同时统一升级 `http://` 为 `https://`。
     */
    fun rewriteImageUrl(rawUrl: String?, imageHost: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        val https = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.removePrefix("http://")}"
            else -> trimmed
        }
        if (imageHost.isNullOrBlank()) return https
        return runCatching {
            val uri = URI(https)
            val host = uri.host?.lowercase().orEmpty()
            if (host == "lain.bgm.tv" || host == "lain.bangumi.tv") {
                val path = uri.rawPath.orEmpty()
                val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                "https://$imageHost$path$query"
            } else {
                https
            }
        }.getOrDefault(https)
    }
}
