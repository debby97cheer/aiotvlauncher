package com.aiotvlauncher

import com.aiotvlauncher.data.asr.CloudAsrClient
import com.aiotvlauncher.data.asr.OfflineVadSegmenter
import com.aiotvlauncher.data.net.PlaybackHttp
import com.aiotvlauncher.data.translate.TranslationEngine
import com.aiotvlauncher.data.translate.TranslationPrefs
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class TranslationEngineTest {

    @Test
    fun normalizeOpenAiEndpointHandlesAllCommonBaseUrls() {
        assertEquals(
            "https://api.siliconflow.cn/v1/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://api.siliconflow.cn/v1"),
        )
        assertEquals(
            "https://api.siliconflow.cn/v1/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://api.siliconflow.cn/v1/"),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://open.bigmodel.cn/api/paas/v4"),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://api.deepseek.com"),
        )
        assertEquals(
            "https://custom.example.com/openai/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("https://custom.example.com/openai/chat/completions"),
        )
        assertEquals(
            "http://192.168.1.10:8080/v1/chat/completions",
            TranslationEngine.normalizeOpenAiEndpoint("http://192.168.1.10:8080"),
        )
    }

    @Test
    fun isLocalEndpointDetectsLanAndTailscaleHosts() {
        assertTrue(TranslationEngine.isLocalEndpoint("http://127.0.0.1:8080/v1/chat/completions"))
        assertTrue(TranslationEngine.isLocalEndpoint("http://localhost:11434/v1/chat/completions"))
        assertTrue(TranslationEngine.isLocalEndpoint("http://192.168.1.50:8080/v1/chat/completions"))
        assertTrue(TranslationEngine.isLocalEndpoint("http://100.97.2.15:8080/v1/chat/completions"))
        assertFalse(TranslationEngine.isLocalEndpoint("https://api.siliconflow.cn/v1/chat/completions"))
        assertFalse(TranslationEngine.isLocalEndpoint("https://open.bigmodel.cn/api/paas/v4/chat/completions"))
    }

    @Test
    fun buildOpenAiPayloadRespectsContextWindowAndCantoneseAndHunyuanMt() {
        val history = listOf(
            TranslationEngine.ContextTurn("Line 1", "第一句"),
            TranslationEngine.ContextTurn("Line 2", "第二句"),
            TranslationEngine.ContextTurn("Line 3", "第三句"),
            TranslationEngine.ContextTurn("Line 4", "第四句"),
        )

        // 通用模型：带 system + user，裁剪到最近 2 句上下文
        val chatJson = JSONObject(
            TranslationEngine.buildOpenAiPayload(
                text = "未呀，一阵落街买个外卖算啦。",
                from = "yue",
                to = "zh-CN",
                model = "glm-4-flash",
                contextHistory = history,
                maxContextTurns = 2,
            )
        )
        assertEquals("glm-4-flash", chatJson.getString("model"))
        val chatMsgs = chatJson.getJSONArray("messages")
        assertEquals(2, chatMsgs.length())
        assertEquals("system", chatMsgs.getJSONObject(0).getString("role"))
        assertTrue(chatMsgs.getJSONObject(0).getString("content").contains("粤语"))
        val userText = chatMsgs.getJSONObject(1).getString("content")
        assertFalse(userText.contains("第一句"))
        assertFalse(userText.contains("第二句"))
        assertTrue(userText.contains("第三句"))
        assertTrue(userText.contains("第四句"))
        assertTrue(userText.contains("未呀，一阵落街买个外卖算啦。"))

        // 上下文设为 0 时不附带前文参考
        val noCtxJson = JSONObject(
            TranslationEngine.buildOpenAiPayload(
                text = "Hello there",
                from = "en",
                to = "zh-CN",
                model = "qwen-turbo",
                contextHistory = history,
                maxContextTurns = 0,
            )
        )
        assertFalse(noCtxJson.getJSONArray("messages").getJSONObject(1).getString("content").contains("前文参考"))

        // 混元翻译专用模型（Hunyuan-MT / HY-MT）：单 user 指令格式
        val mtJson = JSONObject(
            TranslationEngine.buildOpenAiPayload(
                text = "もう少しだけ片付けてから行くよ。",
                from = "ja",
                to = "zh-CN",
                model = "tencent/Hunyuan-MT-7B",
                contextHistory = history.takeLast(1),
                maxContextTurns = 3,
            )
        )
        val mtMsgs = mtJson.getJSONArray("messages")
        assertEquals(1, mtMsgs.length())
        assertEquals("user", mtMsgs.getJSONObject(0).getString("role"))
        val mtPrompt = mtMsgs.getJSONObject(0).getString("content")
        assertTrue(mtPrompt.contains("日语"))
        assertTrue(mtPrompt.contains("简体中文"))
        assertTrue(mtPrompt.contains("第四句"))
    }

    @Test
    fun parseOpenAiResponseAndCleanLlmTranslationStripArtifacts() {
        val okBody = """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": "<think>分析语境...</think>\n译文：“算我一个，十分钟后到。”"
                  }
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            "算我一个，十分钟后到。",
            TranslationEngine.parseOpenAiResponse(200, okBody, "Count me in, I'll be there in ten."),
        )

        // 原文自带引号时保留引号
        assertEquals(
            "“马上来”",
            TranslationEngine.cleanLlmTranslation("“马上来”", "“Coming right up”"),
        )

        // 代码块与「原文/译文」两行格式
        assertEquals(
            "再收拾一下我就过去。",
            TranslationEngine.cleanLlmTranslation("```text\n原文：もう少し\n译文：再收拾一下我就过去。\n```"),
        )

        // 错误码提取 OpenAI error.message
        val errBody = """{"error":{"message":"Invalid API key provided"}}"""
        val err = runCatching { TranslationEngine.parseOpenAiResponse(401, errBody) }.exceptionOrNull()
        assertTrue(err?.message.orEmpty().contains("401"))
        assertTrue(err?.message.orEmpty().contains("Invalid API key provided"))
    }

    @Test
    fun translationPrefsMasksApiKeyAndProvidesPresets() {
        assertEquals("未设置（点击填写）", TranslationPrefs.maskApiKey(""))
        assertEquals("已设置（****）", TranslationPrefs.maskApiKey("short"))
        assertEquals("sk-1…7890", TranslationPrefs.maskApiKey("sk-1234567890"))
        assertTrue(TranslationPrefs.AiPreset.entries.any { it.model == "tencent/Hunyuan-MT-7B" })
        assertTrue(TranslationPrefs.AiPreset.entries.any { it.model == "Qwen/Qwen3-30B-A3B-Instruct-2507" })
        assertTrue(TranslationPrefs.AiPreset.entries.any { it.model == "Qwen/Qwen2.5-7B-Instruct" })
        assertTrue(TranslationPrefs.AiPreset.entries.any { it.model == "glm-4-flash" })
        assertEquals(
            TranslationPrefs.CloudAsrPreset.SENSEVOICE,
            TranslationPrefs.CloudAsrPreset.matchByModel("FunAudioLLM/SenseVoiceSmall"),
        )
        assertEquals(
            TranslationPrefs.CloudAsrPreset.XINGCHEN_ULTRA,
            TranslationPrefs.CloudAsrPreset.matchByModel("XingChenAGI/XingChenASR-V3.2-Ultra"),
        )
        assertTrue(TranslationPrefs.CloudAsrPreset.entries.any { it.model == "XingChenAGI/XingChenASR-Diarize-V3.0" })
        assertTrue(TranslationPrefs.CloudAsrPreset.entries.any { it.model == "XingChenAGI/XingChenGSR-V1.0" })
        assertTrue(TranslationPrefs.CloudAsrPreset.entries.any { it.model == "XingChenAGI/XingChenASR-V3.2" })
    }

    @Test
    fun cloudAsrNormalizesEndpointEncodesWavAndStripsSenseVoiceTags() {
        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            CloudAsrClient.normalizeEndpoint("https://api.siliconflow.cn/v1"),
        )
        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            CloudAsrClient.normalizeEndpoint("https://api.siliconflow.cn/v1/chat/completions"),
        )
        assertEquals("FunAudioLLM/SenseVoiceSmall", CloudAsrClient.defaultModelFor("https://api.siliconflow.cn/v1"))
        assertNull(CloudAsrClient.defaultModelFor("https://api.deepseek.com/v1"))

        val wav = CloudAsrClient.encodeWav16kMono(floatArrayOf(0f, 0.5f, -0.5f, 1.0f))
        assertEquals(44 + 8, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))

        val parsed = CloudAsrClient.parseResponse(
            200,
            """{"text":"<|ja|><|NEUTRAL|><|Speech|><|woitn|>もう少しだけ待ってください。"}""",
        )
        assertEquals("もう少しだけ待ってください。", parsed)
    }

    @Test
    fun overseasHostClassificationAndCookieJarSharingForAniyomi() {
        assertEquals(
            PlaybackHttp.StreamRegion.OVERSEAS,
            PlaybackHttp.classifyStream("https://s5.maxstream.org/hls/abc/master.m3u8"),
        )
        assertEquals(
            PlaybackHttp.StreamRegion.OVERSEAS,
            PlaybackHttp.classifyStream("https://cdn.streamwish.to/v/123.m3u8"),
        )

        val originUrl = "https://maxstream.org/e/abc".toHttpUrl()
        val cookie = Cookie.Builder()
            .name("cf_clearance")
            .value("tok123")
            .domain("maxstream.org")
            .path("/")
            .expiresAt(System.currentTimeMillis() + 60_000L)
            .build()
        PlaybackHttp.extensionCookieJar.saveFromResponse(originUrl, listOf(cookie))
        val subCookies = PlaybackHttp.extensionCookieJar.loadForRequest("https://s5.maxstream.org/v/1.m3u8".toHttpUrl())
        assertTrue(subCookies.any { it.name == "cf_clearance" && it.value == "tok123" })
    }

    @Test
    fun offlineVadSoftSplitsContinuousSpeechBelowMoonshineLimit() {
        val vad = OfflineVadSegmenter(sampleRate = 16000)
        val speech = FloatArray(1600) { i -> (sin(2.0 * PI * 440.0 * i / 16000) * 0.25).toFloat() }
        val emitted = mutableListOf<FloatArray>()
        // 连续 15 秒无停顿语音/BGM，验证软切句持续产出且每段严格不超过 5.5s（避开 Moonshine 9.27s ONNX 维度崩溃）
        repeat(150) {
            vad.feed(speech)?.let { emitted.add(it) }
        }
        assertTrue("Continuous audio must emit at least 2 segments, got ${emitted.size}", emitted.size >= 2)
        for (seg in emitted) {
            assertNotNull(seg)
            assertTrue("Segment too long for Moonshine: ${seg.size} samples", seg.size <= 16000 * 6)
        }
    }
}
