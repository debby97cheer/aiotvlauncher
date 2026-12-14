@file:JvmName("RequestsKt")

package eu.kanade.tachiyomi.network

import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody

/**
 * Aniyomi 的 `Requests.kt`（顶层函数）。
 *
 * ## 为什么必须是独立的 `Requests.kt`
 * 扩展的字节码里写死了 `Leu/kanade/tachiyomi/network/RequestsKt;.GET$default(...)`，
 * 而这个类名来自**文件名**（Kotlin 把顶层函数收进 `<文件名>Kt`）。
 * 以前这些函数写在 `Network.kt` 里 → 生成的是 `NetworkKt`，扩展一调到就
 * `Failed resolution of: Leu/kanade/tachiyomi/network/RequestsKt;`
 * （实测 123Anime 就是这个错）。
 *
 * 所以：函数可以搬家，文件名不能。
 */

@JvmOverloads
fun GET(
    url: String,
    headers: Headers? = null,
    cacheControl: CacheControl? = null,
): Request =
    Request.Builder()
        .url(url)
        .apply {
            headers?.let { headers(it) }
            cacheControl?.let { cacheControl(it) }
        }
        .get()
        .build()

@JvmOverloads
fun GET(
    url: HttpUrl,
    headers: Headers? = null,
    cacheControl: CacheControl? = null,
): Request =
    Request.Builder()
        .url(url)
        .apply {
            headers?.let { headers(it) }
            cacheControl?.let { cacheControl(it) }
        }
        .get()
        .build()

@JvmOverloads
fun POST(
    url: String,
    headers: Headers? = null,
    body: RequestBody? = null,
    cacheControl: CacheControl? = null,
): Request =
    Request.Builder()
        .url(url)
        .apply {
            headers?.let { headers(it) }
            cacheControl?.let { cacheControl(it) }
        }
        .post(body ?: EMPTY_BODY)
        .build()

/** 上游还有 `newCall(client, request, cache?)` 这种写法（个别扩展直接用）。 */
@JvmOverloads
fun newCall(client: OkHttpClient, request: Request, cache: okhttp3.Cache? = null): okhttp3.Call =
    client.newCall(request)

internal val EMPTY_BODY: RequestBody = RequestBody.create(null, ByteArray(0))
