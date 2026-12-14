# aiotvlauncher

面向 Android TV、电视盒子、平板与手机的聚合型影音桌面，遥控器与触屏自适应，支持在线 OTA 更新。

| 项 | 值 |
|---|---|
| 包名 | `com.aiotvlauncher.oss` |
| 系统要求 | Android 5.0+（minSdk 21 / targetSdk 34 / compileSdk 36） |
| 技术栈 | Kotlin · Jetpack Compose · Media3 (ExoPlayer) · Room · OkHttp · QuickJS |
| 开源协议 | GPL-3.0 |

## 界面预览

| 应用桌面 | B 站 |
|---|---|
| ![应用桌面](screenshots/home.png) | ![B 站](screenshots/bili.png) |

| 红果短剧 | 音乐 |
|---|---|
| ![红果短剧](screenshots/hongguo.png) | ![音乐](screenshots/music.png) |

| 应用商店 | 设置 |
|---|---|
| ![应用商店](screenshots/store.png) | ![设置](screenshots/settings.png) |

## 主要功能

- **电视桌面**：Aerial 风格应用宫格、动态航拍/静态壁纸与屏保、透明可移动桌面音乐与继续观看组件、可选无障碍桌面守护。
- **开箱直连**：内置 B 站、红果短剧、抖音、A 站与 Open Shelf 开源应用商店。
- **自定义扩展**：支持用户自行配置 TVBox/FongMi 多仓订阅、M3U/TXT 直播源、Legado 书源与本地阅读、自定义音乐/洛雪脚本、Stremio、飞牛 NAS 及第三方扩展插件。
- **播放器与设置**：Media3 全屏播放器（遥控器/触屏手势、实时语音字幕与翻译）、8 大类精简设置与多镜像在线更新。

## 本地编译

环境要求：JDK 17、Android SDK（compileSdk 36）。

```bash
gradle :app:testDebugUnitTest --no-daemon
bash ./tools/package.sh
```

## 致谢与参考项目

本项目参考并致谢以下开源项目与组件：

- [pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv) — 电视桌面、航拍壁纸、屏保与桌面守护
- [jycao2/hongguoTV](https://github.com/jycao2/hongguoTV) — 红果短剧原生模块
- [wingedpanther/openshelf](https://github.com/wingedpanther/openshelf) — 开源电视应用商店目录
- [CKopoer/BiliSail](https://github.com/CKopoer/BiliSail) — B 站 WBI 签名、推荐流过滤与非 PCDN 线路策略
- [yangyu2004/myDV](https://github.com/yangyu2004/myDV) — 抖音 Web 签名、扫码配对与滑动预加载架构
- [zbl201054/rad-music](https://github.com/zbl201054/rad-music) — Material Design 3 音乐界面与 B 站音频流设计
- [openAnimeFlow/AnimeFlow](https://github.com/openAnimeFlow/AnimeFlow) — 动漫番剧表与 Bangumi 浏览交互
- [FongMi/TV](https://github.com/FongMi/TV) — TVBox 多仓订阅与 Spider 运行时协议
- [gedoor/legado](https://github.com/gedoor/legado) — Legado 书源规则规范
- [recloudstream/cloudstream](https://github.com/recloudstream/cloudstream) / [aniyomiorg/aniyomi](https://github.com/aniyomiorg/aniyomi) / [mihonapp/mihon](https://github.com/mihonapp/mihon) — 扩展插件生态协议
- [LNReader/lnreader](https://github.com/LNReader/lnreader) — 轻小说扩展规范
- [lyswhut/lx-music-desktop](https://github.com/lyswhut/lx-music-desktop) — 洛雪（LX-Music v2）自定义音源脚本规范
- [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) / [xxnuo/MTranServer](https://github.com/xxnuo/MTranServer) — 离线语音识别与本地翻译服务
- [androidx/media](https://github.com/androidx/media) · [coil-kt/coil](https://github.com/coil-kt/coil) · [square/okhttp](https://github.com/square/okhttp) — 媒体播放、图片加载与网络层

## 免责声明

本项目仅作为开源桌面与本地播放器框架提供，不存储、不分发任何第三方内容源；用户自行导入的任何订阅、脚本或扩展所产生的责任由用户自行承担。
