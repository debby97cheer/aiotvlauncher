package com.aiotvlauncher.data.ext

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.ProviderSubtitle
import com.aiotvlauncher.data.providers.SourceProvider
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * 把 CloudStream 扩展（.cs3）接到现有的 SourceProvider 上。
 *
 * 扩展侧只有四个方法有用：`search(query)`、`load(url)`、`loadLinks(data, …)`、`getMainPage()`，
 * 而且都是 **suspend**（编译后带 Continuation 参数），所以不能直接反射 invoke ——
 * 这里用 [invokeSuspend] 手工驱动协程：调一次，若返回 COROUTINE_SUSPENDED 就等它 resume。
 *
 * 字段读取一律走 Kotlin 生成的 getter（`getUrl()` / `getData()`…），再退回同名 public 字段，
 * 这样不依赖扩展的具体实现（有的扩展自定义了 SearchResponse 子类）。
 */
class CloudStreamProvider(private val handle: ExtensionLoader.Handle) : SourceProvider {

    override val key: String get() = "cloudstream:${handle.className}"
    override val label: String
        get() = handle.meta["Name"]?.takeIf { it.isNotBlank() }
            ?: handle.simpleName

    private val mainApi get() = handle.instance
        ?: error("扩展没有实例化成功：${handle.note ?: "未知原因"}")

    override suspend fun test(): Result<String> = runCatching {
        val api = mainApi
        val name = handle.meta["Name"] ?: str(api, "name") ?: handle.simpleName
        val mainCats = mainPageCatalogs(api)
        if (mainCats.isNotEmpty()) {
            val first = mainPageOn(api, mainCats.first(), 1)
            if (first.isNotEmpty()) {
                return@runCatching "CloudStream 扩展可用：$name（首页「${mainCats.first().name}」${first.size} 条）"
            }
        }
        val results = searchOn(api, "test")
        "CloudStream 扩展可用：$name" + if (results.isEmpty()) "（搜索无结果，属正常）" else "（搜索返回 ${results.size} 条）"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val api = mainApi
        val mainCats = mainPageCatalogs(api)
        val searchCat = ProviderCatalog(
            id = "search",
            name = if (mainCats.isEmpty()) "全部" else "搜索",
            type = "search",
            searchable = true,
            kind = com.aiotvlauncher.data.db.MediaKind.VIDEO,
            key = "$key:search",
        )
        return mainCats + searchCat
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        val api = mainApi
        Log.i("CloudStream", "entries(cat=${catalog.name}, page=$page, query=$query) provider=$label")
        val raw = when {
            !query.isNullOrBlank() -> searchOn(api, query)
            catalog.type == "mainpage" -> mainPageOn(api, catalog, page)
            else -> emptyList()
        }
        return raw.mapNotNull { r -> mapSearchResponse(r) }
    }

    private fun mainPageCatalogs(api: Any): List<ProviderCatalog> {
        if (findGetMainPage(api) == null) return emptyList()
        val raw = field(api, "mainPage") as? List<*> ?: return emptyList()
        return raw.mapIndexedNotNull { idx, item ->
            val data = str(item, "data") ?: str(item, "url") ?: return@mapIndexedNotNull null
            if (data == "NONE") return@mapIndexedNotNull null
            val name = str(item, "name")?.takeIf { it.isNotBlank() } ?: "推荐 ${idx + 1}"
            ProviderCatalog(
                id = data,
                name = name,
                type = "mainpage",
                searchable = true,
                kind = com.aiotvlauncher.data.db.MediaKind.VIDEO,
                key = "$key:mp:$idx:$name",
            )
        }
    }

    private suspend fun mainPageOn(api: Any, catalog: ProviderCatalog, page: Int): List<Any?> = runCatching {
        val method = findGetMainPage(api) ?: return@runCatching emptyList()
        val req = com.lagradost.cloudstream3.MainPageRequest(
            name = catalog.name,
            data = catalog.id,
            horizontalImages = false,
        )
        val resp = invokeSuspend(api, method, page, req) ?: return@runCatching emptyList()
        val groups = field(resp, "items") as? List<*> ?: return@runCatching emptyList()
        groups.flatMap { g -> (field(g, "list") as? List<*>).orEmpty() }
    }.onFailure {
        if (it is kotlinx.coroutines.CancellationException) throw it
        Log.w("CloudStream", "getMainPage(${catalog.name}, p=$page) 失败", it)
    }.getOrDefault(emptyList())

    private fun mapSearchResponse(r: Any?): ProviderEntry? {
        val id = str(r, "url") ?: return null
        val title = str(r, "name") ?: return null
        return ProviderEntry(
            id = id,
            title = title,
            poster = str(r, "posterUrl"),
            year = str(r, "year"),
            type = if (str(r, "type").orEmpty().contains("Tv", true) ||
                str(r, "type").orEmpty().contains("Anime", true)
            ) "series" else "movie",
            extra = id,
        )
    }

    /** 剧集类型：load() 一次，把 episodes 摊成条目。 */
    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        val loaded = loadOf(mainApi, entry.id) ?: return emptyList()
        // 动漫站返回的是 AnimeLoadResponse，episodes 是 Map<DubStatus, List<Episode>>
        // （字幕版 / 配音版分组）；真人剧是 List<Episode>。两种都要认，
        // 只按 List 取会把"集数明明有、界面却是 0 集"做成一个假 bug。
        val episodes = when (val raw = field(loaded, "episodes")) {
            is List<*> -> raw
            is Map<*, *> -> raw.values.filterIsInstance<List<*>>().flatten()
            else -> emptyList<Any?>()
        }
        if (episodes.isEmpty()) return emptyList()
        return episodes.mapNotNull { ep ->
            val data = str(ep, "data") ?: return@mapNotNull null
            ProviderEntry(
                id = data,
                title = str(ep, "name") ?: "第 ${str(ep, "episode") ?: "?"} 集",
                isEpisode = true,
                extra = data,
                type = "episode",
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> = runCatching {
        val api = mainApi
        val links = ArrayList<Any?>()
        val subs = ArrayList<Any?>()
        // 电影要的是 load(url).dataUrl，剧集要的是 episode.data —— 不能一律用搜索到的 url
        val target = if (entry.isEpisode) {
            entry.id
        } else {
            (field(loadOf(api, entry.id), "dataUrl") as? String)?.takeIf { it.isNotBlank() } ?: entry.id
        }
        // suspend 方法在字节码里多一个 Continuation 参数：loadLinks 是 5 个（4 个业务参数 + 续体）。
        // 必须排除 MainAPI 的默认实现（它只有 NotImplementedError），否则每个扩展都在取流时抛异常。
        val method = isOwn(
            api,
            api.javaClass.methods.firstOrNull {
                !it.isBridge && it.name == "loadLinks" && it.parameterTypes.size in 4..5
            },
        ) ?: run {
            Log.w("CloudStream", "扩展没有 loadLinks 方法")
            return@runCatching emptyList()
        }
        Log.i("CloudStream", "loadLinks(target=$target)")
        val ok = invokeSuspend(api, method, target, false, { s: Any? -> subs += s }, { l: Any? -> links += l })
        Log.i("CloudStream", "loadLinks -> 返回 $ok，线路 ${links.size} 条，字幕 ${subs.size} 条")

        // 兜底：有些扩展把可播地址放在 load(url).videos 里（不走 loadLinks 回调），
        // 或者只在 isCasting=true 时才回调。两条都试一次，避免"选集能列出、点进去空白"。
        if (links.isEmpty()) {
            val loaded = loadOf(api, target)
            (field(loaded, "videos") as? List<*>)?.let { links.addAll(it) }
            if (links.isEmpty()) {
                Log.i("CloudStream", "loadLinks 无回调，重试 isCasting=true")
                invokeSuspend(api, method, target, true, { s: Any? -> subs += s }, { l: Any? -> links += l })
                if (links.isEmpty()) {
                    (field(loadOf(api, target), "videos") as? List<*>)?.let { links.addAll(it) }
                }
            }
        }

        links.mapNotNull { link ->
            val url = str(link, "url") ?: return@mapNotNull null
            val name = str(link, "name") ?: "线路"
            val hdrs = LinkedHashMap<String, String>()
            (field(link, "headers") as? Map<*, *>)?.forEach { (k, v) ->
                if (k != null && v != null) hdrs[k.toString()] = v.toString()
            }
            val ref = str(link, "referer")
            if (!ref.isNullOrBlank() && hdrs.keys.none { it.equals("Referer", ignoreCase = true) }) {
                hdrs["Referer"] = ref
            }
            ProviderStream(
                name = name,
                url = url,
                tag = when {
                    url.contains(".m3u8", true) -> "HLS"
                    else -> "直链"
                },
                headers = hdrs,
                subtitles = subs.mapNotNull { s ->
                    val u = str(s, "url") ?: return@mapNotNull null
                    ProviderSubtitle(label = str(s, "lang") ?: "字幕", url = u)
                },
            )
        }.distinctBy { it.url }.ifEmpty {
            // 仍然空：把原因说清楚，别再让界面只显示"没有返回播放地址"。
            // 5.6.2 起宿主 ABI 已按 13 个扩展的字节码全量对齐，不能再提示"宿主版本旧"——
            // 现在剩下的几乎都是站点反爬（Cloudflare / WebView 拦截）、源失效或网络不通。
            throw IllegalStateException(
                "扩展没有回调任何线路（${label}）：loadLinks 返回 $ok。" +
                    "多为站点反爬或源失效，详情看 logcat 的 CloudStream / CloudStreamExt / NiceHttp。",
            )
        }
    }.onFailure { Log.w("CloudStream", "取流失败", it) }.getOrElse { throw it }

    // ── 反射工具 ──────────────────────────────────────────────

    private suspend fun searchOn(api: Any, query: String): List<Any?> = runCatching {
        // 反射找方法有两个坑，都会造成「搜索秒回 0 条、一个请求都没发」：
        //   1. `MainAPI` 自带 `search(query, page)` 默认实现，所以 3 参数版本**永远找得到**，
        //      但那是宿主的空壳，不是扩展的逻辑；
        //   2. 反过来只看 1 参数版本，又会漏掉真正 override 了分页版的扩展。
        // 所以两个版本都找，但必须要求 `declaringClass` 不是 MainAPI —— 只有扩展自己声明的才算数。
        val paged = findPagedSearch(api)
        val single = findSingleSearch(api)
        val raw: Any? = when {
            paged != null -> invokeSuspend(api, paged, query, 1)
            single != null -> invokeSuspend(api, single, query)
            else -> {
                Log.w("CloudStream", "$label 没有 override search，跳过")
                return@runCatching emptyList()
            }
        }
        val out = when (raw) {
            is List<*> -> raw.toList()
            null -> emptyList()
            else -> (field(raw, "items") as? List<*>)?.toList().orEmpty()
        }
        Log.i("CloudStream", "search($query) -> ${out.size} 条（${paged?.let { "分页版" } ?: "单页版"}）")
        out
    }.onFailure { Log.w("CloudStream", "搜索失败 q=$query", it) }.getOrDefault(emptyList())

    /** 扩展**自己声明**的方法才算 override；宿主默认实现不算。 */
    private fun isOwn(api: Any, m: java.lang.reflect.Method?): java.lang.reflect.Method? =
        m?.takeIf { it.declaringClass != com.lagradost.cloudstream3.MainAPI::class.java }

    /** getMainPage(page: Int, request: MainPageRequest) —— 编译后 (int, MainPageRequest, Continuation)。 */
    private fun findGetMainPage(api: Any): java.lang.reflect.Method? = isOwn(
        api,
        api.javaClass.methods.firstOrNull { m ->
            !m.isBridge && m.name == "getMainPage" && m.parameterTypes.size == 3 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType
        },
    )

    /** search(query: String, page: Int) —— 编译后 (String, int, Continuation)。 */
    private fun findPagedSearch(api: Any): java.lang.reflect.Method? = isOwn(
        api,
        api.javaClass.methods.firstOrNull { m ->
            !m.isBridge && m.name == "search" && m.parameterTypes.size == 3 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType
        },
    )

    /** search(query: String) —— 编译后 (String, Continuation)。 */
    private fun findSingleSearch(api: Any): java.lang.reflect.Method? = isOwn(
        api,
        api.javaClass.methods.firstOrNull { m ->
            !m.isBridge && m.name == "search" && m.parameterTypes.size == 2 &&
                m.parameterTypes[0] == String::class.java
        },
    )

    private suspend fun loadOf(api: Any, url: String): Any? = runCatching {
        // 同样要排除宿主默认实现：MainAPI.load 就是个 NotImplementedError 桩。
        val m = isOwn(api, findSuspend(api, "load")) ?: return@runCatching null
        invokeSuspend(api, m, url)
    }.onFailure { Log.w("CloudStream", "load 失败 $url", it) }.getOrNull()


    /**
     * 找挂起方法：`search(String)` 编译后是 `search(String, Continuation)`。
     * 之前只按 1 个参数找，永远找不到 —— 搜索直接报「扩展没有 search(query) 方法」。
     */
    private fun findSuspend(api: Any, name: String): java.lang.reflect.Method? =
        api.javaClass.methods.firstOrNull { m ->
            !m.isBridge && m.name == name && m.parameterTypes.isNotEmpty() &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes.size in 1..2
        }

    /** 字段/属性读取：getXxx() → isXxx() → 同名 public 字段。 */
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
        runCatching { cls.getMethod("is" + name.replaceFirstChar { it.uppercase() }).invoke(any) }
            .getOrNull()?.let { return it }
        return runCatching {
            cls.getField(name).apply { isAccessible = true }.get(any)
        }.getOrNull()
    }

    /**
     * 反射调用 suspend 方法。
     *
     * Kotlin 的挂起函数在字节码里多一个 `Continuation` 参数：直接 invoke 会抛
     * IllegalArgumentException。这里自己造一个 Continuation 传进去，
     * 返回值不是 COROUTINE_SUSPENDED 就直接当结果；是的话等回调 resume。
     */
    private suspend fun invokeSuspend(target: Any, method: java.lang.reflect.Method, vararg args: Any?): Any? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            suspendCoroutine { cont ->
                val callback = object : Continuation<Any?> {
                    override val context = EmptyCoroutineContext
                    override fun resumeWith(result: Result<Any?>) {
                        result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
                    }
                }
                val returned = try {
                    method.isAccessible = true
                    method.invoke(target, *args, callback)
                } catch (t: Throwable) {
                    cont.resumeWithException(t.cause ?: t)
                    return@suspendCoroutine
                }
                if (returned !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) cont.resume(returned)
            }
        }
}
