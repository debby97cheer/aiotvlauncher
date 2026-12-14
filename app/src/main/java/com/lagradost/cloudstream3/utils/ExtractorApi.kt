package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.USER_AGENT

/**
 * 播放线路与解析器基类。
 *
 * 签名来自官方 .cs3 的引用点（`setQuality(I)V` / `setReferer(String)V` / `setType(...)V`），
 * 属性名必须保持 `quality` / `referer` / `type`，否则 Kotlin 生成的 setter 名字对不上。
 */

enum class ExtractorLinkType(val isM3u8: Boolean) {
    VIDEO(false),
    M3U8(true),
    MP4(false),
    DASH(false),
    AUDIO(false),
    TORRENT(false),
    MAGNET(false),
}

enum class Qualities(val value: Int) {
    Unknown(-1),
    P144(144),
    P240(240),
    P360(360),
    P480(480),
    P720(720),
    P1080(1080),
    P1440(1440),
    P2160(2160),
    P4320(4320),
}

fun getQualityFromName(qualityName: String?): Int {
    val name = qualityName?.lowercase() ?: return Qualities.Unknown.value
    return when {
        name.contains("4k") || name.contains("2160") -> Qualities.P2160.value
        name.contains("1440") || name.contains("2k") -> Qualities.P1440.value
        name.contains("1080") -> Qualities.P1080.value
        name.contains("720") -> Qualities.P720.value
        name.contains("480") -> Qualities.P480.value
        name.contains("360") -> Qualities.P360.value
        else -> name.filter { it.isDigit() }.toIntOrNull() ?: Qualities.Unknown.value
    }
}

/**
 * 线路。**构造器签名必须同时覆盖上游的两代写法**，否则扩展一 new 就
 * `NoSuchMethodError: <init>(...)`：
 *
 * ```
 * 新版： (source, name, url, referer, quality, ExtractorLinkType, headers, extractorData)
 * 老版： (source, name, url, referer, quality, isM3u8: Boolean,  headers, extractorData)
 * ```
 *
 * 差别只在第 6 个参数是枚举还是 boolean，JVM 描述符不同，所以两个构造器都要真实存在。
 */
open class ExtractorLink(
    var source: String,
    var name: String,
    var url: String,
    var referer: String? = null,
    var quality: Int = Qualities.Unknown.value,
    var type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    var headers: Map<String, String> = mapOf("User-Agent" to USER_AGENT),
    var extractorData: String? = null,
) {
    /** 老版构造器：第 6 个参数是 `isM3u8`。同样要给默认值，才会生成扩展用的合成构造器。 */
    constructor(
        source: String,
        name: String,
        url: String,
        referer: String?,
        quality: Int,
        isM3u8: Boolean,
        headers: Map<String, String> = mapOf("User-Agent" to USER_AGENT),
        extractorData: String? = null,
    ) : this(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
        headers = headers,
        extractorData = extractorData,
    )

    val isM3u8: Boolean get() = type.isM3u8 || url.contains(".m3u8", true)
    override fun toString(): String = "ExtractorLink($source, $name, $quality, $url)"
}

/**
 * `loadExtractor` 在没有指定 type 时用的"猜类型"哨兵。
 * 上游是 ExtractorApi.kt 里的顶层 val，getter 名字是 `getINFER_TYPE()`。
 */
val INFER_TYPE: ExtractorLinkType = ExtractorLinkType.VIDEO

/** DRM 线路（Widevine）：扩展 new 出来后塞 key/kid。 */
class DrmExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType = ExtractorLinkType.DASH,
    val uuid: java.util.UUID? = null,
) : ExtractorLink(source = source, name = name, url = url, type = type) {
    var key: String? = null
    var kid: String? = null
}

suspend fun newDrmExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType = ExtractorLinkType.DASH,
    uuid: java.util.UUID? = null,
    initializer: suspend DrmExtractorLink.() -> Unit = { },
): DrmExtractorLink {
    val link = DrmExtractorLink(source, name, url, type, uuid)
    link.initializer()
    return link
}

/** 扩展里写 `newExtractorLink(...) { this.quality = ... }`，所以它带一个 suspend 初始化块。 */
suspend fun newExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    initializer: suspend ExtractorLink.() -> Unit = { },
): ExtractorLink {
    val link = ExtractorLink(source = source, name = name, url = url, type = type)
    link.initializer()
    return link
}

/** 解析器基类：扩展 `: ExtractorApi()` 后 override `getUrl`。 */
abstract class ExtractorApi {
    abstract val name: String
    abstract val mainUrl: String

    open val requiresReferer = false

    abstract suspend fun getUrl(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    )

    suspend fun getSafeUrl(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) = runCatching { getUrl(url, referer, subtitleCallback, callback) }
}

/**
 * 把播放地址送进解析链。
 *
 * 1. 地址本身是直链（.mp4/.m3u8/.mkv…）→ 直接回调；
 * 2. Dailymotion 走专用解析；
 * 3. 其余交给 [genericScan]：**最多跟 3 跳**的下载中转链。
 *
 * 第 3 条是 5.6.2 才补的：4KHDHub 这类站给出的短链要
 * `hubdrive → hubcloud → 中转页 → R2 直链` 三次跳转，只扫第一层页面
 * 永远拿不到地址，表现就是「loadLinks 返回 true、线路 0 条」。
 */
suspend fun loadExtractor(
    url: String,
    subtitleCallback: @JvmSuppressWildcards (SubtitleFile) -> Unit,
    callback: @JvmSuppressWildcards (ExtractorLink) -> Unit,
): Boolean {
    val lower = url.lowercase()

    // 1) 本身就是媒体直链（含 magnet）
    if (lower.contains(".mp4") || lower.contains(".m3u8") || lower.contains(".mkv") ||
        lower.contains(".webm") || lower.startsWith("magnet:")
    ) {
        callback(directLink(url, lower))
        return true
    }

    // 2) 站点解析：先按域名派发，再退回通用扫描
    val extracted = runCatching {
        when {
            lower.contains("dailymotion.com") || lower.contains("dai.ly") -> dailymotion(url)
            else -> genericScan(url)
        }
    }.getOrNull()

    if (extracted.isNullOrEmpty()) return false
    extracted.forEach { (label, mediaUrl) ->
        callback(
            newExtractorLink(
                source = "extractor",
                name = label,
                url = mediaUrl,
                type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
            )
        )
    }
    return true
}

private fun directLink(url: String, lower: String = url.lowercase()) = ExtractorLink(
    source = "direct",
    name = "直连",
    url = url,
    type = if (lower.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
)

/**
 * Dailymotion：embed 页里有一份 player 配置 JSON，`qualities` 下挂着 mp4 直链。
 * 这不是"猜"——字段名是站点自己用的，解析失败就返回空，不会假成功。
 */
private suspend fun dailymotion(url: String): List<Pair<String, String>> {
    val id = Regex("""(?:video/|dai\.ly/)([a-zA-Z0-9]+)""").find(url)?.groupValues?.get(1)
        ?: return emptyList()
    val html = runCatching {
        app.get(
            "https://www.dailymotion.com/embed/video/$id",
            headers = mapOf("Referer" to "https://www.dailymotion.com/"),
        ).text
    }.getOrNull().orEmpty()
    if (html.isBlank()) return emptyList()

    // "qualities":{"auto":[{"type":"video/mp4","url":"https:////..."}]}
    val urls = Regex(""""url"\s*:\s*"(https:[^"]+?\.mp4[^"]*)"""").findAll(html)
        .map { it.groupValues[1].replace("\\/", "/") }
        .distinct()
        .toList()
    return urls.mapIndexed { i, u -> "Dailymotion ${urls.size - i}" to u }
}

/** JS 里常见的转义：\/、&amp;、\u0026。 */
private fun unescape(s: String): String = s
    .replace("\\/", "/")
    .replace("\\u0026", "&")
    .replace("&amp;", "&")
    .trim('"', '\'', '\\', ',', ')', '>')

private val AD_HOSTS = listOf(
    "bonuscaf", "winexch", "tinyurl", "t.me", "telegram", "bit.ly", "short",
    "facebook", "twitter", "instagram", "youtube.com", "doubleclick", "adservice",
)

private fun looksLikeAd(u: String): Boolean = AD_HOSTS.any { u.contains(it, true) }

/** 从 HTML 里抠媒体直链；支持 JS 转义与相对地址。 */
private fun mediaUrls(html: String, pageUrl: String): List<String> {
    val text = html.replace("\\/", "/")
    val re = Regex(
        """(?:https?:)?(?:\\?/\\?/)?[^"'\s<>\\)]+?\.(?:m3u8|mp4|mkv|avi|webm)(?:\?[^"'\s<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )
    return re.findAll(text)
        .map { unescape(it.value) }
        .mapNotNull { raw ->
            when {
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("http") -> raw
                raw.startsWith("/") -> runCatching {
                    java.net.URI(pageUrl).let { "${it.scheme}://${it.host}$raw" }
                }.getOrNull()
                else -> null
            }
        }
        .filter { it.startsWith("http") && !looksLikeAd(it) }
        .distinct()
        .take(6)
        .toList()
}

/** 从中间页里挑下一跳：优先 `id="download"` 的按钮，其次名字带 download/drive/file 的链接。 */
private fun nextHop(html: String, pageUrl: String, seen: Set<String>): String? {
    val button = Regex(
        """<a[^>]*\bid=["']download["'][^>]*\bhref=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    ).find(html)?.groupValues?.get(1)
    val candidates = listOfNotNull(button) + Regex(
        """(?:href|data-url|data-link)\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    ).findAll(html).map { it.groupValues[1] }
        .filter { u ->
            val l = u.lowercase()
            (l.contains("download") || l.contains("hubcloud") || l.contains("hubdrive") ||
                l.contains("/drive/") || l.contains("/file/") || l.contains("gamerxyt")) &&
                !l.endsWith(".css") && !l.endsWith(".js") && !l.startsWith("#")
        }
        .take(8)
        .toList()

    val pageHost = runCatching { java.net.URI(pageUrl).host.orEmpty() }.getOrDefault("")
    return candidates.map { unescape(it) }
        .mapNotNull { raw ->
            when {
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("http") -> raw
                raw.startsWith("/") -> runCatching {
                    java.net.URI(pageUrl).let { "${it.scheme}://${it.host}$raw" }
                }.getOrNull()
                else -> null
            }
        }
        .filter { u ->
            if (!u.startsWith("http") || looksLikeAd(u) || u in seen || u == pageUrl) return@filter false
            val path = runCatching { java.net.URI(u).rawPath.orEmpty() }.getOrDefault("")
            // 站点首页/logo 不是下载链；必须带一段真实路径
            if (path.isBlank() || path == "/") return@filter false
            // 同域名首页链接通常是导航，跳过（但中转页里的 /ajax.php、/file/ 要保留）
            if (pageHost.isNotBlank() && u.contains("://$pageHost", true) && path in listOf("/index.php", "/file/")) return@filter false
            true
        }
        // 优先「跨域名 + 明确下载语义」的链接，避免又跟回自己站点的导航页
        .sortedBy { u ->
            val l = u.lowercase()
            when {
                l.contains("hubcloud") || l.contains("gamerxyt") || l.contains("download") -> 0
                l.contains("/drive/") || l.contains("/file/") -> 1
                else -> 2
            }
        }
        .firstOrNull()
}

/**
 * 通用兜底：**多跳**扫下载链。
 *
 * 每一层先找媒体直链；找不到就沿"下载/继续"链接往下跟一层，最多 3 跳。
 * 所有请求带 Referer，模拟浏览器从上一页点过来的行为（部分中转页会校验）。
 */
private suspend fun genericScan(
    url: String,
    hops: Int = 0,
    seen: Set<String> = emptySet(),
): List<Pair<String, String>> {
    if (hops > 3 || url in seen) return emptyList()
    val nowSeen = seen + url
    val html = runCatching {
        app.get(url, headers = mapOf("Referer" to url.substringBeforeLast("/") + "/")).text
    }.getOrNull().orEmpty()
    if (html.isBlank()) return emptyList()

    val media = mediaUrls(html, url)
    if (media.isNotEmpty()) return media.mapIndexed { i, u -> "线路 ${i + 1}" to u }

    val next = nextHop(html, url, nowSeen) ?: return emptyList()
    com.aiotvlauncher.data.diag.LogFacade.d("NiceHttp", "解析链跟进第 ${hops + 1} 跳：$next")
    return genericScan(next, hops + 1, nowSeen)
}

/**
 * 带 referer 的重载：字节码里是 `loadExtractor(String, String, Function1, Function1, Continuation)`。
 * 两个重载必须都在，扩展按编译时的参数个数选其中一个。
 */
suspend fun loadExtractor(
    url: String,
    referer: String?,
    subtitleCallback: @JvmSuppressWildcards (SubtitleFile) -> Unit,
    callback: @JvmSuppressWildcards (ExtractorLink) -> Unit,
): Boolean = loadExtractor(url, subtitleCallback, callback)

/** `httpsify`：把 `//host/path` 补成 https。 */
fun httpsify(url: String): String = when {
    url.startsWith("//") -> "https:$url"
    else -> url
}

/** 上游对 ExtractorApi 也有一个 fixUrl（用 mainUrl 补全相对地址）。 */
fun fixUrl(extractor: ExtractorApi, url: String): String = when {
    url.isEmpty() -> ""
    url.startsWith("http") -> url
    url.startsWith("//") -> "https:$url"
    url.startsWith("/") -> extractor.mainUrl.trimEnd('/') + url
    else -> extractor.mainUrl.trimEnd('/') + "/" + url
}

/** Dean Edwards packer 的解读结果（`getPacked` 取原始脚本，`getAndUnpack` 一步到位）。 */
fun getPacked(script: String): String? =
    Regex("""\}\s*\(\s*(['"])(.+?)\1\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])(.+?)\5""")
        .find(script)?.groupValues?.get(2)

fun getAndUnpack(script: String): String? = JsUnpacker(script).unpack()
suspend fun tryGetVideoUrl(
    url: String,
    headers: Map<String, String> = emptyMap(),
): String? = runCatching { app.get(url, headers = headers).text }.getOrNull()

object ExtractorApiUtils {
    fun toJson(value: Any?): String = mapper.writeValueAsString(value)
}
