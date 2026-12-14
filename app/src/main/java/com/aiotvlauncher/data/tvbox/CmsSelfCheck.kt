package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.providers.ProviderCatalog

/**
 * 采集源的调试自检：不打界面，结论一行一条写进 logcat。
 *
 * ## 为什么需要它
 *
 * 「采集站能不能用」在电视上没法靠点击验证：要先用遥控器进影视页、再进站点列表、
 * 再滚到某个站、再点进去，中间任何一步失败都会被误判成「采集源坏了」。
 * 而这个判断又特别重要——5.7.9 停掉 JS/Python 之后，采集站是覆盖面最大的可用路径。
 *
 * 这里走的是**和界面完全相同的代码路径**（[CmsSiteHub] → [CmsSiteProvider] →
 * [CmsApi]），逐步打印：接口是否响应、有几个分类、第一页几条、首条能否展开出剧集、
 * 取到的播放地址是什么。任一步失败就把该步的原因打出来，不用猜。
 *
 * 只在 debuggable 构建里被调用（见 `NextTvApp` 里的启动自检块），release 不跑。
 */
object CmsSelfCheck {

    private const val TAG = "CmsSelfCheck"

    /** 最多验几个站：一个能通就说明链路对，多验几个是为了看清失败率。 */
    private const val MAX_SITES = 3

    suspend fun run(): List<String> {
        val out = ArrayList<String>()
        val sites = CmsSiteHub.sites()
        if (sites.isEmpty()) {
            out += "没有采集站可验（订阅里没有 api.php 形态的站点）"
            return out
        }
        out += "采集站 ${sites.size} 个，验前 ${minOf(MAX_SITES, sites.size)} 个"

        for (provider in CmsSiteHub.providers().take(MAX_SITES)) {
            val name = provider.label
            // 1) 接口连通性
            val test = runCatching { provider.test() }
            val testMsg = test.fold({ it }, { "失败 · ${it.message}" })
            out += "[$name] 接口：$testMsg"
            if (test.isFailure) continue

            // 2) 目录（含本机固定加的「搜索」约定目录，这里只看真正的分类）
            val cats = runCatching { provider.catalogs() }.getOrDefault(emptyList())
            val real = cats.filter { it.id != "search" }
            out += "[$name] 目录：${real.size} 个（${real.take(4).joinToString("、") { it.name }}）"

            // 3) 第一页条目
            val catalog = real.firstOrNull() ?: ProviderCatalog("__all", "最新", key = "x")
            val page = runCatching { provider.entries(catalog, 1, null) }
            val items = page.getOrDefault(emptyList())
            out += "[$name] 第 1 页：${items.size} 条" +
                (items.firstOrNull()?.let { " · 首条「${it.title}」" } ?: " · ${page.exceptionOrNull()?.message ?: ""}")
            val first = items.firstOrNull() ?: continue

            // 4) 展开剧集 → 取流。电影没有分集，expand 返回空是正常的。
            val parts = runCatching { provider.expand(first) }.getOrDefault(emptyList())
            val target = parts.firstOrNull() ?: first
            out += "[$name] 展开：${parts.size} 集" + (parts.firstOrNull()?.group?.let { " · 线路「$it」" } ?: "")

            val streams = runCatching { provider.streams(target) }.getOrDefault(emptyList())
            val s = streams.firstOrNull()
            out += "[$name] 取流：" + when {
                s == null -> "没有取到播放地址"
                s.url.isNullOrBlank() -> "播放地址为空（tag=${s.tag}）"
                else -> "${s.tag} · ${s.url.take(64)}"
            }
        }
        return out
    }
}
