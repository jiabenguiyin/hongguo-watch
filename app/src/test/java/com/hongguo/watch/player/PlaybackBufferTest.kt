package com.hongguo.watch.player

import com.hongguo.watch.upstream.MediaRangeHttpException
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class PlaybackBufferTest {
    @Test fun onlyOnlineUnmeteredWatchExtendsBuffering() {
        assertEquals(PlaybackBuffer.DEFAULT, PlaybackBuffer.select(true, true, true))
        assertEquals(PlaybackBuffer.DEFAULT, PlaybackBuffer.select(false, false, true))
        assertEquals(PlaybackBuffer.WATCH, PlaybackBuffer.select(true, false, false))
        assertEquals(PlaybackBuffer.WATCH_WIFI, PlaybackBuffer.select(true, false, true))
        assertEquals(1000, PlaybackBuffer.START_MS)
        PlaybackBuffer.entries.forEach {
            assertTrue(it.afterStallMs <= it.minimumMs && it.minimumMs <= it.maximumMs)
        }
    }

    @Test fun changesNetworkBeforeOpeningTheNextRangeAndHonorsFinalBytes() {
        var wifi = true
        val sizes = mutableListOf<Int>()
        val reader = VideoRangeReader({ wifi }) { _, length ->
            sizes += length
            ByteArrayInputStream(byteArrayOf())
        }
        reader.openAt(0L, 3_000_000).close()
        wifi = false
        reader.openAt(1_048_576L, 1_900_000).close()
        reader.openAt(1_572_864L, 15).close()
        assertEquals(listOf(1_048_576, 524_288, 15), sizes)
    }

    @Test fun fallbackOn416KeepsSamePositionAndNeverRetriesAccessErrors() {
        val attempts = mutableListOf<Pair<Long, Int>>()
        val reader = VideoRangeReader({ true }) { position, size ->
            attempts.add(position to size)
            if (size > 524_288) throw MediaRangeHttpException(416)
            ByteArrayInputStream(byteArrayOf())
        }
        reader.openAt(311, 880_000).close()
        assertEquals(524_288, reader.size)
        reader.openAt(524_599, 990_000).close()
        assertEquals(listOf(311L to 880_000, 311L to 524_288, 524_599L to 524_288), attempts)
        for (code in listOf(401, 403, 429, 503)) {
            var count = 0
            val failing = VideoRangeReader({ true }) { _, _ -> count++; throw MediaRangeHttpException(code) }
            assertThrows(MediaRangeHttpException::class.java) { failing.openAt(0, 5_000_000) }
            assertEquals(1, count)
        }
    }
}
