package com.aiotvlauncher.data.music

import com.aiotvlauncher.data.providers.MusicTrack
import kotlin.math.abs

/**
 * B 站音乐兜底精准匹配与筛选器：
 *
 * 解决问题：旧版 `resolveBiliFallback` 直接拿 B 站搜索前 2 条开播，极易命中 1 小时歌单合集、
 * 15 分钟电台/解说、或者带 30 秒剧情前奏的 MV，导致“播的不是原曲、时长严重不符、歌词完全不同步”。
 *
 * 策略：
 * 1. 强过滤合集/串烧/循环/解说/伴奏/鬼畜等明显非单曲原唱标题（除非原曲标题本身含该词）；
 * 2. 强约束时长：已知原曲时长时，仅接受偏差在窗口内（优先 ±35s/+45s，次选 ±60s 且不超过 8 分钟）；
 *    未知原曲时长时，限定单曲合理范围 60s ~ 420s；
 * 3. 打分优先挑选与原曲时长最贴合（±3s 最高分，保证歌词毫秒级同步）、且标题标注
 *    Hi-Res / FLAC / 无损 / 纯享 / 歌词版 / 官方音频的投稿，轻度降权 MV / Live / 翻唱。
 */
internal object BiliMusicMatcher {

    private val HARD_EXCLUDE_KEYWORDS = listOf(
        "合集", "串烧", "歌单", "连播", "电台", "循环", "1小时", "一小时", "半小时",
        "reaction", "反应", "解说", "解析", "乐评", "教学", "教程", "扒谱",
        "纯伴奏", "伴奏", "卡拉ok", "ktv版", "消音", "人声消除",
        "鬼畜", "整活", "翻跳", "舞蹈", "混剪", "剪辑", "盘点", "排行榜",
        "直播回放", "全集", "专辑全曲", "bgm合集", "助眠", "学习用",
    )

    private val AUDIO_BOOST_KEYWORDS = listOf(
        "hi-res", "hires", "flac", "无损", "纯享", "原版", "官方音频",
        "动态歌词", "歌词版", "官方音源", "audio", "cd音质", "母带", "hq",
    )

    private val OFFSET_RISK_KEYWORDS = listOf(
        "mv", "live", "现场", "演唱会", "翻唱", "cover",
        "吉他版", "钢琴版", "唢呐", "二胡", "古筝", "remix", "dj版",
    )

    private const val MAX_UNKNOWN_DURATION_MS = 420_000L // 7 分钟
    private const val MIN_UNKNOWN_DURATION_MS = 60_000L  // 1 分钟
    private const val ABSOLUTE_MAX_FALLBACK_MS = 480_000L // 8 分钟硬上限（兜底绝不播超长视频）

    fun selectBestCandidates(
        track: MusicTrack,
        candidates: List<MusicTrack>,
        maxReturn: Int = 3,
    ): List<MusicTrack> {
        if (candidates.isEmpty()) return emptyList()
        val expectedMs = track.durationMs?.takeIf { it > 0L }
        val cleanTitle = normalize(cleanBiliTitle(track.title))
        val rawTitleLower = track.title.lowercase()
        val cleanArtist = normalize(track.artist.orEmpty())
        val artistTokens = track.artist.orEmpty()
            .split('/', ',', '、', '&', ' ')
            .map { normalize(it) }
            .filter { it.length >= 2 }

        data class Scored(val candidate: MusicTrack, val score: Int, val strictDuration: Boolean)

        val scored = candidates.mapNotNull { cand ->
            val candRawLower = cand.title.lowercase()
            val candClean = normalize(cleanBiliTitle(cand.title))
            if (candClean.isBlank()) return@mapNotNull null

            // 1. 排除合集/解说/鬼畜/伴奏等非单曲（原曲标题自带该词时豁免）
            val hasForbidden = HARD_EXCLUDE_KEYWORDS.any { kw ->
                kw in candRawLower && kw !in rawTitleLower
            }
            if (hasForbidden) return@mapNotNull null

            // 2. 时长硬过滤
            val candMs = cand.durationMs?.takeIf { it > 0L } ?: return@mapNotNull null
            var strictDur = false
            var score = 0

            if (expectedMs != null) {
                val maxAllowed = maxOf(expectedMs + 60_000L, (expectedMs * 1.35).toLong() + 15_000L)
                    .coerceAtMost(maxOf(ABSOLUTE_MAX_FALLBACK_MS, expectedMs + 60_000L))
                val minAllowed = (expectedMs - 60_000L).coerceAtLeast(30_000L)
                if (candMs < minAllowed || candMs > maxAllowed) return@mapNotNull null

                val diffMs = abs(candMs - expectedMs)
                strictDur = (candMs >= expectedMs - 35_000L && candMs <= expectedMs + 45_000L)
                score += when {
                    diffMs <= 3_000L -> 65   // 1:1 原版音轨，歌词几乎零误差
                    diffMs <= 8_000L -> 50
                    diffMs <= 15_000L -> 35
                    diffMs <= 30_000L -> 18
                    else -> 4
                }
            } else {
                if (candMs !in MIN_UNKNOWN_DURATION_MS..MAX_UNKNOWN_DURATION_MS) return@mapNotNull null
                strictDur = true
                score += 20
            }

            // 3. 歌名与歌手匹配度（至少要命中歌名或核心词，避免完全不相关视频）
            val titleExact = cleanTitle.isNotEmpty() && (candClean.contains(cleanTitle) || cleanTitle.contains(candClean))
            val titlePartial = !titleExact && cleanTitle.length >= 2 && overlapRatio(cleanTitle, candClean) >= 0.6f
            if (!titleExact && !titlePartial) return@mapNotNull null
            score += if (titleExact) 30 else 14

            val artistMatched = (cleanArtist.length >= 2 && candRawLower.contains(cleanArtist)) ||
                artistTokens.any { candRawLower.contains(it) || cand.artist.orEmpty().lowercase().contains(it) }
            if (artistMatched) score += 16

            // 4. 纯音频/无损/歌词版加分（无剧情前奏，歌词同步最好）
            if (AUDIO_BOOST_KEYWORDS.any { it in candRawLower }) {
                score += 18
            }

            // 5. MV / Live / 翻唱轻度降权（常有片头剧情或改编导致歌词偏移）
            if (OFFSET_RISK_KEYWORDS.any { kw -> kw in candRawLower && kw !in rawTitleLower }) {
                score -= 14
            }

            Scored(cand, score, strictDur)
        }

        if (scored.isEmpty()) return emptyList()
        val strictPool = scored.filter { it.strictDuration }
        val pool = strictPool.ifEmpty { scored }
        return pool
            .sortedWith(compareByDescending<Scored> { it.score }.thenBy { abs((it.candidate.durationMs ?: 0L) - (expectedMs ?: 210_000L)) })
            .take(maxReturn)
            .map { it.candidate }
    }

    private fun normalize(s: String): String = s.lowercase()
        .replace(Regex("[\\s\\p{Punct}·—–\\-_《》【】（）()\\[\\]]+"), "")

    private fun overlapRatio(needle: String, haystack: String): Float {
        if (needle.isEmpty() || haystack.isEmpty()) return 0f
        var hit = 0
        for (ch in needle) {
            if (haystack.indexOf(ch) >= 0) hit++
        }
        return hit.toFloat() / needle.length.toFloat()
    }
}
