package com.aiotvlauncher.data.acfun

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A站本地状态：登录 cookie、访客 token、扫码挂起态、界面偏好。 */
object AcFunSettings {

    private const val PREF = "nexttv_acfun"
    private const val K_COOKIE = "cookie"
    private const val K_UID = "uid"
    private const val K_UNAME = "uname"
    private const val K_FACE = "face"
    private const val K_VST = "visitor_st"
    private const val K_VSEC = "visitor_security"
    private const val K_VUID = "visitor_uid"
    private const val K_QR_TOKEN = "qr_token"
    private const val K_QR_SIG = "qr_signature"
    private const val K_QR_AT = "qr_at"
    private const val K_DM_ON = "danmaku_on"
    private const val K_DM_SIZE = "danmaku_size"
    private const val K_DM_OPACITY = "danmaku_opacity"
    private const val K_DM_LANES = "danmaku_lanes"
    private const val K_DM_SPEED = "danmaku_speed_ms"
    private const val K_DM_AREA = "danmaku_area"
    private const val K_DM_BLOCK_COLOR = "danmaku_block_color"
    private const val K_GRID = "grid_columns"
    private const val K_REGION = "default_region"

    var authCookie by mutableStateOf("")
        private set
    var uid by mutableStateOf("")
        private set
    var uname by mutableStateOf("")
        private set
    var face by mutableStateOf("")
        private set
    var visitorSt by mutableStateOf("")
        private set
    var visitorSecurity by mutableStateOf("")
        private set
    var visitorUid by mutableStateOf("")
        private set
    var qrToken by mutableStateOf("")
        private set
    var qrSignature by mutableStateOf("")
        private set
    var qrAt by mutableStateOf(0L)
        private set

    var danmakuEnabled by mutableStateOf(true)
        private set
    var danmakuSize by mutableStateOf(25)
        private set
    var danmakuOpacity by mutableStateOf(0.9f)
        private set
    var danmakuLanes by mutableStateOf(8)
        private set
    var danmakuSpeedMs by mutableStateOf(8000)
        private set
    var danmakuArea by mutableStateOf(0.75f)
        private set
    var danmakuBlockColorful by mutableStateOf(false)
        private set
    var gridColumns by mutableStateOf(3)
        private set
    var defaultRegion by mutableStateOf(0)
        private set

    val isLoggedIn: Boolean get() = authCookie.isNotBlank() && uid.isNotBlank()

    private var app: Context? = null

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val p = prefs()
        authCookie = p.getString(K_COOKIE, "").orEmpty()
        uid = p.getString(K_UID, "").orEmpty()
        uname = p.getString(K_UNAME, "").orEmpty()
        face = p.getString(K_FACE, "").orEmpty()
        visitorSt = p.getString(K_VST, "").orEmpty()
        visitorSecurity = p.getString(K_VSEC, "").orEmpty()
        visitorUid = p.getString(K_VUID, "").orEmpty()
        qrToken = p.getString(K_QR_TOKEN, "").orEmpty()
        qrSignature = p.getString(K_QR_SIG, "").orEmpty()
        qrAt = p.getLong(K_QR_AT, 0L)
        danmakuEnabled = p.getBoolean(K_DM_ON, true)
        danmakuSize = p.getInt(K_DM_SIZE, 25).coerceIn(16, 40)
        danmakuOpacity = p.getFloat(K_DM_OPACITY, 0.9f).coerceIn(0.35f, 1f)
        danmakuLanes = p.getInt(K_DM_LANES, 8).coerceIn(4, 12)
        danmakuSpeedMs = p.getInt(K_DM_SPEED, 8000).coerceIn(4000, 16000)
        danmakuArea = p.getFloat(K_DM_AREA, 0.75f).coerceIn(0.25f, 1f)
        danmakuBlockColorful = p.getBoolean(K_DM_BLOCK_COLOR, false)
        gridColumns = p.getInt(K_GRID, 3).coerceIn(2, 5)
        defaultRegion = p.getInt(K_REGION, 0)
    }

    private fun prefs() = app!!.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun applyLogin(cookie: String, userId: String, name: String = "", avatar: String = "") {
        authCookie = cookie.trim()
        uid = userId.trim()
        uname = name
        face = avatar
        prefs().edit()
            .putString(K_COOKIE, authCookie)
            .putString(K_UID, uid)
            .putString(K_UNAME, uname)
            .putString(K_FACE, face)
            .apply()
        clearQr()
    }

    fun logout() {
        authCookie = ""
        uid = ""
        uname = ""
        face = ""
        prefs().edit()
            .remove(K_COOKIE).remove(K_UID).remove(K_UNAME).remove(K_FACE)
            .apply()
    }

    fun setVisitor(st: String, security: String, userId: String) {
        visitorSt = st
        visitorSecurity = security
        visitorUid = userId
        prefs().edit()
            .putString(K_VST, st).putString(K_VSEC, security).putString(K_VUID, userId)
            .apply()
    }

    fun saveQr(token: String, signature: String) {
        qrToken = token
        qrSignature = signature
        qrAt = System.currentTimeMillis()
        prefs().edit()
            .putString(K_QR_TOKEN, token).putString(K_QR_SIG, signature)
            .putLong(K_QR_AT, qrAt).apply()
    }

    fun updateQrSignature(signature: String) {
        qrSignature = signature
        prefs().edit().putString(K_QR_SIG, signature).apply()
    }

    fun clearQr() {
        qrToken = ""
        qrSignature = ""
        qrAt = 0L
        prefs().edit()
            .remove(K_QR_TOKEN).remove(K_QR_SIG).remove(K_QR_AT).apply()
    }

    fun setDanmaku(on: Boolean) {
        danmakuEnabled = on
        prefs().edit().putBoolean(K_DM_ON, on).apply()
    }

    fun changeDanmakuSize(size: Int) {
        danmakuSize = size.coerceIn(16, 40)
        prefs().edit().putInt(K_DM_SIZE, danmakuSize).apply()
    }

    fun changeDanmakuOpacity(v: Float) {
        danmakuOpacity = v.coerceIn(0.35f, 1f)
        prefs().edit().putFloat(K_DM_OPACITY, danmakuOpacity).apply()
    }

    fun changeDanmakuLanes(v: Int) {
        danmakuLanes = v.coerceIn(4, 12)
        prefs().edit().putInt(K_DM_LANES, danmakuLanes).apply()
    }

    fun changeDanmakuSpeed(v: Int) {
        danmakuSpeedMs = v.coerceIn(4000, 16000)
        prefs().edit().putInt(K_DM_SPEED, danmakuSpeedMs).apply()
    }

    fun changeDanmakuArea(v: Float) {
        danmakuArea = v.coerceIn(0.25f, 1f)
        prefs().edit().putFloat(K_DM_AREA, danmakuArea).apply()
    }

    fun changeDanmakuBlockColorful(v: Boolean) {
        danmakuBlockColorful = v
        prefs().edit().putBoolean(K_DM_BLOCK_COLOR, v).apply()
    }

    fun toDanmakuConfig() = com.aiotvlauncher.feature.player.DanmakuConfig(
        lanes = danmakuLanes,
        maxOnScreen = danmakuLanes * 5,
        durationMs = danmakuSpeedMs.toFloat(),
        laneGapMs = (danmakuSpeedMs / 3).toLong().coerceAtLeast(1200L),
        fontScale = (danmakuSize / 25f).coerceIn(0.55f, 1.35f),
        opacity = danmakuOpacity,
        area = danmakuArea,
        showTop = true,
        showBottom = true,
        blockColorful = danmakuBlockColorful,
    )

    fun changeGridColumns(n: Int) {
        gridColumns = n.coerceIn(2, 5)
        prefs().edit().putInt(K_GRID, gridColumns).apply()
    }

    fun changeDefaultRegion(id: Int) {
        defaultRegion = id
        prefs().edit().putInt(K_REGION, id).apply()
    }
}

/** 全局搜索点中 A站结果后，切到 A站 Tab 并直开这条稿件详情。 */
object AcFunSearchHub {
    var pending by mutableStateOf<AcFunVideo?>(null)
        private set

    fun open(video: AcFunVideo) {
        pending = video
    }

    fun consume(): AcFunVideo? {
        val v = pending
        pending = null
        return v
    }
}
