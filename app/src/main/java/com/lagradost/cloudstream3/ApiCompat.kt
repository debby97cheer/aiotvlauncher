package com.lagradost.cloudstream3

import android.app.Activity
import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.utils.AtomicList
import com.lagradost.cloudstream3.utils.AtomicMutableList

/**
 * `APIHolder`：扩展用它做三件小事 —— 拿全局 provider 列表、跑 `capitalize`、
 * 取时间戳。它不是"装饰"，不少站点的时间解析会调 `APIHolder.unixTime`。
 *
 * 描述符全部是 **object 的实例方法**（`APIHolder.INSTANCE` + invoke-virtual）。
 */
object APIHolder {
    private val apis = AtomicList<Any?>()
    private val providers = AtomicMutableList<Any?>()

    fun getApis(): AtomicList<Any?> = apis

    fun getAllProviders(): AtomicMutableList<Any?> = providers

    fun capitalize(str: String): String =
        if (str.isEmpty()) str else str[0].uppercaseChar() + str.substring(1)

    fun getUnixTime(): Long = System.currentTimeMillis() / 1000L

    fun getUnixTimeMS(): Long = System.currentTimeMillis()

    /** 上游会弹 WebView 解验证码；我们没有那个界面，返回 null 表示"拿不到"。 */
    suspend fun getCaptchaToken(
        url: String,
        siteKey: String,
        redirectUri: String? = null,
    ): String? = null

    /**
     * 取"当前条目在某个追踪站上的对应记录"。
     *
     * 描述符：`getTracker(List, Set, Integer, boolean, Continuation)Object`
     * —— 少它的话，动漫站扩展在 `load()` 里一调就 `NoSuchMethodError`，
     * 而扩展自己 catch 掉之后表现为"详情页一直转圈 / 只有标题"。
     * 我们没有登录态与追踪库，返回 null 表示"查不到"，扩展会走无追踪分支。
     */
    suspend fun getTracker(
        types: List<TrackerType>?,
        services: Set<SyncIdName>? = null,
        pos: Int? = null,
        skipCache: Boolean = false,
    ): Tracker? = null
}

/**
 * `CloudStreamApp.Context` 的替身：扩展用它读全局 context / 存 key。
 * 描述符是 `CloudStreamApp$Companion.getContext()`（class + companion）。
 */
class CloudStreamApp {
    companion object {
        private val store = HashMap<String, Any?>()

        @Volatile
        private var appContext: Context? = null

        fun getContext(): Context? = appContext

        fun setContext(context: Context?) {
            appContext = context
        }

        fun setKey(key: String, value: Any?) {
            store[key] = value
        }

        fun setKey(key: String, secondKey: String, value: Any?) {
            store["$key/$secondKey"] = value
        }

        fun getKey(key: String): Any? = store[key]

        fun getKey(key: String, secondKey: String): Any? = store["$key/$secondKey"]
    }
}

/**
 * `CommonActivity`：扩展弹 toast 用。
 * `showToast$default` 的签名是 `(CommonActivity, String, Integer, int, Object)`，
 * 所以 `duration` 必须是 `Integer`（可空 Int）并且有默认值。
 */
open class CommonActivity {
    open val activity: Activity? get() = null

    companion object {
        /** 扩展里有 `CommonActivity.INSTANCE.showToast(...)` 的写法（静态字段）。 */
        @JvmField val INSTANCE = CommonActivity()
    }

    /** `CommonActivity.showToast$default(CommonActivity, String, Integer, …)` 对应这个。 */
    fun showToast(text: String?, duration: Int? = null) {
        toast(activity ?: CloudStreamApp.getContext(), text, duration)
    }

    /** 另一个重载：`showToast(Activity, String, Integer)`。 */
    fun showToast(activity: Activity?, text: String?, duration: Int? = null) {
        toast(activity, text, duration)
    }

    private fun toast(ctx: Context?, text: String?, duration: Int?) {
        val real = ctx ?: return
        if (text.isNullOrBlank()) return
        runCatching { Toast.makeText(real, text, duration ?: Toast.LENGTH_SHORT).show() }
    }
}
