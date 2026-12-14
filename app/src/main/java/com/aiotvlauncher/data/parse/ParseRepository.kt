package com.aiotvlauncher.data.parse

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.aiotvlauncher.data.diag.LogFacade as Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxParse
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.data.tvbox.runtime.AntiBot
import com.aiotvlauncher.data.tvbox.runtime.ChallengeType
import com.aiotvlauncher.data.tvbox.runtime.JsDecryptor
import com.aiotvlauncher.data.tvbox.runtime.PlayHeaderResolver
import com.aiotvlauncher.data.tvbox.runtime.RuntimeConfig
import com.aiotvlauncher.data.tvbox.runtime.TvBoxRuntimeContext
import com.aiotvlauncher.data.tvbox.runtime.XhrInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 解析服务（TVBox 的 parses[] / WvParse）。
 *
 * 之前 parses[] 只是解析出来存着，没进播放链路：spider 的 playerContent 返回 parse=1、
 * 或采集站给的是网页播放页，这些线路会被标成「网页」然后灰掉。这一层把它们接上：
 * 起播前对可疑地址跑一遍解析服务，拿到 m3u8 / mp4 直链再交给 ExoPlayer。
 *
 * 四种 type 对应 TVBox 的惯例：
 *   0 普通（url 直接拼在 parse.url 后面）
 *   1 JSON 解析（响应里取 url / data.url / playUrl）
 *   2 POST JSON（body 带 url / flag）
 *   3 WvParse：WebView 加载网页，嗅探页面发出的媒体请求
 *
 * 解析不出来就返回 null，调用方照原地址播（失败自动换线路），不会因为接了解析服务而变慢。
 */
object ParseRepository {

    private const val TAG = "ParseRepository"

    data class Result(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val from: String,
    )

    /** 订阅配置里的 parses + 设置页单独填的一条自定义解析地址。 */
    fun parses(): List<TvBoxParse> {
        val fromConfig = TvBoxStore.config?.parses.orEmpty()
        val custom = ProviderHub.parseUrl.trim()
        if (custom.isBlank()) return fromConfig
        return fromConfig + TvBoxParse(
            name = "自定义解析", type = ProviderHub.parseType, url = custom,
        )
    }

    fun available(): Boolean = ProviderHub.parseEnabled && parses().isNotEmpty()

    /**
     * 地址看起来像「网页播放页」而不是媒体直链。
     * 采集站的网页线路、spider 的 parse=1 都是这一类。
     */
    fun looksLikeWebPage(url: String): Boolean = PlayHeaderResolver.looksLikeWebPage(url)

    /** 依次试所有解析器；flag 命中 ext.flag 白名单的排前面。 */
    suspend fun resolve(url: String, flag: String? = null): Result? {
        if (!available()) return null
        val list = parses().sortedByDescending { p ->
            if (!flag.isNullOrBlank() && p.flags.any { it.equals(flag, true) }) 1 else 0
        }
        for (p in list) {
            val result = runCatching { runOne(p, url, flag) }.getOrNull()
            if (result != null) {
                Log.i(TAG, "解析成功 ${p.name} → ${result.url}")
                return result
            }
        }
        return null
    }

    private suspend fun runOne(p: TvBoxParse, url: String, flag: String?): Result? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(url, "UTF-8")
        val cfg = TvBoxRuntimeContext.current()
        // 反爬：解析服务自己也常被 CDN 挡，补一份同源 Referer + 浏览器 UA；
        // p.header 放在后面，用户显式声明的头永远优先，不会被默认值覆盖。
        val headers = PlayHeaderResolver.merge(
            AntiBot.headersFor(p.url.ifBlank { url }, emptyMap(), cfg),
            p.header,
        )
        when (p.type) {
            2 -> {
                val body = JSONObject().put("url", url).put("flag", flag ?: "").toString()
                val text = Http.postJson(p.url, body, headers)
                extract(text)?.let { Result(it.url, it.headers + headers, p.name) }
            }
            3 -> {
                // WvParse：加载网页，抓页面自己发出的媒体请求
                val target = if (p.url.isBlank()) url else p.url + url
                val sniffed = WebViewSniffer.sniff(target, headers)
                sniffed?.let { Result(it, headers, p.name) }
            }
            else -> {
                // type 0/1：raw 与 encode 两种拼法都试，兼容各家解析服务
                for (suffix in listOf(url, encoded)) {
                    val text = Http.getText(p.url + suffix, headers = headers)
                    val found = extract(text)
                    if (found != null) return@withContext Result(found.url, found.headers + headers, p.name)
                }
                null
            }
        }
    }

    private data class Extracted(val url: String, val headers: Map<String, String>)

    /** 从解析服务的响应里挖出真实播放地址。JSON / 纯文本 / 正则三种都认。 */
    private fun extract(text: String): Extracted? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        // 反爬：Cloudflare / Anubis / Crypto gate 的拦截页里也可能凑巧带一个 http 链接，
        // 不先判掉就会把挑战页当成「解析成功」，播放器拿到 HTML 直接失败。
        val verdict = AntiBot.inspect(200, null, trimmed)
        // 只拦明确的挑战类型：FORBIDDEN 这类泛化关键字可能出现在正常片名/JSON 里，
        // 一律跳过会把「解析成功」误判成失败，不符合既有行为。
        val isChallengePage = verdict.blocked && verdict.type in setOf(
            ChallengeType.CLOUDFLARE, ChallengeType.ANUBIS, ChallengeType.CRYPTO_GATE,
            ChallengeType.CAPTCHA, ChallengeType.JS_CHALLENGE, ChallengeType.RATE_LIMIT,
        )
        if (isChallengePage) {
            // Crypto gate 页面里往往就藏着加密的播放地址：先试解密，解不出再放弃。
            decryptFallback(trimmed)?.let { return it }
            Log.w(TAG, "解析服务返回拦截页（${verdict.type}），跳过：${verdict.reason}")
            return null
        }
        if (trimmed.startsWith("{")) {
            val root = runCatching { JSONObject(trimmed) }.getOrNull()
            if (root != null) {
                val data = root.optJSONObject("data")
                val candidates = listOfNotNull(root, data)
                for (o in candidates) {
                    for (key in listOf("url", "playUrl", "play_url", "realUrl", "m3u8", "video")) {
                        val v = o?.optString(key).orEmpty()
                        if (v.startsWith("http", true)) return Extracted(v, readHeaders(o))
                    }
                }
            }
        }
        val match = MEDIA_URL_REGEX.find(trimmed) ?: return decryptFallback(trimmed)
        return Extracted(match.value.unescape(), emptyMap())
    }

    /** 解析服务返回加密/编码后的播放地址时，交给 JS 解密器再挖一次。 */
    private fun decryptFallback(text: String): Extracted? {
        val cfg = TvBoxRuntimeContext.current()
        val hit = JsDecryptor.decrypt(text, JsDecryptor.hintsFromConfig(cfg), cfg) ?: return null
        Log.i(TAG, "解析服务响应经 ${hit.method} 解密出直链")
        return Extracted(hit.url, PlayHeaderResolver.merge(cfg.headers, hit.headers))
    }

    private fun readHeaders(o: JSONObject?): Map<String, String> {
        if (o == null) return emptyMap()
        val ho = o.optJSONObject("header") ?: o.optJSONObject("headers") ?: return emptyMap()
        val out = mutableMapOf<String, String>()
        ho.keys().forEach { k -> out[k] = ho.optString(k) }
        return out
    }

    private val MEDIA_URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+\.(?:m3u8|mp4|mkv|flv|ts|mov|m4v)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private fun String.unescape(): String = replace("\\/", "/").replace("\\u0026", "&")

    /**
     * WvParse：WebView 只是用来触发页面自己的资源请求，不需要把视频画出来。
     *
     * 5.7.5 起除了 `shouldInterceptRequest` 看请求 URL，还注入 XHR/fetch 垫片：
     * 加密播放页的真实地址藏在 XHR 响应里，且常是 CryptoJS 密文。垫片把响应文本
     * 回传给 [XhrBridge]，由 [XhrInterceptor] + [JsDecryptor] 解出直链。
     * 页面一启动（onPageStarted）就注入，重定向 / SPA 换文档后再补一次（onPageFinished）。
     * 超时从 8s 提到 12s，给「等 XHR 回来 + 解密」留时间。
     */
    private object WebViewSniffer {

        private const val SNIFF_TIMEOUT_MS = 12_000L

        @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
        suspend fun sniff(url: String, headers: Map<String, String>): String? = withContext(Dispatchers.Main) {
            val cfg = TvBoxRuntimeContext.current()
            // 反爬：WvParse 用完整浏览器头加载页面，避免直接被 403 挡在门外。
            val browserHeaders = AntiBot.headersFor(url, headers, cfg, full = true)
            val prelude = XhrInterceptor.prelude("__nexttvXhrBridge")
            val deferred = CompletableDeferred<String?>()
            var webView: WebView? = null
            val handler = Handler(Looper.getMainLooper())
            try {
                val ctx = deferredContext()
                com.aiotvlauncher.data.js.WebViewGuard.blockReason(ctx)?.let { reason ->
                    com.aiotvlauncher.data.diag.LogFacade.w("WvParse", "跳过 WebView 嗅探：$reason")
                    return@withContext null
                }
                webView = WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = browserHeaders["User-Agent"] ?: Http.UA
                    addJavascriptInterface(
                        XhrBridge(cfg) { hit -> if (!deferred.isCompleted) deferred.complete(hit) },
                        "__nexttvXhrBridge",
                    )
                    webViewClient = object : WebViewClient() {
                        private fun inject(view: WebView?) {
                            runCatching { view?.evaluateJavascript(prelude, null) }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?, request: android.webkit.WebResourceRequest?,
                        ): WebResourceResponse? {
                            val u = request?.url?.toString().orEmpty()
                            val reqHeaders = request?.requestHeaders.orEmpty()
                            val hit = AntiBot.sniff(u, request?.method ?: "GET", null, reqHeaders, cfg)
                            if (hit != null && !deferred.isCompleted) deferred.complete(hit.url)
                            return super.shouldInterceptRequest(view, request)
                        }

                        @Suppress("DEPRECATION")
                        override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
                            val u = url.orEmpty()
                            val hit = AntiBot.sniff(u, "GET", null, emptyMap(), cfg)
                            if (hit != null && !deferred.isCompleted) deferred.complete(hit.url)
                            return super.shouldInterceptRequest(view, u)
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            inject(view)
                            val u = url.orEmpty()
                            val hit = AntiBot.sniff(u, "GET", null, emptyMap(), cfg)
                            if (hit != null && !deferred.isCompleted) deferred.complete(hit.url)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            // 重定向 / SPA 会重置 JS 上下文，垫片需要重新装一次
                            inject(view)
                            val u = url.orEmpty()
                            val hit = AntiBot.sniff(u, "GET", null, emptyMap(), cfg)
                            if (hit != null && !deferred.isCompleted) deferred.complete(hit.url)
                        }
                    }
                }
                val extra = HashMap<String, String>(browserHeaders)
                webView.loadUrl(url, extra)
                withTimeout(SNIFF_TIMEOUT_MS) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "WvParse 嗅探超时：${XhrInterceptor.describe()} · $url")
                null
            } catch (e: Throwable) {
                Log.w(TAG, "WvParse 嗅探失败", e)
                null
            } finally {
                handler.post {
                    webView?.stopLoading()
                    webView?.destroy()
                }
            }
        }

        private fun deferredContext(): android.content.Context =
            com.aiotvlauncher.data.spider.SpiderLoader.appContext()
                ?: error("运行时未初始化")
    }

    /** WebView 的 XHR 垫片回传入口；解密在纯 JVM 层完成，这里只负责转交命中结果。 */
    private class XhrBridge(
        private val cfg: RuntimeConfig,
        private val onHit: (String) -> Unit,
    ) {
        @JavascriptInterface
        fun onResponse(json: String) {
            val hit = XhrInterceptor.onResponse(json, cfg) ?: return
            Log.i(TAG, "XHR 拦截命中 ${hit.method} → ${hit.url}")
            onHit(hit.url)
        }
    }
}
