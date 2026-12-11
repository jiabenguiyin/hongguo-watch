package com.hongguo.watch.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLadderTest {
    private fun r(q: Int, codec: String) =
        Rendition(q, codec, 854, 480, "https://example.test/$q-$codec", null)

    @Test
    fun preferAvcOverHevcAtSameQuality() {
        val ladder = StreamLadder(
            listOf(
                r(480, "bytevc1"),
                r(480, "h264"),
            ),
        )
        val selected = ladder.select(480, preferAvc = true)
        assertNotNull(selected)
        assertTrue(selected!!.isAvc)
        assertEquals(480, selected.quality)
    }

    @Test
    fun preferAvcEvenIfSlightlyLowerQuality() {
        val ladder = StreamLadder(
            listOf(
                r(720, "hevc"),
                r(480, "avc1"),
            ),
        )
        val selected = ladder.select(720, preferAvc = true)
        assertNotNull(selected)
        assertEquals("avc1", selected!!.codec)
        assertEquals(480, selected.quality)
    }

    @Test
    fun testedByteVc2AtRequestedQualityBeatsLowerAvcButNotSameQualityAvc() {
        val lowerAvc = Rendition(360, "h264", 360, 640, "avc-360", null)
        val byteVc2_480 = Rendition(480, "bytevc2", 480, 854, "bvc2-480", null)
        val byteVc2_720 = Rendition(720, "bytevc2", 720, 1282, "bvc2-720", null)
        assertEquals(
            "bvc2-480",
            StreamLadder(listOf(lowerAvc, byteVc2_480, byteVc2_720)).select(480, preferAvc = true)?.url,
        )
        assertEquals(
            "bvc2-720",
            StreamLadder(listOf(lowerAvc, byteVc2_480, byteVc2_720)).select(720, preferAvc = true)?.url,
        )
        val sameQualityAvc = Rendition(480, "h264", 480, 854, "avc-480", null)
        assertEquals(
            "avc-480",
            StreamLadder(listOf(sameQualityAvc, byteVc2_480)).select(480, preferAvc = true)?.url,
        )
        assertEquals(
            "avc-360",
            StreamLadder(listOf(lowerAvc, byteVc2_480)).select(480, preferAvc = true, avcOnly = true)?.url,
        )
    }

    @Test
    fun avcOnlyReturnsNullWhenMissing() {
        val ladder = StreamLadder(listOf(r(480, "bytevc1"), r(720, "h265")))
        assertNull(ladder.select(720, avcOnly = true))
    }

    @Test
    fun avcOnlyNeverReturnsBytevc1WhenAvcExistsAtLowerRung() {
        // 真机日志形态：720p 仅 bytevc1，480/360 有 AVC → avcOnly 必须降档拿 AVC
        val ladder = StreamLadder(
            listOf(
                r(720, "bytevc1"),
                r(480, "bytevc1"),
                r(480, "h264"),
                r(360, "avc1"),
            ),
        )
        val selected = ladder.select(720, avcOnly = true)
        assertNotNull(selected)
        assertTrue(selected!!.isAvc)
        assertFalse(CodecLabels.isHevc(selected.codec))
        assertEquals(480, selected.quality)
        assertEquals("h264", selected.codec)
    }

    @Test
    fun avcOnlyNeverReturnsBytevc1EvenIfOnlyHevcInCap() {
        val ladder = StreamLadder(
            listOf(
                r(720, "bytevc1"),
                r(1080, "h264"),
            ),
        )
        // 上限 720 内无 AVC → 取超过上限最近的 AVC（1080），仍绝非 bytevc1
        val selected = ladder.select(720, avcOnly = true)
        assertNotNull(selected)
        assertTrue(selected!!.isAvc)
        assertEquals(1080, selected.quality)
    }

    @Test
    fun avcOnlyWithOnlyBytevc1ReturnsNull() {
        val ladder = StreamLadder(
            listOf(
                r(360, "bytevc1"),
                r(480, "bytevc1"),
                r(720, "bytevc1"),
            ),
        )
        assertNull(ladder.select(720, avcOnly = true))
        assertNull(ladder.select(480, avcOnly = true))
    }

    @Test
    fun fallsBackToHevcWhenNoAvcAndPreferOnly() {
        val ladder = StreamLadder(listOf(r(480, "bytevc1"), r(360, "hevc")))
        val selected = ladder.select(480, preferAvc = true, avcOnly = false)
        assertNotNull(selected)
        assertTrue(selected!!.isHevc)
        assertEquals(480, selected.quality)
    }

    @Test
    fun refuseAboveCapWhenSoftFragilePolicyDisallows() {
        // 诊断形态：360–720 已 DROP（bytevc2），仅剩 1080 bytevc1
        val ladder = StreamLadder(listOf(r(1080, "bytevc1")))
        assertFalse(ladder.hasPlayableAtOrBelow(480))
        assertNull(ladder.select(480, preferAvc = true, allowAboveCap = false))
        // 机制上 allowAboveCap=true 仍可选更高 rung；自动策略恒传 false，禁止静默「兼容」
        val escalated = ladder.select(480, preferAvc = true, allowAboveCap = true)
        assertNotNull(escalated)
        assertEquals(1080, escalated!!.quality)
        assertFalse(
            com.hongguo.watch.player.WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = false,
                fragileSoc = true,
                effectiveMaxQuality = 480,
            ),
        )
    }

    @Test
    fun hasPlayableAtOrBelowDetectsInCapHevc() {
        val ladder = StreamLadder(listOf(r(360, "bytevc1"), r(1080, "bytevc1")))
        assertTrue(ladder.hasPlayableAtOrBelow(480))
        assertTrue(ladder.hasPlayableAtOrBelow(360))
        assertFalse(StreamLadder(listOf(r(720, "h264"))).hasPlayableAtOrBelow(480))
    }

    @Test
    fun preferredPlayableMatchesExactDefinitionChips() {
        assertFalse(StreamLadder(listOf(r(360, "bytevc1"))).hasPreferredPlayable(480))
        assertTrue(StreamLadder(listOf(r(480, "h264"))).hasPreferredPlayable(480))
        assertFalse(StreamLadder(listOf(r(360, "bytevc1"))).hasPreferredPlayable(720))
        assertTrue(StreamLadder(listOf(r(720, "bytevc1"))).hasPreferredPlayable(720))
        assertEquals(480, StreamLadder(listOf(r(360, "h264"), r(480, "bytevc1"))).bestSelectableQuality(480))
    }

    @Test
    fun picksLowestPlayableUnderCapEvenIfHigherExists() {
        val ladder = StreamLadder(
            listOf(
                r(360, "bytevc1"),
                r(480, "bytevc1"),
                r(1080, "bytevc1"),
            ),
        )
        val selected = ladder.select(480, preferAvc = true, allowAboveCap = false)
        assertNotNull(selected)
        assertEquals(480, selected!!.quality)
    }

    @Test
    fun allowAboveCapFalseStillPicksInCapAvc() {
        val ladder = StreamLadder(
            listOf(
                r(480, "h264"),
                r(1080, "bytevc1"),
            ),
        )
        val selected = ladder.select(480, preferAvc = true, allowAboveCap = false)
        assertNotNull(selected)
        assertTrue(selected!!.isAvc)
        assertEquals(480, selected.quality)
    }

    @Test
    fun codecLabelsRecognizeBytevc1AsHevc() {
        assertTrue(CodecLabels.isHevc("bytevc1"))
        assertTrue(CodecLabels.isHevc("hev1.1.6"))
        assertTrue(CodecLabels.isAvc("avc1.64001F"))
        assertFalse(CodecLabels.isAvc("bytevc1"))
    }

    @Test
    fun fragileSocDetectsUnisoc() {
        assertTrue(
            com.hongguo.watch.player.WatchDecodePolicy.isFragileSoc(
                manufacturer = "Unisoc",
                brand = "spreadtrum",
                hardware = "ums512",
                board = "w527",
                model = "CD12 Max",
            ),
        )
        assertFalse(
            com.hongguo.watch.player.WatchDecodePolicy.isFragileSoc(
                manufacturer = "Google",
                brand = "google",
                hardware = "ranchu",
                board = "goldfish",
                model = "sdk_gphone64_arm64",
            ),
        )
    }

    @Test
    fun noPermanentHevcBanByPolicyFlag() {
        // 0.4.6：不再因 Unisoc/手表 alone 永久 avcOnly；IJK 与 Media3 初始均不硬禁 HEVC
        assertFalse(
            com.hongguo.watch.player.WatchDecodePolicy.shouldForceAvcOnlyInitially(
                kernel = com.hongguo.watch.player.PlayerKernel.IJK,
            ),
        )
        assertFalse(
            com.hongguo.watch.player.WatchDecodePolicy.shouldForceAvcOnlyInitially(
                kernel = com.hongguo.watch.player.PlayerKernel.MEDIA3,
            ),
        )
    }

    @Test
    fun fragileSocRespectsConfirmedUserMax() {
        // 静默钳制已取消：fragile 低内存也尊重用户写入的上限
        val confirmed = com.hongguo.watch.player.WatchDecodePolicy.effectiveMaxQuality(
            userMaxQuality = 720,
            fragileSoc = true,
            memClassMb = 192,
        )
        assertEquals(720, confirmed)
        val untouched = com.hongguo.watch.player.WatchDecodePolicy.effectiveMaxQuality(
            userMaxQuality = 720,
            fragileSoc = false,
            memClassMb = 192,
        )
        assertEquals(720, untouched)
        val fragilePlentyRam = com.hongguo.watch.player.WatchDecodePolicy.effectiveMaxQuality(
            userMaxQuality = 1080,
            fragileSoc = true,
            memClassMb = 256,
        )
        assertEquals(1080, fragilePlentyRam)
        assertTrue(
            com.hongguo.watch.player.WatchDecodePolicy.needsAboveCapConfirm(
                requestedQuality = 1080,
                fragileSoc = true,
                memClassMb = 192,
            ),
        )
    }
}
