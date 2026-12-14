package com.aiotvlauncher.data.tvbox.runtime

/**
 * XHR / fetch 拦截器（纯 JVM 判定 + WebView 注入垫片）。
 *
 * 只靠 `shouldInterceptRequest` 看请求 URL 是不够的：Crypto gate / 加密播放页的地址
 * 往往在一个 XHR 响应里，而且是密文，URL 本身长得像 `/api/getVideo?id=1`。
 * TVBox 的做法是在 WebView 里包一层 XMLHttpRequest / fetch，把响应文本回传给宿主，
 * 宿主再解密。这里把垫片与「哪条响应值得解、解出来能不能播」的判定做成纯 JVM 代码：
 * JS 只负责搬运，解密交给 [JsDecryptor]，媒体判定交给 [AntiBot]。
 */
data class XhrRecord(
    val url: String,
    val method: String = "GET",
    val status: Int = 200,
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
)

data class XhrHit(
    val url: String,
    val method: String,
    val confidence: Int,
    val source: String,
    val headers: Map<String, String> = emptyMap(),
) {
    fun toJson(): String = RuntimeJson.stringify(
        mapOf(
            "url" to url, "method" to method, "confidence" to confidence,
            "source" to source, "headers" to headers,
        ),
    )
}

object XhrInterceptor {

    private const val MAX_BODY = 256 * 1024
    private const val MAX_HISTORY = 24

    private val MEDIA_SUFFIX = Regex(
        """\.(?:m3u8|mpd|mp4|mkv|flv|ts|mov|m4v|webm)(?:\?|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val API_HINT = listOf(
        "/api/", "getplay", "playurl", "play_url", "player", "ajax", "m3u8",
        "/vod/", "/parse", "geturl", "video",
    )
    private val BODY_HINT = listOf(
        ".m3u8", "playurl", "play_url", "encrypted", "cryptojs", "aes", "\"url\"", "ciphertext",
    )

    private val history = ArrayDeque<XhrRecord>()

    @Synchronized
    fun record(item: XhrRecord) {
        history.addLast(item.copy(body = item.body.take(256)))
        while (history.size > MAX_HISTORY) history.removeFirst()
    }

    fun recent(): List<XhrRecord> = synchronized(this) { history.toList() }

    @Synchronized
    fun reset() {
        history.clear()
    }

    fun describe(): String = "${recent().size} 条 XHR 响应已检查"

    /**
     * JS 桥入口：参数是垫片回传的 JSON，返回解出的播放地址（没有则 null）。
     * 任何异常都在这里收敛，绝不让 WebView 的 JS 线程炸掉。
     */
    @JvmOverloads
    fun onResponse(json: String, config: RuntimeConfig? = null): XhrHit? = runCatching {
        val o = RuntimeJson.readMap(json) ?: return null
        val rawHeaders = o["headers"]
        val item = XhrRecord(
            url = RuntimeJson.scalar(o["url"]),
            method = RuntimeJson.scalar(o["method"]).ifBlank { "GET" },
            status = (o["status"] as? Number)?.toInt() ?: 200,
            headers = PlayHeaderResolver.parseHeader(rawHeaders),
            body = RuntimeJson.scalar(o["body"]).take(MAX_BODY),
        )
        onResponse(item, config)
    }.getOrNull()

    fun onResponse(item: XhrRecord, config: RuntimeConfig? = null): XhrHit? {
        record(item)
        if (item.status >= 400) return null

        // 1) 请求 URL 本身就是媒体流：无需解密，直接采信
        if (MEDIA_SUFFIX.containsMatchIn(item.url) && item.url.startsWith("http", true)) {
            return XhrHit(item.url, "direct", 100, item.url, item.headers)
        }

        if (!isCandidate(item, config)) return null

        // 2) 响应体（含加密/编码/转义）解一层到多层
        val hints = JsDecryptor.hintsFromConfig(config)
        val bodyHit = JsDecryptor.decrypt(item.body, hints, config)
        if (bodyHit != null && acceptable(bodyHit.url, config)) {
            return XhrHit(
                url = bodyHit.url,
                method = bodyHit.method,
                confidence = bodyHit.confidence,
                source = item.url,
                headers = PlayHeaderResolver.merge(item.headers, bodyHit.headers),
            )
        }

        // 3) 密文也可能直接挂在请求 URL 的 query 上
        val urlHit = JsDecryptor.decrypt(item.url, hints, config)
        if (urlHit != null && urlHit.url != item.url && acceptable(urlHit.url, config)) {
            return XhrHit(
                url = urlHit.url,
                method = urlHit.method,
                confidence = urlHit.confidence - 5,
                source = item.url,
                headers = item.headers,
            )
        }
        return null
    }

    /** 哪些响应值得花时间解：URL 像播放 API，或正文里带播放/加密迹象。 */
    fun isCandidate(item: XhrRecord, config: RuntimeConfig? = null): Boolean {
        if (item.body.isBlank() && item.url.isBlank()) return false
        if (AntiBot.isAd(item.url, config)) return false
        val u = item.url.lowercase()
        val b = item.body.lowercase()
        val urlScore = when {
            MEDIA_SUFFIX.containsMatchIn(u) -> 60
            API_HINT.any { u.contains(it) } -> 40
            else -> 0
        }
        val bodyScore = when {
            b.length > MAX_BODY -> 0
            b.contains(".m3u8") || b.contains("playurl") || b.contains("play_url") -> 50
            b.contains("encrypted") || b.contains("cryptojs") || b.contains("ciphertext") -> 45
            b.trimStart().startsWith("{") || b.trimStart().startsWith("[") -> 15
            else -> 0
        }
        return urlScore + bodyScore >= 40
    }

    /** 解出来的地址必须像播放流，避免把页面里的普通 http 链接当成片源。 */
    private fun acceptable(url: String, config: RuntimeConfig?): Boolean {
        if (!url.startsWith("http", true)) return false
        if (MEDIA_SUFFIX.containsMatchIn(url)) return true
        if (AntiBot.sniff(url, config = config) != null) return true
        val u = url.lowercase()
        return listOf("m3u8", "playurl", "getplay", "/play/", "geturl", "videourl").any { u.contains(it) }
    }

    /**
     * 生成注入到 WebView 的垫片。
     *
     * 包装 XHR 的 open/send/setRequestHeader 与 fetch，把「请求 URL、method、请求头、
     * 响应文本」回传给 `<bridge>.onResponse(json)`。请求头也要带回来 —— 播放 CDN 常校验
     * 页面 XHR 里带的 token / Cookie / Referer，缺了照样 403。
     */
    fun prelude(bridgeObject: String): String = """
(function(){
  if (window.__nexttvXhrInstalled) return;
  window.__nexttvXhrInstalled = true;
  var B = window.$bridgeObject;
  if (!B || typeof B.onResponse !== 'function') return;
  var notify = function(url, method, status, headers, body) {
    try {
      B.onResponse(JSON.stringify({
        url: url || '', method: method || 'GET', status: status || 0,
        headers: headers || {}, body: String(body || '').slice(0, 262144)
      }));
    } catch (e) {}
  };
  var NativeXHR = window.XMLHttpRequest;
  if (NativeXHR && NativeXHR.prototype) {
    var origOpen = NativeXHR.prototype.open;
    var origSend = NativeXHR.prototype.send;
    var origSet = NativeXHR.prototype.setRequestHeader;
    NativeXHR.prototype.open = function(m, u) {
      this.__ntvUrl = u; this.__ntvMethod = m; this.__ntvHeaders = {};
      return origOpen.apply(this, arguments);
    };
    if (origSet) {
      NativeXHR.prototype.setRequestHeader = function(k, v) {
        try { (this.__ntvHeaders = this.__ntvHeaders || {})[k] = v; } catch (e) {}
        return origSet.apply(this, arguments);
      };
    }
    NativeXHR.prototype.send = function() {
      var self = this;
      try {
        this.addEventListener('load', function() {
          var body = '';
          try { body = (self.responseType === '' || self.responseType === 'text') ? self.responseText : ''; } catch (e) {}
          notify(self.__ntvUrl, self.__ntvMethod, self.status, self.__ntvHeaders || {}, body);
        });
      } catch (e) {}
      return origSend.apply(this, arguments);
    };
  }
  if (window.fetch) {
    var nativeFetch = window.fetch;
    window.fetch = function(input, init) {
      var url = (typeof input === 'string') ? input : ((input && input.url) || '');
      var method = (init && init.method) || (input && input.method) || 'GET';
      var p = nativeFetch.apply(this, arguments);
      try {
        p.then(function(resp) {
          try {
            resp.clone().text().then(function(t) {
              notify(url, method, resp.status, (init && init.headers) || {}, t);
            });
          } catch (e) {}
        });
      } catch (e) {}
      return p;
    };
  }
})();
""".trimIndent()
}
