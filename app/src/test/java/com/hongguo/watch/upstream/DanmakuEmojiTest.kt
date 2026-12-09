// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuEmojiTest {
    @Test
    fun expandsBracketShortcodesToUnicode() {
        assertEquals("前面高能😂", DanmakuEmoji.displayText("前面高能[笑哭]"))
        assertEquals("👍这剧真好看", DanmakuEmoji.displayText("【赞】这剧真好看"))
        assertEquals("🐶", DanmakuEmoji.displayText("［狗头］"))
    }

    @Test
    fun stripsUnknownEmojiTagsButKeepsNumericBrackets() {
        assertEquals("高能", DanmakuEmoji.displayText("[不存在]高能"))
        assertEquals("看到第[3]集", DanmakuEmoji.displayText("看到第[3]集"))
    }

    @Test
    fun coversCommonPlatformTags() {
        assertTrue(DanmakuEmoji.tagCount >= 200)
        listOf("哭", "笑", "狗头", "666", "爱心").forEach { name ->
            assertTrue("missing $name", DanmakuEmoji.glyph(name) != null)
            assertEquals(DanmakuEmoji.glyph(name), DanmakuEmoji.displayText("[$name]"))
        }
    }

    @Test
    fun sanitizeTextKeepsShortcodesForTimedComments() {
        // 官方贴图由 CommentEmoji Canvas 路径渲染；sanitize 只清控制字符/空白
        val cleaned = TimedComments.sanitizeText("好看[笑哭]  ")
        assertEquals("好看[笑哭]", cleaned)
    }
}
