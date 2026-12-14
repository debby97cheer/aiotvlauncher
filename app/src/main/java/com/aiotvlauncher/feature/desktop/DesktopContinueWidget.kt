package com.aiotvlauncher.feature.desktop

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.HomeViewModel
import app.orchard.tv.Overlay
import app.orchard.tv.settings.AerialSettings
import coil.compose.AsyncImage
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.db.PlayHistoryEntity
import com.aiotvlauncher.data.db.PlayLinkCache
import com.aiotvlauncher.data.desktop.DesktopContinuePrefs
import com.aiotvlauncher.data.desktop.DesktopContinuePrefs.WidgetPos
import com.aiotvlauncher.data.desktop.DesktopMusicPrefs
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.library.DirectPlay
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.feature.search.SearchHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.shell.HomeTab
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.math.roundToInt

/** 红果本地观看进度轻量结构（直接解析 `native-library-v1` 的 `progress` JSON，无需跨模块耦合 `:hongguo-core`）。 */
data class HongguoProgressEntry(
    val seriesId: String,
    val title: String,
    val cover: String?,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val updatedAt: Long,
)

/** 桌面「继续观看」统一条目：聚合影视 / 动漫 / 短剧 / 红果四条线的最近观看记录。 */
data class DesktopContinueItem(
    val id: String,
    val title: String,
    val poster: String?,
    val categoryLabel: String,
    val sourceKind: SourceKind,
    val rawId: String,
    val lineIndex: Int,
    val episodeIndex: Int,
    val episodeLabel: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
) {
    enum class SourceKind { VIDEO, ANIME, DRAMA, HONGGUO }

    val progressFraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    val subtitle: String
        get() = buildString {
            if (episodeLabel.isNotBlank()) append(episodeLabel)
            else if (episodeIndex > 0 || sourceKind == SourceKind.DRAMA || sourceKind == SourceKind.HONGGUO || sourceKind == SourceKind.ANIME) {
                append("第${episodeIndex + 1}集")
            }
            if (positionMs > 0L) {
                if (isNotEmpty()) append(" · ")
                append(DesktopMusicPrefs.formatTime(positionMs))
            }
            if (isEmpty()) append("继续播放")
        }
}

/** 纯函数聚合器（便于单元测试）：把 Room 播放历史与红果本地观看记录合并去重、按时间倒序输出。 */
internal object DesktopContinueCatalog {

    private val ALLOWED_KINDS = setOf(MediaKind.VIDEO.name, MediaKind.DRAMA.name)

    fun merge(
        roomHistory: List<PlayHistoryEntity>,
        hongguoHistory: List<HongguoProgressEntry>,
        limit: Int = 8,
    ): List<DesktopContinueItem> {
        val byDedupKey = LinkedHashMap<String, DesktopContinueItem>()

        fun offer(dedupKey: String, item: DesktopContinueItem) {
            val existing = byDedupKey[dedupKey]
            if (existing == null || item.updatedAt > existing.updatedAt) {
                byDedupKey[dedupKey] = item
            }
        }

        for (h in roomHistory) {
            if (h.title.isBlank()) continue
            if (h.kind !in ALLOWED_KINDS) continue
            val isAnime = h.itemId.startsWith("anime:")
            val isDrama = h.kind == MediaKind.DRAMA.name || h.itemId.startsWith("drama:")
            val (cat, srcKind, rawId, dedupKey) = when {
                isDrama -> {
                    val sid = h.itemId.removePrefix("drama:")
                    Quad("短剧", DesktopContinueItem.SourceKind.DRAMA, sid, "drama:$sid")
                }
                isAnime -> {
                    val aid = h.itemId.removePrefix("anime:")
                    Quad("动漫", DesktopContinueItem.SourceKind.ANIME, h.itemId, "anime:$aid")
                }
                else -> {
                    Quad("影视", DesktopContinueItem.SourceKind.VIDEO, h.itemId, "video:${h.itemId}")
                }
            }
            val resumePos = if (h.finished) 0L else h.positionMs.coerceAtLeast(0L)
            offer(
                dedupKey,
                DesktopContinueItem(
                    id = dedupKey,
                    title = h.title,
                    poster = h.poster,
                    categoryLabel = cat,
                    sourceKind = srcKind,
                    rawId = rawId,
                    lineIndex = h.lineIndex.coerceAtLeast(0),
                    episodeIndex = h.episodeIndex.coerceAtLeast(0),
                    episodeLabel = h.episodeName.orEmpty().trim(),
                    positionMs = resumePos,
                    durationMs = h.durationMs.coerceAtLeast(0L),
                    updatedAt = h.updatedAt,
                ),
            )
        }

        for (p in hongguoHistory) {
            if (p.seriesId.isBlank() || p.title.isBlank()) continue
            val dedupKey = "drama:${p.seriesId}"
            val resumePos = if (p.completed) 0L else p.positionMs.coerceAtLeast(0L)
            offer(
                dedupKey,
                DesktopContinueItem(
                    id = "hongguo:${p.seriesId}",
                    title = p.title,
                    poster = p.cover?.takeIf { it.isNotBlank() },
                    categoryLabel = "红果",
                    sourceKind = DesktopContinueItem.SourceKind.HONGGUO,
                    rawId = p.seriesId,
                    lineIndex = 0,
                    episodeIndex = p.episodeIndex.coerceAtLeast(0),
                    episodeLabel = "第${p.episodeIndex + 1}集",
                    positionMs = resumePos,
                    durationMs = p.durationMs.coerceAtLeast(0L),
                    updatedAt = p.updatedAt,
                ),
            )
        }

        return byDedupKey.values
            .sortedByDescending { it.updatedAt }
            .take(limit)
    }

    private data class Quad(
        val cat: String,
        val kind: DesktopContinueItem.SourceKind,
        val rawId: String,
        val dedupKey: String,
    )

    /** 后台线程安全读取红果原生本地观看记录（`native-library-v1` 的 `progress` JSON 数组）。 */
    fun readHongguoHistory(context: Context): List<HongguoProgressEntry> = runCatching {
        val prefs = context.applicationContext.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
        parseHongguoProgressJson(prefs.getString("progress", null))
    }.getOrDefault(emptyList())

    internal fun parseHongguoProgressJson(raw: String?): List<HongguoProgressEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val s = o.optJSONObject("series") ?: return@mapNotNull null
                val id = s.optString("id").trim()
                val title = s.optString("title").trim()
                if (id.isBlank() || title.isBlank()) return@mapNotNull null
                HongguoProgressEntry(
                    seriesId = id,
                    title = title,
                    cover = s.optString("cover").ifBlank { null },
                    episodeIndex = o.optInt("episodeIndex", 0).coerceAtLeast(0),
                    positionMs = o.optLong("position", 0L).coerceAtLeast(0L),
                    durationMs = o.optLong("duration", 0L).coerceAtLeast(0L),
                    completed = o.optBoolean("completed", false),
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * 应用页「桌面继续观看模块」（完全透明 + 随应用滚动与时钟同步隐藏 + 点击直接起播）。
 *
 * - 统一聚合「影视 / 动漫 / 短剧 / 红果」的最近观看记录，按观看时间倒序排列；
 * - 点击任意卡片**直接跳转播放**：
 *   - 影视 / 动漫命中 [PlayLinkCache] 零等待直接拉起全屏播放器续播上次分集与进度，未命中时自动回退直播搜源；
 *   - 短剧 / 红果通过 [DirectPlay.playDrama] 直接解析对应集数并从断点起播；
 * - 与时钟和桌面音乐模块一致：完全透明、随滚动自动隐藏、支持遥控器「移」原地拖动/触屏拖拽/一键隐藏。
 */
@Composable
fun BoxScope.DesktopContinueWidget(vm: HomeViewModel) {
    if (!DesktopContinuePrefs.visible) return
    if (vm.screensaverVisible || vm.overlay != Overlay.None) return

    var moveMode by remember { mutableStateOf(false) }
    if (!moveMode && vm.headerAlpha <= 0.02f) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val isPortrait = config.screenHeightDp > config.screenWidthDp
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        DesktopContinuePrefs.init(context)
        PlayLinkCache.init(context)
    }

    // 实时订阅 Room 影视/动漫/短剧历史，同时在回到桌面或关闭播放器时刷新红果本地历史
    val historyFlow = remember { LibraryStore.observeHistory(30) }
    val roomHistory by (historyFlow?.collectAsState(initial = emptyList())
        ?: remember { mutableStateOf(emptyList()) })
    var hongguoHistory by remember { mutableStateOf<List<HongguoProgressEntry>>(emptyList()) }
    var launchingId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(vm.resumed, PlaybackHub.request) {
        if (vm.resumed && PlaybackHub.request == null) {
            hongguoHistory = withContext(Dispatchers.IO) {
                DesktopContinueCatalog.readHongguoHistory(context)
            }
        }
    }

    val items = remember(roomHistory, hongguoHistory) {
        DesktopContinueCatalog.merge(roomHistory, hongguoHistory, limit = 8)
    }

    var originX by remember { mutableStateOf(0f) }
    var originY by remember { mutableStateOf(0f) }
    val moveFocus = remember { FocusRequester() }

    LaunchedEffect(moveMode) {
        if (moveMode) runCatching { moveFocus.requestFocus() }
    }

    BackHandler(enabled = moveMode) {
        DesktopContinuePrefs.restoreOffset(originX, originY)
        moveMode = false
    }

    val clockPos = AerialSettings.clockPos
    val clockRight = clockPos.atEnd
    val clockBottom = clockPos.atBottom

    val baseAlignment = when (DesktopContinuePrefs.pos) {
        WidgetPos.HEADER_RIGHT -> when {
            isPortrait -> Alignment.TopCenter
            clockRight && clockBottom -> Alignment.BottomStart
            clockRight -> Alignment.TopStart
            clockBottom -> Alignment.BottomEnd
            else -> Alignment.TopEnd
        }
        WidgetPos.BESIDE_CLOCK -> when {
            isPortrait -> Alignment.TopCenter
            clockRight && clockBottom -> Alignment.BottomEnd
            clockRight -> Alignment.TopEnd
            clockBottom -> Alignment.BottomStart
            else -> Alignment.TopStart
        }
        WidgetPos.TOP_LEFT -> Alignment.TopStart
        WidgetPos.TOP_RIGHT -> Alignment.TopEnd
        WidgetPos.BOTTOM_LEFT -> Alignment.BottomStart
        WidgetPos.BOTTOM_RIGHT -> Alignment.BottomEnd
    }

    val basePadding = when (DesktopContinuePrefs.pos) {
        WidgetPos.HEADER_RIGHT -> when {
            isPortrait -> Modifier.padding(top = 248.dp, start = 14.dp, end = 14.dp)
            clockRight && clockBottom -> Modifier.padding(start = 32.dp, bottom = 200.dp)
            clockRight -> Modifier.padding(start = 32.dp, top = 88.dp)
            clockBottom -> Modifier.padding(end = 32.dp, bottom = 200.dp)
            else -> Modifier.padding(end = 32.dp, top = 88.dp)
        }
        WidgetPos.BESIDE_CLOCK -> when {
            isPortrait -> Modifier.padding(top = 248.dp, start = 14.dp, end = 14.dp)
            clockRight -> Modifier.padding(end = 312.dp, top = 194.dp)
            else -> Modifier.padding(start = 312.dp, top = 194.dp)
        }
        WidgetPos.TOP_LEFT -> Modifier.padding(start = 32.dp, top = 82.dp)
        WidgetPos.TOP_RIGHT -> Modifier.padding(end = 32.dp, top = 82.dp)
        WidgetPos.BOTTOM_LEFT -> Modifier.padding(start = 32.dp, bottom = 36.dp)
        WidgetPos.BOTTOM_RIGHT -> Modifier.padding(end = 32.dp, bottom = 36.dp)
    }

    fun launchDirect(item: DesktopContinueItem) {
        if (launchingId != null) return
        when (item.sourceKind) {
            DesktopContinueItem.SourceKind.DRAMA,
            DesktopContinueItem.SourceKind.HONGGUO,
            -> {
                launchingId = item.id
                scope.launch {
                    val r = DirectPlay.playDrama(
                        context = context,
                        seriesId = item.rawId,
                        title = item.title,
                        cover = item.poster,
                        desc = null,
                        overrideEpIndex = item.episodeIndex,
                        overrideResumeMs = item.positionMs,
                    )
                    launchingId = null
                    r.exceptionOrNull()?.let { e ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                "继续播放失败：${e.message ?: "请检查网络或片源"}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
            }
            DesktopContinueItem.SourceKind.VIDEO,
            DesktopContinueItem.SourceKind.ANIME,
            -> {
                val cached = PlayLinkCache.entryFor(item.rawId)
                if (cached != null && cached.lines.isNotEmpty()) {
                    val lineIdx = item.lineIndex.coerceIn(0, cached.lines.lastIndex)
                    val epIdx = item.episodeIndex.coerceIn(0, cached.lines[lineIdx].episodes.lastIndex)
                    PlaybackHub.open(
                        PlaybackHub.Request(
                            title = item.title,
                            overview = null,
                            backdrop = item.poster,
                            lines = cached.lines,
                            lineIndex = lineIdx,
                            episodeIndex = epIdx,
                            headers = cached.headers,
                            libraryId = item.rawId,
                            kind = MediaKind.VIDEO,
                            resumeFromMs = item.positionMs,
                        )
                    )
                } else {
                    val cmsId = item.rawId.removePrefix("cms:")
                    SearchHub.open(
                        CmsApi.Item(
                            id = cmsId,
                            name = item.title,
                            pic = item.poster,
                            remarks = null,
                            year = null,
                            area = null,
                            typeName = item.categoryLabel,
                            desc = null,
                            lines = emptyList(),
                        ),
                        playDirect = true,
                    )
                    AppNav.pendingTab = HomeTab.MEDIA
                }
            }
        }
    }

    val shape = RoundedCornerShape(14.dp)
    val textShadow = remember {
        Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 6f)
    }

    Box(
        modifier = Modifier
            .align(baseAlignment)
            .then(basePadding)
            .offset {
                IntOffset(
                    x = with(density) { DesktopContinuePrefs.offsetX.dp.roundToPx() },
                    y = with(density) { DesktopContinuePrefs.offsetY.dp.roundToPx() } -
                        if (moveMode) 0 else vm.headerScrollPx.roundToInt(),
                )
            }
            .graphicsLayer {
                alpha = if (moveMode) 1f else vm.headerAlpha
            }
            .then(
                if (isPortrait) Modifier.fillMaxWidth().widthIn(max = 312.dp)
                else Modifier.width(306.dp)
            )
            // 完全透明且不做外层 clip，避免圆形焦点框放大时边缘被裁切
            .background(Color.Transparent)
            .then(
                if (moveMode) Modifier.border(2.dp, Palette.FocusGreen, shape) else Modifier
            )
            .pointerInput(density) {
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        DesktopContinuePrefs.dragBy(
                            dxDp = dragAmount.x / density.density,
                            dyDp = dragAmount.y / density.density,
                        )
                    },
                    onDragEnd = { DesktopContinuePrefs.commitDrag() },
                    onDragCancel = { DesktopContinuePrefs.commitDrag() },
                )
            }
            .padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            // 顶部极简透明标题栏 + 原地移动 / 隐藏微按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (items.isEmpty()) "继续观看" else "继续观看 · ${items.size}",
                    color = Color(0xE6FFFFFF),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = TextStyle(shadow = textShadow),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DesktopCircleIconButton(
                        description = if (moveMode) "保存位置" else "移动继续观看模块",
                        buttonSize = 24.dp,
                        active = moveMode,
                        modifier = Modifier
                            .focusRequester(moveFocus)
                            .onPreviewKeyEvent { ev ->
                                if (!moveMode || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionLeft -> { DesktopContinuePrefs.nudge(-1, 0); true }
                                    Key.DirectionRight -> { DesktopContinuePrefs.nudge(1, 0); true }
                                    Key.DirectionUp -> { DesktopContinuePrefs.nudge(0, -1); true }
                                    Key.DirectionDown -> { DesktopContinuePrefs.nudge(0, 1); true }
                                    Key.Enter, Key.DirectionCenter, Key.NumPadEnter -> {
                                        moveMode = false
                                        true
                                    }
                                    Key.Back, Key.Escape -> {
                                        DesktopContinuePrefs.restoreOffset(originX, originY)
                                        moveMode = false
                                        true
                                    }
                                    else -> false
                                }
                            },
                        onClick = {
                            if (!moveMode) {
                                originX = DesktopContinuePrefs.offsetX
                                originY = DesktopContinuePrefs.offsetY
                                moveMode = true
                            } else {
                                moveMode = false
                            }
                        },
                    ) {
                        DesktopMoveSymbol(confirming = moveMode)
                    }

                    DesktopCircleIconButton(
                        description = "隐藏继续观看模块",
                        buttonSize = 24.dp,
                        onClick = {
                            moveMode = false
                            DesktopContinuePrefs.chooseVisible(false)
                            Toast.makeText(
                                context,
                                "已隐藏继续观看，可在「设置 → 顶部导航」重新显示",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        DesktopCloseSymbol()
                    }
                }
            }

            Spacer(Modifier.height(5.dp))

            if (moveMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Palette.FocusGreenSoft)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "方向键移动 · 确认保存 · 返回取消",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${DesktopContinuePrefs.offsetX.roundToInt()},${DesktopContinuePrefs.offsetY.roundToInt()}",
                        color = Color(0xE6FFFFFF),
                        fontSize = 9.5.sp,
                    )
                }
            } else if (items.isEmpty()) {
                FocusableTile(
                    modifier = Modifier.fillMaxWidth(),
                    corner = 10.dp,
                    focusedScale = 1.02f,
                    baseColor = Color.Transparent,
                    focusedColor = Color(0x22FFFFFF),
                    borderColor = Color.Transparent,
                    focusedBorderColor = Palette.FocusGreen,
                    onClick = { AppNav.pendingTab = HomeTab.MEDIA },
                ) {
                    Text(
                        text = "暂无观看记录 · 看过的影视 / 动漫 / 短剧将在此一键续播",
                        color = Color(0xCCFFFFFF),
                        fontSize = 10.5.sp,
                        style = TextStyle(shadow = textShadow),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                    )
                }
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items, key = { it.id }) { item ->
                        ContinuePosterCard(
                            item = item,
                            loading = launchingId == item.id,
                            shadow = textShadow,
                            onClick = { launchDirect(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinuePosterCard(
    item: DesktopContinueItem,
    loading: Boolean,
    shadow: Shadow,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier.width(92.dp),
        corner = 10.dp,
        focusedScale = 1.05f,
        baseColor = Color.Transparent,
        focusedColor = Color(0x24FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusGreen,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(2.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x2AFFFFFF))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(8.dp)),
            ) {
                if (!item.poster.isNullOrBlank()) {
                    AsyncImage(
                        model = item.poster,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                    )
                }
                // 左上角极简类型标（影视 / 动漫 / 短剧 / 红果）
                Text(
                    text = if (loading) "起播中" else item.categoryLabel,
                    color = Color.White,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0x99000000))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
                // 底部播放进度条
                if (item.progressFraction > 0.01f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(2.5.dp)
                            .background(Color(0x55000000)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(item.progressFraction)
                                .height(2.5.dp)
                                .background(Palette.FocusGreen),
                        )
                    }
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = item.title,
                color = Color.White,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                style = TextStyle(shadow = shadow),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.subtitle,
                color = Color(0xCCFFFFFF),
                fontSize = 9.sp,
                style = TextStyle(shadow = shadow),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
