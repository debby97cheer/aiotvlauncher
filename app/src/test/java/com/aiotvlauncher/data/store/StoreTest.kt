package com.aiotvlauncher.data.store

import com.aiotvlauncher.data.store.StoreCatalog.BrowseMode
import com.aiotvlauncher.data.store.StoreCatalog.InstalledAppInfo
import com.aiotvlauncher.data.store.StoreCatalog.StoreApk
import com.aiotvlauncher.data.store.StoreCatalog.StoreApp
import com.aiotvlauncher.data.store.StoreCatalog.StoreArt
import com.aiotvlauncher.data.store.StoreMirrors.MirrorPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreTest {

    @Test
    fun downloadCandidates_autoOrderAndFailover() {
        val raw = "https://github.com/yuliskov/SmartTube/releases/download/24.0/SmartTube_armeabi-v7a.apk"
        val list = StoreMirrors.downloadCandidates(raw, preset = MirrorPreset.AUTO, custom = "")
        assertTrue(list.size >= 5)
        assertEquals("gh-proxy.com", list[0].label)
        assertEquals("https://gh-proxy.com/$raw", list[0].url)
        assertEquals("gh-proxy.org", list[1].label)
        assertEquals("GitHub 直连", list.last().label)
        assertEquals(raw, list.last().url)
    }

    @Test
    fun downloadCandidates_specificPresetAndCustomTemplate() {
        val raw = "https://github.com/org/repo/releases/download/v1/app.apk"

        val chosen = StoreMirrors.downloadCandidates(raw, preset = MirrorPreset.GHPROXY_NET, custom = "")
        assertEquals("ghproxy.net", chosen[0].label)
        assertEquals("https://ghproxy.net/$raw", chosen[0].url)
        assertTrue(chosen.any { it.label == "GitHub 直连" && it.url == raw })

        val direct = StoreMirrors.downloadCandidates(raw, preset = MirrorPreset.DIRECT, custom = "")
        assertEquals("GitHub 直连", direct[0].label)
        assertEquals(raw, direct[0].url)

        val customPrefix = StoreMirrors.downloadCandidates(
            raw,
            preset = MirrorPreset.CUSTOM,
            custom = "https://mirror.example.com",
        )
        assertEquals("自定义镜像", customPrefix[0].label)
        assertEquals("https://mirror.example.com/$raw", customPrefix[0].url)

        val customTpl = StoreMirrors.downloadCandidates(
            raw,
            preset = MirrorPreset.CUSTOM,
            custom = "https://mirror.example.com/get?u={url}",
        )
        assertEquals("https://mirror.example.com/get?u=$raw", customTpl[0].url)
    }

    @Test
    fun imageUrl_rewritesRawGitHubViaJsDelivr() {
        val rawIcon = "https://raw.githubusercontent.com/yuliskov/SmartTube/master/smarttube/src/main/ic_launcher.png"
        val rewritten = StoreMirrors.imageUrl(rawIcon, preset = MirrorPreset.AUTO)
        assertEquals(
            "https://gcore.jsdelivr.net/gh/yuliskov/SmartTube@master/smarttube/src/main/ic_launcher.png",
            rewritten,
        )
        assertEquals(rawIcon, StoreMirrors.imageUrl(rawIcon, preset = MirrorPreset.DIRECT))
    }

    @Test
    fun parseCatalogJson_andPickAbi() {
        val json = """
            {
              "generated": "2026-11-22",
              "futureMeta": { "ignored": true },
              "apps": [
                {
                  "id": "smarttube",
                  "repo": "yuliskov/SmartTube",
                  "name": "SmartTube",
                  "package": "org.smarttube.stable",
                  "versionCode": 1234,
                  "versionName": "24.5",
                  "minSdk": 21,
                  "room": "Video",
                  "note": "开源电视播放器",
                  "desc": "无广告 TV 客户端",
                  "topics": ["android-tv", "video"],
                  "maker": "yuliskov",
                  "stars": 25000,
                  "licence": "GPL-3.0",
                  "trend": 1,
                  "code": "10293",
                  "extraUnknownField": 42,
                  "art": {
                    "icon": "https://raw.githubusercontent.com/yuliskov/SmartTube/master/icon.png"
                  },
                  "apks": [
                    {
                      "name": "SmartTube_arm64-v8a.apk",
                      "abi": "arm64-v8a",
                      "url": "https://github.com/yuliskov/SmartTube/releases/download/24.5/arm64.apk",
                      "size": 20971520,
                      "sha256": "abc"
                    },
                    {
                      "name": "SmartTube_armeabi-v7a.apk",
                      "abi": "",
                      "url": "https://github.com/yuliskov/SmartTube/releases/download/24.5/v7a.apk",
                      "size": 18874368,
                      "sha256": "def"
                    }
                  ],
                  "releases": [
                    { "version": "24.5", "date": "2026-11-20", "notes": "Bug fixes" }
                  ]
                },
                {
                  "id": "arm64only",
                  "repo": "foo/bar",
                  "name": "Arm64OnlyApp",
                  "package": "com.foo.bar",
                  "versionCode": 10,
                  "versionName": "1.0",
                  "minSdk": 26,
                  "room": "Tools",
                  "stars": 100,
                  "code": "88888",
                  "apks": [
                    {
                      "name": "app-aarch64-release.apk",
                      "abi": "",
                      "url": "https://github.com/foo/bar/releases/download/1.0/app.apk",
                      "size": 1048576,
                      "sha256": ""
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val catalog = StoreCatalog.parseCatalogJson(json)
        assertEquals("2026-11-22", catalog.generated)
        assertEquals(2, catalog.apps.size)

        val st = catalog.apps[0]
        assertEquals("org.smarttube.stable", st.pkg)
        assertEquals("视频", StoreCatalog.roomLabel(st.room))

        val n1Apk = StoreCatalog.pickApk(st, listOf("armeabi-v7a"))
        assertNotNull(n1Apk)
        assertEquals("SmartTube_armeabi-v7a.apk", n1Apk!!.name)
        assertEquals("armeabi-v7a", StoreCatalog.abiOf(n1Apk))

        val padApk = StoreCatalog.pickApk(st, listOf("arm64-v8a", "armeabi-v7a"))
        assertNotNull(padApk)
        assertEquals("arm64-v8a", StoreCatalog.abiOf(padApk!!))

        val arm64Only = catalog.apps[1]
        assertEquals("arm64-v8a", StoreCatalog.abiOf(arm64Only.apks[0]))
        assertNull(StoreCatalog.pickApk(arm64Only, listOf("armeabi-v7a")))
        assertNotNull(StoreCatalog.unsupportedReason(arm64Only, sdkInt = 28, supportedAbis = listOf("armeabi-v7a")))
        assertNotNull(StoreCatalog.unsupportedReason(arm64Only, sdkInt = 24, supportedAbis = listOf("arm64-v8a")))
        assertNull(StoreCatalog.unsupportedReason(arm64Only, sdkInt = 28, supportedAbis = listOf("arm64-v8a")))
    }

    @Test
    fun filterApps_supportsCodeNameAndUpdates() {
        val a1 = sampleApp(id = "a1", name = "Kodi", pkg = "org.xbmc.kodi", code = "12345", versionCode = 200, room = "Video", stars = 9000, trend = 2)
        val a2 = sampleApp(id = "a2", name = "Aerial Views", pkg = "com.neilturner.aerialviews", code = "54321", versionCode = 50, room = "Screensavers", stars = 3000, trend = 1)
        val apps = listOf(a1, a2)

        assertEquals(listOf(a1), StoreCatalog.filterApps(apps, query = "12345", mode = BrowseMode.ALL))
        assertEquals(listOf(a2), StoreCatalog.filterApps(apps, query = "屏保", mode = BrowseMode.ALL))
        assertEquals(listOf(a2, a1), StoreCatalog.filterApps(apps, query = "", mode = BrowseMode.TRENDING))

        val installed = mapOf(
            "org.xbmc.kodi" to InstalledAppInfo(versionCode = 190, versionName = "20.0"),
            "com.neilturner.aerialviews" to InstalledAppInfo(versionCode = 50, versionName = "1.0"),
        )
        assertTrue(StoreCatalog.hasUpdate(a1, installed[a1.pkg]))
        assertFalse(StoreCatalog.hasUpdate(a2, installed[a2.pkg]))
        val instList = StoreCatalog.filterApps(apps, query = "", mode = BrowseMode.INSTALLED, installed = installed)
        assertEquals(listOf(a1, a2), instList)
    }

    private fun sampleApp(
        id: String,
        name: String,
        pkg: String,
        code: String,
        versionCode: Long,
        room: String,
        stars: Int,
        trend: Int,
    ) = StoreApp(
        id = id,
        repo = "org/$id",
        name = name,
        pkg = pkg,
        versionCode = versionCode,
        versionName = "1.0",
        minSdk = 21,
        room = room,
        note = "",
        desc = "",
        topics = emptyList(),
        maker = "org",
        stars = stars,
        licence = "MIT",
        archived = false,
        pushed = "",
        downloads = 0L,
        perms = emptyList(),
        version = "1.0",
        date = "",
        certSha256 = "",
        art = StoreArt(),
        apks = listOf(StoreApk("app.apk", "any", "https://github.com/org/$id/releases/download/1.0/app.apk", 1024L, "")),
        releases = emptyList(),
        trend = trend,
        code = code,
    )
}
