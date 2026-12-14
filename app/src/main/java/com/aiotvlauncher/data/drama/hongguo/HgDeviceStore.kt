package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 播放链路使用的设备指纹。
 *
 * ## 为什么必须随机
 * 服务端会**静默拉黑写死的设备指纹**：同一组 `iid / device_id` 用久了之后，
 * 请求仍然返回 `HTTP 200`，但响应体是 **0 字节**，不报任何错误码——从外部看
 * 跟「接口整体挂了」完全一样，这也是之前几轮一直误判成「匿名播放被关闭」的原因。
 * 官方 0.9.3 起的做法是**每次签名都换一台随机设备**，这里照做。
 *
 * ## 字段必须内部自洽
 * 机型 / 系统版本 / 分辨率 / dpi / UA 里的机型串是同一套指纹的不同投影，
 * 互相矛盾（例如报 MI 5 却在 UA 里写 Redmi）会被判成异常客户端。
 */
internal data class HgProfile(
    val osVersion: String,
    val osApi: Int,
    val model: String,
    val brand: String,
    val manufacturer: String,
    val resolutionStar: String,
    val resolutionX: String,
    val dpi: Int,
    val romVersion: String,
    /** UA 里的机型片段，必须与 [model] 一致。 */
    val uaModel: String,
) {
    /** 注册报文里的 `cpu_abi`：中低端机偶有 32 位，混一点能让指纹更像真实分布。 */
    val abi: String get() = "arm64-v8a"

    companion object {
        /**
         * 机型固定为一台**现代 Redmi**，刻意不随机：
         * 服务端会评估「身份是否可信」，随机的低端/老机型反而容易被打成低质量。
         * 真正需要每次变的是 `device_id / iid`（由注册接口下发）与报文体里的几个
         * 随机 UUID，那才是「新身份」的本质。
         */
        private val FIXED = HgProfile(
            // 与参考实现 hongguoDeviceRegisterBody 逐字段对齐：
            // os_version=16 / os_api=36 / model=25053RT47C / brand=Redmi /
            // manufacturer=Redmi（不是 Xiaomi，服务端按此校验指纹自洽）。
            "16", 36, "25053RT47C", "Redmi", "Redmi",
            "1280*2772", "1280x2772", 520, "W528JS release-keys", "25053RT47C",
        )

        fun random(): HgProfile = FIXED
    }
}

/**
 * 红果匿名设备注册。
 *
 * ## 为什么必须先注册
 * 内容接口**按设备放行**：没在服务端注册过的 `device_id`，请求一律得到
 * `HTTP 200` + **0 字节**（不是 401/403，所以看起来像「服务端关了」）。
 * 实测同一套签名：注册前搜索接口 0 字节，注册后 35KB 正常数据。
 *
 * ## 协议要点
 * - `POST /service/2/device_register/`，body 是 `ttEncrypt(gzip(JSON))` 的原始二进制；
 * - **不要带签名头**（`x-gorgon` 等一律不加），带上反而会被判异常客户端；
 * - 响应可能被 br/gzip 压缩，OkHttp 自动处理 gzip（我们不主动声明 br）；
 * - `device_id` 为 0 表示注册被拒。
 *
 * 注册是匿名的：不需要账号、不需要验证码。
 */
internal class HgDeviceStore(private val context: Context) {

    data class Device(
        val deviceId: String,
        val installId: String,
        val token: String,
        val cookie: String,
        val savedAt: Long,
        /** 这台设备注册时用的指纹，播放请求必须原样复用（含 UA）。 */
        val profile: HgProfile,
        /** 注册 body 里写入的 cdid；v5 取流必须带同一个，否则身份对不上。 */
        val cdid: String = "",
    ) {
        fun fresh(now: Long = System.currentTimeMillis()): Boolean =
            deviceId.isNotBlank() && deviceId != "0" && now - savedAt < TTL_MS

        /**
         * 注册画像对应的 UA（73532 / Android 16 / BP2A.250605.031.A3），
         * 用于「注册身份口径」的兜底取流（tab 形态），必须与注册 body 的
         * version_code=73932 / os_version=16 与机型自洽。
         *
         * 注意：签名取流主链路用的是 [HgPlayback.PLAYBACK_UA]（74332 / Android 15），
         * 那是参考实现 0.7.19 之后播放接口独立的口径，两者是不同接口、各自自洽，
         * 不能混用（这正是之前空 200 的根因之一）。
         */
        fun userAgent(): String =
            "com.phoenix.read/73532 (Linux; U; Android ${profile.osVersion}; zh_CN; " +
                "${profile.uaModel}; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 " +
                "2026-01-23 QuicVersion:c67e9834 2025-09-08)"
    }

    private companion object {
        const val TAG = "DramaOHG"
        const val PREFS = "hg_native_device_v3"
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val HOST = "https://log5-applog-lf.fqnovel.com"
        const val PATH = "/service/2/device_register/" +
            "?tt_data=a&cronet_version=8d40f833_2026-03-03" +
            "&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
        const val APP_ID = "8662"
        val MAGIC = byteArrayOf(0x74, 0x63, 0x05, 0x10, 0x00, 0x00)
        val KDF_SALT = hex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524" +
                "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58",
        )

        fun hex(s: String): ByteArray {
            val out = ByteArray(s.length / 2)
            for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            return out
        }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // 与取流/详情接口的解析行为一致（见 HgPlayback）。
            .dns(com.aiotvlauncher.data.net.DohDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 注册一台**全新**设备。
     *
     * 刻意不读旧档案：服务端会静默拉黑用久了的 `device_id / iid`（表现是
     * `HTTP 200` + 0 字节，不报错），复用缓存身份等于持续撞在拉黑名单上。
     * 官方 0.9.3 起也是每次签名换新设备，这里对齐。
     *
     * 每次调用都会随机换一套机型指纹，调用方拿到后应**整套原样复用**
     * （query 里的机型字段、UA、注册指纹必须是同一套）。
     */
    fun register(profile: HgProfile = HgProfile.random()): Device? {
        val now = System.currentTimeMillis()
        val cdid = UUID.randomUUID().toString()
        val enc = try {
            ttEncrypt(gzip(buildPayload(now, profile, cdid)))
        } catch (e: Exception) {
            Log.w(TAG, "设备注册请求体构造失败：${e.javaClass.simpleName} ${e.message}")
            return null
        }
        val req = Request.Builder()
            .url(HOST + PATH)
            // 与 body 的 version_code=73932 严格一致（之前写成 72232 是笔误，
            // 同一请求 UA 与 body 版本号对不上，服务端判身份不自洽 → 空 200）。
            .header("User-Agent", "com.phoenix.read/73932 (Linux; U; Android " +
                "${profile.osVersion}; zh_CN; ${profile.uaModel}; Build/BP2A.250605.031.A3)")
            .header("Content-Type", "application/octet-stream;tt-data=a")
            .header("log-encode-type", "gzip")
            .header("x-ss-dp", APP_ID)
            .header("x-ss-req-ticket", now.toString())
            .header("x-vc-bdturing-sdk-version", "4.0.3.cn")
            .header("lc", "101")
            .header("sdk-version", "2")
            .header("passport-sdk-version", "5051452")
            .header("x-neptune", "-8|50:51:59:30:40:47:49:39")
            .header("x-ss-stub", HgSign.hex(HgSign.md5(enc)).uppercase())
            .post(enc.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful || text.isBlank()) {
                    Log.w(TAG, "设备注册失败：HTTP ${r.code} 长度 ${text.length}")
                    return null
                }
                val j = JSONObject(text)
                val id = j.optString("device_id_str")
                    .ifBlank { j.opt("device_id")?.toString().orEmpty() }
                val iid = j.optString("install_id_str")
                    .ifBlank { j.opt("install_id")?.toString().orEmpty() }
                if (id.isBlank() || id == "0") {
                    Log.w(TAG, "设备注册被拒（device_id=0）")
                    return null
                }
                val cookie = r.headers("Set-Cookie").joinToString("; ") { line ->
                    line.substringBefore(';').trim()
                }.takeIf { it.isNotBlank() }.orEmpty()
                val device = Device(id, iid, j.optString("device_token"), cookie, now, profile, cdid)
                Log.i(
                    TAG,
                    "设备注册成功 device_id=${id.take(4)}**** ${profile.brand}/${profile.model} " +
                        "Android${profile.osVersion} new_user=${j.optInt("new_user")}",
                )
                device
            }
        } catch (e: Exception) {
            Log.w(TAG, "设备注册异常：${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------ ttEncrypt

    /**
     * `MAGIC || rnd[32] || AES-128-CBC(SHA512(SHA512(rnd)+SALT)[0..32], PKCS7(SHA512(data)||data))`
     */
    private fun ttEncrypt(data: ByteArray): ByteArray {
        val rnd = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val derived = MessageDigest.getInstance("SHA-512").digest(
            MessageDigest.getInstance("SHA-512").digest(rnd) + KDF_SALT,
        )
        val body = MessageDigest.getInstance("SHA-512").digest(data) + data
        val pad = 16 - body.size % 16
        val padded = body + ByteArray(pad) { pad.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            IvParameterSpec(derived.copyOfRange(16, 32)),
        )
        return MAGIC + rnd + cipher.doFinal(padded)
    }

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(data) }
    }.toByteArray()

    /** 注册 JSON 逐字段对齐官方 App 抓包；`os_version` 必须是字符串，写成数字会被判 `device_id=0`。 */
    private fun buildPayload(now: Long, profile: HgProfile, cdid: String): ByteArray {
        val header = JSONObject()
            .put("display_name", "红果免费短剧")
            .put("update_version_code", 73932)
            .put("manifest_version_code", 73932)
            .put("app_version_minor", "7.3.9.32")
            .put("aid", 8662)
            .put("channel", "update_64")
            .put("package", "com.phoenix.read")
            .put("app_version", "7.3.9.32")
            .put("version_code", 73932)
            .put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
            .put("sdk_target_version", 29)
            .put("git_hash", "3a88f4e")
            .put("os", "Android")
            .put("os_version", profile.osVersion)
            .put("os_api", profile.osApi)
            .put("device_model", profile.model)
            .put("device_brand", profile.brand)
            .put("device_manufacturer", profile.manufacturer)
            .put("cpu_abi", profile.abi)
            .put("release_build", "b5e187f")
            .put("density_dpi", profile.dpi)
            .put("display_density", "mdpi")
            .put("resolution", profile.resolutionX)
            .put("language", "zh")
            .put("timezone", 8)
            .put("access", "wifi")
            .put("not_request_sender", 0)
            .put("carrier", "CHINA MOBILE")
            .put("mcc_mnc", "46000")
            .put("rom", "eng.root.20231116.160340")
            .put("rom_version", profile.romVersion)
            .put("cdid", cdid)
            .put("sig_hash", "56a962410c494bbaf0b58dba20cae56f")
            .put("openudid", UUID.randomUUID().toString().replace("-", "").take(16))
            .put("clientudid", UUID.randomUUID().toString())
            .put("ipv6_list", JSONArray())
            .put("region", "CN")
            .put("tz_name", "Asia/Shanghai")
            .put("tz_offset", 28800)
            .put("sim_region", "cn")
            .put("sim_serial_number", JSONArray())
            .put("oaid_may_support", false)
            .put("req_id", UUID.randomUUID().toString())
            .put("device_platform", "android")
            .put(
                "custom",
                JSONObject()
                    .put("account_region_src", "fallback")
                    .put("host_bit", 64)
                    .put("account_region", "cn")
                    .put("dragon_device_type", "phone"),
            )
            .put("pre_installed_channel", "")
            .put("apk_first_install_time", now)
            .put("is_system_app", 0)
            .put("sdk_flavor", "china")
            .put("guest_mode", 0)
        return JSONObject()
            .put("magic_tag", "ss_app_log")
            .put("header", header)
            .put("_gen_time", now)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }
}
