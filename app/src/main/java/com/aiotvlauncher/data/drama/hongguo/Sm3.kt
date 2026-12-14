package com.aiotvlauncher.data.drama.hongguo

/**
 * SM3 摘要（GM/T 0004-2012）。
 *
 * 红果的播放签名（`X-Argus`）要用 SM3；Android 的 JCA 里没有这个算法
 * （`MessageDigest.getInstance("SM3")` 在多数 ROM 上抛 `NoSuchAlgorithmException`），
 * 引 BouncyCastle 只为这一个哈希要多吃 7MB 包体，所以这里自己实现一份。
 *
 * 只做单向压缩，不需要 HMAC 等扩展；输入一律按字节数组处理，不做编码转换。
 */
internal object Sm3 {

    private val IV = intArrayOf(
        0x7380166f, 0x4914b2b9.toInt(), 0x172442d7, 0xda8a0600.toInt(),
        0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
    )

    /** 返回 32 字节摘要。 */
    fun hash(data: ByteArray): ByteArray {
        // 填充：0x80 + 若干 0 + 64 位大端比特长度，整体对齐到 64 字节。
        val zeros = (64 - (data.size + 9) % 64) % 64
        val msg = ByteArray(data.size + 1 + zeros + 8)
        System.arraycopy(data, 0, msg, 0, data.size)
        msg[data.size] = 0x80.toByte()
        val bitLen = data.size.toLong() * 8
        for (i in 0 until 8) {
            msg[msg.size - 1 - i] = (bitLen ushr (8 * i)).toByte()
        }

        val v = IV.copyOf()
        val w = IntArray(68)
        val w1 = IntArray(64)

        var off = 0
        while (off < msg.size) {
            for (j in 0 until 16) {
                val p = off + j * 4
                w[j] = ((msg[p].toInt() and 0xff) shl 24) or
                    ((msg[p + 1].toInt() and 0xff) shl 16) or
                    ((msg[p + 2].toInt() and 0xff) shl 8) or
                    (msg[p + 3].toInt() and 0xff)
            }
            for (j in 16 until 68) {
                // P1(x) = x ^ rotl(x,15) ^ rotl(x,23)
                val x = w[j - 16] xor w[j - 9] xor Integer.rotateLeft(w[j - 3], 15)
                val p1 = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)
                w[j] = p1 xor Integer.rotateLeft(w[j - 13], 7) xor w[j - 6]
            }
            for (j in 0 until 64) w1[j] = w[j] xor w[j + 4]

            var a = v[0]; var b = v[1]; var c = v[2]; var d = v[3]
            var e = v[4]; var f = v[5]; var g = v[6]; var h = v[7]

            for (j in 0 until 64) {
                val t = if (j < 16) 0x79cc4519 else 0x7a879d8a.toInt()
                val ss1 = Integer.rotateLeft(
                    Integer.rotateLeft(a, 12) + e + Integer.rotateLeft(t, j),
                    7,
                )
                val ss2 = ss1 xor Integer.rotateLeft(a, 12)
                val ff = if (j < 16) a xor b xor c else (a and b) or (a and c) or (b and c)
                val gg = if (j < 16) e xor f xor g else (e and f) or (e.inv() and g)
                val tt1 = ff + d + ss2 + w1[j]
                val tt2 = gg + h + ss1 + w[j]

                d = c
                c = Integer.rotateLeft(b, 9)
                b = a
                a = tt1
                h = g
                g = Integer.rotateLeft(f, 19)
                f = e
                // P0(x) = x ^ rotl(x,9) ^ rotl(x,17)
                e = tt2 xor Integer.rotateLeft(tt2, 9) xor Integer.rotateLeft(tt2, 17)
            }

            v[0] = v[0] xor a; v[1] = v[1] xor b; v[2] = v[2] xor c; v[3] = v[3] xor d
            v[4] = v[4] xor e; v[5] = v[5] xor f; v[6] = v[6] xor g; v[7] = v[7] xor h
            off += 64
        }

        val out = ByteArray(32)
        for (i in 0 until 8) {
            out[i * 4] = (v[i] ushr 24).toByte()
            out[i * 4 + 1] = (v[i] ushr 16).toByte()
            out[i * 4 + 2] = (v[i] ushr 8).toByte()
            out[i * 4 + 3] = v[i].toByte()
        }
        return out
    }
}
