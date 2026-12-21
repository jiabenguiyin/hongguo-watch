package com.hongguo.watch.player

import com.hongguo.watch.upstream.HevcSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HevcFrameHistoryTest {
    private val hardware = HevcFrameHistory.Path(PlayerKernel.MEDIA3, false, WatchDecodePolicy.VideoCodecMode.Default)

    @Test
    fun modernAutomaticWatchBoundsTheFirstExactHevcSearchButStillChecksForAvc() {
        val history = HevcFrameHistory { 2_000L }
        assertEquals(HevcSearch.BRIEF, history.search(hardware, 480, false, automaticWatch = true))
        assertEquals(HevcSearch.FULL, history.search(hardware, 720, false, automaticWatch = true))
        assertEquals(HevcSearch.FULL, history.search(hardware, 480, true, automaticWatch = true))
        assertEquals(HevcSearch.FULL, history.search(hardware, 480, false))
        history.recordFrame(hardware, "hevc", 480, 480)
        assertEquals(HevcSearch.VERIFIED, history.search(hardware, 480, false, automaticWatch = true))
        history.recordStutter(hardware, "hevc", 480)
        assertEquals(HevcSearch.FULL, history.search(hardware, 480, false, automaticWatch = true))
    }

    @Test
    fun onlyInCapHevcFramesVerifyTheActiveDecoder() {
        val history = HevcFrameHistory { 1_000L }
        for (codec in listOf("h264", "bytevc2", "")) history.recordFrame(hardware, codec, 480, 480)
        history.recordFrame(hardware, "hevc", 0, 480)
        history.recordFrame(hardware, "hevc", 1080, 480)
        assertEquals(0, history.limitFor(hardware))

        history.recordFrame(hardware, "bytevc1", 480, 480)
        history.recordFrame(hardware, "hvc1", 360, 480)
        assertEquals(480, history.limitFor(hardware))
        assertEquals(0, history.limitFor(hardware.copy(kernel = PlayerKernel.IJK)))
        assertEquals(0, history.limitFor(hardware.copy(soft = true)))
        assertEquals(0, history.limitFor(hardware.copy(mode = WatchDecodePolicy.VideoCodecMode.SoftwareOnly)))

        history.clear()
        assertEquals(0, history.limitFor(hardware))
    }

    @Test
    fun warmProofIsLimitedToTheVerifiedResolutionAndExpires() {
        var now = 50L
        val history = HevcFrameHistory { now }
        val bundled = hardware.copy(kernel = PlayerKernel.IJK, soft = true)
        assertEquals(HevcSearch.FULL, history.search(hardware, 480, false))
        assertEquals(HevcSearch.BRIEF, history.search(bundled, 480, false))
        assertEquals(HevcSearch.FULL, history.search(bundled, 720, false))
        history.recordFrame(bundled, "bytevc1", 480, 480)
        assertEquals(HevcSearch.VERIFIED, history.search(bundled, 480, false))
        assertEquals(HevcSearch.VERIFIED, history.search(bundled, 360, false))
        assertEquals(HevcSearch.FULL, history.search(bundled, 720, false))
        assertEquals(HevcSearch.FULL, history.search(bundled, 480, true))
        assertEquals(HevcSearch.FULL, history.search(hardware, 480, false))
        now += 600_001L
        assertEquals(HevcSearch.BRIEF, history.search(bundled, 480, false))
        history.clear(afterFailure = true)
        assertEquals(HevcSearch.FULL, history.search(bundled, 480, false))
        history.recordFrame(bundled, "hevc", 480, 480)
        assertEquals(HevcSearch.VERIFIED, history.search(bundled, 480, false))
    }

    @Test
    fun visibleStutterTemporarilyOverridesFirstFrameOnlyForTheAffectedPathAndQuality() {
        var now = 1_000L
        val history = HevcFrameHistory { now }
        val soft = HevcFrameHistory.Path(PlayerKernel.IJK, true, WatchDecodePolicy.VideoCodecMode.SoftwareFirst)
        history.recordFrame(soft, "bytevc1", 720, 720)
        assertEquals(false, history.recordStutter(soft, "h264", 480))
        assertEquals(HevcSearch.VERIFIED, history.search(soft, 480, false))
        assertEquals(true, history.recordStutter(soft, "bytevc1", 480))
        history.recordFrame(soft, "hevc", 480, 480)
        assertEquals(HevcSearch.FULL, history.search(soft, 480, false))
        assertEquals(HevcSearch.FULL, history.search(soft, 720, false))
        assertEquals(HevcSearch.VERIFIED, history.search(soft, 360, false))
        assertEquals(false, history.recordStutter(soft, "hevc", 720))
        now += 120_001L
        assertEquals(HevcSearch.VERIFIED, history.search(soft, 480, false))
        history.recordStutter(soft, "hevc", 480)
        history.clear()
        assertEquals(HevcSearch.BRIEF, history.search(soft, 480, false))
    }

    @Test
    fun firstFrameIsMeasuredOncePerStartAndNeverAfterClear() {
        val timer = FirstFrameTimer()
        assertNull(timer.rendered(200L))
        timer.start(1000L)
        assertEquals(1614L, timer.rendered(2614L))
        assertNull(timer.rendered(97968L))
        assertEquals(1614L, timer.elapsedMs)
        timer.start(100000L)
        assertEquals(-1L, timer.elapsedMs)
        assertEquals(0L, timer.rendered(100000L))
        timer.clear()
        assertNull(timer.rendered(120000L))
        assertEquals(-1L, timer.elapsedMs)
    }
}
