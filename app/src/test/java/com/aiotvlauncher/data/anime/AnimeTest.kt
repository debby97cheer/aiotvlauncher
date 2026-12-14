package com.aiotvlauncher.data.anime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeTest {

    @Test
    fun parseCalendarJson_andTrendingJson() {
        val calJson = """
            {
              "1": [
                {
                  "subject": {
                    "id": 390200,
                    "name": "Solo Leveling",
                    "nameCN": "我独自升级",
                    "info": "12话 / 2024年1月",
                    "metaTags": ["动作", "奇幻"],
                    "rating": { "rank": 210, "score": 7.6, "total": 1200, "count": [1,2,3,4,5,6,7,8,9,10] },
                    "images": { "common": "https://lain.bgm.tv/r/400/pic/cover/1.jpg", "large": "https://lain.bgm.tv/pic/cover/l/1.jpg" }
                  }
                }
              ],
              "7": []
            }
        """.trimIndent()
        val days = BangumiApi.parseCalendarJson(calJson)
        assertEquals(2, days.size)
        assertEquals("周一", days[0].label)
        assertEquals("我独自升级", days[0].items[0].displayTitle)
        assertEquals(7.6, days[0].items[0].score, 0.01)

        val trJson = """
            {
              "data": [
                {
                  "subject": {
                    "id": 554779,
                    "name": "Sousou no Frieren",
                    "nameCN": "葬送的芙莉莲",
                    "rating": { "rank": 5, "score": 8.85, "total": 9999, "count": [0,0,0,1,2,5,20,100,300,500] }
                  }
                }
              ]
            }
        """.trimIndent()
        val trending = BangumiApi.parseTrendingJson(trJson)
        assertEquals(1, trending.size)
        assertEquals(5, trending[0].rank)
        assertEquals(10, trending[0].ratingCounts.size)
    }

    @Test
    fun parseDetailAndEpisodesJson() {
        val detailJson = """
            {
              "id": 326,
              "name": "攻殻機動隊 S.A.C. 2nd GIG",
              "nameCN": "攻壳机动队 S.A.C. 2nd GIG",
              "summary": "公安九课再次集结。",
              "eps": 26,
              "rating": { "rank": 1, "score": 9.16, "total": 10316, "count": [47,10,11,9,32,98,362,1496,3431,4820] },
              "tags": [{ "name": "科幻", "count": 5120 }],
              "infobox": [{ "key": "导演", "values": [{ "v": "神山健治" }] }],
              "images": { "common": "https://lain.bgm.tv/r/400/pic/cover/326.jpg" }
            }
        """.trimIndent()
        val d = BangumiApi.parseDetailJson(detailJson)
        assertEquals(326, d.subject.id)
        assertEquals("公安九课再次集结。", d.summary)
        assertEquals("科幻" to 5120, d.tags[0])
        assertEquals("导演" to "神山健治", d.infobox[0])

        val epsJson = """
            {
              "data": [
                { "id": 2, "sort": 2.0, "type": 0, "name": "Night Cruise", "nameCN": "夜游", "duration": "24:30", "airdate": "2004-01-08" },
                { "id": 1, "sort": 1.0, "type": 0, "name": "Reembody", "nameCN": "再启动", "duration": "24:30", "airdate": "2004-01-01" },
                { "id": 99, "sort": 1.0, "type": 2, "name": "OP", "nameCN": "", "duration": "01:30" }
              ]
            }
        """.trimIndent()
        val eps = BangumiApi.parseEpisodesJson(epsJson)
        assertEquals(2, eps.size)
        assertEquals("第1话", eps[0].codeLabel)
        assertEquals("再启动", eps[0].displayTitle)
        assertEquals("夜游", eps[1].displayTitle)
    }

    @Test
    fun parseGirigiriDetailJson_extractsLinesAndEpisodes() {
        val vodDetail = """
            {
              "code": 1,
              "info": {
                "vod_play_from": "主线M3U8${'$'}${'$'}${'$'}备用MP4",
                "vod_play_url": "第01集${'$'}https://cdn.example.com/1.m3u8#第02集${'$'}https://cdn.example.com/2.m3u8${'$'}${'$'}${'$'}第01集${'$'}https://bak.example.com/1.mp4#bad_entry_no_scheme"
              }
            }
        """.trimIndent()
        val lines = AnimeSourceEngine.parseGirigiriDetailJson(vodDetail)
        assertEquals(2, lines.size)
        assertEquals("主线M3U8", lines[0].lineName)
        assertEquals(2, lines[0].episodes.size)
        assertEquals("https://cdn.example.com/2.m3u8", lines[0].episodes[1].url)
        assertEquals("备用MP4", lines[1].lineName)
        assertEquals(1, lines[1].episodes.size)
        assertTrue(lines[0].headers.containsKey("Referer"))
    }
}
