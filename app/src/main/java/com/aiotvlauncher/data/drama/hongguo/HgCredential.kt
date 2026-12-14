package com.aiotvlauncher.data.drama.hongguo

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 红果播放的**身份凭证**。
 *
 * ## 为什么要这一层
 * 旧实现是「匿名播放」：本地随便造一个 device_id 就发取流请求，失败就自动
 * 换设备重试（`deviceResets` / 身份轮换 / 硬重置档案）。服务端从 2026-11 起
 * 对未授权身份统一返回 `HTTP 200` + **0 字节**（不报错、不给码），于是外层
 * 只能一直空转，最后甩出一句「匿名播放接口已被服务端关闭」——既不准确，
 * 用户也不知道该怎么办。
 *
 * 现在把规则写死：**没有有效凭证，一个取流请求都不发**。
 *
 * ## 什么算有效凭证（二选一）
 * - `ACCOUNT`：用户登录后拿到的 `sessionid` / 完整 Cookie。设置页可手动导入，
 *   也可由后续接入的短信登录写入。这是最稳的身份。
 * - `DEVICE_SESSION`：服务端**明确签发**的设备会话（`device_id` + `device_token`
 *   + 注册响应里的 `Set-Cookie`）。注意它和「匿名瞎编的 device_id」不是一回事：
 *   前者有服务端下发的 token，后者没有。
 *
 * 两者都带过期时间，过期即未授权。凭证只保存在应用私有 SharedPreferences，
 * 日志里只打类型与长度，绝不打 token / Cookie 内容。
 */
class HgCredentialStore(context: Context) {

    enum class Kind { ACCOUNT, DEVICE_SESSION }

    data class Credential(
        val kind: Kind,
        /** 展示用标识（账号昵称或脱敏 device_id），不含密钥。 */
        val subject: String,
        /** 请求要带的完整 Cookie 串；可为空（设备会话靠签名里的 device_id 体现）。 */
        val cookie: String,
        /** 服务端签发的凭据：账号是 sessionid，设备会话是 device_token / device_id。 */
        val token: String,
        val savedAt: Long,
    ) {
        fun fresh(ttlMs: Long, now: Long = System.currentTimeMillis()): Boolean =
            token.isNotBlank() && savedAt > 0L && now - savedAt < ttlMs
    }

    private companion object {
        const val TAG = "DramaOHG"
        const val PREFS = "hg_credential_v1"
        const val ACCOUNT_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val SESSION_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun account(): Credential? = read(Kind.ACCOUNT, ACCOUNT_TTL_MS)

    fun session(): Credential? = read(Kind.DEVICE_SESSION, SESSION_TTL_MS)

    /**
     * 严格模式：只认账号登录凭证，设备会话不算。
     * 默认关闭——用户可在设置页打开，强制「必须登录才能播」。
     */
    var requireAccountOnly: Boolean
        get() = prefs.getBoolean("strict_account", false)
        set(value) {
            prefs.edit().putBoolean("strict_account", value).apply()
            Log.i(TAG, "凭证严格模式=${if (value) "仅账号登录" else "账号或设备会话"}")
        }

    /** 未授权 = 两类凭证都缺失或都已过期。 */
    fun isAuthorized(): Boolean =
        if (requireAccountOnly) account() != null else account() != null || session() != null

    /** 当前生效的凭证（账号优先），用于 UI 展示。 */
    fun current(): Credential? = account() ?: session()

    fun summary(): String = current()?.let {
        when (it.kind) {
            Kind.ACCOUNT -> "已登录（账号凭证 · ${it.subject}）"
            Kind.DEVICE_SESSION -> "已授权（设备会话 · ${it.subject}）"
        }
    } ?: "未登录 —— 播放需要先登录或导入有效凭证"

    /**
     * 合并成 Cookie 请求头。只放**服务端真实下发或用户真实导入**的 Cookie，
     * 绝不自己拼 `device_id=xxx` 之类的伪 Cookie：实测视频/CDN 带多余头会被判 403，
     * 而未授权判定靠的是 [Credential.token]，不需要伪造请求头。
     */
    fun cookieHeader(): String {
        val pairs = LinkedHashMap<String, String>()
        listOfNotNull(session(), account()).forEach { c ->
            c.cookie.split(';').map { it.trim() }.filter { it.contains('=') }
                .forEach { kv ->
                    val name = kv.substringBefore('=').trim()
                    if (name.isNotEmpty()) pairs[name] = kv
                }
        }
        return pairs.values.joinToString("; ")
    }

    /**
     * 导入账号凭证。接受三种常见粘贴形态：
     * - 完整 Cookie 串（`sessionid=xxx; sid_tt=yyy; ...`）
     * - 单独的 `sessionid=xxx`
     * - 裸 32 位 sessionid（自动补 `sessionid=`）
     *
     * @return 是否保存成功；格式明显不对时返回 false，由 UI 提示。
     */
    fun saveAccount(raw: String): Boolean {
        val s = raw.trim().removePrefix("Cookie:").trim()
        if (s.isEmpty()) return false
        val cookie = when {
            s.contains('=') -> s
            s.length in 24..64 && s.all { it.isLetterOrDigit() || it == '-' || it == '_' } ->
                "sessionid=$s"
            else -> return false
        }
        val sessionId = Regex("sessionid(?:_ss)?=([^;\\s]+)", RegexOption.IGNORE_CASE)
            .find(cookie)?.groupValues?.get(1).orEmpty()
        if (sessionId.isBlank()) return false
        write(
            Kind.ACCOUNT,
            Credential(
                kind = Kind.ACCOUNT,
                subject = "${sessionId.take(4)}****",
                cookie = cookie,
                token = sessionId,
                savedAt = System.currentTimeMillis(),
            ),
        )
        Log.i(TAG, "账号凭证已导入（sessionid ${sessionId.take(4)}****，长度 ${cookie.length}）")
        return true
    }

    /**
     * 会话凭证只有在服务端**明确下发了 device_id** 时才成立。
     * `device_token` 在部分固件上为空，此时用 device_id 本身作为签发凭据，
     * 但绝不把它伪造成 Cookie 发回服务端。
     */
    fun saveSession(deviceId: String, token: String, cookie: String): Boolean {
        if (deviceId.isBlank()) return false
        write(
            Kind.DEVICE_SESSION,
            Credential(
                kind = Kind.DEVICE_SESSION,
                subject = "${deviceId.take(4)}****",
                cookie = cookie,
                token = token.ifBlank { deviceId },
                savedAt = System.currentTimeMillis(),
            ),
        )
        return true
    }

    fun clearAccount() {
        prefs.edit().remove("account_cookie").remove("account_subject")
            .remove("account_at").remove("account_token").apply()
        Log.i(TAG, "账号凭证已清除")
    }

    /** 播放被服务端用空 200 拒绝时调用：这份会话已不可信，必须重新授权。 */
    fun invalidateSession() {
        prefs.edit().remove("session_cookie").remove("session_subject")
            .remove("session_at").remove("session_token").apply()
        Log.w(TAG, "设备会话凭证已失效，需重新授权")
    }

    fun clearAll() {
        clearAccount()
        invalidateSession()
    }

    private fun prefix(kind: Kind) = when (kind) {
        Kind.ACCOUNT -> "account"
        Kind.DEVICE_SESSION -> "session"
    }

    private fun read(kind: Kind, ttlMs: Long): Credential? {
        val p = prefix(kind)
        val c = Credential(
            kind = kind,
            subject = prefs.getString("${p}_subject", null).orEmpty(),
            cookie = prefs.getString("${p}_cookie", null).orEmpty(),
            token = prefs.getString("${p}_token", null).orEmpty(),
            savedAt = prefs.getLong("${p}_at", 0L),
        )
        return c.takeIf { it.fresh(ttlMs) }
    }

    private fun write(kind: Kind, c: Credential) {
        val p = prefix(kind)
        prefs.edit()
            .putString("${p}_subject", c.subject)
            .putString("${p}_cookie", c.cookie)
            .putString("${p}_token", c.token)
            .putLong("${p}_at", c.savedAt)
            .apply()
    }
}
