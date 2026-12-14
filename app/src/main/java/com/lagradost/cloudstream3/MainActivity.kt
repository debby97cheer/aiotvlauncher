package com.lagradost.cloudstream3

import com.fasterxml.jackson.databind.DeserializationFeature
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ResponseParser
import kotlin.reflect.KClass

/**
 * 扩展里所有网络请求都这么写：`app.get(url).text`。
 * 反汇编看到的是 `MainActivityKt.getApp()`，所以 `app` 必须是本文件（MainActivity.kt）
 * 里的顶层属性 —— 放在别的文件名下会生成 `XxxKt.getApp()`，扩展照样 NoSuchMethodError。
 */
const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

/** Jackson 实现的 JSON 解析器，给 `getMapper()` / `NiceResponse.parsed()` 共用。 */
object JacksonParser : ResponseParser {
    override fun <T : Any> parse(text: String, kClass: KClass<T>): T =
        mapper.readValue(text, kClass.java)

    override fun <T : Any> parseSafe(text: String, kClass: KClass<T>): T? =
        runCatching { parse(text, kClass) }.getOrNull()

    override fun writeValueAsString(value: Any?): String = mapper.writeValueAsString(value)
}

/**
 * 全局共享的 HTTP 客户端。带 UA；解析器交给 Jackson。
 *
 * 注意**不能**加 @JvmField：扩展调用的是静态方法 `MainActivityKt.getApp()`，
 * 加了 @JvmField 只剩静态字段，方法就没了，扩展直接 NoSuchMethodError。
 */
val app: Requests = Requests(
    defaultHeaders = mapOf("User-Agent" to USER_AGENT),
    responseParser = JacksonParser,
)

/** 上游还有几个常用常量，扩展偶尔引用。 */
val mapperIgnoreUnknown by lazy {
    mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
}

/**
 * 上游的 `MainActivity`（Activity 本体）。我们不需要那个界面，但扩展会引用
 * `MainActivity.Companion.afterPluginsLoadedEvent` 这类**静态事件**，
 * 所以这里保留一个只带 companion 的壳（描述符是 `MainActivity$Companion.getXxxEvent()`）。
 */
class MainActivity {
    companion object {
        val afterPluginsLoadedEvent = com.lagradost.cloudstream3.utils.Event<Unit>()
        val bookmarksUpdatedEvent = com.lagradost.cloudstream3.utils.Event<Unit>()
        val reloadLibraryEvent = com.lagradost.cloudstream3.utils.Event<Unit>()
    }
}

@Suppress("unused")
internal fun touchAppUtils() = AppUtils
