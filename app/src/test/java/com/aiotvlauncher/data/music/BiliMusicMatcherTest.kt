package com.aiotvlauncher.data.music

import com.aiotvlauncher.data.providers.MusicTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliMusicMatcherTest {

    private fun track(
        id: String,
        title: String,
        artist: String? = "周杰伦",
        durationSec: Long? = 269L,
    ) = MusicTrack(
        id = id,
        title = title,
        artist = artist,
        durationMs = durationSec?.times(1000L),
    )

    @Test
    fun rejectsLongCompilationsAndPicksExactDurationHiResAudio() {
        val target = track("186016", "晴天", "周杰伦", 269L)
        val candidates = listOf(
            track("BV1LONG", "周杰伦经典歌曲合集 1小时纯享 晴天/七里香", "音乐电台", 3600L),
            track("BV1MV", "【官方MV】周杰伦 - 晴天 (带剧情片头)", "杰威尔音乐", 315L),
            track("BV1TALK", "晴天深度乐评解说 为什么是神作", "乐评UP", 270L),
            track("BV1HIRES", "【Hi-Res无损音频】晴天 - 周杰伦 动态歌词版", "音质搬运", 270L),
            track("BV1COVER", "晴天 吉他翻唱版 - 周杰伦", "路人甲", 268L),
        )

        val picked = BiliMusicMatcher.selectBestCandidates(target, candidates)
        assertTrue(picked.isNotEmpty())
        assertEquals("BV1HIRES", picked.first().id)
        assertTrue(picked.none { it.id == "BV1LONG" || it.id == "BV1TALK" })
    }

    @Test
    fun returnsEmptyWhenAllCandidatesAreTooLongOrIrrelevant() {
        val target = track("287035", "我不难过", "孙燕姿", 290L)
        val candidates = listOf(
            track("BV1A", "孙燕姿 2小时演唱会直播回放 我不难过", "粉丝", 7200L),
            track("BV1B", "我不难过 10分钟钢琴教学教程", "老师", 600L),
            track("BV1C", "完全无关的视频标题", "路人", 290L),
        )

        val picked = BiliMusicMatcher.selectBestCandidates(target, candidates)
        assertTrue(picked.isEmpty())
    }

    @Test
    fun unknownDuration_enforcesReasonableSingleTrackWindow() {
        val target = track("999", "平凡之路", "朴树", null)
        val candidates = listOf(
            track("BV1SHORT", "平凡之路 高潮15秒", "剪辑", 15L),
            track("BV1HOUR", "平凡之路 30分钟循环", "电台", 1800L),
            track("BV1GOOD", "朴树 - 平凡之路 无损音质官方音频", "音乐人", 302L),
        )

        val picked = BiliMusicMatcher.selectBestCandidates(target, candidates)
        assertEquals(listOf("BV1GOOD"), picked.map { it.id })
    }
}
