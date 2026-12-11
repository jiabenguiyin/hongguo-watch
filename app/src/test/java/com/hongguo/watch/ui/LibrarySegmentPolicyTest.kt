package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrarySegmentPolicyTest {
    @Test
    fun usableSegmentsAreFavoritesHistoryOffline() {
        assertEquals(
            listOf(
                LibrarySegmentPolicy.Segment.FAVORITES,
                LibrarySegmentPolicy.Segment.HISTORY,
                LibrarySegmentPolicy.Segment.OFFLINE,
            ),
            LibrarySegmentPolicy.ORDER,
        )
        for (segment in LibrarySegmentPolicy.ORDER) {
            assertTrue(LibrarySegmentPolicy.usesPosterGrid(segment, listMode = false))
            assertFalse(LibrarySegmentPolicy.usesPosterGrid(segment, listMode = true))
        }
    }

    @Test
    fun sharedPosterGridPrefAppliesToHomeAndLibrary() {
        assertTrue(LibrarySegmentPolicy.usesPosterGrid(listMode = false))
        assertFalse(LibrarySegmentPolicy.usesPosterGrid(listMode = true))
        assertTrue(LibrarySegmentPolicy.usesPosterGrid(LibrarySegmentPolicy.Segment.FAVORITES, false))
        assertFalse(LibrarySegmentPolicy.usesPosterGrid(LibrarySegmentPolicy.Segment.HISTORY, true))
    }
}
