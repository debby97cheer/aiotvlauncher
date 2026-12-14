package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.reader.ReaderHub
import com.aiotvlauncher.data.reader.ln.LnRepo
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置 → 内容源 → **轻小说扩展**（LNReader 生态）。
 *
 * 与「扩展插件」页同构：一个仓库地址 + 插件列表 + 一键安装。
 * 区别是分发物是 `.js`（不是 dex），装完不是出现在影视源里，而是**书源**里多一条，
 * 走阅读页的搜索 / 目录 / 正文那条链路（见 [com.aiotvlauncher.data.reader.ln.LnReaderSource]）。
 */
@Composable
fun LnRepoPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var repoPanel by remember { mutableStateOf(false) }
    var searchPanel by remember { mutableStateOf(false) }
    var repo by remember { mutableStateOf(LnRepo.repoUrl(context)) }
    var keyword by remember { mutableStateOf("") }
    var chineseOnly by remember { mutableStateOf(true) }
    var page by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        LnRepo.loadInstalled(context)
        if (LnRepo.items.isEmpty()) LnRepo.refresh(context)
    }
    // 筛选条件一变就回第一页，避免停在一个已经空掉的页上
    LaunchedEffect(keyword, chineseOnly) { page = 0 }

    val shown = LnRepo.items.filter { item ->
        (!chineseOnly || item.chinese) &&
            (keyword.isBlank() || item.name.contains(keyword, true) || item.site.contains(keyword, true))
    }
    // 官方仓有几百条：一次全渲染会把进页面拖慢，也和扩展插件页一样只画当前页
    val pageCount = ((shown.size + LN_PAGE_SIZE - 1) / LN_PAGE_SIZE).coerceAtLeast(1)
    val currentPage = page.coerceIn(0, pageCount - 1)
    val pageItems = shown.drop(currentPage * LN_PAGE_SIZE).take(LN_PAGE_SIZE)

    SectionLabel("LNReader 扩展仓库")
    Caption(
        "LNReader 的轻小说插件（JS）。装好的扩展会出现在「书源」列表里，" +
            "可在阅读页直接搜索、看目录、读正文。"
    )
    SettingRow("仓库地址", repo.substringAfter("://").take(56)) { repoPanel = true }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SmallButton(if (LnRepo.loading) "刷新中…" else "刷新列表") {
            if (!LnRepo.loading) scope.launch { LnRepo.refresh(context) }
        }
        SmallButton(if (chineseOnly) "只看中文 · 开" else "只看中文 · 关") {
            chineseOnly = !chineseOnly
        }
        SmallButton(if (keyword.isBlank()) "搜索" else "搜索：$keyword") { searchPanel = true }
        if (keyword.isNotBlank()) {
            SmallButton("清除搜索") { keyword = "" }
        }
        SmallButton("恢复官方仓库") {
            LnRepo.saveRepo(context, LnRepo.DEFAULT_REPO)
            repo = LnRepo.DEFAULT_REPO
            scope.launch { LnRepo.refresh(context) }
        }
    }

    LnRepo.error?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = Color(0xFFFF9C9C), fontSize = 12.sp, lineHeight = 17.sp)
    }
    LnRepo.notice?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = Palette.Accent, fontSize = 12.sp, lineHeight = 17.sp)
    }

    Spacer(Modifier.height(14.dp))
    SectionLabel("插件（${shown.size} / ${LnRepo.items.size} 个 · 已装 ${LnRepo.installed.size} 个）")

    if (LnRepo.items.isEmpty() && !LnRepo.loading) {
        Caption("还没有列表。点上面的「刷新列表」。")
    }
    if (LnRepo.items.isNotEmpty() && shown.isEmpty()) {
        Caption("没有匹配的插件。试试关掉「只看中文」或清掉关键词。")
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "第 ${currentPage + 1}/$pageCount 页 · 共 ${shown.size} 条 · 每页 $LN_PAGE_SIZE 条",
            color = Palette.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.width(12.dp))
        SmallButton("‹ 上一页") { if (currentPage > 0) page = currentPage - 1 }
        Spacer(Modifier.width(6.dp))
        SmallButton("下一页 ›") { if (currentPage < pageCount - 1) page = currentPage + 1 }
    }
    Spacer(Modifier.height(8.dp))

    // 行本身**不进焦点树**：以前外层套了 FocusableTile(onClick = {})，
    // 遥控器焦点停在整行上、确认键没反应，行内的「安装」永远选不中（真机实测）。
    // 现在只有「安装 / 移除」按钮是可聚焦目标。
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pageItems.forEach { p ->
            val installed = LnRepo.isInstalled(context, p.id)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.Glass)
                    .border(1.dp, Color(0x14FFFFFF), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        p.name + if (p.version.isNotBlank()) "  v${p.version}" else "",
                        color = Palette.TextPrimary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(
                            p.lang.takeIf { it.isNotBlank() },
                            p.site.takeIf { it.isNotBlank() }?.substringAfter("://")?.take(40),
                        ).joinToString(" · ").ifBlank { p.url.substringAfter("://").take(60) },
                        color = Palette.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                if (LnRepo.busy == p.id) {
                    Text("安装中…", color = Palette.Accent, fontSize = 12.sp)
                } else if (installed) {
                    SmallButton("移除") { LnRepo.remove(context, p.id) }
                } else {
                    SmallButton("安装") {
                        scope.launch { LnRepo.install(context, p) }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionLabel("已安装（${LnRepo.installed.size}）")
    if (LnRepo.installed.isEmpty()) {
        Caption("还没装。上面的列表里点「安装」，装好后在「书源」页把它设为当前源即可。")
    } else {
        Caption(
            "在「书源」页可以看到这些源。插件是纯 JS，跑在应用内的 JS 运行时里，不需要另装解释器。"
        )
        Spacer(Modifier.height(6.dp))
        LnRepo.installed.forEach { p ->
            SettingRow(
                p.name,
                listOfNotNull(
                    p.lang.takeIf { it.isNotBlank() },
                    p.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                    "书源键 ln:${p.id}",
                ).joinToString(" · "),
            ) {
                LnRepo.remove(context, p.id)
                ReaderHub.syncLnSources(context)
            }
        }
    }

    if (repoPanel) {
        TextInputPanel(
            title = "LNReader 仓库地址",
            hint = "填 plugins.min.json 的地址。官方仓库：" + LnRepo.DEFAULT_REPO,
            label = "仓库地址",
            initial = repo,
            onDismiss = { repoPanel = false },
            onSubmit = { v ->
                repoPanel = false
                repo = v
                LnRepo.saveRepo(context, v)
                scope.launch { LnRepo.refresh(context) }
            },
        )
    }

    if (searchPanel) {
        TextInputPanel(
            title = "筛选插件",
            hint = "按插件名或站点域名过滤，例如「linovel」「69shu」。",
            label = "关键词",
            initial = keyword,
            onDismiss = { searchPanel = false },
            onSubmit = { v ->
                searchPanel = false
                keyword = v.trim()
            },
        )
    }
}

/** 列表分页：官方仓几百条，一次全渲染会让设置页明显掉帧。 */
private const val LN_PAGE_SIZE = 40
