package com.aiotvlauncher.data.reader.legado

import org.json.JSONArray
import org.json.JSONObject

/**
 * 精简版 JSONPath。
 *
 * ## 为什么不引 jayway/json-path
 * 那条链要额外带 json-smart，而且部分 JsonProvider 会碰 `java.beans`——
 * 这个包在 Android 上是残缺的，出错时机还不在编译期。
 * 书源里实际用到的 JSONPath 语法非常集中（见下），自己实现 200 行更可控。
 *
 * ## 支持的语法
 * ```
 * $.a.b           字段
 * $['a']          带引号字段
 * $.a[0]          下标（负数从尾部数）
 * $.a[0,2]        多下标
 * $.a[1:4]        切片（含 step：1:9:2）
 * $.a[*]          数组全取
 * $.*             对象全取
 * $..name         递归找字段
 * $..*            递归全取
 * $.[*]           容错写法（点号后跟括号）
 * $[?(@.x)]       存在性过滤
 * $[?(@.x == 'y')] / != / > / >= / < / <=
 * ```
 *
 * ## 结果
 * 一律返回**扁平的值列表**：命中一个对象就是该对象，命中多个就是多条。
 * 取标量时调用方用 [first] 拿第一个，空则返回 null——
 * 这和 Legado 的"取第一条"语义一致。
 */
object JsonPathLite {

    /** 对已解析的 JSON 根节点求值。 */
    fun select(root: Any?, path: String): List<Any?> {
        val p = path.trim()
        if (p.isEmpty() || p == "$") return listOf(root)
        return runCatching { evaluate(root, p) }.getOrDefault(emptyList())
    }

    /** 取第一个结果并转成字符串；空/JSON null 返回 null。 */
    fun first(root: Any?, path: String): String? {
        val v = select(root, path).firstOrNull() ?: return null
        return stringify(v)
    }

    /** 把任意 JSON 值转成字符串；对象/数组给 JSON 文本。 */
    fun stringify(v: Any?): String? = when (v) {
        null, JSONObject.NULL -> null
        is String -> v
        is JSONObject, is JSONArray, is Map<*, *>, is List<*> -> v.toString()
        is Boolean -> v.toString()
        is Number -> trimNumber(v)
        else -> v.toString()
    }

    /** 17.0 不该显示成 "17.0"。 */
    private fun trimNumber(n: Number): String {
        val d = n.toDouble()
        return if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 9.0e15) d.toLong().toString()
        else n.toString()
    }

    // ───────────────────── 求值 ─────────────────────

    private fun evaluate(root: Any?, path: String): List<Any?> {
        var current: List<Any?> = listOf(root)
        val steps = parse(path)
        for (step in steps) {
            val next = ArrayList<Any?>()
            for (node in current) next.addAll(applyStep(node, step))
            current = next
        }
        return current
    }

    private sealed class Step {
        data class Field(val name: String) : Step()
        data class Index(val indices: List<Int>, val slice: Slice? = null) : Step()
        object Wildcard : Step()
        data class Recursive(val name: String?) : Step()
        data class Filter(val predicate: Predicate) : Step()
    }

    private data class Slice(val from: Int?, val to: Int?, val step: Int)

    private data class Predicate(
        val field: String?,
        val op: String?,
        val value: String?,
    ) {
        fun test(node: Any?): Boolean {
            val v = if (field == null) node else childOf(node, field)
            if (op == null) {
                // 存在性：非 null 且不是空串/false
                return when (v) {
                    null, JSONObject.NULL -> false
                    is String -> v.isNotEmpty()
                    is Boolean -> v
                    is JSONArray -> v.length() > 0
                    is JSONObject -> v.length() > 0
                    else -> true
                }
            }
            val left = JsonPathLite.stringify(v) ?: ""
            val right = value ?: ""
            val ln = left.toDoubleOrNull()
            val rn = right.toDoubleOrNull()
            return when (op) {
                "==", "=" -> if (ln != null && rn != null) ln == rn else left == right
                "!=" -> if (ln != null && rn != null) ln != rn else left != right
                ">" -> (ln != null && rn != null) && ln > rn
                ">=" -> (ln != null && rn != null) && ln >= rn
                "<" -> (ln != null && rn != null) && ln < rn
                "<=" -> (ln != null && rn != null) && ln <= rn
                else -> false
            }
        }
    }

    private fun childOf(node: Any?, field: String): Any? = when (node) {
        is JSONObject -> fieldFrom(node, field)
        is JSONArray -> {
            val i = field.toIntOrNull()
            if (i != null && i >= 0 && i < node.length()) node.opt(i) else null
        }
        is Map<*, *> -> node[field]
        else -> null
    }

    private fun fieldFrom(o: JSONObject, name: String): Any? {
        if (!o.has(name)) return null
        val v = o.opt(name)
        return if (v == JSONObject.NULL) null else v
    }

    private fun applyStep(node: Any?, step: Step): List<Any?> = when (step) {
        is Step.Field -> listOfNotNull(node?.let { fieldOf(it, step.name) })

        is Step.Index -> {
            val arr = node as? JSONArray ?: return emptyList()
            val size = arr.length()
            if (step.slice != null) {
                val s = step.slice
                val from = normalize(s.from ?: 0, size)
                val to = normalize(s.to ?: size, size)
                val st = if (s.step == 0) 1 else s.step
                val out = ArrayList<Any?>()
                var i = from
                if (st > 0) while (i < to && i < size) { if (i >= 0) out.add(arr.opt(i)); i += st }
                else while (i > to && i >= 0) { if (i < size) out.add(arr.opt(i)); i += st }
                out
            } else {
                step.indices.mapNotNull { idx ->
                    val i = if (idx < 0) size + idx else idx
                    if (i in 0 until size) arr.opt(i) else null
                }
            }
        }

        Step.Wildcard -> when (node) {
            is JSONArray -> (0 until node.length()).map { node.opt(it) }
            is JSONObject -> node.keys().asSequence().map { node.opt(it) }.toList()
            is Map<*, *> -> node.values.toList()
            is List<*> -> node.toList()
            else -> emptyList()
        }

        is Step.Recursive -> {
            val out = ArrayList<Any?>()
            walk(node, step.name, out)
            out
        }

        is Step.Filter -> {
            val items: List<Any?> = when (node) {
                is JSONArray -> (0 until node.length()).map { node.opt(it) }
                is JSONObject -> node.keys().asSequence().map { node.opt(it) }.toList()
                else -> listOf(node)
            }
            items.filter { step.predicate.test(it) }
        }
    }

    private fun normalize(i: Int, size: Int): Int = if (i < 0) size + i else i

    private fun fieldOf(node: Any?, name: String): Any? = when (node) {
        is JSONObject -> fieldFrom(node, name)
        is JSONArray -> name.toIntOrNull()?.let { i ->
            val idx = if (i < 0) node.length() + i else i
            if (idx in 0 until node.length()) node.opt(idx) else null
        }
        is Map<*, *> -> node[name]
        is List<*> -> name.toIntOrNull()?.let { node.getOrNull(it) }
        else -> null
    }

    /** 递归下降：name 为 null 时收集所有子节点。 */
    private fun walk(node: Any?, name: String?, out: MutableList<Any?>) {
        when (node) {
            is JSONObject -> {
                node.keys().forEach { k ->
                    val v = fieldFrom(node, k)
                    if (name == null) {
                        if (v != null) out.add(v)
                        walk(v, null, out)
                    } else if (k == name) {
                        if (v != null) out.add(v)
                    }
                    if (name != null) walk(v, name, out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) walk(node.opt(i), name, out)
            }
            is Map<*, *> -> node.forEach { (k, v) ->
                if (name == null) { if (v != null) out.add(v); walk(v, null, out) }
                else { if (k == name && v != null) out.add(v); walk(v, name, out) }
            }
            is List<*> -> node.forEach { walk(it, name, out) }
        }
    }

    // ───────────────────── 路径解析 ─────────────────────

    private fun parse(path: String): List<Step> {
        val steps = ArrayList<Step>()
        var i = 0
        val s = path
        // 起点：$ 或裸字段
        if (i < s.length && s[i] == '$') i++

        while (i < s.length) {
            when (s[i]) {
                '.' -> {
                    if (i + 1 < s.length && s[i + 1] == '.') {
                        // 递归
                        i += 2
                        if (i < s.length && s[i] == '*') { i++; steps.add(Step.Recursive(null)) }
                        else {
                            val st = i
                            while (i < s.length && s[i] != '.' && s[i] != '[') i++
                            val nm = s.substring(st, i)
                            steps.add(Step.Recursive(nm.ifBlank { null }))
                        }
                    } else {
                        i++
                        if (i < s.length && s[i] == '*') { i++; steps.add(Step.Wildcard) }
                        else if (i < s.length && s[i] == '[') continue
                        else {
                            val st = i
                            while (i < s.length && s[i] != '.' && s[i] != '[') i++
                            val nm = s.substring(st, i).trim('\'', '"')
                            if (nm.isNotEmpty()) steps.add(Step.Field(nm))
                        }
                    }
                }
                '[' -> {
                    val close = findClose(s, i)
                    if (close < 0) { i++; continue }
                    val body = s.substring(i + 1, close).trim()
                    i = close + 1
                    if (body.isEmpty()) continue
                    when {
                        body == "*" -> steps.add(Step.Wildcard)
                        body.startsWith("?") -> {
                            val expr = body.removePrefix("?").trim().removePrefix("(").removeSuffix(")")
                            steps.add(Step.Filter(parsePredicate(expr)))
                        }
                        body.startsWith("'") || body.startsWith("\"") -> {
                            steps.add(Step.Field(body.trim('\'', '"')))
                        }
                        body.contains(":") -> steps.add(Step.Index(emptyList(), parseSlice(body)))
                        else -> {
                            val idx = body.split(',').mapNotNull { it.trim().toIntOrNull() }
                            steps.add(Step.Index(idx))
                        }
                    }
                }
                else -> {
                    // 裸字段（如 `list[*]` 没写 $.）
                    val st = i
                    while (i < s.length && s[i] != '.' && s[i] != '[') i++
                    val nm = s.substring(st, i).trim()
                    if (nm.isNotEmpty()) steps.add(Step.Field(nm))
                }
            }
        }
        return steps
    }

    private fun findClose(s: String, open: Int): Int {
        var depth = 0
        var quote = '\u0000'
        var i = open
        while (i < s.length) {
            val c = s[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else when (c) {
                '\'', '"' -> quote = c
                '[' -> depth++
                ']' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return -1
    }

    private fun parseSlice(body: String): Slice {
        val parts = body.split(':')
        val from = parts.getOrNull(0)?.trim()?.toIntOrNull()
        val to = parts.getOrNull(1)?.trim()?.toIntOrNull()
        val st = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 1
        return Slice(from, to, st)
    }

    private val OPS = listOf("==", "!=", ">=", "<=", ">", "<", "=")

    private fun parsePredicate(expr: String): Predicate {
        // @.field op 'value'
        val clean = expr.trim().removePrefix("@").removePrefix(".")
        for (op in OPS) {
            val idx = clean.indexOf(op)
            if (idx > 0) {
                val field = clean.substring(0, idx).trim().trim('\'', '"')
                val value = clean.substring(idx + op.length).trim().trim('\'', '"')
                return Predicate(field.ifBlank { null }, op, value)
            }
        }
        return Predicate(clean.trim('\'', '"').ifBlank { null }, null, null)
    }
}
