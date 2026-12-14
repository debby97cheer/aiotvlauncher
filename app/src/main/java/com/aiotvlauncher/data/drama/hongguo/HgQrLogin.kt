package com.aiotvlauncher.data.drama.hongguo

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.net.DohDns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 红果**官网扫码登录**（网页 passport 通道）。
 *
 * ## 为什么走这条路
 * App 侧 passport（短信登录）每个请求都要 Gorgon/Argus/Ladon 全套签名，电视端还要过
 * 滑块风控；而官网 `hongguoduanju.com` 的扫码握手是**浏览器流程，不带任何请求签名**，
 * 只靠一个 Cookie jar。手机用红果 App 扫码确认后，服务端通过重定向链下发
 * `sessionid`，正好就是 [HgCredentialStore.saveAccount] 需要的账号凭证。
 *
 * ## 端点（2026-11-14 实时探测全部 PASS）
 * - `GET /passport/web/get_qrcode/` → `data.token` + `data.qrcode`（PNG data URL）+ `expire_time`
 * - `GET /passport/web/check_qrconnect/?token=…` → `data.status`（new/1 等待、2 已扫、3 确认）
 * - 确认后跟随 `data.redirect_url`（限官方域名，最多 5 跳）拿 session Cookie
 * - `GET /passport/account/info/v2/` → 校验登录态并取昵称
 *
 * 固定 query：`aid=513755`、`passport_jssdk_version=3.4.10`、`account_sdk_source=web` 等。
 * 头必须像浏览器（UA / Referer / Origin），并显式 `Accept-Encoding: identity`，
 * 否则 OkHttp 自动加 gzip 会让官网返回非预期内容。
 *
 * Cookie 只在本实例内存里，登录成功后由 UI 交给 `HgCredentialStore` 落到应用私有
 * SharedPreferences；日志不打 token / Cookie 值。
 */
class HgQrLogin {

    data class QrSession(
        val token: String,
        /** 服务端直接给的 PNG data URL，不需要本地再生成二维码。 */
        val imageDataUrl: String,
        val expiresIn: Int,
        val hint: String,
    )

    data class Account(val uid: String, val name: String)

    sealed class PollState {
        object Waiting : PollState()
        object Scanned : PollState()
        data class Confirmed(val redirect: String) : PollState()
        object Expired : PollState()
        data class Failed(val message: String) : PollState()
    }

    private companion object {
        const val TAG = "HgQrLogin"
        const val BASE = "https://hongguoduanju.com"
        const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        const val MAX_REDIRECTS = 5
    }

    private val http: OkHttpClient = OkHttpClient.Builder()
        // 官网通道要直连：不挂 NetProxy 的系统/自研代理；DohDns 负责 IPv4 优先与补 A 记录。
        .dns(DohDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 只在内存里存在的 Cookie jar；握手期间每一步的 Set-Cookie 都要吸收。 */
    private val cookies = LinkedHashMap<String, String>()

    fun start(): QrSession {
        cookies.clear()
        val data = api("/passport/web/get_qrcode/", mapOf("next" to "$BASE/"))
        val token = data.optString("token").trim()
        val raw = data.optString("qrcode").trim()
        if (token.isEmpty() || raw.isEmpty()) {
            throw IOException("红果登录二维码格式已变化，请稍后重试")
        }
        val image = if (raw.startsWith("data:image/", ignoreCase = true)) raw
        else "data:image/png;base64," + raw.substringAfter("base64,", raw)
        if (image.length > 512 * 1024) throw IOException("红果登录二维码过大")

        val rawExpire = data.optLong("expire_time", 180L)
        val nowSec = System.currentTimeMillis() / 1000
        val seconds = if (rawExpire > 1_000_000_000L) rawExpire - nowSec else rawExpire
        val valid = seconds.coerceIn(1, 600).toInt()
        Log.i(TAG, "扫码会话已建立，有效期 ${valid}s（二维码 ${image.length} 字符）")
        return QrSession(
            token = token,
            imageDataUrl = image,
            expiresIn = valid,
            hint = hintOf(data),
        )
    }

    fun poll(token: String): PollState {
        val data = api("/passport/web/check_qrconnect/", mapOf("next" to "$BASE/", "token" to token))
        val s = data.optString("status").trim()
        return when {
            s == "3" || s.equals("3confirmed", true) || s.equals("confirmed", true) ->
                PollState.Confirmed(data.optString("redirect_url").trim())
            s == "2" || s.equals("2scanned", true) || s.equals("scanned", true) ->
                PollState.Scanned
            s == "4" || s == "5" || s.equals("expired", true) ||
                s.equals("4change", true) || s.equals("5expired", true) -> PollState.Expired
            else -> PollState.Waiting // 未知状态按等待处理，避免误判成失败
        }
    }

    /** 手机确认后服务端给一串重定向；每一跳都可能下发 session Cookie，必须逐跳吸收。 */
    fun confirm(redirect: String) {
        var current = redirect
        for (hop in 0 until MAX_REDIRECTS) {
            val url = runCatching { current.toHttpUrl() }.getOrNull()
                ?: throw IOException("登录确认跳转地址无效")
            if (!url.isHttps || !official(url.host)) {
                throw IOException("登录确认跳转到了非红果官网地址")
            }
            get(url).use { r ->
                absorb(r)
                val location = r.header("Location")
                if (r.code in 300..399 && !location.isNullOrBlank()) {
                    current = url.resolve(location)?.toString()
                        ?: throw IOException("登录确认跳转地址无效")
                    return@use
                }
                if (r.code != 200) throw IOException("登录确认失败（HTTP ${r.code}）")
                current = ""
            }
            if (current.isEmpty()) return
        }
        throw IOException("登录确认跳转次数过多")
    }

    fun profile(): Account {
        val data = api("/passport/account/info/v2/", emptyMap())
        val uid = data.optString("user_id_str").ifBlank { data.optString("user_id") }.trim()
        if (uid.isEmpty() || !uid.all(Char::isDigit) || uid.all { it == '0' }) {
            throw IOException("登录态未通过红果账号验证，请重新扫码")
        }
        val name = data.optString("name").ifBlank {
            data.optString("screen_name").ifBlank { data.optString("username") }
        }.trim().ifBlank { "红果用户" }
        return Account(uid, name.take(40))
    }

    fun cookieHeader(): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    fun hasSession(): Boolean =
        cookies.containsKey("sessionid") || cookies.containsKey("sessionid_ss")

    // ------------------------------------------------------------ 内部

    private fun api(path: String, extra: Map<String, String>): JSONObject {
        val url = buildUrl(path, extra)
        get(url).use { r ->
            absorb(r)
            if (r.code != 200) throw IOException("红果官网请求失败（HTTP ${r.code}）")
            val text = r.body?.string().orEmpty()
            if (text.isBlank()) throw IOException("红果官网返回空响应，请检查网络")
            val root = runCatching { JSONObject(text) }.getOrElse {
                throw IOException("红果官网返回格式异常")
            }
            val message = root.optString("message").trim()
            if (message.isNotEmpty() && !message.equals("success", true)) {
                throw IOException(root.optJSONObject("data")?.optString("description").orEmpty()
                    .ifBlank { "红果官网返回：$message" })
            }
            if (root.has("code") && root.optInt("code", 0) != 0) {
                throw IOException("红果官网返回错误（code=${root.optInt("code")}）")
            }
            return root.optJSONObject("data") ?: throw IOException("红果官网响应缺少数据")
        }
    }

    private fun buildUrl(path: String, extra: Map<String, String>): HttpUrl {
        val b = (BASE + path).toHttpUrl().newBuilder()
            .addQueryParameter("aid", "513755")
            .addQueryParameter("passport_jssdk_version", "3.4.10")
            .addQueryParameter("passport_jssdk_type", "normal")
            .addQueryParameter("account_sdk_source", "web")
            .addQueryParameter("is_from_ttaccountsdk", "1")
            .addQueryParameter("language", "zh")
        extra.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun get(url: HttpUrl): Response {
        val b = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "$BASE/")
            .header("Origin", BASE)
            .header("Accept", "application/json, text/javascript")
            .header("Accept-Encoding", "identity")
            .header("Connection", "close")
        val cookie = cookieHeader()
        if (cookie.isNotEmpty()) b.header("Cookie", cookie)
        return http.newCall(b.get().build()).execute()
    }

    private fun absorb(r: Response) {
        r.headers("Set-Cookie").forEach { row ->
            val pair = row.substringBefore(';').trim()
            val at = pair.indexOf('=')
            if (at <= 0) return@forEach
            val name = pair.substring(0, at).trim()
            val value = pair.substring(at + 1).trim()
            if (name.isEmpty() || value.length > 4096) return@forEach
            val lower = row.lowercase(Locale.ROOT)
            val dead = lower.contains("max-age=0") ||
                lower.contains("expires=thu, 01 jan 1970") ||
                lower.contains("expires=thu, 1 jan 1970")
            if (dead) cookies.remove(name)
            else if (cookies.containsKey(name) || cookies.size < 64) cookies[name] = value
        }
    }

    private fun official(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        return h == "hongguoduanju.com" || h.endsWith(".hongguoduanju.com")
    }

    private fun hintOf(data: JSONObject): String {
        val copy = data.optJSONObject("copywriting")
            ?: runCatching {
                JSONObject(data.optString("copywriting").trim().takeIf { it.startsWith("{") }.orEmpty())
            }.getOrNull()
            ?: return ""
        val title = copy.optString("title").trim()
        val desc = copy.optString("desc").trim()
            .replace(Regex("\\[/?color[^]]*]"), "")
            .replace("[/]", "")
            .trim()
        return when {
            title.isEmpty() -> desc
            desc.isEmpty() -> title
            else -> "$title：$desc"
        }
    }
}
