package com.aiotvlauncher.data.js

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewGuardTest {

    @Test
    fun isChromiumChildServiceCrash_detectsExactHyperOsWebViewFailure() {
        val err = RuntimeException("Illegal meta data value: the child service doesn't exist")
        assertTrue(WebViewGuard.isChromiumChildServiceCrash("Chrome_ProcessLauncherThread", err))
        assertTrue(WebViewGuard.isChromiumChildServiceCrash("main", err))
        assertTrue(WebViewGuard.isChromiumChildServiceCrash("Chrome_ProcessLauncherThread", RuntimeException("other")))
        assertFalse(WebViewGuard.isChromiumChildServiceCrash("DefaultDispatcher-worker-1", RuntimeException("timeout")))
    }
}
