package com.aiotvlauncher.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette

@Composable
fun PlaceholderScreen(
    title: String,
    subtitle: String,
    notes: List<String>,
    modifier: Modifier = Modifier,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = Metrics.pagePad(), vertical = 28.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, color = Palette.TextPrimary)
        Spacer(Modifier.height(6.dp))
        Text(subtitle, color = Palette.TextSecondary, fontSize = 15.sp)
        Spacer(Modifier.height(22.dp))
        GlassPanel(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.TopStart) {
                Column {
                    notes.forEach { note ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(Palette.Accent)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(note, color = Palette.TextSecondary, fontSize = 15.sp)
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                }
            }
        }
    }
}
