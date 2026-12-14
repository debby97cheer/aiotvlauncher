plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * 上游 Aerial（app.orchard.tv 1.99）的桌面主体，原样编成库模块。
 *
 * 为什么不复制源码：上游 91 个 .kt / 27k 行还在持续更新，复制一份就再也对不上了。
 * 这里用 sourceSets 直接指向 `aerial-upstream/app/src/main`，上游目录保持 pristine，
 * 以后 `git pull` 上游即可同步；我们只提供自己的 AndroidManifest（去掉 HOME intent-filter，
 * 否则一个 APK 里会出现两个桌面）和 BuildConfig 字段。
 *
 * 包名/namespace 保持 `app.orchard.tv`：这样上游代码里所有 `app.orchard.tv.R`、
 * `app.orchard.tv.BuildConfig` 都不用改一行。
 */
android {
    namespace = "app.orchard.tv"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
        // 上游 Diagnostics / TileDiskCache 读这几个字段，库里默认不生成，显式补上。
        // 注意：控制中心右下角显示的 "Aerial x.yz" 就是这里（Updates.current 取 - 之前的部分），
        // 跟 aerial-upstream 里那份 build.gradle.kts 的 versionName 是两回事 ——
        // 那个文件不参与 :aerial-home 的构建，只在阅读时作为「跟随的上游版本」记号。
        buildConfigField("String", "VERSION_NAME", "\"2.22-aerial\"")
        buildConfigField("int", "VERSION_CODE", "174")
        buildConfigField("String", "FLAVOR", "\"standard\"")
        buildConfigField("boolean", "DIAG", "false")
        consumerProguardFiles("../aerial-upstream/app/proguard-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // 与上游一致：命中高于 minSdk 的 API 直接当错误
        fatal += "NewApi"
        abortOnError = false
    }

    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/java", "../aerial-upstream/app/src/main/java")
            res.srcDirs("src/main/res", "../aerial-upstream/app/src/main/res")
            assets.srcDirs("../aerial-upstream/app/src/main/assets")
        }
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "DebugProbesKt.bin",
            "kotlin-tooling-metadata.json",
        )
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    // Compose 1.9.5：最后一个还能跑 Android 5.0 的版本（1.10 把 minSdk 提到 23）。
    val composeBom = platform("androidx.compose:compose-bom:2025.11.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.0")

    // 航拍影片播放：Media3 1.8 是最后一个支持 Android 5.0 的版本。
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-datasource:1.8.1")
    implementation("androidx.media3:media3-database:1.8.1")
    implementation("androidx.media3:media3-extractor:1.8.1")

    // 手机整理页（局域网小服务）与二维码
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
}
