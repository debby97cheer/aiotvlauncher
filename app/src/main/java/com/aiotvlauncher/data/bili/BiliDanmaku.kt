package com.aiotvlauncher.data.bili

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** 一条弹幕。timeMs 是相对视频开头的出现时间。 */
data class BiliDanmaku(
    val timeMs: Long,
    val text: String,
    /** 0xAARRGGBB，播放器叠加层直接画。 */
    val color: Int,
    /** 1 滚动 / 4 底部 / 5 顶部，本版只渲染滚动，其余按滚动处理。 */
    val mode: Int,
    val fontSize: Int,
)

/**
 * B 站弹幕（XML 接口）。
 *
 * `x/v1/dm/list.so?oid=<cid>` 返回 **raw deflate**（Content-Encoding: deflate，
 * 但不带 zlib 头），OkHttp 只自动解 gzip，所以这里要自己 `Inflater(true)`。
 *
 * ## 为什么绝不能用 `Regex.findAll(xml)` 解析大体积弹幕 XML
 * 在 32 位 ARM（Android 6–11 电视/盒子）上，Kotlin `Regex.findAll` 每次 `next()`
 * 都会重建 `java.util.regex.Matcher`，触发 `libjavacore.so` `MatcherState::updateInput`
 * 将整份 XML（数百 KB）重新拷贝到 native 内存；热门稿件数千条弹幕会在几秒内吃爆
 * 3GB 虚拟地址空间并触发 `JNI ThrowNew(c == null)` `SIGABRT` 闪退回桌面。
 *
 * 这里改用纯 Kotlin 单遍线性扫描：零 `Matcher` 分配、零 native 内存拷贝、O(N) 毫秒级完成。
 */
object BiliDanmakuApi {

    private const val API = "https://api.bilibili.com/x/v1/dm/list.so"
    private const val LOG_TAG = "BiliDanmaku"
    private const val MAX_DECOMPRESSED_BYTES = 4 * 1024 * 1024
    private const val MAX_TEXT_CHARS = 120

    suspend fun load(cid: Long, limit: Int = 500): List<BiliDanmaku> = withContext(Dispatchers.IO) {
        if (cid <= 0) {
            Log.w(LOG_TAG, "跳过：cid=$cid（拿不到 cid 时必然没有弹幕）")
            return@withContext emptyList()
        }
        val resp = runCatching {
            Http.requestSync("$API?oid=$cid", headers = BiliApi.videoHeaders(), timeoutMs = 12_000)
        }.getOrElse {
            Log.w(LOG_TAG, "请求失败 cid=$cid：${it.message}")
            return@withContext emptyList()
        }
        val raw = resp.body
        if (raw.isEmpty()) {
            Log.w(LOG_TAG, "空响应 cid=$cid http=${resp.code}")
            return@withContext emptyList()
        }
        // 服务端拒绝/无弹幕时会回 JSON（如 {"code":-404,"message":"啥都木有"}），
        // 直接当 XML 解析只会得到 0 条，看不出原因，这里单独识别并记日志。
        val head = String(raw, 0, minOf(raw.size, 120), Charsets.UTF_8)
        if (head.trimStart().startsWith("{")) {
            Log.w(LOG_TAG, "服务端返回 JSON 而非弹幕 XML cid=$cid：${head.take(100)}")
            return@withContext emptyList()
        }
        val xml = decompress(raw)
        val list = sampleUniformly(parse(xml).sortedBy { it.timeMs }, limit)
        Log.w(LOG_TAG, "cid=$cid http=${resp.code} 原始=${raw.size}B 解压后=${xml.length} 解析=${list.size} 条")
        list
    }

    /**
     * 依次尝试：本来就是明文 XML → raw deflate → zlib 包装 → gzip。
     *
     * 所有 `Inflater` 都在 `finally` 中 `end()` 释放 native zlib 内存，并设 4MB 解压上限。
     */
    internal fun decompress(bytes: ByteArray): String {
        val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8)
        if (head.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("<?xml") || head.contains("<i>")) {
            return String(bytes, 0, minOf(bytes.size, MAX_DECOMPRESSED_BYTES), Charsets.UTF_8)
        }
        // true = raw deflate（无头，B 站常态）；false = 带 zlib 头
        for (nowrap in listOf(true, false)) {
            val inflated = runCatching {
                val inflater = Inflater(nowrap)
                try {
                    InflaterInputStream(ByteArrayInputStream(bytes), inflater).use { input ->
                        readBoundedUtf8(input, MAX_DECOMPRESSED_BYTES)
                    }
                } finally {
                    inflater.end()
                }
            }.getOrNull()
            if (inflated != null && (inflated.contains("<d ") || inflated.contains("<i>"))) {
                return inflated
            }
        }
        // gzip 兜底
        val gzipped = runCatching {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                readBoundedUtf8(input, MAX_DECOMPRESSED_BYTES)
            }
        }.getOrNull()
        if (gzipped != null && (gzipped.contains("<d ") || gzipped.contains("<i>"))) {
            return gzipped
        }
        Log.w(LOG_TAG, "解压失败，返回空文本（前 40 字节：${head.take(40)}）")
        return ""
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * 单遍线性扫描 `<d p="...">text</d>`，不使用任何 `java.util.regex.Matcher`。
     * 即使输入包含数千条弹幕、数百 KB XML，也在数毫秒内以极低内存完成解析。
     */
    internal fun parse(xml: String): List<BiliDanmaku> {
        if (xml.isEmpty()) return emptyList()
        val result = ArrayList<BiliDanmaku>(256)
        val len = xml.length
        var cursor = 0
        while (cursor < len) {
            val start = xml.indexOf("<d", cursor)
            if (start < 0) break
            val afterTag = start + 2
            if (afterTag >= len) break
            val sep = xml[afterTag]
            if (sep != ' ' && sep != '\t' && sep != '\r' && sep != '\n') {
                cursor = afterTag
                continue
            }
            val openEnd = xml.indexOf('>', afterTag)
            if (openEnd < 0) break
            val closeStart = xml.indexOf("</d>", openEnd + 1)
            if (closeStart < 0) break
            cursor = closeStart + 4

            val pValue = extractAttrP(xml, afterTag, openEnd) ?: continue
            val rawBody = xml.substring(openEnd + 1, closeStart)
            if (rawBody.isBlank()) continue

            val p = pValue.split(',')
            val sec = p.getOrNull(0)?.trim()?.toDoubleOrNull() ?: continue
            val mode = p.getOrNull(1)?.trim()?.toIntOrNull() ?: 1
            val size = p.getOrNull(2)?.trim()?.toIntOrNull() ?: 25
            val colorRaw = p.getOrNull(3)?.trim()?.toLongOrNull() ?: 0xFFFFFFL
            val text = unescape(stripHtmlTags(rawBody)).trim().take(MAX_TEXT_CHARS)
            if (text.isEmpty()) continue

            result.add(
                BiliDanmaku(
                    timeMs = (sec * 1000.0).toLong().coerceAtLeast(0L),
                    text = text,
                    // B 站颜色是 0xRRGGBB 十进制，补上不透明 alpha
                    color = (0xFF000000L or (colorRaw and 0xFFFFFFL)).toInt(),
                    mode = mode,
                    fontSize = size,
                )
            )
        }
        return result
    }

    /** 在 `[from, end)` 属性区间中查找 `p="..."` 或 `p='...'`，无正则、零拷贝扫描。 */
    private fun extractAttrP(xml: String, from: Int, end: Int): String? {
        var i = from
        while (i < end) {
            while (i < end && xml[i].isWhitespace()) i++
            if (i >= end) return null
            val nameStart = i
            while (i < end && !xml[i].isWhitespace() && xml[i] != '=') i++
            val nameEnd = i
            while (i < end && xml[i].isWhitespace()) i++
            if (i >= end || xml[i] != '=') continue
            i++ // skip '='
            while (i < end && xml[i].isWhitespace()) i++
            if (i >= end) return null
            val quote = xml[i]
            val valStart: Int
            val valEnd: Int
            if (quote == '"' || quote == '\'') {
                valStart = i + 1
                val close = xml.indexOf(quote, valStart)
                if (close < 0 || close >= end) return null
                valEnd = close
                i = close + 1
            } else {
                valStart = i
                while (i < end && !xml[i].isWhitespace()) i++
                valEnd = i
            }
            if (nameEnd - nameStart == 1 && (xml[nameStart] == 'p' || xml[nameStart] == 'P')) {
                return xml.substring(valStart, valEnd)
            }
        }
        return null
    }

    /** 轻量去除弹幕正文内残留的 HTML 标签（无正则）。 */
    private fun stripHtmlTags(s: String): String {
        if (s.indexOf('<') < 0) return s
        val sb = StringBuilder(s.length)
        var inTag = false
        for (i in 0 until s.length) {
            val c = s[i]
            if (c == '<') {
                inTag = true
            } else if (c == '>' && inTag) {
                inTag = false
            } else if (!inTag) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    /** 按时间均匀抽样至 [limit] 条，避免热门视频前半段就吃光配额导致后半段无弹幕。 */
    internal fun sampleUniformly(sorted: List<BiliDanmaku>, limit: Int): List<BiliDanmaku> {
        if (limit <= 0) return emptyList()
        if (sorted.size <= limit) return sorted
        val out = ArrayList<BiliDanmaku>(limit)
        val step = sorted.size.toDouble() / limit.toDouble()
        for (i in 0 until limit) {
            out.add(sorted[(i * step).toInt().coerceIn(0, sorted.lastIndex)])
        }
        return out
    }

    private fun unescape(s: String): String =
        if (s.indexOf('&') < 0) s else s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
}
