package com.aiotvlauncher

import com.aiotvlauncher.data.providers.LiveSpeedTester
import com.aiotvlauncher.data.store.LocalAdbClient
import com.aiotvlauncher.feature.player.SeekThumbnailExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class FixesV628Test {

    @Test
    fun stripFakeTsPrefixRemovesDisguisedPngHeader() {
        val fakeHeader = ByteArray(113) { idx -> (idx % 17 + 1).toByte() }
        val tsBody = ByteArray(188 * 4) { 0x11 }
        tsBody[0] = 0x47
        tsBody[188] = 0x47
        tsBody[376] = 0x47
        tsBody[564] = 0x47
        val combined = fakeHeader + tsBody

        val stripped = SeekThumbnailExtractor.stripFakeTsPrefix(combined)
        assertEquals(tsBody.size, stripped.size)
        assertEquals(0x47.toByte(), stripped[0])
        assertEquals(0x47.toByte(), stripped[188])
        assertEquals(0x47.toByte(), stripped[376])
    }

    @Test
    fun parseM3u8SupportsExtXMapAndMasterWithoutBandwidth() {
        val masterNoBw = """
            #EXTM3U
            #EXT-X-STREAM-INF:RESOLUTION=1280x720
            sub/playlist.m3u8
        """.trimIndent()
        val parsedMaster = SeekThumbnailExtractor.parseM3u8("https://v.example.com/a/master.m3u8", masterNoBw)
        assertEquals("https://v.example.com/a/sub/playlist.m3u8", parsedMaster.variantUrl)

        val fmp4 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            chunk_0.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsedFmp4 = SeekThumbnailExtractor.parseM3u8("https://v.example.com/vod/index.m3u8", fmp4)
        assertEquals(1, parsedFmp4.segments.size)
        assertEquals("https://v.example.com/vod/init.mp4", parsedFmp4.segments[0].initUrl)
        assertEquals("https://v.example.com/vod/chunk_0.m4s", parsedFmp4.segments[0].url)
    }

    @Test
    fun localAdbRsaPublicKeyStructMatchesAndroidSpec() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val pub = kpg.generateKeyPair().public as RSAPublicKey

        val struct = LocalAdbClient.encodeAndroidRsaStruct(pub)
        assertEquals(524, struct.size)

        val bb = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.int
        val n0inv = bb.int
        val n0 = bb.int
        assertEquals(64, len)
        // 验证 Montgomery 常量：(n0 * n0inv) mod 2^32 == 2^32 - 1 (即 -1 mod 2^32)
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0Unsigned = BigInteger.valueOf(n0.toLong() and 0xFFFFFFFFL)
        val invUnsigned = BigInteger.valueOf(n0inv.toLong() and 0xFFFFFFFFL)
        assertEquals(r32.subtract(BigInteger.ONE), n0Unsigned.multiply(invUnsigned).mod(r32))

        bb.position(520)
        assertEquals(pub.publicExponent.toInt(), bb.int)
    }

    @Test
    fun liveSpeedTesterEvaluatesHlsDirectAndHtmlSamples() {
        val m3u8Bytes = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:4.0,\nseg0.ts\n".toByteArray()
        assertTrue(LiveSpeedTester.evaluateProbeSample(true, "application/vnd.apple.mpegurl", m3u8Bytes, m3u8Bytes.size))

        val htmlBytes = "<!DOCTYPE html><html><body>404 Not Found</body></html>".toByteArray()
        assertFalse(LiveSpeedTester.evaluateProbeSample(true, "application/vnd.apple.mpegurl", htmlBytes, htmlBytes.size))
        assertFalse(LiveSpeedTester.evaluateProbeSample(false, "application/octet-stream", htmlBytes, htmlBytes.size))

        val tsBytes = ByteArray(188) { 0x22 }.also { it[0] = 0x47 }
        assertTrue(LiveSpeedTester.evaluateProbeSample(false, "video/mp2t", tsBytes, tsBytes.size))
        assertFalse(LiveSpeedTester.evaluateProbeSample(true, "video/mp2t", tsBytes, tsBytes.size))
    }
}
