package com.hongguo.watch.data

import org.junit.Assert.*
import org.junit.Test

class BookShortcutsTest {
    @Test fun existingInstallsAndUnrecognizedValuesShowBothEntries() {
        assertEquals(BookShortcuts.ALL, BookShortcuts.fromStorage(null))
        assertEquals(BookShortcuts.ALL, BookShortcuts.fromStorage("unknown"))
        for (choice in BookShortcuts.entries) assertEquals(choice, BookShortcuts.fromStorage(choice.name))
    }

    @Test fun fourChoicesNeverHideAnEnabledReservationOrLeaveAnEmptyRow() {
        val combinations = setOf(true to true, true to false, false to true, false to false)
        assertEquals(combinations, BookShortcuts.entries.map { it.audio to it.novels }.toSet())
        for (choice in BookShortcuts.entries) {
            assertTrue(choice.showSecondaryRow(true))
            assertEquals(choice != BookShortcuts.HIDDEN, choice.showSecondaryRow(false))
        }
    }
}
