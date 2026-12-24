package eu.kanade.tachiyomi.animesource.online

import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Aniyomi 的 `AnimeHttpSource` 基类（最小可用版）。
 *
 * 扩展只实现 `xxxRequest` / `xxxParse` 这一对，真正的"发请求 → 解析"由基类串起来，
 * 所以这里必须把五条管线都写全：热门、搜索、最近更新、详情、剧集、视频。
 *
 * 说明：上游返回 `AnimesPage`/`SAnime` 的解析方法是 `open` 的，扩展 overr
 * 之后我们通过虚调用进来，行为一致；上层如果用不到某个管线，它会抛
 * `UnsupportedOperationException`，而不是返回空列表假装成功。
 */
abstract class AnimeHttpSource : AnimeCatalogueSource {

    /**
     * 上游 `AnimeHttpSource` 里有个 `network: NetworkHelper` 属性，扩展会直接
     * `network.client` 用（Jellyfin 就是 `getNetwork()`）。漏了它扩展直接 NoSuchMethodError。
     */
    open val network: NetworkHelper get() = NetworkHelper

    open val client: OkHttpClient get() = NetworkHelper.client

    /**
     * 上游这里会给每个请求补 `User-Agent`（来自 `NetworkHelper.defaultUserAgentProvider`）。
     * 漏掉这一步的后果很隐蔽：OkHttp 补上 `okhttp/5.0.0`，部分站点（Cloudflare 520）
     * 直接拒绝，扩展照样"正常返回一个空列表"。所以必须在这里补上。
     *
     * 扩展常 override 它来加 Referer / Cookie，再 `super.headersBuilder()` 拿回默认值。
     */
    open fun headersBuilder(): Headers.Builder = Headers.Builder()
        .add("User-Agent", NetworkHelper.defaultUserAgent())

    open val headers: Headers by lazy { headersBuilder().build() }

    /**
     * 上游基类里的两个 **成员扩展函数**。
     *
     * 扩展写 `setUrlWithoutDomain(href)` 时，字节码是
     * `AnimeHttpSource.setUrlWithoutDomain(SAnime/SEpisode, String)` —— 也就是说这是
     * 挂在基类上的方法，必须由宿主提供。缺了它扩展的解析函数第一行就
     * `NoSuchMethodError`（123Anime 实测报的就是这个）。
     *
     * 语义：把绝对地址削成相对路径（去掉 baseUrl），列表里存相对路径更省空间，
     * 上层拼请求时再补回来（见 [absoluteUrl]）。
     */
    protected fun SAnime.setUrlWithoutDomain(url: String) {
        this.url = url.removePrefix(baseUrl)
    }

    protected fun SEpisode.setUrlWithoutDomain(url: String) {
        this.url = url.removePrefix(baseUrl)
    }

    /**
     * 相对路径补回域名。
     *
     * 不这么做的后果：`setUrlWithoutDomain` 存进去的是 `/anime/xxx`，
     * 详情/剧集请求直接拿它当 URL，OkHttp 会抛 `IllegalArgumentException`。
     * 已经是绝对地址的（有些扩展不削域名）原样返回。
     */
    open fun absoluteUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("//") -> "https:$url"
        else -> baseUrl.trimEnd('/') + "/" + url.trimStart('/')
    }

    // ── 热门 ──────────────────────────────────────────────────────────
    override suspend fun getPopularAnime(page: Int): AnimesPage =
        client.newCall(popularAnimeRequest(page)).await().use { popularAnimeParse(it) }

    open fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/?page=$page", headers)

    open fun popularAnimeParse(response: Response): AnimesPage =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 popularAnimeParse")

    // ── 最近更新 ──────────────────────────────────────────────────────
    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        client.newCall(latestUpdatesRequest(page)).await().use { latestUpdatesParse(it) }

    open fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/?page=$page", headers)

    open fun latestUpdatesParse(response: Response): AnimesPage =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 latestUpdatesParse")

    // ── 搜索 ──────────────────────────────────────────────────────────
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage =
        client.newCall(searchAnimeRequest(page, query, filters)).await().use { searchAnimeParse(it) }

    open fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        GET("$baseUrl/?q=$query&page=$page", headers)

    open fun searchAnimeParse(response: Response): AnimesPage =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 searchAnimeParse")

    // ── 详情 ──────────────────────────────────────────────────────────
    override suspend fun getAnimeDetails(anime: SAnime): SAnime =
        client.newCall(animeDetailsRequest(anime)).await().use { animeDetailsParse(it) }

    open fun animeDetailsRequest(anime: SAnime): Request = GET(absoluteUrl(anime.url), headers)

    open fun animeDetailsParse(response: Response): SAnime =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 animeDetailsParse")

    // ── 剧集 ──────────────────────────────────────────────────────────
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> =
        client.newCall(episodeListRequest(anime)).await().use { episodeListParse(it) }

    open fun episodeListRequest(anime: SAnime): Request = GET(absoluteUrl(anime.url), headers)

    open fun episodeListParse(response: Response): List<SEpisode> =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 episodeListParse")

    // ── 视频 ──────────────────────────────────────────────────────────
    //
    // 上游（Aniyomi 新 ABI）是**两段式**的：
    //
    //   剧集 --getHosterList()--> [Hoster] --getVideoList(hoster)--> [Video]
    //
    // 扩展通常只实现 `hosterListParse`（把网页上的"托管方"列表解析出来）
    // 和 `videoListParse(response, hoster)`（解析某个托管方页面里的直链），
    // 两级请求都由基类发。
    //
    // 我们以前**只有**旧式单段管线（`videoListRequest(episode)` + `videoListParse(response)`），
    // 于是所有走 hoster 管线的新扩展（jav guru / missav 这类）在宿主基类里
    // 直接落到 `UnsupportedOperationException` → 界面显示"没有返回线路 / 宿主 API 不一致"。
    // 现在按上游补齐，并保留旧管线作为兜底。
    open suspend fun getVideoList(episode: SEpisode): List<Video> {
        // ① 新 ABI：先拿 hoster 列表，再逐个取流
        // 以前用 runCatching{}.getOrNull().orEmpty() 把异常整个吞掉：
        // javguru 的 hosterListParse 一抛错，就静默走 ② 的旧管线，
        // 最后只报「没有实现 videoListParse」，真正的原因（网络/缺 getter）完全看不见。
        val hosterResult = runCatching { getHosterList(episode) }
        // 「基类没实现 hosterListParse」不是故障：老式扩展本来就不走这条管线，
        // 别拿它去盖住后面 videoListParse 的真实异常。
        val hosterError = hosterResult.exceptionOrNull()?.takeIf {
            !it.message.orEmpty().contains("没有实现 hosterListParse")
        }
        val hosters = hosterResult.getOrNull().orEmpty()
        if (hosters.isNotEmpty()) {
            val out = ArrayList<Video>()
            var videoError: Throwable? = null
            for (h in hosters) {
                runCatching { out += getVideoList(h) }
                    .onFailure { if (videoError == null) videoError = it }
            }
            if (out.isNotEmpty()) return out
            // 两级都失败时把内层异常带出去，界面/日志才有可判读的原因
            videoError?.let { throw IllegalStateException("hoster 取流失败：${it.message}", it) }
        }
        // ② 旧 ABI：直接按剧集地址请求 + 一参/两参解析
        // 只在「hoster 列表是空的」这一条失败路径上多打一次诊断，平时零额外流量。
        if (hosters.isEmpty()) {
            diagnoseEmptyHosters(episode, hosterError)
            // Jav Guru 改版后 hosterListParse 的选择器一条都不匹配（页面已换成
            // STREAM SB/VO/LU/DD/JK 新页签）。宿主在这里做一次只针对该站的兜底。
            val recovered = recoverJavGuru(episode)
            if (recovered.isNotEmpty()) return recovered
        }
        val response = client.newCall(videoListRequest(episode)).await()
        return response.use {
            try {
                videoListParse(it)
            } catch (e: UnsupportedOperationException) {
                // 兼容老版 Aniyomi（0.x）的钩子：`videoListParse(response, episode)`。
                // 这类扩展 override 的是两参版本，我们的一参基类会抛 UnsupportedOperationException，
                // 结果被上层吞成空列表 —— 现象就是"选集能列出来、点进去没有播放地址"。
                val legacy = legacyVideoListParse(it, episode)
                if (legacy != null) return@use legacy
                // hoster 阶段有过异常就报真因，别让「没实现 videoListParse」掩盖它
                hosterError?.let { throw IllegalStateException("hoster 列表失败：${it.message}", it) }
                if (hosters.isEmpty()) {
                    throw IllegalStateException(
                        "hoster 列表为空且没有实现 videoListParse（episode=${episode.url}）；" +
                            "通常是站点返回了拦截页或该集已下架",
                    )
                }
                throw e
            }
        }
    }

    // ── 托管方（hoster）管线：上游新 ABI ──────────────────────────────

    open suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        client.newCall(hosterListRequest(episode)).await().use { hosterListParse(it) }

    open fun hosterListRequest(episode: SEpisode): Request = GET(absoluteUrl(episode.url), headers)

    open fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 hosterListParse")

    /** 单个托管方 → 直链。扩展 override 的是 [videoListParse] 的两参版本。 */
    open suspend fun getVideoList(hoster: Hoster): List<Video> {
        if (hoster.videoUrl.isNullOrBlank() && hoster.hosterUrl.isNullOrBlank()) return emptyList()
        val response = client.newCall(videoListRequest(hoster)).await()
        return response.use { videoListParse(it, hoster) }
    }

    /**
     * 托管方页面请求。上游签名就是单参 `videoListRequest(hoster)`，
     * 扩展常 override 它来补 Referer / 走 POST —— 不能改成两参，否则 override 失效。
     */
    open fun videoListRequest(hoster: Hoster): Request {
        val url = hoster.videoUrl?.takeIf { it.isNotBlank() }
            ?: hoster.hosterUrl.orEmpty()
        return GET(absoluteUrl(url), headers)
    }

    open fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 videoListParse(response, hoster)")

    /**
     * Jav Guru 专用兜底：站点改版后，扩展的 `hosterListParse`
     * （选择器 `script:containsData(iframe_url)`）在剧集页里一条都找不到，
     * 于是 hoster 列表为空、宿主报「没有实现 videoListParse」。
     *
     * 做法：宿主自己把剧集页（以及它引用的新 CDN 脚本）里能找到的
     * `iframe_url` / `?r=` / m3u8 链接抽出来，再交给**扩展自己的**
     * `getVideoList(Hoster)` 去解——反编译确认它仍然实现了这个入口，
     * 只是上游不再能把 hoster 凑出来。
     *
     * 严格限定 `baseUrl` 含 jav.guru，且只在 hoster 为空时执行，
     * 其它源与已保存配置完全不受影响。
     */
    private suspend fun recoverJavGuru(episode: SEpisode): List<Video> {
        if (!baseUrl.contains("jav.guru", ignoreCase = true)) return emptyList()
        val page = runCatching {
            client.newCall(hosterListRequest(episode)).await().use { r ->
                if (r.isSuccessful) r.peekBody(600_000L).string() else ""
            }
        }.getOrDefault("")
        if (page.isBlank()) return emptyList()

        // ① 新版页面把每个源包成 base64：`"iframe_url":"aHR0cHM6Ly9qYXYuZ3VydS9zZWFyY2hv..."`。
        //    解出来是 https://jav.guru/searcho/?xd=<token>&bg=<poster>，
        //    一集共 5 个（对应页面上的 SB / VO / LU / DD / JK 五个页签）。
        //    上一版直接把这些 base64 当 URL 去请求，必然全失败，所以线路一直是空的。
        //    注意 JSON 里是 `"iframe_url":"aHR0..."` —— 键名后面**紧跟一个引号**，
        //    所以引号必须可选地吃掉；写成 `iframe_url\s*[:=]` 会一条都匹配不上
        //    （上一版兜底失效就是这个原因，日志里表现为「扫到 0 个候选」）。
        val jumps = Regex("""["']?iframe_url["']?\s*[:=]\s*["']([A-Za-z0-9+/=_-]{24,})["']""")
            .findAll(page)
            .mapNotNull { base64Text(it.groupValues[1]) }
            .filter { it.startsWith("http", true) }
            .distinct()
            .toList()

        // ② 跳转页本身只是 200 的混淆页，真正的地址由它现算：
        //        base + '?' + rtype + 'r=' + reverse(attr1 + attr2 + attr3)
        //    算出来再 302 到播放页（javclan / vidara / maxstream …）。
        //    所以这里要做两段：先复刻那段 JS 拿到 realSrc，再只取 302 的 Location。
        val playPages = jumps.mapNotNull { jump ->
            runCatching {
                val html = client.newCall(GET(jump, headers)).await().use { r ->
                    if (r.isSuccessful) r.peekBody(200_000L).string() else ""
                }
                val real = javGuruRealSrc(html) ?: return@runCatching null
                noRedirectClient.newCall(GET(real, headers)).await().use { r ->
                    r.header("Location")?.let { absoluteUrl(it) }
                }
            }.getOrNull()
        }.distinct()

        // ③ 老页面/少数源会直接给出 m3u8，优先用
        val direct = Regex("""https?://[^"'\s<>]+\.m3u8[^"'\s<>]*""")
            .findAll(page).map { it.value }.distinct().toList()
        if (direct.isNotEmpty()) {
            return direct.mapIndexed { i, u -> Video(u, "线路 ${i + 1}", u) }
        }

        // ④ 播放页先交给扩展自己的 getVideoList（它若认得该站点就直接出 m3u8）；
        //    解不出来就把播放页原样作为一条线路返回。
        //
        //    这一条很关键：播放页是网页而不是媒体文件，PlayerScreen 在
        //    「配了解析服务 + 地址不像媒体」时会走 parses[] 自动解析，仍然能播。
        //    以前返回空列表，用户看到的是「没有播放地址」，连解析的机会都没有。
        val out = ArrayList<Video>()
        for ((i, url) in playPages.withIndex()) {
            if (url.contains(".m3u8", true) || url.endsWith(".mp4", true)) {
                out += Video(url, "线路 ${i + 1}", url)
                continue
            }
            val h = Hoster(hosterUrl = url, hosterName = "线路 ${i + 1}").apply { videoUrl = url }
            val videos = runCatching { getVideoList(h) }.getOrDefault(emptyList())
            if (videos.isNotEmpty()) out += videos else out += Video(url, "线路 ${i + 1}", url)
        }
        if (out.isNotEmpty()) return out.distinctBy { it.url }

        // ⑤ 结构完全认不出时的最后兜底：全页扫 `?r=` 链接继续试
        val found = LinkedHashSet<String>()
        Regex("""(?i)(?:href|src|data-url)\s*=\s*["']([^"']*\?r=[^"']+)["']""")
            .findAll(page).forEach { found += absoluteUrl(it.groupValues[1]) }
        for (url in found) {
            val h = Hoster(hosterUrl = url, hosterName = "线路").apply { videoUrl = url }
            val videos = runCatching { getVideoList(h) }.getOrDefault(emptyList())
            if (videos.isNotEmpty()) return videos
        }
        android.util.Log.i(
            "Aniyomi",
            "Jav Guru 兜底：base64 跳转页 ${jumps.size} 个、播放页 ${playPages.size} 个，都没解出直链",
        )
        return emptyList()
    }

    /**
     * 新版 jav.guru 的 `iframe_url` 是 base64 编码的跳转页地址。
     *
     * 直接拿原文当 URL 请求会得到「不是合法地址」，这也是上一版兜底失效的原因。
     * 这里按 URL-safe 变体补齐 `-` `_` 与 padding，解出来不是 http(s) 就丢弃。
     */
    private fun base64Text(raw: String): String? = runCatching {
        val normalized = raw.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.startsWith("http", true) }

    /**
     * 复刻跳转页里的 `activate_real_stream()`。
     *
     * 页面上的写法（已确认）：
     *
     *     window.cfg = { cid: 'c1fb774', base: 'https://jav.guru/searcho/',
     *                    rtype: 'x', keys: ['data-ac2ed','data-a6c38','data-22fc7'] };
     *     var fullToken = p1 + p2 + p3;                     // 三个 data-* 属性拼起来
     *     var realSrc = base + '?' + rtype + 'r=' + fullToken.rev();   // 再整串反转
     *
     * 三个属性名和元素 id 每次请求都会重新随机，所以不能写死，必须现读。
     * 任何一个环节对不上就返回 null —— 宁可这条线路少一条，也别拼出一个坏地址。
     */
    private fun javGuruRealSrc(html: String): String? {
        if (html.isBlank()) return null
        fun pick(pattern: String): String? =
            Regex(pattern).find(html)?.groupValues?.getOrNull(1)

        val cid = pick("""cid\s*:\s*['"]([A-Za-z0-9_]+)['"]""") ?: return null
        val base = pick("""base\s*:\s*['"]([^'"]+)['"]""") ?: return null
        val rtype = pick("""rtype\s*:\s*['"]([^'"]*)['"]""").orEmpty()
        val keysRaw = pick("""keys\s*:\s*\[([^\]]*)\]""") ?: return null
        val keys = Regex("""['"]([^'"]+)['"]""").findAll(keysRaw)
            .map { it.groupValues[1] }.toList()
        if (keys.isEmpty()) return null

        val tag = Regex("""<[^>]*id=["']""" + Regex.escape(cid) + """["'][^>]*>""")
            .find(html)?.value ?: return null
        val parts = keys.mapNotNull { key ->
            Regex("""\b""" + Regex.escape(key) + """\s*=\s*["']([^"']*)["']""")
                .find(tag)?.groupValues?.getOrNull(1)
        }
        if (parts.size != keys.size || parts.any { it.isBlank() }) return null
        return base + "?" + rtype + "r=" + parts.joinToString("").reversed()
    }

    /** 只为拿 302 的 Location，不跟随跳转。 */
    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    /**
     * hoster 为空的现场诊断。
     *
     * 「hosterListParse 返回 0 条」在界面上只表现为一句「没有返回线路」，
     * 但实际可能是：Cloudflare 挑战页、需要登录、地区拦截、站点改版换了结构。
     * 这三个的处置方式完全不同，必须把响应现场记下来才判得了。
     * 只在失败路径调用，正常播放不会多一次请求。
     */
    private suspend fun diagnoseEmptyHosters(episode: SEpisode, hosterError: Throwable?) {
        runCatching {
            client.newCall(hosterListRequest(episode)).await().use { r ->
                // 8KB 太小：正常剧集页是 280KB 左右，日志里会显示成「len=8180」，
                // 看着像站点只回了半截页。改成 64KB 并额外打出 Content-Length 真值。
                val body = runCatching { r.peekBody(65_536L).string() }.getOrDefault("")
                val head = body.take(220).replace('\n', ' ').replace('\r', ' ')
                val challenge = listOf("just a moment", "cf-chl", "challenge-platform", "ddos-guard")
                    .firstOrNull { body.contains(it, ignoreCase = true) }
                com.aiotvlauncher.data.diag.LogFacade.w(
                    "Aniyomi",
                    "hoster 为空诊断 url=${r.request.url} code=${r.code} " +
                        "type=${r.header("Content-Type").orEmpty()} " +
                        "len=${r.header("Content-Length") ?: "chunked"} peek=${body.length} " +
                        "挑战页=${challenge ?: "无"} " +
                        "hosterListParse异常=${hosterError?.message ?: "无"} head=$head",
                )
            }
        }.onFailure {
            com.aiotvlauncher.data.diag.LogFacade.w("Aniyomi", "hoster 为空诊断请求也失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    /** 老 ABI：`videoListParse(response, episode)`；找不到/失败返回 null。 */
    private fun legacyVideoListParse(
        response: Response,
        episode: SEpisode,
    ): List<Video>? = runCatching {
        val m = javaClass.methods.firstOrNull {
            it.name == "videoListParse" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Response::class.java &&
                it.parameterTypes[1].isAssignableFrom(SEpisode::class.java)
        } ?: return@runCatching null
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (m.invoke(this, response, episode) as? List<Video>)
    }.getOrNull()

    open fun videoListRequest(episode: SEpisode): Request = GET(absoluteUrl(episode.url), headers)

    open fun videoListParse(response: Response): List<Video> =
        throw UnsupportedOperationException("${javaClass.simpleName} 没有实现 videoListParse")
}

/** OkHttp 的异步回调 → 协程。扩展都是 suspend 调用，这里必须真的挂起而不是阻塞线程。 */
internal suspend fun okhttp3.Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : okhttp3.Callback {
        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: okhttp3.Call, response: Response) {
            cont.resume(response)
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
