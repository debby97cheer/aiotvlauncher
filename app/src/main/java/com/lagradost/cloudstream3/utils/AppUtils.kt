package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.mapper
import java.net.URLEncoder

/**
 * 扩展里用 `StringUtils.encodeUri(query)` 拼查询串。
 *
 * 注意这是 **object 的实例方法**（字节码 `StringUtils.INSTANCE.encodeUri` + invoke-virtual），
 * 加 @JvmStatic 会变成静态方法，扩展就抛 IncompatibleClassChangeError。
 */
object StringUtils {
    fun encodeUri(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun decodeUri(s: String): String = java.net.URLDecoder.decode(s, "UTF-8")

    /** 上游还有 `encodeUrl`（和 encodeUri 的区别是不转 `+`）。 */
    fun encodeUrl(s: String): String = URLEncoder.encode(s, "UTF-8")
}

object AppUtils {
    /** 上游是 Jackson，这里一致；扩展用它把 LoadResponse 序列化成 dataUrl。 */
    fun toJson(value: Any?): String = mapper.writeValueAsString(value)

    fun <T : Any> tryParseJson(text: String, clazz: Class<T>): T? =
        runCatching { mapper.readValue(text, clazz) }.getOrNull()

    fun parseJson(text: String, clazz: Class<*>): Any? =
        runCatching { mapper.readValue(text, clazz) }.getOrNull()

    fun parseJsonToArray(text: String): List<Any?>? =
        runCatching {
            mapper.readValue(text, Array<Any>::class.java).toList()
        }.getOrNull()
}
