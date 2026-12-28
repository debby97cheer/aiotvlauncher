# AioTVLauncher 功能插件开发指南（Plugin SDK v1）

`aiotvlauncher` 采用**极简底座 + 按需功能插件**架构：主包默认仅保留「应用桌面、影视、我的、商店、设置」与全屏 Media3 播放器，其余垂直频道（动漫、直播、音乐、B站、阅读等）以及社区自定义频道均可通过功能插件动态扩展。

## 1. 为什么采用纯 Android View 契约？

Jetpack Compose 的编译器 ABI 强绑定 Compose 版本，跨 APK 直接暴露 `@Composable` 在宿主升级后会引发 `NoSuchMethodError`。因此 `plugin-sdk` 刻意保持**零 Compose 依赖**，只暴露稳定的 Kotlin / Android `View` 接口与 `AioHostContext` 桥接，确保一次编译长期兼容。

## 2. 快速开发一个新 Tab 插件

### Step 1：引入 `:plugin-sdk`（compileOnly）

```kotlin
dependencies {
    compileOnly(project(":plugin-sdk"))
}
```

### Step 2：实现 `AioFeaturePlugin`

```kotlin
package com.example.demoplugin

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest

class DemoTabPlugin : AioFeaturePlugin {
    override val id = "com.example.demo"
    override val tabLabel = "示例"
    override val version = "1.0.0"
    override val author = "YourName"
    override val description = "演示如何在 AioTVLauncher 中扩展独立顶栏 Tab 并复用宿主全屏播放器"

    override fun createView(context: Context, host: AioHostContext): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B0F17"))

            addView(TextView(context).apply {
                text = "你好，这是独立动态加载的功能插件！"
                textSize = 20f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })

            addView(Button(context).apply {
                text = "调用宿主 Media3 播放器播放测试流"
                isFocusable = true
                setOnClickListener {
                    host.openPlayer(
                        AioPlayRequest(
                            title = "插件测试视频",
                            url = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                            isLive = false,
                        )
                    )
                }
            })
        }
    }
}
```

### Step 3：添加插件清单 `src/main/assets/aiotv-plugin.json`

```json
{
  "id": "com.example.demo",
  "tabLabel": "示例",
  "entryClass": "com.example.demoplugin.DemoTabPlugin",
  "version": "1.0.0",
  "author": "YourName",
  "description": "演示如何在 AioTVLauncher 中扩展独立顶栏 Tab",
  "minApiVersion": 1
}
```

### Step 4：打包并安装到设备

1. 编译生成普通 `.apk`（也可重命名为 `.aiotv-plug`）；
2. 放到电视/平板的 `/sdcard/NextTV/plugins/` 目录，或在「设置 → 界面与桌面 → 功能插件」点击 **从 URL 安装插件** / **重新扫描目录**；
3. 安装后顶栏立即出现你的新 Tab，遥控器与触屏均可直接切入使用，并共享宿主的 Media3 全屏播放器、持久化存储与代理环境。
