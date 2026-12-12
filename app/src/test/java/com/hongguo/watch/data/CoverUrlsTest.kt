package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverUrlsTest {
    @Test
    fun heicNovelPicRewritesToJpeg() {
        val raw =
            "https://p6-novel.byteimg.com/novel-pic/tos-cn-i-xxx/abcdef~tplv-crop-center:360:480.heic"
        val out = CoverUrls.normalize(raw)
        assertTrue(out.startsWith("https://p3-novel.byteimg.com/novel-pic/"))
        assertTrue(out.endsWith("~tplv-shrink:640:0.image"))
        assertFalse(out.contains(".heic", ignoreCase = true))
    }

    @Test
    fun jpegPassthroughHttpsUpgrade() {
        val raw = "http://example.com/cover.jpg"
        assertEquals("https://example.com/cover.jpg", CoverUrls.normalize(raw))
    }

    @Test
    fun blankAndInvalidRejected() {
        assertEquals("", CoverUrls.normalize(""))
        assertEquals("", CoverUrls.normalize("not-a-url"))
    }

    @Test
    fun unrewritableHeicDiscardedNotPassthrough() {
        // 非 novel-pic 形态：无法安全改写 → 空串，UI 禁止回退到原 HEIC
        val raw = "https://cdn.example.com/covers/foo.heic"
        assertEquals("", CoverUrls.normalize(raw))
    }

    @Test
    fun commentTosHeicRewritesToUnsignedWebp() {
        val raw =
            "https://p3-reading-sign.fqnovelpic.com/tos-cn-i-1yzifmftcy/" +
                "1ae804b5f4794b208bd50969b2450116~tplv-s85hriknmn-jpeg.heic?lk3s=x"
        val out = CoverUrls.normalize(raw)
        assertEquals(
            "https://p3-novel.byteimg.com/tos-cn-i-1yzifmftcy/" +
                "1ae804b5f4794b208bd50969b2450116~tplv-1yzifmftcy-expand:800:0:0.webp",
            out,
        )
    }

    @Test
    fun otherTosBucketPreservesOriginalSignedUrl() {
        val raw =
            "https://p3-reading-sign.fqnovelpic.com/tos-cn-i-otherbucket/" +
                "abc123~tplv-otherbucket-origin.jpeg?lk3s=x&x-expires=123"
        assertEquals(raw, CoverUrls.normalize(raw))
    }

    @Test
    fun candidatesIncludeNormalizedThenOriginalFallback() {
        val raw =
            "https://p3-reading-sign.fqnovelpic.com/tos-cn-i-1yzifmftcy/" +
                "1ae804b5f4794b208bd50969b2450116~tplv-s85hriknmn-jpeg.heic?lk3s=x"
        val list = CoverUrls.candidates(raw)
        assertEquals(2, list.size)
        assertTrue(list[0].endsWith("~tplv-1yzifmftcy-expand:800:0:0.webp"))
        assertEquals(raw, list[1])
    }
}
