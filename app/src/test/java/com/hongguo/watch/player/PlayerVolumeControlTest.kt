package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerVolumeControlTest {
    @Test
    fun minFractionIsMute() {
        assertEquals(0f, PlayerVolumeControl.MIN_FRACTION)
    }

    @Test
    fun clampAllowsZeroMute() {
        assertEquals(0f, PlayerVolumeControl.clampFraction(0f), 1e-6f)
        assertEquals(0f, PlayerVolumeControl.clampFraction(-0.2f), 1e-6f)
        assertEquals(1f, PlayerVolumeControl.clampFraction(1.5f), 1e-6f)
    }

    @Test
    fun resolveZeroMutesStreamAndPlayerGain() {
        val applied = PlayerVolumeControl.resolve(0f, maxStream = 15)
        assertEquals(0, applied.streamIndex)
        assertEquals(0f, applied.playerGain, 1e-6f)
        assertEquals(0, applied.percent)
        assertEquals(0f, applied.fraction, 1e-6f)
    }

    @Test
    fun resolveOnePercentOnTypicalFifteenStepStream() {
        // 手表常见 max=15：仅系统档最低非零 ≈6.7%；拆增益后可达 1%。
        val applied = PlayerVolumeControl.resolve(0.01f, maxStream = 15)
        assertEquals(1, applied.streamIndex)
        assertEquals(1, applied.percent)
        assertEquals(0.01f, applied.fraction, 1e-6f)
        assertTrue(applied.playerGain in 0.14f..0.16f)
        val effective = applied.streamIndex / 15f * applied.playerGain
        assertEquals(0.01f, effective, 1e-5f)
    }

    @Test
    fun resolveFullVolumeKeepsUnityGain() {
        val applied = PlayerVolumeControl.resolve(1f, maxStream = 15)
        assertEquals(15, applied.streamIndex)
        assertEquals(1f, applied.playerGain, 1e-6f)
        assertEquals(100, applied.percent)
    }

    @Test
    fun playerGainNeverExceedsOne() {
        for (max in listOf(10, 15, 25)) {
            var f = 0f
            while (f <= 1f + 1e-6f) {
                val applied = PlayerVolumeControl.resolve(f, max)
                assertTrue(
                    "gain=${applied.playerGain} at f=$f max=$max",
                    applied.playerGain in 0f..1f + 1e-6f,
                )
                f += 0.01f
            }
        }
    }

    @Test
    fun mutedStreamReadsAsZero() {
        assertEquals(0f, PlayerVolumeControl.fractionFromStream(0, 15), 1e-6f)
        assertEquals(1f / 15f, PlayerVolumeControl.fractionFromStream(1, 15), 1e-6f)
    }
}
