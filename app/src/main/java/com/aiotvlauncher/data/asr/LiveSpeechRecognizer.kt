package com.aiotvlauncher.data.asr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 实时语音字幕识别：麦克风 → sherpa-onnx 在线 ASR → 文本回调。
 *
 * 全部用公开 API（sherpa-onnx Apache-2.0）从零编写。模型由 AsrModelCatalog 下载，
 * 本类不内置任何模型/第三方代码。录音线程只做 PCM 采集，识别在后台协程做，
 * 文本通过回调交回 UI（由调用方切主线程）。
 */
class LiveSpeechRecognizer(private val context: Context) {

    private var sessionScope: CoroutineScope? = null
    private var audioChannel = Channel<FloatArray>(Channel.BUFFERED)
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    /** 离线识别器（日语 moonshine 走这条路径）。 */
    private var offlineRecognizer: com.k2fsa.sherpa.onnx.OfflineRecognizer? = null
    /** 本次会话是否使用离线分段识别。 */
    private var offlineMode = false
    private var decodeJob: Job? = null

    @Volatile private var running = false
    private val flushRequested = AtomicBoolean(false)

    /** 识别结果回调：text 为当前累计的识别文本，isEndpoint 表示一句话结束（可翻）。 */
    fun interface Callback {
        fun onResult(text: String, isEndpoint: Boolean)
    }

    val isRunning get() = running

    /** 兼容旧入口：当前走播放器音频旁路，不需要录音权限（保留供将来麦克风模式用）。 */
    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 云端语音识别模式（`/audio/transcriptions`，如硅基流动免费 SenseVoiceSmall）：
     * 完全不加载本地 ONNX 识别包，0ms 启动、零内存占用，用 VAD 切出有效人声段上传识别。
     */
    fun startCloud(
        langCode: String,
        cloudConfig: CloudAsrClient.Config,
        callback: Callback,
    ): Result<Unit> = runCatching {
        if (running) return Result.success(Unit)
        offlineMode = false
        val channel = Channel<FloatArray>(Channel.BUFFERED)
        audioChannel = channel
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sessionScope = scope
        running = true
        flushRequested.set(false)
        PlayerAudioTap.subscribe(
            l = { samples -> if (running) channel.trySend(samples) },
            onFlush = { flushRequested.set(true) },
        )
        decodeJob = scope.launch {
            decodeLoopCloud(channel, langCode, cloudConfig, callback)
        }
        Log.w(TAG, "云端语音识别已启动（免本地包，model=${cloudConfig.model}，lang=$langCode）")
        Unit
    }.onFailure {
        running = false
        PlayerAudioTap.unsubscribe()
    }

    /** 云端识别循环：VAD 切句（1–5.5s 有效语音）→ 后台 IO 上传识别 → 文本回调。 */
    private suspend fun decodeLoopCloud(
        channel: Channel<FloatArray>,
        langCode: String,
        cloudConfig: CloudAsrClient.Config,
        callback: Callback,
    ) {
        val segmenter = OfflineVadSegmenter(sampleRate = PlayerAudioTap.TARGET_RATE)
        val segments = Channel<FloatArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        coroutineScope {
            val worker = launch(Dispatchers.IO) {
                for (pcm in segments) {
                    if (!running) break
                    val raw = runCatching { CloudAsrClient.transcribe(pcm, langCode, cloudConfig) }
                        .onFailure { Log.w(TAG, "云端识别失败：${it.message}") }
                        .getOrNull()
                    val cleaned = AsrTextFilter.clean(raw, langCode)
                    if (cleaned != null && running) {
                        try {
                            callback.onResult(cleaned, true)
                        } catch (e: Exception) {
                            Log.w(TAG, "回调异常：${e.message}")
                        }
                    }
                }
            }
            try {
                while (running && kotlinx.coroutines.currentCoroutineContext().isActive) {
                    val samples = channel.receiveCatching().getOrNull() ?: break
                    if (flushRequested.getAndSet(false)) {
                        segmenter.reset()
                    }
                    val ready = segmenter.feed(samples)
                    if (ready != null) {
                        segments.trySend(ready)
                    }
                }
            } finally {
                segments.close()
                worker.join()
            }
        }
    }

    fun start(langCode: String, callback: Callback): Result<Unit> {
        var localRecognizer: OnlineRecognizer? = null
        var localStream: OnlineStream? = null
        var localOffline: OfflineRecognizer? = null
        return runCatching {
            if (running) return Result.success(Unit)
            val dir = AsrModelCatalog.specDir(context, langCode)
                ?: error("不支持的语种：$langCode")
            if (!AsrModelCatalog.isReady(context, langCode)) error("语言包未下载或不完整，请先在设置页下载")

            // 两条识别路径，按模型文件类型自动选择：
            //  - 流式（zipformer-ctc / transducer）：普通话、粤语、英语，边听边出字；
            //  - 离线（moonshine，.ort 文件）：日语。离线模型不能边听边解码，
            //    改用「按静音切句 + 整句识别」，仍然能实时出字幕，只是延迟到句子结束。
            offlineMode = File(dir, "encoder_model.ort").exists()
            if (offlineMode) {
                localOffline = buildOfflineRecognizer(dir)
                offlineRecognizer = localOffline
            } else {
                localRecognizer = buildRecognizer(dir, langCode)
                localStream = localRecognizer.createStream()
                recognizer = localRecognizer
                stream = localStream
            }
            val channel = Channel<FloatArray>(Channel.BUFFERED)
            audioChannel = channel
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            sessionScope = scope
            running = true

            // 音频来源：播放器解码后的 PCM 旁路（PlayerAudioTap 已混成 mono 并重采样到 16k）。
            // 不用麦克风：拿到的是干净的一手音频，且无需 RECORD_AUDIO 权限。
            flushRequested.set(false)
            PlayerAudioTap.subscribe(
                l = { samples -> if (running) channel.trySend(samples) },
                onFlush = { flushRequested.set(true) },
            )

            // native 对象必须在退出解码循环后的同一协程 finally 中释放，
            // 绝不能在主线程 stop() 时与后台 JNI decode() 并发释放（会导致 SIGSEGV）。
            decodeJob = scope.launch {
                try {
                    if (offlineMode) {
                        decodeLoopOffline(channel, localOffline, langCode, callback)
                    } else {
                        decodeLoopStreaming(channel, localRecognizer, localStream, langCode, callback)
                    }
                } finally {
                    runCatching { localStream?.release() }
                    runCatching { localRecognizer?.release() }
                    runCatching { localOffline?.release() }
                }
            }
            Log.w(
                TAG,
                "语音识别已启动（${if (offlineMode) "离线分段" else "流式"}，播放器音频旁路，无需麦克风）：$langCode",
            )
            Unit
        }.onFailure {
            running = false
            PlayerAudioTap.unsubscribe()
            runCatching { localStream?.release() }
            runCatching { localRecognizer?.release() }
            runCatching { localOffline?.release() }
            stream = null
            recognizer = null
            offlineRecognizer = null
        }
    }

    /** 流式识别：每收到一块音频就喂进 OnlineStream，边听边出字。 */
    private suspend fun decodeLoopStreaming(
        channel: Channel<FloatArray>,
        r: OnlineRecognizer?,
        s: OnlineStream?,
        langCode: String,
        callback: Callback,
    ) {
        if (r == null || s == null) return
        var lastText = ""
        while (running && kotlinx.coroutines.currentCoroutineContext().isActive) {
            val samples = channel.receiveCatching().getOrNull() ?: break
            if (flushRequested.getAndSet(false)) {
                r.reset(s)
                lastText = ""
            }
            s.acceptWaveform(samples, PlayerAudioTap.TARGET_RATE)
            if (r.isReady(s)) r.decode(s)
            val result = r.getResult(s)
            val endpoint = r.isEndpoint(s)
            val cleaned = AsrTextFilter.clean(result.text, langCode)
            if (cleaned != null && cleaned != lastText) {
                lastText = cleaned
                try { callback.onResult(lastText, false) } catch (e: Exception) { Log.w(TAG, "回调异常：${e.message}") }
            }
            if (endpoint) {
                if (lastText.isNotBlank()) {
                    try { callback.onResult(lastText, true) } catch (e: Exception) { Log.w(TAG, "回调异常：${e.message}") }
                }
                r.reset(s)
                lastText = ""
            }
        }
    }

    /**
     * 离线识别（日语 moonshine）：严格 VAD 状态机切句 + 独立协程整句解码 + 幻觉过滤。
     *
     * 旧实现的三个根因：
     * 1. 静音帧也无条件塞进缓冲，并把尾部裁剪 clamp 到 minSamples，导致静音时每 0.5s
     *    送纯静音给 moonshine，稳定吐出「あ」「はい」（翻译成「啊」「是」）；
     * 2. 自适应 peak 只升不降，一声 BGM/音效后阈值永久抬高，整部片对白被当静音切碎；
     * 3. JNI 识别阻塞音频采集循环，丢帧进一步破坏语境。
     *
     * 现在把 VAD 分段（[OfflineVadSegmenter]）与 JNI 解码拆成两个并发子协程，
     * 只有真实包含 >=0.6s 语音能量的片段才会送进 moonshine，且过一遍 [AsrTextFilter]。
     */
    private suspend fun decodeLoopOffline(
        channel: Channel<FloatArray>,
        r: OfflineRecognizer?,
        langCode: String,
        callback: Callback,
    ) {
        if (r == null) return
        val segmenter = OfflineVadSegmenter(sampleRate = PlayerAudioTap.TARGET_RATE)
        val segments = Channel<FloatArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        coroutineScope {
            val worker = launch(Dispatchers.Default) {
                for (pcm in segments) {
                    if (!running) break
                    val raw = runCatching { recognizeOffline(r, pcm) }
                        .onFailure { Log.w(TAG, "离线识别失败：${it.message}") }
                        .getOrNull()
                    val cleaned = AsrTextFilter.clean(raw, langCode)
                    val durMs = pcm.size * 1000L / PlayerAudioTap.TARGET_RATE
                    if (cleaned != null && running) {
                        Log.i(TAG, "离线识别(${durMs}ms)：${cleaned.take(60)}")
                        try {
                            callback.onResult(cleaned, true)
                        } catch (e: Exception) {
                            Log.w(TAG, "回调异常：${e.message}")
                        }
                    } else if (!raw.isNullOrBlank()) {
                        Log.i(TAG, "离线识别已过滤(${durMs}ms)：${raw.take(40)}")
                    }
                }
            }
            try {
                while (running && kotlinx.coroutines.currentCoroutineContext().isActive) {
                    val samples = channel.receiveCatching().getOrNull() ?: break
                    if (flushRequested.getAndSet(false)) {
                        segmenter.reset()
                    }
                    val ready = segmenter.feed(samples)
                    if (ready != null) {
                        segments.trySend(ready)
                    }
                }
            } finally {
                segments.close()
                worker.join()
            }
        }
    }

    /** 整段音频识别一次（每次新建 stream，用完即释放；硬封顶 <= 7s 杜绝 Moonshine v2 维度广播异常）。 */
    private fun recognizeOffline(r: OfflineRecognizer, pcm: FloatArray): String? {
        val safePcm = if (pcm.size > MAX_OFFLINE_SAMPLES) {
            pcm.copyOf(MAX_OFFLINE_SAMPLES)
        } else {
            pcm
        }
        val s = r.createStream()
        return try {
            s.acceptWaveform(safePcm, PlayerAudioTap.TARGET_RATE)
            r.decode(s)
            r.getResult(s).text
        } finally {
            s.release()
        }
    }

    fun stop() {
        running = false
        PlayerAudioTap.unsubscribe()
        audioChannel.close()
        decodeJob?.cancel(); decodeJob = null
        sessionScope?.cancel(); sessionScope = null
        // 成员引用在此置空，底层 native 资源由 decodeJob 的 finally 在 JNI 退出后安全释放
        stream = null
        recognizer = null
        offlineRecognizer = null
        Log.w(TAG, "语音识别已停止")
    }

    /** 日语 moonshine 的离线识别器（encoder + merged decoder）。 */
    private fun buildOfflineRecognizer(dir: File): OfflineRecognizer {
        val file = { name: String -> File(dir, name).absolutePath }
        val model = com.k2fsa.sherpa.onnx.OfflineModelConfig(
            moonshine = com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig(
                preprocessor = "",
                encoder = file("encoder_model.ort"),
                uncachedDecoder = "",
                cachedDecoder = "",
                mergedDecoder = file("decoder_model_merged.ort"),
            ),
            tokens = file("tokens.txt"),
            numThreads = 2,
            debug = false,
        )
        return OfflineRecognizer(
            assetManager = null,
            config = com.k2fsa.sherpa.onnx.OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = PlayerAudioTap.TARGET_RATE, featureDim = 80),
                modelConfig = model,
            ),
        )
    }

    private fun buildRecognizer(dir: File, langCode: String): OnlineRecognizer {
        val file = { name: String -> File(dir, name).absolutePath }
        val exists = { name: String -> File(dir, name).exists() }
        // 日语的 moonshine 是离线（非流式）模型，在线识别器不支持；给出明确提示而不是崩溃。
        if (exists("encoder_model.ort")) {
            error("日语语言包为离线模型，当前实时识别暂不支持；可用其它语言或后续版本离线模式")
        }
        // 按存在的文件选择模型槽位；未使用的槽位给空配置（sherpa 要求非 null）。
        val zipformer = if (exists("model.int8.onnx")) {
            OnlineZipformer2CtcModelConfig(file("model.int8.onnx"))
        } else OnlineZipformer2CtcModelConfig("")
        val transducer = if (exists("encoder.onnx")) {
            OnlineTransducerModelConfig(
                encoder = file("encoder.onnx"), decoder = file("decoder.onnx"), joiner = file("joiner.onnx"),
            )
        } else OnlineTransducerModelConfig()

        val model = OnlineModelConfig(
            transducer = transducer,
            paraformer = com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig(),
            zipformer2Ctc = zipformer,
            neMoCtc = OnlineNeMoCtcModelConfig(),
            toneCtc = com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig(),
            tokens = file("tokens.txt"),
            numThreads = 2,
            debug = false,
        )
        return OnlineRecognizer(
            // 模型是从设备文件加载的，这里必须显式传 null。
            // 传 context.assets 会让 native 走 assets 分支，遇到绝对路径直接 abort
            // （"assetManager is NOT set to null" → "Read binary file failed" → 进程崩溃），
            // 且 C++ abort 无法被 Kotlin 的 try/catch 接住。真机实测踩到。
            assetManager = null,
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = model,
                enableEndpoint = true,
                decodingMethod = "greedy_search",
                // 字幕场景要「说完就切句」。sherpa 默认 rule2 要 1.2s 静音才算一句结束
                // （rule1 要 2.4s），听感上会明显滞后。这里压到 0.6s，并把最短话语
                // 长度降到 1.5s，让短语也能及时定稿。
                endpointConfig = com.k2fsa.sherpa.onnx.EndpointConfig(
                    rule1 = com.k2fsa.sherpa.onnx.EndpointRule(false, 1.5f, 0f),
                    rule2 = com.k2fsa.sherpa.onnx.EndpointRule(true, 0.6f, 1.5f),
                    rule3 = com.k2fsa.sherpa.onnx.EndpointRule(false, 0.4f, 12f),
                ),
            ),
        )
    }

    companion object {
        private const val TAG = "LiveASR"
        /** Moonshine v2 超过 ~9.27s 会触发 ONNX BroadcastIterator 异常；7.0s 硬上限保底。 */
        private const val MAX_OFFLINE_SAMPLES = 7 * PlayerAudioTap.TARGET_RATE
    }
}
