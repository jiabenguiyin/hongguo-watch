package com.hongguo.watch.cast

import com.hongguo.watch.upstream.Rendition
import org.junit.Assert.assertEquals
import org.junit.Test

class CastQualityTest {
    private fun sample(height: Int, codec: String, url: String = "https://example.invalid/test.mp4") =
        Rendition(height, codec, null, null, url, null)

    @Test fun onlyActualCastableRenditionsBecomeChoices() {
        val raw = listOf(
            sample(360, "h264"),
            sample(480, "bytevc2"),
            sample(540, "h264", url = ""),
            sample(720, "h264"),
            sample(1080, "hevc"),
            sample(4320, "h264"),
            sample(0, "h264"),
            sample(480, ""),
        )
        assertEquals(listOf(360, 720), castQualityRenditions(raw, "h264").map { it.quality })
        assertEquals(listOf(360, 720, 1080), castQualityRenditions(raw, "hevc").map { it.quality })
    }
}
