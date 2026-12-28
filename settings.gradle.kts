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
// 上游 jycao2/hongguoTV 原生红果 TV 独立模块（源码指向 hongguo-upstream/kotlin-tv）。
// 独立「红果」Tab 承载其完整界面、独立搜索、独立设置、弹幕、账号同步、自由刷剧与三方源，
// 与原「短剧」Tab 完全隔离并存。
include(":hongguo-core")
include(":hongguo-tv")
include(":plugin-sdk")
