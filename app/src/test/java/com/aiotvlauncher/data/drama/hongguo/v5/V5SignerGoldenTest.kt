// SPDX-License-Identifier: GPL-3.0-only
// 金标准来自 hongguoTV (GPL-3.0) core/src/test/resources/signing-v5-*.json
// 转成 TSV 是为了绕开 Android org.json 在纯 JVM 单测里是 stub 的问题。
package com.aiotvlauncher.data.drama.hongguo.v5

import org.junit.Assert.assertEquals
import org.junit.Test

class V5SignerGoldenTest {
    private fun rows(name: String): List<Map<String, String>> {
        val lines = javaClass.getResource("/$name.tsv")!!.readText().trim().lines()
        val keys = lines[0].split('\t')
        return lines.drop(1).map { line ->
            val vals = line.split('\t')
            keys.zip(vals).toMap()
        }
    }

    /** v5 AES carrier：AesV3 必须与官方 SDK 逐字节一致。 */
    @Test
    fun matchesCarrierVectors() {
        val data = rows("signing-v5-carrier")
        assertEquals(4, data.size)
        data.forEachIndexed { i, row ->
            val actual = AesV3(hex(row.getValue("key")), row.getValue("ts").toInt(), v5 = true)
                .encrypt(hex(row.getValue("source")), hex(row.getValue("iv")))
            assertEquals("carrier variant $i", row.getValue("encrypted"), actual.hex())
        }
    }

    /** f13 digest：hashF13 必须与官方 SDK 在所有时间戳轮换下一致。 */
    @Test
    fun matchesF13DigestVectors() {
        val data = rows("signing-v5-f13")
        val signer = V5Signer(mobileV5 = true)
        assertEquals(32, data.size)
        data.forEachIndexed { i, row ->
            val result = signer.hashF13(
                hex(row.getValue("query")), hex(row.getValue("body")), row.getValue("ts").toInt(),
            )
            assertEquals("timestamp class $i", row.getValue("digest"), result.copyOf(16).hex())
            assertEquals(20, result.size)
        }
    }

    /** 2026-12-03 7.4.7.32 协议回归：确认 field21=369 与 POST/GET(MD5空串) 均可正常签发三头。 */
    @Test
    fun mobileV5UsesField21_369AndSignsEmptyAndJsonBodies() {
        assertEquals(369, V5Constants.field21)
        val signer = V5Signer(mobileV5 = true)
        val params = linkedMapOf(
            "aid" to "8662",
            "version_code" to "74732",
            "version_name" to "7.4.7.32",
            "channel" to "update_64",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "device_id" to "7123456789012345678",
        )
        val postReq = signer.signPlayback(
            "https://reading.snssdk.com/novel/player/video_model/v1/",
            params,
            """{"video_id":"12345"}""".toByteArray(),
            1796340000000L,
        )
        assertEquals(true, postReq.headers["x-medusa"].orEmpty().isNotBlank())
        assertEquals(true, postReq.headers["x-helios"].orEmpty().isNotBlank())
        assertEquals(true, postReq.headers["x-khronos"].orEmpty().isNotBlank())

        val getReq = signer.signPlayback(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            params,
            ByteArray(0),
            1796340000000L,
        )
        assertEquals(true, getReq.headers["x-medusa"].orEmpty().isNotBlank())

        // 验证原生三层详情解析（官网 SSR / V5 preload / directory all_items）
        val preloadSample = """{"code":0,"data":{"7710503618658454553":{"video_data":{"series_id":"7710503618658454553","series_name":"初见玫瑰","episode_cnt":2,"video_list":[{"vid":"7001","vid_index":1},{"vid":"7002","vid_index":2}]}}}}"""
        val b = com.aiotvlauncher.data.drama.hongguo.HgDetailV5.parsePreloadDetailJson(preloadSample, "7710503618658454553")
        assertEquals("初见玫瑰", b?.series?.title)
        assertEquals(2, b?.episodes?.size)
        assertEquals("7001", b?.episodes?.first()?.id)

        val dirSample = """{"code":0,"data":{"book_id":"7710503618658454553","item_data_list":[{"item_id":"8001"},{"item_id":"8002"}]}}"""
        val dirIds = com.aiotvlauncher.data.drama.hongguo.HgDetailV5.parseDirectoryItemIds(dirSample, "7710503618658454553")
        assertEquals(listOf("8001", "8002"), dirIds)
    }
}
