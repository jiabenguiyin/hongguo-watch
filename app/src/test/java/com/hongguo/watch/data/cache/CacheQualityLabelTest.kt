// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheQualityLabelTest {
    @Test
    fun stripsSilentCompatKeepsEpisodeNotes() {
        assertEquals("1080p", CacheQualityLabel.sanitize("1080p（兼容）"))
        assertEquals("1080p（硬扛）", CacheQualityLabel.sanitize("1080p（硬扛）"))
        assertEquals("1080p（临时）", CacheQualityLabel.sanitize("1080p（临时）"))
        assertEquals("480p", CacheQualityLabel.sanitize("480p"))
    }

    @Test
    fun hardCarryVsTemporaryByDevice() {
        assertEquals(
            CacheQualityLabel.EpisodeNote.HARD_CARRY,
            CacheQualityLabel.EpisodeNote.forDevice(fragileSoc = true, watchLike = false),
        )
        assertEquals(
            CacheQualityLabel.EpisodeNote.HARD_CARRY,
            CacheQualityLabel.EpisodeNote.forDevice(fragileSoc = false, watchLike = true),
        )
        assertEquals(
            CacheQualityLabel.EpisodeNote.TEMPORARY,
            CacheQualityLabel.EpisodeNote.forDevice(fragileSoc = false, watchLike = false),
        )
        assertEquals(
            "1080p（硬扛）",
            CacheQualityLabel.withEpisodeNote("1080p", CacheQualityLabel.EpisodeNote.HARD_CARRY),
        )
        assertEquals(
            "1080p（临时）",
            CacheQualityLabel.withEpisodeNote("1080p", CacheQualityLabel.EpisodeNote.TEMPORARY),
        )
        assertEquals(
            "1080p（临时）",
            CacheQualityLabel.withEpisodeNote("1080p（兼容）", CacheQualityLabel.EpisodeNote.TEMPORARY),
        )
        assertEquals(
            "1080p（临时）",
            CacheQualityLabel.withEpisodeNote("1080p（硬扛）", CacheQualityLabel.EpisodeNote.TEMPORARY),
        )
        assertTrue(CacheQualityLabel.isHardCarry("1080p（硬扛）"))
        assertTrue(CacheQualityLabel.isTemporary("1080p（临时）"))
        assertFalse(CacheQualityLabel.isHardCarry("1080p（临时）"))
        assertNull(CacheQualityLabel.episodeNoteOf("1080p"))
    }

    @Test
    fun heightAndExceedsCap() {
        assertEquals(1080, CacheQualityLabel.heightOrZero("1080p（临时）"))
        assertEquals(1080, CacheQualityLabel.heightOrZero("1080p（硬扛）"))
        assertTrue(CacheQualityLabel.exceedsCap("1080p（临时）", 480))
        assertFalse(CacheQualityLabel.exceedsCap("480p", 480))
    }
}
