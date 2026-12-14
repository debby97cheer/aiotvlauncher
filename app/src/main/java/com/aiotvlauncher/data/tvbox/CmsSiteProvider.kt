package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.providers.SourceProvider
import org.json.JSONObject

/**
 * 采集站（苹果CMS / 自建 api.php）接到统一的 [SourceProvider] 上。
 *
 * ## 为什么要在 5.7.9 补这一层
 *
 * 采集站一直是本 App 唯一「零依赖、零崩溃」的取数方式：一次 `GET ?ac=videolist`
 * 就能拿到片名、海报、播放地址，不需要 dex、不需要 JS 引擎、不需要解释器。
 * 但它在代码里的地位是「兜底」：
 *
 *  - 影视页的源列表只列 Stremio / Spider / 扩展 / Zangetsu，**没有采集**；
 *  - 全局搜索走 [com.aiotvlauncher.data.tvbox.CmsSearch] 的独立分支，
 *    和 `ProviderSearch` 那套统一超时/并发/去重逻辑不共享；
 *  - 站点列表里采集站只是「可直连」的一个小标签。
 *
 * 5.7.9 把 JS/Python 运行时停掉之后，采集站成了覆盖面最大的可用路径，
 * 「兜底」这个定位就不成立了。这一层的唯一目的就是**让采集站和 jar 站
 * 出现在同一处、用同一个接口、享受同一套并发与超时**，UI 不需要知道区别。
 *
 * ## 为什么不复用 SiteBrowseScreen
 *
 * 那条路径（`CmsApi.list` → 详情页 → 播放）本身是好的，但它是影视页的私有分支，
 * 不参与全局搜索，也不出现在源选择菜单里。两套并存只会让「这个源到底在不在」
 * 变成需要看代码才能回答的问题，所以这里做适配，而不是再复制一份 UI。
 */
class CmsSiteProvider(
    val site: TvBoxSite,
    /**
     * 单次网络的**总预算**（分类表与关键词搜索各一份）。
     *
     * 全局搜索里一个采集站要发两次请求（分类表定位 search 目录 + 关键词搜索），
     * 30 个站串在同一块「扩展源」里时，每个站都按浏览页的 12 秒预算走，
     * 整块就要几十秒才出结果。搜索那一路传更小（7s）的值，
     * 浏览页/测试仍用默认值，不影响取数完整性。
     */
    private val budgetMs: Int = 12_000,
) : SourceProvider {

    /** 常见网盘分享域名：这些 URL 是「转存/打开」页，不是媒体直链。 */
    private val CLOUD_SHARE_HOSTS = listOf(
        "pan.quark.cn", "pan.baidu.com", "alipan.com", "www.alipan.com",
        "cloud.189.cn", "pan.xunlei.com", "123pan.com", "www.123pan.com",
        "pan.uc.cn", "drive.uc.cn", "caiyun.139.com",
    )

    override val key: String get() = "cms:${site.key.ifBlank { site.name }}"
    override val label: String get() = site.name.ifBlank { site.key }

    /** 单集缓存：列表页拿到的 item 已经带播放地址，详情页再取一次就浪费一个请求。 */
    @Volatile
    private var cached: Pair<String, CmsApi.Item>? = null

    override suspend fun test(): Result<String> = runCatching {
        val cats = CmsApi.categories(site)
        if (cats.isNotEmpty()) return@runCatching "采集接口可用 · ${cats.size} 个分类"
        // 搜索型推送源没有列表页，不能因为「最新」拉不到就判成站点坏了。
        // 它带 wd 时是正常返回 maccms JSON 的（见 CmsApi.parsePage）。
        val page = runCatching { CmsApi.list(site, null, 1) }.getOrElse { e ->
            if (e.message.orEmpty().contains("搜索型推送源")) {
                return@runCatching "搜索型推送源 · 点「搜索」输入关键词即可（没有最新列表）"
            }
            throw e
        }
        if (page.items.isEmpty()) error("接口有响应但没有返回任何条目")
        "采集接口可用 · 第 1 页 ${page.items.size} 条"
    }

    override suspend fun catalogs(): List<ProviderCatalog> {
        val cats = runCatching { CmsApi.categories(site, timeoutMs = budgetMs) }.getOrDefault(emptyList())
        val out = ArrayList<ProviderCatalog>()
        // 采集站的「最新」不比分类差：很多站根本没有 ac=class。
        out += ProviderCatalog("__all", "最新", key = "$key:__all")
        cats.forEach { out += ProviderCatalog(it.id, it.name, key = "$key:${it.id}") }
        // 「搜索」是一个约定目录：ProviderSearch 靠 `type == "search"` 认出
        // 「这个源能按关键词查」，没有它的源在全局搜索里会被直接跳过。
        // 采集站是最适合被搜索的一类（一次 GET 就出结果），必须给；
        // 但放**最后一个** —— 浏览页默认打开第一个目录，放前面会一进去就停在搜索提示页。
        out += ProviderCatalog("search", "搜索", type = "search", key = "$key:search")
        return out
    }

    override suspend fun entries(
        catalog: ProviderCatalog,
        page: Int,
        query: String?,
    ): List<ProviderEntry> {
        if (!query.isNullOrBlank()) {
            return runCatching { CmsApi.search(site, query.trim(), page, timeoutMs = budgetMs) }
                .getOrDefault(CmsApi.Page(page, 0, emptyList()))
                .items.map { it.toEntry() }
        }
        val typeId = catalog.id.takeIf { it != "__all" }
        val pageData = runCatching { CmsApi.list(site, typeId, page) }
            .getOrElse {
                // 取不到列表时不要把异常吞成「0 条」：浏览页会把 message 显示出来，
                // 「403 / 超时 / 不是 JSON」比空白有用得多。
                throw IllegalStateException("${label}：${it.message ?: "列表接口没有响应"}", it)
            }
        // 列表项通常已经带齐播放地址，点进去时省一次 detail 请求。
        return pageData.items.map { it.toEntry() }
    }

    override suspend fun expand(entry: ProviderEntry): List<ProviderEntry> {
        if (entry.isEpisode) return emptyList()
        val item = detailOf(entry) ?: return emptyList()
        val out = ArrayList<ProviderEntry>()
        item.lines.forEach { line ->
            line.episodes.forEach { ep ->
                if (ep.url.isBlank()) return@forEach
                out += ProviderEntry(
                    id = entry.id,
                    title = entry.title,
                    subtitle = ep.name.ifBlank { line.name },
                    poster = entry.poster,
                    backdrop = entry.backdrop,
                    desc = entry.desc,
                    type = entry.type,
                    extra = JSONObject()
                        .put("line", line.name)
                        .put("name", ep.name)
                        .put("url", ep.url)
                        .toString(),
                    isEpisode = true,
                    // 多线路时把线路名放进 group，选集面板里能看出「线路 1 / 线路 2」
                    group = line.name.ifBlank { "线路" },
                )
            }
        }
        return out
    }

    override suspend fun streams(entry: ProviderEntry): List<ProviderStream> {
        val o = runCatching { JSONObject(entry.extra.orEmpty()) }.getOrNull()
        var url = o?.optString("url").orEmpty()
        var lineName = o?.optString("line").orEmpty()
        if (url.isBlank()) {
            // 从详情页直接点「播放」时没有 extra：取第一条线路的第一集
            val item = detailOf(entry) ?: return emptyList()
            url = item.lines.firstOrNull()?.episodes
                ?.firstOrNull { it.url.isNotBlank() }?.url.orEmpty()
            lineName = item.lines.firstOrNull()?.name.orEmpty()
        }
        if (url.isBlank()) return emptyList()
        val name = lineName.ifBlank { label }

        // 推送源给的是网盘分享链接（pan.quark.cn/s/…），不是媒体直链。
        // 先交给 Pan spider 换成真实下载地址；成功就直接播。
        var cloudReason: String? = null
        if (CloudShareResolver.isShareLink(url)) {
            val outcome = CloudShareResolver.resolve(url, name)
            outcome.stream?.let { return listOf(it) }
            cloudReason = outcome.reason
        }

        val fallback = streamOf(url, name)
        return listOf(
            if (fallback.tag == "网盘") {
                // 把 spider 的原话（例如「获取播放地址失败」）直接显示在线路上，
                // 再补一句能照做的下一步。播放器仍会试 parses[] 兜底。
                fallback.copy(
                    note = (cloudReason ?: "网盘分享链接未能解析") +
                        "；可在「设置 → 自定义解析」填一个支持网盘的解析服务",
                )
            } else fallback,
        )
    }

    private suspend fun detailOf(entry: ProviderEntry): CmsApi.Item? {
        cached?.takeIf { it.first == entry.id }?.let { return it.second }
        val item = runCatching { CmsApi.detail(site, entry.id) }.getOrNull() ?: return null
        cached = entry.id to item
        return item
    }

    private fun streamOf(url: String, name: String): ProviderStream {
        val path = url.substringBefore('?').lowercase()
        val tag = when {
            path.contains(".m3u8") -> "HLS"
            path.endsWith(".mp4") || path.endsWith(".mkv") -> "直链"
            url.startsWith("magnet:", ignoreCase = true) -> "磁力"
            // 推送源的详情页给的是网盘**分享链接**（pan.quark.cn/s/xxx 之类），
            // 不是媒体文件：要经过网盘 spider 或解析服务才能拿到可播地址。
            // 标「直链」会让用户以为是线路坏了。
            CLOUD_SHARE_HOSTS.any { url.contains(it, ignoreCase = true) } -> "网盘"
            // 采集站给的 play_url 有时是**网页播放页**（`/play/xxxx`、`.html`），
            // 直接丢给播放器会黑屏；标成「网页」才会走 parses[] 自动解析。
            path.contains("/play/") || path.endsWith(".html") || path.endsWith(".htm") -> "网页"
            else -> "直链"
        }
        return ProviderStream(name = name, url = url, tag = tag)
    }

    private fun CmsApi.Item.toEntry(): ProviderEntry = ProviderEntry(
        id = id,
        title = name,
        subtitle = listOfNotNull(remarks, year?.let { "$it 年" }).firstOrNull(),
        poster = pic,
        backdrop = backdrop,
        desc = desc,
        rating = rating,
        year = year,
        type = if (isTv) "series" else "movie",
        extra = id,
    )
}
