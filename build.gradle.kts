plugins {
    // 4.1：工具链对齐上游 aerial-upstream（AGP 8.12 / Kotlin 2.2.10 / Compose BOM 2025.11.01）。
    // 目的：把上游真正的 Home（GridMetrics + LiquidGlass + TileArt）作为库模块编进来，
    // 应用 Tab 不再是"仿的"。Gradle 用 tools/gradle-8.14.3。
    id("com.android.application") version "8.12.0" apply false
    id("com.android.library") version "8.12.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    // Room 用 KSP 注解处理；版本与 Kotlin 2.2.10 对齐
    id("com.google.devtools.ksp") version "2.2.10-2.0.2" apply false
}
