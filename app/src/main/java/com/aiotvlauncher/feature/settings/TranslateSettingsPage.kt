package com.aiotvlauncher.feature.settings

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aiotvlauncher.data.asr.AsrModelCatalog
import com.aiotvlauncher.data.translate.TranslationEngine
import com.aiotvlauncher.data.translate.TranslationPrefs
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.TextInputPanel
import kotlinx.coroutines.launch

/**
 * 设置 → 播放与界面 → 实时翻译。
 * 管理：功能开关、识别语种（含语言包下载）、翻译后端、显示模式、AI 上下文模型与 MTranServer 配置、连通性测试。
 * 外观（颜色/字号/位置/背景）在播放器的「字幕外观」浮层里，这里不重复。
 */
@Composable
fun TranslateSettingsPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = TranslationPrefs
    var dialog by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var download by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0) }
    // 语言包就绪状态用一个递增计数触发重组
    var readyTick by remember { mutableIntStateOf(0) }

    // 父设置页已提供 verticalScroll，这里不可再嵌套滚动容器，否则在部分设备
    // （如小米平板无限高度约束）会抛 "Vertically scrollable component measured with
    // infinity maximum height" 崩溃。与其它子页一致，只用 fillMaxWidth。
    Column(Modifier.fillMaxWidth()) {
        SectionLabel("语音字幕与翻译")
        SettingRow(
            "功能开关",
            if (prefs.enabled) "已开启" else "已关闭",
            onClick = {
                // 不再需要录音权限：识别音频直接从播放器解码管线旁路获取。
                prefs.setEnabled(context, !prefs.enabled)
            },
        )
        SettingRow("进入播放器自动开始", if (prefs.autoStart) "是" else "否") {
            prefs.setAutoStart(context, !prefs.autoStart)
        }

        Spacer(Modifier.height(12.dp))
        SectionLabel("语音识别引擎与语言包")
        val asrPluginInstalled = com.aiotvlauncher.data.plugin.FeaturePluginManager.hasInstalledPlugin(
            com.aiotvlauncher.data.asr.LiveSpeechRecognizer.ASR_PLUGIN_ID,
        )
        SettingRow(
            "离线语音字幕插件",
            if (asrPluginInstalled) "已安装 · 就绪" else "未安装（使用本地离线字幕需安装插件）",
        ) {
            result = if (asrPluginInstalled) {
                "离线语音字幕插件（official.asr）已就绪；即使在导航栏隐藏「语音」Tab 也可正常使用。"
            } else {
                "提示：本地离线语音字幕内核已独立为插件以大幅精简安装包，请前往「设置 → 界面与桌面 → 功能插件」安装「离线语音字幕」插件；云端语音识别免插件可直接用。"
            }
        }
        if (!asrPluginInstalled) {
            Caption("提醒：使用本地离线语音字幕前，请先到「设置 → 界面与桌面 → 功能插件」安装「离线语音字幕」插件（云端模式免插件可直接用）。")
        }
        val lang = prefs.language
        val cloudAsrCfg = prefs.effectiveCloudAsrConfig()
        val ready = AsrModelCatalog.isReady(context, lang.code).also { readyTick }
        SettingRow("识别语种", "${lang.label}（${lang.code}）") { prefs.setLanguage(context, lang.next()) }
        SettingRow("语音识别方式", prefs.asrMode.label) { prefs.setAsrMode(context, prefs.asrMode.next()) }
        if (cloudAsrCfg != null) {
            val asrPreset = prefs.cloudAsrPreset()
            SettingRow("云端识别预设", asrPreset.label) {
                var next = asrPreset.next()
                if (next == TranslationPrefs.CloudAsrPreset.CUSTOM) next = next.next()
                prefs.applyCloudAsrPreset(context, next)
            }
            SettingRow("云端识别模型", cloudAsrCfg.model) { dialog = "cloud_asr_model" }
        } else {
            if (prefs.asrMode == TranslationPrefs.AsrMode.CLOUD) {
                val asrPreset = prefs.cloudAsrPreset()
                SettingRow("云端识别预设", asrPreset.label) {
                    var next = asrPreset.next()
                    if (next == TranslationPrefs.CloudAsrPreset.CUSTOM) next = next.next()
                    prefs.applyCloudAsrPreset(context, next)
                }
                SettingRow("云端识别模型", prefs.cloudAsrModel.ifBlank { "未配置（点击填写）" }) { dialog = "cloud_asr_model" }
            }
            SettingRow("本地离线语言包", if (ready) "已下载 · 可用（${lang.label}）" else "未下载（点击下载）") {
                if (!ready) {
                    download = lang.code
                    progress = 0
                    scope.launch {
                        val r = AsrModelCatalog.download(context, lang.code) { p, name ->
                            progress = p; result = "下载 $name：$p%"
                        }
                        result = r.fold({ "${lang.label}语言包下载完成" }, { "下载失败：${it.message}" })
                        download = null
                        readyTick++
                    }
                }
            }
            if (download == lang.code) {
                SmallButton("下载中 $progress%（点击无操作）") {}
            } else if (ready) {
                SmallButton("删除 ${lang.label} 语言包") {
                    scope.launch {
                        result = AsrModelCatalog.delete(context, lang.code).fold({ "已删除" }, { "删除失败：${it.message}" })
                        readyTick++
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionLabel("翻译设置")
        SettingRow("翻译后端", prefs.provider.label) {
            val next = runCatching {
                TranslationEngine.Provider.entries[(prefs.provider.ordinal + 1) % TranslationEngine.Provider.entries.size]
            }.getOrDefault(TranslationEngine.Provider.YOUDAO)
            prefs.setProvider(context, next)
        }
        SettingRow("字幕显示", prefs.mode.label) { prefs.setMode(context, prefs.mode.next()) }
        SettingRow("目标语言", prefs.targetLang) { dialog = "target" }
        if (prefs.provider == TranslationEngine.Provider.AI_LLM) {
            SettingRow("快捷服务商预设", prefs.llmPreset.label) {
                prefs.applyLlmPreset(context, prefs.llmPreset.next())
            }
            SettingRow("接口地址（Base URL）", prefs.llmBaseUrl.ifBlank { "未配置（点击填写）" }) {
                dialog = "llm_url"
            }
            SettingRow("模型名称（Model）", prefs.llmModel.ifBlank { "未配置（点击填写）" }) {
                dialog = "llm_model"
            }
            SettingRow("API Key", prefs.maskApiKey()) {
                dialog = "llm_key"
            }
            SettingRow(
                "上下文记忆句数",
                if (prefs.llmContextTurns == 0) "关闭" else "前 ${prefs.llmContextTurns} 句",
            ) {
                prefs.nextLlmContextTurns(context)
            }
        } else if (prefs.provider == TranslationEngine.Provider.MTRAN) {
            SettingRow("MTranServer 地址", prefs.mtranUrl.ifBlank { "未配置（点击填写）" }) { dialog = "mtran_url" }
            SettingRow("MTranServer Token", if (prefs.mtranToken.isBlank()) "未设置" else "已设置") { dialog = "mtran_token" }
        }

        Spacer(Modifier.height(12.dp))
        SectionLabel("测试与诊断")
        SmallButton("测试当前翻译后端") {
            scope.launch {
                result = "测试中…"
                val startMs = SystemClock.elapsedRealtime()
                val (sampleFrom, sampleText, sampleContext) = when {
                    prefs.provider == TranslationEngine.Provider.AI_LLM &&
                        prefs.language == TranslationPrefs.Language.JAPANESE -> Triple(
                        "ja",
                        "うん、もう少しだけ片付けてから行くよ。",
                        listOf(TranslationEngine.ContextTurn("先輩、まだ帰らないんですか？", "前辈，你还不回去吗？")),
                    )
                    prefs.provider == TranslationEngine.Provider.AI_LLM &&
                        prefs.language == TranslationPrefs.Language.CANTONESE -> Triple(
                        "yue",
                        "未呀，一阵落街买个外卖算啦。",
                        listOf(TranslationEngine.ContextTurn("你食咗饭未呀？", "你吃过饭了吗？")),
                    )
                    prefs.provider == TranslationEngine.Provider.AI_LLM -> Triple(
                        "en",
                        "Count me in, I'll be there in ten.",
                        listOf(TranslationEngine.ContextTurn("Are we still on for tonight?", "我们今晚还按计划吗？")),
                    )
                    else -> Triple("en", "Hello, this is a subtitle test.", emptyList())
                }
                val r = TranslationEngine.translate(
                    provider = prefs.provider,
                    text = sampleText,
                    from = sampleFrom,
                    to = prefs.targetLang,
                    mtranUrl = prefs.mtranUrl,
                    mtranToken = prefs.mtranToken,
                    llmConfig = prefs.llmConfig(),
                    contextHistory = sampleContext,
                )
                val costMs = SystemClock.elapsedRealtime() - startMs
                result = r.fold(
                    { "测试成功（${costMs}ms）：${it.take(100)}" },
                    { "测试失败（${costMs}ms）：${it.message}" },
                )
            }
        }
        result?.let { Caption(it) }
    }

    when (dialog) {
        "target" -> TextInputPanel(
            title = "翻译目标语言",
            hint = "语言码，例如 zh-CN（简体中文）、zh-TW（繁体）、en、ja。",
            label = "目标语言",
            initial = prefs.targetLang,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setTargetLang(context, it.trim().ifBlank { "zh-CN" }); dialog = null },
        )
        "llm_url" -> TextInputPanel(
            title = "AI 接口地址（Base URL）",
            hint = "支持 OpenAI 兼容接口，例如 https://api.siliconflow.cn/v1 或 https://open.bigmodel.cn/api/paas/v4（自动补全 /chat/completions）。",
            label = "Base URL",
            initial = prefs.llmBaseUrl,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setLlmBaseUrl(context, it.trim()); dialog = null },
        )
        "llm_model" -> TextInputPanel(
            title = "AI 模型名称（Model）",
            hint = "例如 tencent/Hunyuan-MT-7B、glm-4-flash、hunyuan-lite、qwen-turbo、deepseek-chat。",
            label = "模型名称",
            initial = prefs.llmModel,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setLlmModel(context, it.trim()); dialog = null },
        )
        "llm_key" -> TextInputPanel(
            title = "AI API Key",
            hint = "填写对应平台申请的 API Key（无需手写 Bearer 前缀）；连接本机/局域网免鉴权网关可留空。",
            label = "API Key",
            initial = prefs.llmApiKey,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setLlmApiKey(context, it.trim()); dialog = null },
        )
        "cloud_asr_model" -> TextInputPanel(
            title = "云端语音识别模型",
            hint = "留空则自动匹配（硅基流动默认免费 FunAudioLLM/SenseVoiceSmall，Groq 默认 whisper-large-v3-turbo，OpenAI 默认 whisper-1）。",
            label = "模型名称",
            initial = prefs.cloudAsrModel,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setCloudAsrModel(context, it.trim()); dialog = null },
        )
        "mtran_url" -> TextInputPanel(
            title = "MTranServer 地址",
            hint = "例如 http://192.168.1.10:8989 或公共实例地址。",
            label = "服务地址",
            initial = prefs.mtranUrl,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setMtranUrl(context, it.trim()); dialog = null },
        )
        "mtran_token" -> TextInputPanel(
            title = "MTranServer Token",
            hint = "需要鉴权时填写，留空表示无需鉴权。",
            label = "Token",
            initial = prefs.mtranToken,
            onDismiss = { dialog = null },
            onSubmit = { prefs.setMtranToken(context, it.trim()); dialog = null },
        )
    }
}
