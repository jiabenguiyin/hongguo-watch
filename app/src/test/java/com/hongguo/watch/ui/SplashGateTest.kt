// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SplashGateTest {
    @Before
    fun reset() {
        SplashGate.resetForTests()
    }

    @Test
    fun coldSplashOnlyOncePerProcess() {
        SplashGate.onApplicationCreated()
        assertTrue(SplashGate.consumeColdSplash())
        assertFalse(SplashGate.consumeColdSplash())
    }

    @Test
    fun homeReadyNotifiesListener() {
        var hit = false
        SplashGate.setHomeReadyListener { hit = true }
        assertFalse(SplashGate.isHomeReady())
        SplashGate.notifyHomeReady()
        assertTrue(SplashGate.isHomeReady())
        assertTrue(hit)
        // idempotent
        hit = false
        SplashGate.notifyHomeReady()
        assertFalse(hit)
    }

    @Test
    fun lateListenerSeesExistingReady() {
        SplashGate.notifyHomeReady()
        var hit = false
        SplashGate.setHomeReadyListener { hit = true }
        assertTrue(hit)
    }
}
