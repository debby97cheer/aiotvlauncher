package com.aiotvlauncher.feature.bili

import com.aiotvlauncher.data.bili.BiliVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BiliNavStateTest {

    private fun sampleVideo(bvid: String) = BiliVideo(
        bvid = bvid,
        title = "Video $bvid",
        cover = null,
    )

    @Test
    fun homeDetailReturn_preservesOriginalVideoAnchor() {
        val stack = BiliReturnStack()
        stack.push(BiliRoute.Home, "BV1xx411c7mD")

        val back = stack.popOrHome()
        assertEquals(BiliRoute.Home, back)
        assertEquals("BV1xx411c7mD", stack.anchorFor(BiliRoute.Home))
    }

    @Test
    fun nestedRelatedDetails_unwindBackToOriginAndKeepOriginalAnchor() {
        val stack = BiliReturnStack()
        val videoA = sampleVideo("BV1AAA")
        val videoB = sampleVideo("BV1BBB")

        stack.push(BiliRoute.Search, videoA.bvid)
        stack.push(BiliRoute.Detail(videoA), videoB.bvid)

        assertEquals(BiliRoute.Detail(videoA), stack.popOrHome())
        assertEquals(BiliRoute.Search, stack.popOrHome())
        assertEquals(videoA.bvid, stack.anchorFor(BiliRoute.Search))
    }

    @Test
    fun directPlayAndFavorites_keepIndependentAnchorsPerRoute() {
        val stack = BiliReturnStack()
        val favRoute = BiliRoute.Favorites(folderId = 1001L, title = "默认收藏夹")

        stack.recordAnchor(BiliRoute.Live, "live:12345")
        stack.push(BiliRoute.Mine)
        stack.push(favRoute, "BV1FAV001")

        assertEquals(favRoute, stack.popOrHome())
        assertEquals("BV1FAV001", stack.anchorFor(favRoute))
        assertEquals("live:12345", stack.anchorFor(BiliRoute.Live))
        assertEquals(BiliRoute.Mine, stack.popOrHome())
    }

    @Test
    fun clearAnchorAndMaxDepth_behavePredictably() {
        val stack = BiliReturnStack(maxDepth = 3)
        stack.push(BiliRoute.Home, "BV1HOME")
        stack.clearAnchor(BiliRoute.Home)
        assertNull(stack.anchorFor(BiliRoute.Home))

        stack.clearStack()
        stack.push(BiliRoute.Home)
        stack.push(BiliRoute.Mine)
        stack.push(BiliRoute.Search)
        stack.push(BiliRoute.Dynamic)
        assertEquals(3, stack.depth)
        assertEquals(BiliRoute.Dynamic, stack.popOrHome())
        assertEquals(BiliRoute.Search, stack.popOrHome())
        assertEquals(BiliRoute.Mine, stack.popOrHome())
        assertEquals(BiliRoute.Home, stack.popOrHome())
    }
}
