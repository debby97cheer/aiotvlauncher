package eu.kanade.tachiyomi

/**
 * 扩展里会用 `AppInfo.versionName` 拼 User-Agent（Jellyfin 就是）。
 * 上游是 App 的版本号；这里回我们自己的版本，语义一致。
 */
object AppInfo {
    @JvmField
    val versionName: String = "16.0"

    @JvmField
    val versionCode: Int = 16
}
