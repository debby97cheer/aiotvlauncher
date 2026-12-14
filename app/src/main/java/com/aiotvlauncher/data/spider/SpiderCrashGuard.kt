package com.aiotvlauncher.data.spider

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * spider 源的崩溃隔离。
 *
 * ## 为什么需要它
 *
 * `spider.jar` 是一个第三方 dex，它能做的事远超我们给它的 API 边界：
 * 在自己的构造器 / 静态初始化里分配一个抽象基类的实例，ART 会先抛
 * `JNI DETECTED ERROR ... can't make objects of type X`，再 `SIGABRT`。
 * 这条路径 **Java 层完全拦不住**：`try/catch` 不执行，`finally` 不执行，
 * `UncaughtExceptionHandler` 也不会被调用 —— 进程直接被内核杀掉。
 *
 * 所以「记一笔崩溃日志」在崩溃发生的那一刻是做不完的。这里换成
 * **崩溃前预写**（写前标记）：
 *
 * 1. 调某个源之前先同步落盘 `pending = <站点>|<类>|<时间>`；
 * 2. 调用正常返回就清掉 pending；
 * 3. 下一次进程启动时如果还看到 pending，说明上一次就是死在这个源上 ——
 *    把它写进禁用集合，之后不再尝试。
 *
 * 这就是 Android 系统「安全模式」的同一套思路：不依赖崩溃时的写入能力，
 * 只依赖「上次没干完」这个事实。代价是极少数情况下（进程在调用期间被
 * 系统 OOM 杀掉）会误判一次，因此禁用必须**可恢复**，见 [enableAll]。
 */
object SpiderCrashGuard {

    private const val TAG = "SpiderCrashGuard"
    private const val PREF = "nexttv_spider_guard"
    private const val K_PENDING = "pending"
    private const val K_DISABLED = "disabled"
    private const val SEP = "|"

    /** pending 超过这么久没被处理，视为过期（用户只是很久没打开 App）。 */
    private const val PENDING_TTL_MS = 6 * 60 * 60 * 1000L

    @Volatile
    private var app: Context? = null

    /** 内存镜像：resolve() 在列表里被调用上百次，不能每次都解 prefs。 */
    private val disabled = LinkedHashSet<String>()

    /** 本次启动时因「上次崩在这里」被停用的源，供设置页提示。 */
    @Volatile
    var justTripped: String? = null
        private set

    /**
     * 变更计数：给 Compose 读的。
     *
     * 禁用集合本身是普通 HashSet（要在非 UI 线程安全地读写），
     * UI 侧 `remember(SpiderCrashGuard.revision)` 就能在恢复/新增时刷新，
     * 不必把整个 data 层改成 State。
     */
    var revision by mutableIntStateOf(0)
        private set

    /** 当前被禁用的条目（`站点key|类名` 或旧的纯站点 key）。 */
    val disabledKeys: List<String>
        get() = synchronized(disabled) { disabled.toList() }

    fun init(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

        synchronized(disabled) {
            disabled.clear()
            p.getStringSet(K_DISABLED, emptySet())?.let { disabled.addAll(it) }
        }

        val pending = p.getString(K_PENDING, null)
        if (pending.isNullOrBlank()) return

        // 无论是否采纳，pending 都必须清掉：留着会让下次启动重复判定同一个源
        p.edit().remove(K_PENDING).commit()

        val parts = pending.split(SEP)
        if (parts.size < 3) return
        val key = parts[0]
        val cls = parts[1]
        val at = parts[2].toLongOrNull() ?: 0L
        if (key.isBlank()) return
        if (at > 0 && System.currentTimeMillis() - at > PENDING_TTL_MS) {
            Log.i(TAG, "pending 已过期（$key @ $at），不据此禁用")
            return
        }

        val entry = "$key$SEP$cls"
        synchronized(disabled) { disabled.add(entry) }
        persist()
        justTripped = entry
        Log.w(TAG, "检测到上次崩溃源：$entry —— 已禁用，可在「源设置」恢复")
    }

    /**
     * 调用某个源之前落盘。
     *
     * 必须 `commit()` 而不是 `apply()`：apply 是异步写，进程被 SIGABRT 干掉时
     * 写盘任务可能还没跑，标记就丢了，整个机制失效。
     */
    fun markPending(siteKey: String, className: String) {
        val ctx = app ?: return
        val value = "$siteKey$SEP$className$SEP${System.currentTimeMillis()}"
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(K_PENDING, value).commit()
        }
    }

    fun clearPending() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().remove(K_PENDING).commit()
        }
    }

    /** 这个源是否被禁用（站点 key 优先，类名是第二维度）。 */
    fun isDisabled(siteKey: String, className: String): Boolean {
        if (siteKey.isBlank()) return false
        synchronized(disabled) {
            if (disabled.contains(siteKey)) return true
            if (className.isNotBlank() && disabled.contains("$siteKey$SEP$className")) return true
            // 类名对不上时，退一步按站点 key 判断（同一个站换了实现类也仍然是"这个站有问题"）
            return disabled.any { it.substringBefore(SEP) == siteKey }
        }
    }

    /** 手动恢复单个源。 */
    fun enable(siteKey: String) {
        synchronized(disabled) {
            disabled.removeAll { it.substringBefore(SEP) == siteKey }
        }
        persist()
    }

    /** 恢复全部被禁用的源（设置页的「全部恢复」）。 */
    fun enableAll() {
        synchronized(disabled) { disabled.clear() }
        persist()
        justTripped = null
    }

    private fun persist() {
        revision++
        val ctx = app ?: return
        val snapshot = synchronized(disabled) { disabled.toSet() }
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putStringSet(K_DISABLED, snapshot).apply()
        }
    }
}
