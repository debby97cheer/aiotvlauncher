package com.aiotvlauncher.data.asr

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 从播放器音频管线直接取 PCM，**不录音、不需要麦克风权限**。
 *
 * 参考实现（TVBox 魔改版）的做法：在 ExoPlayer 的音频处理链上挂一个旁路，
 * 拿到解码后的 float PCM，重采样到 16kHz 再喂给语音识别。这样：
 *  - 拿到的是一手解码数据，没有外放/环境噪声，识别准确率远高于录喇叭；
 *  - 用户静音或戴耳机也能识别；
 *  - 不需要 RECORD_AUDIO 权限。
 *
 * 实现方式：一个恒等（透传）的 [AudioProcessor] 插到 [DefaultAudioSink] 的处理链里。
 * 数据照常流向扬声器，我们只旁路复制一份做识别，完全不影响播放。
 */
object PlayerAudioTap {

    private const val TAG = "AudioTap"

    /** 识别引擎统一吃 16kHz mono。 */
    const val TARGET_RATE = 16000

    /** 当前订阅者（同一时刻只允许一个识别会话，避免重复识别）。 */
    @Volatile
    private var listener: ((FloatArray) -> Unit)? = null

    /** 音频管线 flush / 重新配置回调（如拖动进度、切集），供识别器清空陈旧语音缓冲。 */
    @Volatile
    private var flushListener: (() -> Unit)? = null

    /** 跨音频块保留的重采样状态与同步锁。 */
    private val resampler = LinearResampler()
    private val resamplerLock = Any()

    /** 插到 DefaultAudioSink 的透传处理器，播放器创建时注入。 */
    val processor = Pcm16TapProcessor()

    fun hasListener(): Boolean = listener != null

    fun subscribe(l: (FloatArray) -> Unit, onFlush: (() -> Unit)? = null) {
        synchronized(resamplerLock) {
            listener = l
            flushListener = onFlush
            resampler.reset()
        }
        Log.w(TAG, "开始旁路播放器音频")
    }

    fun unsubscribe() {
        synchronized(resamplerLock) {
            listener = null
            flushListener = null
            resampler.reset()
        }
        Log.w(TAG, "停止旁路播放器音频")
    }

    internal fun notifyFlush() {
        val cb = synchronized(resamplerLock) {
            resampler.reset()
            flushListener
        }
        cb?.let { runCatching { it() } }
    }

    /**
     * 多声道混单声道（人声优先）：
     * 5.1 / 7.1 影视与动漫对白集中在 Center（声道索引 2），LFE（索引 3）是纯低频轰鸣；
     * 以前简单 sum / channelCount 会把中置人声压低 15dB 并混入低频噪声，导致 ASR 难以识别。
     */
    internal fun downmixFrame(channels: FloatArray, channelCount: Int): Float = when (channelCount) {
        1 -> channels[0]
        2 -> (channels[0] + channels[1]) * 0.5f
        6 -> (channels[2] * 0.70f + (channels[0] + channels[1]) * 0.35f + (channels[4] + channels[5]) * 0.15f)
            .coerceIn(-1f, 1f)
        8 -> (channels[2] * 0.70f + (channels[0] + channels[1]) * 0.35f +
            (channels[4] + channels[5] + channels[6] + channels[7]) * 0.10f)
            .coerceIn(-1f, 1f)
        else -> {
            var sum = 0f
            for (c in 0 until channelCount) sum += channels[c]
            (sum / channelCount).coerceIn(-1f, 1f)
        }
    }

    /** 由 [Pcm16TapProcessor] 回调；把 16bit PCM 混成 mono 并重采样到 16k。 */
    internal fun onPcm16(data: ByteArray, sampleRate: Int, channelCount: Int) {
        val l = listener ?: return
        if (sampleRate <= 0 || channelCount <= 0) return
        runCatching {
            val frameBytes = 2 * channelCount
            val frames = data.size / frameBytes
            if (frames <= 0) return

            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val mono = FloatArray(frames)
            val ch = FloatArray(channelCount)
            for (i in 0 until frames) {
                for (c in 0 until channelCount) {
                    ch[c] = bb.short.toFloat() / 32768f
                }
                mono[i] = downmixFrame(ch, channelCount)
            }
            val out = synchronized(resamplerLock) {
                if (listener == null) FloatArray(0)
                else resampler.process(mono, sampleRate, TARGET_RATE)
            }
            if (out.isNotEmpty()) l(out)
        }
    }

    /** 支持浮点 PCM（ENCODING_PCM_FLOAT）音轨的旁路混音与重采样。 */
    internal fun onPcmFloat(data: ByteArray, sampleRate: Int, channelCount: Int) {
        val l = listener ?: return
        if (sampleRate <= 0 || channelCount <= 0) return
        runCatching {
            val frameBytes = 4 * channelCount
            val frames = data.size / frameBytes
            if (frames <= 0) return

            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val mono = FloatArray(frames)
            val ch = FloatArray(channelCount)
            for (i in 0 until frames) {
                for (c in 0 until channelCount) {
                    ch[c] = bb.float.coerceIn(-1f, 1f)
                }
                mono[i] = downmixFrame(ch, channelCount)
            }
            val out = synchronized(resamplerLock) {
                if (listener == null) FloatArray(0)
                else resampler.process(mono, sampleRate, TARGET_RATE)
            }
            if (out.isNotEmpty()) l(out)
        }
    }

    /**
     * 恒等 AudioProcessor：数据原样透传给扬声器，同时旁路一份给识别。
     *
     * 之所以「恒等」而不是改格式：改格式会影响播放（音质/延迟），旁路只需读数据。
     * isActive 恒 true 保证链里常驻；没有订阅者时零堆分配直接透传。
     */
    class Pcm16TapProcessor : AudioProcessor {

        private var format: AudioProcessor.AudioFormat = AudioProcessor.AudioFormat.NOT_SET
        private var workBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
        private var output: ByteBuffer = AudioProcessor.EMPTY_BUFFER
        private var inputEnded = false

        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            format = inputAudioFormat
            output = AudioProcessor.EMPTY_BUFFER
            inputEnded = false
            notifyFlush()
            Log.w(
                TAG,
                "音频管线配置：${inputAudioFormat.sampleRate}Hz ${inputAudioFormat.channelCount}ch " +
                    "encoding=${inputAudioFormat.encoding}",
            )
            return inputAudioFormat
        }

        override fun isActive(): Boolean = format != AudioProcessor.AudioFormat.NOT_SET

        override fun queueInput(inputBuffer: ByteBuffer) {
            val size = inputBuffer.remaining()
            if (size <= 0) return

            // 旁路：支持 16bit / float PCM，无订阅者时零堆分配透传
            if (hasListener() && (format.encoding == C.ENCODING_PCM_16BIT || format.encoding == C.ENCODING_PCM_FLOAT)) {
                val data = ByteArray(size)
                inputBuffer.duplicate().get(data)
                if (format.encoding == C.ENCODING_PCM_FLOAT) {
                    onPcmFloat(data, format.sampleRate, format.channelCount)
                } else {
                    onPcm16(data, format.sampleRate, format.channelCount)
                }
            }

            // 透传：复用直接缓冲区，避免每帧频繁 allocateDirect
            var out = workBuffer
            if (out.capacity() < size) {
                out = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
                workBuffer = out
            } else {
                out.clear()
            }
            out.put(inputBuffer)
            out.flip()
            output = out
        }

        override fun queueEndOfStream() {
            inputEnded = true
        }

        override fun getOutput(): ByteBuffer {
            val b = output
            output = AudioProcessor.EMPTY_BUFFER
            return b
        }

        override fun isEnded(): Boolean = inputEnded && output === AudioProcessor.EMPTY_BUFFER

        override fun flush() {
            output = AudioProcessor.EMPTY_BUFFER
            inputEnded = false
            notifyFlush()
        }

        override fun reset() {
            flush()
            workBuffer = AudioProcessor.EMPTY_BUFFER
            format = AudioProcessor.AudioFormat.NOT_SET
        }
    }

    /**
     * 带抗混叠低通滤波的重采样器（任意采样率 → 目标采样率），跨块保留余量与相位。
     *
     * 降采样（如 48kHz / 44.1kHz → 16kHz，ratio > 1.25）时使用三角窗（Bartlett）低通核
     * 抑制 8kHz 以上配乐与齿音混叠进语音频段；升采样或近 1:1 时退回线性插值。
     */
    internal class LinearResampler {
        private var tail = FloatArray(0)
        private var phase = 0.0

        fun reset() {
            tail = FloatArray(0)
            phase = 0.0
        }

        fun process(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
            if (input.isEmpty()) return FloatArray(0)
            if (srcRate == dstRate) return input

            val ratio = srcRate.toDouble() / dstRate.toDouble()
            val buf = if (tail.isEmpty()) input else FloatArray(tail.size + input.size).also {
                System.arraycopy(tail, 0, it, 0, tail.size)
                System.arraycopy(input, 0, it, tail.size, input.size)
            }

            val est = (buf.size / ratio).toInt() + 2
            val out = FloatArray(est)
            var n = 0
            var p = phase

            if (ratio > 1.25) {
                // 三角抗混叠滤波核：半径 = ratio，确保访问 [center - half, center + half] 不越界
                val half = kotlin.math.ceil(ratio).toInt()
                if (p < half.toDouble() && tail.isEmpty()) {
                    // 首块从安全起点起步，避免左边界不对称
                    p = half.toDouble()
                }
                val limit = (buf.size - 1 - half).toDouble()
                while (p <= limit && n < est) {
                    val left = kotlin.math.floor(p - ratio).toInt().coerceAtLeast(0)
                    val right = kotlin.math.ceil(p + ratio).toInt().coerceAtMost(buf.size - 1)
                    var acc = 0.0
                    var wSum = 0.0
                    for (k in left..right) {
                        val w = 1.0 - kotlin.math.abs(k - p) / ratio
                        if (w > 0.0) {
                            acc += buf[k] * w
                            wSum += w
                        }
                    }
                    out[n++] = if (wSum > 0.0) (acc / wSum).toFloat() else buf[p.toInt()]
                    p += ratio
                }
                val consumed = (kotlin.math.floor(p).toInt() - half).coerceIn(0, buf.size)
                tail = if (consumed < buf.size) buf.copyOfRange(consumed, buf.size) else FloatArray(0)
                phase = p - consumed
            } else {
                while (p + 1.0 < buf.size && n < est) {
                    val i = p.toInt()
                    val frac = (p - i).toFloat()
                    out[n++] = buf[i] * (1f - frac) + buf[i + 1] * frac
                    p += ratio
                }
                val consumed = p.toInt().coerceIn(0, buf.size)
                tail = if (consumed < buf.size) buf.copyOfRange(consumed, buf.size) else FloatArray(0)
                phase = p - consumed
            }
            return if (n == out.size) out else out.copyOf(n)
        }
    }

    /** 注入到 ExoPlayer 的 RenderersFactory：只替换音频 sink，其余沿用默认。 */
    class TapRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
        @Suppress("UNUSED_PARAMETER")
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            return DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(processor))
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .build()
        }
    }
}
