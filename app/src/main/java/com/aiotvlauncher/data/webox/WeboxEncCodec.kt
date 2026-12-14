package com.aiotvlauncher.data.webox

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * WeBox `WBXJS1.` 加密脚本（`*.webox.enc` / `*.enc`）解码器。
 *
 * ## 封装格式
 * - 前缀：`"WBXJS1."`（7 字节 ASCII）
 * - 正文：`base64url( [key_id: 1 byte][iv: 12 bytes][ciphertext][gcm_tag: 16 bytes] )`（允许省略 `=` 填充）
 * - 算法：`AES-256-GCM`（128 bit tag）
 * - AAD：`b"WBXJS1." + byte(key_id)`
 * - 密钥表：`webox-script-keys.json`，形如 `{"1": "<base64 32-byte key>"}`
 *
 * ## 密钥来源（按优先级，不在仓库内硬编码任何外部闭源密钥）
 * 1. 用户放置或扫码上传到脚本目录的 `webox-script-keys.json`（如 `/sdcard/NextTV/webox/webox-script-keys.json`）；
 * 2. 应用私有兜底目录 `filesDir/webox/webox-script-keys.json`；
 * 3. 可选本地构建资产 `assets/webox/webox-script-keys.json`（若开发者本地自行放入）。
 */
object WeboxEncCodec {

    const val PREFIX = "WBXJS1."
    const val KEYS_FILE_NAME = "webox-script-keys.json"
    private const val ASSET_KEYS_PATH = "webox/$KEYS_FILE_NAME"
    private const val IV_LEN = 12
    private const val TAG_LEN_BYTES = 16
    private const val TAG_LEN_BITS = 128

    sealed interface ReadResult {
        data class Plain(val source: String, val encrypted: Boolean, val keyId: Int? = null) : ReadResult
        data class Failure(val reason: String, val keyId: Int? = null) : ReadResult
    }

    @Volatile
    private var cachedSignature: String = ""

    @Volatile
    private var cachedKeys: Map<Int, ByteArray> = emptyMap()

    /** 判断文本是否以 `WBXJS1.` 加密容器头开头。 */
    fun isEncryptedPayload(text: String): Boolean =
        text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith(PREFIX)

    /** 读取脚本文件；若是 `WBXJS1.` 加密包则自动查找密钥并解密为 UTF-8 明文 JS。 */
    fun readScriptSource(
        file: File,
        searchDirs: List<File> = emptyList(),
        context: Context? = null,
    ): ReadResult {
        val rawText = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
            return ReadResult.Failure("读取失败：${it.message}")
        }
        val trimmed = rawText.trim()
        if (!isEncryptedPayload(trimmed)) {
            if (file.name.endsWith(".enc", ignoreCase = true) && !trimmed.contains("WeBox.define")) {
                return ReadResult.Failure("未知加密格式（非 WBXJS1. 容器）")
            }
            return ReadResult.Plain(rawText, encrypted = false)
        }

        val dirs = buildList {
            file.parentFile?.let { add(it) }
            addAll(searchDirs)
            context?.let { add(File(it.filesDir, "webox")) }
        }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        val keys = loadKeys(dirs, context)
        val keyId = peekKeyId(trimmed)
        if (keys.isEmpty()) {
            val targetDir = dirs.firstOrNull()?.absolutePath ?: "webox 目录"
            return ReadResult.Failure(
                reason = "缺少解密密钥 $KEYS_FILE_NAME（需要 key_id=${keyId ?: "?"}）：请通过扫码上传或放入 $targetDir/$KEYS_FILE_NAME 后重新扫描",
                keyId = keyId,
            )
        }
        if (keyId == null) {
            return ReadResult.Failure("WBXJS1. 密文结构损坏（无法解析 key_id）")
        }
        if (!keys.containsKey(keyId)) {
            return ReadResult.Failure(
                reason = "$KEYS_FILE_NAME 中缺少 key_id=$keyId（已有：${keys.keys.sorted().joinToString(",")}）",
                keyId = keyId,
            )
        }
        return runCatching {
            val plainBytes = decrypt(trimmed.toByteArray(Charsets.US_ASCII), keys)
            ReadResult.Plain(
                source = plainBytes.toString(Charsets.UTF_8),
                encrypted = true,
                keyId = keyId,
            )
        }.getOrElse { e ->
            ReadResult.Failure(
                reason = "WBXJS1. 解密失败（key_id=$keyId）：${e.message ?: e.javaClass.simpleName}",
                keyId = keyId,
            )
        }
    }

    /** 加载当前可用的密钥表（按文件修改时间缓存，零额外 IO 抖动）。 */
    fun loadKeys(searchDirs: List<File>, context: Context? = null): Map<Int, ByteArray> {
        val keyFiles = searchDirs.map { File(it, KEYS_FILE_NAME) }.filter { it.isFile && it.canRead() }
        val sig = buildString {
            keyFiles.forEach { f ->
                append(f.absolutePath).append(':').append(f.lastModified()).append(':').append(f.length()).append(';')
            }
            append("ctx=").append(context != null)
        }
        if (sig == cachedSignature && cachedKeys.isNotEmpty()) {
            return cachedKeys
        }

        val merged = LinkedHashMap<Int, ByteArray>()
        // 先读可选本地 asset（若开发者自行内置），再由用户磁盘文件覆盖（用户文件优先级更高）
        if (context != null) {
            runCatching {
                context.assets.open(ASSET_KEYS_PATH).use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()?.let { json ->
                merged.putAll(parseKeysJson(json))
            }
        }
        for (f in keyFiles.asReversed()) {
            runCatching { f.readText(Charsets.UTF_8) }.getOrNull()?.let { json ->
                merged.putAll(parseKeysJson(json))
            }
        }
        cachedSignature = sig
        cachedKeys = merged
        return merged
    }

    fun invalidateKeyCache() {
        cachedSignature = ""
        cachedKeys = emptyMap()
    }

    /** 解析 `{"1": "<base64 key>"}` JSON 文本。 */
    fun parseKeysJson(jsonText: String): Map<Int, ByteArray> {
        val obj = runCatching { JSONObject(jsonText.trim()) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<Int, ByteArray>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val id = k.trim().toIntOrNull() ?: continue
            val raw = obj.optString(k).trim()
            if (raw.isBlank()) continue
            val decoded = runCatching { decodeBase64Flexible(raw) }.getOrNull() ?: continue
            if (decoded.size in setOf(16, 24, 32)) {
                out[id] = decoded
            }
        }
        return out
    }

    /** 仅窥探 `WBXJS1.` 载荷中的首字节 `key_id`（unsigned 0..255）。 */
    fun peekKeyId(text: String): Int? {
        val trimmed = text.trim()
        if (!trimmed.startsWith(PREFIX)) return null
        val body = trimmed.substring(PREFIX.length).trim()
        if (body.length < 2) return null
        val blob = runCatching { decodeBase64Flexible(body) }.getOrNull() ?: return null
        if (blob.size < 1 + IV_LEN + TAG_LEN_BYTES) return null
        return blob[0].toInt() and 0xFF
    }

    /**
     * 解密 `WBXJS1.` 字节载荷（与参考 Python 实现严格一致）：
     * - `header`: `"WBXJS1."` (7 bytes)
     * - `body`: `base64url([key_id:1][iv:12][ciphertext][gcm_tag:16])`
     * - `cipher`: `AES-256-GCM`, 128-bit tag
     * - `AAD`: `b"WBXJS1." + bytes([key_id])`
     */
    fun decrypt(data: ByteArray, keys: Map<Int, ByteArray>): ByteArray {
        val text = data.toString(Charsets.US_ASCII).trim()
        if (!text.startsWith(PREFIX)) {
            throw IllegalArgumentException("not a WBXJS1. encrypted script")
        }
        val body = text.substring(PREFIX.length).trim()
        val blob = decodeBase64Flexible(body)
        if (blob.size < 1 + IV_LEN + TAG_LEN_BYTES) {
            throw IllegalArgumentException("truncated WBXJS1. payload (${blob.size} bytes)")
        }
        val keyId = blob[0].toInt() and 0xFF
        val key = keys[keyId] ?: throw IllegalArgumentException("unsupported key id: $keyId")
        val iv = blob.copyOfRange(1, 1 + IV_LEN)
        val ctAndTag = blob.copyOfRange(1 + IV_LEN, blob.size)
        val aad = PREFIX.toByteArray(Charsets.US_ASCII) + byteArrayOf(keyId.toByte())

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ctAndTag)
    }

    /**
     * 加密为 `WBXJS1.` 格式（主要用于单元测试与往返校验）。
     */
    internal fun encryptForTest(
        plain: ByteArray,
        keyId: Int,
        key: ByteArray,
        iv: ByteArray = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) },
    ): ByteArray {
        require(iv.size == IV_LEN) { "iv must be 12 bytes" }
        val aad = PREFIX.toByteArray(Charsets.US_ASCII) + byteArrayOf(keyId.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN_BITS, iv))
        cipher.updateAAD(aad)
        val ctAndTag = cipher.doFinal(plain)
        val blob = ByteArray(1 + IV_LEN + ctAndTag.size)
        blob[0] = (keyId and 0xFF).toByte()
        System.arraycopy(iv, 0, blob, 1, IV_LEN)
        System.arraycopy(ctAndTag, 0, blob, 1 + IV_LEN, ctAndTag.size)
        return (PREFIX + encodeBase64UrlNoPad(blob)).toByteArray(Charsets.US_ASCII)
    }

    /**
     * 纯 Kotlin Base64 / Base64URL 解码器（同时兼容标准 `+/` 与 URL 安全 `-_`，自动补齐 `=` 填充），
     * 兼容 Android API 21 且可在纯 JVM 单元测试中直接运行。
     */
    internal fun decodeBase64Flexible(input: String): ByteArray {
        val clean = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '-' -> append('+')
                    '_' -> append('/')
                    ' ', '\t', '\r', '\n' -> Unit
                    else -> append(ch)
                }
            }
        }
        val padLen = (4 - (clean.length % 4)) % 4
        val padded = if (padLen == 0) clean else clean + "=".repeat(padLen)
        if (padded.isEmpty()) return ByteArray(0)
        val out = ByteArray((padded.length / 4) * 3)
        var outPos = 0
        var i = 0
        while (i < padded.length) {
            val c0 = b64Val(padded[i])
            val c1 = b64Val(padded[i + 1])
            val ch2 = padded[i + 2]
            val ch3 = padded[i + 3]
            val c2 = if (ch2 == '=') 0 else b64Val(ch2)
            val c3 = if (ch3 == '=') 0 else b64Val(ch3)
            if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) {
                throw IllegalArgumentException("invalid base64 character at index $i")
            }
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outPos++] = ((triple ushr 16) and 0xFF).toByte()
            if (ch2 != '=') out[outPos++] = ((triple ushr 8) and 0xFF).toByte()
            if (ch3 != '=') out[outPos++] = (triple and 0xFF).toByte()
            i += 4
        }
        return if (outPos == out.size) out else out.copyOf(outPos)
    }

    internal fun encodeBase64UrlNoPad(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            out.append(alphabet[(b0 ushr 2) and 0x3F])
            out.append(alphabet[((b0 and 0x03) shl 4) or ((b1 ushr 4) and 0x0F)])
            if (has1) out.append(alphabet[((b1 and 0x0F) shl 2) or ((b2 ushr 6) and 0x03)])
            if (has2) out.append(alphabet[b2 and 0x3F])
            i += 3
        }
        return out.toString()
    }

    private fun b64Val(c: Char): Int = when (c) {
        in 'A'..'Z' -> c.code - 'A'.code
        in 'a'..'z' -> c.code - 'a'.code + 26
        in '0'..'9' -> c.code - '0'.code + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}
