package com.aiotvlauncher.data.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicStreamValidatorTest {

    @Test
    fun rejectsHtmlJsonAndShortTrialStreams() {
        assertFalse(
            MusicStreamValidator.isAcceptableProbe(
                code = 200,
                contentType = "text/html; charset=utf-8",
                headers = mapOf("content-length" to "12500"),
                expectedDurationMs = 269_000L,
            ),
        )
        assertFalse(
            MusicStreamValidator.isAcceptableProbe(
                code = 200,
                contentType = "application/json",
                headers = mapOf("content-length" to "256"),
                expectedDurationMs = 269_000L,
            ),
        )
        // 30 秒试听片段约 480KB
        assertFalse(
            MusicStreamValidator.isAcceptableProbe(
                code = 206,
                contentType = "audio/mpeg",
                headers = mapOf("content-range" to "bytes 0-1023/481115"),
                expectedDurationMs = 269_000L,
            ),
        )
        assertFalse(
            MusicStreamValidator.isAcceptableProbe(
                code = 521,
                contentType = "audio/mpeg",
                headers = emptyMap(),
                expectedDurationMs = 269_000L,
            ),
        )
    }

    @Test
    fun acceptsFullAudioAndMethodNotAllowedFallback() {
        assertEquals(
            10_790_000L,
            MusicStreamValidator.parseTotalBytes(mapOf("content-range" to "bytes 0-1023/10790000")),
        )
        assertTrue(
            MusicStreamValidator.isAcceptableProbe(
                code = 206,
                contentType = "audio/mpeg",
                headers = mapOf("content-range" to "bytes 0-1023/10790000"),
                expectedDurationMs = 269_000L,
            ),
        )
        assertTrue(
            MusicStreamValidator.isAcceptableProbe(
                code = 200,
                contentType = "audio/x-flac",
                headers = mapOf("content-length" to "55400000"),
                expectedDurationMs = 269_000L,
            ),
        )
        // 老旧 CDN 不支持 HEAD 返回 405 时不误杀
        assertTrue(
            MusicStreamValidator.isAcceptableProbe(
                code = 405,
                contentType = "",
                headers = emptyMap(),
                expectedDurationMs = 269_000L,
            ),
        )
    }
}
