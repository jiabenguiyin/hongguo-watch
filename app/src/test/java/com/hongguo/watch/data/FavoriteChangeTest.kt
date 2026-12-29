// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FavoriteChangeTest {
    @Test fun aRepeatedPlayerTapCannotUndoAnAlreadyConfirmedChange() {
        assertEquals(true, favoriteChange(current = false, desired = true))
        assertNull(favoriteChange(current = true, desired = true))
        assertEquals(false, favoriteChange(current = true, desired = false))
        assertNull(favoriteChange(current = false, desired = false))
    }

    @Test fun aCloudRefreshBeforeTheTransactionDoesNotInvertTheTap() {
        var stored = false
        val request = !stored
        stored = true
        assertNull(favoriteChange(stored, request))
        val remove = !stored
        stored = false
        assertNull(favoriteChange(stored, remove))
    }

    @Test fun currentDetailAndHistoryTogglesRemainSymmetric() {
        assertEquals(true, favoriteChange(false, null))
        assertEquals(false, favoriteChange(true, null))
    }
}
