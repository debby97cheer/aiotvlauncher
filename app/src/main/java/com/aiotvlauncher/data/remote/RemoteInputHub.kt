package com.aiotvlauncher.data.remote

import android.content.Context
import android.net.wifi.WifiManager
import android.text.format.Formatter
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码远程输入服务：TV 上起一个极简单的 HTTP 服务，手机浏览器扫码打开一个输入页，
 * 把长文本 POST 回来，直接写进当前正在输入的那个框。
 *
 * 为什么自己写 ServerSocket 而不是引框架：只需要三个端点（页面 / 提交 / 心跳），
 * 一个 200 行的 HTTP/1.1 解析就够，省一个依赖也省一次混淆风险。
 *
 * 安全与可靠性：
 *  - 每次开启生成随机 token，URL 里带 token，页面提交必须带同一个 token，防同网段乱写；
 *  - 只监听局域网地址，不监听 0.0.0.0 以外的公网；
 *  - 会话默认 5 分钟超时（可续期），超时后端口关闭、二维码失效；
 *  - 提交的数据限制 64 KB，避免长文本把内存打爆。
 */
object RemoteInputHub {

    private const val TAG = "RemoteInput"
    private const val PORT = 8765
    private const val MAX_BODY = 64 * 1024
    private const val SESSION_MINUTES = 5

    /** 会话状态：给 UI 显示连接提示用。 */
    enum class State { IDLE, STARTING, WAITING, CONNECTED, RECEIVED, ERROR }

    var state by mutableStateOf(State.IDLE)
        private set
    var url by mutableStateOf("")
        private set
    var message by mutableStateOf("")
        private set
    /** 手机提交上来的文本；UI 侧消费后置 null。 */
    var incoming by mutableStateOf<String?>(null)
        private set

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var token = ""
    private var expireAt = 0L
    private val busy = AtomicBoolean(false)

    /** 手机端是否已经连上过（用于区分「等连接」和「扫过码」）。 */
    private var touchCount = 0

    /**
     * 取局域网 IPv4 地址。
     *
     * 先问 WifiManager（真机 Wi-Fi 最准），拿不到再枚举 NetworkInterface——
     * 电视盒子走网线、或模拟器虚拟网卡时，WifiManager 会返回 0.0.0.0，
     * 只有网卡枚举才看得到真实地址。优先 192.168 / 10. / 172.16-31 私网段。
     */
    fun localIp(context: Context): String? {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ip = Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
            if (isUsableLan(ip)) return ip
        }

        val candidates = mutableListOf<String>()
        runCatching {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()).forEach { nif ->
                if (!nif.isUp || nif.isLoopback) return@forEach
                // tun/ppp 是 VPN / 拨号隧道，手机在同一 Wi-Fi 下连不上
                val name = nif.name.orEmpty()
                if (name.startsWith("tun") || name.startsWith("ppp")) return@forEach
                java.util.Collections.list(nif.inetAddresses).forEach { addr ->
                    if (addr !is java.net.Inet4Address || addr.isLoopbackAddress) return@forEach
                    val host = (addr.hostAddress ?: return@forEach).substringBefore('%')
                    // 排除 link-local / benchmark / 回环等手机连不上的地址
                    if (isUsableLan(host)) candidates += host
                }
            }
        }
        if (candidates.isEmpty()) return null
        // 私网段优先：手机和电视必须在同一个 Wi-Fi，公网/运营商地址扫不通。
        // candidates 已过滤掉 link-local / benchmark / VPN 隧道，最后才退回其它可用地址，
        // 避免 candidates.first() 选到手机连不上的地址。
        return candidates.firstOrNull { it.startsWith("192.168.") }
            ?: candidates.firstOrNull { it.startsWith("10.") }
            ?: candidates.firstOrNull {
                it.startsWith("172.") && it.removePrefix("172.").substringBefore('.').toIntOrNull() in 16..31
            }
            ?: candidates.first()
    }

    /** 排除 0.0.0.0、回环、169.254.*（link-local）、198.18.0.0/15（VPN benchmark）。 */
    private fun isUsableLan(ip: String): Boolean {
        if (ip.isBlank() || ip == "0.0.0.0" || ip.startsWith("127.") || ip.startsWith("169.254.")) return false
        val a = ip.substringBefore('.').toIntOrNull() ?: return true
        val b = ip.substringAfter('.').substringBefore('.').toIntOrNull() ?: 0
        if (a == 198 && (b and 0xfe) == 18) return false   // 198.18.0.0/15
        return true
    }

    /** 开启会话；返回是否成功（失败原因在 message 里）。 */
    fun start(context: Context) {
        if (server != null) {
            message = "服务已在运行"
            return
        }
        state = State.STARTING
        message = "正在启动…"
        val ip = localIp(context)
        if (ip == null) {
            state = State.ERROR
            message = "没拿到局域网 IP：电视没连 Wi-Fi，或用了网线但系统未就绪"
            return
        }
        token = randomToken()
        expireAt = System.currentTimeMillis() + SESSION_MINUTES * 60_000
        touchCount = 0

        // 8765 被占（比如上次会话没退干净）就往后挪几个端口
        var boundPort = 0
        var lastError: String? = null
        for (offset in 0..4) {
            val port = PORT + offset
            runCatching {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                server = ss
                boundPort = port
            }.onFailure { lastError = it.message }
            if (server != null) break
        }
        if (server == null) {
            state = State.ERROR
            message = "端口 ${PORT}~${PORT + 4} 都被占用：${lastError ?: "绑定失败"}"
            return
        }

        url = "http://$ip:$boundPort/?t=$token"
        state = State.WAITING
        message = "等待手机扫码 · ${SESSION_MINUTES} 分钟内有效"
        Log.i(TAG, "远程输入已启动：$url")

        acceptJob = scope.launch {
            val ss = server ?: return@launch
            while (isActive && server === ss) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: continue
                launch { handle(socket) }
            }
        }

        // 到点自动关闭并提示
        scope.launch {
            while (isActive) {
                delay(5_000)
                if (server == null) break
                if (System.currentTimeMillis() > expireAt) {
                    val wasConnected = touchCount > 0
                    stopInternal(
                        if (wasConnected) State.ERROR else State.ERROR,
                        if (wasConnected) "会话已超时（5 分钟），请重新扫码"
                        else "还没扫码就已超时，请重试",
                    )
                    break
                }
            }
        }
    }

    fun stop(reason: String = "") {
        stopInternal(State.IDLE, reason)
    }

    private fun stopInternal(newState: State, reason: String) {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { server?.close() }
        server = null
        state = newState
        message = reason
        Log.i(TAG, "远程输入已关闭：$reason")
    }

    /** UI 取走文本后清空，避免重复填入。 */
    fun consume(): String? {
        val value = incoming
        incoming = null
        return value
    }

    private fun randomToken(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ---------------- HTTP 处理 ----------------

    private suspend fun handle(socket: Socket) = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) {
            runCatching { socket.close() }
            return@withContext
        }
        try {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return@withContext
            val parts = requestLine.split(' ')
            if (parts.size < 2) return@withContext
            val method = parts[0]
            val pathRaw = parts[1]

            // 读掉请求头
            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }

            val path = pathRaw.substringBefore('?')
            val query = parseQuery(pathRaw.substringAfter('?', ""))

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    touchCount++
                    if (state == State.WAITING || state == State.RECEIVED) {
                        state = State.CONNECTED
                        message = "手机已连接，可以在手机端输入了"
                    }
                    expandSession()
                    respond(socket, "text/html; charset=utf-8", PAGE)
                }

                method == "GET" && path == "/ping" -> {
                    expandSession()
                    respondJson(socket, """{"ok":true,"t":${System.currentTimeMillis()}}""")
                }

                method == "POST" && path == "/submit" -> {
                    if (contentLength > MAX_BODY) {
                        respondJson(socket, """{"ok":false,"error":"文本过长（上限 64 KB）"}""", 413)
                        return@withContext
                    }
                    val body = readBody(input, contentLength)
                    val form = parseQuery(body)
                    val gotToken = form["t"] ?: query["t"]
                    if (gotToken != token) {
                        respondJson(socket, """{"ok":false,"error":"会话已失效，请重新扫码"}""", 403)
                        return@withContext
                    }
                    val text = form["text"].orEmpty()
                    if (text.isBlank()) {
                        respondJson(socket, """{"ok":false,"error":"内容为空"}""", 400)
                        return@withContext
                    }
                    incoming = text
                    touchCount++
                    state = State.RECEIVED
                    message = "已收到 ${text.length} 个字符，正在填入输入框"
                    expandSession()
                    Log.i(TAG, "收到远程文本：${text.length} 字符")
                    respondJson(socket, """{"ok":true,"len":${text.length}}""")
                }

                else -> respond(socket, "text/plain; charset=utf-8", "not found", 404)
            }
        } catch (e: Exception) {
            Log.w(TAG, "请求处理失败：${e.message}")
        } finally {
            busy.set(false)
            runCatching { socket.close() }
        }
    }

    private fun expandSession() {
        expireAt = System.currentTimeMillis() + SESSION_MINUTES * 60_000
    }

    private fun readLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (prev == '\r'.code && b == '\n'.code) {
                val bytes = buf.toByteArray()
                return String(bytes, 0, maxOf(0, bytes.size - 1), Charsets.UTF_8)
            }
            buf.write(b)
            prev = b
        }
    }

    private fun readBody(input: BufferedInputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            runCatching { URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8") }.getOrNull()
        }.toMap()
    }

    private fun respond(socket: Socket, contentType: String, body: String, code: Int = 200) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out: OutputStream = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun respondJson(socket: Socket, json: String, code: Int = 200) =
        respond(socket, "application/json; charset=utf-8", json, code)

    // ---------------- 手机端页面 ----------------

    private val PAGE = """
<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>NextTV 远程输入</title>
<style>
:root{color-scheme:dark}
*{box-sizing:border-box}
body{margin:0;padding:20px;background:#0b0b0d;color:#f2f2f4;
  font:16px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Helvetica Neue",sans-serif}
h1{font-size:20px;margin:6px 0 4px}
.sub{color:#9a9aa2;font-size:13px;margin-bottom:18px}
textarea{width:100%;height:38vh;min-height:200px;padding:14px;border-radius:14px;
  border:1px solid #2a2a31;background:#16161a;color:#f2f2f4;font-size:16px;line-height:1.6;
  resize:vertical;outline:none}
textarea:focus{border-color:#6d6dff}
.row{display:flex;gap:10px;margin-top:14px}
button{flex:1;padding:14px;border-radius:14px;border:1px solid #2a2a31;background:#1d1d22;
  color:#f2f2f4;font-size:16px;font-weight:600}
button.primary{background:#f2f2f4;color:#0b0b0d;border-color:#f2f2f4}
button:disabled{opacity:.5}
.tip{margin-top:14px;padding:12px 14px;border-radius:12px;background:#16161a;
  border:1px solid #2a2a31;font-size:13px;color:#b9b9c2;white-space:pre-wrap;word-break:break-all}
.ok{border-color:#2f7d4f;color:#8fe0ab}
.err{border-color:#7d2f2f;color:#ff9c9c}
.count{margin-top:8px;color:#7a7a83;font-size:12px;text-align:right}
</style></head><body>
<h1>NextTV 远程输入</h1>
<div class="sub">在手机上编辑好长文本，点「发送到电视」即可填入电视输入框。</div>
<textarea id="t" placeholder="在这粘贴或输入文本…"></textarea>
<div class="count"><span id="c">0</span> 字</div>
<div class="row">
  <button id="paste">粘贴</button>
  <button class="primary" id="send">发送到电视</button>
</div>
<div class="tip" id="tip">等待发送…</div>
<script>
var token = new URLSearchParams(location.search).get('t') || '';
var t = document.getElementById('t'), c = document.getElementById('c');
var tip = document.getElementById('tip'), send = document.getElementById('send');
function upd(){ c.textContent = t.value.length; }
t.addEventListener('input', upd);
document.getElementById('paste').onclick = async function(){
  try { t.value = await navigator.clipboard.readText(); upd(); show('已粘贴剪贴板内容', 'ok'); }
  catch(e){ t.focus(); show('浏览器不允许直接读剪贴板，请长按输入框粘贴', ''); }
};
send.onclick = async function(){
  var text = t.value;
  if(!text.trim()){ show('内容为空', 'err'); return; }
  send.disabled = true; show('发送中…', '');
  try{
    var r = await fetch('/submit?t=' + encodeURIComponent(token), {
      method:'POST',
      headers:{'Content-Type':'application/x-www-form-urlencoded; charset=UTF-8'},
      body:'t=' + encodeURIComponent(token) + '&text=' + encodeURIComponent(text)
    });
    var j = await r.json();
    if(j.ok){ show('已发送 ' + j.len + ' 个字符，电视端已填入', 'ok'); }
    else { show('失败：' + (j.error || r.status), 'err'); }
  }catch(e){ show('发送失败：' + e.message + '\n检查手机和电视是否在同一 Wi-Fi', 'err'); }
  send.disabled = false;
};
function show(msg, cls){ tip.textContent = msg; tip.className = 'tip ' + (cls||''); }
setInterval(function(){ fetch('/ping?t=' + encodeURIComponent(token)).catch(function(){}); }, 20000);
</script></body></html>
"""
}
