package com.aiotvlauncher.data.tvbox.runtime

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.parse.LocalProxy
import com.aiotvlauncher.data.parse.ParseRepository
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

/**
 * Android 侧的唯一接线盒：把现有 `TvBoxStore` / `Http` / `LocalProxy` /
 * `ParseRepository` 的能力挂到纯 JVM 的运行时上下文上。
 *
 * 这一层之外没有任何模块需要知道上下文的存在：spider 反射入口、QuickJS 兼容层、
 * type 4 JS 桥、两个 Provider、解析服务都只调这里的 [invokeApi] / [syncFromStore]。
 */
object TvBoxRuntimeBindings {

    private const val TAG = "TvBoxRuntime"
    private const val KV_PREF = "nexttv_spider_kv"

    /** 把 Android 侧的配置模型转成运行时模型；没有订阅时给出空配置而不是 null。 */
    fun fromStore(): RuntimeConfig {
        val cfg = TvBoxStore.config
            ?: return RuntimeConfig(source = TvBoxStore.baseUrl, proxy = Http.fallbackProxy)
        return RuntimeConfig(
            source = TvBoxStore.baseUrl,
            // 配置本身也要能读到原文：宿主没建模的私有字段（自定义 flag、站点私有 ext）
            // spider / JS 常直接读原始 JSON。取第一条订阅的缓存，与 baseUrl 的语义一致。
            raw = firstCachedRaw(),
            spider = cfg.spider,
            spiderBaseUrl = cfg.spiderBaseUrl ?: TvBoxStore.baseUrl,
            js = cfg.js,
            ext = cfg.ext,
            wallpaper = cfg.wallpaper,
            logo = cfg.logo,
            epg = cfg.epg,
            douban = cfg.douban,
            sites = cfg.sites.map {
                RuntimeSite(
                    key = it.key, name = it.name, type = it.type, api = it.api,
                    ext = it.ext, jar = it.jar,
                    searchable = it.searchable, quickSearch = it.quickSearch,
                    filterable = it.filterable,
                )
            },
            parses = cfg.parses.map {
                RuntimeParse(name = it.name, type = it.type, url = it.url, ext = it.ext, header = it.header)
            },
            lives = cfg.lives.map { mapOf("name" to it.name, "url" to it.url, "group" to it.group) },
            flags = cfg.flags,
            ads = cfg.ads,
            proxy = Http.fallbackProxy,
        )
    }

    @Volatile private var syncAttempted = false

    /** 冷启动在主线程，配置原文太大就跳过，避免一次大文件读把首帧卡住。 */
    private const val MAX_RAW_BYTES = 256 * 1024L

    @Volatile private var rawCacheKey: String = ""
    @Volatile private var rawCacheValue: String = ""

    /** 配置变化后调用；幂等，可重复触发。同步失败要允许下次重试，不能把标志写死。 */
    fun syncFromStore(): LoadReport {
        val report = runCatching { TvBoxRuntimeContext.load(fromStore()) }.getOrElse {
            syncAttempted = false
            Log.w(TAG, "上下文同步失败：${it.message}")
            return LoadReport.failure("上下文同步失败：${it.message}")
        }
        syncAttempted = true
        Log.i(TAG, "上下文同步：${TvBoxRuntimeContext.describe()}")
        // 站点分类结果落一行日志：「哪些站能用」是本项目最常被问的问题，
        // 没有这行就只能靠翻界面数卡片。5.7.9 起分类以 api 形态为准，
        // 采集站数量会明显多于旧版（旧判定要求 type==0，而订阅里大量采集站写的是 type 1/4）。
        runCatching {
            com.aiotvlauncher.data.tvbox.TvBoxStore.config?.let { cfg ->
                Log.i(
                    TAG,
                    "站点分类：${cfg.sites.size} 个 = ${cfg.directSites.size} 采集" +
                        " / ${cfg.jarSites.size} jar" +
                        " / ${cfg.scriptSites.size} 脚本（JS·PY·PHP，本版本不执行）" +
                        " / ${cfg.sites.size - cfg.directSites.size - cfg.jarSites.size - cfg.scriptSites.size} 其它",
                )
            }
        }
        return report
    }

    /**
     * 冷启动竞态兜底：还没同步过就同步一次。
     * 用独立标志而不是 `isLoaded()` ——「没有订阅」本身就是合法的空配置，
     * 用 ok=false 判断会让每次 API 调用都重复 normalize 一遍。
     */
    fun ensureLoaded() {
        if (!syncAttempted) syncFromStore()
    }

    fun transport(): HostTransport = AndroidHostTransport

    /** 所有宿主 API 的统一入口（JS 桥、jar 反射都走这里）。 */
    fun invokeApi(name: String, argsJson: String?): String {
        ensureLoaded()
        val result = TvBoxRuntimeContext.invokeJson(name, argsJson, AndroidHostTransport)
        return result
    }

    fun describe(): String = TvBoxRuntimeContext.describe()

    /**
     * 真机诊断报告：一条 adb 命令就能导出，包含上下文、配置、151 个 API、
     * 播放头、自动解析、XHR 记录、解密自检与全链路自检。只读、不发网络请求。
     */
    fun diagnostics(context: Context): String {
        ensureLoaded()
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        val available = runCatching { ParseRepository.available() }.getOrDefault(false)
        val parseCount = runCatching { ParseRepository.parses().size }.getOrDefault(0)
        return TvBoxRuntimeContext.diagnostics(
            transport = TvBoxRuntimeDiagnostics.NoopHostTransport,
            appVersion = version,
            device = "${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE}",
            autoParseWebPage = available,
            parseAvailable = available,
            parseCount = parseCount,
        )
    }

    /** 第一条订阅缓存的配置原文；没有订阅（内置源）或文件过大时为空串。 */
    private fun firstCachedRaw(): String {
        val ctx = SpiderLoader.appContext() ?: return ""
        val sub = TvBoxStore.subs.firstOrNull() ?: return ""
        return runCatching {
            val f = File(ctx.filesDir, sub.file)
            when {
                !f.exists() -> ""
                f.length() > MAX_RAW_BYTES -> ""
                else -> {
                    val key = f.absolutePath + "@" + f.lastModified()
                    if (key == rawCacheKey) rawCacheValue
                    else {
                        val text = f.readText()
                        rawCacheKey = key
                        rawCacheValue = text
                        text
                    }
                }
            }
        }.getOrDefault("")
    }

    private fun parseHeaders(json: String?): Map<String, String> =
        PlayHeaderResolver.parseHeader(json)

    private object AndroidHostTransport : HostTransport {

        override fun text(url: String, headersJson: String?): String {
            val headers = parseHeaders(headersJson)
            val raw = runCatching { Http.requestSync(url, headers) }.getOrElse {
                Log.w(TAG, "req 失败 $url: ${it.message}")
                return ""
            }
            val body = String(raw.body, Charsets.UTF_8)
            // 正常响应原样返回（既有行为不变）；只有识别到拦截页才升级请求头重试一次。
            val verdict = AntiBot.inspect(raw.code, raw.contentType, body)
            if (verdict.blocked && verdict.retryable) {
                TvBoxRuntimeContext.noteChallenge(verdict)
                val enhanced = AntiBot.headersFor(url, headers, TvBoxRuntimeContext.current(), verdict)
                val retry = runCatching { Http.requestSync(url, enhanced) }.getOrNull()
                if (retry != null && retry.code < 400) {
                    Log.i(TAG, "拦截重试成功 ${verdict.type} $url")
                    return String(retry.body, Charsets.UTF_8)
                }
                Log.w(TAG, "拦截重试未通过 ${verdict.type} $url")
            }
            return body
        }

        override fun status(url: String, headersJson: String?): String = runCatching {
            val raw = Http.requestSync(url, parseHeaders(headersJson))
            JSONObject()
                .put("code", raw.code)
                .put("body", String(raw.body, Charsets.UTF_8))
                .toString()
        }.getOrElse {
            JSONObject().put("code", -1).put("body", it.message.orEmpty()).toString()
        }

        override fun http(url: String, method: String, headersJson: String?, body: String?): String =
            runCatching {
                val raw = Http.requestAnySync(
                    url = url,
                    method = method,
                    headers = parseHeaders(headersJson),
                    body = body,
                )
                JSONObject()
                    .put("code", raw.code)
                    .put("body", String(raw.body, Charsets.UTF_8))
                    .put("type", raw.contentType)
                    .toString()
            }.getOrElse {
                JSONObject().put("code", -1).put("body", "").put("error", it.message.orEmpty()).toString()
            }

        override fun proxy(url: String, headersJson: String?): String =
            LocalProxy.wrap(url, parseHeaders(headersJson))

        override fun resolve(url: String, flag: String?): String = runBlocking(Dispatchers.IO) {
            runCatching { ParseRepository.resolve(url, flag)?.url.orEmpty() }.getOrDefault("")
        }

        override fun kvGet(key: String): String = runCatching {
            SpiderLoader.appContext()
                ?.getSharedPreferences(KV_PREF, Context.MODE_PRIVATE)
                ?.getString(key, "").orEmpty()
        }.getOrDefault("")

        override fun kvSet(key: String, value: String): Boolean = runCatching {
            SpiderLoader.appContext()
                ?.getSharedPreferences(KV_PREF, Context.MODE_PRIVATE)
                ?.edit()?.putString(key, value)?.apply()
            true
        }.getOrDefault(false)

        override fun log(tag: String, message: String) {
            Log.d("Spider/$tag", message)
        }
    }
}
