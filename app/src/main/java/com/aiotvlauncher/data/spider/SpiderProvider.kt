package com.aiotvlauncher.data.spider

import com.aiotvlauncher.data.parse.LocalProxy
import com.aiotvlauncher.data.parse.ParseRepository
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import com.aiotvlauncher.data.tvbox.runtime.PlayFallback
import com.aiotvlauncher.data.tvbox.runtime.PlayHeaderResolver
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把 CatVod Spider 的 JSON 适配到 SourceProvider。
 *
 * 五个挂点的对应关系：
 *
 *   catalogs()  ← homeContent 的 class[]（外加一个「首页推荐」目录）
 *   entries()   ← categoryContent / searchContent / homeContent 的 list[]
 *   expand()    ← detailContent 的 vod_play_from + vod_play_url（多集才展开）
 *   streams()   ← playerContent 的 url / header / parse
 *
 * providerContent 返回的 url 可能是「需要解析的网页地址」（parse=1），这类照实标成网页，
 * 不假装能播；解析服务（parses[]）不在这一轮范围。
 */
class SpiderProvider(
    /**
     * 候选实现，第一个是首选。
     *
     * 多仓里同名类很常见（两个仓各带一份 `XBPQ`），语义却不一定相同：
     * 有的是「按 ext 的规则抓 HTML」，有的是「抓苹果CMS JSON」，还有的把分类写死在 dex 里。
     * 站点声明了 `jar` 时以它为准（排第一），但**首选返回空目录就自动换下一个**——
     * 直接一刀切会让「本来靠全局 jar 能打开」的站点变成打不开，那比现在更糟。
     */
    handles: List<SpiderLoader.Handle>,
    private val siteKey: String,
    private val siteName: String,
    private val extend: String,
    /** 对应订阅里的那条站点配置；诊断（分类接口为什么空）要用它的 ext 规则地址。 */
    private val site: com.aiotvlauncher.data.tvbox.TvBoxSite? = null,
) : SourceProvider {

    /** 单实现时的便捷构造（手填 jar 的调试场景、providers() 兜底都走这里）。 */
    constructor(
        handle: SpiderLoader.Handle,
        siteKey: String,
        siteName: String,
        extend: String,
        site: com.aiotvlauncher.data.tvbox.TvBoxSite? = null,
    ) : this(listOf(handle), siteKey, siteName, extend, site)

    private val candidates: List<SpiderLoader.Handle> = handles.ifEmpty {
        throw IllegalArgumentException("SpiderProvider 至少要一个 handle")
    }

    @Volatile
    private var active: SpiderLoader.Handle = candidates.first()

    // 5.7.12 起不再需要「先空 ext 构造、再补一次 init」：
    // Handle 按 ext 构造实例并就地 init，见 SpiderLoader.Handle.ensureInstance。

    /**
     * 本进程里已经成功调用过的实现（`类@jar`）。
     *
     * 只用于「崩溃标记」：每个类的第一次调用前落盘标记，成功一次后就不再写盘。
     * 见 [guardFor]。
     */
    private val proven = java.util.Collections.synchronizedSet(HashSet<String>())

    override val key: String get() = "spider:$siteKey"
    override val label: String get() = siteName

    private data class Part(val flag: String, val name: String, val url: String)

    /** 单集片子的详情缓存：expand 返回空时会直接走 streams，省一次 detailContent。 */
    @Volatile
    private var cached: Pair<String, List<Part>>? = null

    /**
     * 取当前选中的实现，没有就构造（懒实例化，见 SpiderLoader.Handle）。
     *
     * 构造失败必须抛出带原因的错误：以前这里是 `active.instance`（加载阶段就构造好），
     * 失败时只剩 null，界面只能显示「0 个条目」。
     */
    private val spider: Any
        get() = active.ensureInstance(extend)
            ?: error("${active.simpleName} 实例化失败：${active.lastError ?: "未知原因"}")

    /** 已经开始用兜底实现：诊断文案和日志里要能看出来。 */
    @Volatile
    private var fellBack = false

    private fun home(): JSONObject = homeOf(active)

    private fun homeOf(handle: SpiderLoader.Handle): JSONObject {
        // 懒实例化：目录探测也要能容忍「这个实现构造不出来」——交给 catalogs() 换下一个候选。
        val raw = guardFor(handle) {
            val instance = handle.ensureInstance(extend) ?: return@guardFor null
            SpiderLoader.callString(
                instance, "homeContent",
                listOf(arrayOf<Any?>(false), arrayOf<Any?>()),
            )
        } ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    /**
     * 每个实现类的**第一次**调用包一层崩溃标记，之后不再写盘。
     *
     * 为什么只包第一次：真正会 abort 的是「类自身初始化 / 构造器 / 静态块」，
     * 都在第一次调用里发生；后续调用再崩，说明是 extr 或数据的问题，
     * 那种情况 Java 层能拿到异常，不需要靠标记判定。这样既覆盖了危险区，
     * 又不会在每次翻页时做两次同步写盘。
     */
    private fun <T> guardFor(handle: SpiderLoader.Handle, block: () -> T): T {
        val id = handle.className + "@" + handle.jarUrl
        if (proven.add(id)) {
            SpiderCrashGuard.markPending(siteKey, handle.simpleName)
            return try {
                val value = block()
                SpiderCrashGuard.clearPending()
                value
            } catch (t: Throwable) {
                // Java 层异常 = 源写得不对，但进程还活着，不构成「崩溃禁用」的理由
                SpiderCrashGuard.clearPending()
                throw t
            }
        }
        return block()
    }

    /**
     * 所有对 spider 的调用都必须在 IO 线程执行。
     *
     * 为什么必须显式写：TVBox 的 spider 实现里普遍直接 `OkHttp.execute()` /
     * `HttpURLConnection` 同步取数（上游宿主是在线程池里调它们的）。我们的调用点
     * （Compose 的 LaunchedEffect、设置页按钮）都在主线程，于是这类实现一调就抛
     * `NetworkOnMainThreadException`——用户看到的是「jar 显示已就绪，点进去就报错」。
     * 这不是某个源坏了，是宿主调用姿势错了。
     */
    private suspend fun <T> onIo(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    override suspend fun test(): Result<String> = onIo {
        runCatching {
            val root = home()
            val cats = arrayOf(root, "class")
            val list = arrayOf(root, "list")
            if (cats.length() == 0 && list.length() == 0) {
                error("homeContent 没有返回可用的 class / list")
            }
            "${active.simpleName} · ${cats.length()} 个分类 · ${list.length()} 个推荐"
        }
    }

    override suspend fun catalogs(): List<ProviderCatalog> = onIo {
        var out = catalogsOf(active)
        // 判断「这个实现到底给没给目录」时要把「搜索」约定目录排除掉：
        // 它是本机固定加上的，每个实现都有，拿它当「有内容」会让下面的
        // 回退逻辑永远不触发（站点 jar 里的实现语义不同，正是回退要救的场景）。
        if (!hasRealCatalog(out)) {
            // 首选（站点自己 jar 里的实现）没给出目录：换其它 jar 的同名类再试。
            // 这一步只在「空」的时候发生，正常情况下零额外开销。
            for (alt in candidates.drop(1)) {
                if (alt === active) continue
                val retry = runCatching {
                    active = alt
                    catalogsOf(alt)
                }.getOrNull()
                if (retry != null && hasRealCatalog(retry)) {
                    fellBack = true
                    out = retry
                    com.aiotvlauncher.data.diag.LogFacade.i(
                        "SpiderProvider",
                        "$siteName 的 ${candidates.first().simpleName} 没有返回目录，" +
                            "回退到 ${alt.simpleName}（${alt.jarUrl.takeLast(28)}）",
                    )
                    break
                }
            }
            if (!hasRealCatalog(out)) active = candidates.first()
        }
        out
    }

    /** 除「搜索」之外还有没有真正的目录（首页推荐或分类）。 */
    private fun hasRealCatalog(list: List<ProviderCatalog>): Boolean =
        list.any { it.id != "search" }

    private fun catalogsOf(handle: SpiderLoader.Handle): List<ProviderCatalog> {
        val root = homeOf(handle)
        val out = ArrayList<ProviderCatalog>()
        if (arrayOf(root, "list").length() > 0) {
            out += ProviderCatalog("__home", "首页推荐", searchable = true, key = "$siteKey:__home")
        }
        val cats = arrayOf(root, "class")
        for (i in 0 until cats.length()) {
            val o = cats.optJSONObject(i) ?: continue
            val id = o.str("type_id") ?: o.str("id") ?: continue
            val name = o.str("type_name") ?: o.str("name") ?: id
            out += ProviderCatalog(id, name, searchable = true, key = "$siteKey:$id")
        }
        // 约定目录放**最后一个**：ProviderSearch 靠 `type == "search"` 判断
        // 「这个源能按关键词查」，而浏览页默认打开第一个目录 ——
        // 放前面会让每次点开站点都停在「搜索型，点上面的搜索输入片名」那一屏。
        out += ProviderCatalog("search", "搜索", type = "search", key = "$siteKey:search")
        return out
    }

    /**
     * 取一页条目。
     *
     * 外面这层的唯一职责是**把结果落盘成站点状态**（见 [SiteIssues]）：
     * 成功一次就清掉历史故障标记，失败就把原因记到站点 key 上，站点卡片下次
     * 直接显示「上次打不开：xxx」，不用用户挨个点进去试。异常照原样抛出，
     * 界面看到的错误文案不变。
     */
    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> = onIo {
        try {
            val list = loadEntries(catalog, page, query)
            SiteIssues.clear(siteKey)
            list
        } catch (t: Throwable) {
            val root = SpiderLoader.unwrapInvocation(t)
            SiteIssues.record(siteKey, root.message ?: root.javaClass.simpleName)
            throw t
        }
    }

    private fun loadEntries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        // 调不动时必须把原因带出去。以前 callString 吞掉所有异常返回 null，
        // 界面就只能显示「0 个条目」，用户以为站点没内容，实际是站点 403 / 抛了 NPE。
        val raw = when {
            !query.isNullOrBlank() -> invoke(
                "searchContent",
                listOf(
                    arrayOf<Any?>(query.trim(), false, page.toString()),
                    arrayOf<Any?>(query.trim(), false),
                    arrayOf<Any?>(query.trim(), true),
                    arrayOf<Any?>(query.trim()),
                ),
            )
            catalog.id == "__home" -> invoke(
                "homeContent", listOf(arrayOf<Any?>(false), arrayOf<Any?>()), optional = true,
            )
            else -> invoke(
                "categoryContent",
                listOf(
                    arrayOf<Any?>(catalog.id, page.toString(), false, HashMap<String, String>()),
                    arrayOf<Any?>(catalog.id, page.toString(), false),
                    arrayOf<Any?>(catalog.id, page.toString()),
                ),
            )
        } ?: return emptyList()
        // spider 返回空串 = 这一页啥也没拿到（接口空响应 / 缺配置），不是「没有条目」。
        // 静默返回空列表会让界面显示「这个频道还没有内容」，把真正的原因藏掉。
        // 例外是「首页推荐」：大量 spider 本来就不实现 homeContent，返回空串是正常的。
        if (raw.isBlank()) {
            val optionalHome = catalog.id == "__home" && query.isNullOrBlank()
            if (optionalHome) return emptyList()
            val what = if (!query.isNullOrBlank()) "searchContent" else "categoryContent"
            throw IllegalStateException(
                "${active.simpleName}.$what 返回空内容${hintFor("End of input at character 0")}",
            )
        }
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        return parseList(arrayOf(root, "list"))
    }

    /**
     * 调 spider 的某个方法并把失败原因转成可读的一句话。
     *
     * [optional] 用于 `homeContent`：不少 spider 本来就不实现首页推荐，
     * 这时返回 null 是正常的，不该让整页报错。
     */
    private fun invoke(name: String, argSets: List<Array<Any?>>, optional: Boolean = false): String? {
        // 经过 guardFor：`spider` 的懒构造也在标记范围内，
        // 会 abort 的正是这一步（构造器 / 静态块）。
        val result = guardFor(active) { SpiderLoader.callResult(spider, name, argSets) }
        val value = result.getOrNull() as? String
        if (!result.isSuccess || value == null) {
            if (optional) return null
            val reason = result.exceptionOrNull()?.let {
                val root = SpiderLoader.unwrapInvocation(it)
                "${root.javaClass.simpleName}: ${root.message ?: "无详情"}"
            } ?: "${name} 返回了 null"
            throw IllegalStateException("${active.simpleName}.$name → $reason${hintFor(reason)}", result.exceptionOrNull())
        }
        return value
    }

    /**
     * 把「spider 抛的原始异常」翻译成用户能照做的结论。
     *
     * 界面上原来只有 `Jpys.categoryContent → JSONException: End of input at character 0 of`，
     * 这句话把三个完全不同的问题伪装成了同一个：接口返回空（缺 ext / 域名失效 / 被墙）、
     * 网络不通、以及站点真的没内容。这里按最常见的成因补一句人话，尤其要点出来
     * **空 body 基本都不是解析问题**。
     */
    private fun hintFor(reason: String): String {
        val extBlank = extend.isBlank()
        return when {
            reason.contains("End of input at character 0") ||
                reason.contains("JSONException") && reason.contains("character 0") -> {
                val head = if (extBlank) {
                    "这个站点在订阅里没有 ext 配置"
                } else {
                    "接口返回了空内容（0 字节）"
                }
                "（$head：spider 拿着空响应去解 JSON 就会报这句。常见原因是 " +
                    (if (extBlank) "订阅缺 ext / " else "") +
                    "站点域名失效、接口要求代理。不是播放或解析的问题）"
            }
            reason.contains("ConnectException") || reason.contains("UnknownHostException") ->
                "（连不上站点服务器：域名失效或被网络拦截）"
            reason.contains("SocketTimeoutException") || reason.contains("timeout") ->
                "（请求超时：站点慢或不通，稍后重试）"
            reason.contains("SSL") || reason.contains("Cert") ->
                "（HTTPS 证书/握手失败：站点证书过期或用了不受信任的证书）"
            else -> ""
        }
    }

    /**
     * 配置中心判定。只认 `csp_Config` 这类站点（订阅里 key/name 带「配置中心」），
     * 或解析到的 spider 类就叫 Config。**其它站点一律不受影响**。
     */
    override val isActionPanel: Boolean
        get() = active.simpleName.equals("Config", ignoreCase = true) ||
            siteKey.contains("配置中心") || siteName.contains("配置中心")

    /**
     * 走标准 TVBox 的 `action(id)` 通道。
     *
     * 反编译 jar 里的 `com.github.catvod.spider.Config` 可以确认：
     *  - `action(String)` 把扫码/输入框通过 `Init.execute(Runnable)` post 到主线程，
     *    然后返回 ""；它**不会**去反射 `ActivityThread.mActivities`。
     *  - `detailContent(List)` 会先调 `Init.interceptActivityStart()`（Android 9+
     *    隐藏 API 反射容易抛异常，一抛就跳过了弹窗），再调 `p(id)`，最后同样返回 ""。
     * 所以优先 `action`，失败才退回 `detailContent`；两次都必须**在主线程**发起，
     * 否则 spider 建的原生 Dialog 拿不到有效窗口 token。
     */
    override suspend fun performAction(entry: com.aiotvlauncher.data.providers.ProviderEntry): Result<String> =
        runCatching {
            withContext(Dispatchers.Main.immediate) {
                SpiderLoader.callString(spider, "action", listOf(arrayOf<Any?>(entry.id)))
                    ?: SpiderLoader.callString(
                        spider, "detailContent",
                        listOf(arrayOf<Any?>(listOf(entry.id)), arrayOf<Any?>(entry.id)),
                    )
            }
            "已打开配置／扫码窗口；完成后本页会自动刷新登录状态"
        }

    override suspend fun diagnose(): String? =
        site?.let { withContext(Dispatchers.IO) { SiteDiagnostics.probe(it) } }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        if (entry.isEpisode) return emptyList()
        val parts = detail(entry.id)
        cached = entry.id to parts
        if (parts.size <= 1) return emptyList()
        return parts.mapIndexed { index, part ->
            ProviderEntry(
                id = entry.id,
                title = entry.title,
                subtitle = part.name,
                poster = entry.poster,
                backdrop = entry.backdrop,
                desc = entry.desc,
                type = "spider",
                extra = JSONObject()
                    .put("flag", part.flag)
                    .put("name", part.name)
                    .put("url", part.url)
                    .toString(),
                isEpisode = true,
                group = "第 ${index + 1} 集",
            )
        }
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val fromExtra: Part? = if (entry.isEpisode) {
            val o = runCatching { JSONObject(entry.extra.orEmpty()) }.getOrDefault(JSONObject())
            Part(o.str("flag").orEmpty(), o.str("name").orEmpty(), o.str("url").orEmpty())
                .takeIf { it.url.isNotBlank() }
        } else null
        val part: Part = fromExtra
            ?: cached?.takeIf { it.first == entry.id }?.second?.firstOrNull()
            ?: detail(entry.id).firstOrNull()
            ?: return emptyList()

        val raw = withContext(Dispatchers.IO) {
            guardFor(active) {
                SpiderLoader.callString(
                    spider, "playerContent",
                    listOf(
                        arrayOf<Any?>(part.flag, part.url, emptyList<String>()),
                        arrayOf<Any?>(part.flag, part.url),
                        arrayOf<Any?>(part.url),
                    ),
                )
            }
        }
        // 网盘解析是新增链路，spider 返回空/异常时界面只会显示「没解出直链」，
        // 看不到原始现场。只给 CloudShareResolver 构造的临时 provider 打这一条。
        val cloudHint = if (siteKey.startsWith("cloudshare:")) {
            val rawUrl = runCatching { JSONObject(raw.orEmpty()).optString("url") }.getOrDefault("")
            com.aiotvlauncher.data.diag.LogFacade.i(
                "CloudShare",
                "playerContent flag=${part.flag} id=${part.url.take(90)} " +
                    "rawUrl=$rawUrl raw=${raw?.take(1500)}",
            )
            // spider 会给出可照做的原因，例如
            // {"url":"","msg":"还未登录迅雷账号,请前往【配置中心】登录"}。
            // 借 note 带出去，比宿主自己猜「通常是什么原因」准确得多。
            runCatching { JSONObject(raw.orEmpty()) }.getOrNull()?.let { o ->
                o.optString("msg").ifBlank { o.optString("errMsg") }
                    .takeIf { it.isNotBlank() }
            }
        } else null
        // 5.7.4：播放头（url / header / parse / proxy:// / 随行头）统一由运行时上下文解析。
        // 需要网络的两步（parses[]、本地代理）仍留在 Android 侧，tag / note 判定保持一致。
        val plan = PlayHeaderResolver.plan(
            rawJson = raw,
            fallback = PlayFallback(
                url = part.url,
                flag = part.flag,
                name = part.flag.ifBlank { active.simpleName },
            ),
            config = TvBoxRuntimeContext.current(),
            // 已确认打开：网页播放页交给 parses[] 自动解析（有解析服务时）。
            autoParseWebPage = ParseRepository.available(),
        )
        var parsedHeaders = emptyMap<String, String>()
        val finalUrl = when {
            plan.proxyTarget != null -> LocalProxy.wrap(plan.proxyTarget!!, plan.headers)
            plan.needParse -> {
                val found = withContext(Dispatchers.IO) {
                    if (plan.autoParse) {
                        // 自动解析是「锦上添花」，给它一个总预算，超时就按原地址播，
                        // 不让一条网页线路拖住整张片源面板。
                        withTimeoutOrNull(PlayHeaderResolver.AUTO_PARSE_TIMEOUT_MS) {
                            ParseRepository.resolve(plan.url, plan.flag.ifBlank { null })
                        }
                    } else {
                        ParseRepository.resolve(plan.url, plan.flag.ifBlank { null })
                    }
                }
                parsedHeaders = found?.headers.orEmpty()
                found?.url ?: plan.url
            }
            else -> plan.url
        }
        val resolution = PlayHeaderResolver.finish(
            plan = plan,
            finalUrl = finalUrl,
            sourceLabel = active.simpleName,
            resolvedByParse = plan.needParse && plan.proxyTarget == null,
            viaProxy = plan.proxyTarget != null,
        )
        return listOf(
            ProviderStream(
                name = resolution.name.ifBlank { part.flag.ifBlank { active.simpleName } },
                url = resolution.url,
                tag = resolution.tag,
                note = cloudHint ?: resolution.note,
                headers = PlayHeaderResolver.merge(resolution.headers, parsedHeaders),
            ),
        )
    }

    private suspend fun detail(id: String): List<Part> {
        val raw = withContext(Dispatchers.IO) {
            guardFor(active) {
                SpiderLoader.callString(
                    spider, "detailContent",
                    listOf(arrayOf<Any?>(listOf(id)), arrayOf<Any?>(id)),
                )
            }
        } ?: return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val o = arrayOf(root, "list").optJSONObject(0) ?: return emptyList()
        val from = o.str("vod_play_from").orEmpty()
        val play = o.str("vod_play_url").orEmpty()
        if (play.isBlank()) return emptyList()
        val names = if (from.isBlank()) emptyList() else from.split("$$$")
        val out = ArrayList<Part>()
        play.split("$$$").forEachIndexed { lineIndex, group ->
            val flag = names.getOrNull(lineIndex)?.ifBlank { "线路${lineIndex + 1}" }
                ?: "线路${lineIndex + 1}"
            group.split("#").forEach { seg ->
                val s = seg.trim()
                if (s.isEmpty()) return@forEach
                val cut = s.indexOf('$')
                if (cut <= 0) out += Part(flag, "正片", s)
                else out += Part(flag, s.substring(0, cut), s.substring(cut + 1))
            }
        }
        return out
    }

    private fun parseList(arr: JSONArray): List<ProviderEntry> =
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.str("vod_id") ?: o.str("id") ?: return@mapNotNull null
            val name = o.str("vod_name") ?: o.str("name") ?: return@mapNotNull null
            ProviderEntry(
                id = id,
                title = name,
                subtitle = o.str("vod_remarks") ?: o.str("vod_year"),
                poster = o.str("vod_pic") ?: o.str("pic"),
                desc = o.str("vod_content")?.stripHtml(),
                rating = o.str("vod_score")?.toDoubleOrNull() ?: o.str("score")?.toDoubleOrNull(),
                year = o.str("vod_year"),
                group = o.str("type_name"),
                type = "spider",
            )
        }

    /** root / root.data 里都能取到列表，兼容包一层的 spider。 */
    private fun arrayOf(root: JSONObject, key: String): JSONArray {
        root.optJSONArray(key)?.let { return it }
        root.optJSONObject("data")?.optJSONArray(key)?.let { return it }
        return JSONArray()
    }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

    private fun String.stripHtml(): String = replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .replace(Regex("\\s+"), " ").trim()
}
