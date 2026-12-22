package com.hongguo.watch.data.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookBookmarkPolicyTest {
    private fun mark(
        chapterId: String = "1000001",
        chapterIndex: Int = 0,
        positionMs: Long = 5_000L,
        createdAtMs: Long = 1_000L,
    ) = AudiobookBookmark(
        bookId = "2000001",
        chapterId = chapterId,
        chapterIndex = chapterIndex,
        chapterTitle = "第一章",
        positionMs = positionMs,
        createdAtMs = createdAtMs,
    )

    @Test
    fun addKeepsNewestFirstAndReplacesNearbyPoint() {
        val first = mark(positionMs = 5_000L, createdAtMs = 1_000L)
        val nearby = mark(positionMs = 6_500L, createdAtMs = 2_000L)
        val afterNearby = AudiobookBookmarkPolicy.add(listOf(first), nearby)
        assertEquals(1, afterNearby.size)
        assertEquals(2_000L, afterNearby.single().createdAtMs)

        val otherPoint = mark(positionMs = 20_000L, createdAtMs = 3_000L)
        val afterOther = AudiobookBookmarkPolicy.add(afterNearby, otherPoint)
        assertEquals(listOf(3_000L, 2_000L), afterOther.map { it.createdAtMs })
    }

    @Test
    fun addCapsAtTwentyNewestBookmarks() {
        var marks: List<AudiobookBookmark> = emptyList()
        for (i in 1..25) {
            marks = AudiobookBookmarkPolicy.add(
                marks,
                mark(chapterId = "chapter$i", chapterIndex = i, positionMs = i * 10_000L, createdAtMs = i.toLong()),
            )
        }
        assertEquals(20, marks.size)
        assertEquals(25L, marks.first().createdAtMs)
        assertEquals(6L, marks.last().createdAtMs)
    }

    @Test
    fun encodeDecodeRoundTripAndInvalidRowsAreDropped() {
        val marks = listOf(mark(createdAtMs = 2_000L), mark(chapterId = "1000002", positionMs = 99_000L))
        assertEquals(marks, AudiobookBookmarkPolicy.decode(AudiobookBookmarkPolicy.encode(marks)))
        assertTrue(AudiobookBookmarkPolicy.decode(null).isEmpty())
        assertTrue(AudiobookBookmarkPolicy.decode("broken").isEmpty())
        assertTrue(
            AudiobookBookmarkPolicy.decode(
                """[{"bookId":"1","chapterId":"2","positionMs":-1,"createdAtMs":1},{"bookId":"","chapterId":"2","positionMs":1,"createdAtMs":1}]""",
            ).isEmpty(),
        )
    }
}
