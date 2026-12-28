pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://dl.google.com/dl/android/maven2/")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // sherpa-onnx（离线语音识别）只发在 JitPack，不在 Maven Central。
        // 用 content 限定只从 JitPack 取 k2-fsa 组，避免供应链污染其它依赖。
        maven("https://jitpack.io") {
            content { includeGroup("com.github.k2-fsa") }
            mavenContent { releasesOnly() }
        }
        maven("https://dl.google.com/dl/android/maven2/")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

rootProject.name = "aiotvlauncher"
include(":app")
// 上游 Aerial 的 launcher 主体，作为库模块编进来（源码直接指向 aerial-upstream）。
// 应用 Tab 渲染的就是它：app.orchard.tv.ui.home.HomeScreen。
include(":aerial-home")
// AioTVLauncher 开放功能插件 SDK（所有官方与第三方扩展插件均外置在独立仓库，按需在线下载加载）
include(":plugin-sdk")
