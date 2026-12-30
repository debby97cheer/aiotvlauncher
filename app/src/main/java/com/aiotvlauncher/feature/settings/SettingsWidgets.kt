package com.aiotvlauncher.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.data.parse.ParseRepository
import com.aiotvlauncher.data.prefs.PlayerPrefs
import com.aiotvlauncher.data.providers.EpgRepository
import com.aiotvlauncher.data.providers.FnOsProvider
import com.aiotvlauncher.data.providers.LiveRepository
import com.aiotvlauncher.data.providers.ProviderHub
import com.aiotvlauncher.data.ext.ExtensionHub
import com.aiotvlauncher.data.ext.ExtensionLoader
import com.aiotvlauncher.data.js.JsRuntime
import com.aiotvlauncher.data.spider.SpiderHub
import com.aiotvlauncher.data.spider.SpiderLoader
import com.aiotvlauncher.data.tmdb.Douban
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.feature.media.SmallButton
import com.aiotvlauncher.feature.media.SubscribeHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.AppNav
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 设置页共用的小组件：分组标题、设置行、主题色点、说明文字。
 * 拆出来是因为三个设置文件都要用；放在某个页面文件里会形成"页面互相 import"。
 */

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text,
        color = Palette.TextSecondary,
        fontSize = 13.sp,
        modifier = Modifier.padding(bottom = 10.dp),
    )
}

@Composable
internal fun SettingRow(
    label: String,
    value: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val row: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = Palette.TextPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
            if (value != null) {
                Spacer(Modifier.width(24.dp))
                Text(
                    value,
                    color = Palette.TextMuted,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(max = 380.dp),
                )
            }
            if (onClick != null) {
                Spacer(Modifier.width(12.dp))
                Text("›", color = Palette.TextMuted, fontSize = 16.sp)
            }
        }
    }

    if (onClick != null) {
        FocusableTile(
            modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
            corner = 12.dp,
            focusedScale = 1.0f,
            baseColor = Palette.Glass,
            focusedColor = Palette.FocusGreenSoft,
            borderColor = Color.Transparent,
            focusedBorderColor = Palette.FocusGreen,
            onClick = onClick,
            content = { row() },
        )
    } else {
        Box(
            modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.Glass)
        ) {
            row()
        }
    }
}

@Composable
internal fun ThemeDot(label: String, color: Color, selected: Boolean) {
    Row(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(if (selected) Color(0x1FFFFFFF) else Color(0x0FFFFFFF))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            color = if (selected) Palette.TextPrimary else Palette.TextSecondary,
            fontSize = 13.sp,
        )
    }
}

@Composable
internal fun Caption(text: String) {
    Text(
        text = text,
        color = Palette.TextMuted,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        modifier = Modifier.padding(top = 8.dp).fillMaxWidth().widthIn(max = 820.dp),
    )
}

/**
 * 设置页通用三列卡片网格：
 * - 大屏/电视端按 3 列紧凑展示（每行等宽，尾行自动补齐占位保持卡片对齐），大幅减少遥控器上下翻页；
 * - 手机/窄屏自动回落为 1 列避免挤压截断。
 */
@Composable
internal fun <T> ThreeColGrid(
    items: List<T>,
    columns: Int = if (com.aiotvlauncher.ui.theme.Metrics.compact()) 1 else 3,
    horizontalGap: androidx.compose.ui.unit.Dp = 8.dp,
    verticalGap: androidx.compose.ui.unit.Dp = 8.dp,
    itemContent: @Composable (T) -> Unit,
) {
    if (items.isEmpty()) return
    val cols = columns.coerceAtLeast(1)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(verticalGap),
    ) {
        items.chunked(cols).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(horizontalGap),
                verticalAlignment = Alignment.Top,
            ) {
                rowItems.forEach { item ->
                    Box(Modifier.weight(1f)) {
                        itemContent(item)
                    }
                }
                repeat(cols - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}
