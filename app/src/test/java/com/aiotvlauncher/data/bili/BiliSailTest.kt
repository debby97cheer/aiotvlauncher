package com.aiotvlauncher.data.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliSailTest {

    @Test
    fun wbiMixinAndSignParams_producesDeterministicWrid() {
        val imgUrl = "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"
        val subUrl = "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
        val imgKey = BiliWbi.extractKeyFromUrl(imgUrl)
        val subKey = BiliWbi.extractKeyFromUrl(subUrl)
        assertEquals("7cd084941338484aae1ad9425b84077c", imgKey)
        assertEquals("4932caff0ff746eab6f01bf08b70ac45", subKey)

        val mixin = BiliWbi.mixinKey(imgKey, subKey)
        assertEquals("ea1db124af3c7062474693fa704f4ff8", mixin)

        val signed = BiliWbi.signParams(
            params = mapOf("foo" to "114", "bar" to "514", "zab" to "1919810"),
            imgKey = imgKey,
            subKey = subKey,
            wtsSec = 1702204169L,
        )
        assertTrue(signed.contains("bar=514&foo=114&wts=1702204169&zab=1919810&w_rid="))
        assertEquals("8f6f2b5b3d485fe1886cec6a0be8c5d4", signed.substringAfter("w_rid="))
    }

    @Test
    fun applyCdn_handlesNoPcdnAndMirrorHostRewrite() {
        val pcdn = "https://upos-sz-mirrorcos.mcdn.bilivideo.cn/upgcxcode/1.m4s"
        val normal = "https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/1.m4s"

        assertEquals(normal, BiliDash.applyCdn(pcdn, listOf(normal), BiliCdnMode.NO_PCDN))
        assertEquals(
            "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/1.m4s",
            BiliDash.applyCdn(normal, emptyList(), BiliCdnMode.TENCENT),
        )
        assertEquals(
            "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/1.m4s",
            BiliDash.applyCdn(normal, emptyList(), BiliCdnMode.ALI),
        )
    }

    @Test
    fun filterVideos_filtersMinViewsDurationAndKeywords() {
        val v1 = BiliVideo(bvid = "BV1", title = "正常长视频教程", cover = null, views = 5000, durationSec = 180)
        val v2 = BiliVideo(bvid = "BV2", title = "低播短视频", cover = null, views = 50, durationSec = 20)
        val v3 = BiliVideo(bvid = "BV3", title = "营销号剪辑", cover = null, views = 9000, durationSec = 200)

        val out = BiliSettings.filterVideos(
            listOf(v1, v2, v3),
            minViews = 500,
            minDur = 60,
            keywordsRaw = "营销号,广告",
        )
        assertEquals(listOf(v1), out)
    }
}
