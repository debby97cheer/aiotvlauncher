package com.aiotvlauncher.ui.components

import androidx.compose.foundation.border
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.aiotvlauncher.data.remote.RemoteInputHub
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * TV 输入浮层：展示框 + 操作按钮 + **内置软键盘**（中文拼音 / 英文 / 符号）+ **扫码远程输入**。
 *
 * 为什么不用系统 IME（Gboard）：TV 镜像里的 Gboard 只认遥控器方向键，触摸注入无效，
 * 弹出后还会把窗口顶得重排、盖住按钮。自绘键盘让触摸点击、遥控器方向键 + 确认键、
 * 实体键盘三种输入走同一套焦点系统，输入直接写状态。
 *
 * 长文本（订阅地址、JSON、多行配置）在电视上敲太痛苦，所以键盘顶部提供
 * 「手机输入」：扫二维码后手机浏览器打开输入页，编辑完点发送，文本直接落到这个框里。
 */
@Composable
fun TextInputPanel(
    title: String,
    hint: String,
    label: String,
    initial: String,
    /**
     * 是否打开即全选。不传（null）时按初始值智能判断：
     * - `http://` / `https://` 这类**输入模板**、以及空值 → 不全选，光标在末尾，
     *   已输入的前缀持续可见、可以继续往下敲（订阅地址就是这个场景）；
     * - 已有的完整值（改地址、改关键词）→ 全选，保持「替换」语义，
     *   且输入框现在会画出选区高亮，用户看得见是整段选中，不会误以为被清空。
     * 调用方也可显式传 true/false 覆盖。
     */
    selectAllOnOpen: Boolean? = null,
    multiLine: Boolean = false,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val context = LocalContext.current
    // 打开即全选：搜索框回填上次关键词时，直接打就把旧内容覆盖掉
    val selectAll = selectAllOnOpen ?: (
        initial.isNotBlank() && initial.trim() !in setOf("http://", "https://")
    )
    // rememberSaveable：配置变更 / Activity 重建 / 父级短暂移除组合时，已输入的
    // 长链接不会退回初始值。TextFieldValue.Saver 会把 text + selection 一起存下来。
    var value by rememberSaveable(
        stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver,
    ) {
        mutableStateOf(
            androidx.compose.ui.text.input.TextFieldValue(
                initial,
                selection = if (selectAll) {
                    androidx.compose.ui.text.TextRange(0, initial.length)
                } else {
                    androidx.compose.ui.text.TextRange(initial.length)
                },
            )
        )
    }
    /** 大写开关：点一下持续大写，再点恢复小写（URL 里的路径常需要连续大写）。 */
    var shift by rememberSaveable { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(true) }
    var remoteOpen by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(KeyMode.EN) }
    var pinyinInput by remember { mutableStateOf("") }
    var candPage by remember { mutableStateOf(0) }
    var engineReady by remember { mutableStateOf(false) }
    val firstKeyFocus = remember { FocusRequester() }

    // 登记到 App 壳层：浮层打开期间收起顶栏，避免浮层顶部与 Tab 胶囊叠在一起
    DisposableEffect(Unit) {
        InputPanelHub.open()
        onDispose { InputPanelHub.close() }
    }

    // 拼音表是 assets 里的小文件，第一次打开键盘时加载（词库有 11 万行，放 IO 线程解析）
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PinyinEngine.load(context) }
        engineReady = PinyinEngine.ready()
    }

    // 候选列表：拼音串或词库就绪状态一变就重算；翻页状态跟着拼音串重置
    val candidates = remember(pinyinInput, engineReady) {
        if (engineReady && pinyinInput.isNotEmpty()) PinyinEngine.candidates(pinyinInput, limit = 400)
        else emptyList()
    }
    LaunchedEffect(pinyinInput) { candPage = 0 }
    val pageItems = candidates.drop(candPage * CAND_PAGE_SIZE).take(CAND_PAGE_SIZE)

    fun insertText(text: String) {
        val start = value.selection.min.coerceIn(0, value.text.length)
        val end = value.selection.max.coerceIn(0, value.text.length)
        val sb = StringBuilder(value.text).replace(start, end, text)
        value = androidx.compose.ui.text.input.TextFieldValue(
            sb.toString(),
            selection = androidx.compose.ui.text.TextRange(start + text.length),
        )
    }

    fun backspace() {
        val start = value.selection.min.coerceIn(0, value.text.length)
        val end = value.selection.max.coerceIn(0, value.text.length)
        value = when {
            start != end -> androidx.compose.ui.text.input.TextFieldValue(
                StringBuilder(value.text).delete(start, end).toString(),
                selection = androidx.compose.ui.text.TextRange(start),
            )
            start > 0 -> androidx.compose.ui.text.input.TextFieldValue(
                StringBuilder(value.text).delete(start - 1, start).toString(),
                selection = androidx.compose.ui.text.TextRange(start - 1),
            )
            else -> value
        }
    }

    fun typeChar(ch: String, upper: Boolean = shift) {
        if (mode == KeyMode.CN && ch.length == 1 && ch[0] in 'a'..'z') {
            pinyinInput += ch
        } else {
            insertText(if (upper) ch.uppercase() else ch)
        }
    }

    /** 选拼音候选词：把当前拼音串整体替换成汉字。空格/回车默认取第一个候选。 */
    fun commitCandidate(hanzi: String) {
        insertText(hanzi)
        pinyinInput = ""
    }

    fun commitDefault() {
        val first = pageItems.firstOrNull() ?: candidates.firstOrNull()
        commitCandidate(first ?: pinyinInput)
    }

    BackHandler {
        when {
            remoteOpen -> {
                RemoteInputHub.stop("已关闭扫码输入")
                remoteOpen = false
            }
            pinyinInput.isNotEmpty() -> pinyinInput = ""
            showKeyboard -> showKeyboard = false
            else -> onDismiss()
        }
    }

    LaunchedEffect(showKeyboard, remoteOpen) {
        if (showKeyboard && !remoteOpen) {
            // 首帧立抢 + 200ms 二次兜底，解决 Dialog 刚弹出时前几百毫秒遥控器焦点未就位的问题
            androidx.compose.runtime.withFrameNanos {}
            runCatching { firstKeyFocus.requestFocus() }
            delay(200)
            runCatching { firstKeyFocus.requestFocus() }
        }
    }

    // 扫码面板打开时启动服务
    LaunchedEffect(remoteOpen) {
        if (remoteOpen) RemoteInputHub.start(context)
    }

    // 手机提交上来就填进输入框
    LaunchedEffect(remoteOpen) {
        while (remoteOpen) {
            val text = RemoteInputHub.consume()
            if (text != null) {
                insertText(text)
            }
            delay(200)
        }
    }

    // 系统输入法：面板自己画键盘（TV 必需），但手机上系统输入法打字更快。
    // 做法是藏一个 1dp 的真实输入框，点按钮时把焦点给它再调起 IME，
    // 用户打的字直接写回同一个 value，两种输入方式共享一份文本。
    val imeFocus = remember { FocusRequester() }
    val imeController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            // 必须关掉默认宽度：否则 Dialog 会被限成一个小窗，自定义 720dp 无效
            usePlatformDefaultWidth = false,
            // 点外面不关闭：TV 上误触很多，输入到一半关掉最烦人
            dismissOnClickOutside = false,
        ),
    ) {
    Box(
        Modifier
            .fillMaxSize()
            // 遮罩只压暗一点点：原 0xE6 几乎全黑，浮层下面什么都看不见，
            // 用户分不清"这是浮窗还是切页了"。现在保留背景可见性，浮窗感才出来。
            .background(Color(0x99000000))
            // 实体键盘直通（原生 keycode，Compose Key 常量编码与实机注入对不上）
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                if (ev.type != androidx.compose.ui.input.key.KeyEventType.KeyUp) {
                    false
                } else when (native.keyCode) {
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (pinyinInput.isNotEmpty()) commitDefault()
                        else if (multiLine) insertText("\n")
                        else onSubmit(value.text)
                        true
                    }
                    KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> {
                        if (pinyinInput.isNotEmpty()) pinyinInput = pinyinInput.dropLast(1) else backspace()
                        true
                    }
                    KeyEvent.KEYCODE_SPACE -> {
                        if (mode == KeyMode.CN && pinyinInput.isNotEmpty()) commitDefault()
                        else insertText(" ")
                        true
                    }
                    in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                        val c = 'a' + native.keyCode - KeyEvent.KEYCODE_A
                        val caps = shift ||
                            (native.metaState and KeyEvent.META_SHIFT_ON) != 0
                        if (caps && mode != KeyMode.CN) insertText(c.uppercaseChar().toString())
                        else typeChar(c.toString())
                        true
                    }
                    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                        // 中文候选态下数字键 = 直选当前页第 N 个候选
                        val digit = native.keyCode - KeyEvent.KEYCODE_0
                        val pick = if (digit == 0) 10 else digit
                        if (mode == KeyMode.CN && pinyinInput.isNotEmpty()) {
                            val ch = pageItems.getOrNull(pick - 1)
                            if (ch != null) { commitCandidate(ch); true }
                            else { typeChar(digit.toString()); true }
                        } else {
                            typeChar(digit.toString()); true
                        }
                    }
                    else -> {
                        // 其余所有可打印字符一律按 Shift 后的 unicodeChar 直通：
                        // 设置页要输 URL / JSON，`:` `/` `?` `{` `}` `=` `&` 一个都不能吞。
                        // 之前只映射了 PERIOD / MINUS，所以「http://…」被过滤成
                        // 「http10.0.2.28001doubansearchqq」——这是硬伤。
                        val ch = native.unicodeChar
                        if (ch != 0) {
                            val s = String(Character.toChars(ch))
                            if (s.all { it.code in 0x20..0x7e || it.code > 0xa0 }) {
                                // 字母仍走拼音通道（中文模式），其余直接插入
                                if (mode == KeyMode.CN && s.length == 1 && s[0] in 'a'..'z') {
                                    typeChar(s)
                                } else {
                                    insertText(s)
                                }
                                true
                            } else false
                        } else false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // 浮窗化：不再铺满宽度，改为固定宽度的居中卡片（带边框 + 阴影感）。
        //
        // 原来的问题（用户截图里很直观）：面板占满 92% 宽、贴着屏幕底部，
        // 键盘一直露在外面，看起来像"整页被换成了输入页"而不是"在设置页上弹了个框"。
        // 现在：
        // - 宽度收到 720dp，居中，四周留出背景
        // - 高度按内容自适应（键盘收起后就是个紧凑对话框）
        // - 加描边，视觉上明确"浮"在页面之上
        Column(
            Modifier
                .widthIn(max = 720.dp)
                // 手机竖屏（360dp 宽）上 0.78 只剩 280dp，26 键一行基本挤成一团；
                // 窄屏放到 0.94，电视仍是 0.78（两侧留背景，浮窗感更清楚）。
                .fillMaxWidth(if (Metrics.compact()) 0.94f else 0.78f)
                // 竖屏高度通常只有 640dp，620 的封顶会顶到状态栏，窄屏收到 520 并保留滚动。
                // 横屏手机只有 360dp 高：写死 520 会让面板高出视口，键盘下半截被切掉
                // （用户截图里 a/s/d/f 那一行贴底、下面还有内容但看不到）。
                // 这里按**当前屏幕高度**收敛，配合 verticalScroll 保证一定能滚到最后一行。
                .heightIn(
                    max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp - 24)
                        .coerceAtMost(if (Metrics.compact()) 520 else 620).dp,
                )
                .background(Color(0xFF16161A), RoundedCornerShape(18.dp))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(18.dp))
                .padding(22.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Palette.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(10.dp))
                if (remoteOpen) StatusChip(RemoteInputHub.state)
                Spacer(Modifier.weight(1f))
                SmallGhost(if (remoteOpen) "收起扫码" else "手机输入") { remoteOpen = !remoteOpen }
            }
            Spacer(Modifier.height(6.dp))
            Text(hint, color = Palette.TextSecondary, fontSize = 12.sp, lineHeight = 18.sp)

            if (remoteOpen) {
                Spacer(Modifier.height(12.dp))
                RemotePanel(
                    onRegenerate = {
                        RemoteInputHub.stop("重新生成中")
                        RemoteInputHub.start(context)
                    },
                    onClose = {
                        RemoteInputHub.stop("已关闭扫码输入")
                        remoteOpen = false
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            // 输入显示框（只读展示，光标由键盘输入推进）
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0x0DFFFFFF), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                val text = value.text
                Column {
                    // 只读展示，但把「选区」和「插入点」画出来：全选时能看到高亮段，
                    // 默认（不全选）时末尾有个光标，用户明确知道新字符会追加在 http:// 后面。
                    val display = if (text.isEmpty()) label else text
                    val selStart = value.selection.min.coerceIn(0, display.length)
                    val selEnd = value.selection.max.coerceIn(0, display.length)
                    val annotated = androidx.compose.ui.text.buildAnnotatedString {
                        append(display)
                        if (selEnd > selStart) {
                            addStyle(
                                androidx.compose.ui.text.SpanStyle(background = Color(0x664ADE80)),
                                selStart, selEnd,
                            )
                        }
                        if (text.isNotEmpty() && selStart == selEnd) {
                            val cursorAt = length
                            append("▏")
                            addStyle(
                                androidx.compose.ui.text.SpanStyle(color = Palette.Accent),
                                cursorAt, length,
                            )
                        }
                    }
                    Text(
                        annotated,
                        color = if (text.isEmpty()) Palette.TextMuted else Palette.TextPrimary,
                        fontSize = 15.sp,
                        maxLines = if (multiLine) 5 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (mode == KeyMode.CN || pinyinInput.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (pinyinInput.isEmpty()) "中文模式：按字母输入拼音" else "拼音：$pinyinInput",
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            // 拼音候选栏（放在滚动容器里也可以点：每个 KeyButton 都是独立焦点块）。
            // 支持翻页：‹ › 换页，数字键 1–9 / 0 直选当前页候选，遥控器少按几下。
            //
            // 高度固定：候选区在中文模式下**始终占位**（无候选时显示提示语）。
            // 之前只有输入了拼音才出现候选行，每敲一个字母键盘就整体上下跳一格，
            // 鼠标点击会点偏（实测踩过），遥控器焦点也会跳。
            if (mode == KeyMode.CN) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    if (candidates.isEmpty()) {
                        Text(
                            when {
                                pinyinInput.isEmpty() -> "中文模式：敲字母出拼音候选"
                                PinyinEngine.ready() -> "没有匹配候选，按空格把拼音原样插入"
                                else -> "拼音表未加载，先按英文输入"
                            },
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.align(Alignment.CenterStart),
                        )
                    } else {
                        Column {
                            val pageCount = (candidates.size + CAND_PAGE_SIZE - 1) / CAND_PAGE_SIZE
                            val boundedPage = candPage.coerceIn(0, pageCount - 1)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (pageCount > 1) {
                                    KeyButton(label = "‹", modifier = Modifier.width(46.dp)) {
                                        candPage = (boundedPage - 1).coerceAtLeast(0)
                                    }
                                }
                                // 固定 8 个槽位：候选少于 8 个时后面留空，不让单个候选撑满整行
                                pageItems.forEachIndexed { index, ch ->
                                    KeyButton(
                                        label = "${index + 1} $ch",
                                        modifier = Modifier.weight(1f),
                                    ) { commitCandidate(ch) }
                                }
                                repeat((CAND_PAGE_SIZE - pageItems.size).coerceAtLeast(0)) {
                                    Spacer(Modifier.weight(1f))
                                }
                                if (pageCount > 1) {
                                    KeyButton(label = "›", modifier = Modifier.width(46.dp)) {
                                        candPage = (boundedPage + 1).coerceAtMost(pageCount - 1)
                                    }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (pageCount > 1) {
                                        "候选 ${candidates.size} 个 · 第 ${boundedPage + 1}/$pageCount 页 · 数字键直选"
                                    } else {
                                        "候选 ${candidates.size} 个 · 数字键直选"
                                    },
                                    color = Palette.TextMuted,
                                    fontSize = 10.sp,
                                )
                                Spacer(Modifier.width(10.dp))
                                SmallGhost("清拼音") { pinyinInput = "" }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton("保存", primary = true) { onSubmit(value.text) }
                PanelButton("取消") { onDismiss() }
                PanelButton(if (showKeyboard) "收键盘" else "键盘") { showKeyboard = !showKeyboard }
                // 手机/平板：直接叫系统输入法，比在遥控器键盘上一个字母一个字母点快得多
                PanelButton("系统输入法") {
                    runCatching { imeFocus.requestFocus() }
                    runCatching { imeController?.show() }
                    showKeyboard = false
                }
                Spacer(Modifier.weight(1f))
                PanelButton("清空") { value = androidx.compose.ui.text.input.TextFieldValue("") }
            }

            // 1dp 的隐藏输入框：只承担"承接系统输入法"的职责
            androidx.compose.foundation.text.BasicTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0.01f)
                    .focusRequester(imeFocus),
            )

            if (showKeyboard) {
                Spacer(Modifier.height(14.dp))
                TvKeyboard(
                    mode = mode,
                    shift = shift,
                    onShiftChange = { shift = it },
                    onModeChange = {
                        mode = it
                        pinyinInput = ""
                    },
                    firstKeyFocus = firstKeyFocus,
                    onChar = { ch -> typeChar(ch) },
                    onBackspace = {
                        if (pinyinInput.isNotEmpty()) pinyinInput = pinyinInput.dropLast(1) else backspace()
                    },
                    onSpace = {
                        if (mode == KeyMode.CN && pinyinInput.isNotEmpty()) commitDefault()
                        else insertText(" ")
                    },
                    onDone = {
                        if (pinyinInput.isNotEmpty()) commitDefault() else showKeyboard = false
                    },
                )
            }
        }
    }
    }
}

private enum class KeyMode { EN, CN, SYM }

/** 候选栏每页显示的候选数（数字键 1–9、0 直选，最多 10 个）。 */
private const val CAND_PAGE_SIZE = 8

@Composable
private fun RemotePanel(
    onRegenerate: () -> Unit,
    onClose: () -> Unit,
) {
    val state = RemoteInputHub.state
    val message = RemoteInputHub.message
    val url = RemoteInputHub.url

    Column(
        Modifier
            .fillMaxWidth()
            .background(Color(0x1AFFFFFF), RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (url.isNotBlank() && state != RemoteInputHub.State.ERROR) {
                QrImage(url, size = 128.dp)
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    when (state) {
                        RemoteInputHub.State.IDLE -> "扫码服务未启动"
                        RemoteInputHub.State.STARTING -> "正在启动服务…"
                        RemoteInputHub.State.WAITING -> "用手机相机或微信扫这个码"
                        RemoteInputHub.State.CONNECTED -> "手机已连接，在手机上输入即可"
                        RemoteInputHub.State.RECEIVED -> "已接收，内容已填入输入框"
                        RemoteInputHub.State.ERROR -> "扫码输入不可用"
                    },
                    color = Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    message.ifBlank { "手机与电视需连同一个 Wi-Fi" },
                    color = if (state == RemoteInputHub.State.ERROR) Color(0xFFFF9C9C) else Palette.TextMuted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                if (url.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        url,
                        color = Palette.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallGhost("重新生成", onRegenerate)
                    SmallGhost("关闭", onClose)
                }
            }
        }
    }
}

@Composable
private fun StatusChip(state: RemoteInputHub.State) {
    val (text, color) = when (state) {
        RemoteInputHub.State.WAITING -> "等待扫码" to Color(0xFFFFC46B)
        RemoteInputHub.State.CONNECTED -> "手机已连接" to Color(0xFF8FE0AB)
        RemoteInputHub.State.RECEIVED -> "已接收" to Color(0xFF8FE0AB)
        RemoteInputHub.State.ERROR -> "扫码失败" to Color(0xFFFF9C9C)
        RemoteInputHub.State.STARTING -> "启动中" to Palette.TextMuted
        RemoteInputHub.State.IDLE -> "未启动" to Palette.TextMuted
    }
    Box(
        Modifier
            .background(Color(0x14FFFFFF), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(text, color = color, fontSize = 10.sp)
    }
}

/** 二维码：zxing 生成位图后交给 Compose 画。 */
@Composable
private fun QrImage(content: String, size: androidx.compose.ui.unit.Dp) {
    val bitmap = remember(content) {
        runCatching {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 512, 512, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    pixels[y * w + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { setPixels(pixels, 0, w, 0, 0, w, h) }
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "扫码输入二维码",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size)
                .background(Color.White, RoundedCornerShape(8.dp))
                .padding(6.dp),
        )
    }
}

/**
 * 内置 TV 软键盘：英文 / 中文（拼音）/ 符号三种模式，底部功能行。
 * 每个键都是 FocusableTile：鼠标可点，遥控器方向键走焦点、确认键输入。
 */
@Composable
private fun TvKeyboard(
    mode: KeyMode,
    shift: Boolean,
    onShiftChange: (Boolean) -> Unit,
    onModeChange: (KeyMode) -> Unit,
    firstKeyFocus: FocusRequester,
    onChar: (String) -> Unit,
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onDone: () -> Unit,
) {
    // 数字键**常驻**在字母行上方：订阅地址里 IP、端口、分辨率、年份都要数字，
    // 以前只有符号页有数字，输 URL 时要来回切两三次（用户实测抱怨）。
    val numberRow = "1234567890"

    // 符号页：把之前缺的高频特殊字符补齐。
    // 旧符号页只有 "1234567890:" / "-/_?=&#%@" / ".,(){}[]'\""，
    // 「+」「*」「|」「~」「;」「!」「$」「<>」「^」「\」全都敲不出来，
    // 而正则、密码、JSONPath、查询串里这些字符一个都不少见。
    val rows = when (mode) {
        KeyMode.EN, KeyMode.CN -> listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        KeyMode.SYM -> listOf(
            "1234567890+",
            "-*/_=&#%|~",
            ".,(){}[]:;!$",
            "'\"?<>^`\\",
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // 符号页的第一行本身就是数字（末尾还多了「+」），不再重复铺一条
        if (mode != KeyMode.SYM) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                numberRow.forEach { ch ->
                    KeyButton(label = ch.toString(), modifier = Modifier.weight(1f)) {
                        onChar(ch.toString())
                    }
                }
            }
        }

        rows.forEachIndexed { index, rowText ->
            val lastRow = index == rows.lastIndex
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                if (lastRow) {
                    KeyButton(
                        label = if (mode == KeyMode.SYM) "Abc" else "符号",
                        modifier = Modifier.weight(1.5f),
                    ) {
                        onModeChange(if (mode == KeyMode.SYM) KeyMode.EN else KeyMode.SYM)
                    }
                }
                rowText.forEachIndexed { i, ch ->
                    KeyButton(
                        label = if (shift && mode != KeyMode.SYM && ch.isLetter()) ch.uppercase() else ch.toString(),
                        modifier = Modifier.weight(1f),
                        // 焦点默认落在第一排第一个字母键上（数字排在它上面，但不抢初始焦点）
                        focusRequester = if (index == 0 && i == 0) firstKeyFocus else null,
                    ) { onChar(ch.toString()) }
                }
                if (lastRow) {
                    KeyButton(label = "⌫", modifier = Modifier.weight(1.5f)) { onBackspace() }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            KeyButton(
                label = if (mode == KeyMode.CN) "中/EN" else "中",
                modifier = Modifier.weight(1f),
            ) {
                onModeChange(if (mode == KeyMode.CN) KeyMode.EN else KeyMode.CN)
            }
            KeyButton(
                label = if (shift) "⇧ 大写" else "⇧ 小写",
                modifier = Modifier.weight(1.2f),
                primary = shift,
            ) { onShiftChange(!shift) }
            KeyButton(label = "空格", modifier = Modifier.weight(2.4f)) { onSpace() }
            KeyButton(label = "完成", modifier = Modifier.weight(1.2f), primary = true) { onDone() }
        }
    }
}

@Composable
private fun KeyButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier.then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
        corner = 8.dp,
        focusedScale = 1.06f,
        baseColor = if (primary) Palette.TextPrimary else Color(0x14FFFFFF),
        focusedColor = if (primary) Palette.TextPrimary else Color(0x33FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Box(Modifier.fillMaxWidth().padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = if (primary) Palette.Ink else Palette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun PanelButton(
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    FocusableTile(
        corner = 10.dp,
        focusedScale = 1.04f,
        baseColor = if (primary) Palette.TextPrimary else Palette.Glass,
        focusedColor = if (primary) Palette.TextPrimary else Palette.GlassStrong,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (primary) Palette.Ink else Palette.TextPrimary,
            fontSize = 14.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun SmallGhost(label: String, onClick: () -> Unit) {
    FocusableTile(
        corner = 8.dp,
        focusedScale = 1.04f,
        baseColor = Color(0x1FFFFFFF),
        focusedColor = Color(0x38FFFFFF),
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = Palette.TextPrimary,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}
