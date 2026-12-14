package com.aiotvlauncher.data.reader.legado

import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * 把一条 Legado 规则拆成「主规则 / 连接符段 / js / 正则替换」四部分。
 *
 * ## 为什么要严格按顺序拆
 * 这四个部分里都有会互相干扰的字符：
 * - js 代码里有 `&&`、`||`、`##`、`@`
 * - 正则里有 `@`、`#`
 * - CSS 选择器里有 `>`、`+`
 *
 * 一旦拆错顺序，`result.split("&&")` 就会把 js 的短路运算符切成两半，
 * 规则表现为「突然只返回半个字符串」——这类 bug 极难从现象倒推。
 *
 * ## 正确的剥离顺序（从外到内）
 * ```
 * 1. 正则尾段  ##pattern##repl   ← 一定在最外层末尾
 * 2. js 尾段    @js:code / <js>…</js>
 * 3. 连接符     && / || / %%    ← 只在剩下的纯规则部分里找
 * ```
 * 反过来做就会误伤。
 */
object RuleSplitter {

    /** 拆分结果。 */
    data class Split(
        /** 主规则（可能含连接符）。 */
        val core: String = "",
        /** 连接符拆出来的段与连接符本身。 */
        val segments: List<Segment> = emptyList(),
        /** 末尾的 js 代码；空表示没有。 */
        val jsTail: String = "",
        /** 末尾的 `##正则##替换` 链。 */
        val regexParts: List<RegexPart> = emptyList(),
    )

    /** 一段规则 + 它前面用的连接符。 */
    data class Segment(val rule: String, val connector: Connector)

    enum class Connector {
        /** 第一段，无连接符。 */
        NONE,
        /** 合并所有结果。 */
        AND,
        /** 取第一个有结果的段。 */
        OR,
        /** 交错取数：依次取每段的第 1 个、第 2 个… */
        INTERLEAVE,
    }

    /**
     * 一段 `##pattern##replacement`。
     *
     * ## `$0` 的坑
     * Java/Kotlin 的替换串要求分组引用从 `$1` 开始，`$0` 会直接抛
     * `IllegalArgumentException`（然后被 runCatching 吞掉，表现为"替换完全没生效"）。
     * 而 Legado 的替换串里 `$0` 常用来指整个匹配，所以这里自己走一遍
     * `Matcher.appendReplacement`，把 `$0` 显式补成 `matcher.group(0)`。
     */
    data class RegexPart(
        val pattern: String,
        val replacement: String,
        /** `###` 结尾：只替换第一个匹配。 */
        val onlyFirst: Boolean = false,
    ) {
        private val compiled: Pattern? by lazy {
            runCatching { Pattern.compile(pattern) }.getOrNull()
        }

        fun apply(input: String): String {
            val p = compiled ?: return input
            return runCatching {
                if (onlyFirst) {
                    // 只换第一处：手拼，避免 appendReplacement 在提前 break 时留下
                    // 未消费的尾部（那会让结果多出一段原文，实测踩过）。
                    val m = p.matcher(input)
                    if (!m.find()) return@runCatching input
                    buildString {
                        append(input, 0, m.start())
                        append(expand(m))
                        append(input, m.end(), input.length)
                    }
                } else {
                    val m = p.matcher(input)
                    val sb = StringBuffer()
                    while (m.find()) m.appendReplacement(sb, expand(m))
                    m.appendTail(sb)
                    sb.toString()
                }
            }.getOrDefault(input)
        }

        /** 把 Legado 的 `$N` 展开成字面量（不用 Java 的替换语法，避开 `$0` 坑）。 */
        private fun expand(m: Matcher): String {
            val sb = StringBuilder()
            var i = 0
            var sawGroupRef = false
            while (i < replacement.length) {
                val c = replacement[i]
                if (c == '$' && i + 1 < replacement.length && replacement[i + 1].isDigit()) {
                    var j = i + 1
                    while (j < replacement.length && replacement[j].isDigit()) j++
                    val n = replacement.substring(i + 1, j).toIntOrNull() ?: 0
                    if (n in 0..m.groupCount()) sb.append(m.group(n).orEmpty())
                    sawGroupRef = true
                    i = j
                } else if (c == '\\' && i + 1 < replacement.length) {
                    val n = replacement[i + 1]
                    sb.append(when (n) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> n })
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            // appendReplacement 只对 `$` 和 `\` 敏感。
            // 没做过分组展开时原样返回，别把用户写的 `$` 弄成 `\$`（那会显示字面反斜杠）。
            if (!sawGroupRef) return sb.toString().replace("\\", "\\\\")
            return sb.toString().replace("\\", "\\\\").replace("$", "\\$")
        }
    }

    /**
     * 拆分。
     *
     * @param raw 规则原文
     */
    fun split(raw: String): Split {
        val text = raw.trim()
        if (text.isEmpty()) return Split()

        // ① 正则尾段：从**第一个** `##` 起全是替换链
        val (head, regexParts) = splitRegexTail(text)

        // ② js 尾段
        val (main, jsTail) = splitJsTail(head)

        // ③ 连接符
        val segments = splitConnectors(main)

        return Split(
            core = segments.firstOrNull()?.rule.orEmpty(),
            segments = segments,
            jsTail = jsTail,
            regexParts = regexParts,
        )
    }

    // ───────────────────── ① 正则尾段 ─────────────────────

    /**
     * `##pat##repl` / `##pat##repl###` / `##pat` / 多段串联。
     *
     * `###` 结尾表示 OnlyOne（只替换第一个匹配）。实现上先剥掉那个多余的 `#`，
     * 剩下的按 `##` 切成 `["", pat, repl, pat2, repl2, …]`，成对取出。
     */
    private fun splitRegexTail(text: String): Pair<String, List<RegexPart>> {
        val idx = text.indexOf("##")
        if (idx < 0) return text to emptyList()

        val head = text.substring(0, idx)
        var tail = text.substring(idx)

        var onlyFirst = false
        if (tail.endsWith("###")) {
            onlyFirst = true
            tail = tail.dropLast(1) // 变回以 ## 结尾，便于按 ## 切分
        }

        val bits = tail.split("##")
        val parts = ArrayList<RegexPart>()
        var i = 1
        while (i < bits.size) {
            val pattern = bits[i]
            val repl = bits.getOrNull(i + 1).orEmpty()
            if (pattern.isNotEmpty()) {
                // 是否"最后一对"：后面再没有非空 pattern 了。
                // 不能只看下标，因为 Kotlin 的 split 会保留尾部空串
                // （`##变##X###` → ["","变","X",""]，size=4）。
                val isLastPair = (i + 2 >= bits.size) ||
                    bits.drop(i + 2).all { it.isEmpty() }
                parts.add(
                    RegexPart(
                        pattern = pattern,
                        replacement = repl,
                        onlyFirst = onlyFirst && isLastPair,
                    )
                )
            }
            i += 2
        }
        return head to parts
    }

    // ───────────────────── ② js 尾段 ─────────────────────

    private val JS_MARK = "@js:"

    /**
     * 抽出 js。
     *
     * 三种形态：
     * 1. `@js:code`（最常见，一定在末尾）
     * 2. `<js>code</js>` 包住整条规则
     * 3. `规则<js>code</js>` 后面还可能跟规则 —— Legado 支持，这里只按
     *    「`<js>` 之后全是 js」处理，并记入 [Split]（由引擎侧提示降级）
     */
    private fun splitJsTail(text: String): Pair<String, String> {
        // `@js:` 优先，它是最明确的标记
        val at = text.indexOf(JS_MARK, ignoreCase = true)
        if (at >= 0) {
            val main = text.substring(0, at).trim()
            val code = text.substring(at + JS_MARK.length).trim()
            return main to code
        }

        val open = text.indexOf("<js>", ignoreCase = true)
        if (open >= 0) {
            val main = text.substring(0, open).trim()
            val rest = text.substring(open + 4)
            val code = rest.replace(Regex("</js>\\s*$", RegexOption.IGNORE_CASE), "").trim()
            return main to code
        }

        // 裸 js：整条规则以 js 语法开头，且不像任何选择器。
        // 真实书源里 `<js>` 之外的整段 js 很常见（比如番茄的 bookList 直接是
        // `(function(){…})()`）。不认这种写法的话，列表规则会被当 Default 解析成空。
        if (looksLikeBareJs(text)) {
            return "" to text
        }

        // 只有 </js> 没有 <js>：源里的残缺写法（如 `…@textjava.t2s(result);</js>`）
        // 这种规则实际是坏的，当"无 js"处理，让主规则照常跑。
        return text to ""
    }

    /** 判断是不是一整段 js 代码。 */
    private fun looksLikeBareJs(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        // 明确的选择器前缀：不是 js
        if (t.startsWith("@css", true) || t.startsWith("@XPath", true) ||
            t.startsWith("@json", true) || t.startsWith("//") || t.startsWith("$")
        ) return false
        if (t.startsWith("class.") || t.startsWith("id.") || t.startsWith("tag.") ||
            t.startsWith("text.") || t.startsWith("children")
        ) return false
        // 常见 js 形态
        if (t.startsWith("(function") || t.startsWith("function") || t.startsWith("!")) return true
        if (t.startsWith("var ") || t.startsWith("let ") || t.startsWith("const ") ||
            t.startsWith("return ")
        ) return true
        // `JSON.parse(...)` / `java.xxx(...)` 这类调用式
        if (Regex("^[A-Za-z_$][\\w$.]*\\s*\\([\\s\\S]*\\)\\s*;?$").matches(t)) return true
        // 含 js 语句特征：多行、有分号结尾、有 `=>`、有 `?.`
        if (t.contains("=>") || t.contains("?.") || t.contains("??")) return true
        if (t.contains('\n') && (t.contains("var ") || t.contains("java."))) return true
        return false
    }

    // ───────────────────── ③ 连接符 ─────────────────────

    private val CONNECTOR = Regex("(&&|\\|\\||%%)")

    /**
     * 按 `&&` / `||` / `%%` 切段。
     *
     * 注意：这里的输入已经不含 js 与正则，所以不用担心误伤运算符。
     */
    private fun splitConnectors(main: String): List<Segment> {
        val text = main.trim()
        if (text.isEmpty()) return emptyList()

        val matches = CONNECTOR.findAll(text).toList()
        if (matches.isEmpty()) {
            return listOf(Segment(text, Connector.NONE))
        }

        val out = ArrayList<Segment>()
        var start = 0
        var connector = Connector.NONE
        for (m in matches) {
            val rule = text.substring(start, m.range.first).trim()
            if (rule.isNotEmpty()) out.add(Segment(rule, connector))
            connector = when (m.value) {
                "&&" -> Connector.AND
                "||" -> Connector.OR
                else -> Connector.INTERLEAVE
            }
            start = m.range.last + 1
        }
        val last = text.substring(start).trim()
        if (last.isNotEmpty()) out.add(Segment(last, connector))

        return out.ifEmpty { listOf(Segment(text, Connector.NONE)) }
    }
}
