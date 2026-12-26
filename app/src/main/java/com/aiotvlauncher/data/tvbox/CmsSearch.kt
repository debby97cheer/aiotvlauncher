package com.aiotvlauncher.data.tvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 采集站关键词搜索。
 *
 * 和 [SourceFinder] 的区别：那个是"给一部已知影片找能播的线路"，要按片名打分筛选；
 * 这里是"用户输了个词，看看都有什么"，所以不做匹配过滤，原样返回并去重。
 */
object CmsSearch {

    data class Hit(val siteName: String, val item: CmsApi.Item)

    private const val PER_SITE = 18

    /**
     * 单个站点的**硬预算**（毫秒）。
     *
     * 之前这里没有上限：`CmsApi.search` 内部失败会重试一次，`Http.getText` 直连失败还会
     * 再走一遍兜底代理，单个站最坏 12s × 2 × 2 ≈ 48s；`awaitAll()` 又要等最慢的那个，
     * 于是「12 个站并发」实际等价于「等最慢的站 48 秒」，用户看到的就是搜索一直转圈。
     * 现在整站（直连 + 代理 + 可能的解析重试）共用一个 7 秒预算，超时的站本轮直接跳过。
     */
    private const val PER_SITE_BUDGET_MS = 7_000

    /** 并发搜所有可直连站点，每站回来一次就回调一次（主线程）。 */
    suspend fun search(keyword: String, onPartial: (List<Hit>) -> Unit): List<Hit> = coroutineScope {
        // 与 SourceFinder 同一套站点来源：订阅优先，内置源只在解锁后补充，key/api 双向去重
        val sites = TvBoxStore.playSites
        if (sites.isEmpty() || keyword.isBlank()) return@coroutineScope emptyList()

        val collected = java.util.Collections.synchronizedList(ArrayList<Hit>())
        val gate = Semaphore(com.aiotvlauncher.data.prefs.DevicePerf.searchConcurrencyCached())
        sites.map { site ->
            async(Dispatchers.IO) {
                val page = gate.withPermit {
                    runCatching {
                        CmsApi.search(site, keyword, timeoutMs = PER_SITE_BUDGET_MS)
                    }.getOrNull()
                } ?: return@async
                val hits = page.items
                    .filter { it.name.isNotBlank() }
                    .take(PER_SITE)
                    .map { Hit(site.name, it) }
                if (hits.isNotEmpty()) {
                    collected += hits
                    withContext(Dispatchers.Main) { onPartial(hits) }
                }
            }
        }.awaitAll()

        // 同一部片子会在好几个站出现，按片名 + 年份留第一个（顺序即站点顺序）
        val seen = HashSet<String>()
        collected.filter { seen.add(key(it.item)) }
    }

    private fun key(item: CmsApi.Item): String =
        item.name.replace(Regex("[\\s·:：\\-—（）()【】\\[\\]]"), "").lowercase() + "|" + (item.year ?: "")
}
