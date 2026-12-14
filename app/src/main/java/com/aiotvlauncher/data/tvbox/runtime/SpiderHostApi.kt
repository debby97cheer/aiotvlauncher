package com.aiotvlauncher.data.tvbox.runtime

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Spider / QuickJS 宿主 API 的完整注册表与分发器。
 *
 * ## 为什么要有这张表
 *
 * TVBox 系的 spider（CatVod / drpy / FongMi）不是靠「接口」调宿主，而是靠
 * **全局函数名**：脚本里直接写 `req(url, header)`、`get("k")`、`base64Encode(s)`、
 * `getConfig()`；jar 里的 JsSpider 则用 `JSFunction` 把这些名字注册进 QuickJS 上下文。
 * 宿主少一个名字，脚本就 `ReferenceError`，表现为「站点加载成功但一个都搜不到」。
 *
 * 这里把名字一次性收齐，按组归一到少量真实能力上（网络、KV、编码、配置、
 * 播放头、反爬、日志），任何调用都走 [invoke] 的同一条异常边界：参数缺失、
 * 名字不认识、底层 transport 抛异常，一律返回 [HostApiResult] 而不是把异常
 * 抛回 JS 线程 / WebView 回调线程。
 *
 * [HostTransport] 是唯一与 Android 网络/存储打交道的出口，JVM 测试注入一个假的
 * 实现就能覆盖全部调用路径。
 */
interface HostTransport {
    fun text(url: String, headersJson: String?): String
    fun status(url: String, headersJson: String?): String
    fun http(url: String, method: String, headersJson: String?, body: String?): String
    fun proxy(url: String, headersJson: String?): String
    fun resolve(url: String, flag: String?): String
    fun kvGet(key: String): String
    fun kvSet(key: String, value: String): Boolean
    fun log(tag: String, message: String)
}

data class HostApiSpec(
    val canonical: String,
    val aliases: List<String> = emptyList(),
    val group: String = "",
    val args: List<String> = emptyList(),
) {
    val names: List<String> get() = listOf(canonical) + aliases
}

data class HostApiResult(
    val ok: Boolean,
    val value: Any? = null,
    val error: String? = null,
) {
    fun asJson(): String = RuntimeJson.stringify(
        mapOf("ok" to ok, "value" to value, "error" to error),
    )

    companion object {
        fun success(value: Any?) = HostApiResult(true, value, null)
        fun failure(message: String) = HostApiResult(false, null, message)
    }
}

object SpiderHostApi {

    private val specs: List<HostApiSpec> = listOf(
        // ── 网络 ──
        HostApiSpec("req", listOf("request", "getText", "fetchText", "fetch", "httpGet", "okhttp"), "net", listOf("url", "headers")),
        HostApiSpec("reqStatus", listOf("requestStatus", "fetchStatus", "status"), "net", listOf("url", "headers")),
        HostApiSpec("http", listOf("requestAny", "fetchAny", "httpRequest", "post", "postJson", "ajax"), "net", listOf("url", "method", "headers", "body")),
        HostApiSpec("proxy", listOf("localProxy", "wrapProxy"), "net", listOf("url", "headers")),
        HostApiSpec("resolve", listOf("parseUrl", "parse", "wvParse", "jx", "parsePlay"), "net", listOf("url", "flag")),
        // ── KV ──
        HostApiSpec("get", listOf("getValue", "getCache", "read", "getItem", "localGet"), "kv", listOf("key")),
        HostApiSpec("set", listOf("setValue", "setCache", "write", "setItem", "save", "localSet"), "kv", listOf("key", "value")),
        HostApiSpec("deleteCache", listOf("remove", "del"), "kv", listOf("key")),
        // ── 日志 ──
        HostApiSpec("log", listOf("print", "println", "printLog", "consoleLog"), "util", listOf("tag", "message")),
        // ── 编码 / 工具 ──
        HostApiSpec("base64Encode", listOf("btoa", "base64", "encodeBase64"), "util", listOf("text")),
        HostApiSpec("base64Decode", listOf("atob", "decodeBase64"), "util", listOf("text")),
        HostApiSpec("md5", listOf("MD5"), "util", listOf("text")),
        HostApiSpec("sha256", listOf("SHA256"), "util", listOf("text")),
        HostApiSpec("urlEncode", listOf("encodeURIComponent"), "util", listOf("text")),
        HostApiSpec("urlDecode", listOf("decodeURIComponent"), "util", listOf("text")),
        HostApiSpec("jsonParse", listOf("parseJSON", "fromJson"), "util", listOf("text")),
        HostApiSpec("jsonStringify", listOf("stringify", "toJson"), "util", listOf("value")),
        // ── 配置 ──
        HostApiSpec("getConfig", listOf("config", "getTvBoxConfig", "getGlobalConfig"), "config", emptyList()),
        HostApiSpec("getRawConfig", listOf("rawConfig", "configRaw"), "config", emptyList()),
        HostApiSpec("getSite", listOf("site", "findSite"), "config", listOf("key")),
        HostApiSpec("getSites", listOf("sites", "getSiteList"), "config", emptyList()),
        HostApiSpec("getParse", listOf("findParse"), "config", listOf("name")),
        HostApiSpec("getParses", listOf("parses", "getParseList"), "config", emptyList()),
        HostApiSpec("getFlags", listOf("flags"), "config", emptyList()),
        HostApiSpec("getAds", listOf("ads"), "config", emptyList()),
        HostApiSpec("getExt", listOf("ext"), "config", emptyList()),
        HostApiSpec("getSpider", listOf("spider"), "config", emptyList()),
        HostApiSpec("getBaseUrl", listOf("baseUrl", "getSource", "sourceUrl"), "config", emptyList()),
        HostApiSpec("getCookie", listOf("cookie"), "config", emptyList()),
        HostApiSpec("getUserAgent", listOf("getUA", "ua"), "config", emptyList()),
        HostApiSpec("getProxy", listOf("proxyConfig"), "config", emptyList()),
        HostApiSpec("getHeaders", listOf("getGlobalHeaders", "globalHeaders"), "config", emptyList()),
        // ── 播放头 ──
        HostApiSpec("getPlayHeader", listOf("parseHeader", "parsePlayHeader", "getHeader", "playerHeader"), "play", listOf("jsonOrUrl")),
        HostApiSpec("mergeHeaders", listOf("combineHeaders"), "play", listOf("headers...")),
        HostApiSpec("isMedia", listOf("isMediaUrl"), "play", listOf("url")),
        HostApiSpec("looksLikeWebPage", listOf("isWebPage"), "play", listOf("url")),
        // ── 反爬 ──
        HostApiSpec("antiBot", listOf("inspect", "isChallenge", "detectChallenge"), "antibot", listOf("code", "body", "contentType")),
        HostApiSpec("browserHeaders", listOf("getBrowserHeaders", "antiBotHeaders"), "antibot", listOf("url", "headers")),
        HostApiSpec("sniff", listOf("sniffCandidate", "isMediaRequest"), "antibot", listOf("url", "contentType")),
        // ── JS 解密 / XHR 拦截 ──
        HostApiSpec("jsDecrypt", listOf("decrypt", "decryptPlayUrl", "cryptoJs", "decodePlayUrl"), "antibot", listOf("text", "hints")),
        HostApiSpec("xhrSniff", listOf("onXhr", "xhrResponse", "xhrDecrypt"), "antibot", listOf("json")),
        HostApiSpec("aesDecrypt", listOf("cryptoAes", "aes"), "antibot", listOf("cipher", "key", "iv", "passphrase")),
        HostApiSpec("xhrPrelude", listOf("xhrInject", "getXhrPrelude"), "antibot", listOf("bridge")),
        HostApiSpec("xhrDiagnostics", listOf("xhrLog", "getXhrLog"), "antibot", emptyList()),
        // ── 元信息 ──
        HostApiSpec("apiList", listOf("getApiList", "hostApis"), "util", emptyList()),
    )

    private val index: Map<String, String> = buildIndex()

    private fun buildIndex(): Map<String, String> {
        val out = HashMap<String, String>()
        specs.forEach { spec ->
            spec.names.forEach { n ->
                out[normalize(n)] = spec.canonical
                out[n] = spec.canonical
            }
        }
        return out
    }

    /** 名字归一：小写、去掉 - _ . 与空格，兼容驼峰/下划线两种写法。 */
    fun normalize(name: String): String =
        name.trim().lowercase().replace("-", "").replace("_", "").replace(".", "").replace(" ", "")

    fun names(): List<String> = specs.flatMap { it.names }

    fun specs(): List<HostApiSpec> = specs

    fun find(name: String): HostApiSpec? {
        val canonical = index[normalize(name)] ?: index[name] ?: return null
        return specs.firstOrNull { it.canonical == canonical }
    }

    /** JS 桥入口：参数是 JSON 数组文本，返回 {ok,value,error} 的 JSON 文本。 */
    @JvmOverloads
    fun invokeJson(
        name: String,
        argsJson: String?,
        transport: HostTransport,
        config: RuntimeConfig = TvBoxRuntimeContext.current(),
    ): String {
        val args = if (argsJson.isNullOrBlank()) {
            emptyList<Any?>()
        } else {
            RuntimeJson.readList(argsJson)
                ?: return HostApiResult.failure("宿主 API 参数不是 JSON 数组").asJson()
        }
        return invoke(name, args, transport, config).asJson()
    }

    fun invoke(
        name: String,
        args: List<Any?>,
        transport: HostTransport,
        config: RuntimeConfig = TvBoxRuntimeContext.current(),
    ): HostApiResult {
        val spec = find(name)
            ?: return HostApiResult.failure("未知宿主 API：$name（可用 ${names().size} 个）")
        return runCatching {
            dispatch(spec.canonical, args, transport, config)
        }.getOrElse { e ->
            HostApiResult.failure("${spec.canonical} 执行失败：${e.javaClass.simpleName} ${e.message.orEmpty()}")
        }
    }

    // ───────────────────────── 分发 ─────────────────────────

    private fun dispatch(
        canonical: String,
        args: List<Any?>,
        t: HostTransport,
        cfg: RuntimeConfig,
    ): HostApiResult = when (canonical) {
        "req" -> {
            val url = requireArg(args, 0, "url") ?: return missing("req", "url")
            HostApiResult.success(t.text(url, headersArg(args.getOrNull(1))))
        }
        "reqStatus" -> {
            val url = requireArg(args, 0, "url") ?: return missing("reqStatus", "url")
            HostApiResult.success(t.status(url, headersArg(args.getOrNull(1))))
        }
        "http" -> {
            val url = requireArg(args, 0, "url") ?: return missing("http", "url")
            // 兼容两种形态：http(url, "POST", headers, body) / http(url, {method,headers,body})
            val second = args.getOrNull(1)
            val init = second as? Map<*, *>
            val method = if (init != null) str(init["method"]).ifBlank { "GET" }
            else str(args.getOrNull(1)).ifBlank { "GET" }
            val headers = headersArg(
                if (init != null) init["headers"] ?: init["header"] else args.getOrNull(2),
            )
            val body = if (init != null) valueOrNull(init["body"]) else valueOrNull(args.getOrNull(3))
            HostApiResult.success(t.http(url, method, headers, body))
        }
        "proxy" -> {
            val url = requireArg(args, 0, "url") ?: return missing("proxy", "url")
            HostApiResult.success(t.proxy(url, headersArg(args.getOrNull(1))))
        }
        "resolve" -> {
            val url = requireArg(args, 0, "url") ?: return missing("resolve", "url")
            HostApiResult.success(t.resolve(url, str(args.getOrNull(1)).ifBlank { null }))
        }
        "get" -> {
            val key = requireArg(args, 0, "key") ?: return missing("get", "key")
            HostApiResult.success(t.kvGet(key))
        }
        "set" -> {
            val key = requireArg(args, 0, "key") ?: return missing("set", "key")
            HostApiResult.success(t.kvSet(key, str(args.getOrNull(1))))
        }
        "deleteCache" -> {
            val key = requireArg(args, 0, "key") ?: return missing("deleteCache", "key")
            HostApiResult.success(t.kvSet(key, ""))
        }
        "log" -> {
            val tag = str(args.getOrNull(0)).ifBlank { "Spider" }
            val msg = str(args.getOrNull(1)).ifBlank { str(args.getOrNull(0)) }
            t.log(tag, msg)
            HostApiResult.success(true)
        }
        "base64Encode" -> HostApiResult.success(base64Encode(str(args.getOrNull(0)).toByteArray(Charsets.UTF_8)))
        "base64Decode" -> HostApiResult.success(String(base64Decode(str(args.getOrNull(0))), Charsets.UTF_8))
        "md5" -> HostApiResult.success(hex(MessageDigest.getInstance("MD5").digest(str(args.getOrNull(0)).toByteArray(Charsets.UTF_8))))
        "sha256" -> HostApiResult.success(hex(MessageDigest.getInstance("SHA-256").digest(str(args.getOrNull(0)).toByteArray(Charsets.UTF_8))))
        "urlEncode" -> HostApiResult.success(URLEncoder.encode(str(args.getOrNull(0)), "UTF-8"))
        "urlDecode" -> HostApiResult.success(
            runCatching { URLDecoder.decode(str(args.getOrNull(0)), "UTF-8") }
                .getOrDefault(str(args.getOrNull(0))),
        )
        "jsonParse" -> HostApiResult.success(RuntimeJson.readAny(str(args.getOrNull(0))))
        "jsonStringify" -> HostApiResult.success(
            if (args.getOrNull(0) is String && str(args[0]).startsWith("{")) str(args[0])
            else RuntimeJson.stringify(args.getOrNull(0)),
        )
        "getConfig" -> HostApiResult.success(RuntimeJson.readMap(cfg.toJson()))
        "getRawConfig" -> HostApiResult.success(cfg.raw)
        "getSite" -> {
            val key = requireArg(args, 0, "key") ?: return missing("getSite", "key")
            HostApiResult.success(cfg.site(key)?.let { RuntimeJson.readMap(it.toJson()) })
        }
        "getSites" -> HostApiResult.success(cfg.sites.map { RuntimeJson.readMap(it.toJson()) })
        "getParse" -> {
            val name = requireArg(args, 0, "name") ?: return missing("getParse", "name")
            HostApiResult.success(cfg.parse(name)?.let { RuntimeJson.readMap(it.toJson()) })
        }
        "getParses" -> HostApiResult.success(cfg.parses.map { RuntimeJson.readMap(it.toJson()) })
        "getFlags" -> HostApiResult.success(cfg.flags)
        "getAds" -> HostApiResult.success(cfg.ads)
        "getExt" -> HostApiResult.success(cfg.ext.orEmpty())
        "getSpider" -> HostApiResult.success(cfg.spider.orEmpty())
        "getBaseUrl" -> HostApiResult.success(cfg.spiderBaseUrl ?: cfg.source)
        "getCookie" -> HostApiResult.success(cfg.cookie.orEmpty())
        "getUserAgent" -> HostApiResult.success(cfg.userAgent ?: AntiBot.BROWSER_UA)
        "getProxy" -> HostApiResult.success(cfg.proxy.orEmpty())
        "getHeaders" -> HostApiResult.success(cfg.headers)
        "getPlayHeader" -> {
            val first = str(args.getOrNull(0))
            val p = if (first.trimStart().startsWith("{")) {
                PlayHeaderResolver.plan(first, PlayFallback(""), cfg)
            } else {
                PlayHeaderResolver.plan(null, PlayFallback(first), cfg)
            }
            HostApiResult.success(
                mapOf(
                    "url" to p.url, "headers" to p.headers, "needParse" to p.needParse,
                    "proxyTarget" to p.proxyTarget, "flag" to p.flag, "name" to p.name,
                    "extras" to p.extras, "warnings" to p.warnings,
                    "directFallback" to p.directFallback,
                ),
            )
        }
        "mergeHeaders" -> {
            val merged = PlayHeaderResolver.merge(
                *args.map { PlayHeaderResolver.parseHeader(it) }.toTypedArray(),
            )
            HostApiResult.success(merged)
        }
        "isMedia" -> HostApiResult.success(PlayHeaderResolver.isMedia(str(args.getOrNull(0))))
        "looksLikeWebPage" -> HostApiResult.success(PlayHeaderResolver.looksLikeWebPage(str(args.getOrNull(0))))
        "antiBot" -> {
            val a0 = args.getOrNull(0)
            val code = when (a0) {
                is Number -> a0.toInt()
                is String -> a0.toIntOrNull() ?: 200
                else -> 200
            }
            val body = when {
                code == 200 && a0 is String -> a0
                else -> str(args.getOrNull(1))
            }
            val ctRaw = str(args.getOrNull(2)).ifBlank {
                val c1 = str(args.getOrNull(1))
                if (c1.contains("text/", true)) c1 else ""
            }
            val ct = ctRaw.takeIf { it.isNotBlank() }
            HostApiResult.success(RuntimeJson.readMap(AntiBot.inspect(code, ct, body).toJson()))
        }
        "browserHeaders" -> {
            val url = requireArg(args, 0, "url") ?: return missing("browserHeaders", "url")
            val extra = PlayHeaderResolver.parseHeader(args.getOrNull(1))
            HostApiResult.success(AntiBot.headersFor(url, extra, cfg, full = true))
        }
        "sniff" -> {
            val url = requireArg(args, 0, "url") ?: return missing("sniff", "url")
            val ct = str(args.getOrNull(1)).ifBlank { null }
            val hit = AntiBot.sniff(url, contentType = ct)
            HostApiResult.success(
                hit?.let {
                    mapOf("url" to it.url, "score" to it.score, "kind" to it.kind, "headers" to it.headers)
                },
            )
        }
        "jsDecrypt" -> {
            val text = str(args.getOrNull(0))
            @Suppress("UNCHECKED_CAST")
            val h = (args.getOrNull(1) as? Map<*, *>) ?: emptyMap<Any?, Any?>()
            val hints = DecryptHints(
                key = str(h["key"]).takeIf { it.isNotBlank() },
                iv = str(h["iv"]).takeIf { it.isNotBlank() },
                passphrase = str(h["passphrase"] ?: h["password"]).takeIf { it.isNotBlank() },
            )
            val found = JsDecryptor.decrypt(text, hints, cfg)
            HostApiResult.success(found?.let { RuntimeJson.readMap(it.toJson()) })
        }
        "xhrSniff" -> {
            val json = str(args.getOrNull(0))
            val hit = XhrInterceptor.onResponse(json, cfg)
            HostApiResult.success(hit?.let { RuntimeJson.readMap(it.toJson()) })
        }
        "aesDecrypt" -> {
            val cipher = str(args.getOrNull(0))
            val key = str(args.getOrNull(1)).takeIf { it.isNotBlank() }
            val iv = str(args.getOrNull(2)).takeIf { it.isNotBlank() }
            val pass = str(args.getOrNull(3)).takeIf { it.isNotBlank() }
            HostApiResult.success(JsDecryptor.aesAttempt(cipher, key, iv, pass))
        }
        "xhrPrelude" -> HostApiResult.success(
            XhrInterceptor.prelude(str(args.getOrNull(0)).ifBlank { "__nexttvXhrBridge" }),
        )
        "xhrDiagnostics" -> HostApiResult.success(
            mapOf(
                "count" to XhrInterceptor.recent().size,
                "describe" to XhrInterceptor.describe(),
                "urls" to XhrInterceptor.recent().map { it.url },
            ),
        )
        "apiList" -> HostApiResult.success(names())
        else -> HostApiResult.failure("宿主 API 未实现：$canonical")
    }

    private fun missing(api: String, arg: String) = HostApiResult.failure("$api 缺少参数 $arg")

    @Suppress("UNUSED_PARAMETER")
    private fun requireArg(args: List<Any?>, index: Int, name: String): String? =
        str(args.getOrNull(index)).takeIf { it.isNotBlank() }

    private fun str(v: Any?): String = RuntimeJson.scalar(v)

    private fun valueOrNull(v: Any?): String? = when (v) {
        null -> null
        is String -> v
        is Map<*, *>, is List<*> -> RuntimeJson.stringify(v)
        else -> v.toString()
    }

    /** 请求头参数：Map / JSON 字符串 / k=v& 文本都转成 JSON 字符串给 transport。 */
    private fun headersArg(v: Any?): String? = when (v) {
        null -> null
        is String -> v.trim().takeIf { it.isNotBlank() }
        is Map<*, *> -> RuntimeJson.stringify(v)
        is List<*> -> RuntimeJson.stringify(v)
        else -> null
    }

    // ───────────────────────── JS 垫片 ─────────────────────────

    /**
     * 生成一段 JS，把所有宿主 API 挂成全局函数，转发到 `<bridge>.api(name, argsJson)`。
     *
     * QuickJsBridge 与 JsRuntime 是两个独立的 WebView 引擎，但共用这份垫片，
     * 只是桥对象名不同（__nexttvQuickJS / __nexttv）。已经在 window 上的原生函数
     * 默认不覆盖（fetch / atob 等），但 `print`/`log`/`req` 这类会被 WebView 自带
     * 同名函数挡住的名字强制覆盖，否则 drpy 脚本一调 print 就弹打印对话框。
     */
    fun jsPrelude(bridgeObject: String): String {
        val all = RuntimeJson.stringify(names())
        return """
(function(){
  var BRIDGE = window.$bridgeObject;
  if (!BRIDGE || typeof BRIDGE.api !== 'function') return;
  window.__nexttvHostApi = function(name, args) {
    try {
      var r = BRIDGE.api(name, JSON.stringify(args || []));
      var o = JSON.parse(r);
      return o && o.ok ? o.value : null;
    } catch (e) { return null; }
  };
  var names = $all;
  var force = {'print':1,'log':1,'req':1,'request':1,'get':1,'set':1,'local':1,'getConfig':1};
  names.forEach(function(n){
    try {
      if (typeof window[n] !== 'undefined' && !force[n]) return;
      window[n] = function(){
        var a = [];
        for (var i = 0; i < arguments.length; i++) a.push(arguments[i]);
        return window.__nexttvHostApi(n, a);
      };
    } catch (e) {}
  });
  window.local = window.local || { get: function(k){ return window.__nexttvHostApi('get',[k]); },
                                   set: function(k,v){ return window.__nexttvHostApi('set',[k,v]); } };
  window.__nexttvApiCount = names.length;
})();
""".trimIndent()
    }

    // ───────────────────────── 纯 JVM 编码工具 ─────────────────────────

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** 自己实现 base64：java.util.Base64 在 Android API < 26 不可用，避免引 Android 依赖。 */
    fun base64Encode(bytes: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            sb.append(B64[b0 shr 2])
            sb.append(B64[((b0 and 3) shl 4) or (b1 shr 4)])
            sb.append(if (i + 1 < bytes.size) B64[((b1 and 15) shl 2) or (b2 shr 6)] else '=')
            sb.append(if (i + 2 < bytes.size) B64[b2 and 63] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun base64Decode(text: String): ByteArray {
        val clean = text.trim().replace(Regex("\\s"), "")
        val out = ArrayList<Byte>()
        var i = 0
        while (i < clean.length) {
            val c0 = clean[i]
            if (c0 == '=') break
            val c1 = clean.getOrNull(i + 1) ?: 'A'
            val c2 = clean.getOrNull(i + 2) ?: '='
            val c3 = clean.getOrNull(i + 3) ?: '='
            val v0 = B64.indexOf(c0).coerceAtLeast(0)
            val v1 = B64.indexOf(c1).coerceAtLeast(0)
            val v2 = if (c2 == '=') 0 else B64.indexOf(c2).coerceAtLeast(0)
            val v3 = if (c3 == '=') 0 else B64.indexOf(c3).coerceAtLeast(0)
            val n = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out += ((n shr 16) and 0xFF).toByte()
            if (c2 != '=') out += ((n shr 8) and 0xFF).toByte()
            if (c3 != '=') out += (n and 0xFF).toByte()
            i += 4
        }
        return out.toByteArray()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
