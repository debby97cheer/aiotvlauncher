package com.aiotvlauncher.data.drama

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.hongguo.HgCredentialStore
import com.aiotvlauncher.data.drama.hongguo.HgDanmaku
import com.aiotvlauncher.data.drama.hongguo.HgDetailV5
import com.aiotvlauncher.data.drama.hongguo.HgPlayback
import com.aiotvlauncher.data.drama.hongguo.HgResolveResult
import dev.openhongguo.ClientOptions
import dev.openhongguo.DiscoverOptions
import dev.openhongguo.EpisodeOptions
import dev.openhongguo.ErrorCode
import dev.openhongguo.NewReleaseQuery
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.OpenhongguoException
import dev.openhongguo.Playback
import dev.openhongguo.SearchOptions
import dev.openhongguo.SeriesSummary
import dev.openhongguo.ShortRankQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File

/**
 * 红果接口适配器。
 *
 * ## 播放：凭证驱动，已移除全部匿名取流逻辑
 * 旧版是「匿名播放」：本地造 device_id 直接取流，空响应就换设备重试
 * （SDK `deviceResets` + 原生身份轮换 + 设置页硬重置）。服务端对未授权身份
 * 统一回 `HTTP 200` + 0 字节，这些重试只会空转，最后甩出一句
 * 「匿名播放接口已被服务端关闭」——既不准确，用户也不知道下一步做什么。
 *
 * 现在 [resolve] 的唯一入口是 [HgPlayback]：
 * - 先向 [HgCredentialStore] 要有效凭证（账号登录态，或服务端签发的设备会话）；
 * - 没有凭证就不发取流请求，直接抛 `configError` 引导去登录；
 * - 凭证被拒则作废会话、提示重新登录；
 * - **不再回退 SDK 的匿名 `resolvePlayback`，不再自动换设备**。
 * - SDK 只保留用于 discover / search / episodes 等列表类接口（这些接口本身正常）。
 *
 * ## CENC
 * 播放媒体是加密 HEVC，`HgPlayback` 会解析模型里的 `decryptionKey` 填进
 * `DramaStream.drmKeyHex`，由播放器的在线解密链路消费；只拿 url 不给密钥会
 * 表现为 `Invalid NAL length` / `FAILED_RUNTIME_CHECK(1004)`。
 *
 * ## 超时
 * SDK 没暴露超时参数，列表类接口用 `guard()` 套 `withTimeoutOrNull` 防止弱网无限转圈。
 */
class OpenHongguoSource(private val context: Context) : DramaSource {

    override val label: String = "红果公开接口"

    private companion object {
        const val TAG = "DramaOHG"
        // 0.2.0 播放接口内部可能连做多次设备注册，超时放宽：普通接口 20s、播放 30s。
        const val TIMEOUT_MS = 20_000L
        const val TIMEOUT_PLAY_MS = 30_000L
        /** 搜索单次上限：搜索是「等结果」的交互，不做退避重试，超时就交空。 */
        const val SEARCH_TIMEOUT_MS = 8_000L
        const val PAGE_SIZE = 24

        /** 未授权：一个取流请求都没发，直接引导去登录。 */
        const val MSG_UNAUTHORIZED =
            "红果播放需要登录：请在「设置 → 片源接入 → 红果账号」导入登录凭证" +
                "（Cookie 或 sessionid）。未授权时不会发起播放请求。"

        /**
         * 设备会话被拒：服务端对新合成身份做质量评级，被拒时两种形态都空 200。
         * 这**与账号登录无关**（实测扫码登录前后都会出现），所以不能再让用户
         * 「重新登录」——那是误导。已经自动重新申请过，给可重试的明确提示即可。
         */
        const val MSG_REJECTED =
            "取流请求未被接受（服务端返回空响应）。这与账号登录无关，通常是设备会话被临时拒绝；" +
                "已自动重新申请，请点「重试」再试一次，或稍后再试。"
    }

    /** 懒创建：Client 构造会读设备档案，不该在 UI 线程做。 */
    @Volatile
    private var client: OpenhongguoClient? = null

    /** 凭证驱动的原生播放链路（身份凭证 + 播放专用签名）。走 HTTP，不走 SDK。 */
    private val nativePlayback: HgPlayback by lazy { HgPlayback(context.applicationContext) }

    /** 原生详情与全集目录引擎（官网 SSR + V5 preload/v1 + directory/all_items/v/，绕开 SDK 110001 错误）。 */
    private val nativeDetail: HgDetailV5 by lazy { HgDetailV5(context.applicationContext) }

    /** 原生时间轴弹幕引擎（POST /novel/commentapi/comment/list/{episodeId}/v1/）。 */
    private val nativeDanmaku: HgDanmaku by lazy { HgDanmaku(context.applicationContext) }

    override val supportsDanmaku: Boolean get() = true

    override suspend fun danmaku(
        seriesId: String,
        episodeId: String,
        durationMs: Long,
    ): List<com.aiotvlauncher.feature.player.DanmakuItem> =
        runCatching { nativeDanmaku.fetch(seriesId, episodeId, durationMs) }
            .onFailure { Log.w(TAG, "红果弹幕拉取失败 sid=$seriesId eid=$episodeId：${it.message}") }
            .getOrDefault(emptyList())

    /**
     * 随机机型指纹开关。SDK 若拒绝自定义 `Device`（`INVALID_OPTIONS`），
     * 就关掉它并重建 client，回退到 SDK 自带、验证过的默认机型模板。
     */
    @Volatile
    private var useRandomDevice = true

    private fun client(): OpenhongguoClient =
        client ?: synchronized(this) {
            client ?: run {
                // 0.1.0 的超时取消可能留下「档案已清空但没注册完」的半写文件。
                // 升级后主动识别并删掉，让 SDK 重新注册，用户无需再手动重置设备。
                ensureHealthyProfile()
                OpenhongguoClient.create(
                    context.applicationContext,
                    ClientOptions(
                        retryAttempts = 2,
                        // 播放已改走凭证驱动的原生链路；SDK 只用于列表类接口，
                        // 绝不能再让它匿名换设备去撞播放接口。
                        deviceResets = 0,
                        // 每次重建都换一套机型指纹；SDK 拒绝时自动回退默认。
                        device = if (useRandomDevice) randomDevice() else null,
                        logger = { msg -> Log.i(TAG, "SDK $msg") },
                    ),
                )
            }.also { client = it }
        }

    /**
     * 旧版本（0.1.0）在 `resetDevice()` 被超时取消时会留下一个不完整档案：
     * 文件还在，但缺注册下发的关键字段。0.2.0 的 `loadOrRegister` 读到它
     * 可能反复失败 —— 这正是「怎么重置都没用」的残留状态。
     * 这里只做校验（不写任何设备信息），不完整就删档让 SDK 重新注册。
     */
    private fun ensureHealthyProfile() {
        val f = profileFile()
        if (!f.isFile) return
        val healthy = runCatching {
            val j = JSONObject(f.readText())
            j.optString("device_id_str").isNotBlank() &&
                j.optString("install_id_str").isNotBlank()
        }.getOrDefault(false)
        if (!healthy) {
            Log.w(TAG, "匿名设备档案不完整，删除后重新注册：${f.name}")
            runCatching { f.delete() }
        }
    }

    /**
     * 每次重建 client 时随机挑一套机型指纹。
     *
     * **只填 brand / model，其余字段一律留空让 SDK 用默认值**。
     * 这不是偷懒：Go 侧会校验 `resolution` 必须是 `"height*width"`（`*` 分隔，
     * 默认 `1200*2670`）、`osVersion/osApi/build/dpi` 也有配套约束；
     * 5.7.56 曾自作主张填了 `"1440x3120"`，结果 SDK 每次调用都抛
     * `INVALID_OPTIONS: device resolution "1440x3120" is not height*width`，
     * 红果直接全挂。brand / model 是纯字符串，会写进 device_brand /
     * device_type / device_model 与 User-Agent，改这两个就足以让「换设备」
     * 真正换一套机型，同时完全复用 SDK 验证过的默认模板。
     */
    private fun randomDevice(): dev.openhongguo.Device {
        val candidates = listOf(
            "Xiaomi" to "23127PN0CG",
            "Xiaomi" to "M2012K11AC",
            "OPPO" to "PHT110",
            "vivo" to "V2309A",
            "HONOR" to "BVL-AN00",
            "samsung" to "SM-S9280",
        )
        val (brand, model) = candidates.random()
        return dev.openhongguo.Device(brand = brand, model = model)
    }

    /**
     * 纯网络退避重试：只对 `retryable == true` 且非 `configError` 的失败做有限次重试。
     *
     * 播放已完全交给凭证驱动的 [HgPlayback]，SDK 的 `deviceResets` 关成 0，
     * 这里只做**网络抖动**退避，不含任何换设备 / 重置档案动作。
     *
     * 非播放接口的 `ANONYMOUS_LIMITED` 由 `toDramaException(playback = false)` 翻成
     * 「接口暂时返回空结果」的可重试错误：在这里退避重试，不带 anonymousLimited 标记。
     * 播放接口不经过 `withRetry`。
     */
    private suspend fun <T> withRetry(
        attempts: Int = 2,
        playback: Boolean = false,
        block: suspend () -> T,
    ): T {
        var last: DramaException? = null
        for (round in 0..attempts) {
            try {
                return block()
            } catch (e: DramaException) {
                last = e
                // 内容下架 / 参数错 / 签名 / 需登录：换设备重试也没用，直接抛
                if (!e.retryable || e.configError || round == attempts) break
                val scope = if (playback) "播放" else "接口"
                Log.w(TAG, "[$scope] 可重试失败（第 ${round + 1} 次）：${e.message}")
                delay(400L)
            }
        }
        throw last ?: DramaException("请求失败，请稍后重试", retryable = true)
    }

    /**
     * SDK 真实设备档案路径（诊断展示 + 硬重置删档共用）。
     *
     * javap 确认 `OpenhongguoClient.create(Context, options)` 用的是
     * `getNoBackupFilesDir()` + `openhongguo/anonymous.json`；
     * 旧代码指向 `filesDir/openhongguo-anonymous.json`，按它删档 / 诊断全部落空。
     */
    fun profileFile(): File =
        File(context.applicationContext.noBackupFilesDir, "openhongguo/anonymous.json")

    override suspend fun test(): Result<String> = runCatching {
        val page = withRetry {
            guard(TIMEOUT_MS) { client().search("都市", SearchOptions(pageSize = PAGE_SIZE)) }
        }
        val first = page.items.firstOrNull()
        buildString {
            append("红果接口可用")
            if (first != null) {
                append(" · 示例：").append(first.title).append("（").append(first.episodeCount).append(" 集）")
            } else {
                append(" · 但搜索结果为空（可能被限流，可稍后重试）")
            }
        }
    }

    override suspend fun channels(): List<DramaChannel> = listOf(
        // 公开接口没有「频道 id」概念，用发现/上新/排行三个入口表达。
        // 这里的 id 只给 UI 用，不会发到服务端。
        DramaChannel("recommend", "推荐"),
        DramaChannel("new", "上新"),
        DramaChannel("hot", "热门"),
    )

    override suspend fun browse(
        channel: DramaChannel,
        page: Int,
        cursor: String?,
    ): DramaPage = when (channel.id) {
        "new" -> newReleases(page)
        "hot" -> hotRank(page)
        else -> recommend(cursor)
    }

    private suspend fun recommend(cursor: String?): DramaPage {
        val result = withRetry {
            guard(TIMEOUT_MS) { client().discover(DiscoverOptions(cursor = cursor)) }
        }
        return DramaPage(
            items = result.items.map { it.toSummary() },
            hasMore = result.hasMore,
            cursor = result.cursor,
        )
    }

    private suspend fun newReleases(page: Int): DramaPage {
        // NewReleaseQuery 只有 date / cursor，没有页码；短剧上新列表一两页就够，
        // 第二页起返回空让 UI 停止，避免无限翻。
        if (page > 1) return DramaPage(emptyList(), hasMore = false)
        val result = withRetry {
            guard(TIMEOUT_MS) { client().newReleases(NewReleaseQuery()) }
        }
        val items = result.items.mapNotNull { item ->
            item.seriesId?.takeIf { it.isNotBlank() }?.let { sid ->
                DramaSummary(
                    id = sid,
                    title = item.title,
                    cover = item.coverUrl,
                    description = item.description,
                    episodeCount = item.episodeCount,
                    sourceKey = "drama:ohg",
                )
            }
        }
        return DramaPage(items = items, hasMore = result.hasMore, cursor = result.cursor)
    }

    private suspend fun hotRank(page: Int): DramaPage {
        if (page > 1) return DramaPage(emptyList(), hasMore = false)
        val result = withRetry {
            guard(TIMEOUT_MS) { client().shortRank(ShortRankQuery()) }
        }
        val items = result.items.mapNotNull { r ->
            r.seriesId?.takeIf { it.isNotBlank() }?.let { sid ->
                DramaSummary(
                    id = sid,
                    title = r.title,
                    cover = r.coverUrl,
                    episodeCount = r.episodeCount,
                    sourceKey = "drama:ohg",
                )
            }
        }
        return DramaPage(items = items, hasMore = result.hasMore, cursor = result.cursor)
    }

    /**
     * 关键词搜索。
     *
     * **搜索路径不叠退避重试**。列表/详情慢一点用户能等，搜索是「输完词等结果」，
     * 原来这里是 `withRetry(attempts = 2)` × `guard(20s)`，SDK 内还有 `retryAttempts = 2`，
     * 单源最坏 3 × 20 = 60 秒；而全局搜索还要等所有短剧源 join，等于搜一部片先卡一分钟。
     * 现在失败就失败（返回空 → 其它源照常出结果），并把单次上限收到 [SEARCH_TIMEOUT_MS]。
     * 用户想重试点「重新搜索」即可，比让整页等 60 秒合理。
     */
    override suspend fun search(
        query: String,
        page: Int,
        filters: DramaFilters,
    ): DramaPage {
        val result = withRetry(attempts = 0) {
            guard(SEARCH_TIMEOUT_MS) {
                client().search(
                    query.trim(),
                    SearchOptions(pageSize = PAGE_SIZE, tab = filters.contentType),
                )
            }
        }
        return DramaPage(
            items = result.items.map { it.toSummary() },
            hasMore = result.hasMore,
            cursor = result.cursor,
        )
    }

    override suspend fun detail(seriesId: String): DramaSeries {
        // 优先走原生三层详情引擎（官网 SSR + V5 preload/v1 + directory/all_items/v/），彻底避开旧 SDK code 110001
        val native = withContext(Dispatchers.IO) {
            runCatching { nativeDetail.fetch(seriesId) }.getOrNull()
        }
        if (native != null) return native.series

        val s = withRetry { guard(TIMEOUT_MS) { client().getSeries(seriesId) } }
        return DramaSeries(
            id = s.id,
            title = s.title,
            cover = s.coverUrl,
            description = s.description,
            episodeCount = s.episodeCount,
            author = s.author,
            category = s.category,
            sourceKey = "drama:ohg",
        )
    }

    override suspend fun episodes(seriesId: String): List<DramaEpisode> {
        val native = withContext(Dispatchers.IO) {
            runCatching { nativeDetail.fetch(seriesId) }.getOrNull()
        }
        if (native != null && native.episodes.isNotEmpty()) return native.episodes

        val page = withRetry {
            guard(TIMEOUT_MS) { client().listEpisodes(seriesId, EpisodeOptions(pageSize = 200)) }
        }
        return page.items.map { e ->
            DramaEpisode(
                id = e.id,
                seriesId = e.seriesId.ifBlank { seriesId },
                number = e.number,
                title = e.title.ifBlank { "第 ${e.number} 集" },
                playable = e.playable,
                cover = e.coverUrl,
            )
        }
    }

    override suspend fun resolve(episodeId: String): List<DramaStream> = withContext(Dispatchers.IO) {
        val r = runCatching { nativePlayback.resolve(episodeId) }
            .onFailure { Log.w(TAG, "取流链路异常：${it.javaClass.simpleName} ${it.message}") }
            .getOrDefault(HgResolveResult(rejected = true))

        r.streams.takeIf { it.isNotEmpty() }?.let { return@withContext it }

        // 未授权 / 凭证被拒：给明确、可操作的提示。
        // 不再回退 SDK 匿名 resolvePlayback、不再换设备重试、不再说「接口已关闭」。
        Log.w(TAG, "播放被拒：${if (r.unauthorized) "未授权" else "凭证无效"}")
        throw DramaException(
            message = if (r.unauthorized) MSG_UNAUTHORIZED else MSG_REJECTED,
            // 真未授权 → 引导去设置页登录；会话被拒 → 给「重试」，不让用户白跑一趟登录。
            retryable = !r.unauthorized,
            configError = r.unauthorized,
        )
    }

    /** 设置页读取凭证状态、导入登录凭证、切换严格模式的入口。 */
    fun credentials(): HgCredentialStore = nativePlayback.credentialStore()

    /**
     * 退出登录 / 清除凭证（设置页入口）。
     *
     * 旧版这里叫「重置匿名设备」，做法是删档 + 重新匿名注册一遍，属于被移除的
     * 匿名播放逻辑。现在只做三件事：清账号凭证、清设备会话凭证、丢掉 SDK 实例，
     * **不会**自动再注册一台匿名设备——下一次播放会由凭证门禁给出明确提示。
     */
    suspend fun clearCredential(): Result<Unit> = withContext(Dispatchers.IO + NonCancellable) {
        runCatching {
            nativePlayback.credentialStore().clearAll()
            client = null
            val profile = profileFile()
            if (profile.exists() && !profile.delete()) {
                Log.w(TAG, "设备档案删除失败：${profile.absolutePath}")
            }
            Unit
        }.recoverCatching { t ->
            throw DramaException(
                "清除登录凭证失败：${t.message ?: t.javaClass.simpleName}",
                retryable = true,
                cause = t,
            )
        }
    }

    // ───────────────────── 内部：错误映射与超时 ─────────────────────

    /**
     * 统一出口：套超时 + 把 SDK 错误码翻译成 `DramaException`。
     *
     * `playback` 只用于给 `toDramaException()` 区分 `ANONYMOUS_LIMITED` 的两种文案
     * （播放接口 vs 列表接口），不参与超时逻辑。
     *
     * 映射思路（对齐官方 README 的错误表）：
     * - 网络/限流 → retryable
     * - 需要登录/被拒/签名问题 → configError（用户改配置或换源才有用）
     * - 内容下架/参数错 → 普通失败，提示语直接可读
     */
    private suspend fun <T> guard(
        timeoutMs: Long,
        playback: Boolean = false,
        block: suspend () -> T,
    ): T {
        val result = withTimeoutOrNull(timeoutMs) {
            runCatching { block() }
        }
        if (result == null) {
            throw DramaException("请求超时（${timeoutMs / 1000} 秒），请检查网络后重试", retryable = true)
        }
        result.onFailure { t ->
            // 自定义机型指纹没通过 SDK 校验：丢掉它、重建 client，用默认模板立刻重试一次。
            // 5.7.56 的 resolution 格式错误就是这样让红果所有请求直接挂掉的，
            // 这里做成自愈，保证任何 Device 校验差异都不会演变成「整个源不可用」。
            if (t is OpenhongguoException &&
                runCatching { t.code }.getOrNull() == ErrorCode.INVALID_OPTIONS &&
                useRandomDevice
            ) {
                Log.w(TAG, "自定义机型指纹被 SDK 拒绝，回退默认设备配置并重试")
                useRandomDevice = false
                client = null
                return guard(timeoutMs, playback, block)
            }
            if (t is DramaException) throw t
            if (t is OpenhongguoException) throw t.toDramaException(playback)
            throw DramaException("请求失败：${t.message ?: t.javaClass.simpleName}", retryable = true, cause = t)
        }
        return result.getOrThrow()
    }

    private fun OpenhongguoException.toDramaException(playback: Boolean = false): DramaException {
        val code: ErrorCode? = runCatching { this.code }.getOrNull()
        val raw = this.message.orEmpty()
        Log.w(TAG, "SDK 原始错误 code=$code message=$raw")
        // SDK 的 message 才带真实原因（429/403/验证码/签名/空响应体…）。旧版把 this.message
        // 丢了，用户永远只看到「设备被限流」。统一以「（接口信息：xxx）」附到文案末尾，
        // 截断到 120 字符避免刷屏。
        val info = raw.take(120).let { if (it.isBlank()) "" else "（接口信息：$it）" }
        return when (code) {
            ErrorCode.TRANSPORT -> DramaException("网络异常，请检查连接$info", retryable = true, cause = this)
            ErrorCode.RATE_LIMITED -> DramaException("请求过于频繁，稍后再试$info", retryable = true, cause = this)
            ErrorCode.ANONYMOUS_LIMITED -> if (playback) {
                // 不再宣称「匿名接口已被关闭」：空 200 的真实含义是这份身份凭证
                // 没被服务端接受，换设备重试没有意义，明确引导重新登录即可。
                DramaException(MSG_REJECTED + info, configError = true, cause = this)
            } else {
                // 列表类接口：ANONYMOUS_LIMITED 只是「空响应体」兜底码，不等于设备被限流。
                // 不带 anonymousLimited 标记、不触发任何重置，交给 withRetry 退避重试。
                DramaException(
                    "接口暂时返回空结果（可能是限流或服务端繁忙），已自动重试；若持续为空可切换分类或稍后再试$info",
                    retryable = true,
                    cause = this,
                )
            }
            ErrorCode.AUTHENTICATION_REQUIRED, ErrorCode.DEVICE_REJECTED ->
                DramaException(
                    "需要登录或登录凭证已失效，请到「设置 → 片源接入 → 红果账号」重新登录$info",
                    configError = true,
                    cause = this,
                )
            ErrorCode.SIGNATURE_REJECTED, ErrorCode.SIGNER_UNAVAILABLE ->
                DramaException("接口签名校验失败，请更新应用或重新登录$info", configError = true, cause = this)
            ErrorCode.CONTENT_UNAVAILABLE, ErrorCode.ALBUM_UNAVAILABLE ->
                DramaException("这部短剧已下架或不可访问$info", cause = this)
            ErrorCode.DRM_PROTECTED ->
                DramaException("这一集是加密内容，无法直接播放$info", cause = this)
            ErrorCode.CHALLENGE_REQUIRED ->
                DramaException("服务端要求身份验证，请先登录后再试$info", configError = true, cause = this)
            ErrorCode.PARAM_INVALID, ErrorCode.INVALID_OPTIONS ->
                DramaException("请求参数有误$info", cause = this)
            ErrorCode.END_OF_LIST ->
                DramaException("列表已到末尾$info", cause = this)
            ErrorCode.CANCELLED ->
                DramaException("请求被取消（通常是超时）$info", retryable = true, cause = this)
            else -> DramaException(
                "接口返回错误${code?.let { "（$it）" } ?: ""}$info",
                retryable = true,
                cause = this,
            )
        }
    }

    private fun SeriesSummary.toSummary() = DramaSummary(
        id = id,
        title = title,
        cover = coverUrl,
        description = description,
        episodeCount = episodeCount,
        author = author,
        category = category,
        sourceKey = "drama:ohg",
    )

    private fun Playback.toStreams(keyHex: String?): List<DramaStream> = streams.map { s ->
        DramaStream(
            quality = s.definition.ifBlank { s.quality.ifBlank { "默认" } },
            url = s.url,
            codec = s.codec,
            width = s.width,
            height = s.height,
            bitrate = s.bitrate,
            hls = s.hls,
            protected = protected,
            drmKeyHex = if (protected) keyHex else null,
            note = when {
                protected && keyHex != null -> "加密分集（已带密钥）"
                protected -> "加密分集（未取到密钥）"
                else -> null
            },
        )
    }
}
