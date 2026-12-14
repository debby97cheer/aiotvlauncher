package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import android.util.Base64
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.DohDns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 红果「官网扫码登录后，只读拉取账号最近观看 + 收藏」的**协议层**，已接入短剧 Tab。
 *
 * ## 数据来源与边界
 * - 登录态来自 [HgCredentialStore.account] 的 `cookie`（完整官网 Cookie 串，含 sessionid）。
 * - 设备身份来自 [HgDeviceStore.register]（会发一次匿名注册请求）；失败则降级为本地随机
 *   `device_id`，并在 [statusText] 里说明云端很可能不可用。
 * - 三个端点全部走 `HOST` 的 **App 读取通道**（官网登录 Cookie 在这里绑定账号）：
 *   1. `GET /reading/user/info/v1/` —— 探测登录态，取 `data.user_id_str` / `name`
 *   2. `GET /reading/bookapi/read_history/list/v` —— 最近观看，分页取 `data.data_list[]`
 *   3. `GET /reading/bookapi/bookshelf/video/list/v?target_user_id=<uid>` —— 收藏，
 *      取 `data.video_shelf_info[]`
 * - 这是**只读**协议层：不发任何写接口、不改版本号、不碰现有文件。
 *
 * ## 签名实现状态
 * 参考 `AccountSigner.java` 与 `hongguo.cjs` 的等价实现，**按协议自研**（未复制其源码结构），
 * 逐头状态如下。本类只负责**账号只读数据**，不参与播放取流（那是 [HgSign] 的另一套签名）。
 *
 * | 头 | 状态 | 说明 |
 * |---|---|---|
 * | query 构造 | 已实现 | 固定字段 + 端点参数，按 key 排序，JS `encodeURIComponent` 语义编码 |
 * | `x-ss-req-ticket` / `ts` / `_rticket` | 已实现 | 用 [branchOf] 抖动 `_rticket` 直到分支为 0（最多 128 次） |
 * | `x-khronos` | 已实现 | 秒级时间戳 |
 * | `x-ladon` | **简化实现** | 账号通道为 `Base64(be32(khronos))`（**不是**播放专用 [HgSign] 里的 Ladon 算法） |
 * | `x-argus` | **简化实现** | 账号通道为 `Base64(le32(khronos))`（**不是**播放专用 [HgSign] 里的 Argus/protobuf 算法） |
 * | `x-gorgon` | 已实现（按协议重写） | RC4 变体 + 半字节交换 + 位反转，逻辑与参考实现等价 |
 * | `x-helios` | 已实现（按协议重写） | 34 轮 Long 变换 + MD5(hex) 派生表 |
 * | `x-medusa` | **未实现，故意不发送** | 见下 |
 *
 * ### 为什么 `x-medusa` 不实现
 * `buildMedusa` 依赖一整套黑盒字节运算：1024 字节 `SBOX` 常量表 + 自研 `AesV3`（按 khronos
 * 选表分支）+ `hashF13`（自定义 SHA-256-like 压缩，含 branch0/branch2 两套）+ `xmxor` +
 * `keyHash` + 多层 protobuf 编排。参考实现注释明确写「实测黑盒，勿改常量/位序 / byte-verified
 * with golden vectors」。在**不复制 GPL 常量数据、单文件、无法跑 golden vector** 的约束下，
 * 逐位复刻无法保证正确；硬写一个「看起来像但其实是错的」medusa 只会假装签名可用。
 * 而 2026-11-14 的实网验证已证明这条只读通道不校验 medusa（见下），缺它照样能拿到完整数据，
 * 因此继续**不发送 `x-medusa`**：补一个无法验证的黑盒只会增加维护成本，没有收益。
 *
 * ### 实网验证结论（2026-11-14，N1 盒子 / 5.7.79）
 * 本类最初按「签名栈可能不完整」写，装机实测后结论已明确：**`x-medusa` 对这条账号只读
 * 通道不是必需头**。用扫码登录得到的官网 Cookie，三个端点均返回 HTTP 200 且统一信封
 * `code=0`：`user/info/v1/` 2444B、`read_history/list/v` 92528B（111 条最近观看）、
 * `bookshelf/video/list/v` 3836B（30 条收藏）。
 * 所以 `x-ladon` / `x-argus` 的简化实现与缺失的 `x-medusa` 都不影响读取。
 * **不要**据此去补 medusa，更不要把这里的签名头套到播放取流接口（两套身份域与签名不同）。
 * 为便于后续定位，每个请求的 **HTTP 响应码 / 响应体长度 / 信封 code** 都会写进日志（脱敏）；
 * 若将来服务端改版开始校验 medusa，日志会先显示空 200 或非 0 业务码。
 *
 * ## 失败降级
 * - 全程 `runCatching`，任何异常都不抛到 UI；失败返回 `fromCloud=false` 的**空快照**并写日志。
 * - 设备注册失败 → 降级本地随机 `device_id`，继续尝试（探针价值），并在状态里说明。
 * - 探测端点失败 → `uid` 退而用 Cookie 内的 uid 或留空；收藏端点仍按可得的 uid 调用。
 * - 只要最近观看或收藏有一个端点信封通过，即认为云端可读并返回已解析数据；全部失败才降级空快照。
 *
 * ## 日志脱敏
 * TAG 固定 `HgAccountCloud`。**绝不打印 Cookie / token / sessionid / uid 的值**：Cookie 只打长度，
 * uid 只打尾号 4 位，响应体只打长度与信封 code，不打内容。服务端 message 会做数字打码。
 */
class HgAccountCloud(context: Context) {

    /** 最近观看条目（进度/时长单位毫秒）。 */
    data class WatchItem(
        val seriesId: String,
        val title: String,
        val cover: String,
        val episodeIndex: Int,
        val positionMs: Long,
        val durationMs: Long,
        val updatedAt: Long,
        val episodeCount: Int,
        val vid: String,
    )

    /**
     * 收藏条目，`collectedAt` 已统一成毫秒。
     *
     * 标题/封面按「服务端可能用的字段名」逐个兜底取，取不到就留空由 UI 显示占位文案，
     * 点进详情时仍会用内置红果源按 [seriesId] 补齐真实资料。
     */
    data class FavoriteItem(
        val seriesId: String,
        val collectedAt: Long,
        val title: String = "",
        val cover: String = "",
    )

    /** 一次只读拉取的快照；`fromCloud=false` 表示云端不可用（数据为空）。 */
    data class Snapshot(
        val uid: String,
        val name: String,
        val history: List<WatchItem>,
        val favorites: List<FavoriteItem>,
        val fromCloud: Boolean,
    )

    private companion object {
        const val TAG = "HgAccountCloud"
        const val HOST = "https://api5-normal-sinfonlinea.fqnovel.com"
        const val UA =
            "com.phoenix.read/72232 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
        const val ACCEPT = "application/json; charset=utf-8,application/x-protobuf"
        const val VERSION_CODE = "72232"
        const val VERSION_NAME = "7.2.2.32"

        const val PATH_PROFILE = "/reading/user/info/v1/"
        const val PATH_HISTORY = "/reading/bookapi/read_history/list/v"
        const val PATH_FAVORITES = "/reading/bookapi/bookshelf/video/list/v"

        const val MAX_PAGES = 10
        const val MAX_ROWS = 500

        const val HEX_UPPER = "0123456789ABCDEF"
        const val HEX_LOWER = "0123456789abcdef"
        const val SECONDS_PER_MILLIS = 1000L
    }

    private val app = context.applicationContext
    private val credentials = HgCredentialStore(app)
    private val random = SecureRandom()

    @Volatile
    private var status: String =
        if (credentials.account() != null) "已登录（尚未拉取云端）" else "未登录"

    /** 独立 OkHttp 客户端：不挂 NetProxy、不跟随重定向、直连 DoH DNS。 */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DohDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** 是否存在账号凭证（不校验云端是否已过期，仅判断凭证是否保存）。 */
    fun loggedIn(): Boolean = credentials.account() != null

    /** 给 UI 的状态文案：未登录 / 云端同步成功 / 云端不可用原因。 */
    fun statusText(): String = status

    /**
     * 阻塞式只读拉取；调用方自行切到 IO 线程。内部全程 `runCatching`，失败返回
     * `fromCloud=false` 的空快照并写日志，绝不抛异常到 UI。
     */
    fun load(): Snapshot = runCatching { loadInternal() }.getOrElse { e ->
        Log.w(TAG, "云端读取异常：${e.javaClass.simpleName} ${e.message?.take(80)}")
        failure("内部异常 ${e.javaClass.simpleName}")
    }

    // ---------------------------------------------------------------- 主流程

    private fun loadInternal(): Snapshot {
        val cookie = credentials.account()?.cookie.orEmpty()
        if (cookie.isBlank()) {
            status = "未登录 —— 请先在设置里扫码登录红果账号"
            Log.i(TAG, "未登录：没有账号 Cookie")
            return failure("未登录")
        }
        Log.i(TAG, "开始云端只读拉取（Cookie 长度 ${cookie.length}，只记长度不记值）")

        val id = identity()
        if (id.degraded) {
            Log.w(TAG, "设备注册失败，已降级本地随机 device_id，云端很可能不可用")
        }

        // 1) 探测登录态 + 取 uid / 昵称
        val probe = call(PATH_PROFILE, emptyMap(), id, cookie)
        val pd = probe.data
        var uid = ""
        var name = "红果用户"
        if (pd != null) {
            uid = pd.optString("user_id_str").ifBlank { pd.optString("user_id") }.trim()
            name = pd.optString("name").ifBlank {
                pd.optString("screen_name").ifBlank { pd.optString("username") }
            }.trim().ifBlank { "红果用户" }.take(40)
        }

        // 一致性校验：HgQrLogin.profile() 依赖它自己的内存 Cookie jar，新建实例无法复用
        // HgCredentialStore 里的 Cookie，因此这里用 Cookie 内的 uid 做校验；拿不到就跳过。
        val cookieUid = uidFromCookie(cookie)
        if (cookieUid.isNotEmpty() && uid.isNotEmpty() && cookieUid != uid) {
            Log.w(
                TAG,
                "账号 uid 尾号不一致：Cookie 内 ${cookieUid.takeLast(4)} / 云端 ${uid.takeLast(4)}；" +
                    "不阻断，按云端 uid 继续",
            )
        }
        if (uid.isEmpty()) {
            uid = cookieUid
            Log.w(TAG, "探测端点未返回 user_id_str（${probe.note}），uid 降级为 Cookie 内 uid 或空")
        }

        // 2) 最近观看（分页）
        val history = ArrayList<WatchItem>()
        var historyOk = false
        var historyNote = ""
        var offset = 0L
        var first = true
        var page = 0
        while (page < MAX_PAGES) {
            val extra = mapOf(
                "limit" to "0",
                "offset" to offset.toString(),
                "book_type" to "2",
                "full_field" to "false",
                "query_soft_deleted" to "false",
                "last_min_read_timestamp_ms" to "0",
                "is_first_load" to if (first) "true" else "false",
            )
            val reply = call(PATH_HISTORY, extra, id, cookie)
            val data = reply.data
            if (data == null) {
                historyNote = reply.note
                Log.w(TAG, "最近观看第 ${page + 1} 页失败：${reply.note}")
                break
            }
            historyOk = true
            val rows = data.optJSONArray("data_list")
            if (rows != null) {
                var i = 0
                while (i < rows.length() && history.size < MAX_ROWS) {
                    val raw = rows.optJSONObject(i)
                    if (raw != null && !flag(raw, "is_delete")) {
                        val sid = raw.optString("book_id_str")
                            .ifBlank { raw.opt("book_id")?.toString().orEmpty() }.trim()
                        if (sid.isNotEmpty()) {
                            history.add(
                                WatchItem(
                                    seriesId = sid,
                                    title = raw.optString("book_name").trim(),
                                    cover = raw.optString("thumb_url").trim(),
                                    episodeIndex = raw.optInt("vid_index", 0),
                                    positionMs = raw.optLong("current_play_position", 0L),
                                    durationMs = raw.optLong("duration", 0L),
                                    updatedAt = raw.optLong("read_timestamp_ms", 0L),
                                    episodeCount = raw.optInt("episode_cnt", 0),
                                    vid = raw.opt("vid")?.toString().orEmpty().trim(),
                                ),
                            )
                        }
                    }
                    i++
                }
            }
            if (!flag(data, "has_more")) break
            val next = data.optLong("next_offset", -1L)
            if (next <= offset) break
            offset = next
            first = false
            page++
        }

        // 3) 收藏
        val favorites = ArrayList<FavoriteItem>()
        var favoritesOk = false
        var favoritesNote = ""
        val favExtra = if (uid.isNotEmpty()) mapOf("target_user_id" to uid) else emptyMap()
        val favReply = call(PATH_FAVORITES, favExtra, id, cookie)
        val favData = favReply.data
        if (favData == null) {
            favoritesNote = favReply.note
            Log.w(TAG, "收藏拉取失败：${favReply.note}")
        } else {
            favoritesOk = true
            val rows = favData.optJSONArray("video_shelf_info")
            if (rows != null) {
                var i = 0
                while (i < rows.length() && favorites.size < MAX_ROWS) {
                    val raw = rows.optJSONObject(i)
                    if (raw != null) {
                        val sid = raw.optString("series_id").trim()
                        if (sid.isNotEmpty()) {
                            var t = raw.optLong("collect_time", 0L)
                            if (t in 1 until 100_000_000_000L) t *= 1000 // <1e11 视为秒
                            val title = raw.optString("title")
                                .ifBlank { raw.optString("series_name") }
                                .ifBlank { raw.optString("book_name") }
                                .ifBlank { raw.optString("name") }
                                .trim()
                            val cover = raw.optString("cover")
                                .ifBlank { raw.optString("cover_url") }
                                .ifBlank { raw.optString("thumb_url") }
                                .ifBlank { raw.optString("poster") }
                                .trim()
                            favorites.add(FavoriteItem(sid, t, title, cover))
                        }
                    }
                    i++
                }
            }
        }

        val readable = historyOk || favoritesOk
        if (!readable) {
            val reason = listOfNotNull(
                if (probe.data == null) "探测(${probe.note})" else null,
                if (!historyOk) "最近观看($historyNote)" else null,
                if (!favoritesOk) "收藏($favoritesNote)" else null,
            ).joinToString("；")
            return failure(reason)
        }

        status = buildString {
            append("云端同步成功（最近观看 ${history.size} 条 / 收藏 ${favorites.size} 条）")
            if (probe.data == null) append("；账号信息端点未通过（${probe.note}）")
            if (id.degraded) append("；设备注册失败已降级本地 device_id")
        }
        Log.i(
            TAG,
            "云端同步完成：history=${history.size} favorites=${favorites.size} " +
                "uid 尾号=${uid.takeLast(4)}",
        )
        return Snapshot(uid, name, history, favorites, true)
    }

    private fun failure(reason: String): Snapshot {
        status = "云端不可用：$reason"
        Log.w(TAG, "降级为本地空快照：$status")
        return Snapshot("", "", emptyList(), emptyList(), false)
    }

    // ------------------------------------------------------------ 设备身份

    private class Identity(
        val deviceId: String,
        val iid: String,
        val cdid: String,
        val osVersion: String,
        val osApi: Int,
        val model: String,
        val brand: String,
        val dpi: Int,
        val resolution: String,
        /** 设备注册是否失败（已降级本地随机身份）。 */
        val degraded: Boolean,
    )

    private fun identity(): Identity {
        val d = runCatching { HgDeviceStore(app).register() }.getOrNull()
        if (d != null) {
            val p = d.profile
            return Identity(
                deviceId = d.deviceId,
                iid = d.installId,
                cdid = UUID.randomUUID().toString(),
                osVersion = p.osVersion,
                osApi = p.osApi,
                model = p.model,
                brand = p.brand,
                dpi = p.dpi,
                resolution = p.resolutionStar,
                degraded = false,
            )
        }
        // 降级：与 HgDeviceStore 的固定机型保持一致，只把 device_id / iid 换成本地随机数字串。
        return Identity(
            deviceId = randomDigits(16),
            iid = randomDigits(16),
            cdid = UUID.randomUUID().toString(),
            osVersion = "16",
            osApi = 36,
            model = "25053RT47C",
            brand = "Redmi",
            dpi = 520,
            resolution = "1280*2772",
            degraded = true,
        )
    }

    private fun randomDigits(n: Int): String {
        val sb = StringBuilder()
        repeat(n) { sb.append(random.nextInt(10)) }
        return sb.toString().trimStart('0').ifEmpty { "1" }
    }

    // ------------------------------------------------------------ 云端请求

    private class Reply(
        val httpCode: Int,
        val bodyLen: Int,
        /** 信封校验通过后的 `data`；为 null 表示本次请求未通过。 */
        val data: JSONObject?,
        /** 本地生成的失败原因（不含任何凭证值）。 */
        val note: String,
    )

    /** 发一次 GET：签名 → 加 Cookie/基础头 → 执行 → 校验统一信封 → 记录响应码/长度。 */
    private fun call(
        path: String,
        extra: Map<String, String>,
        id: Identity,
        cookie: String,
    ): Reply {
        val signed = runCatching { sign(path, extra, id) }.getOrNull()
        if (signed == null) {
            Log.w(TAG, "[$path] 签名构造异常")
            return Reply(-1, 0, null, "签名构造异常")
        }
        val builder = Request.Builder()
            .url(signed.url)
            .header("Cookie", cookie)
        for ((k, v) in signed.headers) builder.header(k, v)
        val req = builder.get().build()
        return try {
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                val code = r.code
                val len = text.length
                if (!r.isSuccessful || text.isBlank()) {
                    Log.w(TAG, "[$path] HTTP $code 长度 $len")
                    return Reply(code, len, null, "HTTP $code / 长度 $len")
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root == null) {
                    Log.w(TAG, "[$path] HTTP $code 长度 $len 非 JSON")
                    return Reply(code, len, null, "响应非 JSON（长度 $len）")
                }
                val env = envelope(root)
                Log.i(
                    TAG,
                    "[$path] HTTP $code 长度 $len 信封 ${env.label} " +
                        "x-khronos=${signed.headers["x-khronos"]}",
                )
                Reply(code, len, if (env.ok) root.optJSONObject("data") else null, env.label)
            }
        } catch (e: Exception) {
            Log.w(TAG, "[$path] 请求异常：${e.javaClass.simpleName}")
            Reply(-1, 0, null, "网络异常 ${e.javaClass.simpleName}")
        }
    }

    private class Envelope(val ok: Boolean, val label: String)

    /** 统一信封：`code==0`（数字或字符串 "0"），`error_code/status_code` 为 0，`401` 视为登录过期。 */
    private fun envelope(root: JSONObject): Envelope {
        fun isZero(v: Any?): Boolean = when (v) {
            is Number -> v.toDouble() == 0.0
            is String -> v == "0"
            else -> false
        }
        fun name(v: Any?): String = (v?.toString().orEmpty()).replace(Regex("\\d{6,}"), "***").take(60)

        val code = root.opt("code")
        if (!isZero(code)) {
            val label = if (code?.toString() == "401") "登录过期(code=401)" else "code=${name(code)}"
            return Envelope(false, label)
        }
        for (scope in listOfNotNull(root, root.optJSONObject("data"))) {
            for (key in arrayOf("error_code", "status_code")) {
                if (scope.has(key) && !isZero(scope.opt(key))) {
                    val raw = scope.opt(key)
                    val label = if (raw?.toString() == "401") "登录过期($key=401)" else "$key=${name(raw)}"
                    return Envelope(false, label)
                }
            }
        }
        return Envelope(true, "code=0")
    }

    // ------------------------------------------------------------ 签名构造

    private class Signed(val url: String, val headers: LinkedHashMap<String, String>)

    /** 按协议生成最终 query（排序 + 编码）与尽力签名头；`x-medusa` 故意缺失。 */
    private fun sign(path: String, extra: Map<String, String>, id: Identity): Signed {
        val now = System.currentTimeMillis()
        val khronos = (now / SECONDS_PER_MILLIS).toInt()
        val rnd = IntArray(7) { random.nextInt() }

        // 固定设备/版本字段；端点参数补充进来；TreeMap 保证按 key 排序。
        val base = TreeMap<String, String>()
        base["ac"] = "wifi"
        base["aid"] = "8662"
        base["app_name"] = "novelread"
        base["version_code"] = VERSION_CODE
        base["version_name"] = VERSION_NAME
        base["device_platform"] = "android"
        base["os"] = "android"
        base["ssmix"] = "a"
        base["device_type"] = id.model
        base["device_brand"] = id.brand
        base["language"] = "zh"
        base["os_api"] = id.osApi.toString()
        base["os_version"] = id.osVersion
        base["manifest_version_code"] = VERSION_CODE
        base["resolution"] = id.resolution
        base["dpi"] = id.dpi.toString()
        base["update_version_code"] = VERSION_CODE
        base["channel"] = "update_64"
        base["iid"] = id.iid
        base["device_id"] = id.deviceId
        base["cdid"] = id.cdid
        extra.forEach { (k, v) -> base[k] = v }

        var ticket = now
        var query = ""
        var branch = -1
        for (n in 0 until 128) {
            ticket = now + n
            base["ts"] = khronos.toString()
            base["_rticket"] = ticket.toString()
            query = encodeQuery(base)
            branch = branchOf(query, khronos)
            if (branch == 0) break
        }
        if (branch != 0) {
            Log.w(TAG, "[$path] 128 次未找到 branch=0 的 _rticket（末次 branch=$branch），仍按原签名发出")
        }

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = UA
        headers["Accept"] = ACCEPT
        headers["sdk-version"] = "2"
        headers["passport-sdk-version"] = "50561"
        headers["x-xs-from-web"] = "0"
        headers["x-ss-req-ticket"] = ticket.toString()
        headers["x-tt-request-tag"] = "t=0;n=0"
        headers["x-khronos"] = khronos.toString()
        headers["x-ladon"] = Base64.encodeToString(be32(khronos), Base64.NO_WRAP)
        headers["x-argus"] = Base64.encodeToString(le32(khronos), Base64.NO_WRAP)
        headers["x-gorgon"] = xGorgon(query, khronos, rnd[0] ushr 16)
        headers["x-helios"] = helios(khronos, rnd[1])
        // x-medusa 未实现：见类注释。不伪造一个错误值，故意不发送。
        headers["x-tt-dt"] = ""

        Log.d(
            TAG,
            "[$path] 签名头就绪 khronos=$khronos branch=$branch " +
                "x-medusa=缺失(实网验证非必需) queryLen=${query.length}",
        )
        return Signed(HOST + path + "?" + query, headers)
    }

    // ------------------------------------------------------------ 签名原语

    private fun md5(b: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(b)

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val c = x.toInt() and 0xff
            sb.append(HEX_LOWER[c ushr 4]).append(HEX_LOWER[c and 15])
        }
        return sb.toString()
    }

    private fun hex2(v: Int): String =
        "" + HEX_LOWER[(v ushr 4) and 15] + HEX_LOWER[v and 15]

    private fun le32(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun be32(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    /** JS `encodeURIComponent` 语义：unreserved 原样，其余 `%XX` 大写。 */
    private fun encodeComponent(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val unreserved = (c in 0x41..0x5A) || (c in 0x61..0x7A) || (c in 0x30..0x39) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code || c == '*'.code
            if (unreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append(HEX_UPPER[c ushr 4]).append(HEX_UPPER[c and 15])
            }
        }
        return sb.toString()
    }

    private fun encodeQuery(values: Map<String, String>): String =
        values.entries.joinToString("&") { (k, v) ->
            "${encodeComponent(k)}=${encodeComponent(v)}"
        }

    private fun getIv(iv: Int, data: ByteArray): Int {
        var value = iv
        for (i in data.indices) {
            val b = data[i].toInt() and 0xff
            value = if ((i and 1) == 0) {
                (value ushr 4) xor value xor (value shl 6) xor b
            } else {
                ((value ushr 7) xor value xor (b or (value shl 12))).inv()
            }
        }
        return value
    }

    /** 签名分支；返回 0 才是 72232 账号通道采用的分支。GET 的 body 视为 16 个零字节。 */
    private fun branchOf(query: String, khronos: Int): Int {
        val q = Sm3.hash(query.toByteArray(Charsets.UTF_8))
        val bodyMd5 = ByteArray(16)
        val iv = getIv(getIv(getIv(0x20230928, q), bodyMd5), le32(khronos))
        val low = iv and 15
        return low - ((low * 171) shr 9) * 3
    }

    private fun reverseBits(value: Int): Int {
        var result = 0
        for (i in 0..7) result = (result shl 1) or ((value shr i) and 1)
        return result
    }

    private fun rc4Gorgon(data: IntArray, key: IntArray): IntArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + key[i % key.size]) and 0xff
            s[i] = s[j]
        }
        var i = 0
        j = 0
        val out = IntArray(data.size)
        for (at in data.indices) {
            i += 1
            val x = s[i]
            j += x
            val y = s[j and 0xff]
            s[i] = y
            out[at] = data[at] xor s[(y + y) and 0xff]
        }
        return out
    }

    /** 按协议重写的 72232 `x-gorgon`（RC4 变体 + 半字节交换 + 位反转）。 */
    private fun xGorgon(query: String, khronos: Int, random: Int): String {
        val queryMd5 = md5(query.toByteArray(Charsets.UTF_8))
        val input = IntArray(20)
        for (i in 0..3) input[i] = queryMd5[i].toInt() and 0xff
        // GET：body 为空 → input[4..7] 保持 0；input[8..11] 为 cookie hash 位，保持 0。
        val sdk = 67503104
        input[12] = sdk and 0xff
        input[13] = (sdk ushr 8) and 0xff
        input[14] = (sdk ushr 16) and 0xff
        input[15] = (sdk ushr 24) and 0xff
        val be = be32(khronos)
        for (i in 0..3) input[16 + i] = be[i].toInt() and 0xff

        val key = intArrayOf(
            0x4a, 0x40, 0x16, (random ushr 8) and 0xff,
            0x47, 0x6c, 0x01, random and 0xff,
        )
        val out = rc4Gorgon(input, key)
        for (i in out.indices) {
            val value = ((out[i] ushr 4) or (out[i] shl 4)) and 0xff
            val next = if (i + 1 < out.size) out[i + 1] else out[0]
            out[i] = ((reverseBits((next xor value) and 0xff) xor 20).inv()) and 0xff
        }
        val sb = StringBuilder("8404")
        intArrayOf(random and 0xff, (random ushr 8) and 0xff, 0x40, 0x01)
            .forEach { sb.append(hex2(it)) }
        out.forEach { sb.append(hex2(it)) }
        return sb.toString()
    }

    /** 按协议重写的 72232 `x-helios`（34 轮 Long 变换 + MD5 hex 派生表）。 */
    private fun helios(khronos: Int, random: Int): String {
        val data = ByteArray(8)
        val rle = le32(random)
        System.arraycopy(rle, 0, data, 0, 4)
        data[4] = '8'.code.toByte()
        data[5] = '6'.code.toByte()
        data[6] = '6'.code.toByte()
        data[7] = '2'.code.toByte()
        val ascii = hex(md5(data)).toByteArray(Charsets.US_ASCII)
        val words = LongArray(4)
        for (i in 0..3) {
            for (k in 0..7) {
                words[i] = words[i] or ((ascii[i * 8 + k].toLong() and 0xffL) shl (k * 8))
            }
        }
        val table = LongArray(35)
        val fifo = java.util.ArrayDeque<Long>()
        fifo.add(words[2])
        fifo.add(words[3])
        table[0] = words[0]
        var b0 = words[0]
        var b8 = words[1]
        for (i in 0..33) {
            var x8 = java.lang.Long.rotateRight(b8, 8) + b0
            x8 = x8 xor i.toLong()
            val gen = x8
            x8 = x8 xor java.lang.Long.rotateRight(b0, 61)
            table[i + 1] = x8
            b0 = x8
            b8 = fifo.removeFirst()
            fifo.add(gen)
        }

        val text = "$khronos-1588093228-8662".toByteArray(Charsets.US_ASCII)
        val paddedLength = ((text.size + 1 + 15) / 16) * 16
        val pad = ByteArray(paddedLength)
        pad.fill((16 - text.size % 16).toByte())
        System.arraycopy(text, 0, pad, 0, text.size)

        val output = ByteArrayOutputStream()
        output.write(rle, 0, 4)
        var at = 0
        while (at < pad.size) {
            var a = 0L
            var b = 0L
            for (k in 0..7) {
                a = a or ((pad[at + k].toLong() and 0xffL) shl (k * 8))
                b = b or ((pad[at + 8 + k].toLong() and 0xffL) shl (k * 8))
            }
            for (i in 0..33) {
                b = table[i] xor (a + java.lang.Long.rotateRight(b, 8))
                a = b xor java.lang.Long.rotateRight(a, 61)
            }
            for (k in 0..7) {
                output.write((a ushr (k * 8)).toInt() and 0xff)
            }
            for (k in 0..7) {
                output.write((b ushr (k * 8)).toInt() and 0xff)
            }
            at += 16
        }
        return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    // ------------------------------------------------------------ 解析辅助

    /** 布尔字段可能是 true/false、1/0、"true"/"1"。 */
    private fun flag(o: JSONObject, key: String, def: Boolean = false): Boolean {
        if (!o.has(key) || o.isNull(key)) return def
        return when (val v = o.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v == "1" || v.equals("true", ignoreCase = true)
            else -> def
        }
    }

    /** 从完整官网 Cookie 串里尽量解析 uid（用于一致性校验 / 探测失败时兜底）。 */
    private fun uidFromCookie(cookie: String): String {
        val patterns = arrayOf("(?:^|;\\s*)uid=(\\d{6,30})", "(?:^|;\\s*)user_id=(\\d{6,30})")
        for (p in patterns) {
            val m = Regex(p, RegexOption.IGNORE_CASE).find(cookie)
            if (m != null) return m.groupValues[1]
        }
        return ""
    }
}
