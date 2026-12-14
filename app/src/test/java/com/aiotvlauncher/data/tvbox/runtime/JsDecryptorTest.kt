package com.aiotvlauncher.data.tvbox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** JS 解密：明文/编码/转义/AES（含 CryptoJS OpenSSL 口令）/组合与异常。 */
class JsDecryptorTest {

    private val media = "https://cdn.example.com/hls/a.m3u8?token=1&t=2"
    private val key = "0123456789abcdef0123456789abcdef" // 32 字节
    private val iv = "abcdef0123456789"                  // 16 字节
    private val pass = "nexttv-secret"

    private fun encrypt(plain: String, k: ByteArray, v: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(v))
        return c.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    private fun b64(bytes: ByteArray): String = SpiderHostApi.base64Encode(bytes)

    @Test
    fun `明文与 JSON 字段直接抽链`() {
        assertEquals(media, JsDecryptor.extractUrl("var src = \"$media\";"))
        assertEquals(media, JsDecryptor.decrypt("{\"playUrl\":\"$media\"}")?.url)
        assertEquals(media, JsDecryptor.decrypt("{\"data\":{\"list\":[{\"url\":\"$media\"}]}}")?.url)
        assertEquals("plain", JsDecryptor.decrypt("{\"playUrl\":\"$media\"}")?.method)
        // 允许无后缀的播放地址（JSON 字段明确写了 url）
        assertEquals("https://cdn.example.com/api/stream?id=1", JsDecryptor.extractUrl("{\"url\":\"https://cdn.example.com/api/stream?id=1\"}"))
    }

    @Test
    fun `反斜杠 unicode hex 与 HTML 实体转义`() {
        val escaped = "https:\\/\\/cdn.example.com\\/hls\\/a.m3u8?token=1\\u0026t=2"
        assertEquals(media, JsDecryptor.extractUrl(escaped))
        assertEquals(media, JsDecryptor.decrypt("{\"url\":\"$escaped\"}")?.url)
        assertEquals("https://x.example.com/a.m3u8?a=1&b=2", JsDecryptor.unescape("https://x.example.com/a.m3u8?a=1&amp;b=2"))
        val hexChars = "\\x68\\x74\\x74\\x70\\x73\\x3a\\x2f\\x2f"
        assertTrue(JsDecryptor.unescape(hexChars).startsWith("https://"))
    }

    @Test
    fun `Base64 Hex 与多层包裹`() {
        val inner = "{\"playUrl\":\"$media\"}"
        val one = b64(inner.toByteArray(Charsets.UTF_8))
        assertEquals(media, JsDecryptor.decrypt(one)?.url)
        val two = b64(one.toByteArray(Charsets.UTF_8))
        assertEquals(media, JsDecryptor.decrypt(two)?.url)

        val hex = inner.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(media, JsDecryptor.decrypt(hex)?.url)
        assertNull(JsDecryptor.decodeBase64Flexible("https://x.example.com/a.m3u8"))
        assertNull(JsDecryptor.decodeHex("not-hex-at-all"))
        assertEquals(inner, String(JsDecryptor.decodeHex(hex)!!, Charsets.UTF_8))
    }

    @Test
    fun `AES-CBC 显式 key 与 iv 解出加密 JSON`() {
        val plain = "{\"url\":\"$media\",\"header\":{\"Referer\":\"https://m.example.com/\"}}"
        val cipher = b64(encrypt(plain, key.toByteArray(), iv.toByteArray()))
        val out = JsDecryptor.decrypt(cipher, DecryptHints(key = key, iv = iv))
        assertNotNull(out)
        assertEquals(media, out?.url)
        assertTrue(out?.method.orEmpty().startsWith("aes"))
        assertTrue(out?.confidence ?: 0 >= 80)
        // 错误密钥解不出（PKCS5 padding 校验会失败）
        assertNull(JsDecryptor.decrypt(cipher, DecryptHints(key = "wrong-key", iv = iv)))
    }

    @Test
    fun `CryptoJS OpenSSL 口令模式 Salted__ 可解`() {
        val plain = "{\"playUrl\":\"$media\"}"
        val salt = ByteArray(8) { (it + 1).toByte() }
        val (k, v) = JsDecryptor.evpBytesToKey(pass, salt, 32, 16)
        val body = encrypt(plain, k, v)
        val wrapped = "Salted__".toByteArray(Charsets.ISO_8859_1) + salt + body
        val cipher = b64(wrapped)

        assertEquals(plain, JsDecryptor.aesPassphraseDecrypt(cipher, pass))
        val out = JsDecryptor.decrypt(cipher, DecryptHints(passphrase = pass))
        assertNotNull(out)
        assertEquals(media, out?.url)
        assertNull(JsDecryptor.aesPassphraseDecrypt(cipher, "wrong-pass"))
        // 口令不对时也可能碰出合法 padding，但抽不出正确的播放地址
        val wrong = JsDecryptor.decrypt(cipher, DecryptHints(passphrase = "wrong-pass"))
        assertTrue(wrong == null || wrong.url != media)
    }

    @Test
    fun `响应体自带 key 与 iv 时优先用页面自己的钥匙`() {
        val plain = "{\"m3u8\":\"$media\"}"
        val body = encrypt(plain, key.toByteArray(), iv.toByteArray())
        val payload = RuntimeJson.stringify(
            mapOf(
                "encrypted" to b64(body),
                "key" to key,
                "iv" to iv,
            ),
        )
        val out = JsDecryptor.decrypt(payload)
        assertNotNull(out)
        assertEquals(media, out?.url)
    }

    @Test
    fun `AES 后再包一层 Base64 也能逐层解开`() {
        val plain = "{\"url\":\"$media\"}"
        val inner = b64(encrypt(plain, key.toByteArray(), iv.toByteArray()))
        val outer = b64(inner.toByteArray(Charsets.UTF_8))
        assertEquals(media, JsDecryptor.decrypt(outer, DecryptHints(key = key, iv = iv))?.url)
    }

    @Test
    fun `配置 ext 的 decrypt 段提供密钥线索`() {
        val cfg = RuntimeConfig(ext = "{\"decrypt\":{\"key\":\"$key\",\"iv\":\"$iv\",\"passphrase\":\"$pass\"}}")
        val hints = JsDecryptor.hintsFromConfig(cfg)
        assertEquals(key, hints.key)
        assertEquals(iv, hints.iv)
        assertEquals(pass, hints.passphrase)
        assertEquals(DecryptHints(), JsDecryptor.hintsFromConfig(RuntimeConfig()))
        assertEquals(DecryptHints(), JsDecryptor.hintsFromConfig(null))
    }

    @Test
    fun `异常输入一律返回 null 而不是抛`() {
        assertNull(JsDecryptor.decrypt(""))
        assertNull(JsDecryptor.decrypt("   "))
        assertNull(JsDecryptor.decrypt("hello world, nothing here"))
        assertNull(JsDecryptor.decrypt("{坏 JSON"))
        assertNull(JsDecryptor.decrypt("YWJjZGVmZ2hpamtsbW5vcA==")) // 解出来是乱码，不是 URL
        assertNull(JsDecryptor.decrypt("x".repeat(600 * 1024)))
        assertNull(JsDecryptor.aesAttempt("", key, iv, pass))
        assertNull(JsDecryptor.aesPassphraseDecrypt("YWJjZGVmZ2hpamtsbW5vcA==", pass))
        assertNull(JsDecryptor.extractUrl("<html><body>没有地址</body></html>"))
        // 普通网页链接不能被当成片源
        assertNull(JsDecryptor.decrypt("{\"url\":\"https://example.com/about\"}"))
        assertNull(JsDecryptor.decodeBase64Flexible(""))
        assertNull(JsDecryptor.decodeHex(""))
    }

    @Test
    fun `evpBytesToKey 结果与 salt 口令确定相关`() {
        val salt = ByteArray(8) { 7 }
        val a = JsDecryptor.evpBytesToKey(pass, salt, 32, 16)
        val b = JsDecryptor.evpBytesToKey(pass, salt, 32, 16)
        assertTrue(a.first.contentEquals(b.first))
        assertTrue(a.second.contentEquals(b.second))
        assertEquals(32, a.first.size)
        assertEquals(16, a.second.size)
        assertFalse(a.first.contentEquals(JsDecryptor.evpBytesToKey("other", salt, 32, 16).first))
    }
}
