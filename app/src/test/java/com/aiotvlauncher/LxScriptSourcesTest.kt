package com.aiotvlauncher

import com.aiotvlauncher.data.ext.BuiltinExtRepos
import com.aiotvlauncher.data.ext.ExtensionStore
import com.aiotvlauncher.data.gate.HiddenGate
import com.aiotvlauncher.data.music.MusicSourceDef
import com.aiotvlauncher.data.music.MusicSourceKind
import com.aiotvlauncher.data.music.MusicSourceStore
import com.aiotvlauncher.data.providers.BuiltinLiveSources
import com.aiotvlauncher.data.reader.BuiltinSources as ReaderBuiltinSources
import com.aiotvlauncher.data.reader.builtin.BuiltinSites
import com.aiotvlauncher.data.tmdb.Tmdb
import com.aiotvlauncher.data.tvbox.BuiltinSources as TvBoxBuiltinSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 开源空壳版洁净度守护测试：确保仓库与构建产物不残留任何内置片源、第三方脚本或个人密钥。 */
class LxScriptSourcesTest {

    @Test
    fun `open source shell bundles zero third-party source assets or hardcoded keys`() {
        val forbiddenDirs = listOf(
            "music_sources",
            "webox",
            "sources",
            "extensions",
            "quange_sources",
            "anime_plugins",
        )
        for (dirName in forbiddenDirs) {
            assertFalse("开源版不应包含内置资产目录: $dirName", File("src/main/assets/$dirName").exists())
        }
        assertTrue("开源版不应内置 TVBox 采集站", TvBoxBuiltinSources.sites.isEmpty())
        assertTrue("开源版不应内置 TVBox 社区仓", TvBoxBuiltinSources.presets.isEmpty())
        assertTrue("开源版不应内置直播源", BuiltinLiveSources.all.isEmpty())
        assertTrue("开源版不应内置书源", ReaderBuiltinSources.bundles.isEmpty())
        assertTrue("开源版不应内置小说站点", BuiltinSites.ALL.isEmpty())
        assertTrue("开源版不应内置扩展仓库", BuiltinExtRepos.ALL.isEmpty())
        assertEquals("", ExtensionStore.DEFAULT_REPO)
        assertEquals("", Tmdb.DEFAULT_API_KEY)
        assertFalse("开源版不应暴露 NSFW 开关", HiddenGate.showNsfwToggle)
        assertEquals(listOf("builtin-bili"), MusicSourceStore.coreBuiltins.map { it.key })
        val weboxStoreSrc = File("src/main/java/com/aiotvlauncher/data/webox/WeboxStore.kt").readText()
        assertFalse(
            "开源版 WeBox 目录必须与私有版 NextTV/webox 彻底隔离",
            weboxStoreSrc.contains("\"NextTV/webox\""),
        )
        // 开源合规守卫：根目录必须为 GPL-3.0，且不含闭源二进制、第三方插件/jar 包与私有 quange 模块
        val rootLicense = File("../LICENSE").readText()
        assertTrue("根目录 LICENSE 必须为 GPL-3.0", rootLicense.contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue("根目录应包含 THIRD_PARTY_NOTICES.md", File("../THIRD_PARTY_NOTICES.md").isFile)
        val forbiddenRootPaths = listOf(
            "../thunder",
            "../tools/goproxy",
            "../tools/cs",
            "../tools/jars",
            "../tools/runtime.jar",
            "src/main/java/com/aiotvlauncher/data/drama/quange",
        )
        for (p in forbiddenRootPaths) {
            assertFalse("开源仓不应包含非开源/第三方二进制残留: $p", File(p).exists())
        }
    }

    @Test
    fun `MusicSourceStore still supports user-imported js script URLs`() {
        assertEquals(
            MusicSourceKind.LX_SCRIPT,
            MusicSourceStore.detectKind("https://example.com/custom-music-source.js"),
        )
        val def = MusicSourceDef(
            key = "u_custom",
            name = "自定义脚本源",
            kind = MusicSourceKind.LX_SCRIPT,
            url = "https://example.com/plugin.js",
            builtin = false,
        )
        assertTrue(def.urlOk)
    }
}
