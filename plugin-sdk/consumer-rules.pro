-keep class com.aiotvlauncher.plugin.sdk.** { *; }
-keep interface com.aiotvlauncher.plugin.sdk.** { *; }
-keep class * implements com.aiotvlauncher.plugin.sdk.AioFeaturePlugin {
    public <init>();
}
