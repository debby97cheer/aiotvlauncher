package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.ext.ExtensionHub
import com.aiotvlauncher.data.spider.SpiderHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全局搜索里的「扩展源」一路。
 *
 * ## 为什么要单独一层
 * 影视页的搜索以前只查两处：TMDB（元数据）和采集站（[com.aiotvlauncher.data.tvbox.CmsSearch]，
 * 走订阅配置里的 sites[]）。而用户装的 CloudStream / Aniyomi / Stremio / spider / JS 扩展
 * 是另一套 `SourceProvider` 生态，**完全没进搜索**——明明装了 176 个插件，
 * 搜片时一个都用不上。
 *
 * 这一层做的事：把 ProviderHub 里所有带搜索目录的源并起来查，结果打上来源标签。
 *
 * ## 约束
 * - 单个源失败不影响其它源（每个源独立 runCatching）；
 * - 每个源 7 秒、整块「第一波」6 秒：到点先交已有结果，慢源在后台跑完再追加，
 *   TV 上不能让搜索页等一个 40 秒才响应、还得再走一遍代理重试的站点；
 * - 每个源最多 [PER_SOURCE] 条，避免某个源把版面刷满。
 */
object ProviderSearch {

    private const val TAG = "ProviderSearch"
    const val PER_SOURCE = 8

    /**
     * 单个源的超时。
     *
     * 以前这里是一个 8 秒的**整体**超时：`withTimeoutOrNull` 一旦到点就返回 null，
     * 于是所有已经查完的源的结果连同 `-1 条` 一起被丢掉——19 个源里只要有一个慢的，
     * 整块「扩展源」就永远空白。现在改成每个源自己计时：慢的那个被取消，
     * 快的照常进结果，整体耗时仍约等于最慢的那个源。
     */
    private const val PER_SOURCE_TIMEOUT_MS = 7_000L

    /**
     * 同时在飞的搜索请求上限。
     *
     * 采集站 + jar 站都进搜索之后源数量上到 90+，全并发会把电视盒子的
     * 连接池打满，表现出来是「所有源都超时」，比串行还慢。
     */
    private const val MAX_CONCURRENCY = 8

    /**
     * 未启用「先到先出」时（找片源等场景）最多等多久。
     *
     * 90+ 个源、8 路并发、每源 7 秒 ≈ 80 秒；这里给 70 秒的兜底上限，
     * 正常情况（多数源几百毫秒）远小于它。
     */
    private const val WAIT_ALL_MS = 70_000L

    /** 采集站 provider 的单次网络预算（分类表 / 搜索各一份）。 */
    private const val CMS_BUDGET_MS = 7_000

    data class Hit(
        val providerKey: String,
        val providerLabel: String,
        /** 源生态标签：CloudStream / Aniyomi / Stremio / Spider / JS / 飞牛 */
        val sourceKind: String,
        val entry: ProviderEntry,
    )

    /** 所有可搜索的外部源（默认预算，供影视页「源列表」与找片源使用）。 */
    fun providers(includeCms: Boolean = true, context: android.content.Context? = null): List<SourceProvider> =
        providers(cmsBudgetMs = 12_000, includeCms = includeCms, context = context)

    /**
     * 所有可搜索的外部源。
     *
     * 排序刻意把用户安装的扩展生态（Aniyomi / CloudStream / Zangetsu / WeBox 脚本 /
     * Stremio / 飞牛 / Spider）排在最前面，避免被几十个慢速采集站占满并发槽位。
     * 全局搜索已有独立的 [com.aiotvlauncher.data.tvbox.CmsSearch] 通道，可传 `includeCms = false`
     * 避免重复搜同一批采集站。
     */
    private fun providers(
        cmsBudgetMs: Int,
        includeCms: Boolean,
        context: android.content.Context? = null,
    ): List<SourceProvider> = buildList {
        val ctx = context ?: com.aiotvlauncher.data.ext.ExtensionLoader.appContext()
        // 1. Aniyomi / CloudStream / 其它 Dex 扩展
        runCatching { addAll(ExtensionHub.providers()) }
        // 2. Zangetsu JS 扩展
        runCatching { addAll(com.aiotvlauncher.data.zangetsu.ZangetsuStore.providers()) }
        // 3. WeBox 脚本源（用户自行添加的已启用脚本）
        runCatching {
            com.aiotvlauncher.data.webox.WeboxStore.scripts
                .filter { com.aiotvlauncher.data.webox.WeboxStore.enabled(it) && it.error == null }
                .forEach { add(com.aiotvlauncher.data.webox.WeboxProvider(it)) }
        }
        // 4. Stremio 插件
        runCatching { addAll(ProviderHub.stremioProviders()) }
        // 5. 飞牛影视 NAS（此前漏接，导致全局搜索永远查不到飞牛库）
        if (ProviderHub.hasFnos && ctx != null) {
            runCatching { add(FnOsProvider(ctx)) }
        }
        // 6. Spider jar 站点
        runCatching { addAll(SpiderHub.providers()) }
        // 7. 采集站（找片源需要；全局搜索由 CmsSearch 独立并发查，避免重复占并发位）
        if (includeCms) {
            runCatching { addAll(com.aiotvlauncher.data.tvbox.CmsSiteHub.providers(cmsBudgetMs)) }
        }
    }

    /** 上一轮搜索还在飞的源：新的一轮开始时直接丢掉，避免同一批源被并发查两遍。 */
    @Volatile
    private var wave: CoroutineScope? = null

    /**
     * 找到某个源的「搜索」目录。
     *
     * 对采集站 / Zangetsu / 飞牛 / Spider 直接合成搜索目录，省掉搜索前额外发一次
     * `catalogs()` / `getHome()` / `homeContent()` 的网络与 JS 往返；
     * 其余生态（Stremio / Aniyomi / CloudStream / WeBox / ExtensionProvider）优先取
     * `id/type == "search"`，其次回落到任一 `searchable == true` 的目录，
     * 避免 Stremio 这类只有 `type="movie", searchable=true` 的源被静默跳过。
     */
    internal suspend fun searchCatalogOf(provider: SourceProvider): ProviderCatalog? = when (provider) {
        is com.aiotvlauncher.data.tvbox.CmsSiteProvider,
        is com.aiotvlauncher.data.zangetsu.ZangetsuProvider,
        is FnOsProvider,
        is com.aiotvlauncher.data.spider.SpiderProvider ->
            ProviderCatalog(id = "search", name = "搜索", type = "search", searchable = true)
        else -> {
            val cats = provider.catalogs()
            cats.firstOrNull { it.id == "search" || it.type == "search" }
                ?: cats.firstOrNull { it.searchable }
        }
    }

    /** 源的生态标签（结果卡片上那行小字）。 */
    fun kindOf(provider: SourceProvider): String = when {
        provider.key.startsWith("stremio:") -> "Stremio"
        provider.key.startsWith("cms:") -> "采集"
        provider.key.startsWith("spider:") -> "Spider"
        provider.key.startsWith("aniyomi:") -> "Aniyomi"
        provider.key.startsWith("cloudstream:") -> "CloudStream"
        provider.key.startsWith("zg:") -> "Zangetsu"
        provider.key.startsWith("webox:") -> "脚本"
        provider.key.startsWith("fnos") -> "飞牛"
        else -> "扩展"
    }

    /**
     * 并发查所有扩展源。
     *
     * 每个源先找它的「搜索」目录：优先 `id == "search"`，其次 `type == "search"`，
     * 都没有就跳过（有些源只有热门列表，硬搜只会报错）。
     *
     * @param firstWaveMs >0 时启用「先到先出」：最多等这么久就把已有结果返回，
     *   剩下的源继续在后台跑，每回来一个就回调一次 [onPartial]。
     *   0（默认）保持旧行为——等全部源结束再返回。
     * @param onPartial 单源结果回调，**在主线程**调用。只在 [firstWaveMs] > 0 时才会
     *   收到「返回之后」迟到的结果，调用方按 id 去重追加即可。
     */
    suspend fun search(
        query: String,
        limitPerSource: Int = PER_SOURCE,
        firstWaveMs: Long = 0L,
        includeCms: Boolean = true,
        context: android.content.Context? = null,
        onPartial: ((List<Hit>) -> Unit)? = null,
    ): List<Hit> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val ctx = context ?: com.aiotvlauncher.data.ext.ExtensionLoader.appContext()
        // 冷启动后立刻搜时，确保扩展 Dex / Zangetsu / WeBox 都已就绪再取源列表
        if (ctx != null) {
            runCatching { com.aiotvlauncher.data.ext.ExtensionLoader.init(ctx) }
            if (com.aiotvlauncher.data.zangetsu.ZangetsuStore.entries.isEmpty()) {
                runCatching { com.aiotvlauncher.data.zangetsu.ZangetsuStore.init(ctx) }
            }
            if (com.aiotvlauncher.data.webox.WeboxStore.scripts.isEmpty()) {
                runCatching { com.aiotvlauncher.data.webox.WeboxStore.init(ctx) }
            }
        }
        runCatching { com.aiotvlauncher.data.ext.ExtensionLoader.awaitReady(4_000) }
        val sources = providers(cmsBudgetMs = CMS_BUDGET_MS, includeCms = includeCms, context = ctx)
        if (sources.isEmpty()) return emptyList()

        // 新一轮搜索开始：上一轮还没跑完的源直接取消，避免同一批站点被并发查两遍
        // （重复请求既费流量，也会把「结果忽多忽少」变成随机现象）。
        wave?.cancel()

        val started = System.currentTimeMillis()
        val collected = java.util.Collections.synchronizedList(ArrayList<Hit>())
        val done = AtomicInteger(0)
        // 独立作用域：慢源不挂在调用方的 job 上，所以「不等它」真的不用等——
        // 若挂在调用方作用域里，`coroutineScope` 退出前仍然要等所有子协程跑完，
        // 前面设的 7 秒超时对**阻塞**的 OkHttp 调用也无效（协程没有挂起点可取消）。
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        wave = scope
        val gate = Semaphore(MAX_CONCURRENCY)

        sources.forEach { provider ->
            scope.launch {
                val hits = try {
                    gate.withPermit {
                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                            runCatching {
                                val catalog = searchCatalogOf(provider) ?: return@runCatching emptyList()
                                provider.entries(catalog, 1, q)
                                    .take(limitPerSource)
                                    .map { entry ->
                                        Hit(
                                            providerKey = provider.key,
                                            providerLabel = provider.label,
                                            sourceKind = kindOf(provider),
                                            entry = entry,
                                        )
                                    }
                            }.getOrElse {
                                Log.d(TAG, "${provider.key} 搜索失败：${it.message}")
                                emptyList()
                            }
                        }.also {
                            if (it == null) Log.d(TAG, "${provider.key} 超过 ${PER_SOURCE_TIMEOUT_MS}ms，本轮跳过")
                        } ?: emptyList()
                    }
                } finally {
                    done.incrementAndGet()
                }
                if (hits.isEmpty()) return@launch
                collected.addAll(hits)
                onPartial?.let { cb ->
                    withContext(Dispatchers.Main) { cb(hits) }
                }
            }
        }

        val budget = if (firstWaveMs > 0L) firstWaveMs else WAIT_ALL_MS
        val deadline = started + budget
        while (done.get() < sources.size && System.currentTimeMillis() < deadline) {
            delay(40)
        }
        val out = synchronized(collected) { collected.toList() }
        Log.i(
            TAG,
            "「$q」→ 扩展源 ${out.size} 条（${sources.size} 个源，用时 ${System.currentTimeMillis() - started}ms）",
        )
        return out
    }
}
