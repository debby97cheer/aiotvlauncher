package com.aiotvlauncher.data.spider

import com.aiotvlauncher.data.providers.LiveRepository
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.tvbox.TvBoxSite
import com.aiotvlauncher.data.tvbox.TvBoxStore
import org.json.JSONObject

/**
 * Spider 运行时与站点配置的配对。
 *
 * ## 为什么必须**严格**匹配
 *
 * 5.5.0 之前的写法是「配置里有几个依赖 jar 的站点，就把它们按顺序铺到已加载的类上」：
 *
 * ```
 * val handle = match(site, handles) ?: handles[index % handles.size]
 * ```
 *
 * 一个 289 站点的仓配 2 个真实可用的类 → 289 个站点全都拿到「某个类」，
 * 界面上一律显示「运行时已就绪」。用户点进去得到空列表，还以为 jar 加载成功了。
 * 这比诚实地说「这个站的实现不在 jar 里」要有害得多：它把「配错」伪装成「能用」。
 *
 * 现在的规则：
 *  - 只有**站点声明的类名**真的出现在已加载的类里，才算就绪；
 *  - 配不上的站点不再生成 provider，点击时给出可执行的原因；
 *  - 故意不做「名字包含」这类模糊兜底 —— 站点名多为中文（「豆瓣┃推荐」），
 *    拿它去 contains 一个混淆类名，命中率低而误配率高。
 */
object SpiderHub {

    /** 本次已成功加载的地址（内存态，不与配置混淆）。 */
    var loadedUrl: String = ""

    /** 一个可尝试的 jar 地址 + 它的来源（UI/日志里要能看出是哪个在生效）。 */
    data class JarCandidate(val url: String, val source: String)

    /**
     * 站点与 spider 类的配对结果。
     *
     * [Missing] 带着**可以直接照做**的原因，而不是一句「未加载」：
     * 运行时没加载、jar 里没这个类、站点类型不对，是三种完全不同的处置方式。
     */
    sealed class Resolution {
        data class Ready(
            val provider: SpiderProvider,
            val className: String,
            val matchedBy: String,
        ) : Resolution()

        data class Missing(
            val reason: String,
            val actionable: String,
            /** 卡片上用的极短版（卡片宽度只够放十来个字）。 */
            val short: String = reason,
        ) : Resolution()
    }

    /**
     * 真正需要 jar 的站点。
     *
     * 5.7.9 起改用 [TvBoxSite.isJar] 而不是「type 1 或 3」：订阅里大量站点写着
     * type 1/3 但 `api` 其实是 `api.php` 采集接口或 `.py/.js` 脚本。按 type 取
     * 会把它们塞进 jar 匹配流程里，得到一句「站点缺类名」——而它们要么能直连，
     * 要么根本不该在这里出现。
     */
    private fun spiderSites(): List<TvBoxSite> =
        TvBoxStore.config?.sites?.filter { it.isJar }.orEmpty()

    /**
     * 按优先级列出所有可尝试的 jar 地址。
     *
     * 以前只取「手填 > 订阅 spider > 站点 jar」的**第一个**：手填过一个坏地址后，
     * 订阅里正确的 spider 永远不会被尝试，看起来就是「加了订阅仍加载失败」。
     * 现在返回全部候选（含多仓订阅各自声明的 jar），由 `SpiderAutoLoad` 逐个加载
     * 并合并类，坏来源失败会自动回退，多个 jar 的类也能同时生效。
     */
    fun jarCandidates(): List<JarCandidate> {
        val cfg = TvBoxStore.config
        val defaultBase = TvBoxStore.baseUrl
        val out = LinkedHashMap<String, JarCandidate>()
        fun add(raw: String?, source: String, base: String?) {
            // `;md5;` 是校验后缀，先剥掉再解析相对路径，否则拼出来的地址必然 404，
            // 而且带 md5 与不带 md5 会被当成两个候选（重复下载同一个 jar）。
            val value = SpiderLoader.stripMd5(raw?.trim().orEmpty())
            if (value.isBlank()) return
            val url = runCatching { LiveRepository.resolve(base?.takeIf { it.startsWith("http") }, value) }
                .getOrDefault(value)
            if (url.isNotBlank() && !out.containsKey(url)) out[url] = JarCandidate(url, source)
        }
        add(ProviderHub.spiderJar, "手填", defaultBase)
        // 5.7.2：多仓订阅里每条配置的 spider、以及各站点自带的 jar 都进候选。
        // 以前只取「第一个非空 spider + 第一个站点 jar」，其它仓的实现永远加载不到，
        // 这是「883 个 jar 站点只有 45 个能对上类」的一个原因。
        TvBoxStore.allSpiderJars().forEach { (raw, base) ->
            add(raw, "订阅多仓", base ?: defaultBase)
        }
        // allSpiderJars 依赖 init 缓存，冷启动竞态时仍用 merge 后的值兜底
        add(cfg?.spider, "订阅配置", cfg?.spiderBaseUrl ?: defaultBase)
        add(cfg?.sites?.firstOrNull { !it.jar.isNullOrBlank() }?.jar, "站点 jar", defaultBase)
        return out.values.take(MAX_JAR_CANDIDATES).toList()
    }

    /** 首选地址（面板展示用）；真正加载走 [jarCandidates]，会逐个回退。 */
    fun jarUrl(): String = jarCandidates().firstOrNull()?.url.orEmpty()

    /**
     * 站点自己声明的类名，按可信度排序。
     *
     * 三个来源都可能是全限定名（`com.github.catvod.spider.Xxx`）或简名（`Xxx`），
     * 调用方统一按「全名优先、简名兜底」比较。
     */
    fun declaredClassNames(site: TvBoxSite): List<String> {
        val out = LinkedHashSet<String>()
        val api = site.api.trim()
        if (api.isNotEmpty()) {
            when {
                api.startsWith("csp_", true) -> out += api.substring(4).trim()
                api.startsWith("class:", true) -> out += api.substring(6).trim()
                api.startsWith("http://") || api.startsWith("https://") -> Unit
                else -> {
                    out += api
                    if (api.contains('.')) out += api.substringAfterLast('.')
                }
            }
        }
        // 少数仓把类名写在 ext 的 JSON 里（`{"clazz":"Xxx"}`），这不是标准字段但很常见。
        val ext = site.ext?.trim().orEmpty()
        if (ext.startsWith("{")) {
            runCatching { JSONObject(ext) }.getOrNull()?.let { o ->
                listOf("clazz", "cls", "class", "className").forEach { k ->
                    o.optString(k).takeIf { it.isNotBlank() }?.let { out += it }
                }
            }
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * 解析单个站点。**不猜**：配不上就明确说配不上。
     */
    fun resolve(site: TvBoxSite): Resolution {
        // 脚本源不再尝试匹配 jar：它们的 api 是 `.py/.js/.php` 文件，本来就不该走这里。
        // 让它落到下面的通用分支，会得到「站点缺类名」这种误导性结论。
        if (site.isScript) {
            return Resolution.Missing(
                reason = "这是 ${site.runtime.label} 脚本源（api=${site.api.take(48)}），" +
                    "本版本已停用脚本运行时，不再执行。",
                actionable = "采集站和 jar 站已覆盖搜索与播放；若这个站有采集接口，" +
                    "把 api.php 地址作为新站点填进订阅即可直接可用。",
                short = "不支持脚本源",
            )
        }

        // ★ 崩溃隔离：上次打开这个源把进程带崩了，就别再试第二次。
        //
        // 判定不依赖崩溃时的写入（jni abort 时任何 Java 代码都跑不到），
        // 而是「调用前落盘标记 / 成功后清除」这套预写机制，见 SpiderCrashGuard。
        if (SpiderCrashGuard.isDisabled(site.key, "")) {
            return Resolution.Missing(
                reason = "上次打开「${site.name}」时进程崩溃了：它的 spider.jar 在初始化阶段触发了 " +
                    "JNI abort（这类崩溃在 Java 层拦不住，只能整进程终止），已自动禁用该源。",
                actionable = "换采集源或其它 jar 站即可。确实想再试：" +
                    "源设置 → jar 运行时 → 「恢复被禁用的源」。",
                short = "已禁用（会崩溃）",
            )
        }

        val all = SpiderLoader.handles
        if (all.isEmpty()) {
            return Resolution.Missing(
                reason = "jar 运行时还没加载",
                actionable = "去「源设置 → jar 运行时」点加载，或确认订阅里带 spider 字段",
                short = "jar 运行时未加载",
            )
        }

        // ★ 站点自己声明的 jar 优先。
        //
        // 多仓订阅里「同名不同实现」是常态：同一个 `XBPQ` 在 A 仓是按 ext 的
        // 「分类url」模板抓 HTML，在 B 仓却把分类规则写死在 dex 里。以前按加载顺序
        // 取第一个，站点就会被分配到一个语义不同的同名类 —— 卡片显示「jar 已就绪」，
        // 点进去分类标签是别人的、分类接口也是别人的（往往已经失效），结果是 0 条目。
        // 这里把「站点 jar 里的类」排在前面，其它 jar 的同名类只作为兜底。
        val ownJar = siteJarAddress(site)
        val handles = if (ownJar.isBlank()) {
            all
        } else {
            all.sortedByDescending { if (sameJar(it.jarUrl, ownJar)) 1 else 0 }
        }
        val fromOwnJar = ownJar.isNotBlank()

        val hints = declaredClassNames(site)
        // 1) 全限定类名一致（最可靠）
        for (raw in hints) {
            handles.firstOrNull { it.className.equals(raw, ignoreCase = true) }?.let {
                return ready(site, it, if (fromOwnJar && sameJar(it.jarUrl, ownJar)) "站点 jar" else "全名")
            }
        }
        // 2) 简名一致（csp_Xxx / Xxx 两种写法都归一到这里）
        for (raw in hints) {
            val simple = raw.substringAfterLast('.')
            handles.firstOrNull { it.simpleName.equals(simple, ignoreCase = true) }?.let {
                return ready(site, it, if (fromOwnJar && sameJar(it.jarUrl, ownJar)) "站点 jar" else "类名")
            }
        }
        // 3) 站点 key 恰好等于类名（部分仓用 key 当类名占位）
        handles.firstOrNull { it.simpleName.equals(site.key, ignoreCase = true) }?.let {
            return ready(site, it, "站点 key")
        }
        // 4) 站点名就是一个类名（中文类名确实存在，要求**完全相等**，不做包含）
        handles.firstOrNull { it.simpleName.equals(site.name.trim(), ignoreCase = true) }?.let {
            return ready(site, it, "站点名")
        }

        val declared = hints.firstOrNull()?.substringAfterLast('.')
        val loaded = handles.take(6).joinToString("、") { it.simpleName }
        val suffix = if (handles.size > 6) " 等 ${handles.size} 个" else ""
        // 脚本源已在函数开头拦掉，这里只剩三种真实情况：缺类名 / 类不在包里 / api 写错。
        val badApi = misconfiguredApiNote(site.api)
        return Resolution.Missing(
            reason = when {
                !badApi.isNullOrBlank() -> badApi
                declared.isNullOrBlank() ->
                    "这个站点在订阅里没有写明要用哪个 spider 类（api=${site.api.take(32)}）。" +
                        "这是订阅配置缺字段，不是 App 故障：站点本身没有给出可执行的实现名。"
                else ->
                    "当前加载的 jar 里没有「$declared」（已加载：$loaded$suffix）。" +
                        "说明用的是另一个仓的 jar，或这个站的实现根本没打进任何可用 jar。"
            },
            actionable = if (!badApi.isNullOrBlank()) {
                "这一栏应该填类名（如 csp_Xxx）或采集接口地址，不是 jar/zip 包地址。"
            } else {
                "换一条声明完整、且自带 spider.jar 的订阅；或在「源设置 → jar 运行时」" +
                    "填该仓的 jar 地址。这类站点多数无法直接用，采集站已可覆盖搜索与播放。"
            },
            short = when {
                !badApi.isNullOrBlank() -> "api 填错了"
                declared.isNullOrBlank() -> "站点缺类名"
                else -> "jar 无 $declared 类"
            },
        )
    }

    /**
     * `api` 填的是 jar/zip 包地址时，明确说「这一栏写错了」。
     *
     * 脚本后缀（.py/.js/.php）在这里不再判断：那种站点在 [resolve] 开头就被归为
     * 「不支持脚本源」，不需要再走一遍 jar 匹配。
     */
    private fun misconfiguredApiNote(api: String): String? {
        val value = api.trim()
        if (!value.startsWith("http", ignoreCase = true)) return null
        val path = value.substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".jar", ignoreCase = true) || path.endsWith(".zip", ignoreCase = true) ->
                "api 填的是 jar 包地址而不是类名（api=${value.take(48)}），订阅这一栏写错了字段"
            else -> null
        }
    }

    /**
     * 站点自己声明的 `jar` 解析成绝对地址（与 [jarCandidates] 用同一套 base 规则）。
     *
     * 空串表示这个站点没声明 jar —— 多数字典/采集站都没有，此时沿用加载顺序即可。
     */
    /**
     * 站点自己声明的 jar 地址（绝对化后）。
     *
     * 原本是 private，给 [resolve] 排序用。调试探针（`src/debug` 里的
     * SpiderProbeActivity）要「只加载这个站需要的那个 jar」才能把单次探测压到
     * 一个下载量级，所以开出来。
     */
    fun jarForSite(site: TvBoxSite): String = siteJarAddress(site)

    private fun siteJarAddress(site: TvBoxSite): String {
        val raw = SpiderLoader.stripMd5(site.jar.orEmpty())
        if (raw.isBlank()) return ""
        return runCatching {
            LiveRepository.resolve(TvBoxStore.baseUrl?.takeIf { it.startsWith("http") }, raw)
        }.getOrDefault(raw)
    }

    /** 只比较「主机 + 路径」，忽略协议、镜像前缀和 `;md5;` 后缀。 */
    private fun jarKey(raw: String): String =
        SpiderLoader.stripMd5(raw.trim())
            .substringAfter("://")
            .substringBefore('?')
            .trimEnd('/')

    private fun sameJar(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        val ka = jarKey(a)
        val kb = jarKey(b)
        return ka == kb || ka.endsWith(kb) || kb.endsWith(ka)
    }

    private fun ready(site: TvBoxSite, handle: SpiderLoader.Handle, by: String): Resolution.Ready {
        // provider 的 key 用 site.key 保证唯一；同一个类被多个站点复用是正常的（ext 不同）。
        //
        // 同名类在别的 jar 里可能还有一份，一并作为回退候选：首选返回空目录时
        // SpiderProvider 会自动换下一份再问一次，避免「站点 jar 里的实现语义不同」
        // 反而把本来能用的站弄成打不开。
        val alternatives = SpiderLoader.handles.filter {
            it.simpleName.equals(handle.simpleName, ignoreCase = true) &&
                !sameJar(it.jarUrl, handle.jarUrl)
        }
        val provider = SpiderProvider(
            handles = listOf(handle) + alternatives,
            siteKey = site.key.ifBlank { handle.simpleName },
            siteName = site.name.ifBlank { handle.simpleName },
            extend = site.ext.orEmpty(),
            site = site,
        )
        return Resolution.Ready(provider, handle.simpleName, by)
    }

    /**
     * 已就绪的 spider 片源。
     *
     * 配置里没有任何依赖 jar 的站点时（只手填了一个 jar 地址的调试场景），
     * 把每个类都当成一个可浏览源 —— 这是验证运行时是否真跑通的唯一手段。
     */
    fun providers(): List<SpiderProvider> {
        val handles = SpiderLoader.handles
        if (handles.isEmpty()) return emptyList()
        val sites = spiderSites()
        if (sites.isEmpty()) {
            return handles.map {
                SpiderProvider(it, it.simpleName, it.simpleName, "")
            }
        }
        val out = ArrayList<SpiderProvider>()
        val seen = HashSet<String>()
        for (site in sites) {
            val r = resolve(site)
            if (r is Resolution.Ready && seen.add(r.provider.key)) out += r.provider
        }
        return out
    }

    /** 匹配统计，站点列表页头与面板展示用。 */
    fun matchSummary(): String {
        val handles = SpiderLoader.handles
        if (handles.isEmpty()) return "运行时未加载"
        val sites = spiderSites()
        if (sites.isEmpty()) return "已加载 ${handles.size} 个类（配置里没有 jar 站点）"
        var ok = 0
        for (site in sites) if (resolve(site) is Resolution.Ready) ok++
        return "$ok / ${sites.size} 个 jar 站点能对上类（已加载 ${handles.size} 类）"
    }
}

/**
 * 自动加载最多尝试多少个 jar 候选。
 *
 * 这份订阅本身就有 5 个不同的站点 jar + 1 个全局 spider，正好 6 个；上限压到 6 时，
 * 「最后那个 jar 里的类」永远加载不到。每个 jar 几百 KB，8 个对 2GB 机器也毫无压力。
 */
private const val MAX_JAR_CANDIDATES = 8
