package com.lagradost.cloudstream3.utils

import android.content.Context
import android.content.SharedPreferences

/**
 * 宿主兼容层的"长尾"部分。
 *
 * 这里面每个类的**方法描述符**都是从真实 .cs3 的 bytecode 里抠出来的
 * （tools/ext_calls.py 扫 invoke-virtual / invoke-static 的目标）。
 * 它们大多是扩展的样板代码顺手引用的东西：
 *
 * - [Event]      —— 全局事件总线，扩展在 MainActivity 上挂监听
 * - [UiText]     —— 多语言文案包装
 * - [DataStore]  —— SharedPreferences 封装
 * - [M3u8Helper] —— HLS 主列表展开
 * - [JsUnpacker] —— Dean Edwards packer 解包
 *
 * 行为尽量做到"真能用"，做不到的（比如账号系统）只保证链接得上，
 * 不假装成功：返回空集合而不是伪造数据。
 */

// ── 事件总线 ───────────────────────────────────────────────────────────────

class Event<T> {
    private val listeners = ArrayList<(T) -> Unit>()

    operator fun invoke(value: T) {
        listeners.toList().forEach { runCatching { it(value) } }
    }

    operator fun plusAssign(listener: (T) -> Unit) {
        listeners.add(listener)
    }

    operator fun minusAssign(listener: (T) -> Unit) {
        listeners.remove(listener)
    }
}

// ── 文案 ──────────────────────────────────────────────────────────────────

open class UiText(val value: String) {
    fun asString(context: Context?): String = value
    override fun toString(): String = value

    class DynamicString(value: String) : UiText(value)
    class StringResource(val resourceId: Int) : UiText(resourceId.toString()) {
        override fun toString(): String = resourceId.toString()
    }
}

// ── 存储 ──────────────────────────────────────────────────────────────────

object DataStore {
    private const val DEFAULT = "com.lagradost.cloudstream3"

    fun getSharedPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(DEFAULT, Context.MODE_PRIVATE)

    fun getDefaultSharedPrefs(context: Context): SharedPreferences = getSharedPrefs(context)

    fun getFolderName(contextPath: String?, name: String?): String = name ?: DEFAULT
}

object DataStoreHelper {
    /** 账号体系只是"链接得上"，真正同步由各自的 SyncAPI 负责。 */
    private var accountList: Array<Account> = emptyArray()
    private var keyIndex: Int = 0

    fun getAccounts(): Array<Account> = accountList

    fun setAccounts(accounts: Array<Account>) {
        accountList = accounts
    }

    fun getSelectedKeyIndex(): Int = keyIndex

    fun setSelectedKeyIndex(index: Int) {
        keyIndex = index
    }

    data class Account(
        val keyIndex: Int,
        val name: String?,
        val customImage: String?,
        val defaultImageIndex: Int,
        val lockPin: String?,
    )

    data class ResumeWatchingResult(
        val id: Int?,
        val name: String?,
        val url: String?,
        val apiName: String?,
        val season: Int?,
        val episode: Int?,
    )
}

// ── 字幕 ──────────────────────────────────────────────────────────────────

object SubtitleHelper {
    private val languages = mapOf(
        "zh" to "Chinese", "zh-cn" to "Chinese (Simplified)", "zh-tw" to "Chinese (Traditional)",
        "en" to "English", "ja" to "Japanese", "jp" to "Japanese", "ko" to "Korean",
        "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
        "pt" to "Portuguese", "ru" to "Russian", "ar" to "Arabic", "hi" to "Hindi",
        "id" to "Indonesian", "th" to "Thai", "vi" to "Vietnamese", "tr" to "Turkish",
        "pl" to "Polish", "nl" to "Dutch", "fa" to "Persian", "bn" to "Bengali",
        "tl" to "Tagalog", "ms" to "Malay", "ta" to "Tamil", "te" to "Telugu",
    )

    fun fromTagToEnglishLanguageName(tag: String?): String {
        val key = tag?.trim()?.lowercase() ?: return ""
        return languages[key] ?: languages[key.substringBefore('-')] ?: tag
    }
}

// ── HLS ───────────────────────────────────────────────────────────────────

/**
 * 注意它必须是 **class + companion**：扩展调的是
 * `M3u8Helper$Companion.generateM3u8(...)`，写成 `object` 会变成 `M3u8Helper.INSTANCE`，
 * 描述符对不上就 NoSuchMethodError。
 */
class M3u8Helper {
    companion object {
        /**
         * 展开 m3u8：如果给的是主列表（master），取所有变体；否则当成单条线路。
         * 只做"读一份 playlist"的活，不猜地址。
         */
        suspend fun generateM3u8(
            m3u8Url: String,
            referer: String? = null,
            name: String? = null,
            quality: Int? = null,
            headers: Map<String, String>? = null,
            source: String? = null,
        ): List<ExtractorLink> {
            val text = runCatching {
                com.lagradost.cloudstream3.app.get(
                    m3u8Url,
                    headers = headers ?: emptyMap(),
                    referer = referer,
                ).text
            }.getOrNull().orEmpty()
            if (text.isBlank()) return emptyList()

            val variants = Regex(
                """#EXT-X-STREAM-INF:.*?RESOLUTION=\d+x(\d+).*?\n(.+)""",
                RegexOption.IGNORE_CASE,
            ).findAll(text).mapNotNull { m ->
                val q = m.groupValues[1].toIntOrNull()
                val url = resolve(m.groupValues[2].trim(), m3u8Url)
                url to q
            }.toList()

            if (variants.isEmpty()) {
                return listOf(
                    ExtractorLink(
                        source = source ?: "M3U8",
                        name = name ?: "M3U8",
                        url = m3u8Url,
                        referer = referer,
                        quality = quality ?: Qualities.Unknown.value,
                        headers = headers
                            ?: mapOf("User-Agent" to com.lagradost.cloudstream3.USER_AGENT),
                        type = ExtractorLinkType.M3U8,
                    )
                )
            }
            return variants.map { (url, h) ->
                ExtractorLink(
                    source = source ?: "M3U8",
                    name = name ?: "M3U8",
                    url = url,
                    referer = referer,
                    quality = quality ?: (h ?: Qualities.Unknown.value),
                    headers = headers
                        ?: mapOf("User-Agent" to com.lagradost.cloudstream3.USER_AGENT),
                    type = ExtractorLinkType.M3U8,
                )
            }
        }

        private fun resolve(uri: String, base: String): String = when {
            uri.startsWith("http") -> uri
            uri.startsWith("//") -> "https:$uri"
            uri.startsWith("/") ->
                Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.get(1) + uri
            else -> base.substringBeforeLast('/') + "/" + uri
        }
    }
}

// ── JS packer ─────────────────────────────────────────────────────────────

/**
 * Dean Edwards 的 `eval(function(p,a,c,k,e,d)…)` 解包。
 *
 * 这是**真算法**，不是正则糊弄：先取出 p / a / c / k 四个参数，
 * 再把 payload 里的 base-N 词元替换回 k 里的关键词（从后往前替换，
 * 避免 `a` 被 `aa` 吃掉）。
 */
class JsUnpacker(private val packed: String) {

    fun unpack(): String? {
        val match = PATTERN.find(packed) ?: return null
        // PATTERN 捕获组：[1]=左引号 [2]=payload [3]=radix [4]=count [5]=词表引号 [6]=words
        val payload = match.groupValues[2]
        val radix = match.groupValues[3].toIntOrNull() ?: 36
        val count = match.groupValues[4].toIntOrNull() ?: return null
        val words = match.groupValues[6].split('|')

        var result = payload
        for (i in count - 1 downTo 0) {
            if (i >= words.size) continue
            val word = words[i]
            if (word.isEmpty()) continue
            val token = baseN(i, radix)
            result = Regex("\\b${Regex.escape(token)}\\b").replace(result, Regex.escapeReplacement(word))
        }
        return result
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }

    /** 把十进制数写成 radix 进制字符串（36 进制就是 base36 小写）。 */
    private fun baseN(value: Int, radix: Int): String {
        if (value == 0) return "0"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        val sb = StringBuilder()
        var n = value
        while (n > 0) {
            sb.append(digits[n % radix])
            n /= radix
        }
        return sb.reverse().toString()
    }

    private companion object {
        val PATTERN = Regex(
            """}\s*\(\s*(['"])([\s\S]*?)\1\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])([\s\S]*?)\5\s*\.split""",
        )
    }
}

// ── 杂项 ──────────────────────────────────────────────────────────────────

object AppContextUtils {
    /** 上游用来在 Activity 里打开详情页；我们没有那个 Activity，注册一个空实现。 */
    fun loadResult(apiName: String?, url: String?, name: String? = null, type: Int = 0, id: Int = 0) =
        Unit

    // 不能加 @JvmStatic：加了以后 $default 会变成"没有 receiver"的静态方法，
    // 而扩展要的是 setDefaultFocus$default(AppContextUtils, AlertDialog, int, int, Object)。
    fun setDefaultFocus(dialog: androidx.appcompat.app.AlertDialog?, direction: Int = 0) = Unit
}
