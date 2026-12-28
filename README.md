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
