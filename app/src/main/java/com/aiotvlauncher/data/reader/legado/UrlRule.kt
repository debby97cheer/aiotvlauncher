package com.aiotvlauncher.data.reader.legado

import org.json.JSONObject

/**
 * Legado 的 URL 规则解析：`地址,{请求选项}`。
 *
 * ## 为什么单独一个文件
 * Legado 每个 URL 字段（searchUrl / exploreUrl / tocUrl / nextContentUrl / chapterUrl）
 * 都是同一种语法：**逗号前是地址、逗号后是 JSON 选项**。
 * 但逗号在地址里也可能出现（查询串），所以不能简单 `split(',')`——
 * 必须从右往左找「后面那截能解析成 JSON 对象」的逗号。
 * 这套逻辑写错一次，所有源都会莫名其妙只请求到半截地址。
 *
 * ## 支持的选项（对照 Legado 的 [UrlOption]）
 * - `charset`：gbk 之类，缺省 utf-8
 * - `method`：GET / POST
 * - `body`：POST 体，里面也可以用 `{{key}}`/`{{page}}`
 * - `headers`：对象或 JSON 字符串
 * - `js`：访问前执行，可改 `java.url` / `java.headerMap`
 * - `webView` / `type` / `retry`：本项目不支持 WebView 加载，识别但忽略（见 [warnings]）
 */
data class UrlRule(
    val url: String,
    val method: String = "GET",
    val charset: String = "utf-8",
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
    /** 访问前要跑的 js（可修改 url/headers）。 */
    val js: String = "",
    val retry: Int = 0,
    /** 原规则里出现了本项目不支持的选项，用来说明"为什么这条规则可能不准"。 */
    val warnings: List<String> = emptyList(),
) {
    val isPost: Boolean get() = method.equals("POST", true)

    companion object {
        /**
         * 拆出「地址 + 选项」。
         *
         * 从右往左找逗号，对每个候选位置尝试把后面那截解析成 JSON 对象；
         * 第一个成功的就采纳。这样 `https://a.com/s?x=1,2` 这种地址里的逗号不会被误切。
         */
        fun parse(raw: String): UrlRule {
            val text = raw.trim()
            if (text.isBlank()) return UrlRule("")
            val cut = findOptionCut(text)
            if (cut <= 0) return UrlRule(text)

            val address = text.substring(0, cut).trim()
            val optionText = text.substring(cut + 1).trim()
            val o = runCatching { JSONObject(optionText) }.getOrNull()
                ?: return UrlRule(text)

            val warnings = ArrayList<String>()
            if (o.has("webView") && o.optString("webView").isNotBlank()) {
                warnings.add("这条规则依赖 WebView 加载页面，本应用不提供，可能取不到内容")
            }
            val type = o.optString("type")
            if (type.isNotBlank() && !type.equals("html", true)) {
                warnings.add("内容类型 $type 目前按文本处理")
            }

            return UrlRule(
                url = address,
                method = o.optString("method", "GET").ifBlank { "GET" },
                charset = o.optString("charset", "utf-8").ifBlank { "utf-8" },
                body = o.optString("body"),
                headers = parseHeaders(o.opt("headers")),
                js = o.optString("js"),
                retry = o.optString("retry").toIntOrNull() ?: 0,
                warnings = warnings,
            )
        }

        private fun findOptionCut(text: String): Int {
            // 只有以 `}` 结尾才可能有选项段
            if (!text.endsWith("}")) return -1
            var idx = text.length - 1
            while (idx > 0) {
                val c = text[idx]
                if (c == ',' || c == '，') {
                    val tail = text.substring(idx + 1).trim()
                    if (tail.startsWith("{") && runCatching { JSONObject(tail) }.isSuccess) {
                        return idx
                    }
                }
                idx--
            }
            return -1
        }

        /** headers 可能是对象，也可能是对象序列化后的字符串。 */
        fun parseHeaders(v: Any?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            when (v) {
                null, JSONObject.NULL -> Unit
                is JSONObject -> v.keys().forEach { k -> out[k] = v.optString(k) }
                is String -> {
                    val t = v.trim()
                    if (t.startsWith("{")) {
                        runCatching {
                            val o = JSONObject(t)
                            o.keys().forEach { k -> out[k] = o.optString(k) }
                        }
                    }
                }
                else -> Unit
            }
            return out
        }
    }
}

/**
 * 把规则里可能出现的一堆占位符替换掉。
 *
 * 只做**静态**替换（不含 js）：`{{key}}` / `{{page}}` / `{{(page-1)*20}}`。
 * 含 js 的 `{{...}}` 必须交给 JS 运行时算，见 [LegadoEngine.expandUrl]。
 */
object Placeholders {

    /** 粗判：这段 `{{}}` 里是不是纯算术表达式（只有 page/key/数字/运算符）。 */
    private val ARITH = Regex("^[\\s\\d+\\-*/()%.,]*$")

    /**
     * 替换 `{{page}}` / `{{key}}` 以及简单算术 `{{(page-1)*20}}`。
     *
     * 算不出来就原样保留——宁可让请求 URL 里带个 `{{...}}` 暴露问题，
     * 也不要把用户的关键词悄悄换成空串。
     */
    fun apply(text: String, key: String?, page: Int): String {
        if (!text.contains("{{")) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val start = text.indexOf("{{", i)
            if (start < 0) {
                out.append(text, i, text.length)
                break
            }
            val end = text.indexOf("}}", start + 2)
            if (end < 0) {
                out.append(text, i, text.length)
                break
            }
            out.append(text, i, start)
            val expr = text.substring(start + 2, end)
            out.append(resolveSimple(expr, key, page) ?: text.substring(start, end + 2))
            i = end + 2
        }
        return out.toString()
    }

    /**
     * 纯静态能算出就返回结果，算不出返回 null（交给 JS）。
     *
     * ## 要区分三种情况
     * 1. **就是 `key`**：原样替换成关键词（关键词里的空格要 URL 编码）
     * 2. **就是 `page`**：替换成页码
     * 3. **含 page 的算术**：`(page-1)*20` 这类自己算
     *
     * 早期版本把 `{{key}}` 也丢进算术求值（`key` 换成 `"0"`），结果关键词
     * 全变成 0——搜索永远搜到"0"。这是最容易被误当成"站点没结果"的 bug。
     */
    private fun resolveSimple(expr: String, key: String?, page: Int): String? {
        val e = expr.trim()
        if (e.isEmpty()) return null
        // 含引号/函数/模板串的交给 JS
        if (e.contains("\"") || e.contains("'") || e.contains("`")) return null
        if (e.contains("java.")) return null

        // ① 裸变量
        if (e == "key") return key?.let { enc(it) } ?: ""
        if (e == "page") return page.toString()

        // ② 纯整数
        if (e.all { it.isDigit() }) return e

        // ③ 含 page 的算术（key 不参与算术）
        if (e.contains("page") && !e.contains("key")) {
            val substituted = e.replace("page", page.toString())
            if (!ARITH.matches(substituted)) return null
            return Arithmetic.eval(substituted)?.let { format(it) }
        }

        // 其它（含 key 的四则运算之类）交给 JS
        return null
    }

    /**
     * 关键词编码。
     *
     * Legado 的 `{{key}}` 语义是"已编码的关键词"——站点 URL 里直接拼，
     * 所以中文必须转义，否则请求行里出现原始中文会被部分服务器拒掉。
     */
    private fun enc(s: String): String =
        runCatching { java.net.URLEncoder.encode(s, "UTF-8") }.getOrDefault(s)

    private fun format(d: Double): String =
        if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()
}

/**
 * 极小的算术求值器：只处理 `+ - * / ( )` 与数字。
 *
 * Legado 里 `{{(page-1)*20}}` 这种分页偏移非常常见，
 * 为它引入一个表达式库不值得，几十行递归下降足够。
 */
object Arithmetic {

    fun eval(expr: String): Double? = runCatching {
        val p = Parser(expr)
        val v = p.expression()
        if (!p.atEnd) null else v
    }.getOrNull()

    private class Parser(val s: String) {
        var i = 0
        val atEnd: Boolean get() = i >= s.length

        fun expression(): Double {
            var v = term()
            while (i < s.length) {
                skip()
                when {
                    i < s.length && s[i] == '+' -> { i++; v += term() }
                    i < s.length && s[i] == '-' -> { i++; v -= term() }
                    else -> return v
                }
            }
            return v
        }

        fun term(): Double {
            var v = factor()
            while (i < s.length) {
                skip()
                when {
                    i < s.length && s[i] == '*' -> { i++; v *= factor() }
                    i < s.length && s[i] == '/' -> { i++; v /= factor() }
                    i < s.length && s[i] == '%' -> { i++; v %= factor() }
                    else -> return v
                }
            }
            return v
        }

        fun factor(): Double {
            skip()
            if (i >= s.length) return 0.0
            val c = s[i]
            if (c == '(') {
                i++
                val v = expression()
                skip()
                if (i < s.length && s[i] == ')') i++
                return v
            }
            if (c == '-') { i++; return -factor() }
            if (c == '+') { i++; return factor() }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            return s.substring(start, i).toDoubleOrNull() ?: 0.0
        }

        fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }
    }
}
