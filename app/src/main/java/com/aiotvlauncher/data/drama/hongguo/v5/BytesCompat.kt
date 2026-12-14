// SPDX-License-Identifier: GPL-3.0-only
// Kotlin port of drpys 22261adfa31435e3b3ef5a730b8a2a75bcaf1715 (hongguoTV);
// byte utilities from hongguoTV Bytes.kt, SM3 from HgSign6.kt (pure Kotlin).
package com.aiotvlauncher.data.drama.hongguo.v5

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun Byte.u() = toInt() and 255

internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0)
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.u()) }

internal fun decode64(s: String): ByteArray {
    val normalized = s.replace('-', '+').replace('_', '/')
    require(normalized.length % 4 != 1) { "Invalid Base64 length" }
    return Base64.getDecoder().decode(normalized.padEnd((normalized.length + 3) / 4 * 4, '='))
}

internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

internal fun le32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

internal fun be32(n: Int) = ByteBuffer.allocate(4).putInt(n).array()

internal fun le64(n: Long) =
    ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

internal fun ByteArray.i32(at: Int, little: Boolean = false) =
    ByteBuffer.wrap(this, at, 4)
        .order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        .int

internal fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffffffffL

internal fun ByteArray.i64(at: Int, little: Boolean = false) =
    ByteBuffer.wrap(this, at, 8)
        .order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        .long

internal fun digest(algorithm: String, value: ByteArray): ByteArray =
    MessageDigest.getInstance(algorithm).digest(value)

// ---- SM3 (pure Kotlin, copied verbatim from HgSign6.kt; GM/T 0004-2012 standard) ----
private val SM3_IV: IntArray = intArrayOf(
    0x7380166f, 0x4914b2b9.toInt(), 0x172442d7, 0xda8a0600.toInt(),
    0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
)

private fun sm3P0(x: Int): Int = x xor Integer.rotateLeft(x, 9) xor Integer.rotateLeft(x, 17)

private fun sm3P1(x: Int): Int = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)

private fun sm3SrcB(b: ByteArray, i: Int): Int = if (i >= 0 && i < b.size) b[i].toInt() and 0xff else 0

private fun sm3SetByte(b: ByteArray, i: Int, v: Int) {
    if (i >= 0 && i < b.size) b[i] = v.toByte()
}

private fun sm3ReadBe32(b: ByteArray, off: Int): Int =
    (sm3SrcB(b, off) shl 24) or (sm3SrcB(b, off + 1) shl 16) or
        (sm3SrcB(b, off + 2) shl 8) or sm3SrcB(b, off + 3)

private fun sm3PutBe32(b: ByteArray, off: Int, v: Int) {
    sm3SetByte(b, off, v ushr 24)
    sm3SetByte(b, off + 1, v ushr 16)
    sm3SetByte(b, off + 2, v ushr 8)
    sm3SetByte(b, off + 3, v)
}

internal fun sm3(data: ByteArray): ByteArray {
    val h = SM3_IV.copyOf()

    val buf = ByteArrayOutputStream(data.size + 72)
    buf.write(data, 0, data.size)
    buf.write(0x80)
    while (buf.size() % 64 != 56) buf.write(0)
    val bitLen = data.size.toLong() * 8
    for (i in 7 downTo 0) buf.write(((bitLen ushr (8 * i)) and 0xff).toInt())
    val msg = buf.toByteArray()

    val w = IntArray(68)
    val w1 = IntArray(64)
    var i = 0
    while (i < msg.size) {
        for (j in 0 until 16) w[j] = sm3ReadBe32(msg, i + j * 4)
        for (j in 16 until 68) {
            w[j] = sm3P1(w[j - 16] xor w[j - 9] xor Integer.rotateLeft(w[j - 3], 15)) xor
                Integer.rotateLeft(w[j - 13], 7) xor w[j - 6]
        }
        for (j in 0 until 64) w1[j] = w[j] xor w[j + 4]

        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        var f = h[5]
        var g = h[6]
        var hh = h[7]
        for (j in 0 until 64) {
            val tj = if (j < 16) 0x79cc4519 else 0x7a879d8a
            val ss1 = Integer.rotateLeft(
                Integer.rotateLeft(a, 12) + e + Integer.rotateLeft(tj, j),
                7,
            )
            val ss2 = ss1 xor Integer.rotateLeft(a, 12)
            val ff = if (j < 16) a xor b xor c else (a and b) or (a and c) or (b and c)
            val gg = if (j < 16) e xor f xor g else (e and f) or (e.inv() and g)
            val tt1 = ff + d + ss2 + w1[j]
            val tt2 = gg + hh + ss1 + w[j]
            d = c
            c = Integer.rotateLeft(b, 9)
            b = a
            a = tt1
            hh = g
            g = Integer.rotateLeft(f, 19)
            f = e
            e = sm3P0(tt2)
        }
        h[0] = h[0] xor a
        h[1] = h[1] xor b
        h[2] = h[2] xor c
        h[3] = h[3] xor d
        h[4] = h[4] xor e
        h[5] = h[5] xor f
        h[6] = h[6] xor g
        h[7] = h[7] xor hh
        i += 64
    }

    val out = ByteArray(32)
    for (k in 0 until 8) sm3PutBe32(out, k * 4, h[k])
    return out
}
// ---- end SM3 ----

internal fun aes(mode: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    Cipher.getInstance("AES/$mode/NoPadding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(data)
    }

internal fun xor(a: ByteArray, b: ByteArray) =
    ByteArray(a.size) { (a[it].u() xor b[it % b.size].u()).toByte() }

internal fun rol(v: Int, n: Int) = Integer.rotateLeft(v, n)

internal fun ror(v: Int, n: Int) = Integer.rotateRight(v, n)
