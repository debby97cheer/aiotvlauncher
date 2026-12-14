package com.aiotvlauncher.data.zangetsu

import android.annotation.SuppressLint
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Zangetsu provider 运行时（WebView / V8）。
 *
 * Zangetsu（github.com/Spyou/Zangetsu）的自家 JS 源和 CloudStream / Aniyomi 是**两套契约**：
 * 前者是「一组全局函数 + 宿主垫片」，没有 catvod 的 homeContent/playerContent。
 * 契约取自官方仓库 `providers/_template.js` 与 `js_harness/contract.test.mjs`：
 *
 * ```
 * getInfo()                      -> { name, lang, baseUrl, logo, type, version }
 * getHome(opts)                  -> [ { title, items: [MediaItem] } ]
 * search(query, page, opts)      -> [ MediaItem ]
 * getDetail(url)                 -> { id, title, url, cover, description, status,
 *                                     genres, studios, type, sourceId, episodes: [Episode] }
 * getEpisodes(seriesUrl)         -> [ Episode ]           // 可选，getDetail 可自带
 * getVideoSources(episodeUrl)    -> [ VideoSource ]
 * ```
 *
 * 宿主需要提供：`fetch(url, opts) -> {ok,status,body,headers,text(),json()}`、
 * `extractVideo(embedUrl, opts) -> [VideoSource]`、`console`、`htmlText()`、`absUrl()`。
 *
 * 实现方式和 [com.aiotvlauncher.data.js.JsRuntime] 一致：每个 provider 用 `new Function`
 * 装进独立闭包（避免 `var SOURCE_ID` 之类的全局互相覆盖），调用走回调桥，Promise 也能等；
 * 网络出口复用现有的 `__nexttv.http`（同步、自定义头、支持任意 body）。
 */
object ZangetsuRuntime {

    private const val TAG = "Zangetsu"

    /** 每个源的加载/调用超时。Zangetsu 的 provider 常串好几个请求，给足 30 秒。 */
    private const val CALL_TIMEOUT_MS = 30_000L

    private const val BOOTSTRAP = """
<html><body><script>
window.__zs = { env: {} };

function __zsConsole(tag, msg) { try { __nexttv.log(String(tag), String(msg)); } catch (e) {} }
var console = { log: function(){ __zsConsole('log', Array.prototype.join.call(arguments, ' ')); },
                warn: function(){ __zsConsole('warn', Array.prototype.join.call(arguments, ' ')); },
                error: function(){ __zsConsole('error', Array.prototype.join.call(arguments, ' ')); },
                info: function(){ __zsConsole('info', Array.prototype.join.call(arguments, ' ')); },
                debug: function(){ __zsConsole('debug', Array.prototype.join.call(arguments, ' ')); } };

function __zsAbsUrl(base, href) {
  try { return new URL(String(href), String(base)).toString(); } catch (e) { return String(href); }
}

function __zsHtmlText(html) {
  return String(html || '')
    .replace(/<script[\s\S]*?<\/script>/gi, ' ')
    .replace(/<style[\s\S]*?<\/style>/gi, ' ')
    .replace(/<[^>]+>/g, ' ')
    .replace(/&nbsp;/g, ' ').replace(/&amp;/g, '&').replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&#0?39;/g, "'")
    .replace(/\s+/g, ' ').trim();
}

function __zsFetch(url, opts) {
  opts = opts || {};
  var headers = {};
  var h = opts.headers || {};
  for (var k in h) { if (Object.prototype.hasOwnProperty.call(h, k)) headers[k] = String(h[k]); }
  var init = { method: String(opts.method || 'GET').toUpperCase(), headers: headers };
  if (opts.body !== undefined && opts.body !== null) init.body = String(opts.body);
  var out;
  try { out = JSON.parse(__nexttv.http(String(url), JSON.stringify(init))); }
  catch (e) { return Promise.reject(new Error('fetch failed: ' + e)); }
  if (!out || out.code === -1) return Promise.reject(new Error((out && out.error) || 'network error'));
  var resp = {
    ok: out.code >= 200 && out.code < 400,
    status: out.code,
    body: out.body || '',
    url: String(url),
    headers: out.type ? { 'content-type': out.type } : {}
  };
  resp.text = function () { return Promise.resolve(resp.body); };
  resp.json = function () {
    try { return Promise.resolve(JSON.parse(resp.body)); }
    catch (e) { return Promise.reject(e); }
  };
  return Promise.resolve(resp);
}

// 把 embed 页面里能直接播的地址捞出来。真正的 Zangetsu 有一整套 extractors/*.js，
// 这里做「直链 + 页面内 m3u8/mp4 + 一层 iframe」三档，覆盖绝大多数站点。
function __zsExtract(url, opts) {
  opts = opts || {};
  var depth = opts._depth || 0;
  var headers = opts.headers || {};
  var u = String(url);
  // 直链判定不用正则锚点：Kotlin 原始字符串里的 $ 容易和模板插值打架
  var pathOnly = u.split('?')[0].split('#')[0];
  if (/\.(m3u8|mp4|mkv|webm)/i.test(pathOnly)) {
    return Promise.resolve([{ url: u, container: /m3u8/i.test(u) ? 'hls' : 'mp4',
                              kind: 'sub', headers: headers, subtitles: [] }]);
  }
  return __zsFetch(u, { headers: headers }).then(function (r) {
    var b = r.body || '';
    var m = b.match(/https?:\/\/[^"'\s<>\\]+?\.m3u8[^"'\s<>\\]*/i);
    var v = m ? m[0] : (b.match(/https?:\/\/[^"'\s<>\\]+?\.mp4[^"'\s<>\\]*/i) || [])[0];
    if (v) {
      v = v.replace(/\\\//g, '/');
      return [{ url: v, container: /m3u8/i.test(v) ? 'hls' : 'mp4',
                kind: 'sub', headers: headers, subtitles: [] }];
    }
    var ifr = b.match(/<iframe[^>]+src=["']([^"']+)["']/i);
    if (ifr && depth < 2) {
      return __zsExtract(__zsAbsUrl(u, ifr[1]), { headers: headers, _depth: depth + 1 });
    }
    return [];
  });
}

window.__zsInstall = function (payload) {
  var p = JSON.parse(payload);
  var names = ['getInfo','getHome','search','getDetail','getEpisodes','getVideoSources'];
  function pick(n) {
    return '(typeof ' + n + " !== 'undefined' && typeof " + n + " === 'function') ? " + n + ' : null';
  }
  var body = p.code + '\n;return {' + names.map(function (n) { return n + ': ' + pick(n); }).join(',') + '};';
  var make = new Function('__SOURCE_ID', 'fetch', 'extractVideo', 'console', 'htmlText', 'absUrl', body);
  var mod = make(p.id, __zsFetch, __zsExtract, console, __zsHtmlText, __zsAbsUrl);
  window.__zs.env[p.id] = { mod: mod, info: null };
  return names.filter(function (n) { return !!mod[n]; }).join(',');
};

window.__zsCall = function (id, name, argsJson, callId) {
  try {
    var env = window.__zs.env[id];
    if (!env) throw new Error('provider not loaded: ' + id);
    var fn = env.mod[name];
    if (typeof fn !== 'function') throw new Error('no function: ' + name);
    var args = JSON.parse(argsJson);
    Promise.resolve().then(function () { return fn.apply(null, args); })
      .then(function (v) {
        var value = (v === undefined) ? null : v;
        __nexttv.onResult(callId, JSON.stringify({ ok: true, value: value }));
      })
      .catch(function (e) {
        __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((e && e.message) || e) }));
      });
  } catch (e) {
    __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((e && e.message) || e) }));
  }
};
</script></body></html>
"""

    var status by mutableStateOf("未加载")
    var error by mutableStateOf<String?>(null)

    @Volatile private var app: Context? = null
    @Volatile private var web: WebView? = null
    @Volatile private var ready = CompletableDeferred<Boolean>()
    private val loadedIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val seq = AtomicInteger(0)

    fun init(context: Context) {
        if (app == null) app = context.applicationContext
    }

    fun isLoaded(id: String): Boolean = web != null && ready.isCompleted && id in loadedIds

    /** 低内存重压时销毁隐藏 WebView 归还原生内存，下次实际使用 Zangetsu 源时按需懒加载重建。 */
    fun destroy() {
        val old = web ?: return
        web = null
        ready = CompletableDeferred()
        loadedIds.clear()
        status = "未加载"
        pending.values.forEach { it.cancel() }
        pending.clear()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { old.destroy() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun ensure(): Result<Unit> = withContext(Dispatchers.Main) {
        if (web != null && ready.isCompleted) return@withContext Result.success(Unit)
        runCatching {
            val ctx = app ?: error("Zangetsu 运行时未初始化")
            com.aiotvlauncher.data.js.WebViewGuard.blockReason(ctx)?.let { error(it) }
            val currentReady = CompletableDeferred<Boolean>().also { ready = it }
            val w = WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                addJavascriptInterface(Bridge { id, value -> pending.remove(id)?.complete(value) }, "__nexttv")
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!currentReady.isCompleted) currentReady.complete(true)
                    }
                }
            }
            web = w
            w.loadDataWithBaseURL("http://localhost/", BOOTSTRAP, "text/html", "utf-8", null)
            withTimeout(6000) { currentReady.await() }
            Unit
        }.recoverCatching {
            error = "WebView 不可用：${it.message}"
            status = "引擎不可用"
            throw it
        }
    }

    /** 装入一个 provider，返回它实现了哪些方法（用于确认契约齐全）。 */
    suspend fun load(id: String, code: String): Result<String> = runCatching {
        ensure().getOrThrow()
        val payload = JSONObject().put("id", id).put("code", code).toString()
        val raw = evaluate("window.__zsInstall(${jsLiteral(payload)})")
        val methods = unquote(raw.orEmpty())
        if (methods.isBlank()) error("脚本没有导出任何方法")
        loadedIds += id
        status = "已加载 Zangetsu provider"
        Log.i(TAG, "$id 实现方法：$methods")
        methods
    }.onFailure {
        error = it.message ?: "provider 加载失败"
        status = "provider 加载失败"
    }

    /**
     * 调用 provider 方法，返回 JSON 文本（对象/数组都已序列化）。
     * 方法不存在返回 null；执行抛错时把错误抛出去，调用方决定怎么展示。
     */
    suspend fun call(id: String, name: String, argsJson: String = "[]"): String? {
        ensure().getOrThrow()
        val callId = "z" + seq.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pending[callId] = deferred
        val js = "window.__zsCall(${jsLiteral(id)}, ${jsLiteral(name)}, ${jsLiteral(argsJson)}, ${jsLiteral(callId)})"
        if (!runCatching { evaluate(js) }.isSuccess) {
            pending.remove(callId)
            error("调用未能下发（$name）")
        }
        val raw = runCatching { withTimeout(CALL_TIMEOUT_MS) { deferred.await() } }
            .getOrElse {
                pending.remove(callId)
                if (it is TimeoutCancellationException) error("$name 超时（${CALL_TIMEOUT_MS / 1000}s）")
                else error(it.message ?: "$name 调用失败")
            }
        pending.remove(callId)
        val o = runCatching { JSONObject(raw) }.getOrElse { error("$name 返回不是 JSON") }
        if (!o.optBoolean("ok", false)) {
            error(o.optString("error").ifBlank { "$name 执行失败" })
        }
        val v = o.opt("value")
        return when (v) {
            null, JSONObject.NULL -> null
            is String -> v
            else -> v.toString()
        }
    }

    private suspend fun evaluate(js: String): String? = withContext(Dispatchers.Main) {
        val w = web ?: return@withContext null
        suspendCancellableCoroutine { cont ->
            w.evaluateJavascript(js) { value -> if (cont.isActive) cont.resume(value) }
        }
    }

    private fun unquote(value: String): String = runCatching {
        when (val v = org.json.JSONTokener(value).nextValue()) {
            is String -> v
            null -> ""
            else -> v.toString()
        }
    }.getOrDefault(value.trim('"'))

    private fun jsLiteral(text: String): String = JSONObject().put("v", text).toString()
        .let { it.substringAfter("\"v\":").removeSuffix("}").trim() }

    class Bridge(private val deliver: (String, String) -> Unit) {

        @JavascriptInterface
        fun onResult(callId: String, value: String) = deliver(callId, value)

        /**
         * provider 的唯一网络出口。同步实现（跑在 WebView 的 JS 线程上），
         * JS 侧用 Promise 包一层，provider 里 `fetch(...).then(r => r.body)` 的写法不用改。
         */
        @JavascriptInterface
        fun http(url: String, initJson: String): String = runCatching {
            val init = runCatching { JSONObject(initJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
            val headers = init.optJSONObject("headers")?.let { h ->
                h.keys().asSequence().associateWith { k -> h.optString(k) }
            }.orEmpty()
            val method = init.optString("method", "GET").ifBlank { "GET" }
            val body = when (val b = init.opt("body")) {
                null, JSONObject.NULL -> null
                is String -> b
                else -> b.toString()
            }
            val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
            val raw = Http.requestAnySync(
                url = url,
                method = method,
                headers = headers,
                body = body,
                contentType = contentType,
            )
            JSONObject()
                .put("code", raw.code)
                .put("body", String(raw.body, Charsets.UTF_8))
                .put("type", raw.contentType)
                .toString()
        }.getOrElse {
            JSONObject().put("code", -1).put("body", "").put("error", it.message.orEmpty()).toString()
        }

        @JavascriptInterface
        fun log(tag: String, message: String) = Log.d("Zangetsu/$tag", message)
    }
}
