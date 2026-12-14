package com.aiotvlauncher.data.reader.legado

import com.aiotvlauncher.data.diag.LogFacade as Log
import cn.wanghaomiao.xpath.model.JXDocument
import cn.wanghaomiao.xpath.model.JXNode
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject

/**
 * Legado 规则引擎：单条规则的求值器。
 *
 * ## 求值流水线
 * ```
 * 规则原文
 *   │
 *   ├─ RuleSplitter.split()        拆成 core / segments / jsTail / regexParts
 *   │     （顺序见 RuleSplitter 的注释，顺序错会误伤 js 里的 &&）
 *   │
 *   ├─ 逐段求值 core                按前缀分派到 Default / CSS / XPath / JSONPath / 正则
 *   │     └─ 需要时先展开 {{…}}
 *   │
 *   ├─ 按连接符合并                   && 合并 / || 取首个非空 / %% 交错
 *   │
 *   ├─ 跑 jsTail                     结果写进 result，js 的返回值即最终值
 *   │
 *   └─ 套 regexParts                 ##pat##repl 循环替换
 * ```
 *
 * ## 元素引用（[Row]）
 * Legado 的列表规则拿到的是 **DOM 节点**，后续 name/author/bookUrl 是
 * 「相对这个节点」的子规则。所以列表求值必须保留元素，不能只留文本：
 * `evalOn(row, rule)` 会把元素塞回一个临时文档再 select。
 *
 * ## 不支持的规则（如实降级，不假装能跑）
 * - `webView:true` 的地址：要求浏览器渲染，这里只发普通 HTTP，取不到会明确报错
 * - `webJs`（模拟点击解密）：同理
 * - `{{}}` / `@js:` 里的 `source.getVariable()` 之类高级 API：提供常用子集，
 *   缺失的调用会抛错并被捕获成"这一条规则返回空"
 */
class RuleEngine(private val js: LegadoJs? = null) {

    private val TAG = "LegadoRule"

    // ═════════════════════ 上下文 ═════════════════════

    /** 一次求值的上下文。 */
    data class Ctx(
        /** 上一步结果：HTML / JSON / 纯文本。 */
        val source: String = "",
        /** 当前页面地址（拼相对地址、js 的 baseUrl）。 */
        val baseUrl: String = "",
        val key: String? = null,
        val page: Int = 1,
        val book: BookVars? = null,
        val chapter: ChapterVars? = null,
        val title: String = "",
        /** `@put`/`@get` 与 `java.put`/`java.get` 共用的变量。 */
        val vars: MutableMap<String, String> = HashMap(),
        val jsLib: String = "",
        val sourceVariable: String = "",
        /**
         * 书源的 `bookSourceComment`。
         *
         * 很多书源把公共函数（繁简转换、章节名清洗）写在这里，规则里用
         * `eval(String(source.bookSourceComment))` 注入后再调用。早期版本没把
         * 这个字段暴露给 js，`source.bookSourceComment` 是 undefined，
         * `eval("undefined")` 什么也不定义 → 后续调用抛错 → 章节名全空 →
         * 目录一条都没有（鸟鸟韩漫就是这么"没有拿到章节列表"的）。
         */
        val sourceComment: String = "",
    )

    data class BookVars(
        val name: String = "",
        val author: String = "",
        val bookUrl: String = "",
        val tocUrl: String = "",
        val origin: String = "",
        val originName: String = "",
        val kind: String = "",
        val intro: String = "",
        val coverUrl: String = "",
        /** book.getVariable() 返回值。 */
        val variable: String = "",
    )

    data class ChapterVars(
        val title: String = "",
        val url: String = "",
        val index: Int = 0,
        val baseUrl: String = "",
    )

    /** 列表条目：DOM 元素 或 一段 JSON。 */
    sealed class Row {
        data class Node(val element: Element) : Row()
        data class Json(val text: String) : Row()
    }

    // ═════════════════════ 对外入口 ═════════════════════

    /** 求一条规则，返回结果列表（已去空行）。 */
    fun eval(ctx: Ctx, rule: String): List<String> {
        val raw = rule.trim()
        if (raw.isBlank()) return emptyList()
        val split = RuleSplitter.split(raw)
        var values = evalSegments(ctx, split)
        values = runJsTail(ctx, values, split.jsTail)
        values = applyRegex(values, split.regexParts)
        return values.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** 取第一条非空结果。字段规则几乎都用这个语义。 */
    fun first(ctx: Ctx, rule: String): String? =
        eval(ctx, rule).firstOrNull()?.takeIf { it.isNotBlank() }

    /** 求一条 URL 规则并按 [baseUrl] 补全。 */
    fun firstUrl(ctx: Ctx, rule: String): String? =
        first(ctx, rule)?.let { absolutize(it, ctx.baseUrl) }

    /**
     * 列表规则 → 条目列表。
     *
     * 三种产出：
     * - js 返回 JSON 数组（`$.list[*]` 或 `<js>` 自己拼 JSON）：每条一个 [Row.Json]
     * - 正则 AllInOne：每条一个 [Row.Json]（内容是分组拼好的 JSON，见下）
     * - 选择器：每条一个 [Row.Node]
     */
    fun rows(ctx: Ctx, rule: String): List<Row> {
        val raw = rule.trim()
        if (raw.isBlank()) return emptyList()
        val split = RuleSplitter.split(raw)

        // 先把「core 是不是选择器」算出来：选择器 + js 尾段 是"节点重排"，
        // 不是"文本处理"（`//div[@id='list']/ul/li@js:Array.from(result).reverse()`）。
        // 早期把这种情况也算成文本，`Array.from(result)` 拆的是字符串，
        // 最终每条都成了单个汉字，目录直接空掉。
        val coreIsSelector = split.core.startsWith("//") || split.core.startsWith("/") ||
            split.core.startsWith("@css:", true) || split.core.startsWith("@xpath:", true) ||
            looksLikeCss(split.core)

        // js / JSONPath / 正则 这类"整段返回多行文本"的列表规则
        val isTextual = (split.jsTail.isNotBlank() && !coreIsSelector) ||
            split.core.startsWith(":") ||
            split.core.startsWith("$") ||
            split.core.startsWith("@json:", true) ||
            split.core.startsWith("<js>", true) ||
            split.core.contains("<js>", true)

        if (isTextual) {
            var values = evalSegments(ctx, split)
            values = runJsTail(ctx, values, split.jsTail)
            values = applyRegex(values, split.regexParts)
            val out = ArrayList<Row>()
            for (v in values) {
                val t = v.trim()
                if (t.isEmpty()) continue
                // js 返回 `[{...},{...}]` 时拆成多条
                if (t.startsWith("[")) {
                    val arr = runCatching { JSONArray(t) }.getOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val s = JsonPathLite.stringify(arr.opt(i)) ?: continue
                            if (s.isNotBlank()) out.add(Row.Json(s))
                        }
                        continue
                    }
                }
                // 多行文本：每行一条（js 常返回 join('\n') 的 JSON 串）
                if (t.contains('\n') && !t.startsWith("{")) {
                    t.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                        .forEach { out.add(Row.Json(it)) }
                } else {
                    out.add(Row.Json(t))
                }
            }
            return out
        }

        // 选择器列表
        val doc = parseDoc(ctx.source, ctx.baseUrl)
        val elements = selectElements(doc, split.core)
        if (split.jsTail.isNotBlank()) {
            // Legado 里列表规则的 `result` 是**节点数组**，js 的返回值也是节点数组
            //（`//div[@id='list']/ul/li@js:Array.from(result).reverse()` 是最常见的写法）。
            //
            // 早期版本走的是上面那条"文本化"分支：把节点摊平成字符串，再按行拆成
            // Row.Json —— 而 `Array.from("文本")` 会把字符串拆成**单个汉字**，
            // 之后按节点求 chapterName/chapterUrl 全部落空，目录一条都没有
            //（鸟鸟韩漫"没有拿到章节列表"就是这么来的）。
            //
            // 这里改成：注入下标数组 → js 返回下标序列 → 还原成节点，顺序按 js 的结果。
            val reordered = reorderByJs(ctx, elements, split.jsTail)
            if (reordered != null) return reordered.map { Row.Node(it) }
            return elements.map { Row.Node(it) }
        }
        return elements.map { Row.Node(it) }
    }

    /**
     * 对节点列表跑一段 js（结果应是下标数组）。
     *
     * 支持 `Array.from(result).reverse()`、`result.slice(a,b)`、`result.filter(...)`
     * 这类只做"重排/筛选"的规则；js 返回的不是下标数组时返回 null，由调用方
     * 退回原顺序——宁可少一个倒序，也不能把整页目录变成空白。
     */
    private fun reorderByJs(ctx: Ctx, elements: List<Element>, code: String): List<Element>? {
        val rt = js ?: return null
        if (elements.isEmpty()) return null
        val indices = JSONArray().apply { elements.indices.forEach { put(it) } }.toString()
        val out = runCatching { rt.execute(scopeOf(ctx, code, indices, asArray = true)) }
            .getOrNull()?.trim().orEmpty()
        if (!out.startsWith("[")) {
            Log.d(TAG, "列表 js 没返回下标数组，保留原顺序：${code.take(40)} → ${out.take(40)}")
            return null
        }
        val arr = runCatching { JSONArray(out) }.getOrNull() ?: return null
        val picked = ArrayList<Element>(arr.length())
        for (i in 0 until arr.length()) {
            val n = when (val v = arr.opt(i)) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull()
                else -> null
            } ?: continue
            elements.getOrNull(n)?.let { picked.add(it) }
        }
        return picked.takeIf { it.isNotEmpty() }
    }

    /**
     * 在列表条目上求子规则。
     *
     * 这是 Legado 的核心语义：name/author/bookUrl 等规则**相对当前条目**。
     */
    fun evalOn(ctx: Ctx, row: Row, rule: String, asUrl: Boolean = false): List<String> {
        if (rule.isBlank()) return emptyList()

        // `$1` / `$2`：AllInOne 的分组引用。条目里存了分组，直接按序号取。
        // 这条要在「把它当 JSONPath」之前拦下，否则 `$1` 会被当路径求值成空。
        val groupRef = GROUP_REF.find(rule.trim())
        if (groupRef != null && row is Row.Json) {
            val payload = RegexRowPayload.from(row.text)
            if (payload != null) {
                val n = groupRef.value.removePrefix("$").toIntOrNull() ?: 0
                val v = if (n == 0) payload.full else payload.groups.getOrNull(n - 1).orEmpty()
                val out = listOf(v).filter { it.isNotBlank() }
                return if (asUrl) out.map { absolutize(it, ctx.baseUrl) } else out
            }
        }

        val values = when (row) {
            is Row.Node -> {
                // 子规则只写一个取值指令（`href` / `text` / `src`）时，
                // 它指的是**当前条目这个元素**的属性，而不是文档的。
                // 直接把元素挂到空文档的 body 上再 select，`current` 起点是 doc，
                // 取到的会是 <html> 的 href（空串）——目录章节地址全空就是这么来的。
                val single = rule.trim()
                if (valueOp(single) != null && !single.contains("@")) {
                    val out = extract(row.element, single).map { it.trim() }.filter { it.isNotEmpty() }
                    if (asUrl) out.map { absolutize(it, ctx.baseUrl) } else out
                } else {
                    val localDoc = Document(ctx.baseUrl)
                    localDoc.outputSettings().prettyPrint(false)
                    localDoc.body().appendChild(row.element.clone())
                    val local = ctx.copy(source = localDoc.body().outerHtml(), baseUrl = ctx.baseUrl)
                    eval(local, rule)
                }
            }
            is Row.Json -> {
                val local = ctx.copy(source = row.text, baseUrl = ctx.baseUrl)
                eval(local, rule)
            }
        }
        return if (asUrl) values.map { absolutize(it, ctx.baseUrl) } else values
    }

    fun firstOn(ctx: Ctx, row: Row, rule: String, asUrl: Boolean = false): String? =
        evalOn(ctx, row, rule, asUrl).firstOrNull()?.takeIf { it.isNotBlank() }

    // ═════════════════════ 主规则分派 ═════════════════════

    private fun evalSegments(ctx: Ctx, split: RuleSplitter.Split): List<String> {
        val segs = split.segments.ifEmpty {
            listOf(RuleSplitter.Segment(split.core, RuleSplitter.Connector.NONE))
        }
        if (segs.size == 1 && segs[0].rule.isBlank()) return emptyList()

        val results = segs.map { evalOne(ctx, it.rule) }

        // 按连接符合并
        if (segs.size == 1) return results[0]
        val out = ArrayList<String>()
        var interleave: List<List<String>> = emptyList()
        for (i in segs.indices) {
            val conn = segs[i].connector
            val vals = results[i]
            when (conn) {
                RuleSplitter.Connector.NONE, RuleSplitter.Connector.AND -> out.addAll(vals)
                RuleSplitter.Connector.OR -> {
                    // || 取第一个有结果的段，后面全部忽略
                    if (vals.isNotEmpty()) return vals
                }
                RuleSplitter.Connector.INTERLEAVE -> interleave = interleave + listOf(vals)
            }
        }
        if (interleave.isNotEmpty()) {
            val maxLen = interleave.maxOf { it.size }
            for (idx in 0 until maxLen) {
                for (list in interleave) list.getOrNull(idx)?.let { out.add(it) }
            }
        }
        return out
    }

    /** 单段规则求值（不含 js / 正则尾段）。 */
    private fun evalOne(ctx: Ctx, rule: String): List<String> {
        var core = rule.trim()
        if (core.isEmpty()) return emptyList()

        // 内联 js / 占位符先展开
        if (core.contains("<js>", true) || core.contains("{{")) {
            core = expandInline(ctx, core).trim()
            if (core.isEmpty()) return emptyList()
            if (core.startsWith("[") || core.startsWith("{")) {
                // js 直接吐 JSON：整体返回
                return listOf(core)
            }
            // 展开后可能已经是一条完整地址（`https://read.douban.com/{{$.type}}/{{$.id}}/`）：
            // 那它就是结果本身，不能再当规则解析一遍（会把 `//` 认成 XPath → 返回空）。
            if (core.startsWith("http://", true) || core.startsWith("https://", true)) {
                return listOf(core)
            }
        }

        return when {
            core.startsWith("@@") -> defaultRule(ctx, core.removePrefix("@@"))
            // 前缀必须用固定长度截断：`@css:meta[property="og:novel:book_name"]`
            // 里有冒号，substringAfter(':') 会把选择器切坏（实测踩过）。
            core.startsWith("@css:", true) -> cssRule(ctx, core.substring(5))
            core.startsWith("@xpath:", true) -> xpathRule(ctx, core.substring(7))
            core.startsWith("//") || core.startsWith("/") -> xpathRule(ctx, core)
            core.startsWith("@json:", true) -> jsonRule(ctx, core.substring(6))
            // `$1`/`$2`：正则 AllInOne 的分组引用。必须在 JSONPath(`$`) 之前判断，
            // 否则 `$1` 会被当成 JSONPath 求值（返回空）。
            GROUP_REF.matches(core) -> listOf(core)
            core.startsWith("$") -> jsonRule(ctx, core)
            core.startsWith(":") -> regexList(ctx, core.substring(1))
            // 裸 CSS：`.class` / `#id` / `li[attr]` / `a>b` / `x+y` —— 真实书源里非常常见
            // （`.list_article li`、`.grid-cols-3@.pb-2`）。Legado 把它们当 jsoup 选择器。
            looksLikeCss(core) -> cssRule(ctx, core)
            else -> defaultRule(ctx, core)
        }
    }

    /**
     * 判断一段规则是不是裸 CSS 选择器。
     *
     * 只在"确认它不是 Default 规则"时才返回 true：
     * - Default 规则以 `class.` / `id.` / `tag.` / `text.` / `children` 开头
     * - 其余以 `.` `#` `[` 开头、或含 `>` `+` `~` 组合符、或纯标签名的，都按 CSS 走
     *
     * 为什么不能一律当 Default：`.list_article li` 用 Default 解析会得到
     * type=`list_article li`（一个不存在的标签名），返回空——现象是"整站搜不到书"。
     */
    private fun looksLikeCss(core: String): Boolean {
        val first = core.substringBefore('@').trim()
        if (first.isEmpty()) return false
        // 明确的 Default 前缀：交给 defaultRule
        val head = first.substringBefore('.').lowercase()
        if (head in setOf("class", "id", "tag", "text", "children")) return false
        // `li.-1` / `a.0` / `div.2`：标签名 + 数字位置，是 Default 的位置语法
        val parts = first.split(".")
        if (parts.size >= 2 && parts.drop(1).all { p -> p.trim().toIntOrNull() != null }) return false
        if (first.startsWith(".") || first.startsWith("#") || first.startsWith("[")) return true
        if (first.contains(' ') || first.contains('>') || first.contains('+') || first.contains("~")) return true
        // 纯标签名（`div` / `li`）：Default 和 CSS 结果一样，走 CSS 更快
        return parts.size == 1 && first.all { it.isLetterOrDigit() && it.code < 128 }
    }

    /** `$1` / `$12`：AllInOne 分组引用。 */
    private val GROUP_REF = Regex("^\\$\\d+$")

    // ═════════════════════ Default 规则 ═════════════════════

    /**
     * Default：`类型.名称.位置[!排除]`，段间用 `@`。
     *
     * ```
     * class.odd.0@tag.a.0@text          // 第 1 个 class=odd 里的第 1 个 a 的文本
     * tag.dd.0@tag.h1@text##全文阅读
     * .ampag@li[!0:2]@a                // 索引/区间作首规则
     * -class.item                      // 开头负号：列表倒序
     * ```
     */
    private fun defaultRule(ctx: Ctx, rule: String): List<String> {
        val doc = parseDoc(ctx.source, ctx.baseUrl)
        var segments = rule.split("@").map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return emptyList()

        // 开头 `-`：整体倒序（目录倒排常见写法）
        var reversed = false
        if (segments[0].startsWith("-") && segments[0].length > 1 &&
            !segments[0].substring(1).all { it.isDigit() }
        ) {
            reversed = true
            segments = listOf(segments[0].substring(1)) + segments.drop(1)
        }

        var current: List<Element> = listOf(doc)
        var values: List<String>? = null

        // 倒序前缀 `-`：Legado 的语义是"把整个结果列表翻转"。
        // 不能在选择过程中途翻转，因为 `li.0` 这类位置是相对于**每个父元素**
        // 的下标，跟外层列表顺序无关。所以留到最后统一处理。
        for ((i, seg) in segments.withIndex()) {
            // 末段的取值指令。注意：位置语法（`-1` / `0` / `[0:2]`）不是取值指令，
            // 早期版本把 `li.-1` 的 `-1` 误判成取值操作，导致"倒数第一项"永远取不到。
            if (i == segments.lastIndex && !looksLikeIndex(seg)) {
                val op = valueOp(seg)
                if (op != null) {
                    values = current.flatMap { extract(it, op) }
                    break
                }
            }
            current = if (seg.startsWith(".") || seg.startsWith("[") || seg.startsWith("children")) {
                pickIndices(current, seg)
            } else {
                current.flatMap { selectInScope(it, seg) }
            }
        }

        val out = values ?: current.map { it.text().trim() }
        val clean = out.filter { it.isNotEmpty() }
        return if (reversed) clean.asReversed() else clean
    }

    /** 末段是不是取值指令。 */
    private fun valueOp(seg: String): String? {
        val s = seg.trim()
        if (s.isEmpty()) return null
        val lower = s.lowercase()
        return when {
            lower == "text" || lower == "textnodes" || lower == "owntext" ||
                lower == "html" || lower == "all" || lower == "outerhtml" -> s
            lower == "href" || lower == "src" || lower == "content" || lower == "value" ||
                lower == "alt" || lower == "title" || lower == "data-src" ||
                lower == "data-original" || lower == "poster" -> s
            lower.startsWith("attr.") -> s
            // XPath 风格：@href / @content / @src
            s.startsWith("@") && s.length > 1 && !s.startsWith("@@") &&
                !s.startsWith("@css") && !s.startsWith("@js") &&
                !s.startsWith("@xpath") && !s.startsWith("@json") -> s
            else -> null
        }
    }

    private fun extract(e: Element, op: String): List<String> {
        val lower = op.lowercase()
        fun attr(name: String): List<String> =
            e.attr(name).takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()

        return when {
            lower.startsWith("attr.") -> attr(op.substringAfter('.'))
            lower.startsWith("@") -> attr(op.substring(1))
            lower == "text" -> lines(e.text())
            lower == "textnodes" -> e.textNodes().mapNotNull { it.text().takeIf { t -> t.isNotBlank() } }
            lower == "owntext" -> e.ownText().takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            lower == "html" || lower == "all" || lower == "outerhtml" -> listOf(e.html())
            lower == "href" -> attr("href")
            lower == "src" -> attr("src")
            lower == "content" -> attr("content")
            lower == "value" -> attr("value")
            lower == "alt" -> attr("alt")
            lower == "title" -> attr("title")
            lower == "poster" -> attr("poster")
            lower == "data-src" -> attr("data-src")
            lower == "data-original" -> attr("data-original")
            else -> lines(e.text())
        }
    }

    private fun lines(s: String): List<String> =
        s.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** 单个段落的选择（在给定 scope 元素内）。 */
    private fun selectInScope(scope: Element, seg: String): List<Element> {
        val parsed = parseSegment(seg) ?: return emptyList()
        val found: List<Element> = when (parsed.type) {
            "class" -> if (parsed.name.isBlank()) emptyList() else scope.getElementsByClass(parsed.name)
            "id" -> listOfNotNull(scope.getElementById(parsed.name))
            "tag" -> scope.getElementsByTag(parsed.name)
            "text" -> scope.allElements.filter { it.ownText().contains(parsed.name) }
            "children" -> scope.children()
            // 兜底：Legado 允许省略 `tag.` 前缀，直接写标签名（`li` / `div` / `a`）。
            // 真实书源里 `class.ampag@li` 这种写法极常见，早期版本这里返回空，
            // 表现是"整条目录规则一条都没取到"。
            else -> {
                val byTag = scope.getElementsByTag(parsed.type)
                if (byTag.isNotEmpty()) byTag
                else if (parsed.name.isBlank()) scope.getElementsByClass(parsed.type)
                else emptyList()
            }
        }
        return if (parsed.index.isBlank()) found else applyIndex(found, parsed.index)
    }

    private data class Segment(val type: String, val name: String, val index: String)

    /**
     * 拆 `类型.名称.位置`。
     *
     * ## 为什么从右往左找"位置段"
     * `class.note.clearfix` 这种名字里带点的写法很常见，
     * 但 `class.clearfix.0` 的末段才是位置。判断依据是"末段像不像位置语法"，
     * 不像就把整段当名字。
     *
     * ## 首段可能是纯索引
     * `tag.a.0` 里 `0` 是位置；但 `.1` / `[1]` / `children[1]` 是"对子元素取下标"，
     * 由 [pickIndices] 处理，这里返回 null 让调用方走另一条路。
     */
    private fun parseSegment(seg: String): Segment? {
        val raw = seg.trim()
        if (raw.isEmpty()) return null

        // 形态 A：`li[0:2]` / `a[!1]` —— 类型后面直接跟方括号，没有点号。
        // 这是最常写的区间形式，早期版本只看点号分隔，导致区间规则全部失效。
        val bracket = raw.indexOf('[')
        if (bracket > 0 && raw.endsWith("]")) {
            val type = raw.substring(0, bracket).trim().lowercase()
            val index = raw.substring(bracket).trim()
            if (type.isNotEmpty() && looksLikeIndex(index)) {
                return Segment(type, "", index)
            }
        }

        val parts = raw.split(".")
        if (parts.isEmpty()) return null
        val type = parts[0].trim().lowercase()
        if (type.isEmpty()) return null
        if (parts.size == 1) return Segment(type, "", "")

        // 从右往左找第一个像位置语法的段
        for (i in parts.size - 1 downTo 1) {
            val candidate = parts[i].trim()
            if (looksLikeIndex(candidate)) {
                return Segment(
                    type = type,
                    name = parts.subList(1, i).joinToString("."),
                    index = candidate,
                )
            }
        }
        return Segment(type, parts.subList(1, parts.size).joinToString("."), "")
    }

    /**
     * 末段是不是位置语法。
     *
     * 覆盖 Legado 全部写法：
     * `0` `-1` `0,2` `0:3` `0:9:2` `!0:2` `[-1:0]` `[!0:2]`
     */
    private fun looksLikeIndex(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        // 纯数字 / 负数字
        if (t.all { it.isDigit() }) return true
        if (t.startsWith("-") && t.length > 1 && t.drop(1).all { it.isDigit() }) return true
        // 方括号包裹
        if (t.startsWith("[") && t.endsWith("]") && t.length > 2) return true
        // 排除或区间
        if (t.startsWith("!")) return true
        if (t.contains(":")) {
            // `0:3` 这种；`og:novel` 这种名字里的冒号不算（两侧不是数字）
            val bits = t.split(':')
            if (bits.size in 2..3 && bits.all { b -> b.isBlank() || b.trim().toIntOrNull() != null }) return true
        }
        // `0,2`
        if (t.contains(',')) {
            val bits = t.split(',')
            if (bits.all { it.trim().toIntOrNull() != null }) return true
        }
        return false
    }

    /**
     * 位置语法：`0` `-1` `0,2` `0:3` `0:9:2` `!0:2` `[-1:0]`。
     *
     * `!` 是排除；负号既可能是"倒数第 N 个"，也可能是"整表倒序"——
     * 区分靠是否带区间：`-1` 倒数第一，`-1:0` 倒序到 0。
     */
    /**
     * 位置语法：`0` `-1` `0,2` `0:3` `0:9:2` `!0:2` `[-1:0]` `[!0:2]`
     *
     * `!` 是排除；`-` 有两种含义——`-1` 是倒数第一个，
     * `-1:0` 是"整表倒序后再取区间"。
     */
    private fun applyIndex(list: List<Element>, spec: String): List<Element> {
        var s = spec.trim()

        // 先剥方括号（`[!0:2]` / `[-1:0]` / `[1]`）
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length - 1).trim()
        if (s.isEmpty()) return list

        var reverse = false
        if (s.startsWith("-") && s.contains(":")) {
            reverse = true
            s = s.substring(1)
        }

        val exclude = s.startsWith("!")
        if (exclude) s = s.substring(1).trim()
        if (s.isEmpty()) return list

        val base = if (reverse) list.asReversed() else list
        val size = base.size

        val picked: List<Element> = when {
            s.contains(",") -> s.split(',').mapNotNull { p -> at(base, p.trim()) }
            s.contains(":") -> slice(base, s)
            else -> at(base, s)?.let { listOf(it) } ?: emptyList()
        }
        return if (exclude) base.filterNot { picked.contains(it) } else picked
    }

    private fun at(list: List<Element>, p: String): Element? {
        val n = p.toIntOrNull() ?: return null
        val i = if (n < 0) list.size + n else n
        return list.getOrNull(i)
    }

    private fun slice(list: List<Element>, spec: String): List<Element> {
        val bits = spec.split(':')
        val size = list.size
        val fromRaw = bits.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
        val toRaw = bits.getOrNull(1)?.trim()?.toIntOrNull() ?: size
        var step = bits.getOrNull(2)?.trim()?.toIntOrNull() ?: 1
        if (step == 0) return emptyList()
        val from = if (fromRaw < 0) size + fromRaw else fromRaw
        val to = if (toRaw < 0) size + toRaw else toRaw

        val out = ArrayList<Element>()
        if (step > 0) {
            var i = from
            while (i < to && i < size) { if (i >= 0) list.getOrNull(i)?.let { out.add(it) }; i += step }
        } else {
            var i = if (from >= size) size - 1 else from
            while (i > to && i >= 0) { list.getOrNull(i)?.let { out.add(it) }; i += step }
        }
        return out
    }

    /** 索引/区间直接作用于子元素：`head@.1@text`。 */
    private fun pickIndices(scopes: List<Element>, seg: String): List<Element> {
        var s = seg.trim()
        if (s.startsWith("children", true)) s = s.substring(8)
        s = s.removePrefix(".")
        if (s.isBlank()) return scopes
        val out = ArrayList<Element>()
        for (scope in scopes) out.addAll(applyIndex(scope.children(), s))
        return out
    }

    // ═════════════════════ CSS ═════════════════════

    /** `@css:选择器@取值`：jsoup select，支持 `@text` 收尾。 */
    private fun cssRule(ctx: Ctx, selector: String): List<String> {
        val sel = selector.trim()
        if (sel.isBlank()) return emptyList()
        val doc = parseDoc(ctx.source, ctx.baseUrl)

        // 末段可能是取值指令（`@css:xxx@text` / `@css:img@src`）
        val parts = sel.split("@").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return emptyList()
        val op = if (parts.size > 1) valueOp(parts.last()) else null
        val selectors = if (op != null) parts.dropLast(1) else parts
        if (selectors.isEmpty()) return emptyList()

        var current: List<Element> = listOf(doc)
        for (p in selectors) {
            val next = ArrayList<Element>()
            for (scope in current) {
                runCatching { scope.select(p) }.getOrNull()?.let { next.addAll(it) }
            }
            current = next
        }
        return if (op != null) current.flatMap { extract(it, op) }
        else current.map { it.text().trim() }.filter { it.isNotEmpty() }
    }

    // ═════════════════════ XPath ═════════════════════

    private fun xpathRule(ctx: Ctx, expr: String): List<String> {
        val e = expr.trim()
        if (e.isBlank()) return emptyList()
        val doc = parseDoc(ctx.source, ctx.baseUrl)
        val nodes = runCatching { JXDocument(doc).selN(e) }.getOrElse {
            Log.d(TAG, "XPath 失败 [$e]：${it.message}")
            return emptyList()
        }
        return nodes.mapNotNull { n ->
            runCatching {
                if (n.isText) n.getTextVal()?.trim()
                else n.element?.text()?.trim()
            }.getOrNull()
        }.filter { it.isNotEmpty() }
    }

    // ═════════════════════ JSONPath ═════════════════════

    private fun jsonRule(ctx: Ctx, path: String): List<String> {
        val p = path.trim()
        if (p.isBlank()) return emptyList()
        val root = parseJson(ctx.source) ?: return emptyList()
        return JsonPathLite.select(root, p)
            .mapNotNull { JsonPathLite.stringify(it) }
            .filter { it.isNotBlank() }
    }

    private fun parseJson(text: String): Any? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return runCatching { JSONObject(t) }.getOrNull()
            ?: runCatching { JSONArray(t) }.getOrNull()
            ?: runCatching { org.json.JSONTokener(t).nextValue() }.getOrNull()
    }

    // ═════════════════════ 正则 AllInOne ═════════════════════

    /**
     * `:正则` 列表规则。
     *
     * Legado 的语义：**每条匹配的整个匹配串是一条列表项**，
     * 后面的 chapterName/chapterUrl 再用 `$1`/`$2` 引用分组。
     *
     * 我们的做法：把每条的「匹配原文 + 分组」打包成 JSON 存进 [Row.Json]，
     * 子规则看到的是 `$1` 时就按 `$N` 取分组（见 [evalOn] 里的 `$N` 处理）。
     */
    private fun regexList(ctx: Ctx, pattern: String): List<String> {
        var p = pattern.trim()
        var reverse = false
        if (p.startsWith("-")) { reverse = true; p = p.substring(1) }
        if (p.isBlank()) return emptyList()

        val re = runCatching { Regex(p) }.getOrElse {
            Log.d(TAG, "正则编译失败 [$p]：${it.message}")
            return emptyList()
        }
        val rows = re.findAll(ctx.source).map { m ->
            val groups = (1..m.groupValues.lastIndex).map { m.groupValues[it] }
            RegexRowPayload(full = m.value, groups = groups).toJson()
        }.toList()
        return if (reverse) rows.asReversed() else rows
    }

    /** AllInOne 条目的内部表示。 */
    private data class RegexRowPayload(val full: String, val groups: List<String>) {
        fun toJson(): String = JSONObject().apply {
            put("__re_full", full)
            put("__re_groups", JSONArray().apply { groups.forEach { put(it) } })
        }.toString()

        companion object {
            fun from(json: String): RegexRowPayload? = runCatching {
                val o = JSONObject(json)
                if (!o.has("__re_full")) return@runCatching null
                val arr = o.optJSONArray("__re_groups")
                val groups = if (arr == null) emptyList()
                else (0 until arr.length()).map { arr.optString(it) }
                RegexRowPayload(o.optString("__re_full"), groups)
            }.getOrNull()
        }
    }

    // ═════════════════════ 内联 / js / 正则尾段 ═════════════════════

    /**
     * 展开规则里的 `<js>…</js>` 与 `{{…}}`。
     *
     * `<js>` 出现在**中间**时（Legado 允许它当分隔符），这里只在
     * 「整条规则就是一段 js」的情况下直接执行；否则把 js 段替换成它的结果再继续。
     */
    private fun expandInline(ctx: Ctx, text: String): String {
        var t = text

        // <js>…</js> 全段替换
        val jsBlock = Regex("<js>([\\s\\S]*?)</js>", RegexOption.IGNORE_CASE)
        if (jsBlock.containsMatchIn(t)) {
            t = jsBlock.replace(t) { m ->
                runJs(ctx, m.groupValues[1], ctx.source) ?: ""
            }
        }

        // 残留的裸 "<js>" 后面全算 js
        val openIdx = t.indexOf("<js>", ignoreCase = true)
        if (openIdx >= 0) {
            val code = t.substring(openIdx + 4).replace("</js>", "", ignoreCase = true)
            val before = t.substring(0, openIdx)
            val r = runJs(ctx, code, ctx.source) ?: ""
            t = before + r
        }

        // {{…}}
        if (t.contains("{{")) t = expandMustache(ctx, t)
        return t
    }

    /** 展开 `{{…}}`。 */
    fun expandMustache(ctx: Ctx, text: String): String {
        if (!text.contains("{{")) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val start = text.indexOf("{{", i)
            if (start < 0) { out.append(text, i, text.length); break }
            val end = text.indexOf("}}", start + 2)
            if (end < 0) { out.append(text, i, text.length); break }
            out.append(text, i, start)
            out.append(evalMustache(ctx, text.substring(start + 2, end).trim()))
            i = end + 2
        }
        return out.toString()
    }

    private fun evalMustache(ctx: Ctx, expr: String): String {
        if (expr.isBlank()) return ""

        // 明确前缀 → 当成规则递归求值
        val explicit = when {
            expr.startsWith("@@") -> expr.removePrefix("@@")
            expr.startsWith("@css:", true) -> expr
            expr.startsWith("@xpath:", true) || expr.startsWith("//") -> expr
            expr.startsWith("@json:", true) || expr.startsWith("$") -> expr
            else -> null
        }
        if (explicit != null) return eval(ctx, explicit).joinToString("\n")

        // 纯算术（{{(page-1)*20}}）
        val arith = Placeholders.apply("{{$expr}}", ctx.key, ctx.page)
        if (arith != "{{$expr}}") return arith

        // 其余按 js
        val rt = js ?: return ""
        return runCatching {
            rt.execute(scopeOf(ctx, expr, ctx.source))
        }.getOrNull().orEmpty()
    }

    private fun runJsTail(ctx: Ctx, values: List<String>, code: String): List<String> {
        if (code.isBlank()) return values
        val rt = js ?: run {
            Log.d(TAG, "跳过 js（运行时未就绪）：${code.take(50)}")
            return values
        }
        // js 的 result：
        // - 前面有选择器 → 用它的结果（单条就是那条字符串，多条按行拼）
        // - **前面没有选择器**（整条规则就是 js）→ 用 ctx.source，
        //   否则 js 拿到空串，`JSON.parse("")` 直接抛 SyntaxError
        val input = when {
            values.isEmpty() -> ctx.source
            values.size == 1 -> values[0]
            else -> values.joinToString("\n")
        }
        val out = runCatching { rt.execute(scopeOf(ctx, code, input)) }.getOrElse {
            Log.d(TAG, "js 失败：${it.message}")
            return values
        } ?: return values
        return splitJsResult(out)
    }

    private fun runJs(ctx: Ctx, code: String, result: String): String? {
        val rt = js ?: return null
        return runCatching { rt.execute(scopeOf(ctx, code, result)) }.getOrNull()
    }

    private fun scopeOf(ctx: Ctx, code: String, result: String, asArray: Boolean = false) = LegadoJs.Scope(
        code = code,
        result = result,
        baseUrl = ctx.baseUrl,
        title = ctx.title,
        book = ctx.book,
        chapter = ctx.chapter,
        vars = ctx.vars,
        jsLib = ctx.jsLib,
        sourceVariable = ctx.sourceVariable,
        sourceComment = ctx.sourceComment,
        key = ctx.key,
        page = ctx.page,
        resultAsArray = asArray,
    )

    /** js 返回数组 → 多条；返回字符串 → 一条。 */
    private fun splitJsResult(out: String): List<String> {
        val t = out.trim()
        if (t.isEmpty()) return emptyList()
        if (t.startsWith("[") && t.endsWith("]")) {
            val arr = runCatching { JSONArray(t) }.getOrNull()
            if (arr != null) {
                return (0 until arr.length()).mapNotNull { i ->
                    val v = JsonPathLite.stringify(arr.opt(i))
                    v?.takeIf { it.isNotBlank() }
                }
            }
        }
        return listOf(t)
    }

    private fun applyRegex(values: List<String>, parts: List<RuleSplitter.RegexPart>): List<String> {
        if (parts.isEmpty()) return values
        return values.map { v -> parts.fold(v) { acc, p -> p.apply(acc) } }
    }

    // ═════════════════════ 选择器（列表用） ═════════════════════

    private fun selectElements(doc: Document, rule: String): List<Element> {
        val core = rule.trim().removePrefix("@@")
        return when {
            core.startsWith("@css:", true) -> {
                val sel = core.substring(5).trim()
                runCatching { doc.select(sel) }.getOrNull()?.toList().orEmpty()
            }
            core.startsWith("@xpath:", true) -> {
                val expr = core.substring(7).trim()
                runCatching { JXDocument(doc).selN(expr) }.getOrNull()
                    ?.mapNotNull { it.element }?.toList().orEmpty()
            }
            core.startsWith("//") || core.startsWith("/") -> {
                runCatching { JXDocument(doc).selN(core) }.getOrNull()
                    ?.mapNotNull { it.element }?.toList().orEmpty()
            }
            // 裸 CSS（`.list_article li` / `.grid-cols-3@.pb-2`）：
            // 逐段 select 下去，末段的取值指令跳过
            looksLikeCss(core) -> {
                val segs = core.split("@").map { it.trim() }.filter { it.isNotEmpty() }
                var current: List<Element> = listOf(doc)
                for ((i, seg) in segs.withIndex()) {
                    if (i == segs.lastIndex && valueOp(seg) != null) break
                    val next = ArrayList<Element>()
                    for (scope in current) {
                        runCatching { scope.select(seg) }.getOrNull()?.let { next.addAll(it) }
                    }
                    current = next
                }
                current
            }
            else -> {
                var segments = core.split("@").map { it.trim() }.filter { it.isNotEmpty() }
                var reversed = false
                if (segments.isNotEmpty() && segments[0].startsWith("-") && segments[0].length > 1 &&
                    segments[0].substring(1).any { !it.isDigit() }
                ) {
                    reversed = true
                    segments = listOf(segments[0].substring(1)) + segments.drop(1)
                }
                var current: List<Element> = listOf(doc)
                for ((i, seg) in segments.withIndex()) {
                    if (i == segments.lastIndex && !looksLikeIndex(seg) && valueOp(seg) != null) break
                    current = if (seg.startsWith(".") || seg.startsWith("[") || seg.startsWith("children")) {
                        pickIndices(current, seg)
                    } else {
                        current.flatMap { selectInScope(it, seg) }
                    }
                }
                if (reversed) current.asReversed() else current
            }
        }
    }

    // ═════════════════════ 工具 ═════════════════════

    fun parseDoc(html: String, baseUrl: String): Document {
        val d = if (baseUrl.isNotBlank()) Jsoup.parse(html, baseUrl) else Jsoup.parse(html)
        d.outputSettings().prettyPrint(false)
        // 保留 <br> 的换行语义（正文抽段靠它）
        return d
    }

    /** 相对地址补全；带 `,{…}` 选项的地址只补路径部分。 */
    fun absolutize(url: String, base: String): String {
        val u = url.trim()
        if (u.isEmpty()) return u
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) return u

        val cut = if (u.endsWith("}")) u.lastIndexOf(',') else -1
        val head = (if (cut > 0) u.substring(0, cut) else u).trim()
        val tail = if (cut > 0) u.substring(cut) else ""

        if (head.startsWith("//")) {
            val scheme = if (base.startsWith("http://", true)) "http:" else "https:"
            return scheme + head + tail
        }
        val resolved = runCatching { java.net.URI(base).resolve(head).toString() }.getOrNull()
        if (resolved != null && resolved.startsWith("http", true)) return resolved + tail
        if (head.startsWith("/")) {
            val origin = runCatching {
                val uri = java.net.URI(base)
                "${uri.scheme ?: "https"}://${uri.authority}"
            }.getOrNull()
            if (origin != null) return origin + head + tail
        }
        return base.trimEnd('/') + "/" + head.removePrefix("/") + tail
    }

    /** 正文 HTML → 段落。 */
    fun htmlToParagraphs(html: String): List<String> {
        val prepared = html
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</p\\s*>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</div\\s*>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
        val text = Jsoup.parse(prepared).wholeText()
        return text.split('\n')
            .map { it.replace('\u00A0', ' ').replace(Regex("[ \\t]{2,}"), " ").trim() }
            .filter { it.isNotEmpty() }
    }

    /** 正文 HTML 里的图片（含懒加载属性）。 */
    fun htmlImages(html: String, baseUrl: String): List<String> {
        val doc = parseDoc(html, baseUrl)
        return doc.select("img").mapNotNull { img ->
            val src = sequenceOf("src", "data-src", "data-original", "data-lazy-src")
                .map { img.attr(it) }
                .firstOrNull { it.isNotBlank() }
            src?.let { absolutize(it, baseUrl) }
        }.filter { it.isNotBlank() }
    }
}
