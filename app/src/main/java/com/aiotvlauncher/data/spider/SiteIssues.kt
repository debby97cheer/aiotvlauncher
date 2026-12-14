package com.aiotvlauncher.data.spider

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 站点「上次为什么打不开」的落盘记忆。
 *
 * ## 为什么要把失败记下来
 *
 * `jar 已就绪` 只说明**类对上了**，不代表这个站真能出内容。实测里最常见的一类是
 * `Jpys`（金牌┃影视）：它的 spider 把 ext 当 base url 用，而订阅里这条站点
 * **没有 ext**，于是它拿空串去请求、拿到 0 字节、再拿去 `JSONObject()` 解 ——
 * 抛 `JSONException: End of input at character 0 of`。用户看到的只是点进去报错。
 *
 * 这些结论以前只能等用户点进去、看完 toast 才知道。列表上有 200+ 个站点，
 * 挨个点一遍不现实。所以这里把**每次真实调用**的结果记下来：
 *
 *  - 成功 → 清掉（站点恢复了，标签自动回到干净的「已就绪」）；
 *  - 失败 → 存一句短原因（[shortOf]），卡片上直接显示。
 *
 * 判定来自真实调用而不是静态猜测：不写 ext 也能活的 spider 很多（域名写死在 dex 里），
 * 按「有没有 ext」静态判一遍会制造大量假警报。**只有真失败过才标**。
 *
 * ## 为什么不放在 Compose State 里
 *
 * 和 [SpiderCrashGuard] 同一套做法：存储本身是普通 Map（要在 IO 线程安全读写），
 * UI 侧 `remember(SiteIssues.revision)` 就能在变化时刷新，不必把 data 层改成 State。
 * 只在「存的值真的变了」时才 `revision++`，避免翻页连续失败导致反复重组。
 */
object SiteIssues {

    private const val TAG = "SiteIssues"
    private const val PREF = "nexttv_site_issues"
    private const val K_ISSUES = "issues"
    private const val SEP = "\u0001"

    /** 最多记多少个站点：订阅里 jar 站通常几十个，200 足够，超出按时间淘汰。 */
    private const val MAX_ENTRIES = 200

    /** 卡片宽度只放得下一行，超过这个长度就截断（全文在点击后的提示里）。 */
    private const val MAX_SHORT = 42

    @Volatile
    private var app: Context? = null

    /** 只用于「启动后再读盘」，不持有 Activity 引用。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 一条失败记录：发生时间 + 卡片用的短原因。 */
    private class Entry(val at: Long, val short: String)

    /** siteKey → Entry。LinkedHashMap 的插入序 = 「最近失败」序，超限时淘汰第一个。 */
    private val issues = LinkedHashMap<String, Entry>()

    /** 变更计数，给 Compose 读。 */
    var revision by mutableIntStateOf(0)
        private set

    /**
     * 冷启动只做「记住 Context + 丢一个后台读盘」，**不阻塞主线程**。
     *
     * 站点列表要等订阅解析完才出现，读盘一定能赶上；读完之后 `revision++`
     * 让已经显示的列表再补上故障标签。
     */
    fun init(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        scope.launch {
            val raw = runCatching {
                ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getStringSet(K_ISSUES, emptySet()).orEmpty()
            }.getOrDefault(emptySet())
            synchronized(issues) {
                issues.clear()
                // 按时间戳从旧到新插入，保证「超出上限时淘汰最旧的」是确定的
                raw.mapNotNull { line ->
                    val parts = line.split(SEP)
                    if (parts.size < 3) return@mapNotNull null
                    val at = parts[0].toLongOrNull() ?: return@mapNotNull null
                    // 短原因里理论上不会出现 SEP，但用 drop(2) 兜住，避免格式演进时丢字
                    at to (parts[1] to parts.drop(2).joinToString(""))
                }.sortedBy { it.first }.forEach { (at, pair) ->
                    if (pair.first.isNotBlank()) issues[pair.first] = Entry(at, pair.second)
                }
            }
            if (synchronized(issues) { issues.isNotEmpty() }) revision++
        }
    }

    /**
     * 记一次失败。
     *
     * [message] 允许很长（spider 原始异常可能带整段 JSON），这里统一压成一句短话：
     * 卡片只需要「一句话说清是哪种坏法」，细节在日志和点击提示里。
     */
    fun record(siteKey: String, message: String) {
        if (siteKey.isBlank()) return
        val short = shorten(message)
        val changed = synchronized(issues) {
            val old = issues.remove(siteKey)
            // 重新 put 到末尾：插入序即「最近失败」序
            issues[siteKey] = Entry(System.currentTimeMillis(), short)
            while (issues.size > MAX_ENTRIES) {
                val oldest = issues.keys.firstOrNull() ?: break
                issues.remove(oldest)
            }
            old?.short != short
        }
        if (!changed) return
        Log.i(TAG, "记录失败：$siteKey → $short")
        revision++
        persist()
    }

    /** 成功一次就清掉：修好之后标签应当自己恢复干净。 */
    fun clear(siteKey: String) {
        if (siteKey.isBlank()) return
        val removed = synchronized(issues) { issues.remove(siteKey) != null }
        if (!removed) return
        Log.i(TAG, "清除失败记录：$siteKey")
        revision++
        persist()
    }

    /** 上次失败的一句话原因；没失败过返回 null。 */
    fun shortOf(siteKey: String): String? =
        synchronized(issues) { issues[siteKey]?.short }?.takeIf { it.isNotBlank() }

    fun clearAll() {
        val had = synchronized(issues) { issues.isNotEmpty().also { issues.clear() } }
        if (!had) return
        revision++
        persist()
    }

    /**
     * 把一句长异常压成卡片能放的一句话。
     *
     * 顺序有讲究：先认「空响应 / 缺 ext」这类**最常见且最能指向处置**的，
     * 再退到网络类，都不匹配就截断原文 —— 不猜原因，只报事实。
     */
    private fun shorten(message: String): String {
        val text = message.trim()
        val known = when {
            text.contains("End of input at character 0") ||
                text.contains("返回空内容") ||
                text.contains("JSONException") && text.contains("character 0") ->
                "接口返回空内容（多为订阅缺 ext 或域名失效）"
            text.contains("ConnectException") || text.contains("UnknownHostException") ->
                "连不上站点（域名失效或被拦截）"
            text.contains("SocketTimeoutException") || text.contains("timeout", true) ->
                "请求超时（站点慢或不通）"
            text.contains("SSL") || text.contains("Cert") -> "HTTPS 证书/握手失败"
            text.contains("NetworkOnMainThreadException") -> "宿主线程调用姿势错误（请反馈）"
            else -> ""
        }
        if (known.isNotEmpty()) return known
        // 去掉括号里的长解释，只留主干（`Xxx.method → 原因`）
        val core = text.substringBefore("（")
            .substringAfter("→ ", text)
            .replace(Regex("\\s+"), " ")
            .trim()
        return when {
            core.isEmpty() -> "未知错误"
            core.length > MAX_SHORT -> core.take(MAX_SHORT) + "…"
            else -> core
        }
    }

    private fun persist() {
        val ctx = app ?: return
        val snapshot = synchronized(issues) {
            issues.entries.map { (key, e) -> "${e.at}$SEP$key$SEP${e.short}" }.toSet()
        }
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putStringSet(K_ISSUES, snapshot).apply()
        }
    }
}
