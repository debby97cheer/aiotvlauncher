package com.aiotvlauncher.data.net

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * 图床 host → 站点根地址 的映射，用来给海报请求补对 Referer。
 *
 * 为什么需要：不少源把封面放在独立的图床域名上，而图床只认**主站**的 Referer。
 * 实测 MissAV 的封面在 `fourhoi.com`，用同源派生（`https://fourhoi.com/`）请求
 * 一律回 `403`，界面上就是「有片名、海报全灰」；换成 `https://missav.live/`
 * 立刻 200。Jav Guru / JavGG 也是同一套做法。
 *
 * 这里不做域名硬编码，而是由扩展源在返回条目时登记（站点 baseUrl + 封面 host），
 * 图片加载器再按 host 查表。表只存内存、有上限，进程重启自动重建。
 */
object PosterReferer {

    private const val MAX_ENTRIES = 256

    private val map = ConcurrentHashMap<String, String>()

    /** 记下「这张图来自哪个站点」。imageUrl 可以是空（列表页没封面时不影响）。 */
    fun remember(imageUrl: String?, siteUrl: String?) {
        val img = imageUrl.orEmpty().trim()
        val site = siteUrl.orEmpty().trim()
        if (img.isBlank() || site.isBlank()) return
        val host = runCatching { URI(img).host }.getOrNull()?.lowercase().orEmpty()
        if (host.isBlank() || host == "localhost" || host.startsWith("127.")) return
        if (!site.startsWith("http", true)) return
        if (map.size > MAX_ENTRIES) map.clear()
        map[host] = site.trimEnd('/') + "/"
    }

    /** 这个图床应该用哪个站点地址做 Referer；没登记过返回 null。 */
    fun forHost(host: String?): String? {
        val h = host?.lowercase().orEmpty()
        if (h.isBlank()) return null
        return map[h]
    }
}
