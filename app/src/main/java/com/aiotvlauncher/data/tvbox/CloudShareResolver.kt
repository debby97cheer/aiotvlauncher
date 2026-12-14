package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.ProviderStream
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.spider.SpiderProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private const val TAG = "CloudShare"

/**
 * 网盘**分享链接** → 可播直链。
 *
 * ## 为什么需要这一层
 *
 * 「夸克|推送 / 优惜|推送 / 迅雷|推送」这类搜索源，详情页给的 `vod_play_url` 是
 * `虎虎搜索$https://pan.quark.cn/s/2a4f262a6272` —— 这是转存/打开页，不是媒体文件。
 * 直接丢给播放器必然黑屏，交给普通 parses[] 解析服务也多半解不了。
 *
 * ## 怎么解
 *
 * 反编译订阅里的 spider.jar 可以确认：`com.github.catvod.spider.Pan` 是一个
 * **统一网盘分发器**，PanQuark / PanUC / PanBaidu … 全都继承它，共用一个
 * `playerContent(String flag, String id, List vipFlags)`：
 *
 *   - 按 **flag 里的中文网盘名** 分流：「阿里 / 夸克 / UC / 天翼 / 百度 / 光鸭 /
 *     移动 / 迅雷 / 123」；
 *   - 第二个参数 id 就是分享链接（内部按 `+` 拆成多段）；
 *   - 返回标准 playerContent JSON，可能还需要 parses[] 或本地代理。
 *
 * 订阅的 `flags` 只有视频平台（youku/qq/iqiyi…），没有网盘路由，所以宿主原来
 * 不会自动把这种链接交给 spider。这里显式补上，并且**复用 [SpiderProvider.streams]**
 * —— 播放头、parse=1、proxy://、随行请求头、parses[] 兜底那一整套都已实现，
 * 不需要再抄一遍。
 *
 * ## 前提与降级
 *
 * 网盘 spider 需要 Cookie 才能拿到真实下载地址，Cookie 由「配置中心」的扫码登录写入。
 * 没登录 / 运行时未加载 / 超时 / 返回空时，返回 [Outcome] 带上原因，调用方保留原分享链接
 * （播放器仍会尝试 parses[]），绝不假装解析成功。
 */
object CloudShareResolver {

    private const val RESOLVE_TIMEOUT_MS = 15_000L

    private data class Rule(val hosts: List<String>, val flag: String)

    /**
     * flag 必须是 `Pan.playerContent` 认识的中文关键词，写 "quark" / "uc" 不会命中任何分支。
     */
    private val RULES = listOf(
        Rule(listOf("pan.quark.cn", "quark.cn"), "夸克"),
        Rule(listOf("pan.uc.cn", "drive.uc.cn"), "UC"),
        Rule(listOf("alipan.com", "aliyundrive.com"), "阿里"),
        Rule(listOf("pan.baidu.com", "yun.baidu.com"), "百度"),
        Rule(listOf("cloud.189.cn"), "天翼"),
        Rule(listOf("pan.xunlei.com"), "迅雷"),
        Rule(listOf("123pan.com", "123pan.cn", "123684.com", "123865.com"), "123"),
        Rule(listOf("caiyun.139.com", "yun.139.com"), "移动"),
    )

    /**
     * 有**独立** playerContent 的网盘，优先用具体实现，不要用 Pan 基类。
     *
     * 反编译确认：`Pan.playerContent` 把 id 按 "+" 拆成数组交给各网盘实现，
     * 迅雷的 `X.J` 会连读 ids[0..4] —— 采集站给的裸分享链接只有 1 段，
     * 登录后就会 `ArrayIndexOutOfBoundsException: length=1; index=1`。
     * 而 `PanXunlei.playerContent` 是独立实现：id 不含 "+" 时把整个链接交给
     * `link()` 换直链，并自动附上登录态 headers，正好对上采集站给的格式。
     *
     * 注意别给这类实现传「分享ID+提取码」：它见到 "+" 会取 unpack 后的第 2 段当链接。
     */
    private val DIRECT_SPIDER = mapOf("迅雷" to "PanXunlei")

    /** 命中的网盘名；不是分享链接返回 null。 */
    fun flagFor(url: String): String? {
        val lower = url.lowercase()
        return RULES.firstOrNull { rule -> rule.hosts.any { lower.contains(it) } }?.flag
    }

    fun isShareLink(url: String): Boolean = flagFor(url) != null

    /**
     * 解析结果。失败时的 [reason] 优先用 spider 自己给的 msg
     * （例如「还未登录迅雷账号,请前往【配置中心】登录」），比宿主猜原因准确。
     */
    data class Outcome(val stream: ProviderStream? = null, val reason: String? = null)

    suspend fun resolve(url: String, name: String): Outcome = withContext(Dispatchers.IO) {
        val flag = flagFor(url) ?: return@withContext Outcome()

        // 多个 jar 里都可能有 Pan，优先精确名，退而求其次用任意 Pan* 子类
        // （它们继承同一个 playerContent，按 flag 分发，语义一致）。
        val preferred = DIRECT_SPIDER[flag]
        val handle = preferred?.let { want ->
            SpiderLoader.handles.firstOrNull { it.simpleName == want }
        } ?: SpiderLoader.handles.firstOrNull { it.simpleName == "Pan" }
            ?: SpiderLoader.handles.firstOrNull { it.simpleName.startsWith("Pan") }
        if (handle == null) {
            val why = "jar 运行时里没有 Pan spider（可能还没加载）"
            Log.w(TAG, "跳过 $flag 解析：$why")
            return@withContext Outcome(reason = why)
        }
        val direct = preferred != null && handle.simpleName == preferred
        Log.i(TAG, "$flag 用 ${handle.simpleName} 解析（${if (direct) "专用实现" else "Pan 基类"}）")

        val provider = SpiderProvider(handle, "cloudshare:$flag", "网盘解析", "")
        // 迅雷的鉴权头由 spider 内部单例持有，CloudShareApi 需要这个实例去反射取。
        val spiderInstance = handle.ensureInstance("")

        // 专用实现吃完整链接；Pan 基类要的是它自己浏览流程产出的多段 id，
        // 所以顺带试一次「分享ID+提取码」，两种都不行就如实降级。
        val ids = if (direct) listOf(url) else listOfNotNull(url, shortId(url)).distinct()
        var reason: String? = null
        for (id in ids) {
            // isEpisode=true + extra 里的 url/flag 会让 SpiderProvider.streams 直接进
            // playerContent，跳过 detailContent —— 我们手里已经有 id 了。
            val entry = ProviderEntry(
                id = id,
                title = name,
                type = "movie",
                extra = JSONObject()
                    .put("flag", flag)
                    .put("name", name)
                    .put("url", id)
                    .toString(),
                isEpisode = true,
            )
            val result = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                runCatching { provider.streams(entry).firstOrNull() }
                    .onFailure {
                        Log.w(TAG, "$flag 解析异常：${it.javaClass.simpleName} ${it.message}")
                    }
                    .getOrNull()
            } ?: continue
            // SpiderProvider 会把 playerContent 的 msg/errMsg 放在 note 里带出来
            result.note?.takeIf { it.isNotBlank() }?.let { reason = it }
            val outUrl = result.url.orEmpty()
            Log.i(TAG, "$flag 候选结果 url=$outUrl tag=${result.tag} note=${result.note}")
            val usable = outUrl.isNotBlank() && outUrl !in ids &&
                !isShareLink(outUrl) && outUrl.startsWith("http", ignoreCase = true)
            if (!usable) {
                // spider 只给了鉴权头、没给 url（三类网盘都这样）：说明它不知道要播
                // 分享里的哪个文件。用同一份登录态走官方分享接口补 file_id 再取直链。
                val direct = CloudShareApi.resolve(flag, url, result.headers, spiderInstance)
                if (direct != null) {
                    Log.i(TAG, "$flag 经分享接口拿到直链：${direct.url.take(120)}")
                    return@withContext Outcome(
                        stream = ProviderStream(
                            name = name,
                            url = direct.url,
                            tag = if (direct.url.contains(".m3u8", true)) "HLS" else "直链",
                            note = "网盘解析 · ${direct.note}",
                            headers = direct.headers,
                        ),
                    )
                }
                continue
            }
            Log.i(TAG, "$flag 解析成功（${handle.simpleName}，id=${id.take(50)}）：$outUrl")
            return@withContext Outcome(
                stream = result.copy(name = name, note = "网盘解析 · $flag"),
            )
        }
        val why = reason
            ?: "网盘 spider 没返回播放地址；请先在「配置中心」登录该网盘，或换一个可用的解析服务"
        Log.w(TAG, "$flag 没解出直链（试过 ${ids.size} 种 id 格式）：$why")
        return@withContext Outcome(reason = why)
    }

    /**
     * `https://pan.xunlei.com/s/VP56...?pwd=ty3k` → `VP56...+ty3k`。
     * 没有 `/s/` 或提取码时只给分享 ID；跟原 URL 完全相同就返回 null，避免重复请求。
     */
    private fun shortId(url: String): String? {
        val id = Regex("""/s/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: return null
        val pwd = Regex("""[?&]pwd=([^&#]+)""").find(url)?.groupValues?.get(1)
        val short = id + if (pwd.isNullOrBlank()) "" else "+$pwd"
        return short.takeIf { it != url }
    }

}
