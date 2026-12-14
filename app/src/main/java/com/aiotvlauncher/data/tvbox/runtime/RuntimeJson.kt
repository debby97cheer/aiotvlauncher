package com.aiotvlauncher.data.tvbox.runtime

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * 运行时上下文层的 JSON 工具。
 *
 * 这一层刻意**不碰 org.json**：org.json 是 Android 框架类，在 JVM 单元测试里是
 * 只有桩的 android.jar，一调用就 "Method ... not mocked"。改用宿主已经依赖的
 * Jackson（CloudStream 扩展 ABI 的硬依赖），Android 与 JVM 两边行为一致，测试才能
 * 真正跑到解析逻辑本身，而不是跑到桩上。
 *
 * [clean] 与 [com.aiotvlauncher.data.tvbox.TvBoxConfigParser] 的清洗规则保持同构：
 * TVBox 生态的配置普遍带 // 行注释、/* */ 块注释、行首 # 注释、尾逗号和外层说明文字，
 * 直接交给严格 JSON 解析器会整份失败。
 */
internal object RuntimeJson {

    private val mapper = ObjectMapper()
    private val mapType = object : TypeReference<Map<String, Any?>>() {}
    private val listType = object : TypeReference<List<Any?>>() {}

    fun readMap(text: String): Map<String, Any?>? = runCatching {
        mapper.readValue(clean(text), mapType)
    }.getOrNull()

    fun readList(text: String): List<Any?>? = runCatching {
        mapper.readValue(clean(text), listType)
    }.getOrNull()

    fun readAny(text: String): Any? = runCatching {
        mapper.readValue(clean(text), Any::class.java)
    }.getOrNull()

    fun stringify(value: Any?): String =
        runCatching { mapper.writeValueAsString(value) }.getOrDefault("null")

    /** 任意 JSON 值 → 字符串。对象/数组序列化成 JSON 文本，标量直接转字符串。 */
    fun scalar(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Map<*, *>, is Iterable<*>, is Array<*> -> stringify(value)
        else -> value.toString()
    }

    /** 把「人写的」配置清洗成严格 JSON。只删字符串外的注释与尾逗号。 */
    fun clean(raw: String): String {
        var s = raw.trim().removePrefix("\uFEFF")
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start >= 0 && end > start) s = s.substring(start, end + 1)

        // pass 1：去注释（区分字符串内外、处理转义）
        val noComments = StringBuilder(s.length)
        var i = 0
        var inString = false
        var escaped = false
        var lineHasContent = false
        while (i < s.length) {
            val c = s[i]
            if (inString) {
                noComments.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            when {
                c == '"' -> {
                    inString = true
                    lineHasContent = true
                    noComments.append(c)
                    i++
                }
                c == '/' && i + 1 < s.length && s[i + 1] == '/' -> {
                    while (i < s.length && s[i] != '\n') i++
                }
                c == '/' && i + 1 < s.length && s[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < s.length && !(s[i] == '*' && s[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(s.length)
                }
                // # 只有行首才算注释，别吃掉 URL 里的 #fragment
                c == '#' && !lineHasContent -> {
                    while (i < s.length && s[i] != '\n') i++
                }
                else -> {
                    if (c == '\n') lineHasContent = false else if (!c.isWhitespace()) lineHasContent = true
                    noComments.append(c)
                    i++
                }
            }
        }

        // pass 2：去尾逗号
        val text = noComments.toString()
        val out = StringBuilder(text.length)
        inString = false
        escaped = false
        i = 0
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                out.append(c)
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                out.append(c)
                i++
                continue
            }
            if (c == ',') {
                var j = i + 1
                while (j < text.length && text[j].isWhitespace()) j++
                if (j < text.length && (text[j] == '}' || text[j] == ']')) {
                    i++
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString().trim()
    }
}
