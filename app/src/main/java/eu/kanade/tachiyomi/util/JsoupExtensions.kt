@file:JvmName("JsoupExtensionsKt")

package eu.kanade.tachiyomi.util

import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Aniyomi 的 `JsoupExtensions`：扩展里写 `response.asJsoup()` / `response.asJsoup("gbk")`。
 *
 * 签名字节码：`asJsoup$default(Lokhttp3/Response;Ljava/lang/String;ILjava/lang/Object;)Lorg/jsoup/nodes/Document;`
 * 所以必须带一个可空的 charset 默认参数 —— `$default` 是 Kotlin 为默认参数生成的桥。
 */
fun Response.asJsoup(charset: String? = null): Document {
    val body = body ?: return Jsoup.parse("")
    val bytes = body.bytes()
    val resolved = charset
        ?: Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(header("Content-Type").orEmpty())
            ?.groupValues?.get(1)
    val html = if (resolved.isNullOrBlank()) {
        String(bytes, Charsets.UTF_8)
    } else {
        runCatching { String(bytes, charset(resolved)) }.getOrElse { String(bytes, Charsets.UTF_8) }
    }
    return Jsoup.parse(html, request.url.toString())
}
