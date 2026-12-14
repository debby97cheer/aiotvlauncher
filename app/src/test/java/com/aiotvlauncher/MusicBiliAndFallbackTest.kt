package com.aiotvlauncher

import com.aiotvlauncher.data.bili.BiliCdnMode
import com.aiotvlauncher.data.music.BiliAudioCandidate
import com.aiotvlauncher.data.music.BiliMusicAudioSelector
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.music.cleanBiliTitle
import com.aiotvlauncher.data.providers.MusicSource
import com.aiotvlauncher.data.providers.MusicTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicBiliAndFallbackTest {

    @Test
    fun `pickAudio prefers lossless flac when preferLossless is true and skips pcdn`() {
        val candidates = listOf(
            BiliAudioCandidate(
                id = 30232,
                bandwidth = 96_000,
                mimeType = "audio/mp4",
                baseUrl = "https://upos-sz-mirrorcos.bilivideo.com/a132.m4s",
            ),
            BiliAudioCandidate(
                id = 30250,
                bandwidth = 320_000,
                mimeType = "audio/eac3",
                baseUrl = "https://upos-sz-mirrorcos.bilivideo.com/dolby.m4s",
            ),
            BiliAudioCandidate(
                id = 30251,
                bandwidth = 1_200_000,
                mimeType = "audio/flac",
                baseUrl = "https://123-45.mcdn.bilivideo.cn:8082/flac_pcdn.m4s",
                backupUrls = listOf("https://upos-sz-mirrorhw.bilivideo.com/flac_main.m4s"),
            ),
        )

        val picked = BiliMusicAudioSelector.pickAudio(
            candidates = candidates,
            preferLossless = true,
            cdnMode = BiliCdnMode.NO_PCDN,
        )
        assertNotNull(picked)
        assertEquals("https://upos-sz-mirrorhw.bilivideo.com/flac_main.m4s", picked!!.first)
        assertEquals("Hi-Res FLAC", picked.second)
    }

    @Test
    fun `pickAudio chooses standard 192k over dolby when preferLossless is false`() {
        val candidates = listOf(
            BiliAudioCandidate(
                id = 30250,
                bandwidth = 380_000,
                mimeType = "audio/eac3",
                baseUrl = "https://upos-sz-mirrorcos.bilivideo.com/dolby.m4s",
            ),
            BiliAudioCandidate(
                id = 30280,
                bandwidth = 192_000,
                mimeType = "audio/mp4",
                baseUrl = "https://upos-sz-mirrorcos.bilivideo.com/a192.m4s",
            ),
        )

        val picked = BiliMusicAudioSelector.pickAudio(
            candidates = candidates,
            preferLossless = false,
            cdnMode = BiliCdnMode.NO_PCDN,
        )
        assertNotNull(picked)
        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/a192.m4s", picked!!.first)
        assertEquals("B站 192K", picked.second)
    }

    @Test
    fun `pickStableUrl skips mcdn and szbdyd pcdn nodes`() {
        val url = BiliMusicAudioSelector.pickStableUrl(
            baseUrl = "https://node1.mcdn.bilivideo.cn:8082/track.m4s",
            backupUrls = listOf(
                "https://node2.szbdyd.com/track.m4s",
                "https://cn-sh-ct-01-01.bilivideo.com/track.m4s",
            ),
            cdnMode = BiliCdnMode.NO_PCDN,
        )
        assertEquals("https://cn-sh-ct-01-01.bilivideo.com/track.m4s", url)
    }

    @Test
    fun `cleanBiliTitle strips bracketed tags and quality badges`() {
        val cleaned = cleanBiliTitle("【Hi-Res无损音质】《晴天》- 周杰伦 (Official MV)")
        assertEquals("晴天 - 周杰伦", cleaned)
    }

    @Test
    fun `builtin sources start with bili audio and MusicSource interface preserves headers fallback`() {
        val first = MusicSourceStore.builtins.first()
        assertEquals("builtin-bili", first.key)
        assertEquals(MusicSourceKind.BILI, first.kind)
        assertEquals("https://api.bilibili.com", first.url)
        assertTrue(first.urlOk)
        assertEquals("builtin-bili", MusicSourceStore.activeKey)

        // Default resolveStream wraps resolve() cleanly for legacy sources
        val legacy = object : MusicSource {
            override val key = "dummy"
            override val label = "Dummy"
            override suspend fun test() = Result.success("ok")
            override suspend fun search(query: String, page: Int, type: String) = emptyList<MusicTrack>()
            override suspend fun collections() = emptyList<com.aiotvlauncher.data.providers.MusicCollection>()
            override suspend fun tracks(collection: com.aiotvlauncher.data.providers.MusicCollection) = emptyList<MusicTrack>()
            override suspend fun resolve(track: MusicTrack) = "https://example.com/song.mp3"
        }
        val track = MusicTrack(id = "1", title = "Test")
        val resolved = kotlinx.coroutines.runBlocking { legacy.resolveStream(track) }
        assertNotNull(resolved)
        assertEquals("https://example.com/song.mp3", resolved!!.url)
        assertTrue(resolved.headers.isEmpty())
    }
}
