package com.aiotvlauncher.data.spider

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * 站点体检：不开 UI，直接把「目录 → 第一页条目」跑一遍，把每一步的成败和耗时记下来。
 *
 * 为什么必须有它：`JSONException: End of input at character 0 of` 这类错误在界面上
 * 只剩一句话，看不出是 spider 请求失败（403 / 空 body / DNS）、还是站点本来就没内容。
 * 体检把 spider 的返回值和宿主网络层的请求日志（`SpiderNet`）放在同一条时间线上，
 * 一眼就能对上「哪条请求空了」。
 *
 * 只在带 `--es spider <关键词>` 启动时触发，正常使用完全不受影响。
 *
 * ```
 * adb shell am start -n com.aiotvlauncher/.MainActivity --es spider "金牌"
 * adb pull /sdcard/Android/data/com.aiotvlauncher/files/spider_probe.txt
 * adb logcat -s SpiderProbe SpiderNet
 * ```
 */
object SpiderProbe {

    private const val TAG = "SpiderProbe"

    /**
     * 同时落一份文件。
     *
     * 启动阶段应用日志非常密（jar 枚举、dex2oat、接口取数），Android 的 chatty 会按
     * 5 行/秒限流并**直接丢弃**超出的行 —— 体检结论正是这样丢掉的。
     */
    private fun log(context: Context, line: String) {
        Log.println(Log.INFO, TAG, line)
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            File(dir, "spider_probe.txt").appendText(line + "\n")
        }
    }

    private fun logError(context: Context, line: String) {
        Log.w(TAG, line)
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            File(dir, "spider_probe.txt").appendText("! $line\n")
        }
    }

    suspend fun run(context: Context, key: String) = withContext(Dispatchers.IO) {
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            File(dir, "spider_probe.txt").writeText("")
        }
        log(context, "== 站点体检开始：关键词=「$key」 ==")
        log(context, "本地代理 127.0.0.1:${SpiderProxy.ensureStarted(context, verbose = true)}")

        // 运行时是异步加载的（下载 jar + 枚举类，N1 上冷启动要几十秒），这里等它落地。
        val ready = withTimeoutOrNull(180_000) {
            while (SpiderLoader.handles.isEmpty()) delay(500)
            true
        } ?: false
        if (!ready) {
            logError(context, "运行时 180s 内没加载出任何 spider（jar 下载或枚举失败），先看 SpiderLoader 日志")
            return@withContext
        }
        log(context, "运行时已就绪：${SpiderLoader.handles.size} 个 spider 类")

        // ★ 按**订阅里的站点**匹配，而不是按已经 Ready 的片源匹配。
        //
        // 站点自己声明的 jar（`site.jar`）默认不会进 jarCandidates()，只有「全局 spider
        // jar / 手填 jar」才会自动加载。所以「卡片写着 jar 已就绪、点进去却报错」的站点
        // 经常根本不在这份 Ready 列表里 —— 必须先把它自己的 jar 拉下来再解析。
        val sites = com.aiotvlauncher.data.tvbox.TvBoxStore.config?.sites.orEmpty()
        val hitSites = sites.filter { it.isJar && it.name.contains(key, true) }
        log(context, "订阅 ${sites.size} 个站点，其中 jar 站且名字匹配「$key」的有 ${hitSites.size} 个")

        for (site in hitSites) {
            var r = SpiderHub.resolve(site)
            if (r is SpiderHub.Resolution.Missing) {
                log(context, "• ${site.name} 未就绪：${r.reason}")
                val jar = SpiderHub.jarForSite(site)
                if (jar.isNotBlank()) {
                    log(context, "  → 按站点声明加载 jar：${jar.takeLast(60)}")
                    val t = System.currentTimeMillis()
                    val res = runCatching { SpiderLoader.load(jar, force = false) }
                    log(
                        context,
                        "  → 加载结果 ${System.currentTimeMillis() - t}ms：" +
                            (res.getOrNull()?.let { "成功，$it 个类" }
                                ?: "失败 ${res.exceptionOrNull()?.message}"),
                    )
                    r = SpiderHub.resolve(site)
                }
            }
            when (r) {
                is SpiderHub.Resolution.Ready -> probe(context, r.provider)
                is SpiderHub.Resolution.Missing ->
                    logError(context, "  ✗ ${site.name} 仍然未就绪：${r.reason}（${r.actionable}）")
            }
        }

        // 兜底：站点匹配不到时，退化成「按已就绪片源名匹配」，方便排查非 jar 站点。
        if (hitSites.isEmpty()) {
            val all = runCatching { SpiderHub.providers() }.getOrNull().orEmpty()
            val picked = all.filter { it.label.contains(key, true) || it.key.contains(key, true) }
            log(context, "命中 ${picked.size} / ${all.size} 个已就绪片源")
            if (picked.isEmpty()) {
                logError(context, "没有匹配的片源。现有：${all.take(30).joinToString { it.label }}")
                return@withContext
            }
            for (p in picked) probe(context, p)
        }
        log(context, "== 站点体检结束 ==")
    }

    private suspend fun probe(context: Context, p: SpiderProvider) {
        val t0 = System.currentTimeMillis()
        val cats = runCatching { p.catalogs() }
        val catsMs = System.currentTimeMillis() - t0
        if (cats.isFailure) {
            val e = cats.exceptionOrNull()!!
            logError(context, "✗ ${p.label} 目录失败 ${catsMs}ms ← ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        val list = cats.getOrThrow()
        val real = list.filter { it.id != "search" }
        log(
            context,
            "✓ ${p.label} 目录 ${catsMs}ms → ${real.size} 个（${real.take(6).joinToString { it.name }}）",
        )
        val first = real.firstOrNull()
        if (first == null) {
            // 没有分类时，直接拿一个假分类去调 categoryContent：异常信息会经过
            // SpiderProvider.hintFor 翻成人话，正好验证「用户看到的提示」是否可读。
            val t = System.currentTimeMillis()
            val r = withTimeoutOrNull(30_000) {
                runCatching {
                    p.entries(
                        com.aiotvlauncher.data.providers.ProviderCatalog("1", "测试分类"),
                        1,
                        null,
                    )
                }
            }
            logError(
                context,
                "  ${p.label} 只有搜索目录，没有分类；试调 categoryContent " +
                    "${System.currentTimeMillis() - t}ms → " +
                    (r?.getOrNull()?.let { "${it.size} 条" }
                        ?: "✗ ${r?.exceptionOrNull()?.message ?: "30s 无响应（spider 卡住）"}"),
            )
            return
        }
        val t1 = System.currentTimeMillis()
        val rows = runCatching { p.entries(first, 1, null) }
        val rowsMs = System.currentTimeMillis() - t1
        if (rows.isFailure) {
            val e = rows.exceptionOrNull()!!
            logError(
                context,
                "  ✗ ${p.label}「${first.name}」第一页失败 ${rowsMs}ms ← " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
        } else {
            val items = rows.getOrThrow()
            log(
                context,
                "  ✓ ${p.label}「${first.name}」第一页 ${rowsMs}ms → ${items.size} 条" +
                    items.take(3).joinToString("", prefix = "：") { it.title },
            )
        }
    }
}
