package com.aiotvlauncher.data.desktop

import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.db.PlayHistoryEntity
import com.aiotvlauncher.data.music.MusicPlayer
import com.aiotvlauncher.data.music.MusicSourceCooldown
import com.aiotvlauncher.data.music.MusicSourceDef
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.NeteaseTrialFilter
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.feature.desktop.DesktopContinueCatalog
import com.aiotvlauncher.feature.desktop.DesktopContinueItem
import com.aiotvlauncher.feature.desktop.HongguoProgressEntry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopContinueAndMusicFixTest {

    @Test
    fun neteaseTrialFilter_blocksFreeTrialInfoAnd30sPreview() {
        val trialWithInfo = JSONObject(
            """{"url":"https://m7.music.126.net/trial.mp3","time":30000,"freeTrialInfo":{"start":0,"end":30}}"""
        )
        assertTrue(NeteaseTrialFilter.isTrialPreview(trialWithInfo, 320_000L))

        val trialByShortDuration = JSONObject(
            """{"url":"https://m7.music.126.net/trial.mp3","time":30000,"freeTrialInfo":null}"""
        )
        assertTrue(NeteaseTrialFilter.isTrialPreview(trialByShortDuration, 320_000L))

        // 本身就很短的纯音乐/插曲（35s 原曲返回 35s）不应误杀
        val genuineShortTrack = JSONObject(
            """{"url":"https://m7.music.126.net/full.mp3","time":35000,"freeTrialInfo":null}"""
        )
        assertFalse(NeteaseTrialFilter.isTrialPreview(genuineShortTrack, 35_000L))

        val fullTrack = JSONObject(
            """{"url":"https://m7.music.126.net/full.mp3","time":320000,"freeTrialInfo":null}"""
        )
        assertFalse(NeteaseTrialFilter.isTrialPreview(fullTrack, 320_000L))
    }

    @Test
    fun pickPrimarySourceDef_prefersActiveLxScriptOverStaleHistoryTrackSource() {
        val changqing = MusicSourceDef(
            key = "lx_pdone_changqing",
            name = "长青SVIP音源",
            kind = MusicSourceKind.LX_SCRIPT,
            url = "asset://music_sources/pdone_changqing.js",
        )
        val netease = MusicSourceDef(
            key = "builtin-netease",
            name = "网易云直连",
            kind = MusicSourceKind.NETEASE,
            url = "https://music.163.com",
        )
        val bili = MusicSourceDef(
            key = "builtin-bili",
            name = "B站音频",
            kind = MusicSourceKind.BILI,
            url = "https://api.bilibili.com",
        )

        // 最近播放里存的是旧的 builtin-netease，用户已切换长青SVIP音源 → 必须走长青SVIP音源
        val recentTrack = MusicTrack(
            id = "287063",
            title = "我不难过",
            artist = "孙燕姿",
            sourceKey = "builtin-netease",
        )
        assertEquals(
            "lx_pdone_changqing",
            MusicPlayer.pickPrimarySourceDef(recentTrack, changqing, netease).key,
        )

        // B 站 BV 曲目即使当前选中了洛雪源，也应保持走 B 站
        val biliTrack = MusicTrack(
            id = "BV1xx411c7mD",
            title = "测试视频音频",
            sourceKey = "builtin-bili",
        )
        assertEquals(
            "builtin-bili",
            MusicPlayer.pickPrimarySourceDef(biliTrack, changqing, bili).key,
        )
    }

    @Test
    fun desktopContinueCatalog_mergesVideoAnimeDramaHongguoDedupsAndSorts() {
        val room = listOf(
            PlayHistoryEntity(
                itemId = "cms:1001",
                kind = MediaKind.VIDEO.name,
                title = "流浪地球",
                poster = "https://img/video.jpg",
                episodeIndex = 0,
                positionMs = 1_200_000L,
                durationMs = 7_200_000L,
                updatedAt = 2_000L,
            ),
            PlayHistoryEntity(
                itemId = "anime:405",
                kind = MediaKind.VIDEO.name,
                title = "葬送的芙莉莲",
                poster = "https://img/anime.jpg",
                episodeIndex = 4,
                episodeName = "第5话",
                positionMs = 600_000L,
                durationMs = 1_440_000L,
                updatedAt = 5_000L,
            ),
            PlayHistoryEntity(
                itemId = "drama:999",
                kind = MediaKind.DRAMA.name,
                title = "同一部短剧",
                poster = "https://img/drama_old.jpg",
                episodeIndex = 2,
                positionMs = 45_000L,
                durationMs = 90_000L,
                updatedAt = 3_000L,
            ),
            // 音乐/直播历史不应混入影视动漫短剧继续观看模块
            PlayHistoryEntity(
                itemId = "live:cctv1",
                kind = MediaKind.LIVE.name,
                title = "CCTV1",
                updatedAt = 9_999L,
            ),
        )
        val hongguo = DesktopContinueCatalog.parseHongguoProgressJson(
            """
            [
              {"series":{"id":"999","title":"同一部短剧","cover":"https://img/hg_new.jpg"},"episodeIndex":5,"position":20000,"duration":90000,"completed":false,"updatedAt":6000},
              {"series":{"id":"888","title":"红果新短剧","cover":"https://img/hg888.jpg"},"episodeIndex":0,"position":10000,"duration":80000,"completed":false,"updatedAt":4000}
            ]
            """.trimIndent()
        )
        assertEquals(2, hongguo.size)
        assertEquals(HongguoProgressEntry("999", "同一部短剧", "https://img/hg_new.jpg", 5, 20_000L, 90_000L, false, 6_000L), hongguo[0])

        val merged = DesktopContinueCatalog.merge(room, hongguo, limit = 8)
        assertEquals(4, merged.size)
        // 严格按 updatedAt 倒序：6000(红果999) > 5000(动漫405) > 4000(红果888) > 2000(影视1001)
        assertEquals("hongguo:999", merged[0].id)
        assertEquals(DesktopContinueItem.SourceKind.HONGGUO, merged[0].sourceKind)
        assertEquals("红果", merged[0].categoryLabel)
        assertEquals(5, merged[0].episodeIndex)

        assertEquals("anime:405", merged[1].id)
        assertEquals(DesktopContinueItem.SourceKind.ANIME, merged[1].sourceKind)
        assertEquals("动漫", merged[1].categoryLabel)

        assertEquals("hongguo:888", merged[2].id)
        assertEquals("video:cms:1001", merged[3].id)
        assertEquals("影视", merged[3].categoryLabel)
    }

    @Test
    fun desktopContinuePrefs_clampsAndPersistsOffsetsAndVisibility() {
        DesktopContinuePrefs.choosePos(DesktopContinuePrefs.WidgetPos.HEADER_RIGHT)
        DesktopContinuePrefs.chooseStep(32)
        DesktopContinuePrefs.nudge(-1, 2)
        assertEquals(-32f, DesktopContinuePrefs.offsetX, 0.001f)
        assertEquals(64f, DesktopContinuePrefs.offsetY, 0.001f)

        DesktopContinuePrefs.chooseVisible(false)
        assertFalse(DesktopContinuePrefs.visible)
        DesktopContinuePrefs.chooseVisible(true)
        assertTrue(DesktopContinuePrefs.visible)
        DesktopContinuePrefs.resetOffset()
        assertEquals(0f, DesktopContinuePrefs.offsetX, 0.001f)
    }

    @Test
    fun musicSourceCooldown_tripsAfterTwoFailuresResetsOnSuccessOrExpiry() {
        val key = "lx_test_source"
        MusicSourceCooldown.clear(key)
        assertFalse(MusicSourceCooldown.isCooled(key, nowMs = 1_000L))

        // 首次失败未熔断，第二次失败触发 10 分钟冷却
        MusicSourceCooldown.recordFailure(key, nowMs = 1_000L)
        assertFalse(MusicSourceCooldown.isCooled(key, nowMs = 2_000L))
        MusicSourceCooldown.recordFailure(key, nowMs = 2_000L)
        assertTrue(MusicSourceCooldown.isCooled(key, nowMs = 3_000L))

        // 10 分钟后自动解除冷却
        assertFalse(MusicSourceCooldown.isCooled(key, nowMs = 2_000L + 10 * 60_000L))

        // 成功后立即清零
        MusicSourceCooldown.recordFailure(key, nowMs = 5_000L, immediate = true)
        assertTrue(MusicSourceCooldown.isCooled(key, nowMs = 6_000L))
        MusicSourceCooldown.recordSuccess(key)
        assertFalse(MusicSourceCooldown.isCooled(key, nowMs = 6_000L))
    }
}
