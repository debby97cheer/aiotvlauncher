package com.aiotvlauncher.data.music

import com.aiotvlauncher.data.providers.LyricLine

/**
 * LRC 解析。
 *
 * 只做一件容易出错的事：**一行多个时间戳**要展开成多行（副歌重复出现时源站就是这么写的，
 * `[00:12.00][01:30.00]副歌`），否则时间轴会缺一大段。
 *
 * 翻译行按时间戳对齐——网易云把正文和翻译分成两份 LRC，时间戳通常完全一致；
 * 不完全一致时按 120ms 容差匹配，避免因为毫秒取整把翻译整段丢掉。
 */
object MusicLyric {

    private val TAG = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")

    fun parse(main: String, translation: String = ""): List<LyricLine> {
        val body = parseRaw(main)
        if (body.isEmpty()) return emptyList()
        if (translation.isBlank()) return body.map { LyricLine(it.first, it.second) }

        val trans = parseRaw(translation)
        val byTime = HashMap<Long, String>()
        trans.forEach { (t, s) -> byTime[t] = s }
        return body.map { (t, s) ->
            val tr = byTime[t]
                ?: byTime.entries.firstOrNull { kotlin.math.abs(it.key - t) <= 120 }?.value
            LyricLine(t, s, tr?.takeIf { it != s })
        }
    }

    fun activeIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun parseRaw(text: String): List<Pair<Long, String>> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<Pair<Long, String>>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val stamps = TAG.findAll(line).toList()
            if (stamps.isEmpty()) return@forEach
            // 去掉所有时间戳后剩下的才是歌词正文（含 [ar:xx] 这类元信息的行会变成空）
            val content = TAG.replace(line, "").trim()
            if (content.isEmpty()) return@forEach
            stamps.forEach { m ->
                val min = m.groupValues[1].toLongOrNull() ?: return@forEach
                val sec = m.groupValues[2].toLongOrNull() ?: return@forEach
                val fracRaw = m.groupValues[3]
                val frac = when (fracRaw.length) {
                    0 -> 0L
                    1 -> fracRaw.toLong() * 100
                    2 -> fracRaw.toLong() * 10
                    else -> fracRaw.take(3).toLong()
                }
                out += (min * 60_000 + sec * 1000 + frac) to content
            }
        }
        return out.sortedBy { it.first }
    }
}
