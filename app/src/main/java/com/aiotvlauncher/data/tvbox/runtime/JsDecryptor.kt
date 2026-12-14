package com.aiotvlauncher.data.tvbox.runtime

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JS 加密播放地址解密器（纯 JVM）。
 *
 * Crypto gate / Anubis 之后的那一类站点，播放地址不是直接写在 HTML 里，而是：
 *   - 由 XHR/fetch 返回一段 JSON，字段值做过 Base64 / Hex / 转义；
 *   - 或用 CryptoJS AES 加密（`{"encrypted":"...","key":"...","iv":"..."}`）；
 *   - 或用 OpenSSL 兼容的口令加密（base64 解码后以 `Salted__` 开头，CryptoJS 的
 *     `AES.decrypt(text, passphrase)` 就是这种）；
 *   - 或上面几层叠在一起。
 *
 * 这里不执行站点自己的 JS（那是浏览器引擎的事），而是把「拿到密文 → 常见的解密形态
 * 逐层试 → 从明文里抽出播放地址」做成纯 JDK 实现：只用 javax.crypto / MessageDigest，
 * Android 与 JVM 两边都能跑，因此可以在单元测试里用真实的 AES 密文验证。
 */
data class DecryptHints(
    val key: String? = null,
    val iv: String? = null,
    val passphrase: String? = null,
)

data class DecryptResult(
    val url: String,
    val method: String,
    val confidence: Int,
    val plain: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "url" to url, "method" to method, "confidence" to confidence,
            "plain" to plain, "headers" to headers,
        ),
    )
}

object JsDecryptor {

    private const val MAX_CANDIDATES = 24
    private const val MAX_TEXT = 512 * 1024

    private val URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+\.(?:m3u8|mp4|mkv|flv|ts|mov|m4v|webm|mpd)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private val UNICODE_ESCAPE = Regex("""\\u([0-9a-fA-F]{4})""")
    private val HEX_ESCAPE = Regex("""\\x([0-9a-fA-F]{2})""")
    private val BASE64_CHARS = Regex("""^[A-Za-z0-9+/=_-]+$""")
    private val HEX_CHARS = Regex("""^[0-9a-fA-F\s]+$""")
    private val URL_KEYS = setOf(
        "url", "playurl", "play_url", "m3u8", "realurl", "real_url",
        "video", "src", "link", "download", "downloadurl", "stream",
    )
    private val MEDIA_LIKE = Regex(
        """\.(?:m3u8|mp4|mkv|flv|ts|mov|m4v|webm|mpd)(?:\?|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val PLAY_HINT = listOf(
        "play", "m3u8", "stream", "video", "vod", "download", "geturl", "m3u",
    )
    private val CIPHER_KEYS = listOf("encrypted", "cipher", "ciphertext", "payload", "enc", "data", "v")
    private val KEY_KEYS = listOf("key", "k", "aeskey", "secret", "aes_key")
    private val IV_KEYS = listOf("iv", "aesiv", "nonce", "aes_iv")
    private val PASS_KEYS = listOf("passphrase", "password", "pwd", "pass", "secretkey")

    /**
     * 从一段响应文本/脚本片段里解出可播地址。解不出返回 null，任何异常都在内部收敛。
     *
     * [hints] 是站点自带的密钥线索（来自配置 ext 或调用方），优先级低于响应体里
     * 自带的 key/iv —— 后者才是页面实际用的那把钥匙。
     */
    fun decrypt(
        text: String,
        hints: DecryptHints = DecryptHints(),
        config: RuntimeConfig? = null,
    ): DecryptResult? {
        if (text.isBlank()) return null
        val effective = hints.merge(hintsFromConfig(config))
        val queue = ArrayDeque<Pair<String, String>>()
        queue += unescape(text) to "plain"
        val seen = HashSet<String>()
        var rounds = 0
        while (queue.isNotEmpty() && rounds < MAX_CANDIDATES) {
            rounds++
            val (raw, method) = queue.removeFirst()
            val value = raw.trim().trim('"')
            if (value.length < 8 || value.length > MAX_TEXT) continue
            if (!seen.add(value.take(240))) continue

            extractUrl(value)?.let {
                return DecryptResult(it, method, confidence(method), value.take(4096), config?.headers.orEmpty())
            }

            val obj = RuntimeJson.readMap(value)
            if (obj != null) {
                collectStrings(obj, 3).forEach { queue += unescape(it) to "json" }
                val cipher = firstString(obj, CIPHER_KEYS)
                if (!cipher.isNullOrBlank()) {
                    val key = firstString(obj, KEY_KEYS) ?: effective.key
                    val iv = firstString(obj, IV_KEYS) ?: effective.iv
                    val pass = firstString(obj, PASS_KEYS) ?: effective.passphrase
                    aesAttempt(cipher, key, iv, pass)?.let { queue += unescape(it) to "aes-cbc" }
                }
            } else {
                decodeBase64Flexible(value)?.let { bytes ->
                    val decoded = String(bytes, Charsets.UTF_8)
                    queue += unescape(decoded) to "base64"
                    aesAttempt(value, effective.key, effective.iv, effective.passphrase)
                        ?.let { queue += unescape(it) to "aes-passphrase" }
                }
                decodeHex(value)?.let { bytes ->
                    queue += unescape(String(bytes, Charsets.UTF_8)) to "hex"
                }
            }
        }
        return null
    }

    /** 明文里抽 URL：先看正则，再看 JSON 的 url/playUrl 等字段（允许无后缀地址）。 */
    fun extractUrl(text: String): String? {
        val t = unescape(text)
        URL_REGEX.find(t)?.let { return cleanUrl(it.value) }
        RuntimeJson.readMap(t)?.let { root -> findUrlField(root, 3)?.let { return cleanUrl(it) } }
        return null
    }

    private fun cleanUrl(url: String): String = url
        .trim().trimEnd(',', ';', ')', ']', '}', '"', '\'')
        .replace("&amp;", "&")

    private fun findUrlField(node: Map<*, *>, depth: Int): String? {
        if (depth < 0) return null
        for ((k, v) in node) {
            val key = k.toString().lowercase().replace("_", "").replace("-", "")
            // 无后缀的播放地址也要认，但不能把页面里的普通链接（/about、首页 URL）
            // 当成片源，否则「解析成功」会指向一个 HTML 页。
            if (v is String && key in URL_KEYS && v.startsWith("http", true) &&
                (MEDIA_LIKE.containsMatchIn(v) || PLAY_HINT.any { v.lowercase().contains(it) })
            ) return v
        }
        for (v in node.values) {
            when (v) {
                is Map<*, *> -> findUrlField(v, depth - 1)?.let { return it }
                is List<*> -> for (item in v) {
                    (item as? Map<*, *>)?.let { findUrlField(it, depth - 1)?.let { r -> return r } }
                }
            }
        }
        return null
    }

    private fun collectStrings(node: Map<*, *>, depth: Int): List<String> {
        if (depth < 0) return emptyList()
        val out = ArrayList<String>()
        for (v in node.values) {
            when (v) {
                is String -> if (v.length >= 8) out += v
                is Map<*, *> -> out += collectStrings(v, depth - 1)
                is List<*> -> v.forEach { item ->
                    (item as? Map<*, *>)?.let { out += collectStrings(it, depth - 1) }
                }
            }
        }
        return out.take(16)
    }

    private fun firstString(node: Map<*, *>, keys: List<String>): String? {
        for (k in keys) {
            val v = node.entries.firstOrNull { it.key.toString().equals(k, true) }?.value
            if (v is String && v.isNotBlank()) return v
        }
        return null
    }

    private fun confidence(method: String): Int = when (method) {
        "plain" -> 100
        "json" -> 95
        "aes-cbc" -> 88
        "aes-passphrase" -> 86
        "base64" -> 80
        "hex" -> 72
        else -> 60
    }

    // ───────────────────────── AES ─────────────────────────

    /**
     * 按「显式 key/iv」或「OpenSSL 口令」两种 CryptoJS 形态解密。
     * 返回值是明文文本；解不出来（padding 不对、不是 UTF-8）返回 null。
     */
    fun aesAttempt(
        cipherText: String,
        key: String?,
        iv: String?,
        passphrase: String?,
    ): String? {
        val bytes = decodeBase64Flexible(cipherText)
            ?: decodeHex(cipherText)
            ?: return null
        if (bytes.size < 32) return null

        // OpenSSL / CryptoJS 口令模式：Salted__ + 8 字节 salt + 密文
        if (bytes.size >= 16 && String(bytes.copyOfRange(0, 8), Charsets.ISO_8859_1) == "Salted__" &&
            !passphrase.isNullOrBlank()
        ) {
            aesPassphraseDecrypt(cipherText, passphrase)?.let { return it }
        }
        if (key.isNullOrBlank()) return null
        val keyBytes = keyBytes(key, 32)
        val ivBytes = if (iv.isNullOrBlank()) ByteArray(16) else keyBytes(iv, 16)
        aesDecrypt(bytes, keyBytes, ivBytes)?.let { return it }
        // 有些站点用 AES-128
        val key16 = keyBytes(key, 16)
        return aesDecrypt(bytes, key16, ivBytes)
    }

    private fun keyBytes(raw: String, size: Int): ByteArray {
        decodeHex(raw)?.takeIf { it.size >= size }?.let { return it.copyOf(size) }
        runCatching { SpiderHostApi.base64Decode(raw) }.getOrNull()
            ?.takeIf { it.size >= size }?.let { return it.copyOf(size) }
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size >= size) return bytes.copyOf(size)
        val out = ByteArray(size)
        var pos = 0
        var prev = ByteArray(0)
        while (pos < size) {
            prev = MessageDigest.getInstance("MD5").digest(prev + bytes)
            val n = minOf(prev.size, size - pos)
            System.arraycopy(prev, 0, out, pos, n)
            pos += n
        }
        return out
    }

    fun aesDecrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): String? = runCatching {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        String(c.doFinal(cipher), Charsets.UTF_8)
    }.getOrNull()

    /** CryptoJS `AES.decrypt(text, passphrase)`：OpenSSL EVP_BytesToKey（MD5, 32 字节 key）。 */
    fun aesPassphraseDecrypt(cipherText: String, passphrase: String): String? {
        val bytes = decodeBase64Flexible(cipherText) ?: return null
        if (bytes.size < 32 || String(bytes.copyOfRange(0, 8), Charsets.ISO_8859_1) != "Salted__") return null
        val salt = bytes.copyOfRange(8, 16)
        val body = bytes.copyOfRange(16, bytes.size)
        for (keyLen in intArrayOf(32, 16)) {
            val (key, iv) = evpBytesToKey(passphrase, salt, keyLen, 16)
            aesDecrypt(body, key, iv)?.let { return it }
        }
        return null
    }

    /** OpenSSL EVP_BytesToKey：D_i = MD5(D_{i-1} || password || salt)，拼够 key+iv。 */
    fun evpBytesToKey(
        passphrase: String,
        salt: ByteArray,
        keyLen: Int,
        ivLen: Int,
    ): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance("MD5")
        val out = ByteArrayOutputStream()
        var prev = ByteArray(0)
        val pass = passphrase.toByteArray(Charsets.UTF_8)
        while (out.size() < keyLen + ivLen) {
            prev = md.digest(prev + pass + salt)
            out.write(prev)
        }
        val all = out.toByteArray()
        return all.copyOfRange(0, keyLen) to all.copyOfRange(keyLen, keyLen + ivLen)
    }

    // ───────────────────────── 编码工具 ─────────────────────────

    fun unescape(text: String): String {
        val s = text.replace("\\/", "/").replace("&amp;", "&")
        // 这里刻意**不用正则**处理转义序列。
        //
        // 踩过的坑（N1 上必崩）：原文里出现 `\ud83d` 这类孤立代理项时，先 replace 成
        // 半个代理字符、再对结果跑第二个正则，会在 Android 9 的 ART 里触发
        // `JNI DETECTED ERROR: c == null`（Matcher.setInputImpl 抛异常失败）→ SIGABRT，
        // 整个播放进程直接被打死。改成一次扫描、手动拼接，并在拼接阶段就把
        // 孤立代理项替换成 U+FFFD，保证结果一定能安全交给后续任何正则。
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) {
                i = appendSafe(s, i, out)
                continue
            }
            var value = -1
            when (s[i + 1]) {
                'u' -> if (i + 6 <= s.length) {
                    val v = s.substring(i + 2, i + 6).toIntOrNull(16)
                    if (v != null) {
                        value = v
                        i += 6
                    } else i = appendSafe(s, i, out)
                } else i = appendSafe(s, i, out)

                'x' -> if (i + 4 <= s.length) {
                    val v = s.substring(i + 2, i + 4).toIntOrNull(16)
                    if (v != null) {
                        value = v
                        i += 4
                    } else i = appendSafe(s, i, out)
                } else i = appendSafe(s, i, out)

                else -> i = appendSafe(s, i, out)
            }
            if (value < 0) continue
            when {
                value in 0xD800..0xDBFF -> {
                    // 高位代理：能跟后面一个 `\uDCxx` 拼成完整字符就拼，否则丢弃。
                    var low = -1
                    if (i + 6 <= s.length && s[i] == '\\' && s[i + 1] == 'u') {
                        val v = s.substring(i + 2, i + 6).toIntOrNull(16)
                        if (v != null && v in 0xDC00..0xDFFF) {
                            low = v
                            i += 6
                        }
                    }
                    if (low >= 0) {
                        out.append(value.toChar()).append(low.toChar())
                    } else {
                        out.append('\uFFFD')
                    }
                }

                value in 0xDC00..0xDFFF -> out.append('\uFFFD')
                else -> out.append(value.toChar())
            }
        }
        return out.toString()
    }

    /** 追加一个普通字符；遇到孤立代理项换成 U+FFFD，并返回新的下标。 */
    private fun appendSafe(s: String, index: Int, out: StringBuilder): Int {
        val c = s[index]
        return when {
            c.isHighSurrogate() && index + 1 < s.length && s[index + 1].isLowSurrogate() -> {
                out.append(c).append(s[index + 1])
                index + 2
            }

            c.isHighSurrogate() || c.isLowSurrogate() -> {
                out.append('\uFFFD')
                index + 1
            }

            else -> {
                out.append(c)
                index + 1
            }
        }
    }

    /** 标准 / URL-safe base64 都认；长度太短或含其它字符时返回 null，避免误解码普通文本。 */
    fun decodeBase64Flexible(text: String): ByteArray? {
        val s = text.trim().trim('"').replace("-", "+").replace("_", "/")
        if (s.length < 16 || !BASE64_CHARS.matches(s)) return null
        val padded = s + "=".repeat((4 - s.length % 4) % 4)
        return runCatching { SpiderHostApi.base64Decode(padded) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    fun decodeHex(text: String): ByteArray? {
        val s = text.trim().trim('"').replace(Regex("\\s"), "")
        if (s.length < 16 || s.length % 2 != 0 || !HEX_CHARS.matches(s)) return null
        return runCatching {
            ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    /** 从配置 ext 的 decrypt/crypto 段读密钥线索；没有就返回空 hints。 */
    fun hintsFromConfig(config: RuntimeConfig?): DecryptHints {
        val ext = config?.ext?.trim().orEmpty()
        if (!ext.startsWith("{")) return DecryptHints()
        val root = RuntimeJson.readMap(ext) ?: return DecryptHints()
        @Suppress("UNCHECKED_CAST")
        val node = (root["decrypt"] as? Map<*, *>) ?: (root["crypto"] as? Map<*, *>) ?: root
        return DecryptHints(
            key = firstString(node, KEY_KEYS),
            iv = firstString(node, IV_KEYS),
            passphrase = firstString(node, PASS_KEYS),
        )
    }

    private fun DecryptHints.merge(other: DecryptHints): DecryptHints = DecryptHints(
        key = key ?: other.key,
        iv = iv ?: other.iv,
        passphrase = passphrase ?: other.passphrase,
    )
}
