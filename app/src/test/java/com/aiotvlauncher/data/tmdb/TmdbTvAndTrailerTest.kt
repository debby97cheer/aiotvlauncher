package com.aiotvlauncher.data.tmdb

import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.matchEpisodeIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TmdbTvAndTrailerTest {

    @Test
    fun parseSeasonsAndEpisodesJson_ordersRegularSeasonsFirstAndFormatsEpisodeFields() {
        val tvJson = """
            {
              "seasons": [
                { "season_number": 0, "name": "特别篇", "episode_count": 3, "air_date": "2014-12-16", "poster_path": "/s0.jpg" },
                { "season_number": 2, "name": "第 2 季", "episode_count": 4, "air_date": "2013-02-11", "poster_path": "/s2.jpg" },
                { "season_number": 1, "name": "第 1 季", "episode_count": 3, "air_date": "2011-12-04", "poster_path": "/s1.jpg" },
                { "season_number": 9, "name": "空季", "episode_count": 0 }
              ]
            }
        """.trimIndent()

        val seasons = TmdbDetail.parseSeasonsJson(tvJson, imageBase = "https://img.example.test")
        assertEquals(listOf(1, 2, 0), seasons.map { it.seasonNumber })
        assertEquals(listOf("第1季", "第2季", "特别篇"), seasons.map { it.label })
        assertEquals("https://img.example.test/w500/s1.jpg", seasons.first().poster)

        val seasonJson = """
            {
              "episodes": [
                {
                  "season_number": 1,
                  "episode_number": 2,
                  "name": "一千五百万的价值",
                  "runtime": 62,
                  "air_date": "2011-12-11",
                  "still_path": "/e2.jpg",
                  "vote_average": 8.05
                },
                {
                  "season_number": 1,
                  "episode_number": 1,
                  "name": "天佑吾主",
                  "runtime": 45,
                  "air_date": "2011-12-04",
                  "still_path": "/e1.jpg",
                  "vote_average": 7.64
                },
                {
                  "season_number": 1,
                  "episode_number": 3,
                  "name": "",
                  "runtime": 0,
                  "air_date": ""
                }
              ]
            }
        """.trimIndent()

        val eps = TmdbDetail.parseSeasonEpisodesJson(seasonJson, fallbackSeason = 1, imageBase = "https://img.example.test")
        assertEquals(listOf("S01E01", "S01E02", "S01E03"), eps.map { it.code })
        assertEquals("天佑吾主", eps[0].name)
        assertEquals("45 分钟 · 2011-12-04", eps[0].metaText)
        assertEquals("https://img.example.test/w500/e1.jpg", eps[0].still)
        assertEquals(7.6, eps[0].rating!!, 0.01)

        assertEquals("第 3 集", eps[2].name)
        assertEquals("", eps[2].metaText)
        assertNull(eps[2].still)
    }

    @Test
    fun rankTrailerCandidates_prefersOfficialTrailerAndRejectsRecapsOrLongClips() {
        val candidates = listOf(
            BiliVideo("BV1bad1", title = "黑镜 第一季 深度解说一口气看完", cover = "https://c/1.jpg", durationSec = 180, views = 900_000),
            BiliVideo("BV1short", title = "黑镜 预告", cover = "https://c/2.jpg", durationSec = 8, views = 50_000),
            BiliVideo("BV1long", title = "黑镜 官方预告 完整合集", cover = "https://c/3.jpg", durationSec = 900, views = 50_000),
            BiliVideo("BV1other", title = "无关电影 2024 官方终极预告", cover = "https://c/4.jpg", durationSec = 95, views = 800_000),
            BiliVideo("BV1good1", title = "黑镜 2011 官方正式预告片 中字", cover = "https://c/5.jpg", durationSec = 110, views = 120_000),
            BiliVideo("BV1good2", title = "黑镜 第一季 先导预告", cover = "https://c/6.jpg", durationSec = 65, views = 40_000),
        )

        val ranked = TrailerFinder.rankTrailerCandidates("黑镜", "2011", candidates)
        assertEquals(listOf("BV1good1", "BV1good2"), ranked.map { it.bvid })
    }

    @Test
    fun matchEpisodeIndex_resolvesNamedAndNumberedEpisodes() {
        val eps = listOf(
            CmsApi.Episode("第01集", "http://1"),
            CmsApi.Episode("第02集", "http://2"),
            CmsApi.Episode("EP03", "http://3"),
            CmsApi.Episode("S01E04", "http://4"),
        )
        assertEquals(0, matchEpisodeIndex(eps, 1))
        assertEquals(1, matchEpisodeIndex(eps, 2))
        assertEquals(2, matchEpisodeIndex(eps, 3))
        assertEquals(3, matchEpisodeIndex(eps, 4))
        assertEquals(3, matchEpisodeIndex(eps, 99))
    }

    @Test
    fun parseDoubanTrailers_prioritizesOfficialTypeAAndParsesRuntime() {
        val suggestJson = """
            [
              {"id":"9999","title":"流浪地球2","year":"2023"},
              {"id":"26266893","title":"流浪地球","year":"2019"}
            ]
        """.trimIndent()
        assertEquals("26266893", TrailerFinder.parseDoubanSuggestIdJson(suggestJson, "流浪地球", "2019"))

        val trailersJson = """
            {
              "trailers": [
                {
                  "id": "101",
                  "title": "花絮：幕后特辑",
                  "type": "C",
                  "runtime": "00:35",
                  "cover_url": "https://img3.doubanio.com/c.jpg",
                  "video_url": "https://vt1.doubanio.com/c.mp4"
                },
                {
                  "id": "102",
                  "title": "预告片：行星发动机",
                  "type": "A",
                  "runtime": "02:08",
                  "cover_url": "https://img3.doubanio.com/a.jpg",
                  "video_url": "https://vt3.doubanio.com/a.mp4"
                }
              ]
            }
        """.trimIndent()
        val parsed = TrailerFinder.parseDoubanTrailersJson(trailersJson)
        assertEquals(2, parsed.size)
        assertEquals("douban:102", parsed.first().id)
        assertEquals("豆瓣", parsed.first().sourceLabel)
        assertEquals(128L, parsed.first().durationSec)
        assertEquals("https://vt3.doubanio.com/a.mp4", parsed.first().directUrl)
        assertEquals("https://m.douban.com/", parsed.first().directHeaders["Referer"])
    }

    @Test
    fun parseMaoyanDetailTrailer_extractsVodMp4() {
        val searchJson = """
            {
              "movies": {
                "list": [
                  {"id": 248906, "nm": "流浪地球", "enm": "The Wandering Earth", "pubDesc": "2019-02-05大陆上映"}
                ]
              }
            }
        """.trimIndent()
        assertEquals("248906", TrailerFinder.parseMaoyanSearchIdJson(searchJson, "流浪地球", "2019"))

        val detailJson = """
            {
              "detailMovie": {
                "id": 248906,
                "nm": "流浪地球",
                "videoName": "流浪地球 行星发动机预告",
                "videoImg": "https://p0.pipi.cn/w.h/test.jpg",
                "vd": "https://vod.pipi.cn/test/f0.mp4"
              }
            }
        """.trimIndent()
        val parsed = TrailerFinder.parseMaoyanDetailTrailerJson(detailJson)
        assertEquals(1, parsed.size)
        assertEquals("猫眼", parsed.first().sourceLabel)
        assertEquals("https://vod.pipi.cn/test/f0.mp4", parsed.first().directUrl)
    }

    @Test
    fun evaluateNetworkPolicy_respectsModeAndNetworkState() {
        assertFalse(TrailerFinder.evaluateNetworkPolicy(PlayerPrefs.DetailTrailerMode.POSTER_ONLY, connected = true, unmeteredWifiOrEthernet = true))
        assertTrue(TrailerFinder.evaluateNetworkPolicy(PlayerPrefs.DetailTrailerMode.ALWAYS_TRAILER, connected = true, unmeteredWifiOrEthernet = false))
        assertFalse(TrailerFinder.evaluateNetworkPolicy(PlayerPrefs.DetailTrailerMode.ALWAYS_TRAILER, connected = false, unmeteredWifiOrEthernet = false))
        assertTrue(TrailerFinder.evaluateNetworkPolicy(PlayerPrefs.DetailTrailerMode.AUTO_NETWORK, connected = true, unmeteredWifiOrEthernet = true))
        assertFalse(TrailerFinder.evaluateNetworkPolicy(PlayerPrefs.DetailTrailerMode.AUTO_NETWORK, connected = true, unmeteredWifiOrEthernet = false))
    }
}
