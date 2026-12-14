package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 弹幕/评论共用的短码规划：有表渲贴图，无表剥掉或 Unicode 回退。 */
class CommentEmojiPlanTest {
    private val official =
        mapOf(
            "笑哭" to "emoji_dr_20.webp",
            "赞" to "emoji_dr_32.webp",
            "哭" to "emoji_dr_21.webp",
        )

    @Test
    fun preservesCompositeUnicodeWhenOnlyTheBaseHasAnImage() {
        val input = "👍🏻👩‍💻👍"
        val runs = CommentEmoji.planRuns(input, official, mapOf("👍" to "like", "👩" to "woman", "💻" to "laptop"))
        assertEquals(
            listOf(CommentEmoji.PlannedRun.Text("👍🏻👩‍💻"), CommentEmoji.PlannedRun.Sticker("like")),
            runs,
        )
    }

    @Test
    fun plansOfficialTagsAsStickers() {
        val runs =
            CommentEmoji.planRuns(
                "前面高能[笑哭]",
                nameToFile = official,
                glyphToFile = emptyMap(),
            )
        assertEquals(
            listOf(
                CommentEmoji.PlannedRun.Text("前面高能"),
                CommentEmoji.PlannedRun.Sticker("emoji_dr_20.webp"),
            ),
            runs,
        )
    }

    @Test
    fun stripsUnknownTagsKeepsNumericBrackets() {
        val runs =
            CommentEmoji.planRuns(
                "[不存在]看到第[3]集",
                nameToFile = official,
                glyphToFile = emptyMap(),
            )
        assertEquals(
            listOf(CommentEmoji.PlannedRun.Text("看到第[3]集")),
            runs,
        )
    }

    @Test
    fun fallsBackToUnicodeWhenNoOfficialAsset() {
        // 狗头在 DanmakuEmoji 有字形，但不在官方 53 表
        val runs =
            CommentEmoji.planRuns(
                "［狗头］好",
                nameToFile = official,
                glyphToFile = emptyMap(),
            )
        assertEquals(
            listOf(CommentEmoji.PlannedRun.Text("🐶好")),
            runs,
        )
    }

    @Test
    fun reverseMapsExpandedUnicodeToSticker() {
        val glyphToFile = mapOf("😂" to "emoji_dr_20.webp")
        val runs =
            CommentEmoji.planRuns(
                "好看😂",
                nameToFile = emptyMap(),
                glyphToFile = glyphToFile,
            )
        assertEquals(
            listOf(
                CommentEmoji.PlannedRun.Text("好看"),
                CommentEmoji.PlannedRun.Sticker("emoji_dr_20.webp"),
            ),
            runs,
        )
    }

    @Test
    fun sizeStillTracksTextSizeForDanmaku() {
        assertTrue(CommentEmoji.sizePx(18f) >= 18)
        assertEquals(CommentEmoji.sizePx(20f), (20f * 1.15f).toInt())
    }
}
