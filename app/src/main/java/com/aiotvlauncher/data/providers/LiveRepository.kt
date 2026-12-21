package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.URL
import java.net.URLDecoder

data class WeboxLiveRef(
    val scriptId: String,
    val entryId: String,
    val extra: String? = null,
)

data class LiveChannel(
    val name: String,
    val group: String,
    val logo: String?,
    /** 同一频道的备用线路，播放器里作为「线路」切换。 */
    val urls: List<String>,
    val source: String,
    /** M3U 的 tvg-id，用来对齐 XMLTV 的 channel id。 */
    val tvgId: String? = null,
    /** catchup-source 模板，非空表示该频道支持时移回看。 */
    val catchup: String? = null,
    /** 从 XMLTV 匹配到的当天节目。 */
    val programs: List<EpgProgram> = emptyList(),
    /** WeBox 直播脚本懒解析引用（点播或换台时再实时调 detail/play 取签名流地址与请求头）。 */
    val weboxRef: WeboxLiveRef? = null,
    /** 自定义播放请求头（如央视频 / WeBox 脚本返回的 Referer / Cookie / Token）。 */
    val headers: Map<String, String> = emptyMap(),
    /** 是否来自用户手动添加的自定义直播源（用于单独分组展示与线路隔离）。 */
    val isCustom: Boolean = false,
) {
    val hasPlayableSource: Boolean get() = urls.isNotEmpty() || weboxRef != null
}

/**
 * 直播源：TVBox 配置里的 lives[]，外加设置页里可以单独填的一个 M3U 地址。
 *
 * lives[].url 常见三种：绝对 http 地址、相对订阅地址的路径（./live.txt）、
 * 以及直接就是 M3U/TXT 文本。文本格式支持标准 M3U(#EXTINF) 和 TVBox 的
 * 「分组,#genre#」两种，混在一个文件里也能读。
 */
object LiveRepository {

    /** 「分组,#genre#」行。 */
    private val GENRE = Regex("^\\s*(.+?)\\s*,\\s*#genre#\\s*$")
    private val ATTR = Regex("([\\w-]+)=\"([^\"]*)\"")

    /** 左侧分组栏：汇总全部用户自添加的自定义直播源频道。 */
    const val GROUP_CUSTOM_ALL = "我的自定义"

    /** 左侧分组栏：多条自定义源时，按单源拆分的分组前缀。 */
    const val CUSTOM_GROUP_PREFIX = "自定义 · "

    data class Source(
        val name: String,
        val url: String,
        val userAgent: String = "",
        val isCustom: Boolean = false,
    )

    data class SourceBreakdown(
        val custom: Int,
        val builtin: Int,
        val subLives: Int,
        val webox: Int,
    )

    fun sourceBreakdown(): SourceBreakdown {
        val customCount = (if (ProviderHub.liveUrl.isNotBlank()) 1 else 0) +
            ProviderHub.customLiveSources.count { it.url.isNotBlank() }
        val builtinCount = if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
            BuiltinLiveSources.active().size
        } else 0
        val subCount = if (ProviderHub.includeSubLives) {
            val base = TvBoxStore.baseUrl.takeIf { it.startsWith("http") }
            TvBoxStore.config?.lives.orEmpty().count { live ->
                runCatching { resolve(base, live.url) }.isSuccess
            }
        } else 0
        return SourceBreakdown(
            custom = customCount,
            builtin = builtinCount,
            subLives = subCount,
            webox = liveWeboxScripts().size,
        )
    }

    fun sources(): List<Source> {
        val out = ArrayList<Source>()
        val manual = ProviderHub.liveUrl.trim()
        if (manual.isNotBlank()) {
            out += Source("自定义直播源", manual, ProviderHub.liveUa.trim(), isCustom = true)
        }
        ProviderHub.customLiveSources.forEach { custom ->
            if (custom.url.isNotBlank()) {
                out += Source(
                    name = custom.name.ifBlank { "自定义直播源" },
                    url = custom.url.trim(),
                    userAgent = custom.userAgent.trim(),
                    isCustom = true,
                )
            }
        }
        // 内置地址簿里勾选的源（设置 → 内容源 → 直播源）
        // 未解锁时空壳运行，内置直播源一律不加载
        if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
            BuiltinLiveSources.active().forEach { out += Source(it.name, it.url, isCustom = false) }
        }
        // 影视订阅（TVBox 配置）自带的 lives[]：可由设置页开关单独关闭
        if (ProviderHub.includeSubLives) {
            val config = TvBoxStore.config
            val base = TvBoxStore.baseUrl.takeIf { it.startsWith("http") }
            config?.lives.orEmpty().forEach { live ->
                val resolved = runCatching { resolve(base, live.url) }.getOrNull() ?: return@forEach
                out += Source(live.name.ifBlank { "直播源" }, resolved, live.ua.orEmpty().trim(), isCustom = false)
            }
        }
        return out.distinctBy { splitUrlHeaders(it.url).first }
    }

    /** 相对路径按订阅地址解析；内置源（非 URL）没有 base，相对地址只能跳过。 */
    fun resolve(base: String?, ref: String): String {
        val raw = ref.trim()
        if (raw.startsWith("http://") || raw.startsWith("https://", ignoreCase = true)) return raw
        if (base.isNullOrBlank()) throw IllegalArgumentException("相对直播源需要订阅地址")
        return URL(URL(base), raw).toString()
    }

    /**
     * 读所有直播源。
     *
     * 两处刻意分开，都是为了首屏别干等：
     * 1. **EPG 不在这里等** —— 节目单是 20 秒级的请求，以前串在 load() 里，频道已经解析完了
     *    却还要再等它，界面一直停在「正在读取直播源…」。现在 load() 只读频道，
     *    节目单由 [loadGuide] 单独拉，拿到后再合并（见 LiveScreen）。
     * 2. **进度回调** —— 5 个源并发，每个 12 秒超时，最坏要 12 秒；期间至少让用户看到
     *    「已读取 3/5 个源」，而不是一个转不动的圆圈。
     */
    /** 当前已启用的 WeBox 直播脚本（开源空壳版中用户自行导入的 .webox.enc 直播脚本直接生效）。 */
    fun liveWeboxScripts(): List<com.aiotvlauncher.data.webox.WeboxScript> {
        return com.aiotvlauncher.data.webox.WeboxStore.scripts.filter {
            com.aiotvlauncher.data.webox.WeboxStore.enabled(it) && it.isLive
        }
    }

    /** 懒解析一个 WeBox 直播频道的实时流地址与请求头（供起播与遥控器换台复用）。 */
    suspend fun resolveWeboxLive(ref: WeboxLiveRef): List<ProviderStream> = withContext(Dispatchers.IO) {
        val script = com.aiotvlauncher.data.webox.WeboxStore.scripts
            .firstOrNull { it.id == ref.scriptId && it.ok }
            ?: return@withContext emptyList()
        val provider = com.aiotvlauncher.data.webox.WeboxProvider(script)
        val entry = ProviderEntry(
            id = ref.entryId,
            title = "",
            type = "live",
            extra = ref.extra,
            kind = com.aiotvlauncher.data.db.MediaKind.LIVE,
        )
        runCatching { provider.streams(entry).filter { it.playable } }.getOrDefault(emptyList())
    }

    suspend fun load(
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        /** 每读完一个源就把"当前已有"的频道推一次：让首屏在 1 秒内就有东西可点。 */
        onPartial: ((List<LiveChannel>) -> Unit)? = null,
    ): List<LiveChannel> = withContext(Dispatchers.IO) {
        val list = sources()
        val weboxLives = liveWeboxScripts()
        val total = list.size + weboxLives.size
        if (total == 0) return@withContext emptyList()
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val acc = java.util.Collections.synchronizedList(ArrayList<LiveChannel>())
        val channels = coroutineScope {
            val m3uJobs = list.map { source ->
                async {
                    val (cleanUrl, inlineHeaders) = splitUrlHeaders(source.url)
                    val sourceHeaders = buildMap {
                        if (source.userAgent.isNotBlank()) put("User-Agent", source.userAgent)
                        putAll(inlineHeaders)
                    }
                    val text = runCatching { Http.getText(cleanUrl, headers = sourceHeaders) }.getOrNull().orEmpty()
                    val parsed = if (isDirectHlsMediaPlaylist(text)) {
                        // 用户直接填了单条 .m3u8 媒体流（含 #EXT-X-TARGETDURATION / #EXT-X-STREAM-INF）而非频道表：
                        // 直接封装成单频道，携带自定义 User-Agent 供测速与播放。
                        listOf(
                            LiveChannel(
                                name = source.name.ifBlank { "自定义直播" },
                                group = "自定义直播",
                                logo = null,
                                urls = listOf(cleanUrl),
                                source = source.name,
                                headers = sourceHeaders,
                                isCustom = source.isCustom,
                            )
                        )
                    } else {
                        parse(text, source.name, defaultHeaders = sourceHeaders, isCustom = source.isCustom)
                    }
                    acc.addAll(parsed)
                    onProgress?.invoke(done.incrementAndGet(), total)
                    onPartial?.invoke(merge(acc.toList()))
                    parsed
                }
            }
            val weboxJobs = weboxLives.map { script ->
                async {
                    val parsed = runCatching {
                        val p = com.aiotvlauncher.data.webox.WeboxProvider(script)
                        p.liveEntries().map { e ->
                            val subGroup = e.group?.takeIf { it.isNotBlank() }
                            val groupLabel = if (subGroup != null && !subGroup.contains(script.name)) {
                                "${script.name} · $subGroup"
                            } else {
                                subGroup ?: script.name
                            }
                            LiveChannel(
                                name = e.title,
                                group = groupLabel,
                                logo = e.poster,
                                urls = emptyList(),
                                source = "WeBox · ${script.name}",
                                weboxRef = WeboxLiveRef(script.id, e.id, e.extra),
                            )
                        }
                    }.getOrDefault(emptyList())
                    if (parsed.isNotEmpty()) {
                        acc.addAll(parsed)
                        onPartial?.invoke(merge(acc.toList()))
                    }
                    onProgress?.invoke(done.incrementAndGet(), total)
                    parsed
                }
            }
            (m3uJobs + weboxJobs).awaitAll().flatten()
        }
        merge(channels)
    }

    /** 节目单单独拉：频道先上屏，EPG 到了再补「正在播」。失败就是没有节目单，不影响频道。 */
    suspend fun loadGuide(): EpgGuide = withContext(Dispatchers.IO) {
        runCatching { EpgRepository.load() }.getOrDefault(EpgGuide(emptyMap(), emptyMap()))
    }

    /** 把节目单贴回频道列表（按 tvg-id / 频道名匹配）。 */
    fun applyGuide(channels: List<LiveChannel>, guide: EpgGuide): List<LiveChannel> {
        if (channels.isEmpty()) return channels
        return channels.map { ch -> ch.copy(programs = guide.forChannel(ch)) }
    }

    /**
     * 同名同组的频道合并线路，避免多个源把同一台拆成几张卡。
     * 用户自己添加的自定义直播源按「custom|源名|频道名|分组」独立合并，
     * 绝不与其他公开源/订阅源混拼线路，确保在自定义分组里严格使用自己的线路与 User-Agent。
     */
    internal fun merge(all: List<LiveChannel>): List<LiveChannel> {
        val map = LinkedHashMap<String, LiveChannel>()
        all.forEach { ch ->
            val baseKey = ch.name.trim().lowercase() + "|" + ch.group.trim().lowercase()
            val key = if (ch.isCustom) "custom|${ch.source.trim().lowercase()}|$baseKey" else baseKey
            val prev = map[key]
            map[key] = if (prev == null) ch else prev.copy(
                logo = prev.logo ?: ch.logo,
                urls = (prev.urls + ch.urls).distinct().take(8),
                weboxRef = prev.weboxRef ?: ch.weboxRef,
                headers = if (prev.headers.isNotEmpty()) prev.headers else ch.headers,
                isCustom = prev.isCustom || ch.isCustom,
            )
        }
        return map.values.toList()
    }

    /**
     * 判断文本本身是否是一条可直接播放的 HLS 媒体/主清单（如单频道 `.m3u8`），
     * 而不是多频道 IPTV M3U 播放列表。
     */
    internal fun isDirectHlsMediaPlaylist(text: String): Boolean {
        if (text.isBlank()) return false
        val head = text.take(4096)
        val hasHlsTag = head.contains("#EXT-X-TARGETDURATION", ignoreCase = true) ||
            head.contains("#EXT-X-STREAM-INF", ignoreCase = true) ||
            head.contains("#EXT-X-MEDIA-SEQUENCE", ignoreCase = true)
        if (!hasHlsTag) return false
        val looksIptvList = head.contains("tvg-id=", ignoreCase = true) ||
            head.contains("tvg-name=", ignoreCase = true) ||
            head.contains("group-title=", ignoreCase = true) ||
            head.contains("#EXTINF:-1", ignoreCase = true)
        return !looksIptvList
    }

    /**
     * 拆解 IPTV / Kodi / VLC 常见的 `URL|User-Agent=...&Referer=...` 管道附加头语法。
     * 返回剥离管道后缀后的纯 URL 与规范化后的请求头映射。
     */
    internal fun splitUrlHeaders(raw: String): Pair<String, Map<String, String>> {
        val trimmed = raw.trim()
        val pipeIdx = trimmed.indexOf('|')
        if (pipeIdx <= 0) return trimmed to emptyMap()
        val baseUrl = trimmed.substring(0, pipeIdx).trim()
        val tail = trimmed.substring(pipeIdx + 1).trim()
        if (tail.isBlank()) return baseUrl to emptyMap()
        return baseUrl to parseHeaderSpec(tail)
    }

    internal fun parseHeaderSpec(spec: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        spec.split('&').forEach { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@forEach
            val rawKey = part.substring(0, eq).trim()
            val rawVal = part.substring(eq + 1).trim()
            val decodedVal = if (rawVal.contains('%')) {
                runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            } else rawVal
            val key = normalizeHeaderName(rawKey)
            if (key.isNotBlank() && decodedVal.isNotBlank()) {
                out[key] = decodedVal
            }
        }
        return out
    }

    private fun normalizeHeaderName(raw: String): String = when (raw.trim().lowercase()) {
        "user-agent", "http-user-agent", "ua" -> "User-Agent"
        "referer", "referrer", "http-referrer", "http-referer" -> "Referer"
        "origin", "http-origin" -> "Origin"
        "cookie" -> "Cookie"
        "authorization" -> "Authorization"
        else -> raw.trim()
    }

    fun parse(
        text: String,
        sourceName: String,
        defaultHeaders: Map<String, String> = emptyMap(),
        isCustom: Boolean = false,
    ): List<LiveChannel> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<LiveChannel>()
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var group = "未分组"
        var pendingName: String? = null
        var pendingLogo: String? = null
        var pendingGroup: String? = null
        var pendingTvgId: String? = null
        var pendingCatchup: String? = null
        var pendingHeaders = LinkedHashMap<String, String>()
        var extGroup: String? = null

        for (line in lines) {
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val attrs = ATTR.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                    pendingName = line.substringAfter(',', "").trim().ifBlank {
                        attrs["tvg-name"] ?: attrs["tvg-id"]
                    }
                    pendingLogo = attrs["tvg-logo"]
                    pendingGroup = attrs["group-title"]
                    pendingTvgId = attrs["tvg-id"]
                    // catchup 只是「支持时移」的标记（default/1），模板要看 catchup-source；
                    // 只有标记没有模板时给一份常见的 utc/lutc 兜底模板。
                    pendingCatchup = attrs["catchup-source"]
                        ?: attrs["tvg-rec"]?.let { "?utc=\${start}&lutc=\${end}" }
                        ?: attrs["catchup"]
                            ?.takeIf { it != "0" && !it.equals("false", true) }
                            ?.let { "?utc=\${start}&lutc=\${end}" }
                    attrs["user-agent"]?.takeIf { it.isNotBlank() }?.let { pendingHeaders["User-Agent"] = it }
                    attrs["http-user-agent"]?.takeIf { it.isNotBlank() }?.let { pendingHeaders["User-Agent"] = it }
                    (attrs["referer"] ?: attrs["referrer"])?.takeIf { it.isNotBlank() }?.let {
                        pendingHeaders["Referer"] = it
                    }
                }

                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val kv = line.substringAfter(':', "").trim()
                    val eq = kv.indexOf('=')
                    if (eq > 0) {
                        val k = normalizeHeaderName(kv.substring(0, eq))
                        val v = kv.substring(eq + 1).trim()
                        if ((k == "User-Agent" || k == "Referer" || k == "Origin") && v.isNotBlank()) {
                            pendingHeaders[k] = v
                        }
                    }
                }

                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val kv = line.substringAfter(':', "").trim()
                    val eq = kv.indexOf('=')
                    if (eq > 0) {
                        val prop = kv.substring(0, eq).trim().lowercase()
                        val value = kv.substring(eq + 1).trim()
                        if (prop.endsWith("stream_headers") || prop.endsWith("manifest_headers")) {
                            pendingHeaders.putAll(parseHeaderSpec(value))
                        }
                    }
                }

                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    extGroup = line.substringAfter(':', "").trim().ifBlank { null }
                }

                line.startsWith("#") -> Unit

                GENRE.matches(line) -> {
                    group = GENRE.find(line)!!.groupValues[1]
                    extGroup = null
                }

                line.contains(',') -> {
                    // M3U 的 URL 行没有逗号；走到这里的都是 TVBox 的「名称,地址」行
                    val name = line.substringBefore(',').trim()
                    val rest = line.substringAfter(',').trim()
                    if (name.isNotBlank() && rest.isNotBlank()) {
                        out += makeChannel(
                            name, pendingGroup ?: extGroup ?: group, pendingLogo, rest, sourceName,
                            pendingTvgId, pendingCatchup, defaultHeaders, pendingHeaders, isCustom,
                        )
                    }
                    pendingName = null
                    pendingLogo = null
                    pendingGroup = null
                    pendingTvgId = null
                    pendingCatchup = null
                    pendingHeaders = LinkedHashMap()
                    extGroup = null
                }

                pendingName != null -> {
                    out += makeChannel(
                        pendingName!!,
                        pendingGroup ?: extGroup ?: group,
                        pendingLogo,
                        line,
                        sourceName,
                        pendingTvgId,
                        pendingCatchup,
                        defaultHeaders,
                        pendingHeaders,
                        isCustom,
                    )
                    pendingName = null
                    pendingLogo = null
                    pendingGroup = null
                    pendingTvgId = null
                    pendingCatchup = null
                    pendingHeaders = LinkedHashMap()
                    extGroup = null
                }
            }
        }
        return out
    }

    private fun makeChannel(
        name: String,
        group: String,
        logo: String?,
        rawUrls: String,
        source: String,
        tvgId: String?,
        catchup: String?,
        defaultHeaders: Map<String, String> = emptyMap(),
        directiveHeaders: Map<String, String> = emptyMap(),
        isCustom: Boolean = false,
    ): LiveChannel {
        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(defaultHeaders)
        mergedHeaders.putAll(directiveHeaders)
        // TVBox 用 # 分隔备用线路；标准 M3U 一行一个 URL，可能带 |User-Agent=... 管道请求头
        val urls = rawUrls.split('#')
            .mapNotNull { part ->
                val (cleanUrl, inline) = splitUrlHeaders(part)
                if (cleanUrl.startsWith("http://", ignoreCase = true) ||
                    cleanUrl.startsWith("https://", ignoreCase = true) ||
                    cleanUrl.startsWith("udp://", ignoreCase = true) ||
                    cleanUrl.startsWith("rtp://", ignoreCase = true)
                ) {
                    mergedHeaders.putAll(inline)
                    cleanUrl
                } else null
            }
            .distinct()
            .take(8)
        return LiveChannel(
            name = name.ifBlank { "未命名频道" },
            group = group.ifBlank { "未分组" },
            logo = logo?.takeIf { it.startsWith("http") },
            urls = urls,
            source = source,
            tvgId = tvgId,
            catchup = catchup,
            headers = mergedHeaders,
            isCustom = isCustom,
        )
    }

    fun groupsOf(channels: List<LiveChannel>): List<String> =
        listOf("全部") + channels.map { it.group }.distinct().sorted()

    /**
     * 构造直播页左侧分组列表：
     * 顺序为「全部」→（「我的自定义」+ 若有多条自定义源则按单源展开「自定义 · 源名」）→「可播放」→ 其余常规分组。
     */
    fun buildSidebarGroups(channels: List<LiveChannel>): List<String> {
        val out = ArrayList<String>()
        out += "全部"
        val customChannels = channels.filter { it.isCustom }
        if (customChannels.isNotEmpty()) {
            out += GROUP_CUSTOM_ALL
            val distinctSources = customChannels.map { it.source.trim() }.filter { it.isNotBlank() }.distinct()
            if (distinctSources.size > 1) {
                distinctSources.forEach { src ->
                    val label = if (src.startsWith(CUSTOM_GROUP_PREFIX)) src else "$CUSTOM_GROUP_PREFIX$src"
                    if (label !in out) out += label
                }
            }
        }
        out += LiveSpeedTester.GROUP_PLAYABLE
        channels.map { it.group }.distinct().sorted().forEach { g ->
            if (g !in out) out += g
        }
        return out
    }

    /** 按分组名筛选当前展示的频道列表（支持「我的自定义」与「自定义 · 源名」独立分组）。 */
    fun filterByGroup(
        channels: List<LiveChannel>,
        group: String,
        playableChannels: List<LiveChannel>,
    ): List<LiveChannel> = when {
        group == "全部" -> channels
        group == GROUP_CUSTOM_ALL -> channels.filter { it.isCustom }
        group == LiveSpeedTester.GROUP_PLAYABLE -> playableChannels
        group.startsWith(CUSTOM_GROUP_PREFIX) -> {
            val rawSrc = group.removePrefix(CUSTOM_GROUP_PREFIX)
            channels.filter {
                it.isCustom && (it.source.trim() == rawSrc || it.source.trim() == group)
            }
        }
        else -> channels.filter { it.group == group }
    }
}
