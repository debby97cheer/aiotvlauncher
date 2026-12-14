package com.aiotvlauncher.data.diag

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 真机实测用的「一键导出日志」。
 *
 * ## 为什么是这种形态
 * 现场的人（朋友、测试同学）装好 APK 之后，没法连 adb，也不该被要求去翻文件系统。
 * 所以导出必须满足三条：
 *  1. **一键**：设置里点一下就有文件；
 *  2. **自带环境**：只把日志发回来，我看不到机器；机型/系统/ABI/版本必须写在文件里；
 *  3. **能直接发**：导出后调系统分享（微信/QQ/邮件都行），不用教人找路径。
 *
 * ## 数据来源（三段，缺一段也能用）
 *  - 运行环境快照：Build / 屏幕 / 网络 / 存储 / 内存 / 版本，全部现读；
 *  - 关键事件：[DiagLog] 的环形缓冲（logcat 被裁的机器上只剩这一份）；
 *  - 本进程 logcat：`logcat -d --pid=<自己>`，读不到时降级并注明原因；
 *  - 崩溃记录：[CrashGuard] 落盘的最近两份堆栈。
 *
 * ## 体积
 *  logcat 最多截 [LOGCAT_LIMIT] 字节（保留**尾部**，最近的才有用），
 *  崩溃只带最近两份各 4000 字。单份报告通常 200 KB ~ 1.5 MB，
 *  导出目录只留最近 [KEEP] 份，其余自动删除。
 *
 * ## 隐私
 *  见 [redact]：URL 只保留域名、长 token 打码、IPv4 掩掉末段、邮箱打码、
 *  应用私有路径替换成 `<app>`。域名默认保留（不然没法判断是哪个站点的问题），
 *  可以在设置页关掉（严格模式）。
 */
object LogExporter {

    private const val DIR = "logs"
    private const val LOGCAT_LIMIT = 2 * 1024 * 1024
    private const val CRASH_TAIL = 4000
    private const val KEEP = 5

    data class Report(
        val file: File,
        val totalBytes: Long,
        val logcatLines: Int,
        /** logcat 是否因为体积被截断（只留了尾部）。 */
        val truncated: Boolean,
        /** logcat 是否读取失败（电视固件常见），失败时靠 DiagLog 兜底。 */
        val logcatUnavailable: Boolean,
    )

    /** 导出目录（外部私有目录，卸载即清；文件管理器 / 分享都能拿到）。 */
    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, DIR).apply { mkdirs() }

    fun latest(context: Context): File? =
        dir(context).listFiles { f -> f.name.startsWith("diag-") }?.maxByOrNull { it.name }

    fun clearAll(context: Context) {
        runCatching { dir(context).listFiles()?.forEach { it.delete() } }
        runCatching { CrashGuard.clear(context) }
        DiagLog.clear()
    }

    suspend fun export(context: Context, keepHost: Boolean): Report = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val started = System.currentTimeMillis()
        DiagLog.event("diag", "开始导出日志（含域名=$keepHost）")

        val logcat = dumpLogcat()          // Triple(text, lines, truncated)
        val crash = readCrashes(app)
        val events = DiagLog.snapshot()

        val body = buildString {
            appendLine("=== NextTV 诊断日志 ===")
            appendLine("导出时间：${stamp("yyyy-MM-dd HH:mm:ss")}")
            appendLine("说明：本文件用于跨机器对比排查，已对 URL 参数、长 token、IP 末段、邮箱做脱敏。")
            appendLine()

            appendLine("── [1] 运行环境 ─────────────────────────────")
            appendLine(environment(app, keepHost))
            appendLine()

            appendLine("── [2] 关键事件（AppLog，${events.size} 条）────────")
            if (events.isEmpty()) appendLine("（无。若 logcat 也不可用，说明这台机器没有留下任何现场）")
            else collapseRepeats(events).forEach { appendLine(it) }
            appendLine()

            appendLine("── [3] 崩溃记录 ─────────────────────────────")
            appendLine(crash)
            appendLine()

            appendLine("── [4] 本进程 logcat（${logcat.second} 行）──────")
            if (logcat.third) {
                appendLine("（超过 ${LOGCAT_LIMIT / 1024} KB，仅保留最后部分）")
            }
            appendLine(logcat.first)
        }

        val safeText = redact(body, keepHost)
        val ver = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrDefault("unknown")
        val model = "${Build.MANUFACTURER}-${Build.MODEL}".replace(Regex("[^A-Za-z0-9._-]"), "_")
        val name = "diag-v$ver-${model}-${stamp("yyyyMMdd-HHmmss")}.txt"
        val file = File(dir(app), name)
        file.writeText(safeText)

        // 体积控制：只留最近 KEEP 份
        runCatching {
            dir(app).listFiles { f -> f.name.startsWith("diag-") }
                ?.sortedByDescending { it.name }
                ?.drop(KEEP)
                ?.forEach { it.delete() }
        }

        DiagLog.event(
            "diag",
            "导出完成 ${file.name} 共 ${safeText.length / 1024} KB，" +
                "logcat=${if (logcat.second > 0) "${logcat.second} 行" else "不可用"}，" +
                "耗时 ${System.currentTimeMillis() - started}ms",
        )
        Report(
            file = file,
            totalBytes = file.length(),
            logcatLines = logcat.second,
            truncated = logcat.third,
            logcatUnavailable = logcat.second == 0,
        )
    }

    /**
     * 折叠**连续重复**的事件：同一条消息被反复打（心跳、路由追踪、重试）时，
     * 保留一条并标注次数，既不丢信息也不刷屏。时间戳不同也算同一条，
     * 所以比较时去掉前两段（日期 + 时刻）。
     */
    private fun collapseRepeats(events: List<String>): List<String> {
        val out = ArrayList<String>(events.size)
        var lastKey: String? = null
        var lastLine = ""
        var count = 0
        fun flush() {
            if (lastKey == null) return
            out += if (count > 1) "$lastLine  （连续重复 ×$count）" else lastLine
        }
        for (line in events) {
            val key = runCatching { line.substringAfter(' ').substringAfter(' ') }
                .getOrDefault(line)
            if (key == lastKey) {
                count++
                lastLine = line
            } else {
                flush()
                lastKey = key
                lastLine = line
                count = 1
            }
        }
        flush()
        return out
    }

    /** 系统分享（微信 / QQ / 邮件 / 蓝牙都行）。 */
    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "NextTV 诊断日志：${file.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // ───────────────────────── 环境快照 ─────────────────────────

    private fun environment(app: Context, keepHost: Boolean): String = buildString {
        runCatching {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
            else pi.versionCode.toLong()
            appendLine("应用：aiotv 桌面 ${pi.versionName}（versionCode $code）")
            appendLine("包名：${app.packageName}")
        }
        // SECURITY_PATCH 是 API 23 才有的；minSdk 21，低版本给个占位。
        val securityPatch = if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else "未知（API<23）"
        appendLine("系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）安全补丁 $securityPatch")
        appendLine("机型：${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("设备：device=${Build.DEVICE} product=${Build.PRODUCT} board=${Build.BOARD}")
        appendLine("硬件：${Build.HARDWARE}，CPU ${Build.SUPPORTED_ABIS.joinToString("/")}")
        appendLine("构建：${Build.TYPE} / ${Build.TAGS}")

        runCatching {
            val dm = app.resources.displayMetrics
            appendLine(
                "屏幕：${dm.widthPixels}×${dm.heightPixels}px，" +
                    "${dm.widthPixels * 160 / dm.densityDpi}×${dm.heightPixels * 160 / dm.densityDpi}dp，" +
                    "${dm.densityDpi}dpi",
            )
        }
        runCatching {
            val mode = com.aiotvlauncher.ui.theme.UiModePrefs.mode
            appendLine("界面模式：${mode.name}（${mode.label}）")
        }
        appendLine("语言：${Locale.getDefault()}  时区：${java.util.TimeZone.getDefault().id}")

        runCatching {
            // activeNetwork / getNetworkCapabilities 是 API 23 才有的。
            if (Build.VERSION.SDK_INT < 23) return@runCatching
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val type = when {
                caps == null -> "无网络"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WLAN"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
                else -> "其他"
            }
            val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            appendLine("网络：$type${if (vpn) "（VPN 已连接）" else ""}")
        }
        runCatching {
            val proxy = com.aiotvlauncher.data.net.NetProxy.current()
            appendLine("代理：${proxy?.toString() ?: "直连"}")
        }

        runCatching {
            val stat = StatFs(app.filesDir.absolutePath)
            val free = stat.availableBytes / 1024 / 1024
            val total = stat.totalBytes / 1024 / 1024
            appendLine("存储：可用 $free MB / 共 $total MB")
        }
        runCatching {
            val rt = Runtime.getRuntime()
            appendLine(
                "内存：堆上限 ${rt.maxMemory() / 1024 / 1024} MB，" +
                    "已用 ${(rt.totalMemory() - rt.freeMemory()) / 1024 / 1024} MB",
            )
        }
        appendLine("开机时长：${SystemClock.elapsedRealtime() / 1000 / 60} 分钟")
        if (!keepHost) appendLine("脱敏：严格模式（域名已隐藏）")
    }

    // ───────────────────────── logcat ─────────────────────────

    /**
     * @return (文本, 行数, 是否截断)
     *
     * ## 为什么不用 waitFor(timeout)
     * `Process.waitFor(long, TimeUnit)` 是 **API 26** 才有的。Android 7.1(API 25) 上
     * 调用会抛 NoSuchMethodError，被吞掉后立刻 destroy，读到的就是空 ——
     * 表现为「logcat 无输出」，很容易误判成 ROM 裁了 logcat。
     * 这里改用全版本都有的无参 `waitFor()`，另起一个守护线程做超时看门狗。
     *
     * 另外依次尝试多种命令：优先绝对路径（有些 ROM 给 App 进程的 PATH 是空的），
     * 再试不带 --pid（API 24 以前没有这个参数）。App 自己起的 logcat 只能读到
     * 自己 UID 的日志，所以不带 --pid 也不会泄露别的应用。
     */
    private fun dumpLogcat(): Triple<String, Int, Boolean> {
        val pid = Process.myPid()
        val withPid = if (Build.VERSION.SDK_INT >= 24) "--pid=$pid" else null
        val cmds = buildList {
            if (withPid != null) {
                add(arrayOf("/system/bin/logcat", "-d", "-v", "time", withPid))
                add(arrayOf("logcat", "-d", "-v", "time", withPid))
                // 有的固件把日志写在 system/crash buffer，main 里没有本进程记录
                add(arrayOf("logcat", "-d", "-v", "time", "-b", "main", "-b", "system", withPid))
            } else {
                add(arrayOf("/system/bin/logcat", "-d", "-v", "time"))
                add(arrayOf("logcat", "-d", "-v", "time"))
            }
        }

        val reasons = mutableListOf<String>()
        for (cmd in cmds) {
            val proc = runCatching {
                ProcessBuilder(*cmd).redirectErrorStream(true).start()
            }.onFailure {
                reasons += "${cmd.first()} 启动失败：${it.javaClass.simpleName} ${it.message.orEmpty().take(80)}"
            }.getOrNull() ?: continue

            val out = ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    proc.inputStream.use { input ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            // 看门狗：8 秒还没结束就掐掉，避免异常 ROM 上导出卡死。
            // 不用 waitFor(timeout)，因为那是 API 26+。
            val finished = java.util.concurrent.CountDownLatch(1)
            Thread {
                if (!finished.await(8, TimeUnit.SECONDS)) runCatching { proc.destroy() }
            }.apply { isDaemon = true; start() }

            val exit = runCatching { proc.waitFor() }.getOrDefault(-1)
            finished.countDown()
            reader.join(2000)

            val raw = runCatching { out.toString("UTF-8") }.getOrDefault("")
            if (raw.isNotBlank()) {
                var text = raw
                var truncated = false
                if (text.length > LOGCAT_LIMIT) {
                    text = text.takeLast(LOGCAT_LIMIT)
                    truncated = true
                }
                return Triple(text, text.count { it == '\n' }, truncated)
            }
            reasons += "${cmd.joinToString(" ")} 退出码=$exit，输出为空"
        }

        // 读不到就把**真实原因**写进报告，不再含糊地猜「ROM 裁了 logcat」
        return Triple(
            buildString {
                appendLine("（本进程 logcat 读取失败，以下为逐条尝试的结果）")
                reasons.forEach { appendLine("- $it") }
                appendLine("关键事件段 [2] 与崩溃段 [3] 仍然有效，可用于排查。")
            },
            0,
            false,
        )
    }

    // ───────────────────────── 崩溃 ─────────────────────────

    private fun readCrashes(app: Context): String = buildString {
        val dir = File(app.filesDir, "crash")
        val files = dir.listFiles { f -> f.name.startsWith("nexttv_crash_") }
            ?.sortedByDescending { it.name }
            ?.take(2)
            .orEmpty()
        if (files.isEmpty()) {
            appendLine("（无崩溃记录）")
            return@buildString
        }
        files.forEach { f ->
            appendLine("### ${f.name}（${f.length() / 1024} KB）")
            appendLine(runCatching { f.readText().take(CRASH_TAIL) }.getOrDefault("（读取失败）"))
            appendLine()
        }
    }

    // ───────────────────────── 脱敏 ─────────────────────────

    private val urlRe = Regex("""(https?://)([^/\s"'<>]+)([^\s"'<>]*)""")
    private val tokenRe = Regex("""(?<![A-Za-z0-9_\-])[A-Za-z0-9_\-]{24,}(?![A-Za-z0-9_\-])""")
    private val ipRe = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val emailRe = Regex("""[\w.+-]+@[\w-]+\.[\w.]+""")

    /**
     * 脱敏。原则：**保留能定位问题的信息，抹掉能定位人的信息**。
     * - URL 只留 `协议 + 域名`，路径与查询串（token/签名）全丢；
     * - 24 位以上的字母数字串（密钥、签名、hash）打码；
     * - IPv4 末段掩码（保留网段，够判断 DNS 污染 / fake-IP）；
     * - 邮箱、应用私有路径打码。
     */
    internal fun redact(text: String, keepHost: Boolean): String {
        // ★ 必须逐行处理，不能把整份报告丢给 Regex.replace。
        // 实测 N1(Android 9/ART) 上，对 2MB 文本调用 Matcher.replace 会触发
        //   SIGABRT: JNI DETECTED ERROR IN APPLICATION: c == null
        //   backtrace: java.util.regex.Matcher ... MatcherState::updateInput
        // 这是 native abort，runCatching 拦不住，整个进程直接没。
        // 逐行 + 超长行截断后，单次正则输入最多 1000 字，彻底避开这个 ART 缺陷。
        return buildString(text.length + 1024) {
            text.lineSequence().forEach { raw ->
                val line = if (raw.length > 1000) raw.take(1000) + " …(超长行已截断)" else raw
                var one = urlRe.replace(line) { m ->
                    val host = if (keepHost) m.groupValues[2] else "<host>"
                    "${m.groupValues[1]}$host/…"
                }
                one = one.replace("/data/user/0/", "<app>/").replace("/data/data/", "<app>/")
                one = emailRe.replace(one, "<email>")
                one = tokenRe.replace(one, "<token>")
                one = ipRe.replace(one) { m ->
                    val a = m.groupValues[1]
                    val b = m.groupValues[2]
                    val c = m.groupValues[3]
                    // 回环 / 内网 / 0 段不是隐私，掩掉反而看不出本地代理与 DoH 的状态
                    if (a == "127" || a == "0" || a == "10" || (a == "192" && b == "168")) m.value
                    else "$a.$b.$c.x"
                }
                append(one).append('\n')
            }
        }
    }

    private fun stamp(pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).format(Date())
}
