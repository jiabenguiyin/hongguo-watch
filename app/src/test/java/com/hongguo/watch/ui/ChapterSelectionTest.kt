package com.hongguo.watch.ui

import com.hongguo.watch.data.cache.DownloadNetwork
import org.junit.Assert.*
import org.junit.Test

class ChapterSelectionTest {
    @Test fun selectionPersistsAcrossGroupsAndSkipsStoredChapters() {
        val ids = (1..103).map { it.toString() }
        var submitted = emptyList<String>()
        val model = ChapterSelection(ids, setOf("1", "102")) { values, _ -> submitted = values.toList() }
        val groups = ChapterGroups(ids.size)
        model.toggle(0)
        model.toggle(74)
        model.toggle(3)
        model.toggleGroup(groups.range(2))
        assertTrue(model.full(groups.range(2)))
        assertEquals(4, model.count)
        model.submit {}
        assertEquals(listOf("4", "75", "101", "103"), submitted)
        model.toggleGroup(groups.range(2))
        assertEquals(2, model.count)
        assertFalse(model.selected(102))
        assertTrue(model.selected(74))
    }

    @Test fun cellularRequiresConfirmationAndWifiOnlyTakesPriority() {
        assertNull(cacheStopReason(DownloadNetwork.READY, false))
        assertNotNull(cacheStopReason(DownloadNetwork.MOBILE, false))
        assertNull(cacheStopReason(DownloadNetwork.MOBILE, true))
        assertNotNull(cacheStopReason(DownloadNetwork.WAIT_WIFI, true))
        assertNotNull(cacheStopReason(DownloadNetwork.OFFLINE, true))
    }

    @Test fun noEmptyBatch() {
        val model = ChapterSelection(listOf("a"), setOf("a")) { _, _ -> fail() }
        model.toggleGroup(0..0)
        model.submit {}
        assertEquals(0, model.count)
    }
}
