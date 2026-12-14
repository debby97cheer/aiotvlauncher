package com.aiotvlauncher

import com.aiotvlauncher.data.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun parseLatestJsonSelectsMatchingAbiAndComparesVersions() {
        val json = """
            {
              "versionName": "6.5.0",
              "versionCode": 250,
              "tag": "v6.5.0",
              "publishedAt": "2026-12-03T16:10:00+08:00",
              "changelog": "- 新增应用内在线升级\n- 修复若干体验问题",
              "apks": {
                "arm64-v8a": {
                  "file": "app_v6.5.0_arm64-v8a.apk",
                  "url": "https://github.com/debby97cheer/aiotvlauncher/releases/download/v6.5.0/app_v6.5.0_arm64-v8a.apk",
                  "size": 31000000,
                  "sha256": "abc123"
                },
                "armeabi-v7a": {
                  "file": "app_v6.5.0_armeabi-v7a.apk",
                  "url": "https://github.com/debby97cheer/aiotvlauncher/releases/download/v6.5.0/app_v6.5.0_armeabi-v7a.apk",
                  "size": 30000000,
                  "sha256": "def456"
                },
                "universal": {
                  "file": "app_v6.5.0_universal.apk",
                  "url": "https://github.com/debby97cheer/aiotvlauncher/releases/download/v6.5.0/app_v6.5.0_universal.apk",
                  "size": 46000000,
                  "sha256": "ghi789"
                }
              }
            }
        """.trimIndent()

        val rel = AppUpdater.parseLatestJson(json, "gcore.jsdelivr")
        assertNotNull(rel)
        assertEquals("6.5.0", rel!!.versionName)
        assertEquals(250L, rel.versionCode)
        assertEquals(3, rel.apks.size)

        // 64 位平板优先 arm64-v8a
        val padApk = AppUpdater.pickApkForDevice(rel, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("arm64-v8a", padApk?.abi)
        // 32 位 N1 优先 armeabi-v7a
        val n1Apk = AppUpdater.pickApkForDevice(rel, listOf("armeabi-v7a", "armeabi"))
        assertEquals("armeabi-v7a", n1Apk?.abi)
        // x86 兜底 universal
        val x86Apk = AppUpdater.pickApkForDevice(rel, listOf("x86_64", "x86"))
        assertEquals("universal", x86Apk?.abi)

        assertTrue(AppUpdater.isNewerVersion("6.5.0", 250L, "6.4.2", 248L))
        assertFalse(AppUpdater.isNewerVersion("6.4.2", 248L, "6.4.2", 248L))
        assertFalse(AppUpdater.isNewerVersion("6.4.1", 247L, "6.4.2", 248L))
        // 无 versionCode 时按语义版本比对
        assertTrue(AppUpdater.isNewerVersion("v6.5.0", 0L, "6.4.2", 248L))
        assertFalse(AppUpdater.isNewerVersion("v6.4.2", 0L, "6.4.2", 248L))
    }

    @Test
    fun parseGitHubReleaseApiFallbackAndBuildDomesticManifestChain() {
        val ghJson = """
            {
              "tag_name": "v6.4.3",
              "body": "紧急修复",
              "published_at": "2026-12-03T08:00:00Z",
              "assets": [
                {
                  "name": "app_v6.4.3_arm64-v8a.apk",
                  "size": 30000000,
                  "browser_download_url": "https://github.com/debby97cheer/aiotvlauncher/releases/download/v6.4.3/app_v6.4.3_arm64-v8a.apk"
                },
                {
                  "name": "app_v6.4.3_armeabi-v7a.apk",
                  "size": 29000000,
                  "browser_download_url": "https://github.com/debby97cheer/aiotvlauncher/releases/download/v6.4.3/app_v6.4.3_armeabi-v7a.apk"
                }
              ]
            }
        """.trimIndent()
        val rel = AppUpdater.parseGitHubReleaseApi(ghJson, "GitHub Releases API")
        assertNotNull(rel)
        assertEquals("6.4.3", rel!!.versionName)
        assertEquals("紧急修复", rel.changelog)
        assertEquals(2, rel.apks.size)

        val chain = AppUpdater.buildManifestCandidates("debby97cheer/aiotvlauncher")
        assertTrue(chain.first().second.contains("gh-proxy.com"))
        assertTrue(chain.any { it.second.contains("api.github.com/repos/debby97cheer/aiotvlauncher/releases/latest") })
        assertTrue(chain.last().second.contains("jsdelivr.net"))

        val custom = AppUpdater.buildManifestCandidates("https://example.com/latest.json")
        assertEquals(1, custom.size)
        assertEquals("https://example.com/latest.json", custom.first().second)
    }
}
