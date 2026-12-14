package com.aiotvlauncher.data.tmdb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TmdbDailyTest {

    @Test
    fun parseDailyPicksJson_prioritizesReleasedRatedBackdropMoviesAndFiltersInvalid() {
        val json = """
            {
              "results": [
                {
                  "id": 9001,
                  "title": "复仇者联盟5",
                  "poster_path": "/a5_poster.jpg",
                  "backdrop_path": "/a5_bd.jpg",
                  "release_date": "2026-12-18",
                  "overview": "尚未上映大片",
                  "vote_average": 0.0,
                  "adult": false
                },
                {
                  "id": 9002,
                  "title": "无海报电影",
                  "backdrop_path": "/noposter.jpg",
                  "release_date": "2026-10-01",
                  "overview": "缺海报",
                  "vote_average": 7.5,
                  "adult": false
                },
                {
                  "id": 9003,
                  "title": "星际回响",
                  "poster_path": "/echo_poster.jpg",
                  "backdrop_path": "/echo_bd.jpg",
                  "release_date": "2026-11-10",
                  "overview": "已上映高分科幻片",
                  "vote_average": 8.15,
                  "adult": false
                },
                {
                  "id": 9004,
                  "title": "无剧照新片",
                  "poster_path": "/nobd_poster.jpg",
                  "release_date": "2026-11-20",
                  "overview": "没有剧照但有海报",
                  "vote_average": 7.9,
                  "adult": false
                },
                {
                  "id": 9005,
                  "title": "深海行动",
                  "poster_path": "/deep_poster.jpg",
                  "backdrop_path": "/deep_bd.jpg",
                  "release_date": "2026-11-25",
                  "overview": "第二部已上映口碑动作片",
                  "vote_average": 7.24,
                  "adult": false
                },
                {
                  "id": 9006,
                  "title": "成人内容",
                  "poster_path": "/adult.jpg",
                  "backdrop_path": "/adult_bd.jpg",
                  "release_date": "2026-11-01",
                  "overview": "应过滤",
                  "vote_average": 8.0,
                  "adult": true
                }
              ]
            }
        """.trimIndent()

        val picks = Tmdb.parseDailyPicksJson(
            json = json,
            todayIso = "2026-11-28",
            imageBase = "https://img.example.test",
            limit = 10,
        )

        // Filtered out: 9002 (no poster), 9006 (adult) -> 4 items remain
        assertEquals(listOf("tmdb:9003", "tmdb:9005", "tmdb:9001", "tmdb:9004"), picks.map { it.id })

        val top = picks.first()
        assertEquals("星际回响", top.name)
        assertEquals("https://img.example.test/w500/echo_poster.jpg", top.pic)
        assertEquals("https://img.example.test/w1280/echo_bd.jpg", top.backdrop)
        assertEquals(9003, top.tmdbId)
        assertFalse(top.isTv)
        assertEquals(8.1, top.rating!!, 0.01)
        assertEquals(8.1, top.tmdbRating!!, 0.01)
        assertEquals("TMDB", top.ratingSource)

        val unreleased = picks[2]
        assertEquals("复仇者联盟5", unreleased.name)
        assertNull(unreleased.rating)
    }

    @Test
    fun parseDailyPicksJson_keepsValidFallbackWhenAllUnreleased() {
        val json = """
            {
              "results": [
                {
                  "id": 777,
                  "title": "待映巨制",
                  "poster_path": "/p.jpg",
                  "backdrop_path": "/b.jpg",
                  "release_date": "2027-01-01",
                  "overview": "简介",
                  "vote_average": 0.0,
                  "adult": false
                }
              ]
            }
        """.trimIndent()

        val picks = Tmdb.parseDailyPicksJson(
            json = json,
            todayIso = "2026-11-28",
            imageBase = "https://img.example.test",
        )
        assertEquals(1, picks.size)
        assertEquals("tmdb:777", picks.first().id)
    }
}
