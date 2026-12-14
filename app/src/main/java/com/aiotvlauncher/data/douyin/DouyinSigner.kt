package com.aiotvlauncher.data.douyin

import com.aiotvlauncher.data.drama.hongguo.Sm3
import java.net.URLEncoder
import kotlin.random.Random

/**
 * 抖音 Web 会话 Cookie 容器（日志脱敏，不泄露敏感凭据）。
 * 移植自 `yangyu2004/myDV` `SessionCookie`。
 */
class DouyinCookie private constructor(
    private val values: Map<String, String>,
    val webId: String? = null,
) {
    val isEmpty: Boolean get() = values.isEmpty()

    /** 是否包含登录态核心 Cookie（不含仅访客的 ttwid/msToken）。 */
    val isAuthenticated: Boolean
        get() = AUTH_COOKIE_NAMES.any { !values[it].isNullOrBlank() }

    fun getValue(name: String): String? = values[name]

    fun withWebId(id: String): DouyinCookie {
        require(id.matches(Regex("[0-9]{1,64}"))) { "Invalid webId" }
        return DouyinCookie(values, id)
    }

    fun withoutValue(name: String): DouyinCookie = DouyinCookie(values - name, webId)

    fun withValue(name: String, value: String): DouyinCookie {
        require(name.matches(COOKIE_NAME)) { "Invalid Cookie name" }
        require(';' !in value) { "Invalid Cookie value" }
        val next = LinkedHashMap(values)
        next[name] = value
        return DouyinCookie(next, webId)
    }

    fun toRequestHeader(): String = values.entries.joinToString("; ") { "${it.key}=${it.value}" }

    override fun toString(): String = "DouyinCookie([REDACTED])"

    companion object {
        val EMPTY: DouyinCookie = DouyinCookie(emptyMap())
        private val COOKIE_NAME = Regex("[A-Za-z0-9_!#$%&'*+.^`|~-]+")
        private val AUTH_COOKIE_NAMES = setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "uid_tt_ss")

        fun parse(header: String): DouyinCookie {
            require(header.length <= 65536) { "Cookie 过长" }
            val trimmed = header.trim()
            val normalized = if (trimmed.startsWith("cookie:", ignoreCase = true)) {
                trimmed.substring("cookie:".length).trim()
            } else trimmed
            val unwrapped = if (normalized.length >= 2 &&
                ((normalized.first() == '"' && normalized.last() == '"') ||
                    (normalized.first() == '\'' && normalized.last() == '\'')) &&
                '=' in normalized
            ) {
                normalized.substring(1, normalized.length - 1).trim()
            } else normalized
            require(unwrapped.none { it.code < 32 || it.code >= 127 }) { "Cookie 含非法控制字符" }
            val entries = unwrapped.split(';').map(String::trim).filter(String::isNotEmpty)
            val map = LinkedHashMap<String, String>()
            for (entry in entries) {
                val sep = entry.indexOf('=')
                if (sep <= 0) continue
                val name = entry.substring(0, sep).trim()
                if (name.isEmpty() || !name.matches(COOKIE_NAME)) continue
                map[name] = entry.substring(sep + 1).trim()
            }
            if (entries.isNotEmpty()) require(map.isNotEmpty()) { "Cookie 格式无效" }
            return DouyinCookie(map)
        }
    }
}

/** 抖音 Web 客户端通用请求指纹（对齐 `yangyu2004/myDV` `WebClientProfile`）。 */
object DouyinWebProfile {
    const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"
    const val SEC_CH_UA = "\"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\""
    const val SEC_CH_UA_MOBILE = "?0"
    const val SEC_CH_UA_PLATFORM = "\"macOS\""

    fun commonParams(): LinkedHashMap<String, String> = linkedMapOf(
        "device_platform" to "webapp",
        "aid" to "6383",
        "channel" to "channel_pc_web",
        "update_version_code" to "170400",
        "pc_client_type" to "1",
        "version_code" to "190500",
        "version_name" to "19.5.0",
        "cookie_enabled" to "true",
        "screen_width" to "1536",
        "screen_height" to "864",
        "browser_language" to "zh-CN",
        "browser_platform" to "MacIntel",
        "browser_name" to "Chrome",
        "browser_version" to "126.0.0.0",
        "browser_online" to "true",
        "engine_name" to "Blink",
        "engine_version" to "126.0.0.0",
        "os_name" to "Mac OS",
        "os_version" to "10_15_7",
        "cpu_core_num" to "24",
        "device_memory" to "8",
        "platform" to "PC",
        "downlink" to "10",
        "effective_type" to "4g",
        "round_trip_time" to "50",
    )

    fun encodeParameters(parameters: Map<String, String>): String =
        parameters.entries.joinToString("&") { (name, value) ->
            "${URLEncoder.encode(name, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
}

/**
 * 抖音 Web `a_bogus` 请求签名器（复刻 `yangyu2004/myDV` `LegacyRequestSigner`，
 * 复用 NextTV 内置纯 Kotlin [Sm3]，零 BouncyCastle 额外依赖）。
 */
class DouyinSigner(
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
    private val randomPrefix: () -> Int = { Random.nextInt(10_000) },
    private val randomDelay: () -> Int = { Random.nextInt(4, 9) },
) {
    fun sign(method: String, queryParameters: Map<String, String>): String {
        require(method == "GET" || method == "POST")
        val normalized = LinkedHashMap(queryParameters).apply {
            put("msToken", "")
            remove("a_bogus")
        }
        val queryDigest = doubleHash(DouyinWebProfile.encodeParameters(normalized) + "cus")
        val methodDigest = doubleHash(method + "cus")
        val prefix = createPrefix(2, 5, 40) + createPrefix(0, 0, 0) + createPrefix(0, 5, 0)
        val startedAt = currentTimeMillis()
        val finishedAt = startedAt + randomDelay()
        fun byteAt(value: Long, shift: Int) = ((value shr shift) and 255).toInt()
        fun ByteArray.u(index: Int) = this[index].toInt() and 255
        val payload = listOf(
            44, byteAt(finishedAt, 24), 0, 0, 0, 0, 24, queryDigest.u(21),
            methodDigest.u(21), 0, 40, byteAt(finishedAt, 16), 0, 0, 0, 1, 0, 239,
            queryDigest.u(22), methodDigest.u(22), 49, byteAt(finishedAt, 8),
            0, 0, 0, 0, byteAt(finishedAt, 0), 0, 0, 14, byteAt(startedAt, 24), byteAt(startedAt, 16),
            0, byteAt(startedAt, 8), byteAt(startedAt, 0), 3, byteAt(finishedAt, 32), 1,
            byteAt(startedAt, 32), 1, BROWSER_FINGERPRINT.length, 0, 0, 0,
        )
        val checksum = payload.fold(0) { acc, v -> acc xor v }
        val message = (payload + BROWSER_FINGERPRINT.map(Char::code) + checksum)
            .map(Int::toByte)
            .toByteArray()
        return encodeSignature(prefix + rc4Encrypt(message))
    }

    private fun createPrefix(secondMask: Int, thirdMask: Int, fourthMask: Int): ByteArray {
        val r = randomPrefix()
        require(r in 0..9999)
        val upper = r shr 8
        return byteArrayOf(
            ((r and 170) or 1).toByte(),
            ((r and 85) or secondMask).toByte(),
            ((upper and 170) or thirdMask).toByte(),
            ((upper and 85) or fourthMask).toByte(),
        )
    }

    private fun doubleHash(text: String): ByteArray =
        Sm3.hash(Sm3.hash(text.toByteArray(Charsets.UTF_8)))

    private fun rc4Encrypt(bytes: ByteArray): ByteArray {
        val state = IntArray(256) { it }
        var j = 0
        for (i in state.indices) {
            j = (j + state[i] + 'y'.code) and 255
            val tmp = state[i]
            state[i] = state[j]
            state[j] = tmp
        }
        var i = 0
        j = 0
        return ByteArray(bytes.size) { k ->
            i = (i + 1) and 255
            j = (j + state[i]) and 255
            val tmp = state[i]
            state[i] = state[j]
            state[j] = tmp
            (state[(state[i] + state[j]) and 255] xor (bytes[k].toInt() and 255)).toByte()
        }
    }

    private fun encodeSignature(bytes: ByteArray): String = buildString {
        var idx = 0
        while (idx < bytes.size) {
            val rem = bytes.size - idx
            val bits = ((bytes[idx].toInt() and 255) shl 16) or
                (if (rem > 1) (bytes[idx + 1].toInt() and 255) shl 8 else 0) or
                (if (rem > 2) bytes[idx + 2].toInt() and 255 else 0)
            append(ALPHABET[(bits ushr 18) and 63])
            append(ALPHABET[(bits ushr 12) and 63])
            if (rem > 1) append(ALPHABET[(bits ushr 6) and 63])
            if (rem > 2) append(ALPHABET[bits and 63])
            idx += 3
        }
        while (length % 4 != 0) append('=')
    }

    companion object {
        private const val BROWSER_FINGERPRINT =
            "1536|742|1536|864|0|0|0|0|1536|864|1536|864|1536|742|24|24|MacIntel"
        private const val ALPHABET =
            "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe"
    }
}
