package com.aiotvlauncher.data.spider

import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 站点自检：解释「jar 已就绪，但点进去 0 条目」到底是谁的问题。
 *
 * ## 为什么需要它
 *
 * spider 站点返回空列表有四种完全不同的原因，处置方式也完全不同：
 *
 * 1. **站点开了浏览器验证（WAF）**：HTTP 200，但正文是「系统安全验证」这类 JS 挑战页。
 *    纯 HTTP 的 spider 永远解析不到条目，换 App、换 jar、重装都没用，只能换站。
 *    实测 `枫叶电影` 的 `分类url`（`cd-zj.com/cupfox-list/…`）就是这种：页面 6.6KB、
 *    0 个 `<li>`；而它的 `主页url`（`/label/qq.html`）是正常的 34KB、19 个 `<li>`。
 * 2. **域名已经挂了**：`UnknownHostException` / 证书握手失败 / 超时。
 *    实测 `布卡｜影视` 的 `m.ycblcw.com` 直接 0 字节，`枫叶电影1` 的
 *    `guan-feng.com` TLS 握手失败。
 * 3. **站点改版**：能打开、有正文，但 DOM 结构和规则里写的对不上 → 解析出 0 条。
 * 4. **分类下确实没内容**：正常空列表。
 *
 * 这四种在界面上以前都长成同一句「这个目录暂时没有内容，点『刷新』再试一次」，
 * 用户只能反复点刷新。这里用一次廉价探测（单个 GET，9 秒预算）把它们分开，
 * 结论直接给到空状态文案里。
 *
 * 只对**声明了规则型 ext** 的站点生效（rule 型 spider 才有 `分类url` / `主页url`），
 * 其它类型直接返回 null，界面回落到原来的通用文案。
 */
object SiteDiagnostics {

    private const val TAG = "SiteDiag"

    /** 浏览器验证页的特征串。命中任一即可判定「不是列表页」。 */
    private val WAF_MARKERS = listOf(
        "系统安全验证",
        "安全验证",
        "人机验证",
        "访问验证",
        "请完成验证",
        "滑动验证",
        "验证码",
        "Just a moment",
        "cf-browser-verification",
        "cf-chl",
        "Attention Required",
        "Checking your browser",
    )

    /** ext 里可能承载「列表页地址」的键，按优先级排。 */
    private val URL_KEYS = listOf(
        "分类url", "分类URL", "categoryUrl",
        "主页url", "主页URL", "homeUrl",
        "搜索url", "搜索URL",
    )

    /**
     * 探测一次并返回人话结论；返回 null 表示「这个站点没有可探测的规则地址」，
     * 调用方应回落到通用文案。
     */
    suspend fun probe(site: TvBoxSite): String? = withContext(Dispatchers.IO) {
        val ext = parseExt(site.ext) ?: return@withContext null
        val template = URL_KEYS.firstNotNullOfOrNull { key ->
            ext.optString(key).trim().takeIf { it.startsWith("http", ignoreCase = true) }
        } ?: return@withContext null

        val url = buildListUrl(template, ext)
        runCatching { Http.getText(url, timeoutMs = 9_000) }
            .fold(
                onSuccess = { body -> classifyBody(body) },
                onFailure = { classifyError(it, url) },
            )
    }

    private fun parseExt(raw: String?): JSONObject? {
        val text = raw?.trim().orEmpty()
        if (!text.startsWith("{")) return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /**
     * 把规则模板里的占位符换掉。
     *
     * 规则型 spider 的模板长这样：
     * `https://site/cupfox-list/{cateId}-{area}--{class}-----{catePg}---{year}.html`
     * 分类 id 取 ext 的「分类」字段（`腾讯$5#电视剧$2…` → 5），取不到就按 1 试。
     */
    private fun buildListUrl(template: String, ext: JSONObject): String {
        val categories = ext.optString("分类").trim()
        val firstId = categories
            .substringBefore('#')
            .substringAfterLast('$')
            .filter { it.isDigit() }
            .ifBlank { "1" }
        return template
            .replace("{cateId}", firstId)
            .replace("{catePg}", "1")
            .replace("{pg}", "1")
            .replace("{area}", "")
            .replace("{class}", "")
            .replace("{year}", "")
            .replace("{by}", "")
            .replace("{lang}", "")
            .replace("{letter}", "")
            .replace("{keyword}", "")
    }

    private fun classifyBody(body: String): String {
        val trimmed = body.trim()
        val marker = WAF_MARKERS.firstOrNull { trimmed.contains(it, ignoreCase = true) }
        return when {
            marker != null ->
                "站点返回的是「$marker」拦截页，不是影片列表 —— 它开了浏览器验证，" +
                    "纯 HTTP 的 spider 取不到内容（换 App / 重装都没用，只能换站）。"
            trimmed.length < 240 ->
                "站点只回了 ${trimmed.length} 字节的空页面，分类地址已经失效。"
            !trimmed.startsWith("<") ->
                "站点返回的不是网页（可能是 JSON 错误或跳转），spider 解析不出条目。"
            else ->
                "分类页能打开（${trimmed.length / 1024} KB），但解析出 0 条 —— " +
                    "站点改版后规则对不上了。"
        }
    }

    private fun classifyError(raw: Throwable, url: String): String {
        val root = SpiderLoader.unwrapInvocation(raw)
        val host = url.substringAfter("://").substringBefore('/')
        val message = root.message.orEmpty()
        // Http 那层对非 2xx 是 `RuntimeException("HTTP 404")`，状态码能直接读出来。
        val code = Regex("HTTP (\\d{3})").find(message)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            root is UnknownHostException ->
                "域名解析失败（$host）—— 这个站已经不存在了。"
            root is SSLException ->
                "HTTPS 握手失败（$host）—— 站点证书过期或域名已停用。"
            root is SocketTimeoutException ->
                "请求超时（$host）—— 站点响应太慢或已不可达。"
            code == 404 -> "站点的分类地址 404（$host）—— 站点改版或栏目已删。"
            code == 403 || code == 401 -> "站点拒绝访问（HTTP $code，$host）—— 有防盗链或地区限制。"
            code != null && code >= 500 -> "站点服务端报错（HTTP $code，$host）。"
            code != null -> "站点返回 HTTP $code（$host）。"
            else -> "连不上站点（$host）：${message.ifBlank { root.javaClass.simpleName }}"
        }
    }
}
