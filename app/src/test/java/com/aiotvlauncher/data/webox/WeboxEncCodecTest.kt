package com.aiotvlauncher.data.webox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WeboxEncCodecTest {

    private val testKey1 = ByteArray(32) { (it * 7 + 3).toByte() }
    private val testKey2 = ByteArray(32) { (it * 11 + 5).toByte() }

    @Test
    fun roundTrip_encryptAndDecryptMatchesWbxjs1Format() {
        val sampleJs = """
            WeBox.define({
              api: "1.3",
              id: "dev.webox.sample.enc",
              name: "示例加密源",
              version: "2.1.0",
              category: "js",
              async list(ctx, req) { return []; },
              async search(ctx, req) { return []; },
              async detail(ctx, req) { return {}; },
              async play(ctx, req) { return {}; }
            });
        """.trimIndent()
        val iv = ByteArray(12) { (it + 1).toByte() }
        val encBytes = WeboxEncCodec.encryptForTest(
            plain = sampleJs.toByteArray(Charsets.UTF_8),
            keyId = 1,
            key = testKey1,
            iv = iv,
        )
        val encText = encBytes.toString(Charsets.US_ASCII)
        assertTrue(encText.startsWith("WBXJS1."))
        assertEquals(1, WeboxEncCodec.peekKeyId(encText))

        val plain = WeboxEncCodec.decrypt(encBytes, mapOf(1 to testKey1, 2 to testKey2))
        assertEquals(sampleJs, plain.toString(Charsets.UTF_8))
    }

    @Test
    fun readScriptSource_decryptsFileUsingKeysJsonAndParsesWeboxScript() {
        val dir = Files.createTempDirectory("webox_enc_test").toFile()
        try {
            WeboxEncCodec.invalidateKeyCache()
            val sampleJs = """
                WeBox.define({
                  api: "1.3",
                  id: "dev.webox.demo.movies",
                  name: "影视加密测试",
                  version: "1.0.5",
                  async list(ctx, req) {},
                  async play(ctx, req) {}
                });
            """.trimIndent()
            val encFile = File(dir, "demo.webox.enc")
            encFile.writeBytes(WeboxEncCodec.encryptForTest(sampleJs.toByteArray(Charsets.UTF_8), 2, testKey2))

            // 1) 未放密钥文件时应返回清晰的缺失密钥提示
            val missing = WeboxEncCodec.readScriptSource(encFile, listOf(dir))
            assertTrue(missing is WeboxEncCodec.ReadResult.Failure)
            assertTrue((missing as WeboxEncCodec.ReadResult.Failure).reason.contains("webox-script-keys.json"))

            // 2) 放入 webox-script-keys.json 后应自动解密并解析出 WeBox.define 元数据
            val b64Key2 = WeboxEncCodec.encodeBase64UrlNoPad(testKey2).replace('-', '+').replace('_', '/')
            val pad = (4 - b64Key2.length % 4) % 4
            val keyJson = """{"2": "${b64Key2 + "=".repeat(pad)}"}"""
            File(dir, WeboxEncCodec.KEYS_FILE_NAME).writeText(keyJson, Charsets.UTF_8)
            WeboxEncCodec.invalidateKeyCache()

            val ok = WeboxEncCodec.readScriptSource(encFile, listOf(dir))
            assertTrue("期望解密成功，实际：$ok", ok is WeboxEncCodec.ReadResult.Plain)
            val plain = ok as WeboxEncCodec.ReadResult.Plain
            assertTrue(plain.encrypted)
            assertEquals(2, plain.keyId)

            val script = WeboxScript.parse(encFile, plain.source, encrypted = plain.encrypted)
            assertTrue("解析失败：${script.error}", script.ok)
            assertEquals("dev.webox.demo.movies", script.id)
            assertEquals("影视加密测试", script.name)
            assertEquals("1.0.5", script.version)
            assertTrue(script.encrypted)
            assertTrue(script.summary.contains("ENC"))
        } finally {
            WeboxEncCodec.invalidateKeyCache()
            dir.deleteRecursively()
        }
    }

    @Test(expected = Exception::class)
    fun decrypt_rejectsTamperedCiphertextOrWrongKey() {
        val enc = WeboxEncCodec.encryptForTest("WeBox.define({})".toByteArray(), 1, testKey1)
        WeboxEncCodec.decrypt(enc, mapOf(1 to testKey2))
    }

    @Test
    fun openSourceShell_doesNotBundleAnyWeboxScriptsOrKeys() {
        val weboxAssets = File("src/main/assets/webox")
        assertFalse("开源空壳版不应随包内置 WeBox 密钥或脚本目录", weboxAssets.exists())
    }

    @Test
    fun weboxScriptParse_handlesMetaHelperConfigJsonHugeBase64IconAndConstVersion() {
        val hugeIcon = "data:image/png;base64," + "A".repeat(32_000)
        val appV7Js = """
            (function () {
            'use strict';
            const CONFIG = {
              "id": "dev.webox.native.montage",
              "name": "蒙太奇",
              "version": "2.0.3"
            };
            function meta(options = {}) {
              return { api: '1.5', id: CONFIG.id, name: CONFIG.name, version: '1.0.0', ...options };
            }
            WeBox.define(meta({
              version: '1.0.3',
              icon: "$hugeIcon",
              requires: ['crypto'],
              async filters(ctx) { return []; },
              async list(ctx, req) { return []; },
              async search(ctx, req) { return []; },
              async detail(ctx, req) { return {}; },
              async play(ctx, req) { return {}; }
            }));
            })();
        """.trimIndent()
        val parsed = WeboxScript.parse(File("蒙太奇.webox.enc"), appV7Js, encrypted = true)
        assertTrue("期望解析成功，实际：${parsed.error}", parsed.ok)
        assertEquals("dev.webox.native.montage", parsed.id)
        assertEquals("蒙太奇", parsed.name)
        assertEquals("1.0.3", parsed.version)
        assertEquals("1.5", parsed.api)
        assertTrue(parsed.handlers.containsAll(setOf("filters", "list", "search", "detail", "play")))

        val constVerJs = """
            const SOURCE_VERSION = '0.1.36';
            WeBox.define({api:'1.5',id:'dev.webox.hongguo',name:'红果短剧',version:SOURCE_VERSION,filters,list,search,detail,play});
        """.trimIndent()
        val hg = WeboxScript.parse(File("红果短剧.webox.enc"), constVerJs, encrypted = true)
        assertTrue(hg.ok)
        assertEquals("0.1.36", hg.version)
        assertTrue(hg.handlers.containsAll(setOf("filters", "list", "search", "detail", "play")))
    }
}
