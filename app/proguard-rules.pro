# ═══════════════════════════════════════════════════════════════════════════
# 5.7.13：开启 R8 后的 keep 规则
#
# 这个 App 的特别之处：**大量代码不是本 App 编译进来的**。
#   · spider.jar（TVBox / CatVod 生态）在运行时 DexClassLoader 加载，
#     它**按名字**引用宿主的类（Class.forName / 直接 new），
#   · 扩展 APK（CloudStream / Aniyomi / Mihon）同理，且实现了本 App 里的
#     api 模块（com.lagradost.* / eu.kanade.*），这些接口若被改名/删方法，
#     扩展一 init 就 NoClassDefFoundError / NoSuchMethodError；
#   · 书源 JS 通过 WebView 桥按名字调 Java 方法（@JavascriptInterface）。
#
# 换句话说：**凡是可能被外部 dex / JS / 反射按名字访问的东西，都不能改名，
# 也不能因为"本 App 没用到"而被删掉。** 下面按这条线索分组。
#
# 反过来，Compose / media3 / guava / app 自身业务代码（占 dex 的大头）都走静态
# 引用，R8 可以放心裁剪 —— 这也是这次体积优化的主要收益来源。
# ═══════════════════════════════════════════════════════════════════════════

# 注解、泛型签名、内部类信息：Gson / Jackson / kotlinx.serialization / 反射都要读
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,AnnotationDefault
# 行号：崩溃栈要能定位到 .kt:行
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ── 1. 宿主对外契约（spider.jar 用 Class.forName 找的就是这些）─────────────
#
# ★ 5.7.13 实测踩到的坑：`com.github.catvod.crawler.SpiderDebug` 是**宿主提供的存根**
# （app/src/main/java/com/github/catvod/crawler/），jar 里 4 个包都在用它打日志，
# 而且是在 `Application.ActivityLifecycleCallbacks.onActivityResumed` 里调的 ——
# 一旦被 R8 删掉，进程在**每次回到前台**时抛 NoClassDefFoundError 当场闪退：
#   Failed resolution of: Lcom/github/catvod/crawler/SpiderDebug;
#   at com.github.catvod.spider.merge.Z.b.onActivityResumed(Unknown Source:26)
# 用 tools/jar_host_abi.py 扫过 7 个真实 jar：它们一共需要宿主提供 35 个
# `com.github.catvod.*` 类、gson、okhttp3、zxing、quickjs、logger。
-keep class com.github.catvod.** { *; }
-keep class com.aiotvlauncher.data.spider.** { *; }
-keep class com.aiotvlauncher.data.tvbox.runtime.** { *; }
-keep class com.nexttv.tv.data.spider.** { *; }
-keep class eu.kanade.tachiyomi.** { *; }
-keep interface eu.kanade.tachiyomi.** { *; }

# ── 2. WebView / JS 桥：JS 侧按方法名调用，改名即失效 ─────────────────────
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.aiotvlauncher.data.js.** { *; }
-keep class com.aiotvlauncher.data.parse.** { *; }
-keep class com.aiotvlauncher.data.zangetsu.** { *; }

# ── 3. 扩展生态的宿主 ABI（外部 APK 实现的接口 / 直接链接的类）────────────
-keep class com.lagradost.** { *; }
-dontwarn com.lagradost.**
-keep class eu.kanade.** { *; }
-dontwarn eu.kanade.**
-keep class app.mihon.** { *; }
-dontwarn app.mihon.**
-keep class uy.kohesive.injekt.** { *; }
-dontwarn uy.kohesive.injekt.**

# 扩展与 spider.jar 直接链接的第三方库：方法名/字段名一个都不能动
-keep class okhttp3.** { *; }
-dontwarn okhttp3.**
-keep class okio.** { *; }
-dontwarn okio.**
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**
-keep class com.orhanobut.logger.** { *; }
# spider.jar 用它生成二维码（网盘类站点的登录码），扫出来 3 个 jar 依赖具体类名
-keep class com.google.zxing.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class kotlinx.coroutines.** { *; }
# QuickJS 的 Java 侧与 .so 通过 JNI 互相找，名字必须保留
-keep class com.whl.quickjs.** { *; }
-keep class app.cash.quickjs.** { *; }
-keep interface com.aiotvlauncher.data.drama.quange.QuangeNativeBridge { *; }
-keep class * implements com.aiotvlauncher.data.drama.quange.QuangeNativeBridge { *; }
-keepclasseswithmembernames class * { native <methods>; }

# ── Legado 书源的 JS 桥（必须保留成 interface）──────────────────────────
# LegadoJs.engineOrCreate() 调 QuickJS 的
#   q.set("bridge", Bridge::class.java, BridgeImpl())
# native 层会反射接口的方法生成 JS 包装，要求第二个参数**必须是真正的 interface**。
# R8 默认会把「只有一个实现」的接口去接口化成具体类，实测 release 包报
#   "Only interfaces can be bound. Received: class com.aiotvlauncher.data.reader.legado.t"
# 于是所有 @js: 规则静默返回空值：UI 表现为「分类胶囊都在、书卡片全空」，
# 很容易被误判成站点改版或解析规则失效。
# 两条都要 keep：只留接口，实现类仍可能被合并进宿主类而让 R8 重新判定单实现。
-keep interface com.aiotvlauncher.data.reader.legado.LegadoJs$Bridge { *; }
-keep class com.aiotvlauncher.data.reader.legado.LegadoJs$BridgeImpl { *; }

# Kotlin 标准库：外部 dex（spider.jar / 扩展）里的每一行 Kotlin 代码都会直接链接
# `kotlin.jvm.internal.Intrinsics`、`kotlin.collections.CollectionsKt` 这类**具体类名**，
# 改名或裁掉成员就是 NoSuchMethodError。这是开启 R8 后最大的一块"不能动"。
-keep class kotlin.** { *; }

# ── 4. Room：生成类靠类名拼接（<数据库类>_Impl）查找 ─────────────────────
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class com.aiotvlauncher.data.db.** { *; }

# ── 5. 序列化模型：JSON 字段名即属性名 ────────────────────────────────────
# 部分模型走 Gson/Jackson 反射（字段名 = JSON key），改名会让整条数据链路空掉。
-keepclassmembers class com.aiotvlauncher.data.** {
    <fields>;
}
-keepclassmembers enum * { *; }

# ── 6. 日志：只去掉 verbose/debug，warn/error 留着当现场 ─────────────────
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
}

# ── 7. 可选依赖：扩展里可能出现，但宿主没打包 ────────────────────────────
-dontwarn androidx.preference.**
# preference 传递依赖的 appcompat 被排除了（与本工程的占位类冲突），
# 这里把「缺失的 appcompat 成员」放行；扩展实际不会走到那些 UI 路径。
-dontwarn androidx.appcompat.**
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**
-dontwarn com.hierynomus.**
-dontwarn com.thegrizzlylabs.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.jetbrains.annotations.**

# ── 扩展自带的设置页（Aniyomi / Mihon）──────────────────────────────────
# 扩展在 setupPreferenceScreen() 里 new PreferenceScreen / SwitchPreferenceCompat…
# 宿主代码**从不直接引用** androidx.preference，R8 会把整个库当无用代码裁掉，
# 运行时扩展抛 ClassNotFoundException: androidx.preference.PreferenceScreen，
# 表现为「整个源加载失败」（kisskh / movy 实测）。这里整包保留。
-keep class androidx.preference.** { *; }
-keep interface androidx.preference.** { *; }
-dontwarn androidx.preference.**
# preference 传递依赖的 appcompat 被排除了（与本工程的占位类冲突），
# 这里放行「缺失的 appcompat 成员」；扩展实际不会走到那些 UI 路径。
-dontwarn androidx.appcompat.**

# 扩展（CloudStream / Aniyomi）会引用这两个**类型**：
#   - setDefaultFocus(dialog: AlertDialog?, …) 的参数类型
#   - `context as AppCompatActivity` 的强转目标
# 占位类删除后由真实 appcompat 提供，但 R8 看不到引用会把它们裁掉，
# 扩展运行时就是 NoClassDefFoundError。这里显式保住（类很小，代价可忽略）。
-keep class androidx.appcompat.app.AlertDialog { *; }
-keep class androidx.appcompat.app.AlertDialog$Builder { *; }
-keep class androidx.appcompat.app.AppCompatActivity { *; }

# ── sherpa-onnx（离线语音识别）────────────────────────────────────────────
# 它的 native 库（libsherpa-onnx-jni.so）用 GetFieldID/GetMethodID **按字符串名**
# 访问这些 Kotlin 类的字段（如 OnlineRecognizerConfig.decodingMethod）与构造器。
# R8 不知道 native 会反射访问，会把私有字段重命名/裁掉，运行时直接抛
#   NoSuchFieldError: no "Ljava/lang/String;" field "decodingMethod"
# （真机实测踩到，小米平板 Android 17）。整个包必须原样保留。
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# ── Media3 DASH / HLS Factory（DefaultMediaSourceFactory 反射构造）─────────
-keep class androidx.media3.exoplayer.dash.DashMediaSource$Factory { <init>(...); }
-keep class androidx.media3.exoplayer.hls.HlsMediaSource$Factory { <init>(...); }

# ── 8. 官方/第三方外置功能插件（DexClassLoader 动态加载）宿主 ABI ─────────
# 10 个官方功能插件已剥离到独立 GitHub 仓库（debby97cheer/aiotv-plugins）在线安装，
# 运行时复用宿主的 Compose / Coil / Media3 / 公共 UI 组件与数据层。
-keep class com.aiotvlauncher.plugin.sdk.** { *; }
-keep interface com.aiotvlauncher.plugin.sdk.** { *; }
-keep class com.aiotvlauncher.ui.theme.** { *; }
-keep class com.aiotvlauncher.ui.components.** { *; }
-keep class com.aiotvlauncher.ui.shell.** { *; }
-keep class com.aiotvlauncher.feature.player.** { *; }
-keep class com.aiotvlauncher.feature.media.** { *; }
-keep class com.aiotvlauncher.data.** { *; }
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**
-keep class androidx.activity.compose.** { *; }
-keep class coil.** { *; }
-dontwarn coil.**
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
