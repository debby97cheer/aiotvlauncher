package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ReaderSource
import com.aiotvlauncher.data.reader.legado.BookSource
import com.aiotvlauncher.data.reader.legado.LegadoReaderSource
import org.json.JSONArray
import org.json.JSONObject

/**
 * Legado 书源的导入与存储。
 *
 * ## 为什么单独一个文件
 * [ReaderHub] 负责"当前用哪个源 + 书架"，已经 300 多行；
 * 导入解析要处理一堆畸形输入（数组/对象/合集/单条、带注释、编码错乱），
 * 放进去会把它变成杂物间。
 *
 * ## 支持的导入形态
 * 1. **JSON 数组**：`[{书源},{书源}]` —— yckceo 那类"合集"最常见
 * 2. **单个对象**：`{书源}` —— 分享页里单独一条
 * 3. **带包裹层**：`{"data":[…]} / {"list":[…]}`，社区 API 常见
 * 4. **多段拼接**：几个 JSON 用换行/逗号连在一起（用户手动复制常这样）
 *
 * 解析策略是「尽量救」而不是「严格校验」：一坨文本里能抠出几条是几条，
 * 抠不出来才报错。用户导入 200 条合集时，坏掉 3 条不该让整批失败。
 */
object LegadoImport {

    private const val TAG = "LegadoImport"

    /** 一次导入的结果。 */
    data class Result(
        val sources: List<BookSource>,
        /** 被跳过的条目及原因（音频源/缺 url/重复…）。 */
        val skipped: List<String>,
        /** 整体失败时的说明。 */
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null && sources.isNotEmpty()
    }

    /**
     * 从任意文本里抠出书源。
     *
     * @param bundle 合集名（导入整包时写进去，UI 做分组）
     */
    fun parse(text: String, bundle: String = ""): Result {
        val raw = text.trim()
        if (raw.isEmpty()) return Result(emptyList(), emptyList(), "内容为空")

        val skipped = ArrayList<String>()
        val found = ArrayList<BookSource>()

        for (obj in extractObjects(raw, skipped)) {
            val src = BookSource.fromJson(obj, bundle)
            if (src == null) {
                val nm = obj.optString("bookSourceName").ifBlank { obj.optString("bookSourceUrl") }
                val type = obj.optInt("bookSourceType", 0)
                skipped.add(
                    when {
                        nm.isBlank() -> "有一条缺 bookSourceUrl"
                        type == BookSource.TYPE_AUDIO -> "「$nm」是音频源（不支持）"
                        type == BookSource.TYPE_FILE -> "「$nm」是文件源（不支持）"
                        else -> "「$nm」格式不完整"
                    }
                )
                continue
            }
            // 同 url 视为同一源，保留后出现的（更新的规则）
            found.removeAll { it.url == src.url }
            found.add(src)
        }

        if (found.isEmpty()) {
            val why = when {
                skipped.isNotEmpty() -> "没能导入：" + skipped.take(3).joinToString("；")
                else -> "没能识别出书源。请确认复制的是 Legado 书源 JSON（以 [ 或 { 开头）"
            }
            return Result(emptyList(), skipped, why)
        }
        return Result(found, skipped)
    }

    /**
     * 从文本里提取书源对象。
     *
     * 逐字符扫描找**平衡的** `{...}` 块，再判断它像不像书源。
     * 比 `JSONArray(text)` 稳：用户粘贴时常带前后说明文字、或几条 JSON 直接首尾相接。
     */
    private fun extractObjects(text: String, skipped: MutableList<String>): List<JSONObject> {
        val out = ArrayList<JSONObject>()

        // 快路径：整体就是合法 JSON。**必须**先 JSONArray 再 JSONObject：
        // 两条 JSON 首尾相接时（用户手动复制常这样），JSONObject(text) 会解析第一条
        // 就成功，把第二条丢掉——实测踩过。
        runCatching { JSONArray(text) }.getOrNull()?.let { arr ->
            collectFromArray(arr, out, skipped)
            if (out.isNotEmpty()) return out
        }
        runCatching { JSONObject(text) }.getOrNull()?.let { o ->
            // 整个文本就是一个对象时才走这里。判断依据：去掉尾部空白后以 `}` 结束
            // 且只有这一处顶层对象——用括号平衡扫描确认，否则交给慢路径。
            if (singleTopLevelObject(text)) {
                collectFromObject(o, out, skipped)
                if (out.isNotEmpty()) return out
            }
        }

        // 慢路径：扫描平衡括号，逐块尝试
        var i = 0
        while (i < text.length) {
            if (text[i] != '{') { i++; continue }
            var depth = 0
            var inStr = false
            var esc = false
            var end = -1
            var j = i
            while (j < text.length) {
                val c = text[j]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> { depth--; if (depth == 0) { end = j; break } }
                    }
                }
                j++
            }
            if (end < 0) break
            val piece = text.substring(i, end + 1)
            runCatching { JSONObject(piece) }.getOrNull()?.let { o ->
                // 已经收集过的不重复加（快路径可能已处理过一部分）
                if (looksLikeSource(o) && out.none { it.optString("bookSourceUrl") == o.optString("bookSourceUrl") }) {
                    out.add(o)
                } else if (!looksLikeSource(o)) {
                    collectFromObject(o, out, skipped)
                }
            }
            i = end + 1
        }
        return out
    }

    /** 文本是否只含一个顶层 JSON 对象（前面可能有一行说明文字）。 */
    private fun singleTopLevelObject(text: String): Boolean {
        var count = 0
        var i = 0
        while (i < text.length) {
            if (text[i] != '{') { i++; continue }
            var depth = 0
            var inStr = false
            var esc = false
            var j = i
            while (j < text.length) {
                val c = text[j]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> depth--
                    }
                }
                if (depth == 0 && j > i) break
                j++
            }
            count++
            if (count > 1) return false
            i = j + 1
        }
        return count == 1
    }

    /** 可能是一条书源，也可能是 `{"data":[…]}` 这种包裹层。 */
    private fun collectFromObject(o: JSONObject, out: MutableList<JSONObject>, skipped: MutableList<String>) {
        if (looksLikeSource(o)) {
            out.add(o)
            return
        }
        // 包裹层：看一眼各字段，找数组
        o.keys().forEach { k ->
            val arr = o.optJSONArray(k) ?: return@forEach
            collectFromArray(arr, out, skipped)
        }
    }

    private fun collectFromArray(arr: JSONArray, out: MutableList<JSONObject>, skipped: MutableList<String>) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (looksLikeSource(o)) out.add(o) else collectFromObject(o, out, skipped)
        }
    }

    /** 判定依据只看 bookSourceUrl —— Legado 里它是唯一必填项。 */
    private fun looksLikeSource(o: JSONObject): Boolean =
        o.has("bookSourceUrl") && o.optString("bookSourceUrl").isNotBlank()

    // ═════════════════════ 持久化 ═════════════════════

    private const val PREF = "nexttv_legado_sources"
    private const val K_LIST = "sources_json"

    /**
     * 读取已导入的书源。
     *
     * 存的是**原始 JSON**（`BookSource.raw`）：规则结构以后要扩展字段时，
     * 不用改存储格式、不用写迁移。读取时重新 [BookSource.fromJson] 一遍即可。
     */
    fun load(context: Context): List<BookSource> {
        val text = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(K_LIST, null).orEmpty()
        if (text.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { BookSource.fromJson(it) }
            }
        }.getOrElse {
            Log.w(TAG, "书源列表读取失败：${it.message}")
            emptyList()
        }
    }

    fun save(context: Context, list: List<BookSource>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { s ->
                val raw = s.raw
                if (raw.isBlank()) return@forEach
                arr.put(runCatching { JSONObject(raw) }.getOrNull() ?: return@forEach)
            }
            context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_LIST, arr.toString())
                .apply()
        }.onFailure { Log.w(TAG, "书源保存失败：${it.message}") }
    }

    /** 造运行时实例。 */
    fun instance(source: BookSource): ReaderSource = LegadoReaderSource(source)
}
