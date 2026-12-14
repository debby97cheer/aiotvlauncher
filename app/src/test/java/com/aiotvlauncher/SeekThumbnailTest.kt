package com.aiotvlauncher

import com.aiotvlauncher.feature.player.SeekThumbnailExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekThumbnailTest {

    @Test
    fun parseMasterPlaylistPicksLowestBandwidthVariant() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            360p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            https://cdn.example.com/hls/720p.m3u8
        """.trimIndent()

        val parsed = SeekThumbnailExtractor.parseM3u8("https://cdn.example.com/vod/master.m3u8", master)
        assertEquals("https://cdn.example.com/vod/360p/index.m3u8", parsed.variantUrl)
        assertTrue(parsed.segments.isEmpty())
    }

    @Test
    fun parseMediaPlaylistHandlesRelativeUrlsAes128AndSequence() {
        val media = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-KEY:METHOD=AES-128,URI="enc.key",IV=0x0000000000000000000000000000000A
            #EXTINF:5.000,
            seg_0.ts
            #EXTINF:6.500,
            /abs/seg_1.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4.000,
            https://other.example.com/seg_2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = SeekThumbnailExtractor.parseM3u8("https://cdn.example.com/vod/360p/index.m3u8", media)
        assertNull(parsed.variantUrl)
        assertTrue(parsed.isEndList)
        assertEquals(3, parsed.segments.size)

        val s0 = parsed.segments[0]
        assertEquals(0, s0.index)
        assertEquals(0L, s0.startMs)
        assertEquals(5000L, s0.durationMs)
        assertEquals("https://cdn.example.com/vod/360p/seg_0.ts", s0.url)
        assertEquals("https://cdn.example.com/vod/360p/enc.key", s0.keyUrl)
        assertEquals("0x0000000000000000000000000000000A", s0.ivHex)
        assertEquals(10L, s0.mediaSequence)

        val s1 = parsed.segments[1]
        assertEquals(5000L, s1.startMs)
        assertEquals(6500L, s1.durationMs)
        assertEquals("https://cdn.example.com/abs/seg_1.ts", s1.url)
        assertEquals("https://cdn.example.com/vod/360p/enc.key", s1.keyUrl)
        assertEquals(11L, s1.mediaSequence)

        val s2 = parsed.segments[2]
        assertEquals(11500L, s2.startMs)
        assertEquals(4000L, s2.durationMs)
        assertEquals("https://other.example.com/seg_2.ts", s2.url)
        assertNull(s2.keyUrl)
        assertNull(s2.ivHex)
        assertEquals(12L, s2.mediaSequence)
    }

    @Test
    fun parseMediaPlaylistWithoutEndListMarksEndListFalse() {
        val live = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            live_1.ts
            #EXTINF:4.0,
            live_2.ts
        """.trimIndent()

        val parsed = SeekThumbnailExtractor.parseM3u8("https://live.example.com/stream.m3u8", live)
        assertFalse(parsed.isEndList)
        assertEquals(2, parsed.segments.size)
    }

    @Test
    fun findSegmentAtBinarySearchesBoundariesAccurately() {
        val segs = listOf(
            SeekThumbnailExtractor.HlsSegment(0, 0L, 4000L, "https://x/0.ts"),
            SeekThumbnailExtractor.HlsSegment(1, 4000L, 6000L, "https://x/1.ts"),
            SeekThumbnailExtractor.HlsSegment(2, 10000L, 5000L, "https://x/2.ts"),
        )

        assertNull(SeekThumbnailExtractor.findSegmentAt(emptyList(), 1000L))
        assertEquals(0, SeekThumbnailExtractor.findSegmentAt(segs, 0L)?.index)
        assertEquals(0, SeekThumbnailExtractor.findSegmentAt(segs, 3999L)?.index)
        assertEquals(1, SeekThumbnailExtractor.findSegmentAt(segs, 4000L)?.index)
        assertEquals(1, SeekThumbnailExtractor.findSegmentAt(segs, 9999L)?.index)
        assertEquals(2, SeekThumbnailExtractor.findSegmentAt(segs, 10000L)?.index)
        assertEquals(2, SeekThumbnailExtractor.findSegmentAt(segs, 99999L)?.index)
        assertNotNull(SeekThumbnailExtractor.findSegmentAt(segs, 5000L))
    }
}
