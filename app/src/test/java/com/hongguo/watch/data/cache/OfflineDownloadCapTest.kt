// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.StreamFailover
import com.hongguo.watch.upstream.StreamLadder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线下载选流与播放同规：userMax=480 时不得静默选 1080「兼容」。
 */
class OfflineDownloadCapTest {
    private fun r(q: Int, codec: String) =
        Rendition(q, codec, null, q, "https://example.test/$q-$codec", null)

    @Test
    fun downloadSelectionRefusesSilent1080CompatUnder480() {
        assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = false,
                fragileSoc = true,
                effectiveMaxQuality = 480,
            ),
        )
        val only1080 = listOf(r(1080, "bytevc1"))
        assertNull(
            StreamFailover.pick(
                renditions = only1080,
                maxQuality = 480,
                excludeKeys = emptySet(),
                allowAboveCap = false,
            ),
        )
        val mixed = StreamLadder(listOf(r(480, "bytevc1"), r(1080, "bytevc1")))
        val pick = mixed.select(480, preferAvc = true, allowAboveCap = false)
        assertEquals(480, pick!!.quality)
        assertFalse(CacheQualityLabel.exceedsCap("${pick.quality}p", 480))
    }

    @Test
    fun cachedCompatLabelNeverShownOrStored() {
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p（兼容）"))
        assertTrue(CacheQualityLabel.exceedsCap("1080p（兼容）", 480))
        // 新落盘路径会 sanitize，离线列表不应再出现「兼容」
        assertFalse(CacheQualityLabel.sanitize("1080p（兼容）").contains("兼容"))
    }
}
