package com.lagradost.cloudstream3.extractors.helper

import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 一批站点把播放地址用 AES 加密后放在页面里，扩展为此调用宿主提供的实现。
 *
 * 这里实现的是标准 AES/CBC/PKCS5Padding（key 不足 16/24/32 字节时补零），
 * IV 取 key 的前 16 字节 —— 这是这些站点最常见的写法；不同站点自己的变体
 * 会在扩展里覆盖参数，不需要我们在宿主侧猜。
 */
object AesHelper {

    suspend fun cryptoAESHandler(
        data: String,
        key: ByteArray,
        useHex: Boolean = false,
        decrypt: Boolean = true,
    ): String {
        val raw = runCatching {
            if (useHex) hexToBytes(data) else Base64.decode(data, Base64.DEFAULT)
        }.getOrElse { return data }

        val padded = when {
            key.size >= 32 -> key.copyOf(32)
            key.size >= 24 -> key.copyOf(24)
            else -> key.copyOf(16)
        }
        val iv = padded.copyOf(16)

        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val spec = SecretKeySpec(padded, "AES")
            if (decrypt) {
                cipher.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
            } else {
                cipher.init(Cipher.ENCRYPT_MODE, spec, IvParameterSpec(iv))
            }
            val out = cipher.doFinal(raw)
            if (decrypt) String(out, Charsets.UTF_8) else Base64.encodeToString(out, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        require(clean.length % 2 == 0) { "hex 长度不是偶数" }
        return ByteArray(clean.length / 2) {
            ((Character.digit(clean[it * 2], 16) shl 4) +
                Character.digit(clean[it * 2 + 1], 16)).toByte()
        }
    }
}
