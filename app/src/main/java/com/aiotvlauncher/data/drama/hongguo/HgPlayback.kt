package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.DramaStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * 原生取流的**结果**。区分「没授权」和「授权了但被拒」，调用方才能给准确提示，
 * 而不是一律甩一句「接口被关闭」。
 */
internal data class HgResolveResult(
    val streams: List<DramaStream> = emptyList(),
    /** 没有任何有效凭证，一个取流请求都没发。 */
    val unauthorized: Boolean = false,
    /** 有凭证但服务端全部返回空 200 —— 凭证已不可信。 */
    val rejected: Boolean = false,
)

/**
 * 红果播放链路：**凭证驱动**，不再匿名取流。
 *
 * ## 端点（踩过的坑，别改回去）
 * | 端点 | 状态 |
 * |---|---|
 * | `GET  /reading/bookapi/video_tab/multi_video_model/v1/` | 现行主路径 |
 * | `POST /novel/player/multi_video_model/v1/` | legacy，gzip body，备用 |
 * | `POST /novel/player/video_model/v1/` | 已停服，一律空 |
 *
 * ## 与旧版的根本区别
 * 旧版是「匿名 + 身份轮换」：本地造身份，空 200 就换 3 台再试。现在：
 * 1. 先向 [HgCredentialStore] 要凭证，**没有凭证不发取流请求**；
 * 2. 没有凭证时最多做**一次**设备注册，把它当作「向服务端申请会话凭证」；
 *    服务端不下发 token 就是申请失败 = 未授权；
 * 3. 请求头只带**设备注册时服务端下发**的会话 Cookie。官网账号 Cookie 属于
 *    `hongguoduanju.com`，注入 `api5-normal-*.fqnovel.com` 会被判身份不一致 → 空 200
 *    （5.7.77 扫码登录后播不了的直接原因）；账号凭证只用于门禁判定与严格模式。
 * 4. 服务端会对新合成的设备会话做质量评级，被拒时两种形态都空 200。此时作废会话并
 *    **重新申请**最多 [MAX_SESSION_TRIES] 次（有上限，不是无脑换设备空转），全失败才报错。
 *
 * ## CENC 内容密钥（2026-11-14，参考 hgonly / hongguo-android-cast 的协议说明）
 * 播放模型下发的媒体是 **CENC 加密的 HEVC**。只拿 url 不给密钥，
 * ExoPlayer 会报 `Invalid NAL length` / `ERROR_CODE_FAILED_RUNTIME_CHECK(1004)`，
 * 看起来像「编码不兼容」，其实是没解密。密钥藏在每档 `encrypt_info.spade_a`
 * （base64url 结构），由 [HgSpade.deriveKeyHex] 还原成 32 位 hex 填进
 * [DramaStream.drmKeyHex]；`kid` 只是 CENC 的 Key ID，**不能当密钥**。
 * `bytevc2 / bvc2` 档位标准解码器解不了，直接剔除。下游
 * `DramaEpisodeQueue → DramaStreamProxy` 做在线 AES-CTR 解密。
 */
internal class HgPlayback(context: Context) {

    private companion object {
        const val TAG = "DramaOHG"

        const val PATH_TAB = "/reading/bookapi/video_tab/multi_video_model/v1/"
        const val PATH_POST = "/novel/player/multi_video_model/v1/"

        /** 设备会话被拒时最多重新申请几次（重新申请凭证，不是同一身份反复空转）。 */
        const val MAX_SESSION_TRIES = 2

        const val ACCEPT = "application/json; charset=utf-8,application/x-protobuf"

        /** 播放接口要求的版本号；query 与 UA 必须一致（2026-11-11 实测，否则 200+0 字节）。 */
        const val PLAYBACK_VERSION_CODE = "74332"
        const val PLAYBACK_VERSION_NAME = "7.4.3.32"

        /**
         * 播放接口专用的 UA：机型/系统版本必须与设备注册时上报的画像一致，
         * 版本号必须等于 [PLAYBACK_VERSION_CODE]。抄成一整条常量而不是从
         * profile 拼，是因为服务端对 UA 结构（Cronet/TTNetVersion 段）也做校验。
         */
        const val PLAYBACK_UA = "com.phoenix.read/74332 (Linux; U; Android 15; zh_CN; " +
            "25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 " +
            "QuicVersion:c67e9834 2025-09-08)"

        const val DAFAULT_UA = "com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; " +
            "25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 " +
            "QuicVersion:c67e9834 2025-09-08)"

        val HOSTS = listOf(
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )

    }

    private val credentials = HgCredentialStore(context.applicationContext)
    private val devices = HgDeviceStore(context.applicationContext)

    fun credentialStore(): HgCredentialStore = credentials

    /** 已验证能取到流的设备，短时复用，避免连播每集都重新申请凭证。 */
    @Volatile
    private var proven: HgDeviceStore.Device? = null

    @Volatile
    private var ua: String = DAFAULT_UA

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 与详情接口 HgWebCatalog 对齐：用 DohDns（IPv4 优先 + 补 A 记录）。
            // 注：红果空 200 主要是服务端按出口 IP/会话质量拒绝（换网络可复现），
            // 这里统一 DNS 只是与详情接口保持一致，不是空 200 的根治手段。
            .dns(com.aiotvlauncher.data.net.DohDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(16, TimeUnit.SECONDS)
            .build()
    }

    fun resolve(videoId: String): HgResolveResult {
        val id = videoId.trim()
        if (id.isEmpty() || !id.all(Char::isDigit)) {
            Log.w(TAG, "取流跳过：分集 id 不是纯数字（${id.take(12)}）")
            return HgResolveResult(rejected = true)
        }

        // 1) 凭证门禁：没有有效凭证时，最多申请一次「设备会话凭证」。
        //    严格模式（仅允许账号登录）下不会去申请，直接判未授权。
        if (!credentials.isAuthorized()) {
            if (!acquireSession()) {
                Log.w(TAG, "未授权：没有登录凭证，且设备会话申请失败")
                return HgResolveResult(unauthorized = true)
            }
        }

        // 2) 一套固定身份依次试三种形态；被拒就作废会话、重新申请一台（有上限）。
        //
        // 顺序是踩出来的（参考实现 0.7.18 的组合矩阵，2026-10~11 上游反复横跳）：
        //   a. 注册身份 + 六头签名（11-02 起的主路）
        //   b. 注册身份 + 六头签名走 video_tab GET（形态不同，参数也不同）
        //   c. 只带注册身份、不带签名（10-27 那版的口径，留作最后兜底）
        repeat(MAX_SESSION_TRIES) { round ->
            val device = proven?.takeIf { it.fresh() } ?: register()
            if (device == null) {
                Log.w(TAG, "设备会话申请失败（第 ${round + 1} 次）")
                proven = null
                return@repeat
            }
            ua = device.userAgent()
            Log.i(TAG, "取流身份 device_id=${device.deviceId.take(4)}**** iid=${device.installId.take(4)}**** " +
                "cookie=${device.cookie.length}B cdid=${device.cdid.take(4)}****")

            // 0) v5 手机取流协议（hongguoTV 现行主路，真机已验证能播）——优先尝试。
            //    新域名 sinfonlinea + player/v1 + gzip + 三头签名；与老六头协议是两套，
            //    老协议全空 200 时这一路仍能出五档。
            HgPlaybackV5.player(http, id, device.deviceId, device.installId, device.cdid)?.let { r ->
                adopt(r.raw, id).takeIf { it.isNotEmpty() }?.let {
                    return HgResolveResult(streams = finish(device, r.route, it))
                }
            }
            HgPlaybackV5.videoTab(http, id, device.deviceId, device.installId, device.cdid)?.let { r ->
                adopt(r.raw, id).takeIf { it.isNotEmpty() }?.let {
                    return HgResolveResult(streams = finish(device, r.route, it))
                }
            }

            attemptPostSigned(device, id)?.let { return HgResolveResult(streams = finish(device, "post-signed", it)) }
            attemptTab(device, id)?.let { return HgResolveResult(streams = finish(device, "tab+sign6", it)) }
            attemptPostPlain(device, id)?.let { return HgResolveResult(streams = finish(device, "post", it)) }

            Log.w(TAG, "设备会话#${round + 1} 未被接受（三种形态均空 200），重新申请")
            proven = null
            credentials.invalidateSession()
        }
        Log.w(TAG, "取流失败：$id（已重新申请 $MAX_SESSION_TRIES 次设备会话）")
        return HgResolveResult(rejected = true)
    }

    /** 向服务端申请设备会话凭证；只有明确下发 token 才算成功。 */
    private fun acquireSession(): Boolean {
        if (credentials.requireAccountOnly) return false
        val d = register() ?: return false
        return credentials.saveSession(d.deviceId, d.token, d.cookie).also { ok ->
            if (ok) proven = d
        }
    }

    private fun finish(
        device: HgDeviceStore.Device,
        route: String,
        streams: List<DramaStream>,
    ): List<DramaStream> {
        proven = device
        credentials.saveSession(device.deviceId, device.token, device.cookie)
        Log.i(TAG, "取流成功[$route]：${streams.size} 档 ${streams.first().quality} | " +
            if (streams.any { !it.drmKeyHex.isNullOrBlank() }) "已带内容密钥（走解密链路）" else "无内容密钥（直连）")
        return streams
    }

    private fun register(): HgDeviceStore.Device? = devices.register()?.also {
        ua = it.userAgent()
    }

    // ------------------------------------------- 主路：注册身份 + 六头签名（POST）

    /**
     * 当前主路：`POST /novel/player/multi_video_model/v1/`，**注册身份 + 六头签名**。
     *
     * 依据（参考实现 0.7.18/0.7.19，2026-10~11 实测）：
     * - 只带 4 个头（Khronos/Ladon/Argus/Req-Ticket）时服务端一律 `HTTP 200 + 0 字节`，
     *   必须 Argus / Ladon / Gorgon / Helios / Medusa / Khronos 六头齐全；
     * - UA 的版本号必须等于 query 里的 `version_code`，机型/系统要与注册画像一致；
     * - `_rticket` 要抖动到 `branchOf(query, body, ts) == 0`，其它分支（1/2）服务端不认；
     * - body 是**明文 JSON**，不要 gzip（gzip 后签名用的 body 与 Content-Encoding
     *   容易和服务端的校验口径对不上）。
     */
    private fun attemptPostSigned(device: HgDeviceStore.Device, id: String): List<DramaStream>? {
        // 上游在不同时期认不同的签名组合，这里按「最可能 → 最保守」依次试：
        //  SIX_REAL  : 真 Argus/Ladon + Gorgon/Helios/Medusa（六头全真，覆盖 10-22 与 11-02 两版口径）
        //  FOUR_REAL : 只发真 Argus/Ladon（sign_playback 的口径）
        //  SIX_STUB  : sign6 原样（argus/ladon 为时间戳占位，10-27 那版）
        for (mode in SignMode.entries) {
            attemptPostSigned(device, id, mode)?.let { return it }
        }
        return null
    }

    private enum class SignMode { SIX_REAL, FOUR_REAL, SIX_STUB }

    private fun attemptPostSigned(
        device: HgDeviceStore.Device,
        id: String,
        mode: SignMode,
    ): List<DramaStream>? {
        val payload = JSONObject()
            .put(
                "biz_param",
                JSONObject()
                    .put("detail_page_version", 0)
                    .put("device_level", 3)
                    .put("disable_digg_stat", false)
                    .put("need_all_video_definition", true)
                    .put("need_mp4_align", false)
                    .put("use_os_player", false)
                    .put("use_server_dns", false)
                    .put("video_platform", 1024),
            )
            .put("mixed_video_id_map", JSONObject().put("1004", JSONArray().put(id)))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val khronos = System.currentTimeMillis() / 1000
        val ticketBase = System.currentTimeMillis()

        for (host in HOSTS) {
            val api = "https://$host$PATH_POST"
            var target = api
            var ticket = ticketBase
            // 抖动 _rticket 直到 branch == 0：另外两种分支服务端直接返回空。
            for (offset in 0 until 128) {
                ticket = ticketBase + offset
                target = "$api?${encode(playbackQuery(device, khronos, ticket))}"
                if (HgSign6.branchOf(target, payload, khronos) == 0) break
            }
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", PLAYBACK_UA)
                .header("Accept", ACCEPT)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("x-ss-req-ticket", ticket.toString())
                .header("sdk-version", "2")
                .header("x-xs-from-web", "0")
                .apply { signHeaders(mode, target, payload, khronos).forEach { (k, v) -> header(k, v) } }
                .header("x-tt-dt", "")
                .header("x-tt-store-region", "cn")
                .header("x-tt-store-region-src", "did")
                .post(payload.toRequestBody("application/json; charset=UTF-8".toMediaType()))
                .build()
            exec(req, host, "post+${mode.name}")?.let { return it }
        }
        return null
    }

    /**
     * 按模式拼签名头。
     *
     * - SIX_REAL：以 sign6 的六头为底，再用 [HgSign] 的真实 Argus/Ladon 覆盖掉占位值；
     * - FOUR_REAL：只用 [HgSign]（真 Argus/Ladon + X-SS-STUB，早期 sign_playback 口径）；
     * - SIX_STUB：sign6 原样。
     */
    private fun signHeaders(
        mode: SignMode,
        target: String,
        payload: ByteArray,
        khronos: Long,
    ): Map<String, String> {
        val six = HgSign6.sign(target, payload, khronos)
        return when (mode) {
            SignMode.SIX_STUB -> six
            SignMode.FOUR_REAL -> HgSign.headers(
                query = target.substringAfter('?', ""),
                body = payload,
                ts = khronos,
            )
            SignMode.SIX_REAL -> LinkedHashMap(six).apply {
                // 用真实实现覆盖 sign6 的占位 argus/ladon（key 大小写不敏感，这里统一小写）
                HgSign.headers(target.substringAfter('?', ""), payload, khronos).forEach { (k, v) ->
                    put(k.lowercase(), v)
                }
            }
        }
    }

    /**
     * 兜底：只带注册身份、不带签名（2026-10-27 那版上游的口径）。
     * 上游偶尔会放宽成这套，保留它能让"刚修完又变"的时间窗内仍能播。
     */
    private fun attemptPostPlain(device: HgDeviceStore.Device, id: String): List<DramaStream>? {
        val payload = JSONObject()
            .put(
                "biz_param",
                JSONObject()
                    .put("detail_page_version", 0)
                    .put("device_level", 3)
                    .put("disable_digg_stat", false)
                    .put("need_all_video_definition", true)
                    .put("need_mp4_align", false)
                    .put("use_os_player", false)
                    .put("use_server_dns", false)
                    .put("video_platform", 1024),
            )
            .put("mixed_video_id_map", JSONObject().put("1004", JSONArray().put(id)))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val khronos = System.currentTimeMillis() / 1000
        val ticket = System.currentTimeMillis()
        for (host in HOSTS) {
            val target = "https://$host$PATH_POST?${encode(playbackQuery(device, khronos, ticket))}"
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", PLAYBACK_UA)
                .header("Accept", ACCEPT)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("x-ss-req-ticket", ticket.toString())
                .header("sdk-version", "2")
                .header("x-xs-from-web", "0")
                .apply { headersWithCredential(device).forEach { (k, v) -> header(k, v) } }
                .post(payload.toRequestBody("application/json; charset=UTF-8".toMediaType()))
                .build()
            exec(req, host, "post")?.let { return it }
        }
        return null
    }

    // ------------------------------------------ 次路：video_tab GET + 六头签名

    private fun attemptTab(device: HgDeviceStore.Device, id: String): List<DramaStream>? {
        val now = System.currentTimeMillis()
        val ts = now / 1000
        val query = baseQuery(device, "73932", "7.3.9.32", now).apply {
            put("ts", ts.toString())
            put("video_id", id)
            put("video_id_type", "0")
            put("device_level", "1")
            put("need_all_video_definition", "1")
            put("need_mp4_align", "0")
            put("use_os_player", "0")
            put("video_platform", "1024")
            put("source", "0")
            put("from_video_id", "")
        }
        for (host in HOSTS) {
            val api = "https://$host$PATH_TAB"
            var encoded = ""
            var ticket = now
            // tab 形态按上游口径「避开 branch == 1 即可」，不必强求 0。
            for (offset in 0 until 32) {
                ticket = now + offset
                query["_rticket"] = ticket.toString()
                encoded = encode(query)
                if (HgSign6.branchOf("$api?$encoded", null, ts) != 1) break
            }
            val req = Request.Builder()
                .url("$api?$encoded")
                .header("User-Agent", ua73932())
                .header("Accept", ACCEPT)
                .header("x-ss-req-ticket", ticket.toString())
                .header("sdk-version", "2")
                .header("x-xs-from-web", "0")
                .header("passport-sdk-version", "50561")
                .header("x-ss-dp", "8662")
                .apply { HgSign6.sign("$api?$encoded", null, ts).forEach { (k, v) -> header(k, v) } }
                .header("x-tt-dt", "")
                .header("x-tt-store-region", "cn")
                .header("x-tt-store-region-src", "did")
                .header("x-tt-request-tag", "t=0;n=0")
                .apply { headersWithCredential(device).forEach { (k, v) -> header(k, v) } }
                .get()
                .build()
            exec(req, host, "tab+sign6")?.let { return it }
        }
        return null
    }

    /** 播放请求的 query：设备字段必须与注册画像一致，且带齐新版要求的 8 个扩展字段。 */
    private fun playbackQuery(
        device: HgDeviceStore.Device,
        khronos: Long,
        ticket: Long,
    ): TreeMap<String, String> {
        val p = device.profile
        return TreeMap<String, String>().apply {
            put("ac", "wifi")
            put("aid", "8662")
            put("app_name", "novelread")
            put("channel", "update_64")
            put("device_brand", p.brand)
            put("device_id", device.deviceId)
            put("device_platform", "android")
            put("device_type", p.model)
            put("dpi", p.dpi.toString())
            put("iid", device.installId)
            put("language", "zh")
            put("manifest_version_code", PLAYBACK_VERSION_CODE)
            put("os", "android")
            put("os_api", p.osApi.toString())
            put("os_version", p.osVersion)
            put("resolution", p.resolutionStar)
            put("ssmix", "a")
            put("update_version_code", PLAYBACK_VERSION_CODE)
            put("version_code", PLAYBACK_VERSION_CODE)
            put("version_name", PLAYBACK_VERSION_NAME)
            // 2026-11 起播放接口要求的扩展字段，缺了同样空 200。
            put("host_abi", "arm64-v8a")
            put("dragon_device_type", "phone")
            put("pv_player", PLAYBACK_VERSION_CODE)
            put("compliance_status", "0")
            put("need_personal_recommend", "1")
            put("player_so_load", "1")
            put("is_android_pad_screen", "0")
            put("ts", khronos.toString())
            put("_rticket", ticket.toString())
        }
    }

    /**
     * 取流 API 只带**设备注册时服务端下发**的会话 Cookie。
     *
     * 官网扫码登录的 Cookie 属于 `hongguoduanju.com`，注入 App 取流接口
     * （`api5-normal-*.fqnovel.com`）会被判身份不一致 → 空 200。5.7.77 扫码登录后
     * 播不了就栽在这里。账号凭证只用于门禁判定与严格模式，不进这条路。
     * 视频 CDN 请求头仍只有 UA（带 Referer / 多余头会 403）。
     */
    private fun headersWithCredential(device: HgDeviceStore.Device): Map<String, String> {
        // 优先用「这台设备注册时服务端下发的 Cookie」。
        //
        // 之前这里读的是 credentials.session()，那是*上一次*会话的 Cookie。
        // 一旦本轮走了 register()（重新注册设备，或进程重启后 proven 丢失），
        // query 里的 device_id 是新设备的、Cookie 是旧设备的，两者对不上，
        // 服务端直接返回空 200 —— 界面上就是「设备会话被临时拒绝」，重试也永远失败。
        // 只有降级到没有 Cookie 的请求时，才退回会话缓存（兼容旧凭证）。
        val own = device.cookie
        val cookie = own.ifBlank { credentials.session()?.cookie.orEmpty() }
        if (cookie.isBlank()) {
            Log.w(TAG, "取流请求不带 Cookie（设备 ${device.deviceId.take(4)}**** 未下发）")
            return emptyMap()
        }
        if (own.isBlank()) Log.w(TAG, "取流使用会话缓存 Cookie（与当前设备可能不一致）")
        return mapOf("Cookie" to cookie)
    }

    private fun exec(req: Request, host: String, route: String): List<DramaStream>? {
        return try {
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful || text.isBlank()) {
                    Log.w(TAG, "取流[$route] ${host.substringBefore('.')}：HTTP ${r.code} 长度 ${text.length}")
                    return null
                }
                val streams = adopt(text, req.url.queryParameter("video_id") ?: "")
                if (streams.isEmpty()) {
                    Log.w(TAG, "取流[$route] ${host.substringBefore('.')}：有响应但解析不出档位（${text.length}B）")
                    null
                } else {
                    streams
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "取流[$route] ${host.substringBefore('.')} 异常：${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    // --------------------------------------------------------------- 解析

    /**
     * 兼容三种模型嵌套：
     * - legacy POST：`data[vid].video_model`
     * - video_tab：`data.video_model_data[vid].video_model`
     * - 兼容形态：`data.video_model`
     */
    private fun adopt(text: String, vid: String): List<DramaStream> {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val code = root.optInt("code", root.optInt("Code", -1))
        if (code != 0) {
            Log.w(TAG, "取流 code=$code msg=${root.optString("message").take(60)}")
            return emptyList()
        }
        val data = root.optJSONObject("data") ?: return emptyList()
        val payload = data.optJSONObject(vid)
            ?: data.optJSONObject("1004")?.optJSONObject(vid)
            ?: data.optJSONObject("video_model_data")?.optJSONObject(vid)
            ?: data
        val raw = payload.opt("video_model")
        val model = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> payload.takeIf { it.optJSONArray("video_list") != null }
        } ?: return emptyList()
        // 密钥可能在模型顶层，也可能在每档 video_meta 里，整包一起扫。
        val direct = parse(model, listOf(root, data, payload, model))
        if (direct.isNotEmpty()) return direct
        // 若服务端只下发了自研 bytevc2 编码，按 hongguoTV 0.16.30 的 compatibleLadder 走 fallback_api 协商 H.264/HEVC
        val fallbackUrl = extractFallbackApi(model)
        if (!fallbackUrl.isNullOrBlank()) {
            val negotiated = negotiateFallbackCodec(fallbackUrl)
            if (negotiated.isNotEmpty()) return negotiated
        }
        return emptyList()
    }

    private fun extractFallbackApi(model: JSONObject): String? {
        val fa = model.opt("fallback_api") ?: return null
        val raw = when (fa) {
            is JSONObject -> fa.optString("fallback_api").ifBlank { fa.optString("url") }
            is String -> fa
            else -> ""
        }.trim()
        return raw.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    private fun negotiateFallbackCodec(fallbackUrl: String): List<DramaStream> {
        for (codec in listOf("1", "3")) {
            val sep = if ('?' in fallbackUrl) "&" else "?"
            val url = if (fallbackUrl.contains("codec_type=")) {
                fallbackUrl.replace(Regex("codec_type=[^&]*"), "codec_type=$codec")
            } else {
                "$fallbackUrl${sep}codec_type=$codec"
            }
            val req = Request.Builder().url(url).header("Accept", "application/json").get().build()
            val streams = runCatching {
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@use emptyList()
                    val text = r.body?.string().orEmpty()
                    if (text.isBlank()) return@use emptyList()
                    val root = JSONObject(text)
                    val data = root.optJSONObject("video_info")?.optJSONObject("data")
                        ?: root.optJSONObject("data")
                        ?: return@use emptyList()
                    parse(data, listOf(root, data))
                }
            }.getOrDefault(emptyList())
            if (streams.isNotEmpty()) {
                Log.i(TAG, "通过 fallback_api(codec_type=$codec) 协商到 ${streams.size} 档可播流")
                return streams
            }
        }
        return emptyList()
    }

    private fun parse(model: JSONObject, scopes: List<JSONObject>): List<DramaStream> {
        val list = model.optJSONArray("video_list") ?: return emptyList()
        val bvc2 = Regex("(^|[^a-z0-9])bvc2([^a-z0-9]|$)", RegexOption.IGNORE_CASE)
        val out = ArrayList<DramaStream>(list.length())
        var skippedCodec = 0
        var encryptedWithoutKey = 0

        for (i in 0 until list.length()) {
            val row = list.optJSONObject(i) ?: continue
            val meta = row.optJSONObject("video_meta") ?: JSONObject()
            val codec = meta.optString("codec_type").ifBlank { row.optString("codec_type") }

            // bytevc2 / bvc2 是第二代自研编码，标准解码器解不了，先剔除；
            // 保留 bytevc1（CENC 加密 HEVC），解密后交硬解。
            if (codec.contains("bytevc2", true) || bvc2.containsMatchIn(codec)) {
                skippedCodec++
                continue
            }

            val url = HgSpade.mediaUrl(
                row.optString("main_url").ifBlank { row.optString("backup_url") },
            )
            if (!url.startsWith("http", true)) continue

            // 内容密钥来自 encrypt_info.spade_a；kid 只是 CENC 的 Key ID，不是密钥。
            // 早期把 kid 当 drmKeyHex 交给解密链路，解出来是乱码 → Invalid NAL length。
            val info = row.optJSONObject("encrypt_info")
            val spade = info?.optString("spade_a").orEmpty().ifBlank { row.optString("spade_a") }
            val key = HgSpade.deriveKeyHex(spade)
            val encrypted = HgSpade.isEncrypted(info, key != null)
            if (encrypted && key == null) {
                encryptedWithoutKey++
                continue
            }

            val definition = meta.optString("definition").ifBlank { "原画" }
            val vtype = meta.optString("vtype")
            out.add(
                DramaStream(
                    quality = definition,
                    url = url,
                    codec = codec.takeIf { it.isNotBlank() },
                    width = meta.optInt("vwidth"),
                    height = meta.optInt("vheight"),
                    bitrate = meta.optLong("bitrate"),
                    hls = vtype.contains("m3u8", true) || url.contains(".m3u8", true),
                    protected = encrypted,
                    drmKeyHex = key.takeIf { encrypted },
                    headers = playbackHeaders(),
                ),
            )
        }

        if (out.isEmpty()) {
            Log.w(
                TAG,
                "没有可播档位；model=${model.keys().asSequence().toList().take(16)} " +
                    "data=${scopes.getOrNull(1)?.keys()?.asSequence()?.toList()?.take(16)} " +
                    "row0=${list.optJSONObject(0)?.keys()?.asSequence()?.toList()?.take(16)} " +
                    "encrypt_info=${list.optJSONObject(0)?.optJSONObject("encrypt_info")?.keys()?.asSequence()?.toList()?.take(16)} " +
                    "剔除bytevc2=$skippedCodec 加密但无密钥=$encryptedWithoutKey",
            )
            return emptyList()
        }
        val ordered = out.distinctBy { it.url }.sortedWith(
            compareByDescending<DramaStream> { isH264(it.codec) }.thenByDescending { it.height },
        )
        Log.i(
            TAG,
            "可播档位：" + ordered.take(8).joinToString(" ") { "${it.quality}/${it.codec}" } +
                " | 解密档=${ordered.count { it.protected }} | 剔除bytevc2=$skippedCodec",
        )
        return ordered
    }

    // --------------------------------------------------------------- 基础

    private fun baseQuery(
        device: HgDeviceStore.Device,
        versionCode: String,
        versionName: String,
        now: Long,
    ): TreeMap<String, String> {
        val p = device.profile
        return TreeMap<String, String>().apply {
            put("ac", "wifi")
            put("aid", "8662")
            put("app_name", "novelread")
            put("channel", "update_64")
            put("device_brand", p.brand)
            put("device_id", device.deviceId)
            put("device_platform", "android")
            put("device_type", p.model)
            put("dpi", p.dpi.toString())
            put("iid", device.installId)
            put("language", "zh")
            put("manifest_version_code", versionCode)
            put("os", "android")
            put("os_api", p.osApi.toString())
            put("os_version", p.osVersion)
            put("resolution", p.resolutionStar)
            put("ssmix", "a")
            put("update_version_code", versionCode)
            put("version_code", versionCode)
            put("version_name", versionName)
            put("_rticket", now.toString())
            // 新版接口要求的扩展字段：tab 形态同样要带，缺了会被判参数非法（空 200）。
            put("host_abi", "arm64-v8a")
            put("dragon_device_type", "phone")
            put("pv_player", versionCode)
            put("compliance_status", "0")
            put("need_personal_recommend", "1")
            put("player_so_load", "1")
            put("is_android_pad_screen", "0")
        }
    }

    private fun encode(values: Map<String, String>): String =
        values.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    private fun ua73932(): String = ua.replace("/73532", "/73932")

    private fun ua74332(): String = ua.replace("/73532", "/74332")

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(data) }
    }.toByteArray()

    private fun isH264(codec: String?): Boolean =
        codec == null || codec.contains("264", true) || codec.contains("avc", true)

    /** 只带 UA：实测带 `Referer: hongguoduanju.com` 会被防盗链判 403。 */
    private fun playbackHeaders(): Map<String, String> = mapOf("User-Agent" to ua)

    /**
     * query 编码：必须与上游（Go 的 url.QueryEscape）逐字节一致。
     *
     * 差异只有 `*`：Java 的 URLEncoder 保留它，Go 会转成 `%2A`。
     * 播放签名对 query 字节敏感，这类差异会让签名整体对不上。
     */
    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("*", "%2A")
}
