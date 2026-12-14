package com.aiotvlauncher

import com.aiotvlauncher.data.asr.AsrTextFilter
import com.aiotvlauncher.data.asr.OfflineVadSegmenter
import com.aiotvlauncher.data.asr.PlayerAudioTap
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaItemEntity
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.media.HomeRail
import com.aiotvlauncher.feature.media.MediaHomeCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class FixesV622Test {

    private fun sineChunk(samples: Int, freqHz: Double, sampleRate: Int, amp: Float): FloatArray =
        FloatArray(samples) { i ->
            (sin(2.0 * PI * freqHz * i / sampleRate) * amp).toFloat()
        }

    @Test
    fun `offline VAD never emits segments on pure silence`() {
        val vad = OfflineVadSegmenter(sampleRate = 16000)
        val silent = FloatArray(1600) { 0.0005f } // 0.1s near-silence
        var emitted = 0
        repeat(100) { // 10 seconds
            if (vad.feed(silent) != null) emitted++
        }
        assertEquals(0, emitted)
    }

    @Test
    fun `offline VAD rejects short transient clicks`() {
        val vad = OfflineVadSegmenter(sampleRate = 16000)
        val click = sineChunk(3200, 440.0, 16000, 0.25f) // 0.2s (< 0.6s minVoiced)
        val silent = FloatArray(1600)
        assertNull(vad.feed(click))
        repeat(20) {
            assertNull(vad.feed(silent))
        }
    }

    @Test
    fun `offline VAD decays peak after loud BGM burst and detects subsequent dialogue`() {
        val vad = OfflineVadSegmenter(sampleRate = 16000)
        val burst = sineChunk(1600, 120.0, 16000, 0.90f) // loud explosion
        val silent = FloatArray(1600)
        val dialogue = sineChunk(1600, 500.0, 16000, 0.05f) // quiet dialogue

        vad.feed(burst)
        // Wait 4 seconds of silence for peak to decay
        repeat(40) { vad.feed(silent) }

        // Feed 1.0s of dialogue followed by 0.8s of silence
        var segment: FloatArray? = null
        repeat(10) {
            val out = vad.feed(dialogue)
            if (out != null) segment = out
        }
        repeat(10) {
            val out = vad.feed(silent)
            if (out != null) segment = out
        }
        assertNotNull("Expected dialogue segment after peak decay", segment)
        assertTrue("Expected pre-roll + dialogue samples", segment!!.size >= 16000)
    }

    @Test
    fun `japanese ASR filter strips moonshine filler hallucinations and keeps real sentences`() {
        val bad = listOf("あ", "ああ", "はい", "はい。", "あっ", "えー", "うん", "ん", "のののの", "♪", "a")
        for (s in bad) {
            assertNull("Should drop hallucination: $s", AsrTextFilter.clean(s, "ja"))
        }
        assertEquals("おはようございます", AsrTextFilter.clean("  おはようございます  ", "ja"))
        assertEquals("ちょっと待ってください", AsrTextFilter.clean("ちょっと待ってください", "ja"))
        assertEquals("大丈夫ですか？", AsrTextFilter.clean("大丈夫ですか？", "ja"))
    }

    @Test
    fun `resampler suppresses high frequency aliasing and keeps speech band`() {
        val resampler = PlayerAudioTap.LinearResampler()
        val speechIn = sineChunk(4800, 1000.0, 48000, 0.5f)
        val speechOut = resampler.process(speechIn, 48000, 16000)
        val speechRms = sqrt(speechOut.map { it * it }.average()).toFloat()

        resampler.reset()
        val highIn = sineChunk(4800, 16000.0, 48000, 0.5f) // pure alias frequency for 16k output
        val highOut = resampler.process(highIn, 48000, 16000)
        val highRms = sqrt(highOut.map { it * it }.average()).toFloat()

        assertTrue("Speech RMS ($speechRms) should stay strong", speechRms > 0.25f)
        assertTrue("Aliased 16kHz RMS ($highRms) should be strongly attenuated", highRms < 0.05f)
    }

    @Test
    fun `5_1 downmix prioritizes center dialogue and ignores LFE`() {
        // 5.1 layout: L=0, R=1, C=2, LFE=3, Ls=4, Rs=5
        val centerOnly = floatArrayOf(0f, 0f, 1.0f, 0f, 0f, 0f)
        val lfeOnly = floatArrayOf(0f, 0f, 0f, 1.0f, 0f, 0f)
        assertEquals(0.70f, PlayerAudioTap.downmixFrame(centerOnly, 6), 0.001f)
        assertEquals(0.0f, PlayerAudioTap.downmixFrame(lfeOnly, 6), 0.001f)
    }

    @Test
    fun `library store round-trips extension provider entry`() {
        val entry = ProviderEntry(
            id = "anime/123",
            title = "葬送的芙莉莲",
            subtitle = "全28话",
            poster = "https://img.example/1.jpg",
            backdrop = "https://img.example/bg.jpg",
            desc = "魔王讨伐之后的故事",
            rating = 9.4,
            year = "2023",
            group = "番剧",
            type = "series",
            extra = "ext_payload_42",
            kind = MediaKind.VIDEO,
        )
        val key = LibraryStore.providerKey("ext:AniyomiDemo", entry.id)
        val json = LibraryStore.encodeProviderEntry(entry)
        val entity = MediaItemEntity(
            id = key,
            kind = entry.kind.name,
            title = entry.title,
            subtitle = entry.subtitle,
            poster = entry.poster,
            backdrop = entry.backdrop,
            description = entry.desc,
            rating = entry.rating,
            year = entry.year,
            author = entry.author,
            sourceKey = "prov:ext:AniyomiDemo",
            payload = json,
        )
        val restored = LibraryStore.toProviderRef(entity)
        assertNotNull(restored)
        assertEquals("ext:AniyomiDemo", restored!!.first)
        assertEquals(entry, restored.second)
    }

    @Test
    fun `media home cache does not overwrite complete snapshot with smaller partial snapshot`() {
        MediaHomeCache.invalidate()
        val item = CmsApi.Item("tmdb:1", "测试影片", null, null, "2025", null, "电影", null, emptyList())
        val fullRails = listOf(
            HomeRail("本周热门", listOf(item)),
            HomeRail("正在热映", listOf(item)),
            HomeRail("高分电影", listOf(item)),
        )
        MediaHomeCache.put(MediaHomeCache.TMDB_CACHE_KEY, item, fullRails, complete = true)
        MediaHomeCache.put(MediaHomeCache.TMDB_CACHE_KEY, item, listOf(HomeRail("本周热门", listOf(item))), complete = false)

        val snap = MediaHomeCache.take(MediaHomeCache.TMDB_CACHE_KEY)
        assertNotNull(snap)
        assertTrue(snap!!.complete)
        assertEquals(3, snap.rails.size)
        MediaHomeCache.invalidate()
    }
}
