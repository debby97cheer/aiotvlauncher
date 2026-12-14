package com.aiotvlauncher.data.asr

import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 离线分段语音识别（如日语 Moonshine）专用的纯 Kotlin VAD 分句器。
 *
 * 设计要点：
 * 1. **绝不把纯静音送去识别**：未进入人声态时不累积到句缓冲，仅维护 0.25s 前置环形缓冲，
 *    既不漏掉起音首个音节，也彻底根除「静音每 0.5s 吐出 あ / はい」的幻觉；
 * 2. **双自适应包络（可衰减 peak + 底噪 noiseFloor + 迟滞门限）**：
 *    一声配乐/爆炸不会把阈值永久锁死在高位，约 2.5s 内自然回落，对白持续可检；
 * 3. **零装箱原始 FloatArray**：避免 `ArrayList<Float>` 每秒 16,000 次 Float 装箱引起 GC 抖动。
 */
internal class OfflineVadSegmenter(
    private val sampleRate: Int = 16000,
    preRollMs: Int = 250,
    minVoicedMs: Int = 450,
    silenceNeedMs: Int = 500,
    trailingKeepMs: Int = 150,
    // Moonshine v2 超过 ~9.27s 会触发 ONNX BroadcastIterator 异常返回空结果；
    // 5.5s 上限既保证 100% 避开维度崩溃，也让实时字幕节奏翻倍顺滑。
    maxSegmentMs: Int = 5_500,
) {
    private val preRollCap = (sampleRate * preRollMs) / 1000
    private val minVoicedSamples = (sampleRate * minVoicedMs) / 1000
    private val silenceNeedSamples = (sampleRate * silenceNeedMs) / 1000
    private val trailingKeepSamples = (sampleRate * trailingKeepMs) / 1000
    private val maxSegmentSamples = (sampleRate * maxSegmentMs) / 1000

    private val preRoll = FloatArray(preRollCap.coerceAtLeast(1))
    private var preRollWrite = 0
    private var preRollLen = 0

    private var speechBuf = FloatArray(maxSegmentSamples + sampleRate)
    private var speechLen = 0
    private var voicedSamples = 0
    private var silenceSamples = 0
    private var inSpeech = false

    private var peak = 0.025f
    private var noiseFloor = 0.003f

    /** 拖动进度 / 切集 / 重置音轨时清空半截语音，防止跨段拼接。 */
    fun reset() {
        inSpeech = false
        speechLen = 0
        voicedSamples = 0
        silenceSamples = 0
        preRollWrite = 0
        preRollLen = 0
        peak = 0.025f
        noiseFloor = 0.003f
    }

    /**
     * 喂入一块 16kHz mono 音频。
     * 检测到完整且有效的人声句子时返回裁好前后静音的 FloatArray，否则返回 null。
     */
    fun feed(samples: FloatArray): FloatArray? {
        if (samples.isEmpty()) return null
        val rms = computeRms(samples)

        // 峰值按块长指数衰减（半衰期约 2.5s），防止单次高音量音效永久抬高门槛
        val steps = (samples.size / 320.0).coerceAtLeast(0.25)
        val decay = 0.992.pow(steps).toFloat()
        peak = if (rms > peak) rms else (peak * decay).coerceAtLeast(0.015f)

        val enterThresh = maxOf(0.007f, noiseFloor * 2.4f, peak * 0.16f).coerceAtMost(0.08f)
        val stayThresh = maxOf(0.0045f, noiseFloor * 1.6f, peak * 0.10f).coerceAtMost(0.05f)
        val isSpeech = if (inSpeech) rms >= stayThresh else rms >= enterThresh

        if (!inSpeech) {
            // 非语音期间缓慢追踪环境/配乐底噪
            val alpha = if (rms < noiseFloor) 0.15f else 0.02f
            noiseFloor = (noiseFloor * (1f - alpha) + rms * alpha).coerceIn(0.0015f, 0.035f)

            if (!isSpeech) {
                pushPreRoll(samples)
                return null
            }

            // 触发语音起点：先搬入 0.25s 前置缓冲，再写入当前块
            inSpeech = true
            speechLen = 0
            voicedSamples = 0
            silenceSamples = 0
            copyPreRollToSpeech()
            appendSpeech(samples)
            voicedSamples += samples.size
            return null
        }

        appendSpeech(samples)
        if (isSpeech) {
            voicedSamples += samples.size
            silenceSamples = 0
            // 影视持续背景乐场景下，若长时间处于语音态且能量偏低，缓慢追踪底噪，
            // 防止底噪锁死在低位导致每段都被迫拉满才切句。
            if (rms < noiseFloor) {
                noiseFloor = (noiseFloor * 0.90f + rms * 0.10f).coerceIn(0.0015f, 0.035f)
            } else if (speechLen > sampleRate * 3 && rms < peak * 0.35f) {
                noiseFloor = (noiseFloor * 0.985f + rms * 0.015f).coerceIn(0.0015f, 0.035f)
            }
        } else {
            silenceSamples += samples.size
        }

        val reachedSilence = silenceSamples >= silenceNeedSamples
        val reachedMax = speechLen >= maxSegmentSamples
        if (!reachedSilence && !reachedMax) return null

        val out = finalizeSegment(forcedSplit = reachedMax && !reachedSilence)
        inSpeech = false
        speechLen = 0
        voicedSamples = 0
        silenceSamples = 0
        return out
    }

    private fun finalizeSegment(forcedSplit: Boolean): FloatArray? {
        if (voicedSamples < minVoicedSamples) {
            preRollWrite = 0
            preRollLen = 0
            return null
        }
        val end = if (forcedSplit) {
            // 连续对白/BGM 触达上限时，在最后 1.2s 内找能量最低的 40ms 谷点软切，
            // 并把谷点之后的尾音无缝结转进 preRoll，避免把单词从正中间腰斩。
            val cut = findLowestEnergyCut(speechBuf, speechLen, sampleRate)
            val carry = speechLen - cut
            preRollWrite = 0
            preRollLen = 0
            if (carry > 0) {
                val tail = speechBuf.copyOfRange(cut, speechLen)
                pushPreRoll(tail)
            }
            cut
        } else {
            preRollWrite = 0
            preRollLen = 0
            val trimTail = (silenceSamples - trailingKeepSamples).coerceAtLeast(0)
            (speechLen - trimTail).coerceIn(0, speechLen)
        }
        if (end < minVoicedSamples) return null
        val seg = speechBuf.copyOf(end)
        if (computeRms(seg) < 0.005f) return null
        return seg
    }

    /** 在末尾 searchMs 区间内按 40ms 步进寻找最低能量切分点，返回采样下标。 */
    private fun findLowestEnergyCut(buf: FloatArray, len: Int, sr: Int): Int {
        val win = (sr * 40 / 1000).coerceAtLeast(160)
        val searchLen = (sr * 1200 / 1000).coerceAtMost(len / 3)
        val start = (len - searchLen).coerceAtLeast(minVoicedSamples)
        if (len - start <= win) return len
        var bestPos = len
        var bestEnergy = Double.MAX_VALUE
        var pos = start
        while (pos + win <= len) {
            var sumSq = 0.0
            for (i in pos until pos + win) {
                val v = buf[i].toDouble()
                sumSq += v * v
            }
            if (sumSq < bestEnergy) {
                bestEnergy = sumSq
                bestPos = pos + win / 2
            }
            pos += win
        }
        return bestPos.coerceIn(minVoicedSamples, len)
    }

    private fun pushPreRoll(samples: FloatArray) {
        if (samples.size >= preRoll.size) {
            System.arraycopy(samples, samples.size - preRoll.size, preRoll, 0, preRoll.size)
            preRollWrite = 0
            preRollLen = preRoll.size
            return
        }
        val firstPart = minOf(samples.size, preRoll.size - preRollWrite)
        System.arraycopy(samples, 0, preRoll, preRollWrite, firstPart)
        val remain = samples.size - firstPart
        if (remain > 0) {
            System.arraycopy(samples, firstPart, preRoll, 0, remain)
        }
        preRollWrite = (preRollWrite + samples.size) % preRoll.size
        preRollLen = (preRollLen + samples.size).coerceAtMost(preRoll.size)
    }

    private fun copyPreRollToSpeech() {
        if (preRollLen <= 0) return
        ensureCapacity(preRollLen)
        val start = (preRollWrite - preRollLen + preRoll.size) % preRoll.size
        val firstPart = minOf(preRollLen, preRoll.size - start)
        System.arraycopy(preRoll, start, speechBuf, 0, firstPart)
        val remain = preRollLen - firstPart
        if (remain > 0) {
            System.arraycopy(preRoll, 0, speechBuf, firstPart, remain)
        }
        speechLen = preRollLen
    }

    private fun appendSpeech(samples: FloatArray) {
        ensureCapacity(speechLen + samples.size)
        System.arraycopy(samples, 0, speechBuf, speechLen, samples.size)
        speechLen += samples.size
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= speechBuf.size) return
        speechBuf = speechBuf.copyOf(maxOf(needed, speechBuf.size * 2))
    }

    private fun computeRms(data: FloatArray): Float {
        if (data.isEmpty()) return 0f
        var sumSq = 0.0
        for (v in data) sumSq += (v * v).toDouble()
        return sqrt(sumSq / data.size).toFloat()
    }
}

/**
 * 语音识别输出清洗与幻觉过滤。
 *
 * 重点挡掉 Moonshine 日语模型在纯配乐、气音或切句边缘最常吐出的单假名与语气词幻觉
 * （如「あ」「はい」「えー」「うん」——翻译到中文就是满屏的「啊」「是」「嗯」）。
 */
internal object AsrTextFilter {

    private val PUNCT_AND_SPACE = Regex("[\\s\\u3000\\p{P}\\p{S}ー〜～っッ]+")

    private val JA_FILLER_HALLUCINATIONS = setOf(
        "あ", "ああ", "あああ", "あー", "あっ", "え", "えー", "えっ", "お", "おお", "おー",
        "う", "うん", "うーん", "ん", "んー", "はい", "はーい", "はぁ", "ね", "ねえ",
        "ア", "アー", "アッ", "エ", "エー", "エッ", "オ", "オー", "ウ", "ウン", "ン", "ハイ",
    )

    fun clean(raw: String?, langCode: String): String? {
        val text = raw
            ?.replace('\u3000', ' ')
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return null

        val core = PUNCT_AND_SPACE.replace(text, "")
        if (core.isEmpty()) return null

        // 退化重复循环（如「のののの」「あああああ」）
        if (core.length >= 3 && core.toSet().size == 1) return null

        if (langCode.equals("ja", ignoreCase = true)) {
            if (core in JA_FILLER_HALLUCINATIONS) return null
            // 仅 1 个假名字符（不含汉字）几乎全是噪音误识别
            if (core.length == 1 && isKana(core[0])) return null
            // 仅 1~2 个纯 ASCII 字符也属日语模型噪音幻觉
            if (core.length <= 2 && core.all { it.code < 128 }) return null
        }

        return text
    }

    private fun isKana(ch: Char): Boolean =
        (ch in '\u3040'..'\u309F') || (ch in '\u30A0'..'\u30FF')
}
