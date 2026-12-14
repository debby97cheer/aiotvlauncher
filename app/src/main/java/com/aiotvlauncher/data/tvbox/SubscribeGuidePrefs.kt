package com.aiotvlauncher.data.tvbox

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 「还没有订阅源」引导提示的呈现方式。
 *
 * 用户可选两种：内嵌在 hero 与海报轨之间（默认，不遮挡任何内容），
 * 或者首次进入影视页时弹一次独立窗口。选择持久化，重启后保持。
 */
object SubscribeGuidePrefs {

    enum class Mode { INLINE, DIALOG }

    private const val PREF = "nexttv_guide"
    private const val KEY_MODE = "subscribe_guide_mode"

    var mode by mutableStateOf(Mode.INLINE)
        private set

    private var prefs: android.content.SharedPreferences? = null

    /** 幂等，可在 Composable 的 LaunchedEffect 里反复调。 */
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        prefs = p
        mode = runCatching {
            Mode.valueOf(p.getString(KEY_MODE, Mode.INLINE.name) ?: Mode.INLINE.name)
        }.getOrDefault(Mode.INLINE)
    }

    fun choose(next: Mode) {
        mode = next
        prefs?.edit()?.putString(KEY_MODE, next.name)?.apply()
    }
}
