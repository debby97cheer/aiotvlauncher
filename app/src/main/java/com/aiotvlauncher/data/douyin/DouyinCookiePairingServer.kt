package com.aiotvlauncher.data.douyin

import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网手机扫码推 Cookie 临时配对服务（参考 `yangyu2004/myDV` `CookiePairingServer`，
 * 仅在配对弹窗打开期间监听随机端口 + 一次性令牌，关闭弹窗立即停服释放端口）。
 */
class DouyinCookiePairingServer(
    private val onCookieReceived: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    val token: String = randomToken()

    var pairingUrl: String = ""
        private set

    fun start(): String {
        if (!running.compareAndSet(false, true)) return pairingUrl
        val ss = ServerSocket(0)
        serverSocket = ss
        val ip = detectLanIpv4() ?: "127.0.0.1"
        pairingUrl = "http://$ip:${ss.localPort}/pair?token=$token"
        acceptThread = Thread({
            while (running.get()) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                Thread { handleClient(sock) }.apply { isDaemon = true; start() }
            }
        }, "DouyinPairingServer").apply { isDaemon = true; start() }
        return pairingUrl
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val target = parts[1]

                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }

                if (method == "GET" && target.startsWith("/pair") && target.contains("token=$token")) {
                    writeHtml(s, 200, pairingHtml(token))
                    return
                }
                if (method == "POST" && target.startsWith("/submit")) {
                    val safeLen = contentLength.coerceIn(0, 128 * 1024)
                    val buf = CharArray(safeLen)
                    var read = 0
                    while (read < safeLen) {
                        val n = reader.read(buf, read, safeLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    val body = String(buf, 0, read)
                    val form = parseForm(body)
                    if (form["token"] != token) {
                        writeHtml(s, 403, resultHtml("配对令牌无效或已过期，请在电视端重新打开二维码。"))
                        return
                    }
                    val cookie = form["cookie"].orEmpty().trim()
                    if (cookie.isEmpty()) {
                        writeHtml(s, 400, resultHtml("Cookie 不能为空，请返回重新粘贴。"))
                        return
                    }
                    onCookieReceived(cookie)
                    writeHtml(s, 200, resultHtml("已推送至电视端，正在校验登录状态，可以关闭此页面。"))
                    return
                }
                writeHtml(s, 404, resultHtml("无效链接"))
            }.onFailure {
                Log.w("DouyinPairing", "配对请求异常：${it.message}")
            }
        }
    }

    private fun writeHtml(socket: Socket, code: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            else -> "Not Found"
        }
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun parseForm(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        body.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                out[k] = v
            }
        }
        return out
    }

    private fun pairingHtml(tok: String): String = """
        <!doctype html>
        <html lang="zh-CN">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width,initial-scale=1" />
          <title>NextTV 抖音 Cookie 配对</title>
          <style>
            body{background:#111216;color:#f3f4f6;font-family:-apple-system,BlinkMacSystemFont,sans-serif;margin:0;padding:24px;}
            .card{max-width:520px;margin:0 auto;background:#1c1e24;border-radius:16px;padding:20px;box-shadow:0 8px 30px rgba(0,0,0,.4);}
            h2{margin:0 0 8px;font-size:20px;}
            p{color:#9ca3af;font-size:13px;line-height:1.6;}
            textarea{width:100%;box-sizing:border-box;min-height:140px;background:#111216;color:#fff;border:1px solid #374151;border-radius:10px;padding:12px;font-size:13px;}
            button{width:100%;margin-top:14px;padding:12px;border:none;border-radius:10px;background:#fff;color:#111;font-weight:700;font-size:15px;}
          </style>
        </head>
        <body>
          <div class="card">
            <h2>推送抖音 Cookie 到电视</h2>
            <p>在浏览器登录 douyin.com 后复制完整 Cookie（含 sessionid / ttwid），粘贴到下方并点击提交。</p>
            <form method="post" action="/submit">
              <input type="hidden" name="token" value="$tok" />
              <textarea name="cookie" placeholder="在此粘贴完整 Cookie 字符串..."></textarea>
              <button type="submit">推送到电视登录</button>
            </form>
          </div>
        </body>
        </html>
    """.trimIndent()

    private fun resultHtml(msg: String): String = """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8" /><meta name="viewport" content="width=device-width,initial-scale=1" />
        <title>配对结果</title></head>
        <body style="background:#111216;color:#f3f4f6;font-family:sans-serif;padding:40px;text-align:center;">
        <h3>$msg</h3></body></html>
    """.trimIndent()

    companion object {
        private fun randomToken(): String {
            val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
            val r = SecureRandom()
            return buildString(16) { repeat(16) { append(chars[r.nextInt(chars.length)]) } }
        }

        fun detectLanIpv4(): String? = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback
        }.getOrNull()
    }
}
