package com.aiotvlauncher.data.ext

import android.content.Context
import com.aiotvlauncher.data.providers.LiveRepository
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.providers.SourceProvider
import com.aiotvlauncher.data.tvbox.TvBoxStore

/** 扩展地址解析 + 已加载扩展 → SourceProvider。 */
object ExtensionHub {

    fun url(): String {
        val raw = ProviderHub.extensionUrl.trim().ifBlank { TvBoxStore.config?.ext.orEmpty() }.trim()
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://", true)) return raw
        val base = TvBoxStore.baseUrl.takeIf { it.startsWith("http") }
        return runCatching { LiveRepository.resolve(base, raw) }.getOrDefault(raw)
    }

    suspend fun loadAll(context: Context): Result<Int> {
        ExtensionLoader.init(context)
        val address = url()
        if (address.isBlank()) {
            ExtensionLoader.status = "未配置扩展地址"
            return Result.success(0)
        }
        return ExtensionLoader.load(address, force = true)
    }

    fun providerFor(h: ExtensionLoader.Handle): SourceProvider = when (h.abi) {
        ExtensionLoader.Abi.CLOUDSTREAM -> CloudStreamProvider(h)
        ExtensionLoader.Abi.ANIYOMI -> AnimeSourceProvider(h)
        else -> ExtensionProvider(h)
    }

    /**
     * CloudStream 的扩展走 [CloudStreamProvider]（真宿主 ABI + suspend 反射），
     * 其余生态（Aniyomi/Mihon/LNReader）暂时仍走 JSON 骨架 [ExtensionProvider]。
     */
    fun providers(): List<SourceProvider> =
        ExtensionLoader.handles.filter { it.instance != null }.map { h ->
            val p = providerFor(h)
            com.aiotvlauncher.data.diag.LogFacade.d("ExtRoute", "扩展 ${h.simpleName} abi=${h.abi} -> ${p.javaClass.simpleName}")
            p
        }
}
