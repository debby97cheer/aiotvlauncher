package com.aiotvlauncher.data.bili

import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * B 站 WBI 接口签名（对应 BiliSail `packages/bili_api` wbi.dart）。
 *
 * 从 `/x/web-interface/nav` 拿到 `img_url` 与 `sub_url`，按 64 位重排表生成 32 位 mixin_key，
 * 对请求参数字典排序并追加 `wts` 后计算 `w_rid = md5(query + mixinKey)`。
 */
object BiliWbi {

    private const val TTL_MS = 30 * 60 * 1000L

    private val MIXIN_KEY_ENC_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    @Volatile
    private var cachedImgKey: String = ""

    @Volatile
    private var cachedSubKey: String = ""

    @Volatile
    private var cachedAtMs: Long = 0L

    fun extractKeyFromUrl(url: String): String {
        val file = url.substringAfterLast('/')
        return file.substringBefore('.')
    }

    fun mixinKey(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(32)
        for (idx in MIXIN_KEY_ENC_TAB) {
            if (idx < raw.length) sb.append(raw[idx])
            if (sb.length == 32) break
        }
        return sb.toString()
    }

    fun signParams(
        params: Map<String, String>,
        imgKey: String,
        subKey: String,
        wtsSec: Long = System.currentTimeMillis() / 1000L,
    ): String {
        val mixin = mixinKey(imgKey, subKey)
        val merged = sortedMapOf<String, String>()
        for ((k, v) in params) {
            val cleaned = v.filter { it !in "!'()*" }
            merged[k] = cleaned
        }
        merged["wts"] = wtsSec.toString()

        val encodedQuery = merged.entries.joinToString("&") { (k, v) ->
            "${enc(k)}=${enc(v)}"
        }
        if (mixin.isEmpty()) return encodedQuery
        val md5 = MessageDigest.getInstance("MD5")
            .digest((encodedQuery + mixin).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$encodedQuery&w_rid=$md5"
    }

    suspend fun signedUrl(
        baseUrl: String,
        params: Map<String, String>,
        headers: Map<String, String>,
    ): String {
        val (img, sub) = ensureKeys(headers)
        val query = signParams(params, img, sub)
        val sep = if ('?' in baseUrl) '&' else '?'
        return "$baseUrl$sep$query"
    }

    private suspend fun ensureKeys(headers: Map<String, String>): Pair<String, String> {
        val now = System.currentTimeMillis()
        if (cachedImgKey.isNotEmpty() && cachedSubKey.isNotEmpty() && now - cachedAtMs < TTL_MS) {
            return cachedImgKey to cachedSubKey
        }
        runCatching {
            val text = Http.getText(
                "https://api.bilibili.com/x/web-interface/nav",
                headers = headers,
                timeoutMs = 8_000,
            )
            val data = JSONObject(text).optJSONObject("data")
            val wbi = data?.optJSONObject("wbi_img")
            val img = extractKeyFromUrl(wbi?.optString("img_url").orEmpty())
            val sub = extractKeyFromUrl(wbi?.optString("sub_url").orEmpty())
            if (img.isNotBlank() && sub.isNotBlank()) {
                cachedImgKey = img
                cachedSubKey = sub
                cachedAtMs = System.currentTimeMillis()
            }
        }
        return cachedImgKey to cachedSubKey
    }

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
