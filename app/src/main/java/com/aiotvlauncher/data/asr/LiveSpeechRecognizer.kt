package com.aiotvlauncher.data.asr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.plugin.FeaturePluginManager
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
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 实时语音字幕识别：
 * - 云端语音识别（`startCloud`）：内置于主壳，0 体积、免插件，支持硅基流动免费 SenseVoiceSmall 等；
 * - 本地离线语音识别（`start`）：核心 `sherpa-onnx` 原生运行库已剥离至独立插件 `official.asr`，
 *   按需通过 [FeaturePluginManager.loadPluginClassLoaderSync] 动态加载桥接，彻底释放主壳 9.4MB 体积。
 */
class LiveSpeechRecognizer(private val context: Context) {

    private var sessionScope: CoroutineScope? = null
    private var audioChannel = Channel<FloatArray>(Channel.BUFFERED)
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

    /** 本地离线语音识别（需安装 `official.asr` 离线语音字幕插件）。 */
    fun start(langCode: String, callback: Callback): Result<Unit> {
        var streamingBridge: StreamingBridgeHandle? = null
        var offlineBridge: OfflineBridgeHandle? = null
        return runCatching {
            if (running) return Result.success(Unit)
            if (!FeaturePluginManager.hasInstalledPlugin(ASR_PLUGIN_ID)) {
                error("离线语音字幕需先在「设置 → 界面与桌面 → 功能插件」安装「离线语音字幕」插件（或切换为云端语音识别）")
            }
            val dir = AsrModelCatalog.specDir(context, langCode)
                ?: error("不支持的语种：$langCode")
            if (!AsrModelCatalog.isReady(context, langCode)) {
                error("语言包未下载或不完整，请先在设置页下载")
            }

            val loader = FeaturePluginManager.loadPluginClassLoaderSync(context, ASR_PLUGIN_ID)
                .getOrElse { err -> error("加载离线语音字幕插件失败：${err.message}") }
            val bridgeClass = loader.loadClass(BRIDGE_CLASS)

            offlineMode = File(dir, "encoder_model.ort").exists()
            if (offlineMode) {
                val createMethod = bridgeClass.getMethod("createOffline", String::class.java, Int::class.javaPrimitiveType)
                val sessionObj = createMethod.invoke(null, dir.absolutePath, PlayerAudioTap.TARGET_RATE)
                    ?: error("离线识别器初始化失败")
                offlineBridge = OfflineBridgeHandle(sessionObj)
            } else {
                val createMethod = bridgeClass.getMethod("createStreaming", String::class.java)
                val sessionObj = createMethod.invoke(null, dir.absolutePath)
                    ?: error("流式识别器初始化失败")
                streamingBridge = StreamingBridgeHandle(sessionObj)
            }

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

            val activeStreaming = streamingBridge
            val activeOffline = offlineBridge
            decodeJob = scope.launch {
                try {
                    if (offlineMode) {
                        decodeLoopOffline(channel, activeOffline, langCode, callback)
                    } else {
                        decodeLoopStreaming(channel, activeStreaming, langCode, callback)
                    }
                } finally {
                    runCatching { activeStreaming?.release() }
                    runCatching { activeOffline?.release() }
                }
            }
            Log.w(
                TAG,
                "离线插件语音识别已启动（${if (offlineMode) "离线分段" else "流式"}，official.asr）：$langCode",
            )
            Unit
        }.onFailure {
            running = false
            PlayerAudioTap.unsubscribe()
            runCatching { streamingBridge?.release() }
            runCatching { offlineBridge?.release() }
        }
    }

    private suspend fun decodeLoopStreaming(
        channel: Channel<FloatArray>,
        handle: StreamingBridgeHandle?,
        langCode: String,
        callback: Callback,
    ) {
        if (handle == null) return
        var lastText = ""
        while (running && kotlinx.coroutines.currentCoroutineContext().isActive) {
            val samples = channel.receiveCatching().getOrNull() ?: break
            if (flushRequested.getAndSet(false)) {
                handle.reset()
                lastText = ""
            }
            val (rawText, endpoint) = handle.acceptAndDecode(samples, PlayerAudioTap.TARGET_RATE)
            val cleaned = AsrTextFilter.clean(rawText, langCode)
            if (cleaned != null && cleaned != lastText) {
                lastText = cleaned
                try { callback.onResult(lastText, false) } catch (e: Exception) { Log.w(TAG, "回调异常：${e.message}") }
            }
            if (endpoint) {
                if (lastText.isNotBlank()) {
                    try { callback.onResult(lastText, true) } catch (e: Exception) { Log.w(TAG, "回调异常：${e.message}") }
                }
                handle.reset()
                lastText = ""
            }
        }
    }

    private suspend fun decodeLoopOffline(
        channel: Channel<FloatArray>,
        handle: OfflineBridgeHandle?,
        langCode: String,
        callback: Callback,
    ) {
        if (handle == null) return
        val segmenter = OfflineVadSegmenter(sampleRate = PlayerAudioTap.TARGET_RATE)
        val segments = Channel<FloatArray>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        coroutineScope {
            val worker = launch(Dispatchers.Default) {
                for (pcm in segments) {
                    if (!running) break
                    val safePcm = if (pcm.size > MAX_OFFLINE_SAMPLES) pcm.copyOf(MAX_OFFLINE_SAMPLES) else pcm
                    val raw = runCatching { handle.recognize(safePcm, PlayerAudioTap.TARGET_RATE) }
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

    fun stop() {
        running = false
        PlayerAudioTap.unsubscribe()
        audioChannel.close()
        decodeJob?.cancel(); decodeJob = null
        sessionScope?.cancel(); sessionScope = null
        Log.w(TAG, "语音识别已停止")
    }

    private class StreamingBridgeHandle(private val target: Any) {
        private val acceptMethod: Method =
            target.javaClass.getMethod("acceptAndDecode", FloatArray::class.java, Int::class.javaPrimitiveType)
        private val resetMethod: Method = target.javaClass.getMethod("reset")
        private val releaseMethod: Method = target.javaClass.getMethod("release")

        fun acceptAndDecode(samples: FloatArray, sampleRate: Int): Pair<String, Boolean> {
            val arr = acceptMethod.invoke(target, samples, sampleRate) as? Array<*>
            val text = arr?.getOrNull(0) as? String ?: ""
            val endpoint = arr?.getOrNull(1) as? Boolean ?: false
            return text to endpoint
        }

        fun reset() {
            resetMethod.invoke(target)
        }

        fun release() {
            releaseMethod.invoke(target)
        }
    }

    private class OfflineBridgeHandle(private val target: Any) {
        private val recognizeMethod: Method =
            target.javaClass.getMethod("recognize", FloatArray::class.java, Int::class.javaPrimitiveType)
        private val releaseMethod: Method = target.javaClass.getMethod("release")

        fun recognize(samples: FloatArray, sampleRate: Int): String? =
            recognizeMethod.invoke(target, samples, sampleRate) as? String

        fun release() {
            releaseMethod.invoke(target)
        }
    }

    companion object {
        private const val TAG = "LiveASR"
        const val ASR_PLUGIN_ID = "official.asr"
        private const val BRIDGE_CLASS = "com.aiotvlauncher.plugin.asr.SherpaOfflineBridge"
        /** Moonshine v2 超过 ~9.27s 会触发 ONNX BroadcastIterator 异常；7.0s 硬上限保底。 */
        private const val MAX_OFFLINE_SAMPLES = 7 * PlayerAudioTap.TARGET_RATE
    }
}
