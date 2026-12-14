package com.aiotvlauncher.data.tvbox

/**
 * 采集站 → [CmsSiteProvider] 的装配层，与 `SpiderHub` 对称。
 *
 * ## 为什么要 Hub
 *
 * 采集站有**两个来源**，且都要被当成一等公民：
 *  1. 订阅里的站点（`api` 是 `api.php` 的那 25 个）；
 *  2. 内置采集站（[BuiltinSources]，没有订阅时也能用）。
 *
 * 以前这两处只在 `CmsSearch` / `SourceFinder` 里各自取一遍，影视页的源列表看不到它们。
 * 这里统一成「一份 provider 列表」，[com.aiotvlauncher.data.providers.ProviderSearch]
 * 与影视页源菜单都从这取，采集和 jar 的入口就不会再分叉。
 *
 * ## 为什么限量
 *
 * 每个 provider 在全局搜索里都是一路并发请求。订阅里 25 个采集站全开，
 * 搜索时就是 25 个 HTTP 同时打出去；电视盒子的网络栈扛不住，还会拖慢其它源。
 * 上限取 [MAX_SITES]（30），足够覆盖「订阅采集站 + 内置源」且不会失控。
 */
object CmsSiteHub {

    private const val MAX_SITES = 30

    /** 订阅里的采集站（按订阅顺序，限量）。 */
    fun sites(): List<TvBoxSite> {
        val own = TvBoxStore.config?.directSites.orEmpty()
        return if (own.size <= MAX_SITES) own else own.take(MAX_SITES)
    }

    /**
     * 可供统一浏览/搜索的采集源。
     *
     * 注意**不合并**内置源：内置源是否需要由 `TvBoxStore.playSites` 那层决定，
     * 这里只看订阅，避免同一条站点在 UI 上出现两次（内置源已有独立入口）。
     *
     * @param budgetMs 每个站的单次网络预算；全局搜索传更小的值（7s），
     *   浏览页/源列表保持默认 12s。
     */
    fun providers(budgetMs: Int = 12_000): List<CmsSiteProvider> =
        sites().map { CmsSiteProvider(it, budgetMs) }

    /** 按 key 找：全局搜索点结果后要用它把 provider 还原出来。 */
    fun providerOf(key: String): CmsSiteProvider? =
        providers().firstOrNull { it.key == key }

    /** 站点列表页头的一行统计。 */
    fun summary(): String {
        val all = TvBoxStore.config?.sites.orEmpty()
        if (all.isEmpty()) return "还没有订阅"
        val cms = all.count { it.isDirect }
        val jar = all.count { it.isJar }
        val script = all.count { it.isScript }
        return "$cms 采集 · $jar jar · $script 脚本（不执行）"
    }
}
