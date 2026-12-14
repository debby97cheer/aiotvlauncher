package com.aiotvlauncher.data.reader

import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * 书源搜索（供顶部总搜索入口调用）。
 *
 * ## 为什么放到全局搜索里
 * 阅读页原来有一个自己的「搜索」胶囊，只搜当前书源。
 * 但用户的心智是"我想找一本书"，不是"我要先在 5 个书源里选一个再搜"。
 * 所以改成：顶部放大镜一次输入，**所有支持搜索的书源并行查**，
 * 结果按书源分组。阅读页不再放重复入口。
 *
 * ## 并发与超时
 * 每个源最多 12 秒、最多 10 条；单个源挂掉不影响其它源
 * （电视盒子上网络慢的源很常见，串行会让用户等太久）。
 * 搜索页调用时另加「第一波」上限：先交已完成的源，慢源在后台跑完再追加，
 * 不能让一个卡住的书源决定整块「书籍/漫画」什么时候出现。
 */
object ReaderSearch {

    private const val TAG = "ReaderSearch"

    /** 未启用「先到先出」时的兜底上限：等全部书源跑完（多数情况远小于此）。 */
    private const val WAIT_ALL_MS = 25_000L

    /** 上一轮还在飞的源：新一轮开始时取消，避免同一批书源被并发搜两遍。 */
    @Volatile
    private var wave: CoroutineScope? = null

    /** 一条书籍搜索结果。 */
    data class Hit(
        val sourceKey: String,
        val sourceName: String,
        val entry: ProviderEntry,
    )

    /** 一次搜索的汇总。 */
    data class Outcome(
        val hits: List<Hit>,
        /** 实际参与搜索的源数量。 */
        val searchedSources: Int,
        /** 失败的源数量（超时/报错）。 */
        val failedSources: Int,
        /** 整体提示（没有可搜索的源时给 UI 用）。 */
        val message: String? = null,
    )

    /** 搜索用的伪目录：具体源不关心分类，只认关键词。 */
    private fun searchCatalog(): ProviderCatalog =
        ProviderCatalog(id = "all", name = "搜索", kind = MediaKind.NOVEL, searchable = true)

    /**
     * 并行搜索所有可用书源。
     *
     * @param query 关键词
     * @param perSource 每个源最多取几条
     * @param firstWaveMs >0 时启用「先到先出」：最多等这么久就返回已有结果，
     *   剩下的源在后台跑完通过 [onPartial] 追加（搜索页用它做分阶段出结果）。
     *   0 表示等全部源结束（旧行为）。
     * @param onPartial 单源结果回调，**在主线程**调用。
     */
    suspend fun search(
        query: String,
        perSource: Int = 10,
        timeoutMs: Long = 20_000,
        firstWaveMs: Long = 0L,
        onPartial: ((List<Hit>) -> Unit)? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext Outcome(emptyList(), 0, 0, null)

        // 先在当前线程把源实例取出来：ReaderHub.source() 内部有 HashMap 缓存，
        // 放到并发块里调用会有可见性问题。
        val sources = ReaderHub.sources
            .filter { it.ready }
            .mapNotNull { e -> ReaderHub.source(e.key)?.let { s -> e.key to s } }
            .filter { (_, s) -> s.canSearch }

        if (sources.isEmpty()) {
            return@withContext Outcome(
                emptyList(), 0, 0,
                "当前没有支持搜索的书源（内置源的服务端搜索不可用，可导入 Legado 书源）",
            )
        }

        val collected = java.util.Collections.synchronizedList(ArrayList<Hit>())
        val failed = AtomicInteger(0)
        val done = AtomicInteger(0)
        // 独立作用域：慢书源不挂在调用方 job 上，「不等它」才真的不用等
        // （挂在调用方作用域里时，`coroutineScope` 退出前仍会等所有子协程）。
        wave?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        wave = scope

        sources.forEach { (key, src) ->
            scope.launch {
                val name = ReaderHub.sources.firstOrNull { it.key == key }?.name ?: src.label
                val hits = try {
                    val r = withTimeoutOrNull(timeoutMs) {
                        runCatching { src.entries(searchCatalog(), 1, q) }
                    }
                    when {
                        r == null -> {
                            Log.i(TAG, "搜索超时：$name")
                            failed.incrementAndGet()
                            emptyList()
                        }
                        r.isFailure -> {
                            Log.i(TAG, "搜索失败：$name · ${r.exceptionOrNull()?.message}")
                            failed.incrementAndGet()
                            emptyList()
                        }
                        else -> {
                            val found = r.getOrThrow().filter { it.title.isNotBlank() }
                            Log.i(TAG, "搜索成功：$name · ${found.size} 条")
                            found.take(perSource)
                                .map { Hit(sourceKey = key, sourceName = name, entry = it) }
                        }
                    }
                } finally {
                    done.incrementAndGet()
                }
                if (hits.isEmpty()) return@launch
                collected.addAll(hits)
                onPartial?.let { cb -> withContext(Dispatchers.Main) { cb(hits) } }
            }
        }

        val budget = if (firstWaveMs > 0L) firstWaveMs else WAIT_ALL_MS
        val deadline = System.currentTimeMillis() + budget
        while (done.get() < sources.size && System.currentTimeMillis() < deadline) delay(40)

        Outcome(
            hits = synchronized(collected) { collected.toList() }
                .distinctBy { it.sourceKey + it.entry.id },
            searchedSources = sources.size,
            failedSources = failed.get(),
        )
    }
}

/**
 * 全局搜索 → 阅读页的跨 Tab 传递。
 *
 * 和 [com.aiotvlauncher.feature.search.SearchHub] 同构：
 * 搜索页写入「哪个源 + 哪本书」，阅读页取走并直开详情。
 * 这样搜索结果不用在搜索页里再复制一套"书详情"界面。
 */
object ReaderSearchHub {

    data class Pending(val sourceKey: String, val entry: ProviderEntry)

    var pending by mutableStateOf<Pending?>(null)
        private set

    fun open(sourceKey: String, entry: ProviderEntry) {
        pending = Pending(sourceKey, entry)
    }

    fun consume(): Pending? {
        val p = pending
        pending = null
        return p
    }
}
