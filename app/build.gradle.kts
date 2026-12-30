plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

/**
 * 交付命名唯一来源。
 *
 * 产物统一叫 `aiotvlauncher_v<版本>_<abi>.apk`：
 *   aiotvlauncher_v5.7.19_arm64-v8a.apk
 *   aiotvlauncher_v5.7.19_armeabi-v7a.apk
 *   aiotvlauncher_v5.7.19_universal.apk
 *
 * 版本号只改这一处，[android.defaultConfig] 与 APK 文件名同时跟随，不会再出现
 * 「包名是 5.7.19、文件名是 5.7.18」这种对不上的情况。
 * 之所以保留 ABI 后缀：一次构建出三个 ABI 包，同名会把前一个覆盖掉。
 */
val appVersionName = "1.3.26"
val appVersionCode = 63

android {
    namespace = "com.aiotvlauncher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aiotvlauncher.oss"
        minSdk = 21
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        // openhongguo 的 Go 原生库每个 ABI 7.5–8 MB，四个全带 APK 会从 15 MB 涨到 48 MB。
        // TV 盒子和电视上实际只有 arm64-v8a / armeabi-v7a；x86 仅模拟器需要。
        // 注意：abiFilters 决定「哪些 .so 会进包」（含 universal），splits 只决定
        // 「生成哪几个分包」——两处必须同时收窄，否则 universal 仍会带 x86 的库。
        // 只保留中英文资源，裁掉 appcompat/material3/media3-ui 自带的 70+ 国无用语言包
        resourceConfigurations += listOf("zh", "zh-rCN", "en")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            /**
             * 5.7.13 起开启 R8。
             *
             * 之前一直是 `isMinifyEnabled = false`：debug 得到的 `classes*.dex` 加起来
             * 解压后 42 MB（6 个 dex），装到机器上 ART 要逐个校验/编译，冷启动和
             * 首次进页面都要为此付钱。开 R8 后未使用的 Compose 组件、guava、
             * media3 分支、上游桌面的边角代码都会被裁掉。
             *
             * 风险点集中在「运行时按名字加载的代码」：spider.jar、扩展 APK、
             * 书源 JS 桥。对应的 keep 规则全部写在 `proguard-rules.pro` 里，
             * 每组都标了「为什么不能动」。
             */
            // v1.3.1：主壳已剥离 10 大官方功能模块（28,000+ 行），关闭 R8 裁切以完整保留
            // androidx.compose.* / kotlin.* 全部接口默认方法脱糖合成类（$-CC），彻底根治外置插件
            // 通过 DexClassLoader 动态加载时出现 NoClassDefFoundError / NoSuchMethodError。
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // 桌面时钟用了 java.time（API 26 才有），API 21–25 由 desugaring 补齐
        isCoreLibraryDesugaringEnabled = true
    }

    lint {
        // API 21 起：把"调用了高于 minSdk 的 API"当成错误，防止再混进来
        fatal += "NewApi"
        abortOnError = false
    }

    kotlinOptions {
        jvmTarget = "17"
        // 扩展（Aniyomi/Mihon）会显式调用 `XxxInterface$DefaultImpls.foo(this)`。
        // Kotlin 2.x 默认不再生成 $DefaultImpls（改用真 JVM default），
        // 所以这里用 all-compatibility：**两者都生成**，老扩展和新代码都能跑。
        freeCompilerArgs = freeCompilerArgs + "-Xjvm-default=all-compatibility"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // 体积：这些是构建工具链的元数据，运行时用不到
        resources.excludes += "/META-INF/*.version"
        resources.excludes += "/META-INF/DEPENDENCIES"
        resources.excludes += "/META-INF/INDEX.LIST"
        resources.excludes += "/META-INF/*.kotlin_builtins"
        resources.excludes += "DebugProbesKt.bin"
        resources.excludes += "kotlin-tooling-metadata.json"
        // :hongguo-core 的 BouncyCastle 只用到 SM3Digest，排除 1.2MB 用不到的 PQC/X509 资源
        resources.excludes += "org/bouncycastle/pqc/**"
        resources.excludes += "org/bouncycastle/x509/**"
        resources.excludes += "META-INF/versions/**"
        resources.excludes += "META-INF/com.android.tools/**"
        resources.excludes += "META-INF/proguard/**"
        resources.excludes += "META-INF/*.pro"
        // 原生库压缩进 APK：libgojni.so 未压缩时 7.6 MB，压缩后约一半，
        // 四个 ABI 的安装包都因此再小一截（universal 尤其明显）。
        // 代价是安装时解压一次（一次性开销，与启动速度无关）。
        jniLibs.useLegacyPackaging = true
    }

    /**
     * 按 ABI 分包：openhongguo 的 libgojni.so 每个架构 7.5–8 MB，
     * 打成一个包就 39 MB。分架构后每个包只有一份 .so（约 13 MB）。
     *
     * 5.7.20 起只出三种包（交付口径收敛，见 dist/）：
     *   - arm64-v8a  → 电视/盒子主流 64 位（文件名里的 `arm64` 就是它）
     *   - armeabi-v7a → 老盒子 32 位（斐讯 N1 即此架构）
     *   - universal   → 不知道架构时的兜底（内含上两种 .so）
     * x86 / x86_64 只服务模拟器，已移出正式分包；需要时用 debug 变体或临时加回。
     */
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }
}

dependencies {
    // sherpa-onnx：离线语音识别（实时语音字幕）。JitPack 发布，含各 ABI 的 ONNX Runtime so。
    // 只在 setRepo 里对 k2-fsa 组开放 JitPack；不内置模型，语言包由用户在设置页下载。
    implementation("com.github.k2-fsa:sherpa-onnx:v1.12.29")

    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    // 上游 Home 由 viewModel() 取 HomeViewModel，需要 viewmodel-compose
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    // 上游 Aerial 桌面主体（库模块，源码直接指向 aerial-upstream）
    implementation(project(":aerial-home"))
    // AioTVLauncher 开放功能插件 SDK（官方可选功能模块已全部剥离至独立 GitHub 插件仓库在线按需安装）
    implementation(project(":plugin-sdk"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("io.coil-kt:coil-compose:2.6.0")
    // okhttp 5：Aniyomi / Mihon 扩展是按 okhttp 5 编译的（Requests.kt 里 CacheControl.Builder
    // 用的是 Duration 重载，字节码里是 maxAge-LRDsOJo(J)），4.12 没有这个方法签名，
    // 扩展一 init 就 NoSuchMethodError。5.x 保留了全部 (long, TimeUnit) 旧重载，宿主侧源码不用改。
    implementation("com.squareup.okhttp3:okhttp:5.0.0")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    // B 站大会员高画质（1080P+/4K/杜比/8K）只走 DASH：音视频分离，
    // 由 BiliDash 生成内存 MPD 交给 DashMediaSource 播放。
    implementation("androidx.media3:media3-exoplayer-dash:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // 播放走 OkHttp 数据源：默认的 DefaultHttpDataSource 是 HttpURLConnection，
    // 用的是系统 DNS（会被本机 hosts 污染，且握手特征在透明代理下会被对端关闭）。
    // 换成 OkHttpDataSource 后，播放与页面/图片共用同一套 DohDns + 代理 + 根证书。
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")

    // Aniyomi / Mihon 扩展的「扩展自带设置页」用的就是 androidx.preference：
    // 扩展在 init 阶段调 setupPreferenceScreen(PreferenceScreen)，宿主必须提供这一套类，
    // 否则运行时 ClassNotFoundException: androidx.preference.PreferenceScreen，
    // 表现就是整个源「加载失败 / 列表请求失败」（kisskh、movy 实测即此）。
    // 选 preference-ktx：它带 PreferenceFragmentCompat 等 ktx 扩展，兼容面更宽。
    //
    // 不再排除 appcompat：preference 的 values.xml 引用 TextAppearance.AppCompat.Body2，
    // 排除后会资源链接失败。原先那两个「只提供类型」的占位类
    // （androidx/appcompat/app/AlertDialog.kt、AppCompatActivity.kt）与真实 appcompat
    // 同名类撞车（R8: defined multiple times），已删除——真实类提供了同样的类型，
    // CloudStream 的 `setDefaultFocus(AlertDialog?, …)` 签名照旧能解析。
    implementation("androidx.preference:preference-ktx:1.2.1")

    // 二维码生成：扫码远程输入用，纯 Java 实现（不用摄像头，只生成位图）
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.google.zxing:core:3.5.3")

    // 本地数据库：收藏 / 播放历史 / 书架 / 阅读进度 / 片源配置
    // 影视侧只有「配置 + 小集合」，prefs 够用；但音乐歌单、小说书架、漫画收藏
    // 需要分页、检索、增量更新，必须上结构化存储。
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")

    // 媒体会话：音乐 Tab 的后台播放与通知栏控制必需
    implementation("androidx.media3:media3-session:1.4.1")

    // 红果短剧官方形态的 Kotlin SDK（openhongguo，Apache-2.0）。
    // 它是 Go 核心 + gomobile 绑定，AAR 里带 4 个 ABI 的 .so（各约 7.5–8 MB）。
    // 用 abiFilters 只留 TV 上真实存在的两种，避免把 x86 也打进包。
    // 0.2.0 自带「播放接口自动换设备（deviceResets）+ 并发去重」；0.1.0 完全没有。
    // 因此工程层撤销自写的「命中 ANONYMOUS_LIMITED 就 resetDevice() 重试」，
    // 外层再换只会和 SDK 抢同一份设备档案、把档案清成半写状态。
    implementation("io.github.beilunyang:openhongguo:0.4.1")

    // ── Legado 书源引擎（P3）──
    // jsoup：CSS 选择器 + DOM。书源规则里 @css: 和 Default 规则都靠它。
    implementation("org.jsoup:jsoup:1.17.2")
    // CloudStream 扩展生态：扩展里 getMapper() 返回的就是 JsonMapper（2.13.1 是官方钉的版本，
    // 更高版本不兼容 minSdk < 26）。这是"扩展能不能跑"的硬依赖，不是可选件。
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    // Aniyomi / Mihon 扩展**不打包** kotlinx-serialization，它们假定宿主有
    // （Aniyomi 本身就带）。少了这个，扩展一初始化就 NoClassDefFoundError: JsonKt。
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // 一部分扩展用 `Json.decodeFromStream(okio.source)` 这种写法，字节码里直接引用
    // kotlinx.serialization.json.okio.OkioStreamsKt。它不在 json 主包里，是单独的
    // -okio 模块；缺了就是 ClassNotFoundException（123Anime 实测）。
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-okio:1.7.3")
    // JsoupXpath：XPath 1.0（基于 jsoup DOM）。@XPath: 和 // 开头的规则用。
    // 它会带进 antlr4-runtime / commons-lang3，都是小包。
    implementation("cn.wanghaomiao:JsoupXpath:2.5.3")
    // QuickJS：书源的 @js: / <js> 规则普遍用了 ?. ?? 展开运算符等 ES2020 语法，
    // Rhino 1.7.15 不支持（实测语法错误），所以用 QuickJS。
    // 每个 ABI 的 .so 约 0.5–0.9 MB，比 WebView 方案更可靠（不必切主线程）。
    implementation("app.cash.quickjs:quickjs-android:0.9.2")

    // ── TVBox spider.jar 的「宿主必须自带」清单 ──
    // spider.jar 里的类是按 TVBox/FongMi 宿主写的：json 一律用 gson，
    // 而这些 jar 自己**不打包** gson（它们假定宿主有，和 Aniyomi 假设宿主有
    // kotlinx-serialization 是同一回事）。宿主缺了它，jar 里
    // `Config.getConfigCache()` 一进就 NoClassDefFoundError，而且是在 spider
    // 自己起的线程里抛的 —— 没有 catch 的地方，直接把整个进程带崩。
    // 实测（N1 / catvod 合并包 1169 个类）宿主要补的就是这几个包：
    //   com.google.gson（8 个类，必崩） / com.orhanobut.logger（2 个，打日志用）
    //   com.hierynomus.smbj + thegrizzlylabs.sardine（SMB/WebDAV 网盘类站点才用，
    //   会拖进 bouncycastle，体积代价大，暂时不引；那类站点失败要保证「单站失败不致命」）
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.orhanobut:logger:2.2.0")

    // TVBox 运行时上下文的纯 JVM 单元测试（不依赖 Android SDK / Robolectric）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

}

/**
 * APK 文件名统一在这里定。
 *
 * 用的是 legacy `applicationVariants` 而不是新的 `androidComponents.onVariants`：
 * AGP 8.12 的公开 `VariantOutput` 没有 `outputFileName`（实测编译报 Unresolved reference），
 * 而 `BaseVariantOutputImpl` 一直稳定支持改文件名，并且能正确区分 ABI 分包与 universal。
 */
android {
    applicationVariants.all {
        outputs.all {
            val impl = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            // ABI 分包输出能取到 filter；universal 没有 filter，落成 _universal
            val abi = impl.getFilter(com.android.build.OutputFile.ABI)
            impl.outputFileName = "aiotvlauncher_v${appVersionName}_${abi ?: "universal"}.apk"
        }
    }
}

/**
 * 一条命令产出交付件：`gradle :app:packageDist`。
 *
 * 只搬 `aiotvlauncher_v*.apk`，不会碰 dist 里的 handover / 源码快照。
 * 命名由上面的 [androidComponents] 决定，这里不做二次改名，避免两处规则漂移。
 */
tasks.register<Copy>("packageDist") {
    group = "distribution"
    description = "把 release APK（aiotvlauncher_v<版本>_<abi>.apk）复制到 dist/"
    dependsOn("assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk/release")) {
        include("aiotvlauncher_v*.apk")
    }
    into(rootProject.layout.projectDirectory.dir("dist"))
    doLast {
        val dir = rootProject.layout.projectDirectory.dir("dist").asFile
        dir.listFiles { f -> f.name.startsWith("aiotvlauncher_v") && f.name.endsWith(".apk") }
            ?.sortedBy { it.name }
            ?.forEach { println("  dist/${it.name}  ${"%.2f".format(it.length() / 1024.0 / 1024.0)} MiB") }
    }
}
