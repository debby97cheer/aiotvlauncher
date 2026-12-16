package com.aiotvlauncher.data.music

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KuwoMusicEngineTest {

    @Test
    fun idHelpersNormalizePrefix() {
        assertTrue(KuwoMusicEngine.isKuwoId("kw:228908"))
        assertFalse(KuwoMusicEngine.isKuwoId("186016"))
        assertFalse(KuwoMusicEngine.isKuwoId("BV1xx411c7mD"))
        assertEquals("228908", KuwoMusicEngine.extractSongId("kw:228908"))
        assertEquals("228908", KuwoMusicEngine.extractSongId("kw:MUSIC_228908"))
    }

    @Test
    fun parseSongsArrayExtractsMetadataAndHighResCover() {
        val raw = """
            [
              {
                "MUSICRID": "MUSIC_228908",
                "SONGNAME": "晴天 &amp; 特别版",
                "ARTIST": "周杰伦&amp;嘉宾",
                "ALBUM": "叶惠美",
                "DURATION": "269",
                "web_albumpic_short": "120/95/57/2031214275.jpg"
              },
              {
                "rid": "987654",
                "name": "七里香",
                "artist": "周杰伦",
                "album": "七里香",
                "song_duration": "299",
                "pic": "https://img1.kuwo.cn/star/albumcover/120/11/22/test.jpg"
              }
            ]
        """.trimIndent()
        val list = KuwoMusicEngine.parseSongsArray(JSONArray(raw), sourceKey = "lx_test")
        assertEquals(2, list.size)

        val first = list[0]
        assertEquals("kw:228908", first.id)
        assertEquals("晴天 & 特别版", first.title)
        assertEquals("周杰伦 / 嘉宾", first.artist)
        assertEquals("叶惠美", first.album)
        assertEquals(269_000L, first.durationMs)
        assertEquals("https://img1.kuwo.cn/star/albumcover/500/95/57/2031214275.jpg", first.cover)
        assertEquals("lx_test", first.sourceKey)

        val second = list[1]
        assertEquals("kw:987654", second.id)
        assertEquals(299_000L, second.durationMs)
        assertEquals("https://img1.kuwo.cn/star/albumcover/500/11/22/test.jpg", second.cover)
    }

    @Test
    fun parseKuwoLrcxTextStripsWordTagsAndMergesTranslation() {
        val raw = """
            [00:12.34]<0,200>故<200,300>事<500,400>的<900,300>小<1200,300>黄<1500,500>花
            [00:12.36]The little yellow flower of the story
            [00:18.00]<0,500>从出生那年就飘着
        """.trimIndent()
        val lines = KuwoMusicEngine.parseKuwoLrcxText(raw)
        assertEquals(2, lines.size)
        assertEquals("故事的小黄花", lines[0].text)
        assertEquals("The little yellow flower of the story", lines[0].translation)
        assertEquals("从出生那年就飘着", lines[1].text)
        assertEquals(null, lines[1].translation)
    }
}
