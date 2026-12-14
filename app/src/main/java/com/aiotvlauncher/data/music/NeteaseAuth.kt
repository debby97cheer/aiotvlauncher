package com.aiotvlauncher.data.music

import android.content.Context
import android.util.Base64
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 网易云账号凭证（扫码登录后写入，只存本机）。
 *
 * weapi 请求必须带 `os=pc; appver=...`，否则即使有 MUSIC_U 也常被当成游客，
 * 只给 128k 或试听片段。所以 [cookieHeader] 无条件带这两项。
 */
object NeteaseStore {
    private const val PREF = "nexttv_netease"
    private const val TAG = "NeteaseStore"
    private var app: Context? = null

    var musicU by mutableStateOf("")
        private set
    var csrf by mutableStateOf("")
        private set
    var userId by mutableStateOf(0L)
        private set
    var nickname by mutableStateOf("")
        private set
    var vipType by mutableStateOf(0)
        private set

    val isLoggedIn: Boolean get() = musicU.isNotBlank()

    fun init(context: Context) {
        app = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        musicU = p.getString("music_u", "").orEmpty()
        csrf = p.getString("csrf", "").orEmpty()
        userId = p.getLong("user_id", 0L)
        nickname = p.getString("nickname", "").orEmpty()
        vipType = p.getInt("vip_type", 0)
    }

    /** 803 那次响应的 Set-Cookie 里只需要这两个字段。 */
    fun applyLogin(u: String, token: String) {
        musicU = u.trim()
        csrf = token.trim()
        persist()
    }

    fun updateProfile(id: Long, name: String, vip: Int) {
        userId = id
        nickname = name
        vipType = vip
        persist()
    }

    fun logout() {
        musicU = ""
        csrf = ""
        userId = 0L
        nickname = ""
        vipType = 0
        persist()
    }

    fun cookieHeader(): String = buildString {
        append("os=pc; appver=2.10.13")
        if (musicU.isNotBlank()) append("; MUSIC_U=").append(musicU)
        if (csrf.isNotBlank()) append("; __csrf=").append(csrf)
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString("music_u", musicU)
                .putString("csrf", csrf)
                .putLong("user_id", userId)
                .putString("nickname", nickname)
                .putInt("vip_type", vipType)
                .apply()
        }.onFailure { Log.w(TAG, "保存网易云凭证失败：${it.message}") }
    }
}

/**
 * 网易云 Web 扫码登录 + 红心歌单同步。
 *
 * ## 为什么能"直连"
 * 内置「网易云直连」源原本只调 `/api/` 公开接口（搜索 / 歌单 / 外链），
 * 拿不到账号态。这里补上官方 Web 的 **weapi** 协议：
 * - 请求体 JSON 用固定 presetKey 做一次 AES-128-CBC，再用随机 16 位密钥做第二次；
 * - 随机密钥倒序后用公开 RSA 公钥（`e=010001` + 公开 modulus）无填充加密成 encSecKey；
 * - POST 到 `/weapi/...`，Cookie 带 `os=pc; appver=2.10.13`。
 *
 * 常量来自公开的开源实现，不需要逆向、不需要第三方服务。
 *
 * 扫码流程（2026-11-06 实测可用）：
 * ```
 * /weapi/login/qrcode/unikey            → unikey
 * 二维码内容 https://music.163.com/login?codekey=<unikey>
 * /weapi/login/qrcode/client/login      → 801 等待 / 802 待确认 / 803 成功 / 800 过期
 * ```
 * 803 的 Set-Cookie 里只取 `MUSIC_U` 和 `__csrf`。
 *
 * 登录后同步「我喜欢的音乐」：`/weapi/user/playlist` 取第一个歌单，
 * `/weapi/v1/playlist/detail` 取曲目；播放地址用 `/weapi/song/enhance/player/url/v1`
 * 按歌曲现取（约 20 分钟过期，不能缓存）。
 */
object NeteaseAuth {

    private const val TAG = "NeteaseAuth"
    private const val BASE = "https://music.163.com"
    private const val PRESET_KEY = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val PUB_KEY = "010001"
    private const val MODULUS =
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val SECRET_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    sealed interface PollState {
        data object Waiting : PollState
        data class Scanned(val nickname: String?) : PollState
        data object Expired : PollState
        data class Failed(val message: String) : PollState
        data class Success(val musicU: String, val csrf: String) : PollState
    }

    data class QrSession(val key: String, val url: String)
    data class Account(val userId: Long, val nickname: String, val vipType: Int)

    // ───────────────────── 加密 ─────────────────────

    private fun aes(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(IV.toByteArray(Charsets.UTF_8)),
        )
        return Base64.encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    /** JSON → (params, encSecKey)。RSA 用 BigInteger 直接算，等价于 RSA/NoPadding。 */
    private fun encrypt(json: String): Pair<String, String> {
        val secret = buildString { repeat(16) { append(SECRET_CHARS.random()) } }
        val params = aes(aes(json, PRESET_KEY), secret)
        val m = BigInteger(1, secret.reversed().toByteArray(Charsets.US_ASCII))
        val enc = m.modPow(BigInteger(PUB_KEY, 16), BigInteger(MODULUS, 16))
            .toString(16).padStart(256, '0')
        return params to enc
    }

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://music.163.com",
        "Origin" to "https://music.163.com",
        "Cookie" to NeteaseStore.cookieHeader(),
        "Accept" to "application/json, text/plain, */*",
    )

    private suspend fun post(path: String, params: Map<String, Any>): Http.TextResponse {
        val token = NeteaseStore.csrf
        val body = JSONObject(params.toMutableMap().apply { put("csrf_token", token) }).toString()
        val (p, k) = encrypt(body)
        return Http.postForm(
            "$BASE$path?csrf_token=$token",
            form = mapOf("params" to p, "encSecKey" to k),
            headers = headers(),
            timeoutMs = 12_000,
        )
    }

    private fun cookieValue(resp: Http.TextResponse, name: String): String {
        val lines = resp.headers["Set-Cookie"].orEmpty() + resp.headers["set-cookie"].orEmpty()
        return lines.firstNotNullOfOrNull { line ->
            val first = line.substringBefore(';').trim()
            if (first.substringBefore('=').trim() == name) first.substringAfter('=').trim() else null
        }.orEmpty()
    }

    // ───────────────────── 扫码登录 ─────────────────────

    suspend fun requestQr(): QrSession {
        val resp = post("/weapi/login/qrcode/unikey", mapOf("type" to 1))
        val root = runCatching { JSONObject(resp.body) }
            .getOrElse { error("申请二维码失败：返回不是 JSON") }
        if (root.optInt("code", -1) != 200) {
            error("申请二维码失败：${root.optInt("code", -1)} ${root.optString("message")}")
        }
        val key = root.optString("unikey").ifBlank { error("二维码响应缺少 unikey") }
        Log.i(TAG, "qrcode unikey=$key")
        return QrSession(key, "https://music.163.com/login?codekey=$key")
    }

    suspend fun poll(key: String): PollState {
        val resp = runCatching {
            post("/weapi/login/qrcode/client/login", mapOf("key" to key, "type" to 1))
        }.getOrElse { return PollState.Failed("轮询网络失败：${it.message ?: "无响应"}") }
        val root = runCatching { JSONObject(resp.body) }
            .getOrElse { return PollState.Failed("轮询返回不是 JSON") }
        val code = root.optInt("code", -1)
        Log.d(TAG, "poll code=$code msg=${root.optString("message")}")
        return when (code) {
            801 -> PollState.Waiting
            802 -> PollState.Scanned(root.optString("nickname").ifBlank { null })
            800 -> PollState.Expired
            803 -> {
                val u = cookieValue(resp, "MUSIC_U")
                val c = cookieValue(resp, "__csrf")
                if (u.isBlank()) PollState.Failed("登录已确认但没拿到 MUSIC_U，请重新扫码")
                else PollState.Success(u, c)
            }
            else -> PollState.Failed("登录接口返回 $code：${root.optString("message")}")
        }
    }

    /** 登录成功后写凭证并拉一次账号资料。 */
    suspend fun finishLogin(state: PollState.Success): Result<Account> = runCatching {
        NeteaseStore.applyLogin(state.musicU, state.csrf)
        account()
    }

    /** `/weapi/w/nuser/account/get`：profile 为空说明凭证已失效。 */
    suspend fun account(): Account {
        if (!NeteaseStore.isLoggedIn) error("未登录")
        val resp = post("/weapi/w/nuser/account/get", emptyMap())
        val root = JSONObject(resp.body)
        val profile = root.optJSONObject("profile") ?: error("登录态已失效，请重新扫码")
        val a = Account(
            userId = profile.optLong("userId"),
            nickname = profile.optString("nickname"),
            vipType = root.optJSONObject("account")?.optInt("vipType") ?: 0,
        )
        NeteaseStore.updateProfile(a.userId, a.nickname, a.vipType)
        return a
    }

    // ───────────────────── 红心歌单 ─────────────────────

    /** 「我喜欢的音乐」歌单 id：用户歌单列表里第一个就是。 */
    suspend fun likedPlaylistId(): Long {
        if (!NeteaseStore.isLoggedIn) error("请先扫码登录网易云")
        val uid = NeteaseStore.userId.takeIf { it > 0 }
            ?: runCatching { account().userId }.getOrElse { error("账号资料读取失败") }
        val resp = post("/weapi/user/playlist", mapOf("uid" to uid, "limit" to 1, "offset" to 0))
        val root = JSONObject(resp.body)
        val arr = root.optJSONArray("playlist") ?: error("歌单列表为空（登录态可能已失效）")
        return arr.optJSONObject(0)?.optLong("id")?.takeIf { it > 0 }
            ?: error("没找到「我喜欢的音乐」歌单")
    }

    /** 红心歌单曲目。返回的是本项目的统一 MusicTrack，可直接交给播放器队列。 */
    suspend fun likedTracks(limit: Int = 200): List<MusicTrack> {
        val id = likedPlaylistId()
        val resp = post(
            "/weapi/v1/playlist/detail",
            mapOf("id" to id, "n" to limit, "s" to 0),
        )
        val root = JSONObject(resp.body)
        val tracks = root.optJSONObject("playlist")?.optJSONArray("tracks")
            ?: root.optJSONObject("result")?.optJSONArray("tracks")
            ?: return emptyList()
        val sourceKey = MusicSourceStore.active.key
        return (0 until tracks.length()).mapNotNull { i -> parseTrack(tracks.optJSONObject(i), sourceKey) }
    }

    private fun parseTrack(o: JSONObject?, sourceKey: String): MusicTrack? {
        o ?: return null
        val id = o.optLong("id").takeIf { it > 0 } ?: return null
        val artists = when (val a = o.opt("ar") ?: o.opt("artists")) {
            is JSONArray -> (0 until a.length()).mapNotNull {
                a.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() }
            }.joinToString("/").ifBlank { null }
            else -> null
        }
        val al = o.optJSONObject("al") ?: o.optJSONObject("album")
        return MusicTrack(
            id = id.toString(),
            title = o.optString("name").ifBlank { return null },
            artist = artists,
            album = al?.optString("name")?.ifBlank { null },
            durationMs = o.optLong("dt").takeIf { it > 0 },
            cover = al?.optString("picUrl")?.takeIf { it.startsWith("http") },
            sourceKey = sourceKey,
        )
    }

    /** 登录态取流（可拿更高音质）；失败时调用方回退到公开外链。 */
    suspend fun songUrl(id: String): String? = runCatching {
        if (!NeteaseStore.isLoggedIn) return null
        val resp = post(
            "/weapi/song/enhance/player/url/v1",
            mapOf("ids" to "[$id]", "level" to "exhigh", "encodeType" to "aac"),
        )
        val root = JSONObject(resp.body)
        val arr = root.optJSONArray("data") ?: return null
        arr.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
    }.onFailure { Log.w(TAG, "登录态取流失败：${it.message}") }.getOrNull()
}
