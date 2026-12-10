// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.StreamFailover
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackQualityConsentTest {
    @Test
    fun remembersBothChoicesWhenReturningToTheirOwnSeries() {
        val consent = PlaybackQualityConsent()
        assertNull(consent.choice("series-a"))
        assertNull(consent.choice("series-b"))

        consent.remember("series-a", allow = true)
        consent.remember("series-b", allow = false)

        assertEquals(true, consent.choice("series-a"))
        assertEquals(false, consent.choice("series-b"))
        assertNull(consent.choice("series-c"))
    }

    @Test
    fun newPlayerOrChangedQualityConfigurationRequiresNewConsent() {
        val consent = PlaybackQualityConsent()
        consent.remember("series-a", allow = true)
        consent.remember("series-b", allow = false)

        val newPlayer = PlaybackQualityConsent()
        assertNull(newPlayer.choice("series-a"))
        assertNull(newPlayer.choice("series-b"))

        consent.clear()
        assertNull(consent.choice("series-a"))
        assertNull(consent.choice("series-b"))
        consent.remember("series-a", allow = false)
        assertEquals(false, consent.choice("series-a"))
    }

    @Test
    fun fallbackUsesLowestActualQualityEvenBetweenSettingsPresets() {
        val lower = rendition(540)
        val higher = rendition(720)
        val renditions = listOf(rendition(1080), higher, lower, rendition(480))

        assertEquals(
            540,
            PlaybackQualityConsent.lowestFallback(renditions, cap = 480, avcOnly = false, excluded = emptySet()),
        )
        assertEquals(
            720,
            PlaybackQualityConsent.lowestFallback(renditions, cap = 540, avcOnly = false, excluded = emptySet()),
        )
    }

    @Test
    fun fallbackIgnoresUnknownQualityWrongCodecInvalidUrlFailedRungAndOver1080() {
        val failed = rendition(1080)
        val hevc = rendition(540, codec = "bytevc1")
        val renditions = listOf(
            rendition(0), rendition(480), hevc, rendition(720, url = " "), failed, rendition(1440),
        )
        val excluded = setOf(StreamFailover.key(failed))

        assertNull(PlaybackQualityConsent.lowestFallback(renditions, cap = 480, avcOnly = true, excluded = excluded))
        assertEquals(
            540,
            PlaybackQualityConsent.lowestFallback(renditions, cap = 480, avcOnly = false, excluded = excluded),
        )
    }

    private fun rendition(quality: Int, codec: String = "h264", url: String = "https://example.test/$quality") =
        Rendition(quality, codec, null, quality, url, null)
}
