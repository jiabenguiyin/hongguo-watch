// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ReservationBadgePolicyTest {
    private val seen = listOf("a", "b")
    private fun badge(rows: List<String>?, text: String? = "2") =
        ReservationBadgePolicy.resolve("", text, seen, rows, false)

    @Test fun repeatedSummaryDoesNotResurrectReadBadge() {
        assertEquals("", badge(seen))
        assertEquals("", badge(null))
        assertEquals("", badge(listOf("b", "c")))
        assertEquals("", badge(listOf("b", "a")))
    }

    @Test fun newReleaseCountsEvenIfTotalIsUnchanged() {
        assertEquals("1", badge(listOf("new", "a")))
        assertEquals("1", badge(listOf("new", "new", "a")))
        assertEquals("", badge(listOf("new", "a"), "0部"))
    }

    @Test fun checkStartedBeforeReadingCannotUndoReadState() {
        assertEquals("", ReservationBadgePolicy.resolve("", "2", seen, listOf("old"), true))
    }

    @Test fun accountWithoutReadStateUsesCloudSummary() {
        assertEquals("2", ReservationBadgePolicy.resolve("", "2", null, seen, false))
        assertEquals("", ReservationBadgePolicy.visible("0"))
        assertEquals("新", ReservationBadgePolicy.visible("新"))
    }
}
