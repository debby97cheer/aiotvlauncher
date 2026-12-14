package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.aiotvlauncher.data.cache.CacheBucket
import com.aiotvlauncher.data.cache.CacheManager
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.GlassPanel
import com.aiotvlauncher.ui.theme.Palette

/**
 * 设置 → 缓存管理。
 *
 * 按影视 / 音乐 / 短剧 / B站 / 阅读分开统计，另加一项「公共图片缓存」（封面跨模块共用）。
 * 每一项都能单独清，也能一键清空。
 *
 * **只清缓存**：不动阅读进度、书签、收藏、播放记录、导入的书、下载的剧集与登录态。
 * 每次清理前都弹确认，写清楚这次会删什么、不会删什么。
 */
@Composable
fun CacheScreen() {
    val context = LocalContext.current
    var buckets by remember { mutableStateOf(CacheManager.scan(context)) }
    var result by remember { mutableStateOf<String?>(null) }
    /** null = 没有弹窗；"all" = 一键清空；其余是具体分类 key。 */
    var confirmKey by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        buckets = CacheManager.scan(context)
    }

    val total = buckets.sumOf { it.bytes }
    val target: CacheBucket? = confirmKey?.let { k -> buckets.firstOrNull { it.key == k } }

    // 注意：不要在这里再套 verticalScroll —— 设置页右侧内容区本身已是可滚动容器，
    // 嵌套滚动会让内层收到无限高度约束，直接抛
    // "Vertically scrollable component was measured with an infinity maximum height constraints"（实测崩过）。
    // 也不要用 fillMaxSize：父级高度不设限，用 fillMaxWidth + 自然高度。
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("缓存管理", color = Palette.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(12.dp))
            Text("合计 ${CacheManager.fmt(total)}", color = Palette.TextMuted, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            SmallButton("重新扫描") {
                refresh()
                result = null
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "只清理缓存文件。阅读进度、书签、收藏、播放记录、导入的书、下载的剧集和登录状态都不会被删除。",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            lineHeight = 16.sp,
        )
        Spacer(Modifier.height(12.dp))

        buckets.forEach { bucket ->
            FocusableTile(
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                corner = 12.dp,
                focusedScale = 1.01f,
                baseColor = Color(0x0DFFFFFF),
                focusedColor = Palette.SurfaceFocus,
                borderColor = Palette.Hairline,
                focusedBorderColor = Palette.FocusGreen,
                onClick = { if (bucket.hasContent) confirmKey = bucket.key },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            bucket.label,
                            color = Palette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(bucket.detail, color = Palette.TextMuted, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        if (bucket.hasContent) CacheManager.fmt(bucket.bytes) else "—",
                        color = if (bucket.hasContent) Palette.TextSecondary else Palette.TextMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        if (bucket.hasContent) "清理" else "无需清理",
                        color = if (bucket.hasContent) Palette.Warm else Palette.TextMuted,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(Color(0x14FFFFFF), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("一键清空所有缓存") { confirmKey = "all" }
            Spacer(Modifier.width(12.dp))
            Text(
                "会清掉上面全部 ${buckets.count { it.hasContent }} 项，共 ${CacheManager.fmt(total)}",
                color = Palette.TextMuted,
                fontSize = 11.sp,
            )
        }

        result?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = Palette.Accent, fontSize = 12.sp)
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "说明：影视 / B站 / 音乐的内容是接口直连，本身不产生磁盘缓存；" +
                "它们的封面、海报统一走「公共图片缓存」，清掉后重新加载会重新下载，不影响功能。",
            color = Palette.TextMuted,
            fontSize = 11.sp,
            lineHeight = 16.sp,
        )
    }

    // 确认弹窗：单类清理与一键清空共用
    if (confirmKey != null) {
        val isAll = confirmKey == "all"
        Dialog(onDismissRequest = { confirmKey = null }) {
            GlassPanel(
                modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 480.dp),
                corner = 16.dp,
                color = Color(0xFF16161B),
                borderColor = Palette.Hairline,
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text(
                        if (isAll) "清空所有缓存？" else "清理「${target?.label ?: ""}」缓存？",
                        color = Palette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (isAll)
                            "将清掉合计 ${CacheManager.fmt(total)} 的缓存文件。阅读进度、书签、收藏、" +
                                "播放记录、导入的书、下载的剧集和登录状态都会保留。"
                        else
                            "${target?.detail.orEmpty()}\n\n只删除这一类缓存，不影响其它分类和你的数据。",
                        color = Palette.TextMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("取消") { confirmKey = null }
                        SmallButton(if (isAll) "确认清空" else "确认清理") {
                            if (isAll) {
                                val before = total
                                CacheManager.clearAll(context)
                                result = "已清空全部缓存，释放约 ${CacheManager.fmt(before)}"
                            } else {
                                val b = target
                                if (b != null) {
                                    val before = b.bytes
                                    b.clear()
                                    result = "已清理「${b.label}」，释放约 ${CacheManager.fmt(before)}"
                                }
                            }
                            confirmKey = null
                            refresh()
                        }
                    }
                }
            }
        }
    }
}
