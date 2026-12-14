package com.aiotvlauncher.feature.live

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aiotvlauncher.data.providers.EpgProgram
import com.aiotvlauncher.data.providers.EpgRepository
import com.aiotvlauncher.data.providers.LiveChannel
import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.providers.LiveRepository
import com.aiotvlauncher.data.providers.ProviderPlayback
import com.aiotvlauncher.data.providers.ProviderStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale
import com.aiotvlauncher.feature.media.InfoChip
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette

/**
 * 直播页：TVBox lives[] / 自定义 M3U → 分组 → 频道 → 线路 → 播放。
 *
 * 与影视页共用同一个播放内核：每条备用线路包成 CmsApi.Line，
 * 播放器里的「线路」切换和失败自动换线都能直接复用。
 */
@Composable
fun LiveScreen(
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
) {
    var channels by remember { mutableStateOf<List<LiveChannel>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    /** 已读完的源数 / 总源数：5 个源并发、每个 12 秒超时，首屏要让人看见"在动"。 */
    var scanned by remember { mutableIntStateOf(0) }
    var sourceTotal by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var group by remember { mutableStateOf("全部") }
    var epgChannel by remember { mutableStateOf<LiveChannel?>(null) }
    /** 正在为哪个频道自动选线（选线期间在标题旁显示一行提示）。 */
    var tuning by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val context = LocalContext.current
    var notice by remember { mutableStateOf<String?>(null) }

    // 启动时从本地磁盘恢复上次已测速结果（重启电视/切 Tab 后已测可用频道仍直接留在「可播放」分组）
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            com.aiotvlauncher.data.providers.LiveSpeedTester.init(context)
        }
    }

    // 开启「空闲测速」时，频道表加载完后自动在后台温和测速剩余未测频道（看视频时自动避让暂停）
    val speedIdleAuto = com.aiotvlauncher.data.providers.LiveSpeedTester.idleAutoTest
    LaunchedEffect(channels, speedIdleAuto) {
        if (channels.isNotEmpty() && speedIdleAuto) {
            com.aiotvlauncher.data.providers.LiveSpeedTester.ensureIdleBackground(channels)
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            kotlinx.coroutines.delay(2800)
            notice = null
        }
    }

    /**
     * 点频道 → 自动选一条可用线路 → 起播。
     * 探测和起播都在协程里，界面先给「正在选线」的即时反馈。
     */
    fun startChannel(channel: LiveChannel, list: List<LiveChannel>) {
        if (!channel.hasPlayableSource) {
            notice = "「${channel.name}」没有可用线路"
            return
        }
        scope.launch {
            tuning = channel.name
            val ref = channel.weboxRef
            if (ref != null && channel.urls.isEmpty()) {
                val resolved = com.aiotvlauncher.data.providers.LiveSpeedTester.cachedWeboxStreams(channel)
                    ?: LiveRepository.resolveWeboxLive(ref)
                tuning = null
                if (resolved.isEmpty()) {
                    notice = "「${channel.name}」暂时没有解析到可用直播流"
                } else {
                    ProviderPlayback.open(
                        channel.name,
                        channel.logo,
                        resolved,
                        live = list,
                        liveIndex = list.indexOfFirst {
                            com.aiotvlauncher.data.providers.LiveSpeedTester.probeKey(it) ==
                                com.aiotvlauncher.data.providers.LiveSpeedTester.probeKey(channel)
                        }.coerceAtLeast(0),
                    )
                }
                return@launch
            }
            val probe = com.aiotvlauncher.data.providers.LiveSpeedTester.resultOf(channel)
            if (probe != null && probe.status == com.aiotvlauncher.data.providers.LiveSpeedTester.Status.PLAYABLE &&
                probe.sortedUrls.isNotEmpty()
            ) {
                tuning = null
                play(channel, 0, list, overrideUrls = probe.sortedUrls)
                return@launch
            }
            val index = pickPlayableLine(channel)
            tuning = null
            play(channel, index, list)
            if (index > 0) notice = "已自动切到第 ${index + 1} 条可用线路"
        }
    }

    val weboxScriptCount = com.aiotvlauncher.data.webox.WeboxStore.scripts.size
    LaunchedEffect(
        reloadKey,
        com.aiotvlauncher.data.providers.BuiltinLiveSources.revision,
        com.aiotvlauncher.data.providers.ProviderHub.liveRevision,
        weboxScriptCount,
    ) {
        loading = true
        error = null
        scanned = 0
        sourceTotal = runCatching {
            LiveRepository.sources().size + LiveRepository.liveWeboxScripts().size
        }.getOrDefault(0)

        // 第一步：只读频道（带进度）。EPG 不再串在这里等，否则频道早就好了，
        // 界面还要再卡一个 20 秒的节目单请求。
        runCatching {
            LiveRepository.load(
                onProgress = { done, _ -> scanned = done },
                // 第一个源读完就先上屏：后面的源慢慢补，用户不用盯着 0 频道干等
                onPartial = { partial ->
                    if (partial.isNotEmpty()) {
                        channels = partial
                        loading = false
                    }
                },
            )
        }
            .onSuccess { channels = it; error = null }
            .onFailure { e ->
                // 切 Tab/重载会让旧的加载协程被取消，取消不是错误：
                // 之前把它写进 error，界面就出现「加载失败：The coroutine scope left the composition」。
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: "直播源加载失败"
            }
        loading = false

        // 第二步：节目单后到后补。失败就只是没有「正在播」，频道照常可用。
        if (channels.isNotEmpty()) {
            runCatching { LiveRepository.loadGuide() }
                .onSuccess { guide ->
                    if (guide.byId.isNotEmpty()) {
                        channels = LiveRepository.applyGuide(channels, guide)
                    }
                }
        }
    }

    val probeMap = com.aiotvlauncher.data.providers.LiveSpeedTester.results
    val probeVersion = probeMap.size + com.aiotvlauncher.data.providers.LiveSpeedTester.doneCount
    val playableChannels = remember(channels, probeVersion) {
        channels
            .mapNotNull { ch ->
                val r = com.aiotvlauncher.data.providers.LiveSpeedTester.resultOf(ch)
                if (r != null && r.status == com.aiotvlauncher.data.providers.LiveSpeedTester.Status.PLAYABLE) {
                    ch to r.bestLatencyMs
                } else null
            }
            .sortedBy { it.second }
            .map { it.first }
    }
    val groups = remember(channels) {
        LiveRepository.buildSidebarGroups(channels)
    }
    if (group !in groups) group = "全部"
    val shown = remember(channels, group, playableChannels) {
        LiveRepository.filterByGroup(channels, group, playableChannels)
    }
    val sources = LiveRepository.sources()
    val breakdown = LiveRepository.sourceBreakdown()
    val subLivesTotalInConfig = com.aiotvlauncher.data.tvbox.TvBoxStore.config?.lives?.size ?: 0
    val includeSubLives = com.aiotvlauncher.data.providers.ProviderHub.includeSubLives
    val tester = com.aiotvlauncher.data.providers.LiveSpeedTester
    val speedRunning = tester.running
    val speedPaused = tester.paused
    val speedIdleMode = tester.idleMode
    val speedYielding = tester.idleYielding
    val speedDone = tester.doneCount
    val speedTotal = tester.totalCount
    val speedRemaining = tester.remainingCount
    val hasTestedAny = probeMap.isNotEmpty()

    BackHandler(enabled = epgChannel != null) {
        epgChannel = null
    }

    val compact = Metrics.compact()
    val headerActions: @Composable () -> Unit = {
        SmallButton(
            when {
                speedRunning -> "暂停测速 $speedDone/$speedTotal"
                speedPaused -> "继续测速 ($speedRemaining)"
                group == tester.GROUP_PLAYABLE -> "测速未测"
                else -> "测速筛选"
            }
        ) {
            when {
                speedRunning -> {
                    tester.pause()
                    notice = "已暂停测速并保存进度（已发现 ${playableChannels.size} 个可播频道），随时可点「继续测速」"
                }
                speedPaused -> {
                    if (tester.resume()) {
                        notice = "已从断点继续测速，剩余 $speedRemaining 个频道"
                    }
                }
                else -> {
                    val targets = if (group == tester.GROUP_PLAYABLE || group == "全部") channels else shown
                    if (targets.isEmpty()) {
                        notice = "当前没有可测速的频道"
                    } else {
                        val summary = tester.startBatch(targets, group, forceRetest = false)
                        notice = when {
                            summary.alreadyAllDone ->
                                "全部 ${summary.skippedPlayable} 个频道均已测通，无需重复测速；如需复测请点「重测全部」"
                            summary.queued == 0 -> "当前没有需要测速的频道"
                            summary.skippedPlayable > 0 ->
                                "跳过 ${summary.skippedPlayable} 个已测可用频道，开始测速剩余 ${summary.queued} 个（可随时暂停或切页后台跑）"
                            else ->
                                "开始并发测速 ${summary.queued} 个频道，可随时暂停或切去其他页后台运行"
                        }
                    }
                }
            }
        }
        if (hasTestedAny && !speedRunning) {
            SmallButton("重测全部") {
                val targets = if (group == tester.GROUP_PLAYABLE || group == "全部") channels else shown
                if (targets.isEmpty()) {
                    notice = "当前没有可测速的频道"
                } else {
                    val summary = tester.startBatch(targets, group, forceRetest = true)
                    notice = "手动全量重测 ${summary.queued} 个频道（含此前已测可用频道）"
                }
            }
        }
        SmallButton(if (speedIdleAuto) "空闲测速：开" else "空闲测速：关") {
            val next = !speedIdleAuto
            tester.setIdleAutoTest(context, next)
            if (next && channels.isNotEmpty()) {
                tester.ensureIdleBackground(channels)
                notice = "已开启后台空闲自动测速（仅测未测频道，看片/看直播时自动避让暂停）"
            } else if (next) {
                notice = "已开启后台空闲自动测速（频道加载完后自动在空闲时温和测速）"
            } else {
                notice = "已关闭后台空闲自动测速"
            }
        }
        if (subLivesTotalInConfig > 0) {
            SmallButton(if (includeSubLives) "订阅lives：开" else "订阅lives：关") {
                val next = !includeSubLives
                com.aiotvlauncher.data.providers.ProviderHub.setIncludeSubLives(context, next)
                notice = if (next) {
                    "已开启加载影视订阅自带直播源（$subLivesTotalInConfig 个）"
                } else {
                    "已关闭影视订阅自带直播源，仅加载自定义直播源"
                }
            }
        }
        SmallButton("刷新") {
            tester.pause()
            reloadKey++
        }
        SmallButton("直播源设置") { onOpenSettings() }
    }

    Column(modifier.fillMaxSize().padding(horizontal = Metrics.pagePad(), vertical = if (compact) 10.dp else 20.dp)) {
        if (compact) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("直播", color = Palette.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                InfoChip("${sources.size} 个源")
                InfoChip("${channels.size} 个频道", strong = true)
                if (playableChannels.isNotEmpty() || speedRunning) {
                    InfoChip("可播 ${playableChannels.size}", strong = true)
                }
                tuning?.let { InfoChip("选线：$it") }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                headerActions()
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("直播", color = Palette.TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(12.dp))
                InfoChip("${sources.size} 个源")
                Spacer(Modifier.width(6.dp))
                InfoChip("${channels.size} 个频道", strong = true)
                if (playableChannels.isNotEmpty() || speedRunning) {
                    Spacer(Modifier.width(6.dp))
                    InfoChip("可播 ${playableChannels.size}", strong = true)
                }
                tuning?.let {
                    Spacer(Modifier.width(6.dp))
                    InfoChip("正在选线：$it")
                }
                Spacer(Modifier.width(12.dp))
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    headerActions()
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                speedRunning && speedYielding ->
                    "后台测速自动避让中（正在播放内容，停止播放后自动恢复 · 已发现 ${playableChannels.size} 个可播频道）。"
                speedRunning ->
                    "正在${if (speedIdleMode) "后台空闲" else "并发"}测速（已完成 $speedDone / $speedTotal · 已发现 ${playableChannels.size} 个可播频道），可随时暂停或切去其他页，进度自动持久化。"
                speedPaused ->
                    "测速已暂停（已完成 $speedDone / $speedTotal · 剩余 $speedRemaining 个待测 · 已保存 ${playableChannels.size} 个可播频道），点「继续测速」接着测。"
                playableChannels.isNotEmpty() ->
                    "来源：自定义 ${breakdown.custom} · 订阅lives ${breakdown.subLives} · WeBox ${breakdown.webox}｜已本地记住 ${playableChannels.size} 个可播频道，点「重测全部」可手动复测。"
                else ->
                    "来源：自定义 ${breakdown.custom} · 订阅lives ${breakdown.subLives} · WeBox ${breakdown.webox}｜自己添加的源可在左侧「我的自定义」单独选中播放；不需要订阅附带频道可点上方「订阅lives：关」。"
            },
            color = Palette.TextSecondary,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(if (compact) 10.dp else 18.dp))

        val channelGridContent: @Composable (Modifier) -> Unit = { gridMod ->
            Box(gridMod) {
                when {
                    loading -> CenteredHint(
                        if (sourceTotal > 0) "正在读取直播源… $scanned/$sourceTotal"
                        else "正在读取直播源…"
                    )
                    error != null -> CenteredHint("加载失败：$error")
                    channels.isEmpty() -> EmptyLive(onOpenSettings)
                    shown.isEmpty() -> CenteredHint(
                        if (group == com.aiotvlauncher.data.providers.LiveSpeedTester.GROUP_PLAYABLE) {
                            if (speedRunning) "正在测速筛选可用频道…（$speedDone / $speedTotal）"
                            else "尚未筛选出可播频道，点击上方「测速筛选」开始检测"
                        } else {
                            "这个分组里没有频道"
                        }
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Fixed(if (compact) 2 else 4),
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
                    ) {
                        items(shown, key = { com.aiotvlauncher.data.providers.LiveSpeedTester.probeKey(it) }) { ch ->
                            val probe = com.aiotvlauncher.data.providers.LiveSpeedTester.resultOf(ch)
                            ChannelCard(ch, probe) {
                                if (!ch.hasPlayableSource) {
                                    notice = "「${ch.name}」没有可用线路"
                                    return@ChannelCard
                                }
                                // 有节目单的频道先进节目单（能看时移回看），否则直接起播
                                if (ch.programs.isNotEmpty()) epgChannel = ch
                                else startChannel(ch, shown)
                            }
                        }
                    }
                }
            }
        }

        if (compact) {
            Column(Modifier.fillMaxSize()) {
                androidx.compose.foundation.lazy.LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(groups) { name ->
                        val selected = name == group
                        val cnt = LiveRepository.filterByGroup(channels, name, playableChannels).size
                        val isCustomGrp = name == LiveRepository.GROUP_CUSTOM_ALL || name.startsWith(LiveRepository.CUSTOM_GROUP_PREFIX)
                        FocusableTile(
                            corner = 14.dp,
                            focusedScale = 1.0f,
                            baseColor = if (selected) Palette.TextPrimary else if (isCustomGrp) Color(0x264ADE80) else Color(0x1FFFFFFF),
                            focusedColor = Color(0x3DFFFFFF),
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = { group = name },
                        ) {
                            Text(
                                "$name ($cnt)",
                                color = if (selected) Palette.Ink else if (isCustomGrp) Palette.FocusGreen else Palette.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (selected || isCustomGrp) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                channelGridContent(Modifier.weight(1f).fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxSize()) {
                // 左：分组
                Column(Modifier.width(200.dp)) {
                    Text("频道分组", color = Palette.TextSecondary, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(groups) { name ->
                            val selected = name == group
                            val isCustomGrp = name == LiveRepository.GROUP_CUSTOM_ALL || name.startsWith(LiveRepository.CUSTOM_GROUP_PREFIX)
                            val cnt = LiveRepository.filterByGroup(channels, name, playableChannels).size
                            FocusableTile(
                                modifier = Modifier.fillMaxWidth(),
                                corner = 10.dp,
                                focusedScale = 1.0f,
                                baseColor = if (selected) Color(0x1FFFFFFF) else if (isCustomGrp) Color(0x144ADE80) else Color.Transparent,
                                focusedColor = Color(0x2BFFFFFF),
                                borderColor = Color.Transparent,
                                focusedBorderColor = Palette.FocusRing,
                                onClick = { group = name },
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        name,
                                        color = when {
                                            selected -> Palette.TextPrimary
                                            isCustomGrp -> Palette.FocusGreen
                                            else -> Palette.TextSecondary
                                        },
                                        fontSize = 14.sp,
                                        fontWeight = if (selected || isCustomGrp) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        cnt.toString(),
                                        color = when {
                                            isCustomGrp -> Palette.FocusGreen
                                            name == com.aiotvlauncher.data.providers.LiveSpeedTester.GROUP_PLAYABLE && playableChannels.isNotEmpty() -> Palette.FocusGreen
                                            else -> Palette.TextMuted
                                        },
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.width(28.dp))

                // 右：频道网格
                channelGridContent(Modifier.weight(1f).fillMaxSize())
            }
        }
    }

    epgChannel?.let { ch ->
        EpgPanel(
            channel = ch,
            onDismiss = { epgChannel = null },
            onPlayLive = {
                epgChannel = null
                startChannel(ch, shown)
            },
            onCatchup = { program ->
                val url = EpgRepository.catchupUrl(ch, program)
                if (url == null) {
                    notice = "「${ch.name}」没有配置时移模板（catchup-source）"
                } else {
                    epgChannel = null
                    ProviderPlayback.open(
                        "${ch.name} · 回看 ${program.title}",
                        ch.logo,
                        listOf(
                            ProviderStream(
                                name = "时移回看 · ${program.title}",
                                url = url,
                                tag = if (url.contains(".m3u8", true)) "HLS" else "直链",
                                note = "由 XMLTV 节目单 + catchup-source 生成",
                                headers = ch.headers,
                            )
                        ),
                    )
                }
            },
        )
    }

    notice?.let { text ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier
                    .padding(bottom = 28.dp)
                    .background(Color(0xF2141417), RoundedCornerShape(12.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(text, color = Palette.TextPrimary, fontSize = 13.sp)
            }
        }
    }
}

/**
 * 起播一个频道：先自动挑一条**能出数据**的线路，再交给播放器。
 *
 * 为什么不弹「选择线路」：普通用户不知道 `xxx.m3u8` 和 `php?id=` 的区别，
 * 三条线里通常只有一条活着，让用户挨个点是纯折磨。
 * 播放器的「线路」浮层仍然保留全部线路，需要手动改的时候随时能改。
 */
private suspend fun pickPlayableLine(channel: LiveChannel): Int = coroutineScope {
    if (channel.urls.size <= 1) return@coroutineScope 0
    // 并发探测、按原顺序取第一个成功的：慢线路不会拖住前面的快线路
    val results = channel.urls.mapIndexed { i, url ->
        async(Dispatchers.IO) {
            i to runCatching { Http.probe(url, 3_500, channel.headers) }.getOrDefault(false)
        }
    }.awaitAll()
    results.filter { it.second }.minByOrNull { it.first }?.first ?: 0
}

private fun play(
    channel: LiveChannel,
    index: Int,
    list: List<LiveChannel>,
    overrideUrls: List<String>? = null,
) {
    val urls = overrideUrls?.takeIf { it.isNotEmpty() } ?: channel.urls
    if (urls.isEmpty()) return
    val streams = urls.mapIndexed { i, url ->
        ProviderStream(
            name = "线路 ${i + 1} · ${url.substringAfter("://").substringBefore('/')}",
            url = url,
            tag = if (url.contains(".m3u8", ignoreCase = true)) "HLS" else "直链",
            note = channel.source,
            headers = channel.headers,
        )
    }
    val safeIdx = index.coerceIn(0, streams.lastIndex)
    // 自动选中的线路排第一，其余作为备用线路留在播放器的线路列表里
    val ordered = streams.drop(safeIdx) + streams.take(safeIdx)
    // 把当前分组整份带进播放器：左右方向键据此换台
    ProviderPlayback.open(
        channel.name,
        channel.logo,
        ordered,
        live = list,
        liveIndex = list.indexOfFirst {
            com.aiotvlauncher.data.providers.LiveSpeedTester.probeKey(it) ==
                com.aiotvlauncher.data.providers.LiveSpeedTester.probeKey(channel)
        }.coerceAtLeast(0),
    )
}

@Composable
private fun ChannelCard(
    channel: LiveChannel,
    probe: com.aiotvlauncher.data.providers.LiveSpeedTester.ChannelResult? = null,
    onClick: () -> Unit,
) {
    val current = channel.programs.firstOrNull { it.isLive }
        ?: channel.programs.firstOrNull { !it.isPast }
    val hhmm = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val dimmed = probe?.status == com.aiotvlauncher.data.providers.LiveSpeedTester.Status.UNPLAYABLE
    FocusableTile(
        modifier = Modifier.fillMaxWidth().height(122.dp),
        corner = 14.dp,
        focusedScale = 1.05f,
        baseColor = if (dimmed) Color(0x0DFFFFFF) else Palette.Glass,
        focusedColor = Palette.GlassStrong,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxSize().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF222228)),
                contentAlignment = Alignment.Center,
            ) {
                if (channel.logo != null) {
                    AsyncImage(
                        model = channel.logo,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(
                        channel.name.take(2),
                        color = Palette.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        channel.name,
                        color = if (dimmed) Palette.TextMuted else Palette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (probe != null && probe.status != com.aiotvlauncher.data.providers.LiveSpeedTester.Status.UNTESTED) {
                        Spacer(Modifier.width(6.dp))
                        val (badgeText, badgeColor) = when (probe.status) {
                            com.aiotvlauncher.data.providers.LiveSpeedTester.Status.PLAYABLE -> {
                                val ms = probe.bestLatencyMs.coerceAtMost(9999L)
                                val c = when {
                                    ms < 600L -> Palette.FocusGreen
                                    ms < 1600L -> Palette.Warm
                                    else -> Color(0xFFFF8A4C)
                                }
                                "${ms}ms" to c
                            }
                            com.aiotvlauncher.data.providers.LiveSpeedTester.Status.TESTING -> "测速中" to Palette.Accent
                            com.aiotvlauncher.data.providers.LiveSpeedTester.Status.UNPLAYABLE -> "不可用" to Palette.TextMuted
                            else -> "" to Palette.TextMuted
                        }
                        if (badgeText.isNotEmpty()) {
                            Text(
                                badgeText,
                                color = badgeColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(5.dp))
                val groupTag = if (channel.isCustom) "自定义 · ${channel.group}" else channel.group
                val lineDesc = when {
                    probe?.status == com.aiotvlauncher.data.providers.LiveSpeedTester.Status.PLAYABLE ->
                        "${probe.okCount}/${probe.totalCount.coerceAtLeast(1)} 线可播 · $groupTag"
                    channel.weboxRef != null && channel.urls.isEmpty() ->
                        "脚本直连 · $groupTag"
                    channel.urls.isEmpty() ->
                        "无可用线路 · $groupTag"
                    else ->
                        "${channel.urls.size} 条线路 · $groupTag"
                }
                Text(
                    lineDesc,
                    color = if (channel.isCustom) Palette.FocusGreen else Palette.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    current?.let { "现在 ${hhmm.format(it.start)} ${it.title}" }
                        ?: if (channel.programs.isNotEmpty()) "暂无当前节目" else "暂无节目单",
                    color = if (current != null) Palette.TextPrimary else Palette.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 节目单浮层：当前节目 + 当天列表；过去节目在配了 catchup-source 时可以时移回看。 */
@Composable
private fun EpgPanel(
    channel: LiveChannel,
    onDismiss: () -> Unit,
    onPlayLive: () -> Unit,
    onCatchup: (EpgProgram) -> Unit,
) {
    BackHandler { onDismiss() }
    // 全屏浮层：先让外壳把 Tab 栏收起，否则"频道详情"的标题会被导航压住
    com.aiotvlauncher.ui.shell.OverlaySignal("live-epg")
    val hhmm = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val programs = channel.programs
    val live = programs.firstOrNull { it.isLive }
    val ratio = live?.let {
        val span = (it.stop - it.start).coerceAtLeast(1L)
        ((System.currentTimeMillis() - it.start).toFloat() / span).coerceIn(0f, 1f)
    } ?: 0f

    Box(
        Modifier.fillMaxSize().background(Color(0xAA000000)),
        contentAlignment = Alignment.Center,
    ) {
        GlassPanel(
            Modifier.fillMaxWidth(0.94f).widthIn(max = 720.dp),
            color = Color(0xFF141417),
        ) {
            Column(Modifier.padding(24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("节目单", color = Palette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(12.dp))
                    Text(channel.name, color = Palette.TextSecondary, fontSize = 14.sp)
                    Spacer(Modifier.weight(1f))
                    SmallButton("关闭") { onDismiss() }
                }
                Spacer(Modifier.height(14.dp))
                if (live != null) {
                    Text("正在播出", color = Palette.TextSecondary, fontSize = 11.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${hhmm.format(live.start)} - ${hhmm.format(live.stop)}  ${live.title}",
                        color = Palette.TextPrimary,
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x33FFFFFF))
                    ) {
                        Box(Modifier.fillMaxWidth(ratio).height(4.dp).background(Palette.Warm))
                    }
                } else {
                    Text("当前没有正在播出的节目", color = Palette.TextSecondary, fontSize = 13.sp)
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "当天节目 ${programs.size} 条 · " +
                        if (channel.catchup != null) "支持时移回看（点已结束节目）" else "该源未提供时移模板",
                    color = Palette.TextMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    Modifier.height(260.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(programs.take(24)) { program ->
                        val replay = program.isPast && channel.catchup != null
                        val label = when {
                            program.isLive -> "正在播出"
                            replay -> "回看"
                            program.isPast -> "已结束"
                            else -> "即将播出"
                        }
                        FocusableTile(
                            modifier = Modifier.fillMaxWidth(),
                            corner = 10.dp,
                            focusedScale = 1.0f,
                            baseColor = if (program.isLive) Color(0x1FFFFFFF) else Palette.Glass,
                            focusedColor = Palette.GlassStrong,
                            borderColor = Color.Transparent,
                            focusedBorderColor = Palette.FocusRing,
                            onClick = {
                                when {
                                    program.isLive -> onPlayLive()
                                    replay -> onCatchup(program)
                                }
                            },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${hhmm.format(program.start)} - ${hhmm.format(program.stop)}",
                                    color = Palette.TextMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.width(108.dp),
                                )
                                Text(
                                    program.title,
                                    color = if (program.isLive) Palette.TextPrimary else Palette.TextSecondary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(10.dp))
                                InfoChip(label, strong = program.isLive || replay)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                SmallButton("直接播放直播") { onPlayLive() }
            }
        }
    }
}

@Composable
private fun EmptyLive(onOpenSettings: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("还没有直播频道", color = Palette.TextPrimary, fontSize = 20.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                "在设置 → 片源接入里填一个 M3U 地址，或订阅带 lives 字段的 TVBox 配置。",
                color = Palette.TextSecondary,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(18.dp))
            SmallButton("去设置") { onOpenSettings() }
        }
    }
}

@Composable
private fun CenteredHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Palette.TextSecondary, fontSize = 14.sp)
    }
}
