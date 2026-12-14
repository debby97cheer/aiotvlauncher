package com.aiotvlauncher.data.asr

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.TlsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容云端语音识别客户端（`/v1/audio/transcriptions`）。
 *
 * 当用户配置了支持语音识别的云端 API（如硅基流动免费的 `FunAudioLLM/SenseVoiceSmall`、
 * Groq `whisper-large-v3-turbo` 或 OpenAI `whisper-1`）时，直接把播放器旁路切出的
 * 16kHz 短语音片段上传识别，彻底免去下载与加载 70–162MB 本地离线识别包，
 * 实现零启动卡顿、零设备内存占用，并大幅提升影视/动漫/粤语对白识别准确度。
 */
object CloudAsrClient {

    private const val TAG = "CloudASR"

    data class Config(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
    )

    private val client: OkHttpClient by lazy {
        TlsCompat.builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** 根据 API Base URL 自动推断默认云端语音识别模型；不支持的平台返回 null。 */
    fun defaultModelFor(baseUrl: String): String? {
        val lower = baseUrl.trim().lowercase()
        return when {
            lower.contains("siliconflow.") -> "FunAudioLLM/SenseVoiceSmall"
            lower.contains("groq.com") -> "whisper-large-v3-turbo"
            lower.contains("openai.com") -> "whisper-1"
            else -> null
        }
    }

    /** 将用户填写的 Base URL（或完整 chat/completions 地址）规范化为 `/audio/transcriptions` 地址。 */
    fun normalizeEndpoint(baseUrl: String): String {
        var trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) error("未配置云端语音识别接口地址")
        if (trimmed.endsWith("/audio/transcriptions", ignoreCase = true)) return trimmed
        if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed = trimmed.dropLast("/chat/completions".length).trimEnd('/')
        }
        val versionSuffix = Regex("/v\\d+$", RegexOption.IGNORE_CASE)
        return if (versionSuffix.containsMatchIn(trimmed)) {
            "$trimmed/audio/transcriptions"
        } else {
            "$trimmed/v1/audio/transcriptions"
        }
    }

    /** 将 16kHz 单声道 float PCM 编码为标准 16-bit PCM WAV 字节数组。 */
    fun encodeWav16kMono(pcm: FloatArray, sampleRate: Int = PlayerAudioTap.TARGET_RATE): ByteArray {
        val dataSize = pcm.size * 2
        val totalSize = 44 + dataSize
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('R'.code.toByte()); buf.put('I'.code.toByte()); buf.put('F'.code.toByte()); buf.put('F'.code.toByte())
        buf.putInt(36 + dataSize)
        buf.put('W'.code.toByte()); buf.put('A'.code.toByte()); buf.put('V'.code.toByte()); buf.put('E'.code.toByte())
        buf.put('f'.code.toByte()); buf.put('m'.code.toByte()); buf.put('t'.code.toByte()); buf.put(' '.code.toByte())
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // AudioFormat = PCM
        buf.putShort(1) // NumChannels = 1 (mono)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2) // ByteRate = SampleRate * NumChannels * BitsPerSample/8
        buf.putShort(2) // BlockAlign
        buf.putShort(16) // BitsPerSample
        buf.put('d'.code.toByte()); buf.put('a'.code.toByte()); buf.put('t'.code.toByte()); buf.put('a'.code.toByte())
        buf.putInt(dataSize)
        for (sample in pcm) {
            val clamped = sample.coerceIn(-1f, 1f)
            val s = (clamped * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(s.toShort())
        }
        return buf.array()
    }

    /** 解析 `/audio/transcriptions` 响应并清洗 SenseVoice 情绪/语种特殊标记（如 `<|ja|><|NEUTRAL|>`）。 */
    fun parseResponse(code: Int, body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299) {
            val msg = root?.optJSONObject("error")?.optString("message").orEmpty()
                .ifBlank { root?.optString("message").orEmpty() }
                .ifBlank { body.trim().take(120) }
            error("云端语音识别 HTTP $code${if (msg.isNotBlank()) "（$msg）" else ""}")
        }
        val raw = root?.optString("text") ?: body.trim().trim('"')
        // 剥离 SenseVoice 等模型可能输出的控制标签 `<|ja|><|NEUTRAL|><|Speech|><|woitn|>`
        return raw.replace(Regex("<\\|[^|>]+\\|>"), "").trim()
    }

    /** 上传一段语音 PCM 到云端 OpenAI 兼容识别接口并返回识别原文。 */
    suspend fun transcribe(
        pcm: FloatArray,
        langCode: String,
        config: Config,
        sampleRate: Int = PlayerAudioTap.TARGET_RATE,
    ): String = withContext(Dispatchers.IO) {
        val endpoint = normalizeEndpoint(config.baseUrl)
        val model = config.model.trim().ifBlank { error("未配置云端语音识别模型名") }
        val wav = encodeWav16kMono(pcm, sampleRate)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "segment.wav",
                wav.toRequestBody("audio/wav".toMediaType()),
            )
            .addFormDataPart("model", model)
            .apply {
                // SenseVoiceSmall 自动检测中/粤/英/日/韩效果最好，不强传 language；
                // Whisper 类模型支持标准 ISO-639-1 语言码时附带 language 提高准确率。
                val isSenseVoice = model.contains("sensevoice", ignoreCase = true)
                val isoLang = when (langCode.lowercase()) {
                    "zh" -> "zh"
                    "en" -> "en"
                    "ja" -> "ja"
                    else -> null
                }
                if (!isSenseVoice && isoLang != null) {
                    addFormDataPart("language", isoLang)
                }
            }
            .build()

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(multipart)
            .header("Accept", "application/json")
        val key = config.apiKey.trim()
        if (key.isNotBlank()) {
            reqBuilder.header(
                "Authorization",
                if (key.startsWith("Bearer ", ignoreCase = true)) key else "Bearer $key",
            )
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val text = parseResponse(resp.code, body)
            Log.i(TAG, "云端识别 ok(${pcm.size * 1000 / sampleRate}ms, ${wav.size / 1024}KB): ${text.take(60)}")
            text
        }
    }
}
