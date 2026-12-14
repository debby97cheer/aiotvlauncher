package com.aiotvlauncher.data.ext

/**
 * GitHub 直链的多线路候选表。
 *
 * 扩展生态（CloudStream 的 `.cs3`、Aniyomi 的 `.apk`、Zangetsu 的 `.js`）几乎全托管在
 * GitHub 上。真机上「安装 kav guru 等扩展失败、提示 connection closed」就是这条路的问题：
 *
 * - `raw.githubusercontent.com` 与 `objects.githubusercontent.com`（release 资产的实际落点）
 *   在国内会被 RST，TLS 建好就被对端关掉，OkHttp 只能转述成 `Connection closed`；
 * - 官方 release 的大文件还会二次跳到 `objects.githubusercontent.com`，镜像有时只代理了
 *   第一跳、第二跳照样断，表现出来就是"下载到一半 EOF"；
 * - 挂梯子本该解决，但**二进制下载以前根本没走设置里的代理**（见 `Http.getBytes`）。
 *
 * 所以这里不赌单一镜像：把能改写 raw / release 地址的公共镜像都排上，逐个试，
 * 任何一个通就返回。顺序上镜像在前——raw 直连在国内基本是白等一次超时。
 */
object GitHubMirror {

    private val RAW = Regex(
        "^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$",
    )

    /** 返回按优先级排好的候选地址，第一个失败就试下一个。 */
    fun candidates(url: String): List<String> {
        val m = RAW.find(url)
        if (m != null) {
            val (owner, repo, ref, path) = m.destructured
            return listOf(
                "https://gh-proxy.com/$url",
                "https://ghfast.top/$url",
                "https://raw.gitmirror.com/$owner/$repo/$ref/$path",
                // jsDelivr 只镜像仓库文件（release 资产不行），但它是唯一有正经 CDN 的一条
                "https://cdn.jsdelivr.net/gh/$owner/$repo@$ref/$path",
                "https://ghproxy.net/$url",
                // 原始地址放最后：人在境外、或挂了全局代理时它最快
                url,
            )
        }
        if (url.contains("github.com/") || url.contains("objects.githubusercontent.com/")) {
            return listOf(
                url,
                "https://gh-proxy.com/$url",
                "https://ghfast.top/$url",
                "https://ghproxy.net/$url",
            )
        }
        return listOf(url)
    }
}
