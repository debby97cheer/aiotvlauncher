package com.aiotvlauncher.data.drama.hongguo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 与 Go 版 `sign6_test.go` / `sign6_regression_test.go` 对应的单元测试。
 *
 * 断言全部来自 Go 测试；回归用例里的期望值是 upstream pure-sign.js 产出的，
 * 用来固定 hashF13 的三条分支与 medusa 的结构，而不是本实现自证。
 */
class HgSign6Test {

    private val testURL =
        "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1/?" +
            "device_id=3470001122334455&version_name=7.1.3.32&ts=1761123456&_rticket=1761123456789"
    private val testBody = """{"vid":"7693917197759958040","client":"Android"}"""
    private val testKhronos = 1761123456L

    private val headerKeys = listOf(
        "x-gorgon", "x-khronos", "x-ladon", "x-argus", "x-helios", "x-medusa",
    )

    private fun hex(b: ByteArray): String = HgSign6.hexForTest(b)

    // ---------------------------------------------------------------- SM3

    @Test
    fun sm3KnownVectors() {
        val cases = listOf(
            "abc" to "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0",
            "" to "1ab21d8355cfa17f8e61194831e81a8f22bec8c728fefb747ed035eb5082aa2b",
            "abcd".repeat(16) to "debe9ff92275b8a138604889c18e5a4d6fdb70e5387e5765293dcba39c0c5732",
        )
        for ((input, want) in cases) {
            val got = hex(HgSign6.sm3ForTest(input.toByteArray(Charsets.UTF_8)))
            assertEquals("SM3($input)", want, got)
        }
    }

    // ---------------------------------------------------------------- Sign

    @Test
    fun signReturnsSixHeaders() {
        val out = HgSign6.sign(testURL, testBody.toByteArray(Charsets.UTF_8), testKhronos)
        assertEquals("签名头数量", 6, out.size)
        for (k in headerKeys) {
            assertNotNull("缺少签名头 $k", out[k])
            assertTrue("签名头 $k 为空", out[k]!!.isNotEmpty())
        }
        assertEquals("x-khronos", testKhronos.toString(), out["x-khronos"])

        val ladon = Base64.getDecoder().decode(out["x-ladon"])
        assertEquals("x-ladon 长度", 4, ladon.size)
        assertEquals("x-ladon", hex(HgSign6.be32ForTest(testKhronos.toInt())), hex(ladon))

        val argus = Base64.getDecoder().decode(out["x-argus"])
        assertEquals("x-argus 长度", 4, argus.size)
        assertEquals("x-argus", hex(HgSign6.le32ForTest(testKhronos.toInt())), hex(argus))

        val gorgon = out["x-gorgon"]!!
        assertTrue("x-gorgon 前缀: $gorgon", gorgon.startsWith("8404"))
        assertTrue("x-gorgon 应为合法 hex: $gorgon", gorgon.matches(Regex("(?i)[0-9a-f]+")))

        for (k in listOf("x-helios", "x-medusa")) {
            val b = Base64.getDecoder().decode(out[k])
            assertTrue("$k 不应为空", b.isNotEmpty())
        }
    }

    // ----------------------------------------------------------- BranchOf

    @Test
    fun branchOfStableAndInRange() {
        val body = testBody.toByteArray(Charsets.UTF_8)
        val first = HgSign6.branchOf(testURL, body, testKhronos)
        assertTrue("BranchOf = $first, 超出 0..2", first in 0..2)
        for (i in 0 until 20) {
            assertEquals("第 $i 次 BranchOf 与首次不一致", first, HgSign6.branchOf(testURL, body, testKhronos))
        }
        val seen = HashSet<Int>()
        for (ts in 1761123400L until 1761123460L) {
            val u = testURL + "&ts=" + ts
            val b = HgSign6.branchOf(u, body, ts)
            assertTrue("BranchOf($ts) = $b, 超出 0..2", b in 0..2)
            seen.add(b)
        }
    }

    // ------------------------------------------------------ hashF13 分支

    @Test
    fun hashF13AllBranches() {
        val counts = HashMap<Int, Int>()
        val body = testBody.toByteArray(Charsets.UTF_8)
        val bodyMd5 = HgSign6.md5ForTest(body)
        for (ts in 1761123400L until 1761123600L) {
            val u = testURL + "&ts=" + ts
            val b = HgSign6.branchOf(u, body, ts)
            counts[b] = (counts[b] ?: 0) + 1
            val qs = HgSign6.sm3ForTest(HgSign6.queryOfForTest(u).toByteArray(Charsets.UTF_8))
            val got = HgSign6.hashF13ForTest(qs, bodyMd5, HgSign6.le32ForTest(ts.toInt()), ts)
            when (b) {
                1 -> assertEquals("ts=$ts branch=1 长度", 36, got.size)
                else -> assertEquals("ts=$ts branch=$b 长度", 20, got.size)
            }
            if (ts == 1761123400L || counts[b] == 1) {
                val out = HgSign6.sign(u, body, ts)
                assertEquals("ts=$ts 的 Sign 头数量", 6, out.size)
            }
        }
        println("200 个时间点的分支分布: $counts")
    }

    // -------------------------------------------------------------- 边界

    @Test
    fun signNoPanicOnEdgeInputs() {
        val body = testBody.toByteArray(Charsets.UTF_8)
        for (i in 0 until 8) {
            val out = HgSign6.sign(testURL, body, testKhronos)
            assertEquals("第 $i 次调用返回 ${out.size} 个头", 6, out.size)
        }
        val cases: List<Pair<String, ByteArray?>> = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1/" to null,
            "https://api5-normal-sinfonlineb.fqnovel.com/x?" to ByteArray(0),
            "https://api5-normal-sinfonlineb.fqnovel.com/x?device_id=&version_name=" to body,
        )
        for ((url, b) in cases) {
            val out = HgSign6.sign(url, b, testKhronos)
            for (k in headerKeys) {
                assertTrue("url=$url 的 $k 为空", out[k]!!.isNotEmpty())
            }
            val br = HgSign6.branchOf(url, b, testKhronos)
            assertTrue("url=$url BranchOf = $br", br in 0..2)
        }
    }

    // ---------------------------------------------------------- 回归（Go）

    private val regURL =
        "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1/?" +
            "ac=wifi&channel=update_64&aid=8662&app_name=novelread&version_code=71332" +
            "&version_name=7.1.3.32&device_platform=android&os=android&ssmix=a" +
            "&device_type=25053RT47C&device_brand=Redmi&language=zh&os_api=36&os_version=16" +
            "&manifest_version_code=71332&resolution=1280*2772&dpi=520" +
            "&update_version_code=71332&host_abi=arm64-v8a&dragon_device_type=phone" +
            "&pv_player=71332&compliance_status=0&need_personal_recommend=1" +
            "&player_so_load=1&is_android_pad_screen=0&device_id=1026319320098880" +
            "&iid=1026319320102976&ts=1793681134&_rticket=1793681134056"
    private val regBody =
        """{"biz_param":{"detail_page_version":0,"device_level":3,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["7575846175115332632"]}}"""
    private val regKhronos = 1793681134L

    /** upstream pure-sign.js 对 (regURL, regBody, regKhronos) 的 hashF13 branch 0 值。 */
    private val regHashF13 = "11b4f121299ee0b6b4dde648de6711428feda81a"

    @Test
    fun regressionHashF13Branch0() {
        val body = regBody.toByteArray(Charsets.UTF_8)
        assertEquals("BranchOf 必须命中 0", 0, HgSign6.branchOf(regURL, body, regKhronos))
        val got = hex(
            HgSign6.hashF13ForTest(
                HgSign6.sm3ForTest(HgSign6.queryOfForTest(regURL).toByteArray(Charsets.UTF_8)),
                HgSign6.md5ForTest(body),
                HgSign6.le32ForTest(regKhronos.toInt()),
                regKhronos,
            ),
        )
        assertEquals("hashF13 与 upstream 不一致", regHashF13, got)
    }

    @Test
    fun regressionPlaybackHeaders() {
        val out = HgSign6.sign(regURL, regBody.toByteArray(Charsets.UTF_8), regKhronos)
        for (k in headerKeys) {
            assertTrue("header $k is empty", out[k]!!.isNotEmpty())
        }
        assertEquals("x-khronos", "1793681134", out["x-khronos"])
        assertEquals("x-argus", "7mbpag==", out["x-argus"])
        assertEquals("x-ladon", "aulm7g==", out["x-ladon"])

        val gorgon = out["x-gorgon"]!!
        assertEquals("x-gorgon 长度", 52, gorgon.length)
        assertTrue("x-gorgon 前缀", gorgon.startsWith("8404"))
        assertTrue("x-gorgon 应为合法 hex", gorgon.matches(Regex("(?i)[0-9a-f]+")))

        val helios = Base64.getDecoder().decode(out["x-helios"])
        val n = helios.size - 4
        assertTrue("x-helios payload 长度 = ${helios.size}, want 4 + 16*k", n > 0 && n % 16 == 0)

        val medusa = Base64.getDecoder().decode(out["x-medusa"])
        assertTrue("x-medusa 长度 = ${medusa.size}, want 700..800", medusa.size in 700..800)
        val versionBytes = byteArrayOf(
            0x03, 0x00, 0x00, 0x00,
            0xf7.toByte(), 0xe8.toByte(), 0x5f, 0xfa.toByte(),
            0xd7.toByte(), 0xd7.toByte(), 0xdc.toByte(), 0x3b,
            0xd6.toByte(), 0x2a, 0xc8.toByte(), 0x70,
            0x57, 0xcf.toByte(), 0x61, 0x18,
        )
        val kh = regKhronos.toInt()
        val expectPrefix = ByteArray(20)
        for (p in 0 until 20 step 4) {
            val v = HgSign6.le32ForTest(
                ((versionBytes[p].toInt() and 0xff) or
                    ((versionBytes[p + 1].toInt() and 0xff) shl 8) or
                    ((versionBytes[p + 2].toInt() and 0xff) shl 16) or
                    ((versionBytes[p + 3].toInt() and 0xff) shl 24)) xor kh,
            )
            System.arraycopy(v, 0, expectPrefix, p, 4)
        }
        assertEquals(
            "x-medusa prefix",
            hex(expectPrefix),
            hex(medusa.copyOfRange(0, 20)),
        )
    }
}
