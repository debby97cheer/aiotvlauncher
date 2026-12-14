// SPDX-License-Identifier: GPL-3.0-only
// 取流协议移植自 hongguoTV (https://github.com/N3urda/hongguoTV, GPL-3.0)，
// 对应其 kotlin-tv/core/.../MobilePlayback.kt。这是官方 App 现行的 v5 手机取流协议：
// 新域名 api5-normal-sinfonlinea.fqnovel.com + 新路径 /novel/player/multi_video_model/player/v1，
// gzip body + x-khronos/x-helios/x-medusa 三头签名（mobileV5=true）。
// 之前我们只有老的 gorgon/argus/ladon 六头协议（其兜底路径），全部返回 200+0。
package com.aiotvlauncher.data.drama.hongguo

import android.util.Log
import com.aiotvlauncher.data.drama.hongguo.v5.V5Signer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/** v5 取流结果：raw 是完整响应 JSON，交给 [HgPlayback] 的 adopt 统一解析。 */
internal data class V5Result(val raw: String, val route: String)

internal object HgPlaybackV5 {
    private const val TAG = "DramaOHG"
    private val MODEL_HOSTS = listOf(
        "reading.snssdk.com",
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
    )
    private val TAB_HOSTS = listOf(
        "api5-normal-sinfonlinea.fqnovel.com",
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
    )
    /** 2026-12-02 hongguoTV 0.16.29/0.16.30 现行单集取流主路径（扁平 JSON 载荷，避免 batch preload 返回空体）。 */
    private const val PATH_MODEL = "/novel/player/video_model/v1/"
    /** 兼容保留：batch preload 路径作为二级兜底。 */
    private const val PATH_PRELOAD = "/novel/player/multi_video_model/preload/v1"
    private const val PATH_TAB = "/reading/bookapi/video_tab/multi_video_model/v1/"

    // v5 signer 用固定画像证书（device 参数在 signPlayback 里只用于 medusa 绑定，
    // hongguoTV 里 mobileV5 分支的 medusaV5 会用传入的 values，不用 device）。
    private val signer = V5Signer(mobileV5 = true)

    /**
     * v5 主路（对齐 hongguoTV 0.16.30，2026-12-03 实测有效）：
     * 1) 优先走 `POST /novel/player/video_model/v1/` 单集扁平载荷（gzip + v5 三头签名 + field21=369 + 全零 flags），
     *    依次尝试 `reading.snssdk.com` → `sinfonlineb` → `hl` → `lf` 节点；
     * 2) 全部空响应时再试一次 `reading.snssdk.com` 的 `preload/v1` 兜底。
     */
    fun player(
        http: OkHttpClient,
        id: String,
        deviceId: String,
        installId: String,
        cdid: String,
    ): V5Result? {
        val values = appQuery(deviceId, installId, cdid)
        val singlePayload = JSONObject()
            .put("video_id", id)
            .put("video_id_type", 0)
            .put("device_level", 4)
            .put("need_all_video_definition", true)
            .put("need_mp4_align", false)
            .put("use_os_player", false)
            .put("video_platform", 1024)
            .put("source", 4)
            .put("from_video_id", "")
        val gzSingle = gzip(singlePayload.toString().toByteArray(Charsets.UTF_8))

        for (host in MODEL_HOSTS) {
            postV5(http, host, PATH_MODEL, values, gzSingle, "v5-model")?.let { return it }
        }

        val preloadPayload = JSONObject(
            "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":4,\"disable_digg_stat\":false," +
                "\"disable_video_relate_book\":false,\"need_all_video_definition\":true,\"need_mp4_align\":false," +
                "\"use_os_player\":false,\"use_server_dns\":false,\"video_platform\":1024}," +
                "\"mixed_video_id_map\":{\"1004\":[\"$id\"]},\"dr_scene\":\"preload\"}",
        )
        val gzPreload = gzip(preloadPayload.toString().toByteArray(Charsets.UTF_8))
        return postV5(http, MODEL_HOSTS.first(), PATH_PRELOAD, values, gzPreload, "v5-preload")
    }

    private fun postV5(
        http: OkHttpClient,
        host: String,
        path: String,
        values: Map<String, String>,
        gzBody: ByteArray,
        route: String,
    ): V5Result? {
        val now = System.currentTimeMillis()
        val signed = signer.signPlayback("https://$host$path", values, gzBody, now)
        val b = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> b.header(k, v) }
        b.header("User-Agent", System.getProperty("http.agent") ?: "okhttp/4.12.0")
        b.header("Accept", "application/json")
        b.header("Content-Encoding", "gzip")
        b.post(gzBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
        return execute(http, b.build(), route, host)
    }

    /** 2026-12-03 现行 App 画像（74732 / 7.4.7.32 / 25053RT47C / Android 16）。 */
    private fun appQuery(deviceId: String, installId: String, cdid: String) = linkedMapOf(
        "aid" to "8662", "app_name" to "novelread",
        "version_code" to "74732", "version_name" to "7.4.7.32",
        "update_version_code" to "74732", "manifest_version_code" to "74732",
        "os" to "android", "ssmix" to "a", "channel" to "update_64",
        "device_platform" to "android", "device_type" to "25053RT47C",
        "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
        "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
        "iid" to installId, "cdid" to cdid, "device_id" to deviceId,
    )

    /**
     * v5 兜底：GET video_tab（必须传 `ByteArray(0)` 使签名使用 `MD5("")` 而非 16 字节全零，
     * 并移除 POST 头；依次尝试 sinfonlinea / sinfonlineb / hl / lf 四个节点）。
     */
    fun videoTab(
        http: OkHttpClient,
        id: String,
        deviceId: String,
        installId: String,
        cdid: String,
    ): V5Result? {
        val values = (appQuery(deviceId, installId, cdid) + linkedMapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024",
            "source" to "0", "from_video_id" to "",
        ))
        for (host in TAB_HOSTS) {
            val now = System.currentTimeMillis()
            val signed = signer.signPlayback("https://$host$PATH_TAB", values, ByteArray(0), now)
            val b = Request.Builder().url(signed.url)
            signed.headers.forEach { (k, v) -> b.header(k, v) }
            b.removeHeader("x-ss-stub")
            b.removeHeader("Content-Type")
            b.removeHeader("Content-Encoding")
            b.header("User-Agent", V5_DEVICE_UA)
            b.header("Accept", "application/json; charset=utf-8")
            b.header("Accept-Language", "zh-CN,zh;q=0.9")
            b.get()
            execute(http, b.build(), "v5-tab", host)?.let { return it }
        }
        return null
    }

    private fun execute(http: OkHttpClient, req: Request, route: String, host: String): V5Result? = try {
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful || text.isBlank()) {
                Log.w(TAG, "取流[$route] ${host.substringBefore('.')}：HTTP ${r.code} 长度 ${text.length}")
                null
            } else {
                Log.i(TAG, "取流[$route] ${host.substringBefore('.')}：HTTP ${r.code} 长度 ${text.length}（有响应）")
                V5Result(text, route)
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "取流[$route] ${host.substringBefore('.')} 异常：${e.javaClass.simpleName} ${e.message}")
        null
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private const val V5_DEVICE_UA =
        "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; " +
            "Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 " +
            "QuicVersion:c67e9834 2025-09-08)"
}
