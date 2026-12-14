package com.aiotvlauncher.data.tvbox.runtime

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 真机诊断报告（纯 JVM，可直接打印到 logcat 或落盘 adb pull）。
 *
 * 侧载到电视/盒子上没有 IDE，排查「订阅读到了吗 / 宿主 API 通了吗 / XHR 有没有拦到 /
 * 自动解析开了吗」最省事的办法就是一条 adb 命令导出一份文本。报告只读状态，
 * 自检跑完会把上下文恢复成用户当前配置（见 [TvBoxRuntimeContext.selfTest]）。
 */
object TvBoxRuntimeDiagnostics {

    data class Options(
        val appVersion: String = "",
        val device: String = "",
        val autoParseWebPage: Boolean = false,
        val parseAvailable: Boolean = false,
        val parseCount: Int = 0,
    )

    /** 诊断专用的空传输层：绝不因为「看一眼状态」就真的发网络请求。 */
    object NoopHostTransport : HostTransport {
        override fun text(url: String, headersJson: String?): String = ""
        override fun status(url: String, headersJson: String?): String = "{\"code\":-1,\"body\":\"\"}"
        override fun http(url: String, method: String, headersJson: String?, body: String?): String = "{\"code\":-1}"
        override fun proxy(url: String, headersJson: String?): String = ""
        override fun resolve(url: String, flag: String?): String = ""
        override fun kvGet(key: String): String = ""
        override fun kvSet(key: String, value: String): Boolean = true
        override fun log(tag: String, message: String) = Unit
    }

    @JvmOverloads
    fun report(
        transport: HostTransport = NoopHostTransport,
        options: Options = Options(),
    ): String {
        val snap = TvBoxRuntimeContext.snapshot()
        val cfg = snap.config
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val lines = ArrayList<String>()
        lines += "=== NextTV TVBox 运行时诊断 ==="
        lines += "时间: $stamp"
        lines += "版本: ${options.appVersion.ifBlank { "未取到" }}   设备: ${options.device.ifBlank { "未取到" }}"
        lines += ""

        lines += "[1] 上下文"
        lines += "  ${TvBoxRuntimeContext.describe()}"
        snap.report.issues.forEach { lines += "  · 提示: $it" }
        lines += "  · 配置原文: ${if (cfg.raw.isBlank()) "未缓存" else "${cfg.raw.length} 字符"}"
        lines += ""

        lines += "[2] 宿主 API"
        val names = SpiderHostApi.names()
        lines += "  共 ${names.size} 个 API 名 / ${SpiderHostApi.specs().size} 个规范能力"
        val required = listOf(
            "req", "getConfig", "getSite", "getPlayHeader", "mergeHeaders",
            "antiBot", "browserHeaders", "sniff", "jsDecrypt", "xhrSniff",
            "aesDecrypt", "xhrPrelude", "apiList",
        )
        val missing = required.filterNot { names.contains(it) }
        lines += if (missing.isEmpty()) "  ✓ 关键 API 齐全" else "  ✗ 缺少: ${missing.joinToString()}"
        lines += "  · 垫片: ${SpiderHostApi.jsPrelude("__nexttv").length} 字符 / " +
            "XHR: ${XhrInterceptor.prelude("__nexttvXhrBridge").length} 字符"
        lines += ""

        lines += "[3] 配置"
        lines += "  source: ${cfg.source.ifBlank { "(空)" }}"
        lines += "  spider: ${cfg.spider ?: "(无)"}   js: ${cfg.js ?: "(无)"}"
        lines += "  sites=${cfg.sites.size} (直连 ${cfg.directSites.size} / 运行时 ${cfg.runtimeSites.size})" +
            "   parses=${cfg.parses.size}   flags=${cfg.flags.size}   ads=${cfg.ads.size}"
        cfg.sites.take(5).forEach {
            lines += "    · [${it.key}] ${it.name} type=${it.type} ${it.kind} api=${it.api.take(72)}"
        }
        if (cfg.sites.size > 5) lines += "    · …还有 ${cfg.sites.size - 5} 个站点"
        cfg.parses.take(5).forEach {
            lines += "    · 解析 [${it.name}] type=${it.type} flags=${it.flags} url=${it.url.take(64)}"
        }
        lines += ""

        lines += "[4] 播放头 / 自动解析网页线路"
        val sample = "{\"url\":\"https://cdn.example.com/a.m3u8\",\"header\":{\"Referer\":\"https://example.com/\"},\"parse\":0}"
        val p = PlayHeaderResolver.plan(sample, PlayFallback("https://example.com/fallback.mp4"))
        lines += "  ✓ 播放头解析: url=${p.url} headers=${p.headers.size} needParse=${p.needParse}"
        val web = PlayHeaderResolver.plan(
            "{\"url\":\"https://page.example.com/play/1\"}",
            PlayFallback("https://page.example.com/play/1"),
            autoParseWebPage = options.autoParseWebPage,
        )
        lines += "  autoParseWebPage: ${if (options.autoParseWebPage) "已开启" else "未开启/无解析服务"}" +
            " (本次样例 autoParse=${web.autoParse})"
        lines += "  解析服务: ${options.parseCount} 个 / available=${options.parseAvailable}" +
            " / 自动解析总预算 ${PlayHeaderResolver.AUTO_PARSE_TIMEOUT_MS}ms"
        lines += ""

        lines += "[5] 反爬 / XHR 拦截 / JS 解密"
        lines += "  最近拦截: ${snap.lastVerdict?.let { "${it.type} · ${it.reason}" } ?: "无"}"
        lines += "  ${XhrInterceptor.describe()}"
        XhrInterceptor.recent().takeLast(5).forEach {
            lines += "    · ${it.method} ${it.status} ${it.url.take(80)} (body ${it.body.length} 字符)"
        }
        val crypto = JsDecryptor.decrypt(
            SpiderHostApi.base64Encode("{\"url\":\"https://cdn.example.com/diag.m3u8\"}".toByteArray()),
        )
        lines += "  JS 解密自检: ${if (crypto != null) "✓ ${crypto.method}" else "✗ 失败"}"
        lines += ""

        lines += "[6] 全链路自检（不联网，跑完恢复当前配置）"
        lines += "  ${TvBoxRuntimeContext.selfTest(transport)}"
        lines += ""

        lines += "[7] 真机建议核对"
        lines += "  · 影视 Tab 搜一部片 → 线路里应出现 HLS/直链，网页线路会自动解析"
        lines += "  · 带 parses[] 的订阅 → 观察 XHR 拦截记录条数是否增长"
        lines += "  · 遇到拦截页 → logcat 看 TvBoxRuntime / WvParse / XhrBridge 标签"
        lines += "  · 若 [1] 未加载或 [3] sites=0，先检查订阅缓存与解锁状态"
        lines += "=== 诊断结束（上下文代数 ${snap.generation}）==="
        return lines.joinToString("\n")
    }
}
