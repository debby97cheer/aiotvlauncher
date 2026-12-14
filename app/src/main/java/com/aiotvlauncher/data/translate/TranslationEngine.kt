package com.aiotvlauncher.data.translate

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 多后端文本翻译引擎（免部署公开接口）。
 *
 * 每个后端都是「给一段文本 + 源语言 + 目标语言，返回译文」。所有实现都是
 * 从零编写的 Kotlin，接口协议来自公开文档/抓包分析，不复制任何第三方代码。
 * 任一后端失败时由调用方决定降级策略（见 translateWithFallback）。
 */
object TranslationEngine {

    private const val TAG = "Translation"

    /** 翻译后端。label 用于设置页展示，id 用于持久化。 */
    enum class Provider(val id: String, val label: String, val needConfig: Boolean = false) {
        /** 依次尝试已验证可用的后端，任一成功即返回；适合不想关心网络环境的用户。 */
        AUTO("auto", "自动（依次尝试）"),
        YOUDAO("youdao", "有道翻译"),
        BING("bing", "Bing翻译"),
        DEEPL("deepl", "DeepL翻译"),
        TENCENT("tencent", "腾讯翻译"),
        GOOGLE("google", "谷歌翻译"),
        AI_LLM("ai_llm", "AI 模型（OpenAI 兼容）", needConfig = true),
        MTRAN("mtran", "MTranServer", needConfig = true);

        companion object {
            fun of(id: String): Provider = entries.firstOrNull { it.id == id } ?: AUTO
        }
    }

    /** 字幕上下文条目：前文原文 + 译文，供 AI 模型做语境消歧。 */
    data class ContextTurn(
        val source: String,
        val target: String,
    )

    /** OpenAI 兼容 AI 翻译配置。 */
    data class LlmConfig(
        val baseUrl: String = "",
        val apiKey: String = "",
        val model: String = "",
        val contextTurns: Int = 3,
    )

    /** AUTO 模式的尝试顺序：先走实测最稳的免部署接口，再退到可能需要代理的。 */
    private val AUTO_ORDER = listOf(Provider.TENCENT, Provider.YOUDAO, Provider.BING, Provider.GOOGLE)

    /** 统一翻译入口。from/to 用语言码（zh-CN / en / ja / yue ...），auto 表示自动检测。 */
    suspend fun translate(
        provider: Provider,
        text: String,
        from: String = "auto",
        to: String = "zh-CN",
        mtranUrl: String = "",
        mtranToken: String = "",
        llmConfig: LlmConfig = LlmConfig(),
        contextHistory: List<ContextTurn> = emptyList(),
    ): Result<String> = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext Result.success("")
        // AUTO：按固定顺序逐个尝试，任一成功即返回；全失败给出最后一个原因。
        if (provider == Provider.AUTO) {
            var last: Result<String> = Result.failure(IllegalStateException("没有可用的翻译后端"))
            for (p in AUTO_ORDER) {
                last = runCatching {
                    val out = dispatch(p, text, from, to, mtranUrl, mtranToken, llmConfig, contextHistory)
                    if (out.isBlank()) error("${p.label}返回空结果")
                    Log.w(TAG, "AUTO→${p.label} ok: ${out.take(60)}")
                    out
                }
                if (last.isSuccess) return@withContext last
                Log.w(TAG, "AUTO→${p.label} failed: ${last.exceptionOrNull()?.message}")
            }
            return@withContext last
        }
        runCatching {
            val out = dispatch(provider, text, from, to, mtranUrl, mtranToken, llmConfig, contextHistory)
            if (out.isBlank()) error("${provider.label}返回空结果")
            Log.w(TAG, "${provider.label} ok: ${out.take(60)}")
            out
        }.onFailure { Log.w(TAG, "${provider.label} failed: ${it.message}") }
    }

    /** 真正分发到具体后端，AUTO 不走这里。 */
    private suspend fun dispatch(
        provider: Provider,
        text: String,
        from: String,
        to: String,
        mtranUrl: String,
        mtranToken: String,
        llmConfig: LlmConfig,
        contextHistory: List<ContextTurn>,
    ): String = when (provider) {
        Provider.YOUDAO -> youdao(text, from, to)
        Provider.BING -> bing(text, from, to)
        Provider.DEEPL -> deepl(text, from, to)
        Provider.TENCENT -> tencent(text, from, to)
        Provider.GOOGLE -> google(text, from, to)
        Provider.AI_LLM -> openAiLlm(text, from, to, llmConfig, contextHistory)
        Provider.MTRAN -> mtran(text, from, to, mtranUrl, mtranToken)
        Provider.AUTO -> error("AUTO 不应进入 dispatch")
    }

    /** 按优先级依次尝试，返回第一个成功的结果；全失败则返回最后一个异常。 */
    suspend fun translateWithFallback(
        providers: List<Provider>,
        text: String,
        from: String = "auto",
        to: String = "zh-CN",
        mtranUrl: String = "",
        mtranToken: String = "",
        llmConfig: LlmConfig = LlmConfig(),
        contextHistory: List<ContextTurn> = emptyList(),
    ): Result<String> {
        var last: Result<String> = Result.failure(IllegalStateException("没有可用翻译后端"))
        for (p in providers) {
            last = translate(p, text, from, to, mtranUrl, mtranToken, llmConfig, contextHistory)
            if (last.isSuccess) return last
        }
        return last
    }

    // ── Google：translate.googleapis.com 的 gtx 公共端点，返回嵌套数组。
    //    国内网络直连通常不通，失败由调用方降级；有代理时可用。──
    private suspend fun google(text: String, from: String, to: String): String {
        val sl = if (normLang(from, "auto") == "auto") "auto" else normLang(from, "auto")
        val tl = normLang(to, "zh-CN")
        val url = "https://translate.googleapis.com/translate_a/single" +
            "?client=gtx&sl=${enc(sl)}&tl=${enc(tl)}&dt=t&q=${enc(text)}"
        val body = Http.getText(
            url,
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36",
                "Referer" to "https://translate.google.com/",
            ),
            timeoutMs = 10_000,
        )
        val arr = org.json.JSONArray(body)
        val sb = StringBuilder()
        val seg = arr.optJSONArray(0) ?: error("Google 响应无翻译段")
        for (i in 0 until seg.length()) {
            sb.append(seg.optJSONArray(i)?.optString(0).orEmpty())
        }
        return sb.toString().ifBlank { error("Google 译文为空（国内网络通常需代理）") }
    }

    // ── Bing：用 MyMemory 公共端点（无需 key）。实测返回结构为
    //    {"responseData":{"translatedText":"...","match":1},"responseStatus":200,...}
    //    —— 译文在 responseData 里，状态码在顶层（不是 response）。──
    private suspend fun bing(text: String, from: String, to: String): String {
        val pair = "${mmLang(from, "en")}|${mmLang(to, "zh-CN")}"
        val url = "https://api.mymemory.translated.net/get?q=${enc(text)}&langpair=${enc(pair)}"
        val root = JSONObject(Http.getText(url, timeoutMs = 10_000))
        val status = root.optInt("responseStatus", -1)
        if (status !in 200..299) {
            error("Bing 请求失败（${root.optString("responseDetails").ifBlank { status.toString() }}）")
        }
        val data = root.optJSONObject("responseData") ?: error("Bing 响应缺少 responseData")
        return data.optString("translatedText").ifBlank { error("Bing 译文为空") }
    }

    // ── DeepL：官方已对公开 web 端点加了版本校验，会返回「older version」提示而非译文。
    //    这里仍按 LMT_handle_jobs 协议发请求，但把该提示识别成明确错误，避免把
    //    「请升级 DeepL」当译文显示给用户。需要真正可用的 DeepL 请配置官方 API Key。──
    private suspend fun deepl(text: String, from: String, to: String): String {
        val src = deeplLang(from, "auto")
        val dst = deeplLang(to, "ZH")
        val ts = System.currentTimeMillis()
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", "LMT_handle_jobs")
            put("params", JSONObject().apply {
                put("jobs", org.json.JSONArray().put(JSONObject().apply {
                    put("kind", "default")
                    put("raw_en_sentence", text)
                    put("raw_en_context_before", org.json.JSONArray())
                    put("raw_en_context_after", org.json.JSONArray())
                    put("preferred_num_beams", 4)
                }))
                put("lang", JSONObject().apply {
                    put("user_preferred_langs", org.json.JSONArray().put("ZH").put("EN"))
                    put("source_lang_user_selected", src)
                    put("target_lang", dst)
                })
                put("priority", -1)
                put("commonJobParams", JSONObject().apply {
                    if (dst == "ZH") put("regionalVariant", "zh-Hans")
                })
                put("timestamp", ts)
            })
            put("id", (ts % 10000) * 1000 + (0..999).random())
        }.toString()
        val r = Http.postRaw(
            "https://www2.deepl.com/jsonrpc", body, "application/json",
            mapOf("Content-Type" to "application/json", "Referer" to "https://www.deepl.com/"),
            10_000,
        )
        if (r.code !in 200..299) error("DeepL HTTP ${r.code}")
        val root = JSONObject(r.body)
        val result = root.optJSONObject("result") ?: error("DeepL 响应异常")
        val beams = result.optJSONArray("translations")
            ?.optJSONObject(0)?.optJSONArray("beams") ?: error("DeepL 无译文")
        val out = beams.optJSONObject(0)?.optString("postprocessed_sentence").orEmpty()
        if (out.contains("older version", true) || out.contains("update", true) && out.length > 200) {
            error("DeepL 免费端点已被官方限制（返回版本提示），请改用其它后端或配置官方 API Key")
        }
        return out
    }

    // ── 腾讯：transmart.qq.com 的公开机器翻译端点。实测请求体为
    //    {header:{fn,client_key}, type:"plain", model_category:"normal",
    //     source:{lang,text_list:[...]}, target:{lang}}
    //    返回 {header:{ret_code:"succ"}, auto_translation:["译文"]} ──
    private suspend fun tencent(text: String, from: String, to: String): String {
        val src = qqLang(from, "en")
        val dst = qqLang(to, "zh")
        val body = JSONObject().apply {
            put("header", JSONObject().apply {
                put("fn", "auto_translation")
                put("client_key", "browser-chrome-126.0.0-Windows_10-0d5f2e6a")
            })
            put("type", "plain")
            put("model_category", "normal")
            put("source", JSONObject().apply {
                put("lang", src)
                put("text_list", org.json.JSONArray().put(text))
            })
            put("target", JSONObject().put("lang", dst))
        }.toString()
        val r = Http.postRaw(
            "https://transmart.qq.com/api/imt", body, "application/json",
            mapOf(
                "Content-Type" to "application/json",
                "Referer" to "https://transmart.qq.com/zh-CN/index",
            ),
            10_000,
        )
        if (r.code !in 200..299) error("腾讯 HTTP ${r.code}")
        val root = JSONObject(r.body)
        val retCode = root.optJSONObject("header")?.optString("ret_code")
        if (retCode != null && retCode != "succ") error("腾讯翻译失败：$retCode")
        val arr = root.optJSONArray("auto_translation") ?: error("腾讯响应缺少 auto_translation")
        return (0 until arr.length()).joinToString("") { arr.optString(it) }
    }

    // ── 有道：webtranslate 需先取 key，再用 AES-CBC 解密响应。
    //    实测协议（key 接口返回 secretKey / aesKey / aesIv）：
    //      sign  = md5("client=fanyideskweb&mysticTime={ms}&product=webfanyi&key={secretKey}")
    //      key   = MD5(aesKey 完整字符串).digest() 的 16 字节原始摘要（含 ydsecret:// 前缀）
    //      iv    = MD5(aesIv  完整字符串).digest() 的 16 字节原始摘要
    //      密文是 URL-safe base64（- 与 _），需换回 + / 再解；AES/CBC/PKCS5Padding
    //    注意：key/iv 是「MD5 摘要字节」，不是 md5 的 32 位 hex 字符串 —— 这是之前
    //    解不出来的根因。──
    private suspend fun youdao(text: String, from: String, to: String): String {
        val ms = System.currentTimeMillis().toString()
        val sign = md5("client=fanyideskweb&mysticTime=$ms&product=webfanyi&key=asdjnjfenknafdfsdfsd")
        val keyUrl = "https://dict.youdao.com/webtranslate/key" +
            "?client=fanyideskweb&product=webfanyi&appVersion=1.0.0&vendor=web" +
            "&pointParam=client%2CmysticTime%2Cproduct&keyfrom=fanyi.web" +
            "&keyid=webfanyi-key-getter&sign=$sign&mysticTime=$ms"
        val keyRoot = JSONObject(
            Http.getText(keyUrl, headers = mapOf("Referer" to "https://fanyi.youdao.com/"), timeoutMs = 10_000)
        )
        if (keyRoot.optInt("code", -1) != 0) error("有道取 key 失败：${keyRoot.optString("msg")}")
        val keyData = keyRoot.optJSONObject("data") ?: error("有道 key 数据异常")
        val secretKey = keyData.optString("secretKey")
        val aesKey = keyData.optString("aesKey")
        val aesIv = keyData.optString("aesIv")
        if (secretKey.isBlank() || aesKey.isBlank() || aesIv.isBlank()) error("有道 key 字段缺失")

        val signText = md5("client=fanyideskweb&mysticTime=$ms&product=webfanyi&key=$secretKey")
        val form = mapOf(
            "client" to "fanyideskweb", "product" to "webfanyi", "appVersion" to "1.0.0",
            "vendor" to "web", "pointParam" to "client,mysticTime,product",
            "keyfrom" to "fanyi.web", "keyid" to "webfanyi", "sign" to signText,
            "mysticTime" to ms, "i" to text,
            "from" to ydLang(from, "auto"), "to" to ydLang(to, "zh-CHS"),
            "dictResult" to "false",
        )
        val r = Http.postForm(
            "https://dict.youdao.com/webtranslate", form,
            mapOf(
                "Referer" to "https://fanyi.youdao.com",
                "Content-Type" to "application/x-www-form-urlencoded",
                "Cookie" to "OUTFOX_SEARCH_USER_ID=1796239350@10.110.96.157;",
            ),
            10_000,
        )
        val cipherText = r.body.trim().trim('"')
        if (cipherText.isBlank()) error("有道返回空响应")
        val plain = aesDecryptYd(cipherText, aesKey, aesIv)
        val root = JSONObject(plain)
        if (root.optInt("code", 0) != 0) error("有道解密后 code=${root.optInt("code")}")
        val sb = StringBuilder()
        val arr = root.optJSONArray("translateResult")
        if (arr != null) for (i in 0 until arr.length()) {
            val line = arr.optJSONArray(i) ?: continue
            for (j in 0 until line.length()) {
                sb.append(line.optJSONObject(j)?.optString("tgt").orEmpty())
            }
        }
        return sb.toString().ifBlank { error("有道译文为空") }
    }

    // ── OpenAI 兼容 AI 上下文翻译（硅基流动 / 智谱 / 腾讯混元 / 通义 / DeepSeek / 自建网关）──
    private suspend fun openAiLlm(
        text: String,
        from: String,
        to: String,
        config: LlmConfig,
        contextHistory: List<ContextTurn>,
    ): String {
        val endpoint = normalizeOpenAiEndpoint(config.baseUrl)
        val local = isLocalEndpoint(endpoint)
        val model = config.model.trim().ifBlank {
            if (local) "default" else error("未配置 AI 模型名称")
        }
        val apiKey = config.apiKey.trim()
        if (!local && apiKey.isBlank()) {
            error("未配置 AI API Key")
        }
        val payload = buildOpenAiPayload(
            text = text,
            from = from,
            to = to,
            model = model,
            contextHistory = contextHistory,
            maxContextTurns = config.contextTurns,
            disableThinking = shouldDisableThinking(endpoint, model),
        )
        val headers = mutableMapOf("Content-Type" to "application/json")
        if (apiKey.isNotBlank()) {
            headers["Authorization"] = if (apiKey.startsWith("Bearer ", ignoreCase = true)) {
                apiKey
            } else {
                "Bearer $apiKey"
            }
        }
        val r = Http.postRaw(
            url = endpoint,
            body = payload,
            contentType = "application/json; charset=utf-8",
            headers = headers,
            timeoutMs = 12_000,
            hardTimeoutMs = 15_000,
        )
        return parseOpenAiResponse(r.code, r.body, text)
    }

    /** 将用户填写的 Base URL 规范化为 OpenAI Chat Completions 完整地址。 */
    internal fun normalizeOpenAiEndpoint(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) error("未配置 AI 接口地址")
        if (trimmed.endsWith("/chat/completions", ignoreCase = true)) return trimmed
        // 兼容 /v1、/v3、/api/paas/v4、/compatible-mode/v1 等已带版本段的接口前缀
        val versionSuffix = Regex("/v\\d+$", RegexOption.IGNORE_CASE)
        return if (versionSuffix.containsMatchIn(trimmed)) {
            "$trimmed/chat/completions"
        } else {
            "$trimmed/v1/chat/completions"
        }
    }

    /** 局域网 / 本机网关允许免 Key 或省略模型名（如自建 llama.cpp / Ollama）。 */
    internal fun isLocalEndpoint(url: String): Boolean {
        val host = Regex("^https?://([^/:]+)", RegexOption.IGNORE_CASE)
            .find(url.trim())?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        if (host.isBlank()) return false
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host.startsWith("192.168.") ||
            host.startsWith("10.") ||
            host.startsWith("100.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\.").containsMatchIn(host) ||
            host.endsWith(".local") ||
            host.endsWith(".lan")
    }

    /** 硅基流动/百炼等平台上的混合思考模型（Qwen3.5/Qwen3/GLM-4.5/Hunyuan-A13B）关闭思维链以压低字幕延迟。 */
    internal fun shouldDisableThinking(endpoint: String, model: String): Boolean {
        val ep = endpoint.lowercase()
        if (!ep.contains("siliconflow.") && !ep.contains("dashscope.aliyuncs.com")) return false
        val m = model.lowercase()
        if (m.contains("instruct") || m.contains("hunyuan-mt") || m.contains("hy-mt")) return false
        return m.contains("qwen3") || m.contains("glm-4.5") || m.contains("hunyuan-a13b")
    }

    /** 构造带滚动字幕上下文的 OpenAI Chat Completions 请求体。 */
    internal fun buildOpenAiPayload(
        text: String,
        from: String,
        to: String,
        model: String,
        contextHistory: List<ContextTurn>,
        maxContextTurns: Int = 3,
        disableThinking: Boolean = false,
    ): String {
        val srcCode = from.trim().lowercase()
        val dstCode = normLang(to, "zh-CN")
        val srcLabel = llmLangLabel(srcCode)
        val dstLabel = llmLangLabel(dstCode)
        val turns = if (maxContextTurns <= 0) {
            emptyList()
        } else {
            contextHistory
                .filter { it.source.isNotBlank() && it.target.isNotBlank() }
                .takeLast(maxContextTurns.coerceAtMost(5))
        }
        val isDedicatedMt = model.contains("hunyuan-mt", ignoreCase = true) ||
            model.contains("hy-mt", ignoreCase = true)

        val messages = org.json.JSONArray()
        if (isDedicatedMt) {
            val userContent = buildString {
                if (turns.isNotEmpty()) {
                    append("以下为前文对话参考（仅用于结合语境保持人称、称谓与语气一致，不要翻译前文）：\n")
                    turns.forEachIndexed { idx, t ->
                        append(idx + 1).append(". 原文：").append(t.source.trim())
                            .append(" -> 译文：").append(t.target.trim()).append('\n')
                    }
                    append('\n')
                }
                if (srcCode == "yue" && dstCode == "zh-CN") {
                    append("请将下面这句粤语影视口语字幕意译为自然流畅的简体中文，仅输出这一句的最终译文，不要解释或加引号：\n")
                } else {
                    append("请将下面这句").append(srcLabel).append("影视字幕翻译为自然流畅的").append(dstLabel)
                        .append("，仅输出这一句的最终译文，不要解释或加引号：\n")
                }
                append(text.trim())
            }
            messages.put(JSONObject().put("role", "user").put("content", userContent))
        } else {
            val systemPrompt = if (srcCode == "yue" && dstCode == "zh-CN") {
                "你是专业影视字幕翻译。将粤语口语准确意译为自然流畅的简体中文字幕，保留语气与俚语含义。" +
                    "结合前文语境消歧，只输出【当前句】的最终译文，不要输出前文、解释、注释或引号。"
            } else {
                "你是专业影视字幕翻译。将${srcLabel}准确意译为自然流畅的${dstLabel}字幕，符合影视动漫口语习惯。" +
                    "参考前文语境消歧（人称、称谓、省略主语、专有名词），只输出【当前句】的最终译文，不要输出前文、解释、注释或引号。"
            }
            val userContent = buildString {
                if (turns.isNotEmpty()) {
                    append("【前文参考（仅理解语境，勿译）】\n")
                    turns.forEachIndexed { idx, t ->
                        append(idx + 1).append(". 原文：").append(t.source.trim())
                            .append(" | 译文：").append(t.target.trim()).append('\n')
                    }
                    append('\n')
                }
                append("【当前句】\n").append(text.trim())
            }
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            messages.put(JSONObject().put("role", "user").put("content", userContent))
        }

        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", 0.2)
            put("max_tokens", 256)
            put("stream", false)
            if (disableThinking) put("enable_thinking", false)
        }.toString()
    }

    /** 解析 OpenAI Chat Completions 响应，提取错误详情并清洗思考标签与多余前缀。 */
    internal fun parseOpenAiResponse(code: Int, body: String, sourceText: String = ""): String {
        val root = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299) {
            val errObj = root?.optJSONObject("error")
            val msg = errObj?.optString("message").orEmpty()
                .ifBlank { root?.optString("message").orEmpty() }
                .ifBlank { body.trim().take(120) }
            val hint = when (code) {
                401 -> "认证失败，请检查 API Key"
                403 -> "权限不足或地区受限"
                404 -> "接口路径或模型名不存在"
                429 -> "请求频繁或额度不足"
                else -> ""
            }
            val detail = listOf(hint, msg).filter { it.isNotBlank() }.joinToString("：")
            error("AI 接口 HTTP $code${if (detail.isNotBlank()) "（$detail）" else ""}")
        }
        val choices = root?.optJSONArray("choices") ?: error("AI 响应缺少 choices")
        if (choices.length() == 0) error("AI 响应 choices 为空")
        val first = choices.optJSONObject(0) ?: error("AI 响应结构异常")
        val msgObj = first.optJSONObject("message")
        val rawContent = when (val c = msgObj?.opt("content")) {
            is String -> c
            is org.json.JSONArray -> buildString {
                for (i in 0 until c.length()) {
                    val part = c.optJSONObject(i)
                    append(part?.optString("text").orEmpty())
                }
            }
            else -> first.optString("text")
        }
        val cleaned = cleanLlmTranslation(rawContent, sourceText)
        if (cleaned.isBlank()) error("AI 译文为空")
        return cleaned
    }

    /** 清洗 LLM 输出：剥离思维链标签、Markdown 代码块、译文前缀与多余引号。 */
    internal fun cleanLlmTranslation(raw: String, sourceText: String = ""): String {
        var s = raw.trim()
        if (s.isBlank()) return ""
        // 剥离推理模型的 <think>...</think> 块（含被 max_tokens 截断的未闭合标签）
        s = s.replace(Regex("(?is)<think>.*?</think>"), "")
        s = s.replace(Regex("(?is)<think>.*$"), "")
        s = s.trim()
        // 剥离 Markdown 代码块围栏
        val fence = Regex("^```[a-zA-Z0-9_-]*\\s*\\n?([\\s\\S]*?)\\n?```$")
        fence.matchEntire(s)?.let { s = it.groupValues[1].trim() }
        // 若模型输出了「原文：...\n译文：...」，优先取译文行
        val lines = s.lines().map { it.trim() }.filter { it.isNotBlank() }
        val explicitTarget = lines.lastOrNull {
            Regex("^(译文|翻译|中文|最终译文|Translation)\\s*[:：]", RegexOption.IGNORE_CASE).containsMatchIn(it)
        }
        s = if (explicitTarget != null) {
            explicitTarget
        } else {
            lines.joinToString(" ")
        }.trim()
        // 去掉常见前缀标签
        val prefixRe = Regex(
            "^(【当前句】|【译文】|当前句|最终译文|译文|翻译|中文|Translation|Output)\\s*[:：]?\\s*",
            RegexOption.IGNORE_CASE,
        )
        repeat(2) {
            s = s.replace(prefixRe, "").trim()
        }
        // 原文未带成对引号时，剥掉模型顺手加的外层引号
        val src = sourceText.trim()
        val pairs = listOf('"' to '"', '“' to '”', '「' to '」', '『' to '』')
        for ((l, r) in pairs) {
            if (s.length >= 2 && s.first() == l && s.last() == r && !(src.startsWith(l) && src.endsWith(r))) {
                s = s.substring(1, s.length - 1).trim()
                break
            }
        }
        return s
    }

    private fun llmLangLabel(code: String): String = when (code.trim().lowercase()) {
        "zh", "zh-cn", "cmn", "zh-chs" -> "简体中文"
        "zh-tw", "zh-hk", "zh-cht" -> "繁体中文"
        "yue" -> "粤语"
        "en", "en-us", "en-gb" -> "英语"
        "ja", "jp" -> "日语"
        "ko", "kr" -> "韩语"
        "fr" -> "法语"
        "de" -> "德语"
        "es" -> "西班牙语"
        "ru" -> "俄语"
        "auto", "" -> "原文"
        else -> code
    }

    // ── MTranServer：自托管/公共实例，POST /translate ──
    private suspend fun mtran(text: String, from: String, to: String, url: String, token: String): String {
        if (url.isBlank()) error("未配置 MTranServer 地址")
        val base = url.trimEnd('/')
        val body = "{\"text\":${jsonStr(text)}," +
            "\"from\":${jsonStr(normLang(from, "auto"))}," +
            "\"to\":${jsonStr(normLang(to, "zh-CN"))}}"
        val headers = mutableMapOf("Content-Type" to "application/json")
        if (token.isNotBlank()) headers["Authorization"] = "Bearer $token"
        val r = Http.postRaw("$base/translate", body, "application/json", headers, 10_000)
        if (r.code !in 200..299) error("MTranServer HTTP ${r.code}")
        val root = runCatching { JSONObject(r.body) }.getOrNull()
            ?: return r.body.trim('"').ifBlank { error("MTranServer 返回空") }
        return root.optString("result").ifBlank {
            root.optString("translated").ifBlank {
                root.optString("text").ifBlank { error("MTranServer 响应无译文") }
            }
        }
    }

    // ── 工具 ──
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun jsonStr(s: String) = JSONObject.quote(s)

    /** 语言码归一：通用场景用 BCP-47（zh-CN / en / ja ...），auto 保持。 */
    private fun normLang(code: String, default: String): String {
        val v = code.ifBlank { default }
        return when (v.lowercase()) {
            "auto" -> "auto"
            "zh", "zh-cn", "cmn", "yue", "zh-chs" -> "zh-CN"
            "zh-tw", "zh-hk", "zh-cht" -> "zh-TW"
            "en" -> "en"
            "ja" -> "ja"
            else -> v
        }
    }

    /** MyMemory 接受 zh-CN / zh-TW 形式；auto 用 en 兜底避免 400。 */
    private fun mmLang(code: String, default: String): String {
        val n = normLang(code, default)
        return if (n == "auto") "zh-CN" else n
    }

    /** 有道：简体是 zh-CHS（不是 zh-CN），繁体 zh-CHT（不是 zh-TW）。 */
    private fun ydLang(code: String, default: String): String = when (normLang(code, default)) {
        "auto" -> "auto"
        "zh-CN" -> "zh-CHS"
        "zh-TW" -> "zh-CHT"
        else -> normLang(code, default)
    }

    /** 腾讯：简体/繁体统一 zh（引擎自动区分），其余同通用码。 */
    private fun qqLang(code: String, default: String): String {
        val n = normLang(code, default)
        return when (n) {
            "zh-CN", "zh-TW" -> "zh"
            "auto" -> "en"  // transmart 的 source.lang 不接受 auto
            else -> n
        }
    }

    /** DeepL：大写、繁简都是 ZH（用 regionalVariant 区分），auto 保持。 */
    private fun deeplLang(code: String, default: String): String {
        val n = normLang(code, default)
        return when (n) {
            "auto" -> "auto"
            "zh-CN", "zh-TW" -> "ZH"
            else -> n.uppercase()
        }
    }

    private fun md5(s: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * 有道响应解密。
     * key = MD5(aesKey 完整字符串).digest()（16 字节原始摘要）
     * iv  = MD5(aesIv 完整字符串).digest()（16 字节原始摘要）
     * 密文是 URL-safe base64：`-`→`+`、`_`→`/`。
     */
    private fun aesDecryptYd(cipherText: String, aesKeyStr: String, aesIvStr: String): String {
        val normalized = cipherText.replace('-', '+').replace('_', '/')
        val data = android.util.Base64.decode(normalized, android.util.Base64.DEFAULT)
        val key = MessageDigest.getInstance("MD5").digest(aesKeyStr.toByteArray(Charsets.UTF_8))
        val iv = MessageDigest.getInstance("MD5").digest(aesIvStr.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(data), Charsets.UTF_8)
    }
}
