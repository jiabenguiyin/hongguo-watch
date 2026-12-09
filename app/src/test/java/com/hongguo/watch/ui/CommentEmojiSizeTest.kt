package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ImageSpan 边长跟 TextView 字号走，勿钉死固定 px 上限。 */
class CommentEmojiSizeTest {
    @Test
    fun sizeTracksTextSizeWithoutFixedCap() {
        assertEquals(15, CommentEmoji.sizePx(13f))
        assertEquals(30, CommentEmoji.sizePx(26f))
        // 旧实现 coerceIn(14, 28) 会把 xxhdpi 上 ~39sp 正文的贴图压到 28
        assertEquals(45, CommentEmoji.sizePx(39f))
        assertEquals(60, CommentEmoji.sizePx(52f))
        assertTrue(CommentEmoji.sizePx(39f) > 28)
    }

    @Test
    fun sizeHasFloorOfOne() {
        assertEquals(1, CommentEmoji.sizePx(0f))
        assertEquals(1, CommentEmoji.sizePx(-4f))
    }
}
