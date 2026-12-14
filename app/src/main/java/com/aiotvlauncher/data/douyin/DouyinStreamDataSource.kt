package com.aiotvlauncher.data.douyin

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.util.Locale

/**
 * 抖音专用 Media3 [HttpDataSource]（对齐 `yangyu2004/myDV` `OkHttpStreamingDataSource`）：
 * - 每跳自动补齐 `User-Agent` / `Referer: https://www.douyin.com/` / `Origin: https://www.douyin.com`；
 * - 实时读取最新会话 Cookie，且**仅**发送给可信抖音域名（重定向到第三方边缘 CDN 时自动剥离 Cookie 避免 403）；
 * - 手动跟随 301/302/303/307/308 跳转（最多 20 跳），支持 Range 断点续传与 HTTP 416 EOF；
 * - 动态通过 `clientProvider()` 获取 OkHttpClient，便于播放器在「国内真实 IP 直连 ↔ 代理通道」间无缝切换。
 */
@UnstableApi
class DouyinStreamDataSource(
    private val clientProvider: () -> OkHttpClient,
    private val cookieProvider: () -> String?,
    defaultProperties: HttpDataSource.RequestProperties? = null,
) : BaseDataSource(/* isNetwork = */ true), HttpDataSource {

    class Factory(
        private val clientProvider: () -> OkHttpClient,
        private val cookieProvider: () -> String?,
    ) : HttpDataSource.Factory {
        private val defaultProps = HttpDataSource.RequestProperties()

        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): Factory {
            defaultProps.clearAndSet(defaultRequestProperties)
            return this
        }

        override fun createDataSource(): DouyinStreamDataSource =
            DouyinStreamDataSource(clientProvider, cookieProvider, defaultProps)
    }

    private val defaultRequestProperties = defaultProperties
    private val requestProperties = HttpDataSource.RequestProperties()

    private var dataSpec: DataSpec? = null
    @Volatile
    private var activeCall: Call? = null
    private var response: Response? = null
    private var responseStream: InputStream? = null
    private var resolvedUri: Uri? = null
    private var opened = false
    private var bytesToRead = 0L
    private var bytesRead = 0L

    override fun getUri(): Uri? = resolvedUri ?: dataSpec?.uri

    override fun getResponseCode(): Int = response?.code ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        closeQuietly()
        this.response = null
        this.opened = false
        this.dataSpec = dataSpec
        this.bytesRead = 0L
        this.bytesToRead = 0L
        this.resolvedUri = null
        transferInitializing(dataSpec)

        val initialUrl = dataSpec.uri.toString().toHttpUrlOrNull()
            ?: throw HttpDataSource.HttpDataSourceException(
                "Malformed URL",
                dataSpec,
                PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )

        val finalResp = try {
            executeFollowingRedirects(dataSpec, initialUrl)
        } catch (e: IOException) {
            closeQuietly()
            if (e is HttpDataSource.HttpDataSourceException) throw e
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }

        this.response = finalResp
        this.resolvedUri = Uri.parse(finalResp.request.url.toString())
        val body = finalResp.body
        this.responseStream = body?.byteStream()
        val code = finalResp.code

        if (!finalResp.isSuccessful) {
            if (code == 416) {
                val docSize = parseContentRangeSize(finalResp.headers["Content-Range"])
                if (dataSpec.position == docSize) {
                    closeQuietly()
                    bytesToRead = 0L
                    opened = true
                    transferStarted(dataSpec)
                    return 0L
                }
            }
            val errBody = readSmallBody(responseStream)
            val headers = finalResp.headers.toMultimap()
            val msg = finalResp.message
            closeQuietly()
            val cause = if (code == 416) DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) else null
            throw HttpDataSource.InvalidResponseCodeException(code, msg, cause, headers, dataSpec, errBody)
        }

        val skip = if (code == 200 && dataSpec.position != 0L) dataSpec.position else 0L
        bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            val contentLength = body?.contentLength() ?: -1L
            if (contentLength != -1L) (contentLength - skip).coerceAtLeast(0L) else C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)
        if (skip > 0L) {
            skipFully(skip, dataSpec)
        }
        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val spec = dataSpec ?: throw HttpDataSource.HttpDataSourceException(
            IOException("DataSource is not open"),
            DataSpec(Uri.EMPTY),
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        try {
            var toRead = length
            if (bytesToRead != C.LENGTH_UNSET.toLong()) {
                val rem = bytesToRead - bytesRead
                if (rem == 0L) return C.RESULT_END_OF_INPUT
                toRead = minOf(length.toLong(), rem).toInt()
            }
            val stream = responseStream ?: return C.RESULT_END_OF_INPUT
            val n = stream.read(buffer, offset, toRead)
            if (n == -1) return C.RESULT_END_OF_INPUT
            bytesRead += n.toLong()
            bytesTransferred(n)
            return n
        } catch (e: IOException) {
            if (e is HttpDataSource.HttpDataSourceException) throw e
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                spec,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
    }

    override fun close() {
        try {
            if (opened) {
                opened = false
                transferEnded()
            }
        } finally {
            closeQuietly()
            response = null
            resolvedUri = null
            dataSpec = null
        }
    }

    private fun executeFollowingRedirects(dataSpec: DataSpec, initialUrl: HttpUrl): Response {
        var currentUrl = initialUrl
        var method = dataSpec.httpMethodString
        var bodyBytes: ByteArray? = dataSpec.httpBody
        var hops = 0
        val noRedirectClient = clientProvider().newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        while (true) {
            val req = buildHopRequest(dataSpec, currentUrl, method, bodyBytes)
            val call = noRedirectClient.newCall(req)
            activeCall = call
            val resp = call.execute()
            val code = resp.code
            if (code !in REDIRECT_CODES) return resp

            val location = resp.header("Location")
            resp.close()
            if (location.isNullOrBlank()) throw ProtocolException("Redirect $code missing Location")
            if (++hops > MAX_REDIRECTS) throw ProtocolException("Too many redirects ($hops)")
            val nextUrl = currentUrl.resolve(location) ?: throw ProtocolException("Invalid redirect: $location")
            if (code == 303 || ((code == 301 || code == 302) && method == "POST")) {
                method = "GET"
                bodyBytes = null
            }
            currentUrl = nextUrl
        }
    }

    private fun buildHopRequest(
        dataSpec: DataSpec,
        targetUrl: HttpUrl,
        method: String,
        bodyBytes: ByteArray?,
    ): Request {
        val b = Request.Builder().url(targetUrl)
        val merged = LinkedHashMap<String, String>()
        val isLiveHost = targetUrl.host.contains("douyinliving", ignoreCase = true) ||
            targetUrl.host.startsWith("pull-", ignoreCase = true)
        merged["User-Agent"] = DouyinWebProfile.USER_AGENT
        merged["Referer"] = if (isLiveHost) "https://live.douyin.com/" else DOUYIN_REFERER
        merged["Origin"] = if (isLiveHost) "https://live.douyin.com" else DOUYIN_ORIGIN
        merged["Accept"] = "*/*"
        merged["Accept-Language"] = DouyinWebProfile.ACCEPT_LANGUAGE
        defaultRequestProperties?.snapshot?.let(merged::putAll)
        merged.putAll(requestProperties.snapshot)
        merged.putAll(dataSpec.httpRequestHeaders)

        for ((k, v) in merged) {
            if (k.equals("Cookie", ignoreCase = true)) continue
            b.header(k, v)
        }
        if (targetUrl.isHttps && isTrustedDouyinHost(targetUrl.host)) {
            val cookie = cookieProvider()?.trim()?.takeIf { it.isNotEmpty() }
                ?: merged.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
            if (!cookie.isNullOrBlank()) b.header("Cookie", cookie)
        }
        HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)?.let {
            b.header("Range", it)
        }
        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) {
            b.header("Accept-Encoding", "identity")
        }
        val reqBody = when {
            bodyBytes != null -> bodyBytes.toRequestBody(null)
            method == "POST" || method == "PUT" -> Util.EMPTY_BYTE_ARRAY.toRequestBody(null)
            else -> null
        }
        return b.method(method, reqBody).build()
    }

    private fun skipFully(skipBytes: Long, spec: DataSpec) {
        var remaining = skipBytes
        val buf = ByteArray(4096)
        val stream = responseStream ?: throw HttpDataSource.HttpDataSourceException(
            spec,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )
        while (remaining > 0L) {
            val n = stream.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n == -1) {
                throw HttpDataSource.HttpDataSourceException(
                    spec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            remaining -= n.toLong()
            bytesTransferred(n)
        }
    }

    private fun readSmallBody(stream: InputStream?): ByteArray {
        if (stream == null) return Util.EMPTY_BYTE_ARRAY
        return runCatching {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (out.size() < 4096) {
                val n = stream.read(buf, 0, minOf(buf.size, 4096 - out.size()))
                if (n == -1) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }.getOrDefault(Util.EMPTY_BYTE_ARRAY)
    }

    private fun closeQuietly() {
        val c = activeCall
        activeCall = null
        runCatching { c?.cancel() }
        runCatching { responseStream?.close() }
        responseStream = null
        runCatching { response?.body?.close() }
        runCatching { response?.close() }
    }

    companion object {
        const val DOUYIN_REFERER = "https://www.douyin.com/"
        const val DOUYIN_ORIGIN = "https://www.douyin.com"
        private const val MAX_REDIRECTS = 20
        private val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
        private val CONTENT_RANGE_REGEX = Regex("^bytes (?:\\d+-\\d+|\\*)/(\\d+)$")
        private val TRUSTED_DOMAINS = listOf(
            "douyin.com",
            "douyinvod.com",
            "douyincdn.com",
            "amemv.com",
            "byteimg.com",
        )

        fun isTrustedDouyinHost(host: String?): Boolean {
            val h = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
            if (h.isEmpty()) return false
            return TRUSTED_DOMAINS.any { d -> h == d || h.endsWith(".$d") }
        }

        internal fun parseContentRangeSize(header: String?): Long {
            val t = header?.trim() ?: return C.LENGTH_UNSET.toLong()
            return CONTENT_RANGE_REGEX.matchEntire(t)?.groupValues?.get(1)?.toLongOrNull()
                ?: C.LENGTH_UNSET.toLong()
        }
    }
}
