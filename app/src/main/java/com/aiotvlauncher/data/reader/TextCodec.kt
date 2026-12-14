package com.aiotvlauncher.data.reader

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 文字编码识别与解码。
 *
 * ## 为什么单独一层
 * 同一个乱码现象背后可能是三件不同的事：
 * 1. 文件本身编码不是 UTF-8（GBK / BIG5 / UTF-16）
 * 2. 自动识别猜错（GB18030 与 BIG5 的字节范围有交集）
 * 3. 用户手上那本书确实是特殊编码
 *
 * 前两种可以自动解决，第三种必须让用户能手动指定。
 * 所以这里同时提供 [detect]（自动）与 [decode]（按用户指定或自动）。
 *
 * ## 识别顺序
 * ```
 * BOM（最可靠） → 严格 UTF-8 解码（能过就是 UTF-8）
 *   → GB18030 / BIG5 各解一遍，按"常用字命中率"打分
 *   → 谁都不像：按 UTF-8 兜底（保留替换字符，不静默丢字）
 * ```
 *
 * 没有用 `android.icu.text.CharsetDetector`：它不在公开 SDK 里
 * （android.jar 只导出 `android.icu.text` 的一部分），编译期就找不到。
 * 所以判定逻辑自己写，好处是纯 Kotlin，桌面单测也能直接跑。
 */
object TextCodec {

    /** 「自动」选项，等价于 [decode] 的 `choice = null`。 */
    const val AUTO = "自动"

    /**
     * 可选项。顺序 = 弹窗里的顺序。
     *
     * 只放中文小说真实会遇到的编码：
     * UTF-8 / GBK(GB2312) / GB18030 / BIG5 / UTF-16 两种字节序。
     */
    val CHOICES = listOf(AUTO, "UTF-8", "GBK", "GB18030", "BIG5", "UTF-16LE", "UTF-16BE")

    /** 识别结果。 */
    data class Detected(
        /** 规范名（[CHOICES] 里的一种）。 */
        val charset: String,
        /** 0-100，越高越可信。 */
        val confidence: Int,
        /** 判定依据，显示在调试日志里。 */
        val reason: String,
        /** BOM 占几个字节（0 = 无 BOM）。 */
        val bomBytes: Int = 0,
    )

    /** 解码结果。 */
    data class Decoded(
        val text: String,
        /** 实际使用的编码。 */
        val charset: String,
        /** 是否走了自动识别（用户没手动指定）。 */
        val auto: Boolean,
        val confidence: Int = 100,
    )

    /**
     * 按用户选择解码；`choice` 为 null / [AUTO] 时自动识别。
     *
     * @param bytes 原始字节
     * @param choice 用户指定的编码；不认识的名字按自动处理
     */
    fun decode(bytes: ByteArray, choice: String? = null): Decoded {
        val manual = choice?.trim()?.takeIf { it.isNotEmpty() && it != AUTO }
        if (manual != null && canonicalOrNull(manual) != null) {
            val cs = canonical(manual)
            val start = bomLength(bytes, cs)
            return Decoded(
                text = String(bytes, start, bytes.size - start, Charset.forName(cs)),
                charset = cs,
                auto = false,
                confidence = 100,
            )
        }
        val d = detect(bytes)
        val cs = canonical(d.charset)
        return Decoded(
            text = String(bytes, d.bomBytes, bytes.size - d.bomBytes, Charset.forName(cs)),
            charset = cs,
            auto = true,
            confidence = d.confidence,
        )
    }

    /** 自动识别。 */
    fun detect(bytes: ByteArray): Detected {
        if (bytes.isEmpty()) return Detected("UTF-8", 0, "空文件")

        bomDetect(bytes)?.let { return it }

        // UTF-16 无 BOM：中文文本里会出现大量 0 字节，位置奇偶能判字节序
        utf16NoBom(bytes)?.let { return it }

        // 严格 UTF-8：能完整解出来就是 UTF-8（含纯 ASCII）
        if (strictDecode(bytes, "UTF-8") != null) {
            return Detected("UTF-8", 90, "严格 UTF-8 解码通过")
        }

        // UTF-8 失败 → 在 GB18030 与 BIG5 之间选：
        // 两种编码的字节范围有交集（都能"解出东西"），所以不看能否解码，
        // 看解出来的文本里有多少是真正的常用汉字。
        val sample = sample(bytes)
        val gb = String(sample, Charset.forName("GB18030"))
        val big5 = String(sample, Charset.forName("BIG5"))
        val gs = cjkScore(gb)
        val bs = cjkScore(big5)
        return when {
            gs < 0.05 && bs < 0.05 ->
                // 两种都不像中文：按 UTF-8 兜底（用户可在界面上手动指定）
                Detected("UTF-8", 20, "都不像已知中文编码，按 UTF-8 兜底")
            bs > gs + 0.03 -> Detected("BIG5", 60, "BIG5 常用字命中更高（%.3f vs %.3f）".format(bs, gs))
            // GB18030 覆盖 GBK/GB2312，选它兼容面更广
            else -> Detected("GB18030", 65, "GB18030 常用字命中更高（%.3f vs %.3f）".format(gs, bs))
        }
    }

    // ───────────────────── 判定细节 ─────────────────────

    private fun bomDetect(bytes: ByteArray): Detected? {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return Detected("UTF-8", 100, "UTF-8 BOM", bomBytes = 3)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Detected("UTF-16LE", 100, "UTF-16LE BOM", bomBytes = 2)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Detected("UTF-16BE", 100, "UTF-16BE BOM", bomBytes = 2)
        }
        return null
    }

    /**
     * 无 BOM 的 UTF-16。
     *
     * 判据：样本里 0 字节占比 > 20%，且 0 集中在奇数位（LE）或偶数位（BE）。
     * 纯英文 UTF-16 文本非常符合；中文 UTF-16 的 0 少一些，所以阈值不能太高。
     */
    private fun utf16NoBom(bytes: ByteArray): Detected? {
        val n = minOf(bytes.size, 4096) / 2 * 2
        if (n < 64) return null
        var zeroOdd = 0
        var zeroEven = 0
        var i = 0
        while (i < n) {
            if (bytes[i] == 0.toByte()) zeroEven++
            if (bytes[i + 1] == 0.toByte()) zeroOdd++
            i += 2
        }
        val pairs = n / 2
        val ratio = (zeroEven + zeroOdd).toDouble() / n
        if (ratio < 0.2) return null
        return when {
            zeroOdd > pairs * 0.5 && zeroEven < pairs * 0.2 ->
                Detected("UTF-16LE", 85, "无 BOM，0 字节集中在奇数位")
            zeroEven > pairs * 0.5 && zeroOdd < pairs * 0.2 ->
                Detected("UTF-16BE", 85, "无 BOM，0 字节集中在偶数位")
            else -> null
        }
    }

    /** 用指定编码严格解码，失败返回 null。 */
    private fun strictDecode(bytes: ByteArray, charset: String): String? = runCatching {
        val dec = Charset.forName(charset).newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        dec.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    /**
     * 解码质量分：常用字 + ASCII 占比，减去异常字符惩罚。
     *
     * ## 为什么不能只比"能不能解码"
     * GB18030 与 BIG5 的字节范围有交集，用错编码也能解出一串汉字，只是全是生僻字。
     * 所以真正的判据是"解出来的字有多常用"：
     * 正确解码会命中「的一是了我不在」这类高频字，错误解码一个都碰不到。
     *
     * 词表里同时收了简体和繁体高频字，因此能区分「GBK 的简体」和「BIG5 的繁体」。
     */
    private fun cjkScore(text: String): Double {
        if (text.isEmpty()) return 0.0
        var meaningful = 0
        var bad = 0
        var total = 0
        for (ch in text) {
            total++
            when {
                ch == '\uFFFD' -> bad += 3
                ch.isISOControl() && ch != '\n' && ch != '\r' && ch != '\t' -> bad += 2
                ch.code < 128 -> if (ch.isLetterOrDigit() || ch.isWhitespace() || ch in "，。！？；：、（）") meaningful++
                COMMON_CHARS.indexOf(ch) >= 0 -> meaningful += 2
                ch in '\u4E00'..'\u9FFF' -> {} // 生僻字：不加分也不罚
            }
        }
        return (meaningful - bad).toDouble() / total
    }

    /** 只取前 32 KB 做判定：整本 9 MB 全扫没必要，前缀足够。 */
    private fun sample(bytes: ByteArray): ByteArray {
        val n = minOf(bytes.size, 32 * 1024)
        // 避免把多字节字符从中间切断，往前退到 ASCII 边界
        var end = n
        while (end > 0 && end < bytes.size && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }

    // ───────────────────── 名称规范化 ─────────────────────

    /**
     * 把 ICU / 用户 / 书源给出的各种别名收敛到 [CHOICES] 里的名字。
     *
     * 注意：GBK 与 GB2312 都映射到 GBK（GBK 是超集）；
     * GB18030 单独保留（它比 GBK 多覆盖了扩展区）。
     */
    fun canonical(name: String): String = canonicalOrNull(name) ?: "UTF-8"

    fun canonicalOrNull(name: String): String? {
        val n = name.trim().uppercase().replace("_", "-")
        return when (n) {
            "UTF-8", "UTF8", "UNICODE-1-1-UTF-8" -> "UTF-8"
            "GBK", "GB2312", "GB-2312", "CP936", "WINDOWS-936", "X-GBK", "GB18030-2000" -> "GBK"
            "GB18030", "GB-18030" -> "GB18030"
            "BIG5", "BIG-5", "BIG5-HKSCS", "CP950" -> "BIG5"
            "UTF-16LE", "UTF16LE", "UTF-16-LE" -> "UTF-16LE"
            "UTF-16BE", "UTF16BE", "UTF-16-BE" -> "UTF-16BE"
            "UTF-16", "UTF16" -> "UTF-16LE"
            else -> null
        }
    }

    /** 指定编码时，BOM 是否要跳过。 */
    private fun bomLength(bytes: ByteArray, charset: String): Int {
        if (bytes.size >= 3 && charset == "UTF-8" &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) return 3
        if (bytes.size >= 2 && charset == "UTF-16LE" &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()
        ) return 2
        if (bytes.size >= 2 && charset == "UTF-16BE" &&
            bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()
        ) return 2
        return 0
    }

    /**
     * 高频汉字表（简体 + 繁体）。
     *
     * 只用于"这个解码结果像不像正常中文"，具体包含哪些字不重要，
     * 重要的是**用错编码解出来的生僻字不会命中**。
     */
    private const val COMMON_CHARS =
        "的一是了我不人在他有这个上们来到时大地为子中你说生国年着就那和要她出也得里后自以会家可下而过天去能对小多然于心学么之都好看起发当没成只如事把还用第样道想作种开美总从无情己面最女但现前些所同日手又行意动方期它头经长儿回位分爱老因很给名法间斯知世什两次使身者被高已亲其进此话常与活正感" +
            "這們個時說國學會對來後裡麼發當沒還開無情現頭經長兒愛給間這樣點電實體產業經濟關係問題應該" +
            "着裡隻妳麼為讓覺聲聽邊過還開關門馬鳥書車東長點話語誰請謝對錯時間問題點兒" +
            "一二三四五六七八九十百千萬零年月日上下左右前後東西南北中大小多少長短高低"
}
