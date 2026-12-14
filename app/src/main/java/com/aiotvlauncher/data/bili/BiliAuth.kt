package com.aiotvlauncher.data.bili

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONObject

/**
 * B 站扫码登录（Web 扫码，TV 上最合适的形态）。
 *
 * ## 为什么要走新接口（v2.8.1 修复）
 *
 * 旧实现用 `qrcode/getLoginUrl` + POST `qrcode/getLoginInfo`。B 站已经把 Web 扫码
 * 迁到新体系：现在 `getLoginUrl` 返回的二维码 URL 是
 * `account.bilibili.com/h5/account-h5/auth/scan-web?qrcode_key=...`，
 * 而**老 `getLoginInfo` 对这个 key 永远返回 `{"code":200000,"status":false}`**。
 * 表现就是：手机上已经扫码并点了「确认登录」，TV 端却一直停在「请用 App 扫描」，
 * 二维码也不刷新；重新扫同一个码手机还会提示「已扫码但未确认」。
 *
 * 现在改走官方 Web 当前在用的两个端点：
 * ```
 * GET passport.bilibili.com/x/passport-login/web/qrcode/generate?source=main-fe
 *     → { data: { url, qrcode_key } }
 * GET passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=...&source=main-fe
 *     → data.code: 86101 未扫码 / 86090 已扫码待确认 / 86038 已失效 / 0 成功
 * ```
 * 成功时凭证同时出现在 **Set-Cookie 响应头** 和 **`data.url` 的 query 参数**里，
 * 两个来源都解析并合并，避免只认一个导致「登录已确认但没拿到凭证」。
 *
 * 这里**只用用户自己扫码授权的 Cookie**，不碰密码、不绕过风控、不代做任何账号操作。
 */
object BiliAuth {

    private const val TAG = "BiliAuth"
    private const val PASSPORT = "https://passport.bilibili.com"
    private const val API = "https://api.bilibili.com"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val REFERER = "https://www.bilibili.com/"

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Referer" to REFERER,
        "Origin" to "https://www.bilibili.com",
        "Accept" to "application/json, text/plain, */*",
    )

    data class QrSession(val url: String, val key: String)

    sealed interface PollState {
        data object Waiting : PollState
        data object Scanned : PollState
        data object Expired : PollState
        data class Failed(val message: String) : PollState
        data class Success(val cookie: String, val csrf: String, val mid: Long) : PollState
    }

    data class User(val mid: Long, val name: String, val face: String)

    /** 申请二维码。优先新接口，失败时回退老接口（两边的 key 实测通用）。 */
    suspend fun requestQr(): QrSession {
        runCatching {
            val root = JSONObject(
                Http.getText(
                    "$PASSPORT/x/passport-login/web/qrcode/generate?source=main-fe",
                    headers = headers(),
                    timeoutMs = 10_000,
                )
            )
            if (root.optInt("code", -1) == 0) {
                val d = root.optJSONObject("data")
                val url = d?.optString("url").orEmpty()
                val key = d?.optString("qrcode_key").orEmpty()
                if (url.isNotBlank() && key.isNotBlank()) {
                    BiliSettings.rememberQrKey(key)
                    Log.i(TAG, "qrcode generated (new api), key=$key")
                    return QrSession(url, key)
                }
            }
        }.onFailure { Log.w(TAG, "generate failed, fallback to legacy: ${it.message}") }

        val text = Http.getText(
            "$PASSPORT/qrcode/getLoginUrl",
            headers = headers(),
            timeoutMs = 10_000,
        )
        val root = JSONObject(text)
        if (root.optInt("code", -1) != 0) error("申请二维码失败：${root.optString("message")}")
        val data = root.optJSONObject("data") ?: error("二维码响应为空")
        val url = data.optString("url")
        val key = data.optString("oauthKey").ifBlank { data.optString("qrcode_key") }
        if (url.isBlank() || key.isBlank()) error("二维码响应缺少 url / key")
        BiliSettings.rememberQrKey(key)
        Log.i(TAG, "qrcode generated (legacy api), key=$key")
        return QrSession(url, key)
    }

    /**
     * 恢复「手机已确认、TV 没察觉」的登录。
     *
     * 打开面板时先查一次上次未过期的 key：如果服务端已经生成凭证，
     * 直接返回 Success，用户不用再扫一遍。查不到就返回 null 走正常生成流程。
     */
    suspend fun resumeFromPending(): PollState.Success? {
        if (BiliSettings.isLoggedIn) return null
        val key = BiliSettings.resumeQrKey() ?: return null
        Log.i(TAG, "resuming pending qrcode key=$key")
        return runCatching { poll(key) }
            .onFailure { Log.w(TAG, "resume poll failed: ${it.message}") }
            .getOrNull() as? PollState.Success
    }

    /**
     * 轮询一次。只认新 `poll` 的状态码，同时兼容老接口的 status/data 形态。
     */
    suspend fun poll(key: String): PollState {
        val resp = runCatching {
            Http.getWithHeaders(
                "$PASSPORT/x/passport-login/web/qrcode/poll?qrcode_key=$key&source=main-fe",
                headers = headers(),
                timeoutMs = 10_000,
            )
        }.getOrElse { return PollState.Failed("轮询网络失败：${it.message ?: "无响应"}") }

        val root = runCatching { JSONObject(resp.body) }
            .getOrElse { return PollState.Failed("轮询返回不是 JSON") }

        val d = root.optJSONObject("data")
        val stateCode = d?.optInt("code", Int.MIN_VALUE) ?: Int.MIN_VALUE
        val stateMsg = d?.optString("message").orEmpty()
        val redirect = d?.optString("url").orEmpty()
        val refreshToken = d?.optString("refresh_token").orEmpty()
        val setCookies = resp.headers["Set-Cookie"].orEmpty() + resp.headers["set-cookie"].orEmpty()

        Log.d(TAG, "poll state=$stateCode msg=$stateMsg cookies=${setCookies.size} redirectLen=${redirect.length}")

        // ── 成功 ──
        // 新接口给 data.code=0；老接口给 status=true；个别响应 code 缺省但带 refresh_token。
        val legacyData = if (d == null) root.optInt("data", 0) else 0
        val success = stateCode == 0 ||
            root.optBoolean("status", false) ||
            (refreshToken.isNotBlank() && redirect.isNotBlank())
        if (success) {
            // 顺便兼容「成功重定向 URL 直接放在顶层」的旧格式
            val topUrl = root.optString("url").ifBlank { redirect }
            val (cookie, values) = collectCredentials(setCookies, topUrl)
            val csrf = values["bili_jct"].orEmpty()
            val sess = values["SESSDATA"].orEmpty()
            val mid = values["DedeUserID"]?.toLongOrNull() ?: 0L
            if (sess.isBlank()) {
                Log.w(TAG, "login confirmed but SESSDATA missing; cookie names=${values.keys}")
                return PollState.Failed("登录已确认但没拿到 SESSDATA，请刷新二维码重试")
            }
            if (csrf.isBlank()) {
                Log.w(TAG, "login confirmed but bili_jct missing; cookie names=${values.keys}")
                return PollState.Failed("登录已确认但没拿到 bili_jct，请刷新二维码重试")
            }
            Log.i(TAG, "login success, mid=$mid, cookie fields=${values.keys}")
            return PollState.Success(cookie, csrf, mid)
        }

        return when (stateCode) {
            86101 -> PollState.Waiting
            86090 -> PollState.Scanned
            86038, 86039 -> PollState.Expired
            else -> when {
                // 老接口兜底：-4 未扫码、-5 已扫码待确认、-2 过期
                legacyData == -5 || root.optInt("code") == 200001 -> PollState.Scanned
                legacyData == -2 || root.optInt("code") == 86038 -> PollState.Expired
                root.optString("message").contains("失效") || stateMsg.contains("过期") -> PollState.Expired
                else -> PollState.Waiting
            }
        }
    }

    /**
     * 合并凭证：Set-Cookie 优先，`data.url` 的 query 参数补缺，最后补访客 buvid3/buvid4。
     * B 站现在会校验 buvid，缺了容易触发风控，所以把访客凭证一起带上。
     */
    private fun collectCredentials(
        setCookies: List<String>,
        redirect: String,
    ): Pair<String, Map<String, String>> {
        val values = LinkedHashMap<String, String>()

        setCookies.forEach { line ->
            line.substringBefore(';').trim().let { first ->
                val name = first.substringBefore('=', "").trim()
                val value = first.substringAfter('=', "").trim()
                if (name.isNotBlank() && value.isNotBlank()) values[name] = value
            }
        }

        if (redirect.isNotBlank() && redirect.contains("?")) {
            runCatching {
                redirect.substringAfter('?').substringBefore('#').split('&').forEach { pair ->
                    val name = pair.substringBefore('=').trim()
                    if (name.isBlank()) return@forEach
                    // 不能 URLDecode！B 站 SESSDATA 的值本身就是带 %2C / %2A 的编码串，
                    // Cookie 头里必须原样发送；解码成逗号星号会被服务端判为无效凭证。
                    val value = pair.substringAfter('=').trim()
                    if (value.isNotBlank() && !values.containsKey(name)) values[name] = value
                }
            }.onFailure { Log.w(TAG, "parse redirect url failed: ${it.message}") }
        }

        // 访客凭证兜底：只补没有的字段，不覆盖登录返回的 buvid3
        BiliSettings.visitorCookie.split(';').forEach { part ->
            val name = part.substringBefore('=', "").trim()
            val value = part.substringAfter('=', "").trim()
            if (name.isNotBlank() && value.isNotBlank() && !values.containsKey(name)) {
                values[name] = value
            }
        }

        val cookie = values.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return cookie to values
    }

    /** Cookie 串合并去重：后面的（登录凭证）覆盖前面的（访客凭证）同名项。 */
    fun mergeCookie(vararg parts: String): String {
        val values = LinkedHashMap<String, String>()
        parts.filter { it.isNotBlank() }.forEach { part ->
            part.split(';').forEach { piece ->
                val name = piece.substringBefore('=', "").trim()
                val value = piece.substringAfter('=', "").trim()
                if (name.isNotBlank() && value.isNotBlank()) values[name] = value
            }
        }
        return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 用保存的凭证查一次 nav，确认是否真的登录、并刷新昵称头像。 */
    suspend fun refreshUser(): Result<User> = runCatching {
        if (!BiliSettings.isLoggedIn) error("未登录")
        val h = headers().toMutableMap().apply {
            put("Cookie", mergeCookie(BiliSettings.visitorCookie, BiliSettings.authCookie))
        }
        val root = JSONObject(
            Http.getText("$API/x/web-interface/nav", headers = h, timeoutMs = 10_000)
        )
        val data = root.optJSONObject("data") ?: error("nav 响应为空")
        if (!data.optBoolean("isLogin", false)) error("登录态已失效，请重新扫码")
        val user = User(
            mid = data.optLong("mid"),
            name = data.optString("uname"),
            face = data.optString("face"),
        )
        BiliSettings.updateProfile(user.name, user.face)
        user
    }

    /** 登录成功后写凭证并补一次资料。资料校验失败不回滚凭证，但如实返回。 */
    suspend fun finishLogin(state: PollState.Success): Result<User> {
        BiliSettings.applyLogin(state.cookie, state.csrf, state.mid, "", "")
        return refreshUser()
    }
}
