package com.aiotvlauncher.data.ext

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import com.aiotvlauncher.data.db.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * Aniyomi（`.apk` 扩展）→ 我们的 SourceProvider。
 *
 * 和 CloudStream 那套的差别：
 * - 扩展方法都是 suspend，需要自己造 Continuation；
 * - 数据模型是 `SAnime`/`SEpisode`/`Video`（我们提供的宿主类），所以不需要 JSON 猜测，
 *   直接反射读 getter 就行；
 * - 参数里要**构造** SAnime/SEpisode 传进去（扩展按 url 去请求详情）。
 */
class AnimeSourceProvider(private val handle: ExtensionLoader.Handle) : SourceProvider {

    override val key: String get() = "aniyomi:${handle.className}"
    override val label: String
        get() = handle.meta["Name"]?.takeIf { it.isNotBlank() } ?: handle.simpleName

    private val src get() = handle.instance ?: error("扩展没有实例化成功：${handle.note ?: "未知原因"}")

    /**
     * 剧集对象的原样缓存：`url → SEpisode`。
     *
     * 以前 `streams()` 会**新建**一个只有 url+name 的 SEpisode 传回去，把
     * `episode_number` / `scanlator` / `date_upload` 全丢了。有些扩展的
     * `getVideoList` 靠 `episode_number` 拼请求（例如按集数拼 `/ep/12`），
     * 拿到 0 就拼出站点首页 → 解析不到线路 → 界面就是"选集能列出、点进去没地址"。
     * 这里保留 expand() 拿到的原始对象，取流时优先用它。
     */
    private val episodeCache = java.util.concurrent.ConcurrentHashMap<String, SEpisode>()

    override suspend fun test(): Result<String> = runCatching {
        val name = str(src, "name") ?: label
        val page = runCatching { call("getAnimeList", fetchTypeFor("popular"), 1) }.getOrNull()
            ?: call("getPopularAnime", 1) ?: error("getPopularAnime 没有返回")
        val list = animes(page)
        "Aniyomi 扩展可用：$name（热门 ${list.size} 条）"
    }

    override suspend fun catalogs(): List<ProviderCatalog> = listOf(
        ProviderCatalog(
            id = "popular", name = "热门", kind = MediaKind.VIDEO, key = "$key:popular",
        ),
        ProviderCatalog(
            id = "latest", name = "最近更新", kind = MediaKind.VIDEO, key = "$key:latest",
        ),
        ProviderCatalog(
            id = "search", name = "搜索", type = "search", kind = MediaKind.VIDEO,
            key = "$key:search",
        ),
    )

    /** 目录 id → 新 ABI 的抓取类型。 */
    private fun fetchTypeFor(catalogId: String) = when (catalogId) {
        "latest" -> eu.kanade.tachiyomi.animesource.model.FetchType.Latest
        "search" -> eu.kanade.tachiyomi.animesource.model.FetchType.Search
        else -> eu.kanade.tachiyomi.animesource.model.FetchType.Popular
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        // 这里**不吞异常**：失败原因（比如 Jellyfin 的"Select library in the extension
        // settings."）要显示给用户，静默返回空列表只会让人以为"没内容"。
        val result = try {
            // 搜索必须优先走带 query 参数的 getSearchAnime；
            // 以前先调了不带 query 的 getAnimeList(FetchType.Search, page)，导致搜索完全忽略关键词。
            if (catalog.id == "search" || !query.isNullOrBlank()) {
                call("getSearchAnime", page, query.orEmpty(), AnimeFilterList())
            } else {
                // 新 ABI 优先：movy 这类扩展只实现 getAnimeList(FetchType, page)，
                // 直接调 getPopularAnime 会落进基类默认实现并抛「没有实现 popularAnimeParse」。
                val viaNew = runCatching { call("getAnimeList", fetchTypeFor(catalog.id), page) }
                when {
                    viaNew.isSuccess && viaNew.getOrNull() != null -> viaNew.getOrNull()
                    catalog.id == "latest" -> call("getLatestUpdates", page)
                    else -> call("getPopularAnime", page)
                }
            }
        } catch (t: Throwable) {
            // 协程取消不是错误。
            //
            // 切源/切页时 LaunchedEffect 会取消上一次请求，withContext(Dispatchers.IO)
            // 随即抛 CancellationException（消息形如 "The coroutine scope left the composition"）。
            // 以前这里把它包成 IllegalStateException 抛给界面 —— 于是每进一个新的扩展源，
            // 顶部都会挂着一条「MissAV 列表请求失败：○ The coroutine scope left the composition」，
            // 同时列表与海报一起空白，看起来就像"这个源坏了"。
            if (t is kotlinx.coroutines.CancellationException) throw t
            // 5.7.19：把根因打进日志。以前只在界面上抛一句包装后的话，
            // logcat 里什么都没有，遇到「HTTP 200 但扩展解析抛异常」就完全没法区分
            // 是站点改版、Cloudflare 拦截页，还是宿主 ABI 调错了 —— 只能靠猜。
            com.aiotvlauncher.data.diag.DiagLog.error(
                "aniyomi", "$label 列表请求失败：${t.javaClass.simpleName} ${t.message.orEmpty().take(120)}",
            )
            Log.w(
                "Aniyomi",
                "${label} 列表请求失败：root=${t.javaClass.name} msg=${t.message}",
                t,
            )
            // 扩展的列表接口失败几乎都是网络层（站点被墙 / 需要代理 / 走了 Cloudflare）。
            // 直接把 "ConnectException" 抛给界面，用户只会以为"这个源坏了"。
            throw IllegalStateException("${label} 列表请求失败${networkHint(t)}", t)
        } ?: return emptyList()
        val list = animes(result)
        // 空列表是最难查的：扩展不抛异常、宿主也不知道它拿到了什么。
        // 至少把「哪个源、哪个分类、第几页、多少条」记下来，配合 ExtHttp 的请求日志定位。
        Log.i(
            "Aniyomi",
            "${label}/${catalog.id} page=$page base=${str(src, "baseUrl")} -> ${list.size} 条",
        )
        val mapped = list.map { a ->
            ProviderEntry(
                id = str(a, "url").orEmpty(),
                title = str(a, "title").orEmpty(),
                // 海报必须是**绝对地址**：不少扩展（jav guru / missav 这类）在
                // `animeDetailsParse` 里存的是 `/uploads/cover.jpg` 这种相对路径，
                // 上游 Aniyomi 由界面拼 baseUrl；我们直接把相对路径塞给 Coil，
                // 它既不会拼域名也没有 base 可用 —— 现象就是「有片名、海报一片黑」。
                poster = absolute(str(a, "thumbnail_url")),
                desc = str(a, "description"),
                author = str(a, "author") ?: str(a, "artist"),
                type = "series",
                extra = str(a, "genre"),
            )
        }.filter { it.id.isNotBlank() }
        val site = str(src, "baseUrl")
        return enrichPosters(mapped).onEach {
            // 登记封面图床属于哪个站点：图床防盗链只认主站 Referer，
            // 同源派生会被 403（MissAV 的 fourhoi.com 实测如此）。
            com.aiotvlauncher.data.net.PosterReferer.remember(it.poster, site)
        }
    }

    /**
     * 给缺封面的条目补一次详情页。
     *
     * 为什么需要：Aniyomi 的**列表**接口（popular / search / latest）里，
     * 扩展通常只填 `title` + `url` —— 上游客户端点进详情页才拿封面
     * （`animeDetailsParse` 里才有 `thumbnail_url`）。
     * 我们直接把列表当海报墙渲染，于是 jav guru / missav 这类源的列表
     * 全是"有片名、海报一片黑"（用户实测就是这样）。
     *
     * 代价控制：
     * - 只补**前 [POSTER_ENRICH_MAX] 条**且没有封面的；
     * - 并发 [POSTER_ENRICH_CONCURRENCY]，整体最多等 [POSTER_ENRICH_TIMEOUT_MS]；
     * - 任何一条失败都保持原样，绝不让首页因为补封面而失败或长时间转圈。
     */
    private suspend fun enrichPosters(items: List<ProviderEntry>): List<ProviderEntry> {
        val missing = items.withIndex()
            .filter { it.value.poster.isNullOrBlank() }
            .take(POSTER_ENRICH_MAX)
        if (missing.isEmpty()) return items
        val fixed = java.util.concurrent.ConcurrentHashMap<Int, String>()
        try {
            withTimeoutOrNull(POSTER_ENRICH_TIMEOUT_MS) {
                coroutineScope {
                    val gate = Semaphore(POSTER_ENRICH_CONCURRENCY)
                    missing.map { (index, entry) ->
                        async(Dispatchers.IO) {
                            gate.withPermit {
                                val anime = SAnime.create().apply {
                                    url = entry.id
                                    title = entry.title
                                }
                                val detail = runCatching { call("getAnimeDetails", anime) }
                                    .getOrNull() as? SAnime
                                if (detail != null) {
                                    absolute(str(detail, "thumbnail_url"))?.let { fixed[index] = it }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w("Aniyomi", "${label} 补封面失败：${e.message}")
        }
        if (fixed.isEmpty()) return items
        Log.i("Aniyomi", "${label} 补到 ${fixed.size} 张封面")
        return items.mapIndexed { index, entry ->
            fixed[index]?.let { entry.copy(poster = it) } ?: entry
        }
    }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        val anime = SAnime.create().apply {
            url = entry.id
            title = entry.title
        }
        val details = (runCatching { call("getAnimeDetails", anime) }.onFailure {
            Log.w("Aniyomi", "getAnimeDetails 失败", it)
        }.getOrNull() as? SAnime) ?: anime
        // 扩展的 `animeDetailsParse` 通常 `SAnime.create().apply { title = … }`，
        // **不写 url**（上游宿主会用数据库里那条记录把 url 补回去）。
        // 我们这里没有数据库那一步，不补的话下一步 getEpisodeList 拿到空 url，
        // 拼出来的请求就是站点根路径，解析必然 0 集（泥视频实测）。
        if (details.url.isBlank()) details.url = anime.url
        val episodes = (runCatching { call("getEpisodeList", details) }.onFailure {
            Log.w("Aniyomi", "getEpisodeList 失败", it)
        }.getOrNull() as? List<*>)?.filterIsInstance<SEpisode>() ?: return emptyList()
        Log.i("Aniyomi", "${label} ${entry.title} 详情 ok，剧集 ${episodes.size} 集")
        if (episodes.isEmpty()) return emptyList()
        // 记住原始对象（含 episode_number / scanlator），取流时原样传回扩展
        episodes.forEach { ep -> if (ep.url.isNotBlank()) episodeCache[ep.url] = ep }
        return episodes.mapIndexed { index, ep ->
            ProviderEntry(
                id = ep.url,
                title = ep.name.ifBlank { "第 ${index + 1} 集" },
                subtitle = ep.scanlator,
                poster = entry.poster,
                isEpisode = true,
                type = "episode",
                // 没 url 的剧集直接标出来：这种点进去必然取不到流，
                // 与其让用户以为是"网络问题"，不如在列表里就显示"无地址"
                desc = if (ep.url.isBlank()) "这一集没有播放地址（扩展没给 url）" else null,
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        if (entry.id.isBlank()) {
            throw IllegalStateException("这一集没有播放地址：扩展在剧集列表里没给 url")
        }
        // 优先用 expand() 缓存的原始 SEpisode（字段最全）
        val ep = episodeCache[entry.id] ?: SEpisode.create().apply {
            url = entry.id
            name = entry.title
        }
        // 缓存命中也可能缺字段（扩展自己 new 的对象），补上已知值
        if (ep.url.isBlank()) ep.url = entry.id
        if (ep.name.isBlank()) ep.name = entry.title

        val videoCall = runCatching { call("getVideoList", ep) }
        var videoFailure = videoCall.exceptionOrNull()
        var list = videoCall.getOrNull()
            ?.let { (it as? List<*>)?.toList().orEmpty() }
            .orEmpty()
        // 新版 Aniyomi Hoster ABI（MissAV / JavGG 等不再重写 getVideoList(SEpisode)，改为 getHosterList -> videoList/getVideoList(Hoster)）
        if (list.isEmpty()) {
            val hosterCall = runCatching { call("getHosterList", ep) }
            val hosters = hosterCall.getOrNull()
                ?.let { (it as? List<*>)?.toList().orEmpty() }
                .orEmpty()
            if (hosters.isNotEmpty()) {
                val collected = ArrayList<Any>()
                for (h in hosters) {
                    if (h == null) continue
                    val directVideos = (h as? eu.kanade.tachiyomi.animesource.model.Hoster)?.videoList
                        ?: (field(h, "videoList") as? List<*>)
                    if (!directVideos.isNullOrEmpty()) {
                        directVideos.filterNotNull().forEach { collected += it }
                    } else {
                        val hvCall = runCatching { call("getVideoList", h) }
                        val hv = hvCall.getOrNull()?.let { (it as? List<*>)?.filterNotNull().orEmpty() }.orEmpty()
                        if (hv.isNotEmpty()) {
                            collected.addAll(hv)
                        } else {
                            hvCall.exceptionOrNull()?.let { err ->
                                Log.w("Aniyomi", "$label getVideoList(Hoster) 失败：${err.message}")
                            }
                        }
                    }
                }
                if (collected.isNotEmpty()) {
                    list = collected
                    videoFailure = null
                }
            } else if (hosterCall.exceptionOrNull() != null && videoFailure == null) {
                videoFailure = hosterCall.exceptionOrNull()
            }
        }
        videoFailure?.let { Log.w("Aniyomi", "${label} getVideoList 失败：${it.message}", it) }
        Log.i(
            "Aniyomi",
            "${label} getVideoList(url=${entry.id}) -> ${list.size} 条" +
                (videoFailure?.let { "，异常 ${it.javaClass.simpleName}" } ?: ""),
        )
        if (list.isEmpty()) {
            // 以前这里给的是"宿主 API 版本不一致"的**猜测**，而真机上真正的原因
            // 大多是「站点要登录 / Cloudflare 拦了请求 / 该集已下架 / 扩展抛了别的异常」。
            // 把异常原文带出去，界面和日志里才能看到到底是哪一种：
            //   - UnsupportedOperationException: … 没有实现 videoListParse  → 扩展 ABI 不匹配（真·宿主问题）
            //   - IOException / SSLException                               → 网络不通
            //   - 其它 IllegalStateException / NPE                          → 扩展自己的解析逻辑
            val cause = videoFailure?.let {
                val root = generateSequence(it) { e -> e.cause?.takeIf { c -> c !== e } }.last()
                "${root.javaClass.simpleName}: ${root.message.orEmpty().take(160)}"
            }
            throw IllegalStateException(
                buildString {
                    append("扩展没有返回线路：$label 的 getVideoList 返回空")
                    if (cause != null) append("（$cause）")
                    append("。")
                    append(
                        when {
                            cause == null ->
                                "请求可能被站点拦截（Cloudflare / 需要登录），或这一集已下架。"
                            cause.contains("UnsupportedOperation") ->
                                "该扩展走的是另一套 ABI（没实现 videoListParse），宿主暂不支持它的取流方式。"
                            cause.contains("IOException") || cause.contains("SSL") ||
                                cause.contains("timeout", true) ->
                                "站点连不上：可在设置里填代理，或换一条线路。"
                            else -> "这是扩展自己的解析错误，完整堆栈见 logcat 的 Aniyomi 标签。"
                        },
                    )
                },
            )
        }
        val sourceHeaders = extractHeadersMap(field(src, "headers") as? okhttp3.Headers)
        val streams = list.mapNotNull { v ->
            // 新 ABI 的扩展把直链放在 videoUrl、把 url 留作页面地址（或反过来）。
            // 宿主 Video 已经在构造时把两者合并，但扩展自己继承的子类可能只填一个，
            // 所以这里两个字段都试一遍，别再出现「有线路对象却没有可播地址」。
            val url = (str(v, "url") ?: str(v, "videoUrl"))
                ?.let { absolute(it) } ?: return@mapNotNull null
            if (url.isBlank()) return@mapNotNull null
            val videoHeaders = extractHeadersMap(field(v, "headers") as? okhttp3.Headers)
            // 对齐上游 Aniyomi 播放器：
            // 1) 保留原始头大小写（不用 toMultimap，避免把 Referer/User-Agent 全变小写）；
            // 2) 线路未单独带 headers 时继承扩展自身的 source.headers（含防盗链 Referer / UA）；
            // 3) 线路带了自定义 headers 但没带 User-Agent 时补齐浏览器 UA，防止 ExoPlayer 默认 UA 触发 403。
            val mergedHeaders = LinkedHashMap<String, String>()
            if (videoHeaders.isEmpty()) {
                mergedHeaders.putAll(sourceHeaders)
            } else {
                mergedHeaders.putAll(videoHeaders)
                if (mergedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                    val ua = sourceHeaders.entries
                        .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                        ?: eu.kanade.tachiyomi.network.NetworkHelper.defaultUserAgent()
                    mergedHeaders["User-Agent"] = ua
                }
            }
            if (mergedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                mergedHeaders["User-Agent"] = eu.kanade.tachiyomi.network.NetworkHelper.defaultUserAgent()
            }
            ProviderStream(
                name = str(v, "quality") ?: "线路",
                url = url,
                tag = when {
                    url.contains(".m3u8", true) -> "HLS"
                    url.contains(".mp4", true) -> "MP4"
                    // 网页播放页（jav.guru 的 embed 地址、采集站的网页线路）也能播，
                    // 但要先过解析服务（parses[]）。标成「直链」会让用户以为点了就有画面，
                    // 失败后也无从判断是线路坏了还是没配解析。
                    com.aiotvlauncher.data.tvbox.runtime.PlayHeaderResolver
                        .looksLikeWebPage(url) -> "网页"
                    else -> "直链"
                },
                headers = mergedHeaders,
                note = "Aniyomi · ${label}",
            )
        }.distinctBy { it.url }
        streams.take(6).forEachIndexed { idx, s ->
            val host = runCatching { java.net.URI(s.url).host }.getOrNull().orEmpty()
            Log.i("Aniyomi", "${label} stream[$idx] ${s.name} host=$host hdrs=${s.headers.keys}")
        }
        return streams
    }

    private fun extractHeadersMap(headers: okhttp3.Headers?): Map<String, String> {
        if (headers == null || headers.size == 0) return emptyMap()
        val out = LinkedHashMap<String, String>(headers.size)
        for (i in 0 until headers.size) {
            val k = headers.name(i).trim()
            val v = headers.value(i).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
        return out
    }

    // ── 反射 ────────────────────────────────────────────────────────────

    private fun animes(page: Any?): List<Any?> =
        (field(page, "animes") as? List<*>)?.toList().orEmpty()

    /**
     * 调扩展的 `suspend fun name(args…)`（字节码多一个 Continuation 参数）。
     * 失败**向上抛**：界面要显示"Select library in the extension settings."这类原因，
     * 静默返回空列表只会让人以为源里没内容。
     *
     * **必须在 IO 线程上调用**：不少扩展在 suspend 函数的前半段直接
     * `client.newCall(req).execute()`（同步阻塞），上游 Aniyomi 也是在
     * Dispatchers.IO 里跑的。放在主线程会立刻 `NetworkOnMainThreadException`
     * （泥视频实测就是这个），而且这个异常被包装成 `null` 消息，极难辨认。
     */
    private suspend fun call(name: String, vararg args: Any?): Any? = withContext(Dispatchers.IO) {
        val candidates = src.javaClass.methods.filter { it.name == name && !it.isBridge }
        if (candidates.isEmpty()) error("扩展没有 $name 方法")
        // 同名方法可能有多个重载（典型：AnimeHttpSource 既有 getVideoList(SEpisode)
        // 也有 getVideoList(Hoster)）。以前裸取 firstOrNull，顺序不固定，
        // 一旦挑中 Hoster 那个版本，把 SEpisode 当 Hoster 传进去就是
        // IllegalArgumentException: argument type mismatch —— 表现成「取流失败」。
        // 这里按业务参数类型挑选（末尾的 Continuation 是 suspend 编译产物，不计入）。
        val m = candidates.firstOrNull { m ->
            val pts = m.parameterTypes
            val n = if (pts.isNotEmpty() && Continuation::class.java.isAssignableFrom(pts.last())) {
                pts.size - 1
            } else {
                pts.size
            }
            n == args.size && args.indices.all { i ->
                val a = args[i]
                a == null ||
                    pts[i].isAssignableFrom(a.javaClass) ||
                    (pts[i].isPrimitive && boxed(pts[i]) == a.javaClass)
            }
        } ?: candidates.firstOrNull()!!
        val isSuspend = m.parameterTypes.isNotEmpty() &&
            Continuation::class.java.isAssignableFrom(m.parameterTypes.last())
        if (!isSuspend) {
            m.isAccessible = true
            return@withContext try {
                m.invoke(src, *args)
            } catch (t: Throwable) {
                throw (t.cause ?: t)
            }
        }
        suspendCoroutine<Any?> { cont ->
            val cb = object : Continuation<Any?> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Any?>) {
                    result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
                }
            }
            val returned = try {
                m.isAccessible = true
                m.invoke(src, *args, cb)
            } catch (t: Throwable) {
                // 反射调用失败：把 cause 透出去（InvocationTargetException 会包一层）
                cont.resumeWithException(t.cause ?: t)
                return@suspendCoroutine
            }
            if (returned !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) cont.resume(returned)
        }
    }

    /** 反射匹配参数时，基本类型参数需要和包装类比较（`long` vs `Long`）。 */
    private fun boxed(c: Class<*>): Class<*> = when (c) {
        java.lang.Boolean::class.javaPrimitiveType -> java.lang.Boolean::class.java
        java.lang.Byte::class.javaPrimitiveType -> java.lang.Byte::class.java
        java.lang.Character::class.javaPrimitiveType -> java.lang.Character::class.java
        java.lang.Short::class.javaPrimitiveType -> java.lang.Short::class.java
        java.lang.Integer::class.javaPrimitiveType -> java.lang.Integer::class.java
        java.lang.Long::class.javaPrimitiveType -> java.lang.Long::class.java
        java.lang.Float::class.javaPrimitiveType -> java.lang.Float::class.java
        java.lang.Double::class.javaPrimitiveType -> java.lang.Double::class.java
        else -> c
    }

    /**
     * 把网络类异常翻译成「下一步该做什么」。
     *
     * 实测（N1，无代理）：missav / javguru / jable / javgg 四个扩展的搜索
     * 全是 `ConnectException` 或 `SocketTimeoutException` —— 扩展本身、ABI 适配、
     * 海报补全逻辑都没问题，是这些域名在当前网络不可达。而海报和播放地址
     * **都来自同一条 HTTP 链路**，所以两者会一起消失，看起来就像"扩展坏了"。
     */
    private fun networkHint(t: Throwable): String {
        val root = generateSequence(t) { e -> e.cause?.takeIf { c -> c !== e } }.last()
        val msg = root.message.orEmpty()
        return when {
            root is java.net.ConnectException || msg.contains("ConnectException") ->
                "：连不上站点（ConnectException）。这类站点在直连网络下通常不可达，" +
                    "请到「源设置 → 代理」填一个可用代理后重试 —— 扩展请求会走同一个代理。"
            root is java.net.SocketTimeoutException || msg.contains("timeout", true) ->
                "：请求超时。站点慢或被拦截，配好代理后重试。"
            root is java.net.UnknownHostException ->
                "：域名解析失败（DNS 被污染或站点已停用）。"
            root is javax.net.ssl.SSLException ->
                "：TLS 握手失败（证书异常或中间设备拦截）。"
            else -> "：${root.javaClass.simpleName} ${msg.take(120)}"
        }
    }

    /**
     * 把扩展给的相对地址补成绝对地址。
     *
     * 扩展里存 `/uploads/x.jpg`、`//cdn.x/x.jpg` 是常态（上游宿主拼 baseUrl）。
     * 我们这边没有那一步，不补的话海报就加载不出来（jav guru / missav 实测）。
     * 也用于剧集/详情之外的 url 兜底：已经是绝对地址的原样返回。
     */
    private fun absolute(raw: String?): String? {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty()) return null
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) return u
        if (u.startsWith("//")) return "https:$u"
        if (u.startsWith("data:", true)) return u
        val base = str(src, "baseUrl").orEmpty()
        if (base.isEmpty()) return u
        return base.trimEnd('/') + "/" + u.trimStart('/')
    }

    private fun str(any: Any?, name: String): String? = when (val v = field(any, name)) {
        null -> null
        is String -> v.takeIf { it.isNotBlank() }
        else -> v.toString().takeIf { it.isNotBlank() }
    }

    private fun field(any: Any?, name: String): Any? {
        if (any == null) return null
        val cls = any.javaClass
        val getter = "get" + name.replaceFirstChar { it.uppercase() }
        runCatching { cls.getMethod(getter).invoke(any) }.getOrNull()?.let { return it }
        return runCatching { cls.getField(name).apply { isAccessible = true }.get(any) }.getOrNull()
    }
}

/**
 * 补封面的上限。
 *
 * 列表一页通常 20–40 条，每条补一次详情就是一次 HTTP 请求：
 * 全补会把首屏拖到十几秒，所以只补最前面的这些，并且并发受控、总时长封顶。
 */
private const val POSTER_ENRICH_MAX = 18
private const val POSTER_ENRICH_CONCURRENCY = 4
private const val POSTER_ENRICH_TIMEOUT_MS = 6_000L
