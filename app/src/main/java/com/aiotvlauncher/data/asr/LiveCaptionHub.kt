package com.aiotvlauncher.data.asr

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.translate.TranslationEngine
import com.aiotvlauncher.data.translate.TranslationPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 实时语音字幕的共享状态与控制中心。
 *
 * 字幕不再是弹窗：结果集中在这里，由播放画面上的
 * [com.aiotvlauncher.feature.player.LiveCaptionLayer] 直接渲染成叠加字幕。
 *
 * 两个体验要点：
 * 1. **说到就出字**：识别过程中（未断句）先显示原文，不等整句；
 * 2. **说完自动淡出**：断句后停留一段时间（按时长自适应）再淡出，
 *    避免一句话永远糊在画面上。
 *
 * 延迟优化：断句前就做**预翻译**（节流 0.9s），断句时若预翻译已覆盖该文本就
 * 直接用，省掉一次网络往返——用户感知到的是「句子刚说完，译文已经在了」。
 */
object LiveCaptionHub {

    private const val TAG = "LiveCaption"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: LiveSpeechRecognizer? = null

    private var startJob: Job? = null
    private var translateJob: Job? = null
    private var preJob: Job? = null
    private var hideJob: Job? = null
    /** 每次 start/stop 递增的会话代数：防止后台异步加载模型期间用户关闭字幕导致幽灵重启。 */
    private var sessionGen = 0L

    private var lastPreAt = 0L
    private var lastPreText = ""
    /** 预翻译结果缓存：文本 → 译文，断句时命中就直接用。 */
    private var cacheText = ""
    private var cacheResult = ""
    /** 最近已完成断句的（原文, 译文）滚动窗口，供 AI 上下文翻译消歧。 */
    private const val MAX_CONTEXT_HISTORY = 5
    private val contextHistory = ArrayDeque<TranslationEngine.ContextTurn>()

    var running by mutableStateOf(false)
        private set
    /** 后台正在加载 ONNX 语音识别模型时为 true，点击开关立即反馈不卡 UI 主线程。 */
    var starting by mutableStateOf(false)
        private set
    var original by mutableStateOf("")
        private set
    var translated by mutableStateOf("")
        private set

    /** 字幕是否可见（false 时 UI 做淡出）。 */
    var visible by mutableStateOf(false)
        private set

    var status by mutableStateOf("")
        private set
    var lastError by mutableStateOf<String?>(null)
        private set

    fun start(context: Context): Result<Unit> {
        if (running || starting) return Result.success(Unit)
        lastError = null
        val app = context.applicationContext
        val prefs = TranslationPrefs
        val langCode = prefs.language.code
        val cloudCfg = prefs.effectiveCloudAsrConfig()
        if (cloudCfg != null) {
            // 已配置支持语音识别的云端 API（如硅基流动 SenseVoiceSmall）：
            // 直接启用云端语音识别，不加载任何本地离线识别包，0ms 即开即用。
            ++sessionGen
            val rec = LiveSpeechRecognizer(app)
            val r = rec.startCloud(
                langCode = langCode,
                cloudConfig = cloudCfg,
                callback = object : LiveSpeechRecognizer.Callback {
                    override fun onResult(text: String, isEndpoint: Boolean) = onRecognized(app, text, isEndpoint)
                },
            )
            if (r.isSuccess) {
                recognizer = rec
                running = true
                starting = false
                status = "云端识别中…"
                Log.w(TAG, "字幕识别已开启（云端 ASR：${cloudCfg.model}，免加载本地包）")
            } else {
                lastError = r.exceptionOrNull()?.message ?: "云端识别启动失败"
                stop()
            }
            return r
        }
        if (prefs.asrMode == TranslationPrefs.AsrMode.CLOUD) {
            lastError = "当前 API 未配置云端语音识别模型（硅基流动会自动使用 SenseVoiceSmall，其它平台请在实时翻译设置中填写云端识别模型）"
            return Result.failure(IllegalStateException(lastError))
        }
        if (!hasDownloadedModel(app, langCode)) {
            lastError = "语言包未下载：请到 设置 → 实时翻译 下载 ${prefs.language.label} 语言包"
            return Result.failure(IllegalStateException(lastError))
        }
        val gen = ++sessionGen
        running = true
        starting = true
        status = "模型加载中…"
        startJob?.cancel()
        // 模型初始化（加载 70–162MB ONNX/ORT 文件）必须放在 IO 线程，
        // 避免点击「语音字幕」时阻塞主线程 1.5s+ 触发掉帧卡顿。
        startJob = scope.launch {
            val rec = LiveSpeechRecognizer(app)
            val r = withContext(Dispatchers.IO) {
                rec.start(
                    langCode,
                    object : LiveSpeechRecognizer.Callback {
                        override fun onResult(text: String, isEndpoint: Boolean) = onRecognized(app, text, isEndpoint)
                    },
                )
            }
            if (gen != sessionGen || !running) {
                withContext(Dispatchers.IO) { runCatching { rec.stop() } }
                return@launch
            }
            starting = false
            if (r.isSuccess) {
                recognizer = rec
                status = "识别中…"
                Log.w(TAG, "字幕识别已开启（本地包：$langCode）")
            } else {
                val msg = r.exceptionOrNull()?.message ?: "启动失败"
                lastError = msg
                Log.w(TAG, "字幕识别启动失败：$msg")
                stop()
                runCatching {
                    android.widget.Toast.makeText(app, "语音字幕启动失败：$msg", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        return Result.success(Unit)
    }

    fun stop() {
        ++sessionGen
        running = false
        starting = false
        visible = false
        startJob?.cancel(); startJob = null
        translateJob?.cancel(); translateJob = null
        preJob?.cancel(); preJob = null
        hideJob?.cancel(); hideJob = null
        recognizer?.stop(); recognizer = null
        synchronized(contextHistory) { contextHistory.clear() }
        status = ""
        Log.w(TAG, "字幕识别已关闭")
    }

    fun toggle(context: Context): Result<Unit> =
        if (running) { stop(); Result.success(Unit) } else start(context)

    fun clear() {
        original = ""
        translated = ""
        visible = false
        cacheText = ""
        cacheResult = ""
        synchronized(contextHistory) { contextHistory.clear() }
    }

    /**
     * 识别回调。
     *
     * @param isEndpoint 是否断句（一句话结束）。false 表示还在说，此时只更新原文
     *   并做节流预翻译；true 表示可以定稿、翻译、然后排定淡出。
     */
    private fun onRecognized(context: Context, text: String, isEndpoint: Boolean) {
        if (text.isBlank()) return
        val app = context.applicationContext
        // 识别回调来自后台解码线程，统一切回主线程再改写 Compose 状态与 Job 引用，
        // 避免跨线程写 Snapshot 并发冲突及 stop() 后迟到回调把字幕重新点亮。
        scope.launch {
            if (!running) return@launch
            original = text
            visible = true
            // 还在说话：取消淡出倒计时，字幕保持
            hideJob?.cancel(); hideJob = null

            if (!isEndpoint) {
                prefetch(app, text)
                return@launch
            }

            // 断句：优先用预翻译结果，省一次网络往返
            if (text == cacheText && cacheResult.isNotBlank()) {
                translated = cacheResult
                recordContextTurn(text, cacheResult)
                scheduleHide()
                return@launch
            }
            // 新句子未命中预翻译缓存时先清掉上一句的旧译文，避免新原文配旧译文
            translated = ""
            translateJob?.cancel()
            translateJob = scope.launch {
                val out = translateInternal(app, text)
                if (!running) return@launch
                out.onSuccess {
                    lastError = null
                    recordContextTurn(text, it)
                    if (original == text) {
                        translated = it
                        cacheText = text
                        cacheResult = it
                    }
                }
                if (out.isFailure) lastError = "翻译失败：${out.exceptionOrNull()?.message}"
                if (original == text) scheduleHide()
            }
        }
    }

    /** 断句前的预翻译：传统引擎节流 0.9s，云端 AI 模型节流 1.8s 且要求更长文本以节省额度与 RPM。 */
    private fun prefetch(context: Context, text: String) {
        val now = SystemClock.elapsedRealtime()
        val isAi = TranslationPrefs.provider == TranslationEngine.Provider.AI_LLM
        val minLen = if (isAi) 6 else 3
        val minIntervalMs = if (isAi) 1800L else 900L
        if (text.length < minLen) return
        if (text == lastPreText) return
        if (now - lastPreAt < minIntervalMs) return
        lastPreAt = now
        lastPreText = text
        preJob?.cancel()
        preJob = scope.launch {
            val out = translateInternal(context, text)
            out.onSuccess {
                // 只有在还没断句（原文仍是这句）时才回填，避免覆盖下一句
                if (original == text) translated = it
                cacheText = text
                cacheResult = it
            }
        }
    }

    /**
     * 排定淡出。
     *
     * 停留时长按字数自适应：太短来不及读，太长糊在画面上。
     * 2200ms 起步 + 原文 55ms/字 + 译文 110ms/字，上限 6.5s。
     */
    private fun scheduleHide() {
        val hold = (2200L + original.length * 55L + translated.length * 110L).coerceIn(2200L, 6500L)
        hideJob?.cancel()
        hideJob = scope.launch {
            delay(hold)
            visible = false
            Log.w(TAG, "字幕自动淡出（停留 ${hold}ms）")
        }
    }

    private fun recordContextTurn(source: String, target: String) {
        val src = source.trim()
        val tgt = target.trim()
        if (src.isBlank() || tgt.isBlank()) return
        synchronized(contextHistory) {
            if (contextHistory.lastOrNull()?.source == src) {
                contextHistory.removeLast()
            }
            contextHistory.addLast(TranslationEngine.ContextTurn(src, tgt))
            while (contextHistory.size > MAX_CONTEXT_HISTORY) {
                contextHistory.removeFirst()
            }
        }
    }

    private fun snapshotContext(maxTurns: Int, currentText: String): List<TranslationEngine.ContextTurn> {
        if (maxTurns <= 0) return emptyList()
        val cur = currentText.trim()
        return synchronized(contextHistory) {
            contextHistory
                .filter { it.source != cur }
                .takeLast(maxTurns.coerceAtMost(MAX_CONTEXT_HISTORY))
        }
    }

    private suspend fun translateInternal(context: Context, text: String): Result<String> {
        val prefs = TranslationPrefs
        val llmCfg = prefs.llmConfig()
        val history = if (prefs.provider == TranslationEngine.Provider.AI_LLM) {
            snapshotContext(llmCfg.contextTurns, text)
        } else {
            emptyList()
        }
        val first = TranslationEngine.translate(
            provider = prefs.provider,
            text = text,
            from = prefs.language.code,
            to = prefs.targetLang,
            mtranUrl = prefs.mtranUrl,
            mtranToken = prefs.mtranToken,
            llmConfig = llmCfg,
            contextHistory = history,
        )
        if (first.isSuccess || prefs.provider == TranslationEngine.Provider.AUTO) return first
        // 选定后端不可用（未配置 AI/MTranServer、额度限流、DeepL 受限等）→ 自动回退
        Log.w(TAG, "${prefs.provider.label} 失败，自动回退：${first.exceptionOrNull()?.message}")
        return TranslationEngine.translate(
            provider = TranslationEngine.Provider.AUTO,
            text = text,
            from = prefs.language.code,
            to = prefs.targetLang,
            mtranUrl = prefs.mtranUrl,
            mtranToken = prefs.mtranToken,
        )
    }

    private fun hasDownloadedModel(context: Context, code: String): Boolean =
        runCatching { AsrModelCatalog.isReady(context, code) }.getOrDefault(false)
}
