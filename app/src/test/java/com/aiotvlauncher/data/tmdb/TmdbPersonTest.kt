package com.aiotvlauncher.data.tmdb

import com.aiotvlauncher.data.tvbox.CmsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TmdbPersonTest {

    @Test
    fun parseProfileJson_filtersTalkShowsMergesRolesAndBuildsItems() {
        val json = """
            {
              "id": 287,
              "name": "布拉德·皮特",
              "profile_path": "/cckcYc2v0yh1tc9QjRelptcOBko.jpg",
              "known_for_department": "Acting",
              "birthday": "1963-12-18",
              "place_of_birth": "Shawnee, Oklahoma, USA",
              "biography": "美国演员与制片人",
              "combined_credits": {
                "cast": [
                  {
                    "id": 550,
                    "media_type": "movie",
                    "title": "搏击俱乐部",
                    "character": "泰勒·德顿",
                    "poster_path": "/fight_poster.jpg",
                    "backdrop_path": "/fight_bd.jpg",
                    "release_date": "1999-10-15",
                    "overview": "经典剧情片",
                    "vote_average": 8.43,
                    "vote_count": 28000,
                    "popularity": 95.0,
                    "adult": false
                  },
                  {
                    "id": 550,
                    "media_type": "movie",
                    "title": "搏击俱乐部",
                    "character": "旁白",
                    "poster_path": "/fight_poster.jpg",
                    "backdrop_path": "/fight_bd.jpg",
                    "release_date": "1999-10-15",
                    "overview": "经典剧情片",
                    "vote_average": 8.43,
                    "vote_count": 28000,
                    "popularity": 95.0,
                    "adult": false
                  },
                  {
                    "id": 1001,
                    "media_type": "tv",
                    "name": "老友记客串特别剧",
                    "character": "威尔",
                    "genre_ids": [35],
                    "poster_path": "/friends_guest.jpg",
                    "backdrop_path": "/friends_bd.jpg",
                    "first_air_date": "2001-11-22",
                    "overview": "喜剧剧集",
                    "vote_average": 8.21,
                    "vote_count": 400,
                    "popularity": 30.0,
                    "adult": false
                  },
                  {
                    "id": 2002,
                    "media_type": "tv",
                    "name": "深夜脱口秀",
                    "character": "Self - Guest",
                    "genre_ids": [10767],
                    "poster_path": "/talk.jpg",
                    "first_air_date": "2024-01-01",
                    "vote_average": 7.0,
                    "vote_count": 500,
                    "popularity": 200.0,
                    "adult": false
                  },
                  {
                    "id": 2003,
                    "media_type": "movie",
                    "title": "记录片段合集",
                    "character": "Self (archive footage)",
                    "poster_path": "/archive.jpg",
                    "release_date": "2022-05-01",
                    "vote_average": 6.5,
                    "vote_count": 100,
                    "popularity": 10.0,
                    "adult": false
                  },
                  {
                    "id": 2004,
                    "media_type": "movie",
                    "title": "无海报老片",
                    "character": "路人",
                    "release_date": "2025-02-01",
                    "vote_average": 5.0,
                    "vote_count": 5,
                    "popularity": 120.0,
                    "adult": false
                  }
                ],
                "crew": [
                  {
                    "id": 550,
                    "media_type": "movie",
                    "title": "搏击俱乐部",
                    "job": "Director",
                    "poster_path": "/fight_poster.jpg",
                    "release_date": "1999-10-15",
                    "vote_average": 8.43,
                    "vote_count": 28000,
                    "popularity": 95.0,
                    "adult": false
                  },
                  {
                    "id": 3003,
                    "media_type": "movie",
                    "title": "独立执导长片",
                    "job": "Director",
                    "poster_path": "/dir_poster.jpg",
                    "backdrop_path": "/dir_bd.jpg",
                    "release_date": "2023-09-10",
                    "overview": "导演作品",
                    "vote_average": 7.77,
                    "vote_count": 1200,
                    "popularity": 45.0,
                    "adult": false
                  },
                  {
                    "id": 3004,
                    "media_type": "movie",
                    "title": "制片人不单列",
                    "job": "Producer",
                    "poster_path": "/prod.jpg",
                    "release_date": "2021-01-01",
                    "vote_average": 7.0,
                    "vote_count": 100,
                    "popularity": 20.0,
                    "adult": false
                  }
                ]
              }
            }
        """.trimIndent()

        val profile = TmdbPerson.parseProfileJson(
            json = json,
            fallback = CmsApi.Person("Brad Pitt", "主演", null, 287),
            imageBase = "https://img.example.test",
        )

        assertEquals(287, profile.personId)
        assertEquals("布拉德·皮特", profile.name)
        assertEquals("演员", profile.department)
        assertEquals("https://img.example.test/w342/cckcYc2v0yh1tc9QjRelptcOBko.jpg", profile.avatar)
        assertEquals("1963-12-18", profile.birthday)
        assertEquals("Shawnee, Oklahoma, USA", profile.placeOfBirth)
        assertEquals("美国演员与制片人", profile.biography)

        // Filtered out: 2002 (Talk Self), 2003 (archive footage), 3004 (Producer for Acting dept)
        assertEquals(4, profile.works.size)
        val byId = profile.works.associateBy { it.item.id }
        assertNull(byId["tmdb:2002"])
        assertNull(byId["tmdb:2003"])
        assertNull(byId["tmdb:3004"])

        // Merged cast + director roles on tmdb:550
        val fight = byId.getValue("tmdb:550")
        assertEquals("泰勒·德顿 / 旁白 · 导演", fight.role)
        assertFalse(fight.isCrew)
        assertFalse(fight.item.isTv)
        assertEquals(550, fight.item.tmdbId)
        assertEquals("https://img.example.test/w500/fight_poster.jpg", fight.item.pic)
        assertEquals("https://img.example.test/w1280/fight_bd.jpg", fight.item.backdrop)
        assertEquals("1999", fight.item.year)
        assertEquals(8.4, fight.item.rating!!, 0.01)
        assertEquals(8.4, fight.item.tmdbRating!!, 0.01)
        assertEquals("TMDB", fight.item.ratingSource)

        // TV guest role preserved (not talk/news)
        val tv = byId.getValue("tmdb:1001")
        assertTrue(tv.item.isTv)
        assertEquals("剧集", tv.item.typeName)
        assertEquals("威尔", tv.role)

        // Pure director credit preserved
        val directed = byId.getValue("tmdb:3003")
        assertTrue(directed.isCrew)
        assertEquals("导演", directed.role)

        // POPULAR puts posterless item last despite higher raw popularity
        assertEquals("tmdb:550", profile.works.first().item.id)
        assertEquals("tmdb:2004", profile.works.last().item.id)

        // NEWEST sorts by releaseDate descending
        val newest = TmdbPerson.sortWorks(profile.works, TmdbPerson.SortMode.NEWEST)
        assertEquals(listOf("tmdb:2004", "tmdb:3003", "tmdb:1001", "tmdb:550"), newest.map { it.item.id })
    }
}
