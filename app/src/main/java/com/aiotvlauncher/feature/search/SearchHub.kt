package com.aiotvlauncher.feature.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.CmsApi

/**
 * 搜索页点结果后要跳到影视页的详情页，两个 Tab 之间没有直接引用，
 * 所以用一个待处理项传递：搜索页写入，影视页消费后立刻清空。
 */
object SearchHub {
    var pending by mutableStateOf<CmsApi.Item?>(null)
        private set

    /**
     * 「我的」页点条目时要求跳过详情页、片源就绪就直接进播放器。
     * 详情页仍作为搜索片源的执行场所，但 autoPlay 时会被全屏加载层盖住。
     */
    var autoPlay by mutableStateOf(false)
        private set

    fun open(item: CmsApi.Item, playDirect: Boolean = false) {
        pending = item
        autoPlay = playDirect
    }

    fun consume(): CmsApi.Item? {
        val value = pending
        pending = null
        autoPlay = false
        return value
    }

    /** 全局搜索点中短剧：跨 Tab 直达详情页（短剧 id 不是 CmsApi.Item）。 */
    var pendingDrama by mutableStateOf<String?>(null)
        private set

    fun openDrama(seriesId: String) {
        pendingDrama = seriesId
    }

    fun consumeDrama(): String? {
        val value = pendingDrama
        pendingDrama = null
        return value
    }

    /**
     * 全局搜索点中「扩展源」结果：带着关键词直接进那个源的浏览页。
     *
     * 不直接取流的原因：扩展源的条目可能是"剧"，要先展开成剧集；统一进浏览页
     * （它本身就有选集/取流的能力），行为与用户从 影视 → 源设置 点进去一致。
     */
    var pendingProvider by mutableStateOf<Pair<String, String>?>(null)
        private set

    fun openProvider(providerKey: String, query: String) {
        pendingProvider = providerKey to query
        pendingProviderEntry = null
    }

    fun consumeProvider(): Pair<String, String>? {
        val value = pendingProvider
        pendingProvider = null
        return value
    }

    /**
     * 全局搜索点中「扩展源」的**某一条**结果：带着这一条直开，
     * 不再退化成"进源里再搜一次、让用户自己翻"。
     *
     * 与 [openProvider] 的区别只在粒度：那个是"这个源里有这个词"，这个是"就是这一条"。
     */
    var pendingProviderEntry by mutableStateOf<Pair<String, com.aiotvlauncher.data.providers.ProviderEntry>?>(null)
        private set

    fun openProviderEntry(providerKey: String, entry: com.aiotvlauncher.data.providers.ProviderEntry) {
        pendingProviderEntry = providerKey to entry
        pendingProvider = null
    }

    fun consumeProviderEntry(): Pair<String, com.aiotvlauncher.data.providers.ProviderEntry>? {
        val value = pendingProviderEntry
        pendingProviderEntry = null
        return value
    }
}
