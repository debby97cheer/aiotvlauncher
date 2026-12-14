plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

/**
 * 上游 jycao2/hongguoTV（Kotlin 原生 TV 版）库模块封装：
 * 参照 :aerial-home 方式直接引用 hongguo-upstream/kotlin-tv/app/src/main/kotlin，
 * 保留 100% 原始界面、搜索、设置、弹幕、账号同步、自由刷剧、NAS 与三方源，
 * 通过独立 Manifest 与非冲突资源集安全嵌入 NextTV 的独立「红果」Tab。
 */
android {
    namespace = "com.hongguotv.nativeapp"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
        // 带 +nexttv 后缀：既标明内嵌版本，也关闭上游本地测试包左上角的 beta 水印
        buildConfigField("String", "VERSION_NAME", "\"0.37.2+nexttv\"")
        buildConfigField("int", "VERSION_CODE", "372")
        consumerProguardFiles("../hongguo-upstream/kotlin-tv/app/proguard-rules.pro")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }

    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/kotlin", "../hongguo-upstream/kotlin-tv/app/src/main/kotlin")
            res.srcDirs("src/main/res")
        }
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**",
            "META-INF/*.kotlin_module",
            "org/bouncycastle/pqc/**",
            "org/bouncycastle/x509/**",
        )
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:5.0.0")
    implementation(project(":hongguo-core")) {
        exclude(group = "org.json")
    }
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.1")
    implementation("androidx.media3:media3-ui:1.8.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.8.1")
}
