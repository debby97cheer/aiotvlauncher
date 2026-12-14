package com.aiotvlauncher.data.drama.hongguo

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 红果**播放接口专用**签名（Argus / Ladon）。
 *
 * ## 为什么不是内容接口那套
 * 播放接口有独立的签名体系：参数更多（aid / licenseId / installId / 摘要），
 * 且算法与内容接口完全不同。历史上照搬内容接口（或早期版本）的签名，
 * 服务端会**返回空 200**——不报错、不给错误码，看起来就像接口挂了。
 *
 * ## 与旧实现的差异（这是之前几轮一直空响应的直接原因）
 * | 项 | 旧（早期版本） | 现行 |
 * |---|---|---|
 * | `X-Gorgon` | 发送 | **不发送**（多余的头会被判异常客户端） |
 * | Argus 加密 | 72 轮自研编排 + AES | protobuf → **SIMON-ECB** → 掩码 → 反转 → AES-CBC |
 * | Argus 字段 8 / 9 | `v04.07.01` / 135135744 | `v04.04.05` / 134744640 |
 * | Argus 字段 23 | 机型串 + `update_64` | 固定 `NX551J` / 8196 / 0x80e0d800 |
 * | Argus 字段 16 | 空 | installId（匿名链路为空串） |
 *
 * 只做「按协议把请求签出来」，不涉及解密或绕过授权的内容。
 * 常量是公开协议常量，不含任何账号凭证。
 */
internal object HgSign {

    private const val LICENSE_ID = 1611921764L
    private const val AID = 8662L

    private val SIGN_KEY =
        hex("fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304")
    private val AES_KEY = hex("d31e3718288a1027baab59f146a09a9c")
    private val AES_IV = hex("ea180a0336ed352fcd24e4d50018ae54")
    private val MAGIC8 = hex("f2f7fcfff2f7fcff")
    private val TAIL9 = hex("eafb2cfe8568519154")

    private val random = SecureRandom()

    /**
     * 生成播放请求的签名头。
     *
     * @param query 实际发出的 query（不含 `?`），顺序必须与发送时完全一致
     * @param body  实际发出的 body；GET 传 null
     * @param ts    秒级时间戳
     */
    fun headers(
        query: String,
        body: ByteArray?,
        ts: Long = System.currentTimeMillis() / 1000,
        aid: Long = AID,
    ): Map<String, String> {
        val stub = if (body != null && body.isNotEmpty()) hex(md5(body)) else ""
        val randField = ByteBuffer.wrap(ByteArray(4).also { random.nextBytes(it) })
            .order(ByteOrder.LITTLE_ENDIAN).int
        val ladonSalt = ByteArray(4).also { random.nextBytes(it) }

        return linkedMapOf(
            "X-SS-Req-Ticket" to (ts * 1000).toString(),
            "X-Khronos" to ts.toString(),
            "X-Ladon" to ladon(ts, LICENSE_ID, aid, ladonSalt),
            "X-Argus" to argus(query, stub, ts, aid, deviceIdOf(query), randField),
        ).apply { if (stub.isNotEmpty()) put("X-SS-STUB", stub) }
    }

    /** 从 query 里取 device_id（Argus 需要它参与摘要）。 */
    private fun deviceIdOf(query: String): String =
        query.split('&').firstOrNull { it.substringBefore('=') == "device_id" }
            ?.substringAfter('=', "")
            .orEmpty()

    private fun versionNameOf(query: String): String =
        query.split('&').firstOrNull { it.substringBefore('=') == "version_name" }
            ?.substringAfter('=', "")
            .orEmpty()

    // ----------------------------------------------------------------- Argus

    private fun argus(
        query: String,
        stubHex: String,
        ts: Long,
        aid: Long,
        deviceId: String,
        randField: Int,
    ): String {
        val nested = proto {
            varint(1, 1); varint(2, 1); varint(3, 1); varint(7, 0xc792ecccL)
        }
        val deviceTag = proto {
            utf8(1, "NX551J"); varint(2, 8196); varint(4, 0x80e0d800L)
        }
        val bean = proto {
            varint(1, 1077940818L)
            varint(2, 2)
            varint(3, randField.toLong() and 0xFFFFFFFFL)
            utf8(4, (if (aid == 0L) 1967L else aid).toString())
            utf8(5, deviceId)
            utf8(6, (if (LICENSE_ID == 0L) 1967L else LICENSE_ID).toString())
            utf8(7, versionNameOf(query))
            utf8(8, "v04.04.05-ov-android")
            varint(9, 134744640L)
            bytes(10, ByteArray(8))
            varint(11, 0)
            varint(12, ts shl 1)
            bytes(13, bodyHash(stubHex))
            bytes(14, queryHash(query))
            message(15, nested)
            utf8(16, "")
            utf8(20, "none")
            varint(21, 738)
            message(23, deviceTag)
            varint(25, 2)
        }

        val padded = pad16(bean)
        val keys = LongArray(4) { word(SIGN_KEY, it * 8) }
        val framed = ByteArray(MAGIC8.size + padded.size + TAIL9.size)
        System.arraycopy(MAGIC8, 0, framed, 0, MAGIC8.size)
        var at = 0
        var out = MAGIC8.size
        while (at < padded.size) {
            val enc = simon(word(padded, at), word(padded, at + 8), keys)
            putLong(framed, out, enc[0])
            putLong(framed, out + 8, enc[1])
            at += 16
            out += 16
        }
        System.arraycopy(TAIL9, 0, framed, framed.size - TAIL9.size, TAIL9.size)
        for (i in 8 until framed.size) framed[i] = (framed[i].toInt() xor MAGIC8[i % 8].toInt()).toByte()

        val reversed = ByteArray(framed.size + 2)
        for (i in framed.indices) reversed[i] = framed[framed.size - 1 - i]
        reversed[framed.size] = 'a'.code.toByte()
        reversed[framed.size + 1] = 'o'.code.toByte()

        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(AES_KEY, "AES"),
            IvParameterSpec(AES_IV),
        )
        val encrypted = cipher.doFinal(pad16(reversed))
        val body = ByteArray(2 + encrypted.size)
        body[0] = 0xf2.toByte()
        body[1] = 0x81.toByte()
        System.arraycopy(encrypted, 0, body, 2, encrypted.size)
        return Base64.encodeToString(body, Base64.NO_WRAP)
    }

    private fun bodyHash(stubHex: String): ByteArray {
        if (stubHex.isEmpty()) return Sm3.hash(ByteArray(16)).copyOf(6)
        val raw = if (stubHex.matches(Regex("(?i)(?:[a-f\\d]{2})+"))) hex(stubHex) else ByteArray(0)
        return Sm3.hash(raw).copyOf(6)
    }

    private fun queryHash(query: String): ByteArray =
        if (query.isEmpty()) Sm3.hash(ByteArray(16)).copyOf(6)
        else Sm3.hash(query.toByteArray(Charsets.UTF_8)).copyOf(6)

    // ----------------------------------------------------------- SIMON-ECB

    private fun simon(left: Long, right: Long, key: LongArray): LongArray {
        val expanded = LongArray(72)
        for (i in 0..3) expanded[i] = key[i]
        for (i in 4..71) {
            var tmp = java.lang.Long.rotateRight(expanded[i - 1], 3) xor expanded[i - 3]
            tmp = tmp xor java.lang.Long.rotateRight(tmp, 1)
            val bit = (0x3dc94c3a046d678bL ushr ((i - 4) % 62)) and 1L
            expanded[i] = expanded[i - 4].inv() xor tmp xor bit xor 3L
        }
        var x = left
        var y = right
        for (roundKey in expanded) {
            val previous = y
            y = x xor
                (java.lang.Long.rotateLeft(y, 1) and java.lang.Long.rotateLeft(y, 8)) xor
                java.lang.Long.rotateLeft(y, 2) xor
                roundKey
            x = previous
        }
        return longArrayOf(x, y)
    }

    // ----------------------------------------------------------------- Ladon

    private fun ladon(ts: Long, licenseId: Long, aid: Long, salt: ByteArray): String {
        val aidText = aid.toString()
        val ascii = hex(md5(salt + aidText.toByteArray(Charsets.US_ASCII)))
            .toByteArray(Charsets.US_ASCII)
        val word0 = word(ascii, 0)
        val word8 = word(ascii, 8)
        val queue = ArrayDeque<Long>()
        queue.addLast(word(ascii, 16))
        queue.addLast(word(ascii, 24))
        val table = LongArray(35)
        table[0] = word0
        var a = word0
        var b = word8
        for (i in 0..33) {
            var next = java.lang.Long.rotateRight(b, 8) + a
            next = next xor i.toLong()
            queue.addLast(next)
            next = next xor java.lang.Long.rotateLeft(a, 3)
            table[i + 1] = next
            a = next
            b = queue.removeFirst()
        }
        val input = pad16("$ts-$licenseId-$aidText".toByteArray(Charsets.US_ASCII))
        val out = ByteArray(input.size)
        var at = 0
        while (at < input.size) {
            var x = word(input, at)
            var y = word(input, at + 8)
            for (i in 0..33) {
                y = table[i] xor (x + java.lang.Long.rotateRight(y, 8))
                x = y xor java.lang.Long.rotateLeft(x, 3)
            }
            putLong(out, at, x)
            putLong(out, at + 8, y)
            at += 16
        }
        return Base64.encodeToString(salt + out, Base64.NO_WRAP)
    }

    // ----------------------------------------------------------------- utils

    fun md5(b: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(b)

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun putLong(target: ByteArray, at: Int, value: Long) {
        for (i in 0..7) target[at + i] = ((value ushr (i * 8)) and 0xff).toByte()
    }

    private fun word(b: ByteArray, at: Int): Long =
        ByteBuffer.wrap(b, at, 8).order(ByteOrder.LITTLE_ENDIAN).long

    private fun pad16(b: ByteArray): ByteArray {
        val pad = 16 - b.size % 16
        return b + ByteArray(pad) { pad.toByte() }
    }

    /** 极简 protobuf 写入器；varint 截断到低 32 位，与协议一致。 */
    private class Proto {
        private val out = ByteArrayOutputStream()

        fun varint(tag: Int, value: Long) {
            writeVarint((tag.toLong() shl 3) and 0xFFFFFFFFL)
            writeVarint(value and 0xFFFFFFFFL)
        }

        fun utf8(tag: Int, value: String) {
            bytes(tag, value.toByteArray(Charsets.UTF_8))
        }

        fun bytes(tag: Int, value: ByteArray) {
            writeVarint(((tag.toLong() shl 3) or 2L) and 0xFFFFFFFFL)
            writeVarint(value.size.toLong() and 0xFFFFFFFFL)
            out.write(value, 0, value.size)
        }

        fun message(tag: Int, value: ByteArray) = bytes(tag, value)

        private fun writeVarint(value: Long) {
            var n = value and 0xFFFFFFFFL
            while ((n and 0x7FL.inv()) != 0L) {
                out.write(((n or 0x80L).toInt()) and 0xff)
                n = n ushr 7
            }
            out.write((n and 0x7f).toInt())
        }

        fun toBytes(): ByteArray = out.toByteArray()
    }

    private fun proto(block: Proto.() -> Unit): ByteArray = Proto().apply(block).toBytes()
}
