package com.aiotvlauncher.data.translate

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 实时翻译偏好：启用状态、识别语种、翻译后端、字幕显示模式、AI（OpenAI 兼容）与 MTranServer 配置。
 * 与 SubtitleStylePrefs（外观）分开：这里管「开关与语义」，那里管「长什么样」。
 */
object TranslationPrefs {
    private const val PREF = "nexttv_translation"

    private const val K_ENABLED = "enabled"
    private const val K_LANG = "recognize_lang"
    private const val K_PROVIDER = "provider"
    private const val K_MODE = "mode"
    private const val K_TARGET = "target_lang"
    private const val K_MTRAN_URL = "mtran_url"
    private const val K_MTRAN_TOKEN = "mtran_token"
    private const val K_AUTO_START = "auto_start"
    private const val K_LLM_PRESET = "llm_preset"
    private const val K_LLM_URL = "llm_url"
    private const val K_LLM_KEY = "llm_key"
    private const val K_LLM_MODEL = "llm_model"
    private const val K_LLM_CONTEXT = "llm_context_turns"
    private const val K_ASR_MODE = "asr_mode"
    private const val K_CLOUD_ASR_MODEL = "cloud_asr_model"

    /** 语音转文字（ASR）引擎模式：配置了支持语音识别的云端 API 时默认免加载本地离线包。 */
    enum class AsrMode(val id: String, val label: String) {
        AUTO("auto", "自动（有可用 API 时免本地包）"),
        CLOUD("cloud", "云端语音识别（API）"),
        LOCAL("local", "本地离线识别包");

        fun next(): AsrMode = entries[(ordinal + 1) % entries.size]
        companion object {
            fun of(id: String): AsrMode = entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    /** 常用 OpenAI 兼容云端翻译模型预设：电视遥控器一键切换，无需手敲长 URL。 */
    enum class AiPreset(
        val id: String,
        val label: String,
        val baseUrl: String,
        val model: String,
        val note: String,
    ) {
        SILICONFLOW_HYMT(
            id = "siliconflow_hymt",
            label = "硅基流动 · 混元翻译 7B（专业翻译）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "tencent/Hunyuan-MT-7B",
            note = "腾讯专业翻译模型，日/英/粤语口语与动漫字幕准确度极高",
        ),
        SILICONFLOW_QWEN3_30B(
            id = "siliconflow_qwen3_30b",
            label = "硅基流动 · Qwen3-30B-A3B（代金券推荐）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "Qwen/Qwen3-30B-A3B-Instruct-2507",
            note = "可用硅基代金券，MoE 非思考极速版，语境准确度与速度俱佳",
        ),
        SILICONFLOW_QWEN25_7B(
            id = "siliconflow_qwen25_7b",
            label = "硅基流动 · Qwen2.5-7B（代金券高速）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "Qwen/Qwen2.5-7B-Instruct",
            note = "可用硅基代金券，轻量高速，实时字幕延迟极低",
        ),
        SILICONFLOW_QWEN35_9B(
            id = "siliconflow_qwen35_9b",
            label = "硅基流动 · Qwen3.5-9B（代金券）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "Qwen/Qwen3.5-9B",
            note = "可用硅基代金券，已自动关闭思考链以保持实时字幕速度",
        ),
        SILICONFLOW_LING_MINI(
            id = "siliconflow_ling_mini",
            label = "硅基流动 · Ling-mini-2.0（代金券极速）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "inclusionAI/Ling-mini-2.0",
            note = "可用硅基代金券，超快轻量推理，适合密集对白番剧",
        ),
        SILICONFLOW_HUNYUAN_A13B(
            id = "siliconflow_hunyuan_a13b",
            label = "硅基流动 · 混元 A13B（代金券）",
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "tencent/Hunyuan-A13B-Instruct",
            note = "可用硅基代金券，中文影视口语与粤语表达自然",
        ),
        ZHIPU_FLASH(
            id = "zhipu_flash",
            label = "智谱清言 · GLM-4-Flash（免费）",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            model = "glm-4-flash",
            note = "官方免费高速模型，注册领 API Key 即可长期使用",
        ),
        TENCENT_LITE(
            id = "tencent_lite",
            label = "腾讯混元 · hunyuan-lite（免费）",
            baseUrl = "https://api.hunyuan.cloud.tencent.com/v1",
            model = "hunyuan-lite",
            note = "腾讯云免费模型，中文影视口语表达自然",
        ),
        DASHSCOPE_QWEN(
            id = "dashscope_qwen",
            label = "阿里百炼 · qwen-turbo（超低价）",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen-turbo",
            note = "通义千问极速模型，延迟低、支持多语种上下文",
        ),
        DEEPSEEK_CHAT(
            id = "deepseek_chat",
            label = "DeepSeek · deepseek-chat",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
            note = "语境与长句理解强，适合剧情向影视剧字幕",
        ),
        CUSTOM(
            id = "custom",
            label = "自定义 OpenAI 兼容接口",
            baseUrl = "",
            model = "",
            note = "兼容火山方舟豆包、OpenRouter、Groq、OneAPI/NewAPI 等任意 OpenAI 接口",
        );

        fun next(): AiPreset = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(id: String): AiPreset = entries.firstOrNull { it.id == id } ?: SILICONFLOW_HYMT
        }
    }

    /** 内置免费云端语音识别（ASR）模型预设：一键切换，免手动输入。 */
    enum class CloudAsrPreset(
        val id: String,
        val label: String,
        val model: String,
        val note: String,
    ) {
        AUTO(
            id = "auto",
            label = "自动匹配（硅基默认 SenseVoiceSmall）",
            model = "",
            note = "按当前接口自动选择（硅基流动免费 SenseVoiceSmall，Groq 默认 Whisper）",
        ),
        SENSEVOICE(
            id = "sensevoice",
            label = "SenseVoiceSmall（免费 · 日/英/粤/中全能）",
            model = "FunAudioLLM/SenseVoiceSmall",
            note = "硅基流动免费不限速，支持 50+ 语种与极低延迟，看日剧/动漫/外语首选",
        ),
        XINGCHEN_ULTRA(
            id = "xingchen_ultra",
            label = "星辰 V3.2-Ultra（免费 · 中英+60方言/粤语转普）",
            model = "XingChenAGI/XingChenASR-V3.2-Ultra",
            note = "硅基流动免费不限速，中英准确率 97–98%，支持粤语直转规范普通话",
        ),
        XINGCHEN_V32(
            id = "xingchen_v32",
            label = "星辰 V3.2（免费 · 中英+60方言）",
            model = "XingChenAGI/XingChenASR-V3.2",
            note = "硅基流动免费不限速，工业级中英文及 60 种方言混说识别",
        ),
        XINGCHEN_GSR(
            id = "xingchen_gsr",
            label = "星辰 GSR-V1.0（免费 · 生成式语义规整）",
            model = "XingChenAGI/XingChenGSR-V1.0",
            note = "硅基流动免费不限速，融合大模型上下文语义优化转写流畅度",
        ),
        XINGCHEN_DIARIZE(
            id = "xingchen_diarize",
            label = "星辰 Diarize-V3.0（免费 · 多说话人会议）",
            model = "XingChenAGI/XingChenASR-Diarize-V3.0",
            note = "硅基流动免费不限速，针对多说话人对话与英文通用场景优化",
        ),
        CUSTOM(
            id = "custom",
            label = "自定义云端识别模型",
            model = "",
            note = "可在下方手动填写任意兼容 /audio/transcriptions 的模型名",
        );

        fun next(): CloudAsrPreset = entries[(ordinal + 1) % entries.size]

        companion object {
            fun matchByModel(model: String): CloudAsrPreset {
                val t = model.trim()
                if (t.isBlank()) return AUTO
                return entries.firstOrNull { it != AUTO && it != CUSTOM && it.model.equals(t, ignoreCase = true) }
                    ?: CUSTOM
            }
        }
    }

    /** 字幕显示模式。 */
    enum class Mode(val id: String, val label: String) {
        ORIGINAL("original", "仅原文"),
        TRANSLATED("translated", "仅译文"),
        BILINGUAL("bilingual", "双语（原文+译文）");
        fun next(): Mode = entries[(ordinal + 1) % entries.size]
        companion object { fun of(id: String): Mode = entries.firstOrNull { it.id == id } ?: BILINGUAL }
    }

    /** 识别语种（用户要求的四种）。 */
    enum class Language(val code: String, val label: String, val modelDir: String) {
        MANDARIN("zh", "普通话", "mandarin-zipformer-ctc"),
        ENGLISH("en", "英语", "english-kroko-streaming"),
        CANTONESE("yue", "粤语", "cantonese-wenetspeech-ctc"),
        JAPANESE("ja", "日语", "japanese-moonshine-tiny");
        fun next(): Language = entries[(ordinal + 1) % entries.size]
        companion object { fun of(code: String): Language = entries.firstOrNull { it.code == code } ?: MANDARIN }
    }

    var enabled by mutableStateOf(false)
        private set
    var language by mutableStateOf(Language.MANDARIN)
        private set
    var provider by mutableStateOf(TranslationEngine.Provider.AUTO)
        private set
    var mode by mutableStateOf(Mode.BILINGUAL)
        private set
    var targetLang by mutableStateOf("zh-CN")
        private set
    var mtranUrl by mutableStateOf("")
        private set
    var mtranToken by mutableStateOf("")
        private set
    /** 进入播放器时是否自动开始语音识别（否则需手动点开始）。 */
    var autoStart by mutableStateOf(false)
        private set
    var llmPreset by mutableStateOf(AiPreset.SILICONFLOW_HYMT)
        private set
    var llmBaseUrl by mutableStateOf(AiPreset.SILICONFLOW_HYMT.baseUrl)
        private set
    var llmApiKey by mutableStateOf("")
        private set
    var llmModel by mutableStateOf(AiPreset.SILICONFLOW_HYMT.model)
        private set
    /** 传递给 AI 翻译引擎的前文历史句数（0=关闭上下文，默认 3 句）。 */
    var llmContextTurns by mutableStateOf(3)
        private set
    var asrMode by mutableStateOf(AsrMode.AUTO)
        private set
    /** 可选：自定义云端 ASR 模型名；留空时按当前 AI 接口地址自动匹配（硅基流动默认 FunAudioLLM/SenseVoiceSmall）。 */
    var cloudAsrModel by mutableStateOf("")
        private set

    fun llmConfig(): TranslationEngine.LlmConfig = TranslationEngine.LlmConfig(
        baseUrl = llmBaseUrl,
        apiKey = llmApiKey,
        model = llmModel,
        contextTurns = llmContextTurns,
    )

    /**
     * 当前是否应使用云端语音识别（不下载、不加载本地离线识别包）。
     * - LOCAL 模式：始终返回 null（走本地包）；
     * - AUTO / CLOUD 模式：当已切到 AI 后端（或强制 CLOUD）且配置了可用接口/Key + 云端 ASR 模型时返回配置。
     */
    fun effectiveCloudAsrConfig(): com.aiotvlauncher.data.asr.CloudAsrClient.Config? {
        if (asrMode == AsrMode.LOCAL) return null
        if (asrMode == AsrMode.AUTO && provider != TranslationEngine.Provider.AI_LLM) return null
        val url = llmBaseUrl.trim()
        if (url.isBlank()) return null
        val local = TranslationEngine.isLocalEndpoint(url)
        val key = llmApiKey.trim()
        if (!local && key.isBlank()) return null
        val model = cloudAsrModel.trim()
            .ifBlank { com.aiotvlauncher.data.asr.CloudAsrClient.defaultModelFor(url).orEmpty() }
        if (model.isBlank()) return null
        return com.aiotvlauncher.data.asr.CloudAsrClient.Config(
            baseUrl = url,
            apiKey = key,
            model = model,
        )
    }

    fun maskApiKey(key: String = llmApiKey): String {
        val t = key.trim()
        if (t.isBlank()) return "未设置（点击填写）"
        if (t.length <= 8) return "已设置（****）"
        return "${t.take(4)}…${t.takeLast(4)}"
    }

    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        enabled = p.getBoolean(K_ENABLED, false)
        language = runCatching { Language.of(p.getString(K_LANG, "zh").orEmpty()) }.getOrDefault(Language.MANDARIN)
        provider = runCatching { TranslationEngine.Provider.of(p.getString(K_PROVIDER, "auto").orEmpty()) }
            .getOrDefault(TranslationEngine.Provider.AUTO)
        mode = runCatching { Mode.of(p.getString(K_MODE, "bilingual").orEmpty()) }.getOrDefault(Mode.BILINGUAL)
        targetLang = p.getString(K_TARGET, "zh-CN").orEmpty().ifBlank { "zh-CN" }
        mtranUrl = p.getString(K_MTRAN_URL, "").orEmpty()
        mtranToken = p.getString(K_MTRAN_TOKEN, "").orEmpty()
        autoStart = p.getBoolean(K_AUTO_START, false)
        llmPreset = runCatching { AiPreset.of(p.getString(K_LLM_PRESET, AiPreset.SILICONFLOW_HYMT.id).orEmpty()) }
            .getOrDefault(AiPreset.SILICONFLOW_HYMT)
        llmBaseUrl = p.getString(K_LLM_URL, llmPreset.baseUrl).orEmpty().ifBlank { llmPreset.baseUrl }
        llmApiKey = p.getString(K_LLM_KEY, "").orEmpty()
        llmModel = p.getString(K_LLM_MODEL, llmPreset.model).orEmpty().ifBlank { llmPreset.model }
        llmContextTurns = p.getInt(K_LLM_CONTEXT, 3).coerceIn(0, 5)
        asrMode = runCatching { AsrMode.of(p.getString(K_ASR_MODE, AsrMode.AUTO.id).orEmpty()) }
            .getOrDefault(AsrMode.AUTO)
        cloudAsrModel = p.getString(K_CLOUD_ASR_MODEL, "").orEmpty()
    }

    private fun persist(ctx: Context, block: android.content.SharedPreferences.Editor.() -> Unit) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().apply(block).apply()
    }

    fun setEnabled(ctx: Context, v: Boolean) { enabled = v; persist(ctx) { putBoolean(K_ENABLED, v) } }
    fun setLanguage(ctx: Context, v: Language) { language = v; persist(ctx) { putString(K_LANG, v.code) } }
    fun setProvider(ctx: Context, v: TranslationEngine.Provider) { provider = v; persist(ctx) { putString(K_PROVIDER, v.id) } }
    fun setMode(ctx: Context, v: Mode) { mode = v; persist(ctx) { putString(K_MODE, v.id) } }
    fun setTargetLang(ctx: Context, v: String) { targetLang = v; persist(ctx) { putString(K_TARGET, v) } }
    fun setMtranUrl(ctx: Context, v: String) { mtranUrl = v; persist(ctx) { putString(K_MTRAN_URL, v) } }
    fun setMtranToken(ctx: Context, v: String) { mtranToken = v; persist(ctx) { putString(K_MTRAN_TOKEN, v) } }
    fun setAutoStart(ctx: Context, v: Boolean) { autoStart = v; persist(ctx) { putBoolean(K_AUTO_START, v) } }

    fun applyLlmPreset(ctx: Context, preset: AiPreset) {
        llmPreset = preset
        if (preset != AiPreset.CUSTOM) {
            llmBaseUrl = preset.baseUrl
            llmModel = preset.model
        }
        persist(ctx) {
            putString(K_LLM_PRESET, preset.id)
            if (preset != AiPreset.CUSTOM) {
                putString(K_LLM_URL, preset.baseUrl)
                putString(K_LLM_MODEL, preset.model)
            }
        }
    }

    fun setLlmBaseUrl(ctx: Context, v: String) {
        llmBaseUrl = v
        val matched = AiPreset.entries.firstOrNull { it != AiPreset.CUSTOM && it.baseUrl == v && it.model == llmModel }
            ?: AiPreset.CUSTOM
        llmPreset = matched
        persist(ctx) {
            putString(K_LLM_URL, v)
            putString(K_LLM_PRESET, matched.id)
        }
    }

    fun setLlmApiKey(ctx: Context, v: String) {
        llmApiKey = v
        persist(ctx) { putString(K_LLM_KEY, v) }
    }

    fun setLlmModel(ctx: Context, v: String) {
        llmModel = v
        val matched = AiPreset.entries.firstOrNull { it != AiPreset.CUSTOM && it.baseUrl == llmBaseUrl && it.model == v }
            ?: AiPreset.CUSTOM
        llmPreset = matched
        persist(ctx) {
            putString(K_LLM_MODEL, v)
            putString(K_LLM_PRESET, matched.id)
        }
    }

    fun setLlmContextTurns(ctx: Context, v: Int) {
        val clamped = v.coerceIn(0, 5)
        llmContextTurns = clamped
        persist(ctx) { putInt(K_LLM_CONTEXT, clamped) }
    }

    fun setAsrMode(ctx: Context, v: AsrMode) {
        asrMode = v
        persist(ctx) { putString(K_ASR_MODE, v.id) }
    }

    fun setCloudAsrModel(ctx: Context, v: String) {
        cloudAsrModel = v
        persist(ctx) { putString(K_CLOUD_ASR_MODEL, v) }
    }

    fun cloudAsrPreset(): CloudAsrPreset = CloudAsrPreset.matchByModel(cloudAsrModel)

    fun applyCloudAsrPreset(ctx: Context, preset: CloudAsrPreset) {
        if (preset == CloudAsrPreset.CUSTOM) return
        setCloudAsrModel(ctx, preset.model)
    }

    fun nextLlmContextTurns(ctx: Context) {
        val next = when (llmContextTurns) {
            0 -> 2
            2 -> 3
            3 -> 5
            else -> 0
        }
        setLlmContextTurns(ctx, next)
    }
}
