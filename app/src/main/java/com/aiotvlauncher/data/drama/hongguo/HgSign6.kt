package com.aiotvlauncher.data.drama.hongguo

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 红果「六个签名请求头」的 Kotlin 实现：x-gorgon / x-khronos / x-ladon /
 * x-argus / x-helios / x-medusa。
 *
 * 逐函数移植自 Go 版 `sign6.go`（该文件本身移植自 pure-sign.js，为唯一权威源）。
 *
 * ## 移植约定（与 Go 版一一对应）
 * - Go 的 `uint32` 用 Kotlin `Int` 承载：位型完全一致；需要逻辑右移处一律
 *   `ushr`，循环移位一律 `Integer.rotateLeft/rotateRight`（负数距离即反向）。
 * - Go 的 `uint64` 用 Kotlin `Long` 承载，无符号右移用 `ushr`；从
 *   `uint32`/`uint64` 显式转 `int64` 的地方（如 `int64(ivV1)`）必须先
 *   `and 0xFFFFFFFFL` 零扩展，否则符号位会带进来。
 * - JS 数组 / Buffer 越界读按 0、越界写静默忽略，由 [srcB] / [setByte] /
 *   [aesSrc] / [aesPut] 复刻。
 * - 纯 JVM：base64 用 `java.util.Base64`，不依赖 `android.util.Base64`，不发网络请求。
 *
 * 只保留 `Sign` 实际用到的链路；函数名与循环边界尽量与 Go 版逐行对照。
 */
internal object HgSign6 {

    // ==================== 对外入口 ====================

    /**
     * 计算一组签名头。
     *
     * @param rawUrl 最终发出的完整 URL（含 query，签名对 query 字节级敏感）
     * @param body   请求体字节；GET 传 null
     * @param khronos 秒级时间戳，<=0 时取当前时间
     * @return 恰好六个键（小写）的签名头
     */
    fun sign(rawUrl: String, body: ByteArray?, khronos: Long): Map<String, String> {
        var ts = khronos
        if (ts <= 0) ts = System.currentTimeMillis() / 1000
        val gorgonRandom = rndInt(65536)
        val query = queryOf(rawUrl)
        val out = LinkedHashMap<String, String>(8)
        out["x-gorgon"] = xGorgon(query, body, ts, gorgonRandom)
        out["x-khronos"] = ts.toString()
        out["x-ladon"] = base64Std(be32(ts.toInt()))
        out["x-argus"] = base64Std(le32(ts.toInt()))
        out["x-helios"] = helios(ts)
        out["x-medusa"] = buildMedusa(
            rawUrl, body, ts,
            paramOf(query, "device_id", "0"),
            paramOf(query, "version_name", "7.1.3.32"),
        )
        return out
    }

    /**
     * 与 [hashF13] 相同的分支计算；返回 1 时服务端不认，调用方应抖动 _rticket 避开。
     * 取值 0 / 2 走 hashF13 的两条实现分支，1 是服务端拒绝的分支。
     */
    fun branchOf(rawUrl: String, body: ByteArray?, khronos: Long): Int {
        val bodyMd5 = if (body != null && body.isNotEmpty()) md5Of(body) else ByteArray(16)
        val q = sm3(queryOf(rawUrl).toByteArray(Charsets.UTF_8))
        val iv = getIv(getIv(getIv(0x20230928, q), bodyMd5), le32(khronos.toInt()))
        val low = iv and 15
        return low - ((low * 171) ushr 9) * 3
    }

    // ==================== 测试转调（不改变算法） ====================

    internal fun sm3ForTest(data: ByteArray): ByteArray = sm3(data)

    internal fun hashF13ForTest(
        querySm3: ByteArray,
        bodyMd5: ByteArray,
        tsBytes: ByteArray,
        khronos: Long,
    ): ByteArray = hashF13(querySm3, bodyMd5, tsBytes, khronos)

    internal fun queryOfForTest(rawUrl: String): String = queryOf(rawUrl)

    internal fun md5ForTest(data: ByteArray): ByteArray = md5Of(data)

    internal fun le32ForTest(v: Int): ByteArray = le32(v)

    internal fun be32ForTest(v: Int): ByteArray = be32(v)

    internal fun hexForTest(b: ByteArray): String = hexString(b)
}

// ==================== 常量（从 sign6.go 逐项抄录） ====================

/** SBOX：1024 字节，按 khronos&3 选 256 字节一段。 */
private val SBOX: ByteArray = mustBase64(
    "+n0Ia5xZs0sEXznQOEqRmQBnpiCf9U2Ccybu3xhmgzOAAxn72f6uqqmwUsYL83klTni0NqxdGieeiNu9PGPsSRXBMB/cuFbUbM3KCUPINaPvHvSW0vwOcnuUhNHqRVpiAj/TEoE0K91+5ijypUYTATsh9mE3KSoN7Yyvv51cuyR2D3XkU4nhmI2xmmVwT1RMWKtub4sjxAcRDLrPoKSO2AU9FLLadMPX577Wf95IFj6FkKFVt3dCIsmGUC4X+WQxLJvxbRxEaOPpqJOXyzJX6+Vxaq3AzMfF/WAdoi1Hp+JRaV56zgpBtpWP97mH4DoGEIq1+FvV8LyS/3wvwugbQOwb2r26mJEMsiuDQTRn+wrYdrVGBVlhI3WQhyrjUBVMrLF5667llUcEaPCGPVGLD8qO5LlO8hKCvA7V9+8oJc9bXelqVQLhM76T5/WtnT45JKji+hdX0HoNCDDWuKON/QeaxB5uImSX0h2wv0VmP2zd2yeApxHcpsVS+MC2yFwAc2B7oBkTqsk1SEvTpM2fmfMQREBUfin0Bh+iq6EvPPavhWI2IX9e3yAas7Tm/3KEj2UmlFp36kN4x0rMLBRrxuh0U/zUHM4xcAMYjJY4MonxOl/X+alpt2M3WMI7w3HLnpIBigtNiJu7T21v4P6lSd5WFgntnMEt7oF92XzRLkJbTcGmXepE/UVOG6E/0YnhfS+q26utWcuxzpooyeD2cDlK1/8w9d28VzsRjbLuALbmGlp8+d7EzS6Au7lMpZ+ECMZvQmzwJ+eLOpxR+2chdUExp8ogQyq3v9l68rX4jCwjg0+PYKAEEzcU4wHFY2ZcdIHfWL1okD3SszT0GZMyKdZJrg1L2AeerB4tC0C4crp2EHGo5FYdSP7lwkeR2ocmnR+Ia8CYviUJlzOjhRZef9xuVOn3qcjow3fQgivsAmKKkg4+sA8F8/GWeDiGNhg8JM8KtFPMYWWkx5TVFX5t73kiNRJqjlIGVXtGZFCV4gzt0xcDopuZ6xz8r9Rzafpf9ywev8jh8592gHFIqpStZPuJxmDDMrNN0uBE3V+oscdoIzTJbRJ/t+sVvqnReJOgDJKk10fjisJwqyZBmnmn2BSFj8BvVtCMEbkuPOKdzw7eA11GPs04Qw8zWtkaZWwiO/wwpojqN6K0jY5RnNZA7vn4hPSul+nKCkVnVwQvg1zVxcSCtqORmB9KrJaBbssbCQivGJVJfVTt+hYxOtq4ZvWl8f4QAQZ0zGPffCgl9s6yT4vlvIdpu4YhBwA25wtQWZsc6GJYGWHyvSdeuh3mmUI9DSq13Fsp8C1MU3tqc04/df9LoTUXVXI5INOw/e8C7Hd+5CvbkMEFnnrUUmskEw==",
)

/** BRANCH2_ORDERS：320 字节（20 组 × 16 字节消息编排表）。 */
private val BRANCH2_ORDERS: ByteArray = mustUnhex(
    "0f0704000908030a060b050d0e010c020f05080c0009020103070e060b0a0d04060500070c000a04080f010b0d09020e060b02050403080101070a000d0c090e0d070e0f0b0208030c0509010004060a0d0902060f0b0a040807000c0503010e0c090f07060f030e020d0405010b0a000c050a090e0802040407030f01060b000b0f0408020a0700090d06010e03050c0b060a0508020c03070f0e090d0001040906080f050800040a0b030d01020c0e090d0c0604070a03030f00080105020e01000d0f090a0b0e0402080703060c0501080a0c0f0905060b000304020e070d04080f000c0f0e0d0a01060207090503040205080d0b0a0606000e0f070c09030a08040f000b01060d0c0709030e05020a070b050f00020e0108030d0c0609040d070f08050f06040b0a0e0c090002030d0c020704010b0e0e08060f09050003",
)

private val MEDUSA_SIGN_KEY: ByteArray = mustUnhex("8ebdfa3806ecc5cee79423e6029ed82540bc2218bb7eaef71cb691f7aa8aa2f5")
private val MEDUSA_AES_KEY: ByteArray = mustUnhex("f1593376766ea98d34f31b057a9d5be4")
private val MEDUSA_AES_IV: ByteArray = mustUnhex("1fe109a4125283f418de9e051a969e12")
private val MEDUSA_MAGIC16: ByteArray = mustUnhex("f7e85ffad7d7dc3bd62ac87057cf6118")
private val MEDUSA_MAGIC8: ByteArray = mustUnhex("4001000000000000")

private val secureRandom = SecureRandom()

/** 进程级 nonce（18 随机字节的 base64url，无填充）与进程启动时刻（毫秒）。 */
private val processNonce: String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(18))

private val processStarted: Long = System.currentTimeMillis()

/** BRANCH2_SV：md5SumV3 的固定轮常量表（64 项，随 countV1 循环右移）。 */
private val BRANCH2_SV: IntArray = intArrayOf(
    0xa7aefe20.toInt(), 0x7149f1d6, 0x47e4ca07, 0xe9b58f67.toInt(),
    0x93b924de.toInt(), 0xc614d0f5.toInt(), 0x38afe0ef, 0xb2bbad73.toInt(),
    0xe24444c3.toInt(), 0x9d3aec9b.toInt(), 0xdf7b37e4.toInt(), 0xd8b16d40.toInt(),
    0xf8ac31b8.toInt(), 0x76b9a90b, 0x31d833ee, 0x953fce64.toInt(),
    0x353595a4, 0x4609c13b, 0x36925008, 0x8c6d0925.toInt(),
    0x5df5c177, 0x1cfbf52b, 0x8a4fa7f0.toInt(), 0x114ca35e,
    0x8193f984.toInt(), 0x7a7a8733, 0x316ab4d5, 0x3c20cfc9,
    0xa6d84453.toInt(), 0x3a18500c, 0x798ec47a, 0x97a76b28.toInt(),
    0x66c4ff96, 0x51716443, 0x0dd2fc3b, 0xb5696da7.toInt(),
    0xbbeb3ac5.toInt(), 0x5c53d204, 0xd32608ce.toInt(), 0x7279b9ec,
    0xf4188ecf.toInt(), 0xf7d793db.toInt(), 0x332cc491, 0xab76ae15.toInt(),
    0x9bebe727.toInt(), 0x18a01384, 0x5be9f8a7, 0x5f90a754,
    0x39b663c0, 0x36673c83, 0x7c92f514, 0x9d7d94d7.toInt(),
    0xe2e8d9aa.toInt(), 0x5f7e9ea9, 0x7abd4551, 0x569e05da,
    0x40a25632, 0x3df5a9a5, 0xbab37d80.toInt(), 0x454286dc,
    0x3f5d4e78, 0x03d7b75d, 0xb1fe4af7.toInt(), 0xa5ab26a3.toInt(),
)

/** branch2F13 使用的 n1 表（索引 = 由 iv 派生的 0..4）。 */
private val BRANCH2_N1: IntArray = intArrayOf(
    0x8980f29b.toInt(), 0xeb549c7f.toInt(), 0xb08726db.toInt(), 0xd40cb5e6.toInt(), 0xe8f559e4.toInt(),
)

/** hashF13 主分支（branch==0）使用的初值表。 */
private val HASH_F13_IV1: IntArray = intArrayOf(
    0xc4a78580.toInt(), 0xb3c0fd39.toInt(), 0xc58c5686.toInt(), 0xc9aa3ba7.toInt(),
    0xf5a7adf2.toInt(), 0x963c2ed1.toInt(),
)

/** hashF13 主分支（branch==0）使用的 64 项轮常量表。 */
private val HASH_F13_TT02: IntArray = intArrayOf(
    0xebb64faf.toInt(), 0x07aadcc2, 0xcf3187bf.toInt(), 0xe01138ff.toInt(),
    0x6d0bfcff, 0x5a30a3be, 0xb41ad638.toInt(), 0x34180eb8,
    0xf233eb6f.toInt(), 0xb1a584cc.toInt(), 0xccc30dc7.toInt(), 0x47d1db51,
    0xd55653de.toInt(), 0x70a84fa1, 0x57473c12, 0xf76f0288.toInt(),
    0x2c077f0a, 0xda0dcad0.toInt(), 0xfbb86f6c.toInt(), 0xfdc4cf00.toInt(),
    0x688a020d, 0xe676c6a6.toInt(), 0x8cd6338b.toInt(), 0x1a3c8d0e,
    0xcce8b06b.toInt(), 0x6ad0ed0b, 0xa0522717.toInt(), 0xdc71ac83.toInt(),
    0x2285db71, 0xd5b4dda6.toInt(), 0x736f8650, 0x6560306c,
    0x617ce2a6, 0xe423417e.toInt(), 0x0a40e143, 0x544e4032,
    0x88dffb2a.toInt(), 0x716c1ae0, 0x4c467a88, 0x05b23bb3,
    0xe1d0b866.toInt(), 0xbaa3dcb8.toInt(), 0xae3374d3.toInt(), 0xc3381a50.toInt(),
    0x1702f75b, 0xfe6da368.toInt(), 0xf0b4cf48.toInt(), 0x4e0ffbb8,
    0x72aad10d, 0x26c53a3d, 0xf2bce0f6.toInt(), 0xb4557581.toInt(),
    0x4a257fdd, 0x8c3182a2.toInt(), 0xab0b3b86.toInt(), 0x3d5dfb14,
    0x4f103634, 0xd37b52d7.toInt(), 0x444eff16, 0xeb0a33d1.toInt(),
    0x6ca86f6e, 0x0284ba7, 0x08387cfa, 0x5fb37586,
)

/** hashF13 主分支（branch==0）的 8 个初值。 */
private val HASH_F13_INIT_RAW: IntArray = intArrayOf(
    0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
    984304912, 3005047866L.toInt(), 2874125293L.toInt(), 2152413264L.toInt(),
)

/** hashF13 主分支（branch==0）的轮数/索引表。 */
private val HASH_F13_CHOSEN: Array<IntArray> = arrayOf(
    intArrayOf(101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3),
    intArrayOf(96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4),
    intArrayOf(96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5),
    intArrayOf(99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6),
    intArrayOf(96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4),
    intArrayOf(100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5),
)

/** MD5 变体的每轮移位数表（kind 0..3）。 */
private val MD5_V3_SHIFTS: Array<IntArray> = arrayOf(
    intArrayOf(7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22),
    intArrayOf(5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20),
    intArrayOf(4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23),
    intArrayOf(6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21),
)

private const val HEX_DIGITS = "0123456789abcdef"

// ==================== 基础工具 ====================

private fun mustUnhex(s: String): ByteArray {
    val out = ByteArray(s.length / 2)
    for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    return out
}

private fun mustBase64(s: String): ByteArray = Base64.getDecoder().decode(s)

private fun base64Std(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

private fun hexString(b: ByteArray): String {
    val sb = StringBuilder(b.size * 2)
    for (x in b) {
        val v = x.toInt() and 0xff
        sb.append(HEX_DIGITS[v ushr 4])
        sb.append(HEX_DIGITS[v and 15])
    }
    return sb.toString()
}

/** 复刻 JS 的 b[i] 读语义：越界返回 0。 */
private fun srcB(b: ByteArray, i: Int): Int = if (i >= 0 && i < b.size) b[i].toInt() and 0xff else 0

/** 复刻 JS 的 b[i] = v 写语义：越界静默忽略。 */
private fun setByte(b: ByteArray, i: Int, v: Int) {
    if (i >= 0 && i < b.size) b[i] = v.toByte()
}

private fun concat(vararg parts: ByteArray): ByteArray {
    var n = 0
    for (p in parts) n += p.size
    val out = ByteArray(n)
    var at = 0
    for (p in parts) {
        System.arraycopy(p, 0, out, at, p.size)
        at += p.size
    }
    return out
}

/** 对应 JS 的 xorBytes(a, b)：以 a 的长度为准，b 循环取用。 */
private fun xorBytes(a: ByteArray, b: ByteArray): ByteArray {
    val out = a.copyOf()
    for (i in out.indices) out[i] = (out[i].toInt() xor b[i % b.size].toInt()).toByte()
    return out
}

private fun rotl(x: Int, n: Int): Int = Integer.rotateLeft(x, n and 31)

private fun ror(x: Int, n: Int): Int = Integer.rotateLeft(x, -(n and 31))

/** rotl8：8 位循环左移（移 4 位）。 */
private fun rotl8(x: Int): Int = ((x shl 4) or (x ushr 4)) and 255

/** rotl8_3：8 位循环左移 3 位（xmxor 专用）。 */
private fun rotl8_3(x: Int): Int = ((x shl 3) or (x ushr 5)) and 255

/** 反转一个字节的 8 个位。 */
private fun reverseBits(value: Int): Int {
    var r = 0
    for (i in 0 until 8) r = (r shl 1) or ((value ushr i) and 1)
    return r
}

private fun readLe32(b: ByteArray, off: Int): Int =
    srcB(b, off) or (srcB(b, off + 1) shl 8) or (srcB(b, off + 2) shl 16) or (srcB(b, off + 3) shl 24)

private fun readBe32(b: ByteArray, off: Int): Int =
    (srcB(b, off) shl 24) or (srcB(b, off + 1) shl 16) or (srcB(b, off + 2) shl 8) or srcB(b, off + 3)

private fun putLe32(b: ByteArray, off: Int, v: Int) {
    setByte(b, off, v)
    setByte(b, off + 1, v ushr 8)
    setByte(b, off + 2, v ushr 16)
    setByte(b, off + 3, v ushr 24)
}

private fun putBe32(b: ByteArray, off: Int, v: Int) {
    setByte(b, off, v ushr 24)
    setByte(b, off + 1, v ushr 16)
    setByte(b, off + 2, v ushr 8)
    setByte(b, off + 3, v)
}

private fun le32(v: Int): ByteArray {
    val b = ByteArray(4)
    putLe32(b, 0, v)
    return b
}

private fun be32(v: Int): ByteArray {
    val b = ByteArray(4)
    putBe32(b, 0, v)
    return b
}

/** 读 64 位小端无符号（对应 Java readU64Le，无符号位型）。 */
private fun readU64Le(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 7 downTo 0) v = (v shl 8) or srcB(b, off + i).toLong()
    return v
}

private fun putU64Be(b: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) setByte(b, off + i, ((v ushr (56 - 8 * i)) and 0xff).toInt())
}

private fun putU64Le(b: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) setByte(b, off + i, ((v ushr (8 * i)) and 0xff).toInt())
}

/** rotr64：64 位循环右移（对应 Java Long.rotateRight）。 */
private fun rotr64(x: Long, n: Int): Long = java.lang.Long.rotateLeft(x, -(n and 63))

private fun md5Of(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { secureRandom.nextBytes(it) }

// ==================== SM3 ====================

private val SM3_IV: IntArray = intArrayOf(
    0x7380166f, 0x4914b2b9.toInt(), 0x172442d7, 0xda8a0600.toInt(),
    0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
)

private fun sm3P0(x: Int): Int = x xor Integer.rotateLeft(x, 9) xor Integer.rotateLeft(x, 17)

private fun sm3P1(x: Int): Int = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)

private fun sm3(data: ByteArray): ByteArray {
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
        for (j in 0 until 16) w[j] = readBe32(msg, i + j * 4)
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
    for (k in 0 until 8) putBe32(out, k * 4, h[k])
    return out
}

// ==================== protobuf 手写编码 ====================

/** varint 只服务非负值（负值一律走 sint 的 zigzag）。按 uint64 语义编码。 */
private fun varint(value: Long): ByteArray {
    val out = ByteArrayOutputStream(10)
    var n = value
    while (java.lang.Long.compareUnsigned(n, 127L) > 0) {
        out.write(((n and 127) or 128).toInt())
        n = n ushr 7
    }
    out.write(n.toInt() and 0xff)
    return out.toByteArray()
}

private fun zigzag(value: Long): Long = if (value < 0) (-value) * 2 - 1 else value * 2

/** 对应 JS 里的 [tag, value, type] 数组；typ 为空表示默认 "string"。 */
private class PField(
    val tag: Int,
    val typ: String,
    val str: String = "",
    val raw: ByteArray? = null,
    val num: Long = 0L,
    val dbl: Double = 0.0,
)

/** 单个 protobuf 字段。type: string / bytes / message / float / sint / int。 */
private fun protoField(f: PField): ByteArray = when (f.typ) {
    "bytes", "message" -> {
        val body = f.raw ?: ByteArray(0)
        concat(varint((f.tag.toLong() shl 3) or 2), varint(body.size.toLong()), body)
    }
    "string" -> {
        if (f.str.isEmpty()) {
            ByteArray(0)
        } else {
            val body = f.str.toByteArray(Charsets.UTF_8)
            concat(varint((f.tag.toLong() shl 3) or 2), varint(body.size.toLong()), body)
        }
    }
    "float" -> {
        val body = ByteArray(4)
        putLe32(body, 0, java.lang.Float.floatToRawIntBits(f.dbl.toFloat()))
        concat(varint((f.tag.toLong() shl 3) or 5), body)
    }
    else -> {
        val head = varint(f.tag.toLong() shl 3)
        if (f.typ == "sint") concat(head, varint(zigzag(f.num))) else concat(head, varint(f.num))
    }
}

/** proto 对应 JS 的 proto([[tag, value, type], ...])。 */
private fun proto(vararg fields: PField): ByteArray {
    val parts = Array(fields.size) { protoField(fields[it]) }
    return concat(*parts)
}

private fun pStr(tag: Int, v: String): PField = PField(tag, "string", str = v)

private fun pSint(tag: Int, v: Int): PField = PField(tag, "sint", num = v.toLong())

private fun pSint(tag: Int, v: Long): PField = PField(tag, "sint", num = v)

private fun pBytes(tag: Int, v: ByteArray): PField = PField(tag, "bytes", raw = v)

private fun pMsg(tag: Int, v: ByteArray): PField = PField(tag, "message", raw = v)

private fun pFloat(tag: Int, v: Double): PField = PField(tag, "float", dbl = v)

// ==================== hashF13 家族 ====================

/** getIv：按字节奇偶交替混合的 32 位状态机。 */
private fun getIv(iv: Int, data: ByteArray): Int {
    var value = iv
    for (i in data.indices) {
        val d = data[i].toInt() and 0xff
        value = if ((i and 1) == 0) {
            (value ushr 4) xor value xor (value shl 6) xor d
        } else {
            ((value ushr 7) xor value xor (d or (value shl 12))).inv()
        }
    }
    return value
}

/** sumMd5：取前 12 字节的固定轮混淆，末位或 4 再异或 0x1000000。 */
private fun sumMd5(data: ByteArray): Int {
    var check = 0x20220420
    for (i in 0 until 12) {
        val temp = if ((i and 1) == 0) (check ushr 3) xor check else (check ushr 5) xor check
        check = if ((i and 1) == 0) {
            srcB(data, i) xor (check shl 7)
        } else {
            (srcB(data, i) or (check shl 11)).inv()
        }
        check = check xor temp
    }
    return (check or 4) xor 0x1000000
}

private fun md5V3Step(kind: Int, a: Int, b: Int, c: Int, d: Int, m: Int, shift: Int, constant: Int): Int {
    val f = when (kind) {
        0 -> (b and c) or (b.inv() and d)
        1 -> (b and d) or (c and d.inv())
        2 -> b xor c xor d
        else -> c xor (b or d.inv())
    }
    return b + rotl(a + f + m + constant, shift)
}

/** MD5 变体：固定轮常量表 + 消息编排表驱动的 64 轮压缩。 */
private fun md5SumV3(message: ByteArray, countV2: Int, orders: ByteArray, countV1: Int): ByteArray {
    val sv = IntArray(64) { ror(BRANCH2_SV[it], countV1) }
    val start = IntArray(4)
    start[0] = ror(0x79e0f2fb, countV2)
    start[1] = ror(0xc8b52570.toInt(), countV2)
    start[2] = ror(0xebc2f8cd.toInt(), countV2)
    start[3] = ror(0x7c104d93, countV2)
    val endCount = (countV2 + 6) and 255
    val end = IntArray(4)
    end[0] = ror(0x19be4866, endCount)
    end[1] = ror(0xe85986b4.toInt(), endCount)
    end[2] = ror(0xe19b326e.toInt(), endCount)
    end[3] = ror(0x71d1d7d4, endCount)

    val m = IntArray(16) { readLe32(message, it * 4) }
    var a = start[0]
    var b = start[1]
    var c = start[2]
    var d = start[3]

    for (kind in 0 until 4) {
        val shifts = MD5_V3_SHIFTS[kind]
        val offset = kind * 16
        for (i in 0 until 16) {
            val phase = i and 3
            val mm = m[(orders[offset + i].toInt() and 0xff)]
            val cc = sv[offset + i]
            when (phase) {
                0 -> a = md5V3Step(kind, a, b, c, d, mm, shifts[i], cc)
                1 -> d = md5V3Step(kind, d, a, b, c, mm, shifts[i], cc)
                2 -> c = md5V3Step(kind, c, d, a, b, mm, shifts[i], cc)
                else -> b = md5V3Step(kind, b, c, d, a, mm, shifts[i], cc)
            }
        }
    }

    val ret = ByteArray(16)
    putLe32(ret, 0, (start[0] + a) xor end[0])
    putLe32(ret, 4, (start[1] + b) xor end[1])
    putLe32(ret, 8, (start[2] + c) xor end[2])
    putLe32(ret, 12, (start[3] + d) xor end[3])
    return concat(ret, le32(sumMd5(ret)))
}

private fun branch2F13(
    iv: Int,
    querySm3: ByteArray,
    bodyMd5: ByteArray,
    tsBytes: ByteArray,
    khronos: Long,
): ByteArray {
    val v = (iv and 13) * 86
    val ivV0 = ((v ushr 15) and 255) + ((v ushr 8) and 255)
    val n1 = BRANCH2_N1[ivV0]
    // Go: int64(n1) 对 uint32 零扩展
    val n1u = n1.toLong() and 0xFFFFFFFFL
    val countV1 = (n1u + khronos + 1).toInt() and 255
    val countV2 = (n1u + khronos).toInt()
    val shift = (countV2 + 5) and 7
    val seed = intArrayOf(0x84, 0x96, 0x77, 0x9d, 0xd4, 0x15, 0x0b, 0xf8)
    val pad = ByteArray(8)
    for (i in 0 until 8) {
        pad[i] = (((seed[i] or (seed[i] shl 8)) ushr shift) and 255).toByte()
    }
    val input = concat(querySm3, bodyMd5, tsBytes, pad, mustUnhex("a0010000"))
    val from = ivV0 shl 6
    val to = (ivV0 + 1) shl 6
    val orders = BRANCH2_ORDERS.copyOfRange(from, to)
    return md5SumV3(input, countV2, orders, countV1)
}

/**
 * hashF13：按 iv 低 4 位选分支（0 为主分支，1 不被服务端接受，2 为备用变体）。
 */
private fun hashF13(querySm3: ByteArray, bodyMd5: ByteArray, tsBytes: ByteArray, khronos: Long): ByteArray {
    val iv = getIv(getIv(getIv(0x20230928, querySm3), bodyMd5), tsBytes)
    val low = iv and 15
    val ivV0 = (low * 171) ushr 9
    val branch = low - ivV0 * 3
    if (branch == 2) {
        return branch2F13(iv, querySm3, bodyMd5, tsBytes, khronos)
    }
    if (branch != 0) {
        return concat(querySm3.copyOfRange(0, 16), bodyMd5, le32(sumMd5(concat(querySm3, bodyMd5))))
    }

    val ivV1 = HASH_F13_IV1[ivV0]
    // Go: int64(ivV1) 对 uint32 零扩展
    val ivV1u = ivV1.toLong() and 0xFFFFFFFFL
    val countV1 = (ivV1u + khronos + 1).toInt() and 255
    val countV2 = (ivV1u + khronos).toInt()
    val tt = IntArray(HASH_F13_TT02.size) { ror(HASH_F13_TT02[it], countV1) }
    val n0 = (countV2 + 2) and 7
    val seed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
    val pad = ByteArray(seed.size)
    for (i in seed.indices) {
        pad[i] = (((seed[i] or (seed[i] shl 8)) ushr n0) and 255).toByte()
    }
    val data = concat(querySm3, bodyMd5, tsBytes, pad, mustUnhex("00000000000001a0"))

    val di = IntArray((data.size / 4) + 112 + 16)
    var diLen = 0
    var i = 0
    while (i + 3 < data.size) {
        di[diLen] = readBe32(data, i)
        diLen++
        i += 4
    }
    var di0 = di[0]
    for (k in 0 until 112) {
        val di1 = di[k + 1]
        val di14 = di[k + 14]
        val r1 = rotl(di1, 14) xor rotl(di1, 25) xor (di1 ushr 3)
        val r2 = rotl(di14, 13) xor rotl(di14, 15) xor (di14 ushr 10)
        di[diLen] = di0 + di[k + 9] + r1 + r2
        diLen++
        // di0 必须每轮前进一格（= 本轮 di1）；写成常量 di[0] 会让第 1 轮之后全错。
        di0 = di1
    }

    val init = IntArray(8) { ror(HASH_F13_INIT_RAW[it], countV2 and 31) }
    val chosen = HASH_F13_CHOSEN[ivV0]
    val d = init.copyOf()
    for (k in 0 until chosen[0]) {
        // Go: uint32(int32(int64(ivV1) + int64(i)))
        val base = (ivV1u + k).toInt()
        val n0v = di[base and 127]
        val n1 = ((d[chosen[3]] xor d[chosen[4]]) and d[chosen[1]]) xor d[chosen[3]]
        val n2 = rotl(d[chosen[1]], 26) xor rotl(d[chosen[1]], 21) xor rotl(d[chosen[1]], 7)
        val n4 = n0v + n1 + n2 + tt[base and 63] + d[chosen[5]]
        val n5 = rotl(d[chosen[2]], 30) xor rotl(d[chosen[2]], 19) xor rotl(d[chosen[2]], 10)
        val n6 = (d[chosen[2]] and d[chosen[6]]) or ((d[chosen[2]] or d[chosen[6]]) and d[chosen[7]])
        val n7 = n5 + n6
        val old = d[chosen[9]]
        // d.unshift(d.pop())：末元素移到队首（循环右移一格）。
        val last = d[d.size - 1]
        for (q in d.size - 1 downTo 1) d[q] = d[q - 1]
        d[0] = last
        d[chosen[10]] = n7 + n4
        d[chosen[8]] = old + n4
    }

    val ret = ByteArray(32)
    for (k in 0 until 8) putBe32(ret, k * 4, d[k] + init[k])
    for (k in 0 until 16) ret[k] = (ret[k].toInt() xor ret[k + 16].toInt()).toByte()
    return concat(ret.copyOfRange(0, 16), le32(sumMd5(ret.copyOfRange(0, 16))))
}

// ==================== x-gorgon ====================

/** RC4 变体（KSA 只赋值不交换，PRGA 异或 s[(y+y)&255]）。 */
private fun rc4Gorgon(data: ByteArray, key: ByteArray): ByteArray {
    val s = ByteArray(256) { it.toByte() }
    var j = 0
    for (i in 0 until 256) {
        j = (j + (s[i].toInt() and 0xff) + (key[i % key.size].toInt() and 0xff)) and 255
        s[i] = s[j]
    }
    val out = ByteArray(data.size)
    var i = 0
    j = 0
    for (k in data.indices) {
        i++
        val x = s[i].toInt() and 0xff
        j += x
        val y = s[j and 255].toInt() and 0xff
        s[i] = y.toByte()
        out[k] = (data[k].toInt() xor (s[(y + y) and 255].toInt() and 0xff)).toByte()
    }
    return out
}

private fun xGorgon(query: String, body: ByteArray?, timestamp: Long, random: Int): String {
    val q4 = md5Of(query.toByteArray(Charsets.UTF_8)).copyOfRange(0, 4)
    val b4 = if (body != null && body.isNotEmpty()) md5Of(body).copyOfRange(0, 4) else ByteArray(4)
    val sdk = le32(67503104)
    val input = concat(q4, b4, ByteArray(4), sdk, be32(timestamp.toInt()))
    val key = byteArrayOf(
        0x4a, 0x40, 0x16, ((random ushr 8) and 255).toByte(),
        0x47, 0x6c, 0x01, (random and 255).toByte(),
    )
    val out = rc4Gorgon(input, key)
    for (i in out.indices) {
        val value = rotl8(out[i].toInt() and 0xff)
        val next = if (i + 1 < out.size) out[i + 1].toInt() and 0xff else out[0].toInt() and 0xff
        out[i] = ((reverseBits((next xor value) and 255) xor 20).inv() and 255).toByte()
    }
    return hexString(
        concat(
            mustUnhex("8404"),
            byteArrayOf(
                (random and 255).toByte(),
                ((random ushr 8) and 255).toByte(),
                0x40, 0x01,
            ),
            out,
        ),
    )
}

// ==================== AesV3（medusa 内置的 AES 变体） ====================

/** aesSrc：JS 语义，越界读返回 0。 */
private fun aesSrc(data: ByteArray, idx: Int): Int =
    if (idx < data.size) srcB(data, idx) else 0

/** aesPut：JS 语义，越界写静默忽略。 */
private fun aesPut(out: ByteArray, idx: Int, value: Int) {
    if (idx >= 0 && idx < out.size) out[idx] = (value and 0xff).toByte()
}

private fun aesMatrix(bytes: ByteArray): Array<IntArray> =
    Array(4) { i -> IntArray(4) { j -> srcB(bytes, i * 4 + j) } }

private fun aesFlat(rows: Array<IntArray>): IntArray {
    val b = IntArray(16)
    for (i in 0 until 4) {
        for (j in 0 until 4) b[i * 4 + j] = rows[i][j] and 0xff
    }
    return b
}

private fun aesXt(x: Int): Int = if ((x and 128) != 0) ((x shl 1) xor 0x1b) and 255 else (x shl 1) and 255

private fun aesMix(rows: Array<IntArray>) {
    for (i in 0 until 4) {
        val t = rows[0][i] xor rows[1][i] xor rows[2][i] xor rows[3][i]
        val u = rows[0][i]
        rows[0][i] = rows[0][i] xor (t xor aesXt(rows[0][i] xor rows[1][i]))
        rows[1][i] = rows[1][i] xor (t xor aesXt(rows[1][i] xor rows[2][i]))
        rows[2][i] = rows[2][i] xor (t xor aesXt(rows[2][i] xor rows[3][i]))
        rows[3][i] = rows[3][i] xor (t xor aesXt(rows[3][i] xor u))
    }
}

/** aesV3：S 盒按 khronos 选段、行/列换用查表、密钥扩展 12 组。 */
private class AesV3(key: ByteArray, khronos: Long) {
    val wordSize: Int = (khronos and 3L).toInt()
    val box: ByteArray = SBOX.copyOfRange(wordSize * 256, (wordSize + 1) * 256)
    val con2: IntArray
    val order: IntArray
    val keys: Array<IntArray> = Array(12) { IntArray(4) }

    init {
        val con2Table = arrayOf(
            intArrayOf(1, 0, 2, 3),
            intArrayOf(2, 0, 3, 1),
            intArrayOf(0, 1, 3, 2),
            intArrayOf(1, 0, 2, 3),
        )
        val orderTable = arrayOf(
            intArrayOf(0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3),
            intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
            intArrayOf(0, 9, 14, 7, 4, 13, 2, 11, 8, 1, 6, 3, 12, 5, 10, 15),
            intArrayOf(0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3),
        )
        con2 = con2Table[wordSize]
        order = orderTable[wordSize]
        val initTable = intArrayOf(0xca025ddc.toInt(), 0x823dc546.toInt(), 0xc9420583.toInt(), 0xc298225f.toInt())
        val init = initTable[wordSize]
        val initial = ByteArray(16)
        for (i in 0 until 4) putLe32(initial, i * 4, init)
        val mk = xorBytes(initial, key)
        val expanded = concat(mk, ByteArray(32))
        var rounds = 8
        for (i in 4 until 12) {
            val at = 4 * (i - 1)
            var x0 = srcB(expanded, at)
            var x1 = srcB(expanded, at + 1)
            var x2 = srcB(expanded, at + 2)
            var x3 = srcB(expanded, at + 3)
            if ((i and 3) == 0) {
                val t = ((init ushr (rounds and 24)) xor (box[x1].toInt() and 0xff)) and 255
                x1 = box[x2].toInt() and 0xff
                x2 = box[x3].toInt() and 0xff
                x3 = box[x0].toInt() and 0xff
                x0 = t
            }
            rounds += 2
            setByte(expanded, at + 4, x0 xor srcB(expanded, at - 12))
            setByte(expanded, at + 5, x1 xor srcB(expanded, at - 11))
            setByte(expanded, at + 6, x2 xor srcB(expanded, at - 10))
            setByte(expanded, at + 7, x3 xor srcB(expanded, at - 9))
        }
        for (i in 0 until 12) {
            for (j in 0 until 4) keys[i][j] = srcB(expanded, i * 4 + j)
        }
    }

    fun add(rows: Array<IntArray>, key: Array<IntArray>) {
        for (i in 0 until 4) {
            for (j in 0 until 4) rows[i][j] = rows[i][j] xor key[i][j]
        }
    }

    fun addCon(rows: Array<IntArray>, ks: Array<IntArray>) {
        for (i in 0 until 4) {
            for (j in 0 until 4) rows[i][j] = rows[i][j] xor ks[i][con2[j]]
        }
    }

    fun sub(rows: Array<IntArray>) {
        for (i in 0 until 4) {
            for (j in 0 until 4) rows[i][j] = box[rows[i][j]].toInt() and 0xff
        }
        val old = Array(4) { rows[it].copyOf() }
        for (i in 0 until 4) rows[i] = old[con2[i]].copyOf()
    }

    fun shift(rows: Array<IntArray>) {
        val b = aesFlat(rows)
        for (i in 0 until 16) rows[i / 4][i % 4] = b[order[i]]
    }

    fun shiftCon(rows: Array<IntArray>) {
        val old = Array(4) { rows[it].copyOf() }
        for (i in 0 until 4) {
            for (j in 0 until 4) rows[i][j] = old[i][con2[j]]
        }
    }

    fun subKeys(from: Int): Array<IntArray> = Array(4) { keys[from + it].copyOf() }

    fun block(value: ByteArray): ByteArray {
        val rows = aesMatrix(value)
        addCon(rows, subKeys(0))
        for (i in 1 until 3) {
            sub(rows)
            shift(rows)
            if (i == 1) {
                shiftCon(rows)
                aesMix(rows)
            }
            addCon(rows, subKeys(i * 4))
        }
        add(rows, subKeys(4))
        val flat = aesFlat(rows)
        return ByteArray(16) { flat[it].toByte() }
    }

    /** encrypt：明文具化到 32 字节 -> CBC 两轮 -> 按 key 逐位回填源数据，末尾缀 key 末字节。 */
    fun encrypt(data: ByteArray, iv: ByteArray): ByteArray {
        val plaintext = ByteArray(32)
        for (i in 0 until 31) {
            val at = i * 8
            val n0 = (aesSrc(data, at) ushr 4) and 2
            val n1 = n0 or (aesSrc(data, at + 1) and 64)
            val n2 = n1 or ((aesSrc(data, at + 2) ushr 2) and 1)
            val n3 = n2 or ((aesSrc(data, at + 3) shl 3) and 128)
            val n4 = n3 or ((aesSrc(data, at + 4) ushr 1) and 4)
            val n5 = n4 or ((aesSrc(data, at + 5) shl 3) and 16)
            val n6 = n5 or ((aesSrc(data, at + 6) shl 5) and 32)
            plaintext[i] = (n6 or ((aesSrc(data, at + 7) ushr 4) and 8)).toByte()
        }
        plaintext[31] = 1
        var blocks = ByteArray(0)
        var previous = iv.copyOf()
        for (i in 0 until 32 step 16) {
            val value = block(xorBytes(plaintext.copyOfRange(i, i + 16), previous))
            blocks = concat(blocks, value)
            previous = value
        }
        val key = blocks
        val out = data.copyOf()
        for (i in 0 until 31) {
            val at = i * 8
            val k = key[i].toInt() and 0xff
            aesPut(out, at, (aesSrc(out, at) and 0xdf) or ((k shl 4) and 32))
            aesPut(out, at + 1, (aesSrc(out, at + 1) and 0xbf) or (k and 64))
            aesPut(out, at + 2, (aesSrc(out, at + 2) and 0xfb) or ((k shl 2) and 4))
            aesPut(out, at + 3, (aesSrc(out, at + 3) and 0xef) or ((k ushr 3) and 16))
            aesPut(out, at + 4, (aesSrc(out, at + 4) and 0xf7) or ((k + k) and 8))
            aesPut(out, at + 5, (aesSrc(out, at + 5) and 0xfd) or ((k ushr 3) and 2))
            aesPut(out, at + 6, (aesSrc(out, at + 6) and 0xfe) or ((k ushr 5) and 1))
            aesPut(out, at + 7, (aesSrc(out, at + 7) and 0x7f) or ((k shl 4) and 128))
        }
        return concat(key.copyOfRange(key.size - 1, key.size), out)
    }
}

// ==================== xmxor / keyHash / medusa / helios ====================

/** xmxor：按 key 表逐字节混淆 + 三段尾部修正。 */
private fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
    val encoded = ByteArray(data.size)
    for (i in data.indices) {
        val at = (i * 4) and 28
        val d0 = srcB(key, at)
        val d1 = srcB(key, at + 1)
        var d2 = rotl8(srcB(data, i)) + d0
        d2 = d2.inv() xor d1
        d2 = rotl8_3(d2 and 0xff)
        d2 = (d2 + d1) and 255
        d2 = (d2 xor d0) and 255
        encoded[data.size - i - 1] = (d2.inv() and 255).toByte()
    }
    val n = encoded.size
    val last = (encoded[n - 1].toInt() and 0xff) xor (encoded[n - 2].toInt() and 0xff)
    val first = encoded[0].toInt() and 0xff
    encoded[0] = ((last.inv() + first) and 255).toByte()
    encoded[1] = (
        (
            (encoded[0].toInt() and 0xff) xor (encoded[n - 1].toInt() and 0xff) xor 254
            ) + (encoded[1].toInt() and 0xff) and 255
        ).toByte()
    encoded[2] = (
        (encoded[2].toInt() and 0xff) +
            (((last - first) xor rotl8_3(encoded[1].toInt() and 0xff)) xor 2) and 255
        ).toByte()
    for (i in 0 until n - 4) {
        val temp = rotl8_3(encoded[i + 2].toInt() and 0xff) xor
            (encoded[i + 1].toInt() and 0xff) xor (i + 3)
        encoded[i + 3] = (temp.inv() + (encoded[i + 3].toInt() and 0xff) and 255).toByte()
    }
    encoded[n - 1] = ((encoded[n - 1].toInt() and 0xff) xor (encoded[n - 2].toInt() and 0xff)).toByte()
    var sum = 0
    for (i in 0 until n - 1) sum += encoded[i + 1].toInt() and 0xff
    encoded[0] = (
        ((encoded[0].toInt() and 0xff) xor (encoded[1].toInt() and 0xff)) + sum and 255
        ).toByte()
    return encoded
}

/** keyHash：signKey || le32(random) || signKey 的 SM3，附一个由 random 派生的 4 字节种子。 */
private fun keyHash(signKey: ByteArray, random: Int): Pair<ByteArray, ByteArray> {
    val r = random
    val hash = sm3(concat(signKey, le32(r), signKey))
    val d1 = (r ushr 16) and 255
    var d2 = ((d1 shl 11) or (r ushr 24)) xor (d1 ushr 5) xor d1
    d2 = d2.inv()
    return hash to le32(d2)
}

/** rndInt 对应 Node crypto.randomInt(n)：返回 [0, n) 的整数（2^32 拒绝采样）。 */
private fun rndInt(n: Int): Int {
    if (n == 0) return 0
    val nn = n.toLong() and 0xFFFFFFFFL
    val limit = 1L shl 32
    val excess = limit - limit % nn
    while (true) {
        val b = randomBytes(4)
        val v = ((b[0].toLong() and 0xff) shl 24) or
            ((b[1].toLong() and 0xff) shl 16) or
            ((b[2].toLong() and 0xff) shl 8) or
            (b[3].toLong() and 0xff)
        if (v < excess) return (v % nn).toInt()
    }
}

/** rndInt32 对应 Node crypto.randomBytes(4).readInt32BE(0)：有符号 32 位。 */
private fun rndInt32(): Int {
    val b = randomBytes(4)
    return ((b[0].toInt() and 0xff) shl 24) or
        ((b[1].toInt() and 0xff) shl 16) or
        ((b[2].toInt() and 0xff) shl 8) or
        (b[3].toInt() and 0xff)
}

/** deviceProto 设备信息 protobuf。字段 30-36 为固定设备值（不跟随 query 参数）。 */
private fun deviceProto(deviceID: String, version: String): ByteArray {
    // version 在源实现中同样未被使用（保留形参以对齐签名）。
    return proto(
        pSint(1, 1), pSint(2, 2), pStr(3, "8662"), pStr(4, deviceID),
        pStr(5, processNonce), pStr(6, "!noperm!"), pSint(7, -888888), pSint(8, -888888),
        pSint(9, 3), pSint(10, -888888), pStr(11, "!notset!"),
        pStr(12, "Asia/Shanghai,8"), pStr(13, "zh_CN"), pSint(14, 4),
        pFloat(16, 0.0), pFloat(17, 0.0), pFloat(18, 0.0), pFloat(19, 0.0),
        pFloat(20, 0.0), pFloat(21, 0.0), pStr(22, "16"), pSint(23, 41),
        pSint(24, 36), pSint(25, processStarted), pSint(26, processStarted),
        pSint(27, processStarted), pSint(28, processStarted), pSint(29, -1),
        pStr(30, "25053RT47C"), pStr(31, "Redmi"), pStr(32, "25053RT47C"), pStr(33, "25053RT47C"),
        pStr(34, "Xiaomi"), pStr(35, "Redmi"), pStr(36, "Redmi"), pSint(38, 31),
    )
}

/** buildMedusa 构造 x-medusa。 */
private fun buildMedusa(rawUrl: String, body: ByteArray?, khronos: Long, deviceID: String, version: String): String {
    val bodyMd5 = if (body != null && body.isNotEmpty()) md5Of(body) else ByteArray(16)
    val query = queryOf(rawUrl)
    val querySm3 = sm3(query.toByteArray(Charsets.UTF_8))
    val ts = le32(khronos.toInt())
    val queryBodyTs = hashF13(querySm3, bodyMd5, ts, khronos)

    val messageRand = randomBytes(4)
    val messageRandU = readLe32(messageRand, 0)
    val envLaunch = 100L + rndInt(21).toLong()
    val envPid = 10001L + rndInt(2000).toLong()
    val env = proto(
        pSint(1, envLaunch), pSint(2, 146331399), pSint(3, 146331396),
        pSint(5, 7), pStr(6, "v04.06.04.03-bugfix"), pSint(7, envPid),
        pMsg(12, deviceProto(deviceID, version)),
        pMsg(
            13,
            proto(
                pSint(1, System.currentTimeMillis() / 1000),
                pSint(2, -2), pSint(4, 200),
            ),
        ),
        pStr(14, version),
    )
    val queryHash = sm3(concat(query.toByteArray(Charsets.UTF_8), bodyMd5, "none".toByteArray(Charsets.UTF_8)))

    val nested = proto(
        pSint(1, 111), pSint(2, 10), pSint(3, 694367), pSint(5, 586952199),
    )
    val message = proto(
        pBytes(1, MEDUSA_MAGIC16), pSint(2, 3),
        // Go: int64(messageRandU)，uint32 零扩展
        pSint(3, messageRandU.toLong() and 0xFFFFFFFFL),
        pStr(4, "8662"), pStr(5, deviceID), pStr(6, "1588093228"), pStr(7, version),
        pStr(8, "v04.06.04-ml-android"), pSint(9, 67503104),
        pBytes(10, MEDUSA_MAGIC8), pSint(12, khronos),
        pBytes(13, queryBodyTs), pBytes(14, querySm3.copyOfRange(0, 6)),
        pMsg(15, nested), pStr(16, processNonce), pSint(17, khronos),
        pBytes(19, queryHash), pStr(20, "none"), pSint(21, 312),
        pMsg(23, env),
        pStr(
            24,
            """{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}""",
        ),
    )

    val random = rndInt32()
    val (hash, seed) = keyHash(MEDUSA_SIGN_KEY, random)
    var transformed = xmxor(message, hash)
    transformed = concat(MEDUSA_MAGIC8, transformed)
    // 整体逆序
    var i = 0
    var j = transformed.size - 1
    while (i < j) {
        val t = transformed[i]
        transformed[i] = transformed[j]
        transformed[j] = t
        i++
        j--
    }
    for (k in transformed.indices) {
        transformed[k] = (transformed[k].toInt() xor (seed[k.inv() and 3].toInt() and 0xff)).toByte()
    }
    val check = ((srcB(querySm3, 0) and 63) shl 14) or 0x18000001 or ((srcB(queryBodyTs, 0) and 63) shl 8)
    val xmRand = rndInt32()
    val packed = concat(
        byteArrayOf(0x35), le32(xmRand), le32(check), transformed,
        byteArrayOf(
            ((random ushr 16) and 255).toByte(),
            ((random ushr 24) and 255).toByte(),
        ),
    )
    val a = AesV3(MEDUSA_AES_KEY, khronos)
    val encrypted = a.encrypt(packed, MEDUSA_AES_IV)
    val versionBytes = mustUnhex("03000000f7e85ffad7d7dc3bd62ac87057cf6118")
    val prefix = ByteArray(20)
    val kh = khronos.toInt()
    for (p in 0 until 20 step 4) putLe32(prefix, p, readLe32(versionBytes, p) xor kh)
    return base64Std(
        concat(
            prefix,
            byteArrayOf(
                (random and 255).toByte(),
                ((random ushr 8) and 255).toByte(),
                0, 1,
            ),
            encrypted,
        ),
    )
}

/** helios：md5 ASCII 化 -> 64 位字表 -> 34 轮扩展 -> 分组类 Feistel。 */
private fun helios(khronos: Long): String = heliosWith(khronos, rndInt32())

/** heliosWith 可注入 random 的 helios（默认重载用 rndInt32()）。 */
private fun heliosWith(khronos: Long, random: Int): String {
    val digest = md5Of(concat(le32(random), "8662".toByteArray(Charsets.UTF_8)))
    val ascii = hexString(digest).toByteArray(Charsets.US_ASCII)
    val words = LongArray(4) { readU64Le(ascii, it * 8) }

    // JS: words.splice(0,2) 后每轮 push 一个、shift 一个，队列恒长 2。
    val queue = ArrayDeque<Long>()
    queue.addLast(words[2])
    queue.addLast(words[3])
    var b0 = words[0]
    var b8 = words[1]
    val table = LongArray(35)
    table[0] = words[0]
    for (i in 0 until 34) {
        var x8 = rotr64(b8, 8) + b0
        x8 = x8 xor i.toLong()
        queue.addLast(x8)
        x8 = x8 xor rotr64(b0, 61)
        table[i + 1] = x8
        b0 = x8
        b8 = queue.removeFirst()
    }
    val text = khronos.toString() + "-1588093228-8662"
    val tb = text.toByteArray(Charsets.UTF_8)
    val padLen = (tb.size + 1 + 15) / 16 * 16
    val pad = ByteArray(padLen)
    val fill = ((16 - (tb.size % 16)) and 0xff).toByte()
    pad.fill(fill)
    System.arraycopy(tb, 0, pad, 0, tb.size)

    var all = le32(random)
    var at = 0
    while (at < pad.size) {
        var a = readU64Le(pad, at)
        var b = readU64Le(pad, at + 8)
        for (i in 0 until 34) {
            b = table[i] xor (a + rotr64(b, 8))
            a = b xor rotr64(a, 61)
        }
        val block = ByteArray(16)
        putU64Le(block, 0, a)
        putU64Le(block, 8, b)
        all = concat(all, block)
        at += 16
    }
    return base64Std(all)
}

// ==================== 分支判定辅助 ====================

private fun queryOf(rawUrl: String): String {
    val i = rawUrl.indexOf('?')
    return if (i < 0) "" else rawUrl.substring(i + 1)
}

private fun paramOf(query: String, key: String, fallback: String): String {
    for (kv in query.split("&")) {
        val eq = kv.indexOf('=')
        if (eq <= 0) continue
        if (kv.substring(0, eq) == key) {
            val v = kv.substring(eq + 1)
            if (v.isNotEmpty()) return v
        }
    }
    return fallback
}
