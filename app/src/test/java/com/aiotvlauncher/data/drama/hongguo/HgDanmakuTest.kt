package com.aiotvlauncher.data.drama.hongguo

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HgDanmakuTest {

    @Test
    fun buildRequestPayloadMatchesOfficialHongguoProtocol() {
        val json = JSONObject(
            HgDanmaku.buildRequestPayload(
                seriesId = "7580000000000000001",
                episodeId = "7580000000000000101",
                startMs = 30_000L,
                durationMs = 135_000L,
                count = 90,
                cursor = """{"start_offset_time":0,"end_offset_time":30000}""",
            )
        )
        assertEquals(8662, json.getInt("aid"))
        assertEquals(601, json.getInt("comment_source"))
        assertEquals(1000, json.getInt("server_channel"))
        assertEquals(20, json.getInt("comment_type"))
        assertEquals(30, json.getInt("group_type"))
        assertEquals("7580000000000000101", json.getString("group_id"))
        assertEquals(90, json.getInt("count"))
        val biz = json.getJSONObject("business_param")
        assertEquals("7580000000000000001", biz.getString("book_id"))
        assertEquals(30_000L, biz.getLong("start_offset_time"))
        assertEquals(135_000L, biz.getLong("playlet_item_duration"))
        assertEquals(4, biz.getJSONArray("need_danmaku_guide_type").length())
    }

    @Test
    fun parseWindowResponseFiltersInvalidRowsAndRespectsWindowEnd() {
        val raw = """
            {
              "code": 0,
              "data": {
                "data_list": [
                  {
                    "comment": {
                      "comment_id": "c2",
                      "common": { "group_id": "758101", "status": 1, "content": { "text": "反转太爽了\n哈哈" } },
                      "expand": { "offset_time": 12500 },
                      "stat": { "digg_count": 88, "add_one_count": 3 }
                    }
                  },
                  {
                    "comment": {
                      "comment_id": "c1",
                      "common": { "group_id": "758101", "status": 1, "content": { "text": "前排打卡" } },
                      "expand": { "offset_time": 2100 },
                      "stat": { "digg_count": 4, "add_one_count": 0 }
                    }
                  },
                  {
                    "comment": {
                      "comment_id": "c_deleted",
                      "common": { "group_id": "758101", "status": 2, "content": { "text": "已删除" } },
                      "expand": { "offset_time": 5000 }
                    }
                  },
                  {
                    "comment": {
                      "comment_id": "c_other_ep",
                      "common": { "group_id": "999999", "status": 1, "content": { "text": "别的集" } },
                      "expand": { "offset_time": 6000 }
                    }
                  }
                ],
                "common_list_info": {
                  "cursor": "{\"start_offset_time\":0,\"end_offset_time\":30000,\"danmaku_count\":8093}",
                  "has_more": true
                },
                "extra": {
                  "next_query_danmaku_list_time": 30000
                }
              }
            }
        """.trimIndent()

        val page = HgDanmaku.parseWindowResponse(raw, "758101", 0L, 120_000L)
        assertNotNull(page)
        assertTrue(page!!.hasMore)
        assertEquals(30_000L, page.nextMs)
        assertEquals(8093L, page.total)
        assertEquals(2, page.items.size)
        assertEquals("c1", page.items[0].id)
        assertEquals("前排打卡", page.items[0].text)
        assertEquals("c2", page.items[1].id)
        assertEquals("反转太爽了 哈哈", page.items[1].text)

        // 当下一窗口已越过本集时长时，hasMore 必须收敛为 false，避免死循环翻页
        val tail = HgDanmaku.parseWindowResponse(raw, "758101", 0L, 30_000L)
        assertNotNull(tail)
        assertFalse(tail!!.hasMore)
    }

    @Test
    fun toDanmakuItemsDeduplicatesSpamAndHighlightsHotComments() {
        val raw = listOf(
            HgDanmaku.RawEntry("1", "哈哈哈哈", 1_000L, diggCount = 2),
            HgDanmaku.RawEntry("2", "哈哈哈哈", 1_500L, diggCount = 1), // 同 2s 桶内重复刷屏，应去重
            HgDanmaku.RawEntry("3", "哈哈哈哈", 5_000L, diggCount = 1), // 不同时间桶保留
            HgDanmaku.RawEntry("4", "名场面来了！", 3_000L, diggCount = 120, addOneCount = 15),
        )
        val items = HgDanmaku.toDanmakuItems(raw)
        assertEquals(3, items.size)
        assertEquals(1_000L, items[0].timeMs)
        assertEquals(0xFFFFFFFF.toInt(), items[0].color)
        assertEquals("名场面来了！", items[1].text)
        assertEquals(0xFFFFE082.toInt(), items[1].color)
        assertEquals(5_000L, items[2].timeMs)
    }

    @Test
    fun hongguoCoreClasspathResourcesAreBundled() {
        val loader = com.hongguotv.nativeapp.HongguoViewHost::class.java.classLoader
        val required = listOf(
            "remote.html",
            "opencc/STCharacters.txt",
            "opencc/STPhrases.txt",
            "opencc/TSCharacters.txt",
            "opencc/TSPhrases.txt",
            "opencc/TWVariants.txt",
        )
        for (path in required) {
            assertNotNull("Missing hongguo-core resource: $path", loader?.getResourceAsStream(path))
        }
    }
}
