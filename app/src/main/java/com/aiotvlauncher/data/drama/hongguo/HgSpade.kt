package com.aiotvlauncher.data.drama.hongguo

import android.util.Base64
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 红果 `spade_a` 内容密钥与媒体地址的解码。
 *
 * ## 为什么需要
 * 播放模型每档的 `encrypt_info` 里有 `encrypt / kid / spade_a / encryption_method`：
 * - `kid` 是 CENC 的 **Key ID**，不是密钥。把它当作 `drmKeyHex` 交给解密链路，
 *   解出来就是乱码，播放器报 `Invalid NAL length`（之前踩过这个坑）。
 * - 真正的 16 字节内容密钥藏在 `spade_a`：一段 base64url 结构，末尾带校验 tag，
 *   前段按「与前两个字节异或、减常数、减位计数」还原出 32 位 hex 文本。
 *
 * 该结构是对端下发数据的编码规范；这里按规范独立实现，只做「把源方给的密钥
 * 还原出来交给系统播放器」这一件事，不实现任何绕过授权或破解逻辑。
 */
internal object HgSpade {

    private const val TAG = "DramaOHG"

    /** 两个固件分支的初始异或字节不同，逐个试，用 32 位 hex 校验挑出正确分支。 */
    private val EVEN_SEEDS = intArrayOf(246, 250)
    private const val ODD_SEED = 85

    /** @return 32 位 hex 内容密钥；格式不符返回 null。 */
    fun deriveKeyHex(value: String?): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty() || text.length > 2048) return null
        if (!text.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' || it == '=' }) {
            return null
        }
        val raw = decode64(text) ?: return null
        if (raw.size < 3 || raw.size > 1024) return null

        val mixed = (raw[0].toInt() xor raw[1].toInt() xor raw[2].toInt()) and 0xff
        val length = minOf(raw.size - mixed + 47, raw.size - 1)
        if (length < 33 || length >= raw.size) return null

        for (even in EVEN_SEEDS) {
            val decoded = ByteArray(length)
            var prevEven = even
            var prevOdd = ODD_SEED
            for (i in 0 until length) {
                val current = raw[i + 1].toInt() and 0xff
                val previous = if (i and 1 == 0) prevEven else prevOdd
                decoded[i] = (((previous xor current) - 21 - Integer.bitCount(i)) and 0xff).toByte()
                if (i and 1 == 0) prevEven = current else prevOdd = current
            }
            // 第 0 字节是长度标记，真正的密钥文本是 [1, 33)。
            val hex = String(decoded, 1, 32, Charsets.US_ASCII)
            if (hex.length == 32 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                return hex
            }
        }
        Log.w(TAG, "spade_a 推导未通过 32 位 hex 校验（长度 ${raw.size}）")
        return null
    }

    /**
     * 媒体地址：多数档位直接给 https；少数固件把地址 base64 后再下发。
     * 不做 AES 解密（那需要 `key_seed`，当前链路未使用）。
     */
    fun mediaUrl(raw: String): String {
        val s = raw.trim()
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        if (s.startsWith("http", true)) return s
        if (s.isEmpty() || s.length > 32768 || s.length % 4 == 1) return ""
        val bytes = decode64(s) ?: return ""
        val decoded = String(bytes, Charsets.UTF_8)
        return decoded.takeIf { it.startsWith("https://", true) }.orEmpty()
    }

    /** `encrypt_info.encrypt` 的多种下发形态。字段缺失时按「有没有密钥」兜底。 */
    fun isEncrypted(info: org.json.JSONObject?, hasKey: Boolean): Boolean {
        if (info == null || !info.has("encrypt")) return hasKey
        return when (val v = info.opt("encrypt")) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            else -> hasKey
        }
    }

    private fun decode64(text: String): ByteArray? = runCatching {
        val normalized = text.replace('-', '+').replace('_', '/')
        val padded = StringBuilder(normalized).apply {
            while (length % 4 != 0) append('=')
        }.toString()
        Base64.decode(padded, Base64.DEFAULT)
    }.getOrNull()
}
