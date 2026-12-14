package com.aiotvlauncher.feature.player

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Test

class LivePlayerInputTest {

    @Test
    fun resolveKeyAction_mapsUpDownChannelAndMenuKeysCorrectly() {
        assertEquals(
            LivePlayerInput.KeyAction.PREV_CHANNEL,
            LivePlayerInput.resolveKeyAction(Key.DirectionUp, KeyEvent.KEYCODE_DPAD_UP),
        )
        assertEquals(
            LivePlayerInput.KeyAction.NEXT_CHANNEL,
            LivePlayerInput.resolveKeyAction(Key.DirectionDown, KeyEvent.KEYCODE_DPAD_DOWN),
        )
        assertEquals(
            LivePlayerInput.KeyAction.NEXT_CHANNEL,
            LivePlayerInput.resolveKeyAction(Key.Unknown, KeyEvent.KEYCODE_CHANNEL_UP),
        )
        assertEquals(
            LivePlayerInput.KeyAction.PREV_CHANNEL,
            LivePlayerInput.resolveKeyAction(Key.Unknown, KeyEvent.KEYCODE_CHANNEL_DOWN),
        )
        assertEquals(
            LivePlayerInput.KeyAction.OPEN_CONTROLS_ROW,
            LivePlayerInput.resolveKeyAction(Key.DirectionCenter, KeyEvent.KEYCODE_DPAD_CENTER),
        )
        assertEquals(
            LivePlayerInput.KeyAction.OPEN_CHANNEL_LIST,
            LivePlayerInput.resolveKeyAction(Key.Menu, KeyEvent.KEYCODE_MENU),
        )
        assertEquals(
            LivePlayerInput.KeyAction.OPEN_CHANNEL_LIST,
            LivePlayerInput.resolveKeyAction(Key.DirectionLeft, KeyEvent.KEYCODE_DPAD_LEFT),
        )
        assertEquals(
            LivePlayerInput.KeyAction.OPEN_LINE_PICKER,
            LivePlayerInput.resolveKeyAction(Key.DirectionRight, KeyEvent.KEYCODE_DPAD_RIGHT),
        )
        assertEquals(
            LivePlayerInput.KeyAction.NONE,
            LivePlayerInput.resolveKeyAction(Key.Back, KeyEvent.KEYCODE_BACK),
        )
    }

    @Test
    fun resolveSwipeDelta_matchesNaturalTouchDirectionsAndThreshold() {
        val threshold = 100f
        assertEquals(0, LivePlayerInput.resolveSwipeDelta(0f, threshold))
        assertEquals(0, LivePlayerInput.resolveSwipeDelta(-99f, threshold))
        assertEquals(0, LivePlayerInput.resolveSwipeDelta(99f, threshold))
        // 上滑切下一台 (+1)，下滑切上一台 (-1)
        assertEquals(1, LivePlayerInput.resolveSwipeDelta(-120f, threshold))
        assertEquals(-1, LivePlayerInput.resolveSwipeDelta(120f, threshold))
    }

    @Test
    fun livePrewarmerAndPlaybackRouting_handleOttIptvDomesticAndHlsLiveSegments() {
        assertEquals(
            com.aiotvlauncher.data.net.PlaybackHttp.StreamRegion.DOMESTIC,
            com.aiotvlauncher.data.net.PlaybackHttp.classifyStream("http://mursor.ottiptv.cc/live/cctv1.m3u8"),
        )
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000
            hd/index.m3u8
        """.trimIndent()
        assertEquals(
            "https://cdn.example.com/live/hd/index.m3u8",
            LiveChannelPrewarmer.parseFirstVariantUrl(master, "https://cdn.example.com/live/master.m3u8"),
        )
        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            seg_10.ts
            #EXTINF:4.0,
            seg_11.ts
            #EXTINF:4.0,
            seg_12.ts
            #EXTINF:4.0,
            seg_13.ts
            #EXTINF:4.0,
            seg_14.ts
        """.trimIndent()
        assertEquals(
            listOf("https://cdn.example.com/live/hd/seg_12.ts"),
            LiveChannelPrewarmer.pickInitialLiveSegments(media, "https://cdn.example.com/live/hd/index.m3u8"),
        )
    }
}
