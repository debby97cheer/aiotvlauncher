package com.aiotvlauncher.data.bili

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

class BiliDanmakuAndDashTest {

    @Test
    fun parseLargeXmlLinearlyWithoutRegexAndStripHtml() {
        val sb = StringBuilder(256 * 1024)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i><chatid>12345</chatid>")
        for (i in 0 until 3000) {
            val sec = i * 0.5
            val mode = if (i % 10 == 0) 5 else 1
            sb.append("<d p=\"$sec,$mode,25,16777215,1700000000,0,abcd,1\">")
            sb.append("<b>第${i}条</b> &amp; &lt;测试&gt;")
            sb.append("</d>")
        }
        sb.append("<d p=\"bad,1,25,16777215\">忽略无效时间</d>")
        sb.append("<d p=\"12.5,1,25,16777215\">   </d>")
        sb.append("</i>")

        val list = BiliDanmakuApi.parse(sb.toString())
        assertEquals(3000, list.size)
        assertEquals(0L, list.first().timeMs)
        assertEquals("第0条 & <测试>", list.first().text)
        assertEquals(5, list.first().mode)
        assertEquals(0xFFFFFFFF.toInt(), list.first().color)
        assertEquals(1499_500L, list.last().timeMs)

        val sampled = BiliDanmakuApi.sampleUniformly(list, 500)
        assertEquals(500, sampled.size)
        assertEquals(0L, sampled.first().timeMs)
        assertTrue(sampled.last().timeMs > 1_400_000L)
    }

    @Test
    fun decompressSupportsRawDeflateAndGzip() {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><i><d p=\"1.5,1,25,16777215\">你好世界</d></i>"
        val rawBytes = xml.toByteArray(Charsets.UTF_8)

        // raw deflate (nowrap = true)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val out = ByteArrayOutputStream()
        try {
            deflater.setInput(rawBytes)
            deflater.finish()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
        } finally {
            deflater.end()
        }
        val decodedDeflate = BiliDanmakuApi.decompress(out.toByteArray())
        assertEquals(1, BiliDanmakuApi.parse(decodedDeflate).size)
        assertEquals("你好世界", BiliDanmakuApi.parse(decodedDeflate).first().text)

        // gzip
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(rawBytes) }
        val decodedGzip = BiliDanmakuApi.decompress(gzOut.toByteArray())
        assertEquals("你好世界", BiliDanmakuApi.parse(decodedGzip).first().text)
    }

    @Test
    fun dashMpdFallsBackToDashJsonDurationAndNeverEmitsPt0s() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "bili_dash_test_${System.nanoTime()}")
        tmpDir.mkdirs()
        try {
            val videoTrack = JSONObject()
                .put("id", 80)
                .put("baseUrl", "https://upos-sz-mirrorcos.bilivideo.com/v.m4s?a=1&b=2")
                .put("bandwidth", 2_000_000)
                .put("codecs", "avc1.640028")
                .put("mimeType", "video/mp4")
                .put("width", 1920)
                .put("height", 1080)
                .put("frameRate", "30")
                .put(
                    "SegmentBase",
                    JSONObject().put("Initialization", "0-935").put("indexRange", "936-5000")
                )

            // Case 1: caller passes durationMs=0, dashJson provides duration=180
            val withDashDur = JSONObject()
                .put("duration", 180)
                .put("video", JSONArray().put(videoTrack))
            val res1 = BiliDash.selectAndBuildMpd(withDashDur, 80, tmpDir, durationMs = 0L)
            val mpd1 = File(res1.mpdPath).readText(Charsets.UTF_8)
            assertTrue(mpd1.contains("mediaPresentationDuration=\"PT180S\""))

            // Case 2: both durationMs=0 and dashJson has no duration -> omit mediaPresentationDuration
            val withoutDur = JSONObject().put("video", JSONArray().put(videoTrack))
            val res2 = BiliDash.selectAndBuildMpd(withoutDur, 80, tmpDir, durationMs = 0L)
            val mpd2 = File(res2.mpdPath).readText(Charsets.UTF_8)
            assertFalse(mpd2.contains("PT0S"))
            assertFalse(mpd2.contains("mediaPresentationDuration"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
