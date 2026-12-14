import io

p = 'app/src/main/java/com/aiotvlauncher/feature/apps/AppsScreen.kt'
s = io.open(p, encoding='utf-8').read()

old_start = s.index("    Box(\n        Modifier\n            .width(width)\n            .height(height)\n            .graphicsLayer { rotationZ = if (organize) rotation else 0f }")
old_end = s.index("@Composable\nprivate fun TileContent(")
new = '''    Box(
        Modifier
            .width(width)
            .height(height)
            .graphicsLayer { rotationZ = if (organize) rotation else 0f }
            .then(
                // 白环只给"没有脸"的磁贴（文件夹/信号源）用；有脸的走 AerialTile 自带的外环
                if (face == null) {
                    Modifier.drawWithContent {
                        drawContent()
                        if (tileFocused && style != 1) {
                            val gap = 5.dp.toPx()
                            drawRoundRect(
                                color = Color.White,
                                topLeft = androidx.compose.ui.geometry.Offset(-gap, -gap),
                                size = androidx.compose.ui.geometry.Size(
                                    size.width + gap * 2,
                                    size.height + gap * 2,
                                ),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(17.dp.toPx()),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx()),
                            )
                        }
                    }
                } else Modifier
            )
    ) {
        if (face != null) {
            // ── 方案 2：Aerial 的磁贴（移植 AppTile 的手感）──
            AerialTile(
                back = face.back,
                fore = face.fore,
                plate = face.plate,
                foreScale = face.foreScale,
                width = width,
                height = height,
                focusRequester = requester,
                onFocused = {
                    tileFocused = it
                    if (it) onFocus()
                },
                onClick = onOpen,
                onLongPress = onLong,
            )
        } else {
            FocusableTile(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (onUpAtTop != null) {
                            Modifier.onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp) {
                                    onUpAtTop()
                                    true
                                } else false
                            }
                        } else Modifier
                    )
                    .focusRequester(requester),
                corner = 12.dp,
                focusedScale = focusedScale,
                baseColor = if (style == 2) Color(0x0AFFFFFF) else Color(0xE6FFFFFF),
                focusedColor = if (style == 0) Color(0xFFFFFFFF) else focusedColor,
                borderColor = if (selected) Color.White else Color(0x1FFFFFFF),
                focusedBorderColor = if (style == 1) Color.White else Color.Transparent,
                onFocused = { on ->
                    tileFocused = on
                    if (on) onFocus()
                },
                onClick = onOpen,
                onLongClick = onLong,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TileContent(draft, context, null)
                }
            }
        }

        if (DesktopPrefs.showLabels || DesktopPrefs.labelMode == 1) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xB3000000))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    labelOf(draft, context),
                    color = Color.White,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (draft.id == DeskStore.bootId) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF3FD8C2))
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text("开机", color = Color(0xFF04110F), fontSize = 9.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

'''
s = s[:old_start] + new + s[old_end:]
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('ok')
