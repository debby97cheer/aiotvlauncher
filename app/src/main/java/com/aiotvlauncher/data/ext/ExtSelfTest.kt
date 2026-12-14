package com.aiotvlauncher.data.ext

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderCatalog
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.providers.SourceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 扩展链路自检：搜索 → 详情/选集 → 取流，全流程打日志。
 *
 * TV 界面点击要靠坐标和等待，而扩展是十几个 DexClassLoader，排查一次
 * "到底断在哪一步"要来回点十几下。用 adb 一条命令直接跑完整链路：
 *
 * ```
 * # 单个扩展
 * adb shell am start -n com.aiotvlauncher/.MainActivity --es selftest Anichi --es q boruto
 * # 全部 13 个扩展逐一跑（每个 25s 超时）
 * adb shell am start -n com.aiotvlauncher/.MainActivity --es selftest all --es q naruto
 * adb logcat -s SelfTest
 * ```
 *
 * 只在带 `selftest` extra 启动时触发，正常启动完全不受影响。
 */
object ExtSelfTest {
    private const val TAG = "SelfTest"

    suspend fun run(context: Context, key: String, query: String) = withContext(Dispatchers.IO) {
        Log.i(TAG, "== 自检开始：扩展≈$key 关键词=$query ==")
        ExtensionLoader.init(context)
        // 冷启动要给 13 个 .cs3 逐个 DexClassLoader，dexopt 冷的时候第一个就要 30-80s，
        // 这里等足 2 分钟（自检是离线排障用，慢一点没关系）
        ExtensionLoader.awaitReady(120_000)
        val all = ExtensionLoader.handles.filter { it.instance != null }
        Log.i(TAG, "已加载扩展 ${all.size} 个")

        if (key.equals("all", ignoreCase = true)) {
            val summary = ArrayList<String>()
            var ok = 0
            for (h in all) {
                val r = withTimeoutOrNull(60_000) { probe(h, query, brief = true) }
                    ?: Result(h.simpleName, 0, 0, 0, "60s 超时")
                val line = "${h.simpleName.take(20).padEnd(22)} ${h.abi.label.take(6).padEnd(7)} " +
                    "搜索${r.search.toString().padStart(3)} " +
                    "选集${r.episodes.toString().padStart(4)} 线路${r.streams.toString().padStart(3)}  ${r.err}"
                summary += line
                Log.i(TAG, "[汇总] $line")
                if (r.streams > 0) ok++
            }
            Log.i(TAG, "== 批量自检结束：$ok / ${all.size} 个扩展出过线路 ==")
        } else {
            val h = all.firstOrNull {
                it.simpleName.contains(key, ignoreCase = true) ||
                    it.className.contains(key, ignoreCase = true) ||
                    it.meta["Name"]?.contains(key, ignoreCase = true) == true
            }
            if (h == null) {
                Log.e(TAG, "找不到扩展：$key（现有：${all.joinToString { it.simpleName }}）")
                return@withContext
            }
            probe(h, query, brief = false)
        }
        Log.i(TAG, "== 自检结束 ==")
    }

    private data class Result(
        val label: String,
        val search: Int,
        val episodes: Int,
        val streams: Int = 0,
        val err: String = "",
    )

    private suspend fun probe(
        handle: ExtensionLoader.Handle,
        query: String,
        brief: Boolean,
    ): Result {
        // ★ 按 ABI 选 provider。以前这里**写死 CloudStreamProvider**，于是所有
        // Aniyomi/Mihon 扩展都被拿到一个不认识的入口上调用，永远是 0 条
        // （"搜索 0 / 选集 0 / 线路 0 · 无搜索结果"），把真正的故障点完全掩盖了。
        val provider: SourceProvider = when (handle.abi) {
            ExtensionLoader.Abi.CLOUDSTREAM -> CloudStreamProvider(handle)
            ExtensionLoader.Abi.ANIYOMI -> AnimeSourceProvider(handle)
            else -> ExtensionProvider(handle)
        }
        val catalog = ProviderCatalog(id = "search", name = "全部", type = "search", kind = MediaKind.VIDEO)
        val errs = ArrayList<String>()

        val list = runCatching { provider.entries(catalog, 1, query) }
            .onFailure {
                errs += "搜索异常:${it.javaClass.simpleName}"
                // 单源自检时把完整原因打出来：以前只写个类名，
                // 「无搜索结果」和「请求/解析抛异常」在汇总里长得一模一样。
                if (!brief) Log.e(TAG, "① 搜索失败：${it.javaClass.simpleName} ${it.message}", it)
            }
            .getOrDefault(emptyList())
        if (!brief) {
            Log.i(TAG, "扩展 ${provider.label}（${handle.className}）")
            Log.i(TAG, "① 搜索『$query』→ ${list.size} 条")
            list.take(5).forEach { Log.i(TAG, "   · ${it.title} | year=${it.year} | id=${it.id}") }
        }
        val first: ProviderEntry = list.firstOrNull() ?: return Result(
            provider.label, list.size, 0, 0, errs.joinToString("; ").ifEmpty { "无搜索结果" }
        )

        val episodes = runCatching { provider.expand(first) }
            .onFailure { errs += "选集异常:${it.javaClass.simpleName}" }
            .getOrDefault(emptyList())
        if (!brief) {
            Log.i(TAG, "② 详情/选集 → ${episodes.size} 集")
            episodes.take(3).forEach { Log.i(TAG, "   · ${it.title} | data=${it.id}") }
        }

        val target = episodes.firstOrNull() ?: first
        if (!brief) Log.i(TAG, "③ 取流：${target.title}（${target.id}）")
        val out = runCatching { provider.streams(target) }
            .onFailure { errs += "取流:${(it.message ?: it.javaClass.simpleName).take(240)}" }
            .getOrDefault(emptyList())
        if (!brief) {
            Log.i(TAG, "   → ${out.size} 条线路")
            out.forEach { Log.i(TAG, "   ▶ ${it.name} · ${it.tag} · ${it.url}") }
        } else if (out.isNotEmpty()) {
            Log.i(TAG, "[${handle.simpleName}] 首条线路：${out.first().name} · ${out.first().tag} · ${out.first().url}")
        }
        return Result(provider.label, list.size, episodes.size, out.size, errs.joinToString("; "))
    }
}
