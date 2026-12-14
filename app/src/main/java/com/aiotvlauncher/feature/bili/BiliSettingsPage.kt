package com.aiotvlauncher.feature.bili

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.imageLoader
import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliAudioQuality
import com.aiotvlauncher.data.bili.BiliCdnMode
import com.aiotvlauncher.data.bili.BiliCoverRatio
import com.aiotvlauncher.data.bili.BiliPlaybackMode
import com.aiotvlauncher.data.bili.BiliQuality
import com.aiotvlauncher.data.bili.BiliRegions
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliVideoCodec
import com.aiotvlauncher.feature.media.SmallButton
import kotlinx.coroutines.launch

private enum class BiliSettingCat(val label: String) {
    APPEARANCE("外观布局"),
    RECOMMEND("推荐过滤"),
    PLAYBACK("播放与 CDN"),
    DANMAKU("弹幕控制"),
    ACCOUNT("账号与缓存"),
}

/**
 * B 站（BiliSail 晴湾架构）设置页：按 BiliSail 划分为 5 个分类页签。
 */
@Composable
fun BiliSettingsPage(
    onBack: () -> Unit,
    onSettingsChanged: () -> Unit,
    editText: (String, String, String, (String) -> Unit) -> Unit,
    onLogin: () -> Unit,
    onSwitchAccount: () -> Unit,
    onProfile: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var cat by remember { mutableStateOf(BiliSettingCat.APPEARANCE) }
    var testResult by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .padding(bottom = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SmallButton("‹ 返回") { onBack() }
                Spacer(Modifier.width(12.dp))
                Text(
                    "BiliSail 晴湾设置",
                    color = Color(0xFFE7E9EB),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            SmallButton("恢复默认") {
                BiliSettings.reset()
                onSettingsChanged()
                testResult = "已恢复 B 站模块默认设置（登录凭证保留）"
            }
        }
        Spacer(Modifier.height(10.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(BiliSettingCat.entries, key = { it.name }) { item ->
                BiliChip(
                    label = item.label,
                    selected = cat == item,
                    onClick = { cat = item },
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        if (testResult != null) {
            Text(
                testResult!!,
                color = BiliColors.Pink,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (cat) {
                BiliSettingCat.APPEARANCE -> {
                    BiliSettingSection("网格与卡片")
                    BiliSettingRow(
                        title = "每行视频卡片列数",
                        value = "${BiliSettings.gridColumns} 列",
                        hint = "推荐流 / 热门 / 搜索 / 收藏网格列数",
                        onClick = {
                            BiliSettings.changeGridColumns(
                                when (BiliSettings.gridColumns) { 3 -> 4; 4 -> 5; 5 -> 6; else -> 3 }
                            )
                            onSettingsChanged()
                        },
                    )
                    BiliSettingRow(
                        title = "卡片封面比例（BiliSail）",
                        value = BiliSettings.coverRatio.label,
                        hint = "16:9 宽屏卡片或 4:3 紧凑桌面风格",
                        onClick = {
                            BiliSettings.changeCoverRatio(BiliSettings.coverRatio.next())
                            onSettingsChanged()
                        },
                    )
                    BiliSettingRow(
                        title = "显示播放/弹幕/时长角标",
                        value = if (BiliSettings.showStats) "显示" else "隐藏",
                        hint = "隐藏后封面画面更干净",
                        onClick = { BiliSettings.changeShowStats(!BiliSettings.showStats) },
                    )
                    BiliSettingRow(
                        title = "进入视频详情默认查看评论区",
                        value = if (BiliSettings.defaultShowComments) "优先评论区" else "优先相关推荐",
                        hint = "控制详情右侧面板进入时的默认页签",
                        onClick = { BiliSettings.changeDefaultShowComments(!BiliSettings.defaultShowComments) },
                    )
                    BiliSettingRow(
                        title = "每次加载数量",
                        value = "${BiliSettings.pageSize} 条",
                        hint = "推荐流与分区列表单页条数",
                        onClick = {
                            BiliSettings.changePageSize(when (BiliSettings.pageSize) { 20 -> 30; 30 -> 40; else -> 20 })
                        },
                    )
                    BiliSettingSection("可见分区分组（至少保留一个）")
                    BiliRegions.recommended.chunked(6).forEach { row ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { region ->
                                BiliToggleChip(
                                    label = region.name,
                                    enabled = region.key in BiliSettings.visibleKeys,
                                    onClick = {
                                        BiliSettings.toggleRegion(region.key, region.key !in BiliSettings.visibleKeys)
                                        onSettingsChanged()
                                    },
                                )
                            }
                        }
                    }
                }

                BiliSettingCat.RECOMMEND -> {
                    BiliSettingSection("BiliSail 推荐流客户端过滤规则")
                    val durOpts = listOf(0L to "不限", 30L to "30 秒以上", 60L to "1 分钟以上", 120L to "2 分钟以上")
                    BiliSettingRow(
                        title = "最短视频时长",
                        value = durOpts.firstOrNull { it.first == BiliSettings.minDurationSec }?.second
                            ?: "${BiliSettings.minDurationSec} 秒+",
                        hint = "自动过滤短视频或极短切片",
                        onClick = {
                            val idx = durOpts.indexOfFirst { it.first == BiliSettings.minDurationSec }.coerceAtLeast(0)
                            BiliSettings.changeMinDurationSec(durOpts[(idx + 1) % durOpts.size].first)
                        },
                    )
                    val viewOpts = listOf(0L to "不限", 100L to "100+ 播放", 1000L to "1000+ 播放", 10000L to "1万+ 播放")
                    BiliSettingRow(
                        title = "最低播放量门槛",
                        value = viewOpts.firstOrNull { it.first == BiliSettings.minPlayCount }?.second
                            ?: "${BiliSettings.minPlayCount}+",
                        hint = "过滤冷门低播放量推荐视频",
                        onClick = {
                            val idx = viewOpts.indexOfFirst { it.first == BiliSettings.minPlayCount }.coerceAtLeast(0)
                            BiliSettings.changeMinPlayCount(viewOpts[(idx + 1) % viewOpts.size].first)
                        },
                    )
                    BiliSettingRow(
                        title = "屏蔽标题 / 分区关键词",
                        value = BiliSettings.filterKeywords.ifBlank { "未设置" },
                        hint = "多个关键词用逗号分隔，命中即从推荐流隐藏",
                        onClick = {
                            editText(
                                "屏蔽推荐关键词",
                                "多个关键词用英文或中文逗号隔开，如：广告,营销号",
                                BiliSettings.filterKeywords,
                            ) { v ->
                                BiliSettings.changeFilterKeywords(v)
                                testResult = "已更新推荐关键词过滤"
                            }
                        },
                    )
                }

                BiliSettingCat.PLAYBACK -> {
                    BiliSettingSection("画质 / 编码 / 音质 / CDN")
                    BiliSettingRow(
                        title = "视频默认清晰度",
                        value = BiliSettings.quality.label,
                        hint = "高于 1080P 自动切换 DASH 音视频分离流",
                        onClick = {
                            val next = BiliQuality.entries[(BiliQuality.entries.indexOf(BiliSettings.quality) + 1) % BiliQuality.entries.size]
                            BiliSettings.changeQuality(next)
                        },
                    )
                    BiliSettingRow(
                        title = "优先视频编码（BiliSail）",
                        value = BiliSettings.videoCodec.label,
                        hint = "老盒子选 H.264/AVC 更稳；平板支持 HEVC/AV1",
                        onClick = { BiliSettings.changeVideoCodec(BiliSettings.videoCodec.next()) },
                    )
                    BiliSettingRow(
                        title = "优先音频音质（BiliSail）",
                        value = BiliSettings.audioQuality.label,
                        hint = "DASH 取流时优先选用的音轨规格",
                        onClick = { BiliSettings.changeAudioQuality(BiliSettings.audioQuality.next()) },
                    )
                    BiliSettingRow(
                        title = "CDN 加速线路选择（BiliSail）",
                        value = BiliSettings.cdnMode.label,
                        hint = "推荐选「优先常规 CDN」避开不稳定的 PCDN/MCDN 节点，或固定云厂商 UPOS 节点",
                        onClick = { BiliSettings.changeCdnMode(BiliSettings.cdnMode.next()) },
                    )
                    BiliSettingSection("播放行为")
                    BiliSettingRow(
                        title = "播放模式",
                        value = BiliSettings.playbackMode.label,
                        hint = "控制多分 P 或连续播放时的结束行为",
                        onClick = { BiliSettings.changePlaybackMode(BiliSettings.playbackMode.next()) },
                    )
                    BiliSettingRow(
                        title = "空降助手（SponsorBlock）",
                        value = if (BiliSettings.sponsorBlockEnabled) "开启提示" else "关闭",
                        hint = "实验性标记赞助/片头片段（无 B 站凭证外发）",
                        onClick = { BiliSettings.changeSponsorBlock(!BiliSettings.sponsorBlockEnabled) },
                    )
                }

                BiliSettingCat.DANMAKU -> {
                    BiliSettingSection("弹幕开关与区域")
                    BiliSettingRow(
                        title = "视频弹幕",
                        value = if (BiliSettings.danmakuEnabled) "开启" else "关闭",
                        onClick = { BiliSettings.changeDanmakuEnabled(!BiliSettings.danmakuEnabled) },
                    )
                    BiliSettingRow(
                        title = "顶部弹幕",
                        value = if (BiliSettings.danmakuTopEnabled) "显示" else "隐藏",
                        onClick = { BiliSettings.changeDanmakuTop(!BiliSettings.danmakuTopEnabled) },
                    )
                    BiliSettingRow(
                        title = "底部弹幕",
                        value = if (BiliSettings.danmakuBottomEnabled) "显示" else "隐藏",
                        onClick = { BiliSettings.changeDanmakuBottom(!BiliSettings.danmakuBottomEnabled) },
                    )
                    BiliSettingRow(
                        title = "屏蔽彩色弹幕",
                        value = if (BiliSettings.danmakuBlockColorful) "已开启（纯白显示）" else "保留原色",
                        onClick = { BiliSettings.changeDanmakuBlockColorful(!BiliSettings.danmakuBlockColorful) },
                    )
                    BiliSettingRow(
                        title = "弹幕显示区域比例",
                        value = "${(BiliSettings.danmakuArea * 100).toInt()}%",
                        onClick = {
                            val opts = listOf(0.25f, 0.5f, 0.75f, 1.0f)
                            val idx = opts.indexOfFirst { kotlin.math.abs(it - BiliSettings.danmakuArea) < 0.08f }.coerceAtLeast(0)
                            BiliSettings.changeDanmakuArea(opts[(idx + 1) % opts.size])
                        },
                    )
                    BiliSettingSection("外观参数")
                    BiliSettingRow(
                        title = "弹幕字号",
                        value = when {
                            BiliSettings.danmakuFontScale < 0.7f -> "小"
                            BiliSettings.danmakuFontScale < 0.88f -> "标准"
                            BiliSettings.danmakuFontScale < 1.05f -> "大"
                            else -> "特大"
                        },
                        onClick = {
                            BiliSettings.changeDanmakuFontScale(
                                when {
                                    BiliSettings.danmakuFontScale < 0.7f -> 0.78f
                                    BiliSettings.danmakuFontScale < 0.88f -> 0.95f
                                    BiliSettings.danmakuFontScale < 1.05f -> 1.15f
                                    else -> 0.65f
                                }
                            )
                        },
                    )
                    BiliSettingRow(
                        title = "弹幕不透明度",
                        value = "${(BiliSettings.danmakuOpacity * 100).toInt()}%",
                        onClick = {
                            BiliSettings.changeDanmakuOpacity(
                                when {
                                    BiliSettings.danmakuOpacity < 0.6f -> 0.75f
                                    BiliSettings.danmakuOpacity < 0.9f -> 1f
                                    else -> 0.5f
                                }
                            )
                        },
                    )
                    BiliSettingRow(
                        title = "同屏弹幕密度与速度",
                        value = "${BiliSettings.danmakuLanes} 轨 / ${BiliSettings.danmakuSpeedMs / 1000}s",
                        onClick = {
                            BiliSettings.changeDanmakuLanes(
                                when { BiliSettings.danmakuLanes <= 4 -> 8; BiliSettings.danmakuLanes <= 8 -> 12; else -> 4 }
                            )
                        },
                    )
                }

                BiliSettingCat.ACCOUNT -> {
                    BiliSettingSection("账号会话")
                    BiliSettingRow(
                        title = "登录状态",
                        value = if (BiliSettings.isLoggedIn)
                            "${BiliSettings.uname.ifBlank { "已登录" }} · UID ${BiliSettings.mid}" else "未登录（点此扫码）",
                        onClick = { if (BiliSettings.isLoggedIn) onProfile() else onLogin() },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton(if (BiliSettings.isLoggedIn) "切换账号 / 重新扫码" else "扫码登录") {
                            if (BiliSettings.isLoggedIn) BiliSettings.logout()
                            onSwitchAccount()
                        }
                        if (BiliSettings.isLoggedIn) {
                            SmallButton("个人空间", onClick = onProfile)
                            SmallButton("退出登录") {
                                BiliSettings.logout()
                                testResult = "已退出登录"
                            }
                        }
                    }
                    BiliSettingSection("访客凭证与缓存维护")
                    BiliSettingRow(
                        title = "手动填写 SESSDATA",
                        value = if (BiliSettings.sessData.isBlank()) "未配置" else "已填 (${BiliSettings.sessData.take(6)}…)",
                        onClick = {
                            editText("手动 SESSDATA", "仅建议无扫码条件时使用，从浏览器 Cookie 复制", BiliSettings.sessData) { v ->
                                BiliSettings.changeSessData(v)
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SmallButton("刷新访客凭证 / 测试连通") {
                            BiliSettings.changeVisitorCookie("")
                            testResult = "正在请求访客凭证并测试热门接口…"
                            scope.launch {
                                testResult = BiliApi.test().fold(
                                    onSuccess = { "正常：$it" },
                                    onFailure = { "异常：${it.message}" },
                                )
                            }
                        }
                        SmallButton("清空图片缓存") {
                            runCatching { context.imageLoader.memoryCache?.clear() }
                            testResult = "已清空内存图片缓存"
                        }
                    }
                }
            }
        }
    }
}
