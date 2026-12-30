# aiotvlauncher

面向 Android TV、电视盒子、平板与手机的**极简插件化影音桌面**，遥控器与触屏自适应，支持多镜像在线 OTA 更新。

| 项 | 值 |
|---|---|
| 包名 | `com.aiotvlauncher.oss` |
| 系统要求 | Android 5.0+（minSdk 21 / targetSdk 34 / compileSdk 36） |
| 技术栈 | Kotlin · Jetpack Compose · Media3 (ExoPlayer) · Room · OkHttp · QuickJS |
| 插件仓库 | [debby97cheer/aiotv-plugins](https://github.com/debby97cheer/aiotv-plugins) |
| 插件协议 | [插件开发者协议与技术规范（SDK v1）](docs/PLUGIN_DEV.md) |
| 开源协议 | GPL-3.0 |

## 界面预览

| 应用桌面 | B 站（插件） |
|---|---|
| ![应用桌面](screenshots/home.png) | ![B 站](screenshots/bili.png) |

| 红果短剧（插件） | 音乐（插件） |
|---|---|
| ![红果短剧](screenshots/hongguo.png) | ![音乐](screenshots/music.png) |

| 应用商店（插件） | 设置与插件中心 |
|---|---|
| ![应用商店](screenshots/store.png) | ![设置](screenshots/settings.png) |

## 核心架构与功能

- **极简核心底座**：主程序默认仅保留 **应用、影视、我的、设置** 4 个核心 Tab，零预装多余频道与第三方内容源。
- **应用桌面**：Aerial 风格应用宫格、动态航拍/静态壁纸与屏保、透明可移动桌面音乐与继续观看组件、电量状态与可选无障碍桌面守护。
- **影视海报墙与播放器**：支持用户自行配置 TVBox/FongMi 多仓订阅与 TMDB API Key；未填 TMDB Key 时自动获取官方高清剧照（豆瓣缩略图兜底）；内置共享 Media3 全屏播放器（遥控器/触屏手势、实时语音字幕与翻译）。
- **真·外置在线插件生态**：
  - **商店、动漫、电视直播、音乐、B站、A站、抖音、红果短剧、短剧、阅读** 10 大官方功能模块已全部剥离至独立公开插件仓库 [debby97cheer/aiotv-plugins](https://github.com/debby97cheer/aiotv-plugins)。
  - 在 **设置 → 界面与桌面 → 功能插件** 中按需一键在线安装（自动在 GitHub 直连与国内多镜像间切换并校验 SHA-256），随时停用或彻底卸载删除。
  - 顶栏超过 10 个 Tab 自动折叠进「更多 ▾」下拉菜单，支持自定义搜索框基准位置与全屏沉浸式悬浮导航。
- **开放插件开发协议**：提供独立 `:plugin-sdk` 契约与 [docs/PLUGIN_DEV.md](docs/PLUGIN_DEV.md)（含 AI Agent 协作开发模板），支持社区开发者编写独立 `.apk` / `.aiotv-plug` 插件并通过 URL 或自定义 `registry.json` 分发。

## 本地编译

环境要求：JDK 17、Android SDK（compileSdk 36）。

```bash
gradle :app:testDebugUnitTest --no-daemon
gradle :app:assembleRelease --no-daemon
```

## 致谢与参考项目

本项目参考并致谢以下开源项目与组件：

- [pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv) — 电视桌面、航拍壁纸、屏保与桌面守护
- [jycao2/hongguoTV](https://github.com/jycao2/hongguoTV) — 红果短剧原生模块
- [wingedpanther/openshelf](https://github.com/wingedpanther/openshelf) — 开源电视应用商店目录
- [CKopoer/BiliSail](https://github.com/CKopoer/BiliSail) — B 站 WBI 签名、推荐流过滤与非 PCDN 线路策略
- [yangyu2004/myDV](https://github.com/yangyu2004/myDV) — 抖音 Web 签名、扫码配对与滑动预加载架构
- [zbl201054/rad-music](https://github.com/zbl201054/rad-music) — Material Design 3 音乐界面与 B 站音频流设计
- [GrahamZen/izuko-tv](https://github.com/GrahamZen/izuko-tv) / [openAnimeFlow/AnimeFlow](https://github.com/openAnimeFlow/AnimeFlow) — 动漫番剧目录与 Bangumi 浏览交互
- [FongMi/TV](https://github.com/FongMi/TV) — TVBox 多仓订阅与 Spider 运行时协议
- [gedoor/legado](https://github.com/gedoor/legado) — Legado 书源规则规范
- [recloudstream/cloudstream](https://github.com/recloudstream/cloudstream) / [aniyomiorg/aniyomi](https://github.com/aniyomiorg/aniyomi) / [mihonapp/mihon](https://github.com/mihonapp/mihon) — 扩展插件生态协议
- [LNReader/lnreader](https://github.com/LNReader/lnreader) — 轻小说扩展规范
- [lyswhut/lx-music-desktop](https://github.com/lyswhut/lx-music-desktop) — 洛雪（LX-Music v2）自定义音源脚本规范
- [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) / [xxnuo/MTranServer](https://github.com/xxnuo/MTranServer) — 离线语音识别与本地翻译服务
- [androidx/media](https://github.com/androidx/media) · [coil-kt/coil](https://github.com/coil-kt/coil) · [square/okhttp](https://github.com/square/okhttp) — 媒体播放、图片加载与网络层

## 免责声明

本项目仅作为开源桌面、插件基座与本地播放器框架提供，不存储、不分发任何第三方内容源；用户自行导入的任何订阅、脚本或扩展所产生的责任由用户自行承担。

---

<!-- PLUGIN_PROTOCOL_START -->
### AioTVLauncher 插件开发者协议与技术规范（SDK v1）

本文档定义 **AioTVLauncher（v1.3.0+）** 外部功能插件（Feature Plugin）的正式技术协议、打包规范、UI 交互约束与分发标准，既面向人类开发者，也可直接作为上下文提供给 AI Coding Agent（如 Antigravity / Cursor / Claude Code）自动生成可即装即用的插件包。

---

### 1. 架构总览

AioTVLauncher 开源版采用「**极简核心 + 动态外置插件**」架构：

- **主程序底座（Host）**：仅内置核心 Tab（`应用`、`影视`、`我的`、`设置`）、共享 Media3 全屏播放器（`PlaybackHub`）、统一图片加载器（Coil + 防盗链/双栈 DNS）及插件加载引擎（`FeaturePluginManager`）。
- **功能插件（Plugin）**：独立编译为 `.apk` 或 `.aiotv-plug`（标准 ZIP/APK 包），包含：
  1. `classes.dex`：实现 `AioFeaturePlugin` 接口的插件业务逻辑与界面；
  2. `assets/aiotv-plugin.json`：插件元数据清单（必填）。
- **加载机制**：宿主在运行时扫描 `filesDir/feature_plugins/` 与 `/sdcard/NextTV/plugins/`，在 Android 14+ 自动复制为只读副本，使用 `DexClassLoader(safeCopy, optDir, null, hostApp.classLoader)` 反射实例化 `entryClass`，并将其动态挂载为顶栏独立 Tab。

---

### 2. 核心 SDK 契约（`:plugin-sdk`）

包名：`com.aiotvlauncher.plugin.sdk`  
当前协议版本：`SDK_API_VERSION = 1`

> **ABI 稳定性硬性要求**：第三方插件**强烈推荐**仅依赖纯 Kotlin + Android 标准 `View`（`LinearLayout` / `RecyclerView` / `WebView` 等）构建界面，**零 Jetpack Compose 编译耦合**，确保跨版本宿主升级 100% 兼容。官方同构插件若复用宿主 Compose，须与宿主保持相同的 Kotlin / Compose BOM 版本并将宿主已有库声明为 `compileOnly`。

### 2.1 插件入口接口

```kotlin
interface AioFeaturePlugin {
    /** 全局唯一 ID（反向域名规范，如 "com.example.myplugin"） */
    val id: String

    /** 顶栏 Tab 显示名称（建议 2~4 个汉字，过长会被折叠） */
    val tabLabel: String

    /** 语义化版本号（如 "1.0.0"） */
    val version: String

    /** 作者或组织名 */
    val author: String

    /** 一句话功能简介（显示在插件中心列表） */
    val description: String

    /** 兼容的最低 SDK API 版本，当前固定为 1 */
    val minApiVersion: Int get() = 1

    /**
     * 创建插件主界面 View（运行在主线程）。
     * 宿主采用全屏沉浸式承载，顶部悬浮透明导航栏，请自行预留顶部安全边距。
     */
    fun createView(context: Context, host: AioHostContext): View

    /**
     * 拦截遥控器/手势返回键。
     * @return true 表示插件内部已消费（如关闭二级页/抽屉）；false 表示交还宿主聚焦顶栏。
     */
    fun onBackPressed(): Boolean = false

    /** 插件切出、停用或卸载时回调，必须在此释放协程、监听器与网络连接。 */
    fun onDestroy() {}
}
```

### 2.2 宿主桥接上下文（`AioHostContext`）

```kotlin
interface AioHostContext {
    /** true 表示当前为手机/竖屏紧凑布局；false 表示电视/横屏大屏布局 */
    val isCompactUi: Boolean

    /** true 表示低内存设备（如 2GB RAM 盒子），插件应主动降低缓存与动画开销 */
    val isLowEndDevice: Boolean

    /** 调起宿主共享 Media3 全屏播放器（支持直连、HLS/DASH、自定义请求头、多集连播与直播） */
    fun openPlayer(request: AioPlayRequest)

    /** 弹出宿主 Toast 提示 */
    fun showToast(message: String)

    /** 主动把焦点交回顶部导航栏（例如在页面最顶部按 ↑ 键时调用） */
    fun returnToTopNav()

    /** 插件隔离的持久化键值存储（底层自动按 plugin.id 隔离 SharedPreferences） */
    fun getPreference(key: String, default: String = ""): String
    fun putPreference(key: String, value: String)
}
```

### 2.3 播放器调用模型（`AioPlayRequest` / `AioEpisode`）

```kotlin
data class AioEpisode(
    val name: String,
    val url: String,
)

data class AioPlayRequest(
    val title: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val overview: String? = null,
    val backdropUrl: String? = null,
    val lineName: String = "默认线路",
    val episodes: List<AioEpisode> = emptyList(),
    val startEpisodeIndex: Int = 0,
)
```

---

### 3. 插件清单协议（`assets/aiotv-plugin.json`）

每个插件包内**必须**在 `assets/aiotv-plugin.json` 放置 UTF-8 编码的 JSON 清单，缺少任一必填字段将被宿主拒绝加载：

```json
{
  "id": "com.example.demo",
  "tabLabel": "示例",
  "entryClass": "com.example.demo.DemoFeaturePlugin",
  "version": "1.0.0",
  "author": "YourName",
  "description": "一句话说明该插件提供的频道或工具能力",
  "minApiVersion": 1
}
```

| 字段 | 必填 | 校验要求 |
|---|---|---|
| `id` | 是 | 非空，仅允许 `[a-zA-Z0-9._-]`，全局唯一；官方保留 `official.*` 前缀 |
| `tabLabel` | 是 | 非空，建议 2~4 字，直接显示在顶栏胶囊与「更多 ▾」下拉菜单 |
| `entryClass` | 是 | 完整类名，必须具有无参 `public` 构造函数并实现 `AioFeaturePlugin` |
| `version` | 否 | 推荐 SemVer（如 `1.0.0`），用于在线仓库版本比对与「更新」提示 |
| `author` | 否 | 作者名称，默认 `"Community"` |
| `description` | 否 | 插件中心列表副标题 |
| `minApiVersion` | 否 | 最低宿主插件协议版本，默认 `1` |

---

### 4. 沉浸式 UI、遥控器焦点与性能协议

1. **宿主级导航栏虚拟安全区（重要）**：
   - 宿主默认提供**导航栏虚拟安全区**：当顶部/底部导航栏可见时，宿主自动为第三方社区插件施加与导航栏高度及用户微调偏移联动的虚拟安全区（横屏 `72dp` / 紧凑 `54dp`），插件内容严禁也不会越过该安全区与导航栏重叠；当导航栏自动隐藏时，安全区自动收缩为 `0dp` 还原全屏。
   - 因此普通第三方插件只需按 `match_parent` 铺满容器即可，无需手动硬编码顶栏高度，即可在任意位置/显隐状态下与导航栏零重叠。
2. **遥控器 D-Pad 导航规范**：
   - 所有可点击卡片/按钮必须设置 `isFocusable = true`、`isFocusableInTouchMode = true`（或 Compose `FocusableTile`）并提供清晰焦点高亮边框。
   - 首行控件按 **↑ 键** 时，调用 `host.returnToTopNav()` 将焦点交回顶栏，禁止焦点卡死在页面内部。
   - 插件存在二级详情页/弹窗/筛选抽屉时，必须覆写 `onBackPressed()` 优先收起内部层级并返回 `true`；已在插件根页面时返回 `false`，交由宿主处理。
3. **Android 14+ 与资源约束**：
   - 严禁依赖自身 `R.layout.*` / `R.drawable.*` 跨上下文硬编码资源 ID（动态 `DexClassLoader` 不挂载插件 `AssetManager`）。请全部用代码构建 View/Shape/Drawable 或网络图片。
   - 网络请求、JSON 解析与文件 I/O 严禁阻塞主线程；`onDestroy()` 中必须取消所有后台协程与 `Handler` 回调。
   - 严禁包含恶意代码、隐蔽采集或侵犯第三方合法权益的内容。

---

### 5. Gradle 最小构建配置模板

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.demo"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.demo"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // 宿主已提供 plugin-sdk 与 okhttp3 / coroutines，必须使用 compileOnly 避免重复打包与类冲突
    compileOnly(project(":plugin-sdk"))
    compileOnly("com.squareup.okhttp3:okhttp:5.0.0")
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
```

打包命令：

```bash
gradle :plugin-demo:assembleRelease --no-daemon
```

产物位于 `plugin-demo/build/outputs/apk/release/plugin-demo-release.apk`，可直接：
- 在 App 内 **设置 → 界面与桌面 → 功能插件 → 从 URL 安装插件** 输入直链安装；
- 或推送至设备 `/sdcard/NextTV/plugins/` 后点击 **扫描本地** 立即生效。

---

### 6. 性能分级与焦点动效规范（v1.3.22+）

宿主 `DevicePerf` 按硬件参数自动划分三档（亦可在 **设置 → 存储与诊断 / 性能模式** 手动覆盖）：
- **低配省内存（`LOW`）**：`isLowRamDevice == true`、堆上限 `≤ 192 MB`、物理内存 `≤ 2.45 GB`，或「≤ 4 核 + Android 9 以下 + 内存 ≤ 3.2 GB」的老盒子（如 N1）→ 关闭焦点缩放/过渡动效、启用 RGB_565 与低并发防卡顿；
- **均衡模式（`BALANCED`）**：3~4 GB 主流电视/盒子 → 轻快 140ms 焦点缩放过渡；
- **高配全特效（`HIGH`）**：物理内存 `≥ 5 GB` 且 CPU `≥ 6 核` 且堆上限 `≥ 256 MB` 的高配平板/手机/旗舰电视 → 开启物理阻尼弹簧缩放（`spring`）、轻度浮起投影光晕与斜向镜面掠光动效。

**插件适配建议**：
1. **官方/同构 Compose 插件**：直接复用宿主 `FocusableTile` 即可**零代码自动继承**三档分级焦点动效（高配丝滑弹簧+掠光，低配自动零开销降级），无需重复实现。
2. **纯原生 View / 第三方插件**：通过 `AioHostContext.isLowEndDevice` 判断档位——高配/均衡（`!host.isLowEndDevice`）使用 `ViewPropertyAnimator`（`scaleX/Y = 1.04f`，`OvershootInterpolator(1.2f)`，`160ms`）+ 柔和发光描边；低配（`host.isLowEndDevice`）直接切静态高亮边框、不做逐帧属性动画。

---

### 7. 在线插件仓库清单协议（`registry.json`）与全 GitHub 社区自动发现

AioTVLauncher（v1.3.15+）支持三种零门槛第三方插件分发方式（均自动适配国内多镜像与 GitHub 直连）：

1. **全 GitHub 自动发现（推荐）**：开发者只需将公开 GitHub 仓库命名为 `aiotv-plugin-xxx` / `aiotv-plugins-xxx`（或添加 `aiotv-plugin` Topic 标签），并在 GitHub **Release** 中上传含 `assets/aiotv-plugin.json` 的 `.apk` / `.aiotv-plug` 插件包，无需提交 PR，所有用户在 App 内点击 **「发现社区插件」** 即可自动搜到并一键安装、后续自动检测新版追更。
2. **GitHub 链接直装**：在 App 内 **「从链接/GitHub安装」** 中直接粘贴 `github.com/owner/repo`、`releases/latest`、`releases/tag/vX.Y.Z` 或 `owner/repo` 简写，宿主自动识别最新 Release 附件并走国内镜像下载校验安装（API 限流时自动降级解析 Release 网页）。
3. **自定义多插件仓库（`registry.json`）**：在「插件仓库地址」填入 `registry.json` URL，强制校验 `sha256`：

```json
{
  "schemaVersion": 1,
  "repository": "https://github.com/yourname/your-aiotv-plugins",
  "updatedAt": "2026-12-28T12:00:00+08:00",
  "plugins": [
    {
      "id": "com.example.demo",
      "name": "示例频道",
      "tabLabel": "示例",
      "category": "工具",
      "version": "1.0.0",
      "author": "YourName",
      "description": "演示如何通过 AioTV Plugin SDK v1 扩展独立 Tab 并调用宿主播放器",
      "apkFile": "demo-v1.0.0.apk",
      "downloadUrl": "https://github.com/yourname/your-aiotv-plugins/releases/download/v1.0.0/demo-v1.0.0.apk",
      "sizeBytes": 65536,
      "sha256": "<64位小写hex>",
      "minApiVersion": 1
    }
  ]
}
```

---

### 7. AI Agent 协作开发 Prompt 模板（复制即用）

将以下提示词连同本协议文档交给任意 AI Coding Agent，即可快速生成一个可直接安装运行的 AioTVLauncher 插件工程：

```text
请基于《AioTVLauncher 插件开发者协议与技术规范（SDK v1）》为我编写一个独立可编译的功能插件：
1. 插件功能：<在这里描述你要做的频道/工具功能>
2. 插件信息：id = "com.example.<name>"，tabLabel = "<2~4字名称>"，version = "1.0.0"
3. 技术硬性约束：
   - 入口类实现 com.aiotvlauncher.plugin.sdk.AioFeaturePlugin，必须有无参 public 构造函数；
   - 使用纯 Kotlin + Android 原生 View（不依赖 R.layout / R.drawable，不引入 Jetpack Compose）；
   - 全屏深色沉浸式布局（背景 #0B0F17），顶部预留 76dp（compact 时 56dp）给宿主悬浮顶栏；
   - 完整支持电视遥控器 D-Pad 焦点高亮与方向导航，顶部按 ↑ 调用 host.returnToTopNav()，覆写 onBackPressed() 与 onDestroy()；
   - 播放音视频一律通过 host.openPlayer(AioPlayRequest(...)) 调起宿主 Media3 播放器；
   - 持久化配置使用 host.getPreference / host.putPreference；
   - 生成完整的 build.gradle.kts（compileOnly plugin-sdk / okhttp3 / coroutines）、AndroidManifest.xml、assets/aiotv-plugin.json 与全部源码，确保执行 assembleRelease 即可产出可直接安装的 .apk。
```

