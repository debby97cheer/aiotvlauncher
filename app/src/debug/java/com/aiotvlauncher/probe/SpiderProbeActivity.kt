package com.aiotvlauncher.probe

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.spider.SpiderAutoLoad
import com.aiotvlauncher.data.spider.SpiderHub
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tvbox.TvBoxStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream

/**
 * spider 站点崩溃探针（**只存在于 debug 变体**，见 `src/debug/AndroidManifest.xml`）。
 *
 * ## 它解决什么问题
 *
 * 「点某个外部源就闪退」有一类崩溃是 Java 层抓不住的：`spider.jar` 在自己的构造器 /
 * 静态初始化里分配抽象基类时，ART 会先抛 `JNI DETECTED ERROR ... can't make objects
 * of type X`，紧接着 `SIGABRT`。`try/catch`、`UncaughtExceptionHandler`、甚至
 * `Thread.setDefaultUncaughtExceptionHandler` 全都拦不住——进程必然死。
 *
 * 因此「哪些源会崩」只能靠**让它死在一个可以死的进程里**来测。本 Activity 跑在
 * `:probe` 子进程，一次只探一个站点，崩溃只终止子进程，主界面不受影响；
 * 结果与崩溃现场都留在文件 / logcat 里。
 *
 * ## 协议
 *
 * `am start -n com.aiotvlauncher/com.aiotvlauncher.probe.SpiderProbeActivity --es mode probe --es key <站点key>`
 *
 * - `mode=reset`：清空结果文件
 * - `mode=list`：导出全部 jar 站点清单（`SITE\tkey\tname\tapi\tjar`）
 * - `mode=probe`：探测单个站点
 *
 * 每次探测先写 `START\t<key>` 并 **fsync**，再开始干活；正常结束写 `END\t<key>\t...`。
 * 于是「有 START 没有 END」就是崩溃的确切标记——不需要解析 tombstone 也能判定。
 */
class SpiderProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    /**
     * 连续下发两次探测（reset 后立刻 list）时，`am start` 有可能打在
     * 上一个正在 finish 的实例上 —— 那样 onCreate 不会重跑，命令被静默丢弃，
     * 表现就是「脚本说没拿到清单，手动跑一次却好好的」。这里接住它。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(extras: Intent?) {
        if (extras == null) {
            finish()
            return
        }
        val mode = extras.getStringExtra(EXTRA_MODE) ?: MODE_PROBE
        val key = extras.getStringExtra(EXTRA_KEY).orEmpty()
        if (mode == MODE_PROBE && key.isBlank()) {
            finish()
            return
        }
        Thread({
            try {
                when (mode) {
                    MODE_RESET -> out().writeText("")
                    MODE_LIST -> runBlocking { listSites() }
                    else -> runBlocking { probe(key) }
                }
            } catch (t: Throwable) {
                // 到这里说明是 Java 层异常，不是 abort；照实记下来
                append("FATAL\t$key\t${t.javaClass.simpleName}\t${clean(t.message)}")
            } finally {
                runOnUiThread { finish() }
            }
        }, "spider-probe").start()
    }

    // ───────────────────────────── 探测 ─────────────────────────────

    private suspend fun probe(key: String) {
        append("START\t$key")
        val ctx = applicationContext
        // SpiderLoader 的 app 引用是进程内静态的：子进程必须自己初始化一次，
        // 否则第一次 load() 直接返回「运行时未初始化」，看起来像 jar 下载失败。
        SpiderLoader.init(ctx)
        TvBoxStore.init(ctx)
        val cfg = TvBoxStore.config
        if (cfg == null) {
            append("END\t$key\tNO_CONFIG")
            return
        }
        val site = cfg.sites.firstOrNull { it.key == key }
        if (site == null) {
            append("END\t$key\tNO_SITE")
            return
        }

        // 只加载这个站点需要的那一个 jar：一次探测只付一份下载成本。
        // 站点没声明 jar（依赖订阅的全局 spider）时退回首选 jar。
        val own = SpiderHub.jarForSite(site)
        val first = if (own.isNotBlank()) own else SpiderHub.jarUrl()
        var loadNote = ""
        if (first.isNotBlank()) {
            val r = SpiderLoader.load(first)
            loadNote = r.fold({ "loaded" }, { "loadFail:" + clean(it.message) })
        }

        // 自己的 jar 里没有这个类 → 说明站点靠的是别的仓，退回全量合并加载
        if (SpiderHub.resolve(site) is SpiderHub.Resolution.Missing && own.isBlank()) {
            SpiderAutoLoad.run(ctx, "probe")
        }

        when (val res = SpiderHub.resolve(site)) {
            is SpiderHub.Resolution.Missing ->
                append("END\t$key\tMISSING\t${clean(res.short)}\t${clean(res.reason)}")

            is SpiderHub.Resolution.Ready -> {
                val provider = res.provider
                // ★ 崩溃点：catalogs() 内部才会 ensureInstance()（懒实例化），
                //   上游 jar 的构造器在这里执行，abort 也发生在这里。
                val t0 = SystemClock.elapsedRealtime()
                val cats = runCatching {
                    withTimeoutOrNull(CATALOG_TIMEOUT_MS) { provider.catalogs() }
                }.fold({ it }, { e -> throw e })

                if (cats == null) {
                    append("END\t$key\tTIMEOUT\tcatalogs>${CATALOG_TIMEOUT_MS}ms\t$loadNote")
                    return
                }
                // 「搜索」是约定目录，不能拿去拉列表
                val browse = cats.firstOrNull { it.type != "search" }
                var entries = -1
                var entryNote = ""
                if (browse != null) {
                    val list = runCatching {
                        withTimeoutOrNull(ENTRY_TIMEOUT_MS) { provider.entries(browse, 1, null) }
                    }.getOrNull()
                    entries = list?.size ?: -1
                    entryNote = list?.firstOrNull()?.title?.let { "first=" + clean(it) }.orEmpty()
                }
                val cost = SystemClock.elapsedRealtime() - t0
                append(
                    listOf(
                        "END", key,
                        if (entries > 0) "OK" else "EMPTY",
                        "class=${res.className}",
                        "cats=${cats.count { it.type != "search" }}",
                        "entries=$entries",
                        "ms=$cost",
                        entryNote,
                        loadNote,
                    ).filter { it.isNotBlank() }.joinToString("\t"),
                )
            }
        }
    }

    private suspend fun listSites() {
        TvBoxStore.init(applicationContext)
        val cfg = TvBoxStore.config ?: run {
            append("END\tlist\tNO_CONFIG")
            return
        }
        append("BEGIN\tlist")
        cfg.sites.filter { it.isJar }.forEach { s ->
            append(
                listOf(
                    "SITE", s.key, clean(s.name), clean(s.api),
                    SpiderHub.jarForSite(s).ifBlank { "-" },
                ).joinToString("\t"),
            )
        }
        append("END\tlist\t${cfg.sites.count { it.isJar }}")
    }

    // ───────────────────────────── IO ─────────────────────────────

    private fun out(): File = File(filesDir, RESULT_FILE)

    /**
     * 追加一行并**立刻 fsync**。
     *
     * 这一步不能省：后面要探测的那个源随时可能 abort 掉整个进程，
     * 只写进缓冲区（BufferedWriter / apply()）的话，「START」标记会跟着进程一起消失，
     * 崩溃就变成了「这一行压根没出现过」，判定直接失效。
     */
    private fun append(line: String) {
        FileOutputStream(out(), true).use { fos ->
            fos.write((line.trimEnd() + "\n").toByteArray())
            fos.flush()
            fos.fd.sync()
        }
    }

    private fun clean(v: String?): String =
        (v ?: "").replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(180)

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_KEY = "key"
        const val MODE_PROBE = "probe"
        const val MODE_LIST = "list"
        const val MODE_RESET = "reset"

        /** 结果文件名（主进程也能读，排查时直接 `adb shell run-as ... cat`）。 */
        const val RESULT_FILE = "spider_probe.txt"

        private const val CATALOG_TIMEOUT_MS = 30_000L
        private const val ENTRY_TIMEOUT_MS = 10_000L
    }
}
