package com.aiotvlauncher.data.tvbox.runtime

/**
 * TVBox 运行时上下文：把「配置、宿主 API、播放头、反爬」四件事收在一个状态源里。
 *
 * 之前这四块是散的：配置只有 `TvBoxStore.config`（Compose state，spider/JS 拿不到），
 * 宿主 API 是 `SpiderRuntime` 里几个零散的静态方法，播放头在两个 Provider 里各写一遍，
 * 反爬只有 `SourceFinder` 里一行 Referer+UA。结果是「TVBox 能用、我们不能用」的
 * 站点大多卡在运行时上下文缺失，而不是站点本身不可用。
 *
 * 现在任何运行时（spider.jar 反射 / QuickJS 兼容层 / type 4 JS / 采集站链路）都通过
 * 同一个 [current] 读配置、同一个 [invoke] 调能力、同一个 [PlayHeaderResolver] 解播放头、
 * 同一个 [AntiBot] 做拦截判定。上下文未加载时 [current] 返回空配置，所有 API 仍然
 * 可用（返回空值而不是崩溃），保证冷启动竞态下既有行为不变。
 */
object TvBoxRuntimeContext {

    data class Snapshot(
        val report: LoadReport,
        val config: RuntimeConfig,
        val apiNames: List<String>,
        val lastVerdict: AntiBotVerdict?,
        val generation: Int,
    )

    @Volatile
    private var snapshot: Snapshot = Snapshot(
        report = LoadReport(ok = false, config = RuntimeConfig(), issues = listOf("上下文未加载")),
        config = RuntimeConfig(),
        apiNames = SpiderHostApi.names(),
        lastVerdict = null,
        generation = 0,
    )

    @Synchronized
    fun install(report: LoadReport): LoadReport {
        snapshot = Snapshot(
            report = report,
            config = report.config,
            apiNames = SpiderHostApi.names(),
            lastVerdict = null,
            generation = snapshot.generation + 1,
        )
        return report
    }

    /** 装入一份已构造好的配置（Android 侧 TvBoxStore 走这里）。 */
    fun load(config: RuntimeConfig): LoadReport = install(RuntimeConfigLoader.normalize(config))

    /** 从配置原文装入（订阅刷新、自检、测试走这里）。解析失败也返回一个空上下文。 */
    fun loadText(raw: String, source: String = ""): LoadReport =
        install(RuntimeConfigLoader.parse(raw, source))

    fun current(): RuntimeConfig = snapshot.config

    fun snapshot(): Snapshot = snapshot

    fun isLoaded(): Boolean = snapshot.report.ok

    fun apiNames(): List<String> = snapshot.apiNames

    fun invoke(name: String, args: List<Any?>, transport: HostTransport): HostApiResult =
        SpiderHostApi.invoke(name, args, transport, current())

    fun invokeJson(name: String, argsJson: String?, transport: HostTransport): String =
        SpiderHostApi.invokeJson(name, argsJson, transport, current())

    @Synchronized
    fun noteChallenge(verdict: AntiBotVerdict) {
        snapshot = snapshot.copy(lastVerdict = verdict)
    }

    @Synchronized
    fun reset() {
        snapshot = Snapshot(
            report = LoadReport(ok = false, config = RuntimeConfig(), issues = listOf("上下文已重置")),
            config = RuntimeConfig(),
            apiNames = SpiderHostApi.names(),
            lastVerdict = null,
            generation = snapshot.generation + 1,
        )
    }

    fun describe(): String = snapshot.let { s ->
        val challenge = s.lastVerdict?.let { " · 最近拦截 ${it.type.name}" }.orEmpty()
        "${if (s.report.ok) "已加载" else "未加载"} · ${s.config.summary()} · " +
            "${s.apiNames.size} 个宿主 API · ${s.report.issues.size} 条提示 · " +
            "第 ${s.generation} 次装载$challenge"
    }

    /**
     * 运行期自检：一次性跑通「上下文加载 → 配置读取 → API 调用 → 播放头 → 反爬 → 异常」。
     *
     * 面板/日志可以直接展示返回的一行结果；JUnit 测试也用它做端到端冒烟。
     * 全程不碰 Android SDK，纯 JVM 可跑。
     */
    fun selfTest(transport: HostTransport, rawConfig: String = SAMPLE_CONFIG): String {
        // 自检会临时装入样例配置。真机诊断绝不能把用户当前订阅冲掉，跑完原样恢复。
        val saved = snapshot
        return try {
            buildReport(transport, rawConfig)
        } finally {
            restore(saved)
        }
    }

    @Synchronized
    private fun restore(saved: Snapshot) {
        snapshot = saved
    }

    private fun buildReport(transport: HostTransport, rawConfig: String): String {
        val out = StringBuilder()
        val load = loadText(rawConfig, "https://example.com/tvbox/config.json")
        out.append(if (load.ok && load.siteCount >= 1) "✓ 上下文加载" else "✗ 上下文加载=${load.reportLabel()}")
        out.append(if (current().directSites.isNotEmpty()) " ✓ 配置站点" else " ✗ 配置站点")

        val cfg = invoke("getConfig", emptyList(), transport)
        out.append(if (cfg.ok && cfg.value is Map<*, *>) " ✓ 配置读取" else " ✗ 配置读取=${cfg.error}")

        val site = invoke("getSite", listOf("demo"), transport)
        out.append(if (site.ok && site.value is Map<*, *>) " ✓ 站点查询" else " ✗ 站点查询=${site.error}")

        val net = invoke("req", listOf("https://example.com/api", "{\"Referer\":\"https://example.com/\"}"), transport)
        out.append(if (net.ok && net.value is String) " ✓ 网络 API" else " ✗ 网络 API=$net")

        val md5 = invoke("md5", listOf("nexttv"), transport)
        out.append(if (md5.ok && md5.value is String && (md5.value as String).length == 32) " ✓ 编码 API" else " ✗ 编码 API")

        val play = invoke("getPlayHeader", listOf("{\"url\":\"https://cdn.example.com/a.m3u8\",\"header\":{\"Referer\":\"https://example.com/\"},\"parse\":0}"), transport)
        val playOk = play.ok && ((play.value as? Map<*, *>)?.get("headers") as? Map<*, *>)?.containsKey("Referer") == true
        out.append(if (playOk) " ✓ 播放头解析" else " ✗ 播放头解析=${play.error}")

        val bot = invoke("antiBot", listOf(403, "Just a moment... cf-chl"), transport)
        val botOk = bot.ok && (bot.value as? Map<*, *>)?.get("blocked") == true
        out.append(if (botOk) " ✓ 反爬判定" else " ✗ 反爬判定")

        val secret = "{\"url\":\"https://cdn.example.com/a.m3u8\"}"
        val encoded = SpiderHostApi.base64Encode(secret.toByteArray(Charsets.UTF_8))
        val dec = invoke("jsDecrypt", listOf(encoded), transport)
        val decOk = (dec.value as? Map<*, *>)?.get("url")?.toString().orEmpty().contains("m3u8")
        out.append(if (decOk) " ✓ JS 解密" else " ✗ JS 解密=${dec.error}")

        val xhrJson = RuntimeJson.stringify(
            mapOf(
                "url" to "https://page.example.com/api/play?id=1",
                "method" to "GET",
                "status" to 200,
                "headers" to mapOf("Referer" to "https://page.example.com/"),
                "body" to "{\"playUrl\":\"https://cdn.example.com/x.m3u8\"}",
            ),
        )
        val xhr = invoke("xhrSniff", listOf(xhrJson), transport)
        val xhrOk = (xhr.value as? Map<*, *>)?.get("url")?.toString().orEmpty().contains("m3u8")
        out.append(if (xhrOk) " ✓ XHR 拦截" else " ✗ XHR 拦截=${xhr.error}")

        val missing = invoke("no_such_api", emptyList(), transport)
        val noArg = invoke("req", emptyList(), transport)
        out.append(if (!missing.ok && !noArg.ok) " ✓ 异常收敛" else " ✗ 异常收敛")

        out.append(" · ${apiNames().size} 个 API")
        return out.toString()
    }

    /** 给真机诊断用的一页式状态报告；[selfTest] 不会改变当前上下文。 */
    fun diagnostics(
        transport: HostTransport,
        appVersion: String = "",
        device: String = "",
        autoParseWebPage: Boolean = false,
        parseAvailable: Boolean = false,
        parseCount: Int = 0,
    ): String = TvBoxRuntimeDiagnostics.report(
        transport = transport,
        options = TvBoxRuntimeDiagnostics.Options(
            appVersion = appVersion,
            device = device,
            autoParseWebPage = autoParseWebPage,
            parseAvailable = parseAvailable,
            parseCount = parseCount,
        ),
    )

    private fun LoadReport.reportLabel(): String = issues.joinToString("；").take(60)

    private const val SAMPLE_CONFIG = """
{
  // 自检用的最小配置
  "spider": "./spider.jar;md5;abc123",
  "sites": [
    {"key":"demo","name":"演示采集","type":0,"api":"https://example.com/api.php/provide/vod","searchable":1}
  ],
  "parses": [
    {"name":"演示解析","type":1,"url":"https://parse.example.com/?url="}
  ],
  "flags": ["4K","HD"],
  "ads": ["ad.example.com"],
}
"""
}
