package com.aiotvlauncher.data.net

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http

/**
 * GitHub / raw 的「直连优先、失败换镜像」取数层。
 *
 * 国内直连 `raw.githubusercontent.com`、`api.github.com` 经常被墙或超时，
 * 而 `github.com` 本身往往还行。这里把三种常用加速镜像串成一条链：
 * 直连 → gh-proxy → ghproxy.net → ghfast，谁先成功用谁。
 *
 * 镜像只对 GitHub 系域名生效：用户自己的域名（采集站、短剧站）不该被改写，
 * 否则等于把请求交给第三方，既慢又有日志风险。
 */
object MirrorHttp {

    private const val TAG = "MirrorHttp"

    /** 镜像前缀（顺序即优先级）。都只接受完整 URL 拼在后面。 */
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://ghfast.top/",
    )

    /** 这个地址值不值得走镜像。 */
    fun mirrorsFor(url: String): List<String> {
        val lower = url.lowercase()
        val isGithub = lower.contains("githubusercontent.com") ||
            lower.contains("api.github.com") ||
            lower.contains("github.com/")
        if (!isGithub) return listOf(url)
        return buildList {
            add(url)
            // api.github.com 有些镜像不代理，仍然试一遍，失败就算了
            MIRRORS.forEach { m -> add(m + url) }
        }
    }

    /** 直连 → 镜像依次尝试，全失败才抛最后一个异常。 */
    suspend fun getText(
        url: String,
        timeoutMs: Int = 8_000,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): String {
        var last: Throwable? = null
        val candidates = mirrorsFor(url)
        for ((i, target) in candidates.withIndex()) {
            val r = runCatching { Http.getText(target, timeoutMs = timeoutMs, proxy = proxy, headers = headers) }
            r.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            last = r.exceptionOrNull()
            // 只有"确实还有镜像可试"时才提这句，否则普通地址失败会误报成"换镜像"
            if (i == 0 && candidates.size > 1) {
                Log.i(TAG, "直连失败，换镜像：${url.take(80)}（${last?.message}）")
            }
        }
        throw last ?: IllegalStateException("取不到内容：$url")
    }

    /** GitHub API 的 JSON 请求（带 Accept 头，避免被拒）。 */
    suspend fun githubApi(path: String, timeoutMs: Int = 15_000): String =
        getText(
            "https://api.github.com$path",
            timeoutMs = timeoutMs,
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28",
            ),
        )

    /** raw 文件地址（带分支）。 */
    fun rawUrl(repo: String, branch: String, path: String): String =
        "https://raw.githubusercontent.com/$repo/${branch.ifBlank { "main" }}/$path"
}
