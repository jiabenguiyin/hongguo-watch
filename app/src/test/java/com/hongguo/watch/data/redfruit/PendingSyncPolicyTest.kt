package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import org.junit.Assert.*
import org.junit.Test

class PendingSyncPolicyTest {
    private val watch = WatchHistoryEntity("7100001", "测试", "", "700003", 3, 23000, 60000, 100, "APP")
    private val phone = watch.copy(episodeNumber = 2, episodeId = "700002", updatedAt = 200)
    private val held = SyncConflict(watch.seriesId, watch, phone)
    private val automatic = PendingSyncPolicy(listOf(held))

    @Test fun anotherTitleDoesNotResendTheSameConflictEveryThirtySeconds() {
        val fresh = watch.copy(seriesId = "7100002")
        val writes = (1..196).flatMap { tick ->
            listOf(watch.copy(updatedAt = watch.updatedAt + 30_000L * tick), fresh.copy(positionMs = tick * 1000L))
                .filter(automatic::progress)
        }
        assertEquals(196, writes.size)
        assertTrue(writes.all { it.seriesId == fresh.seriesId })
        assertFalse(automatic.progress(phone))
        assertTrue(automatic.progress(watch.copy(positionMs = 24000)))
        assertTrue(automatic.progress(watch.copy(episodeNumber = 4, positionMs = 0)))
        assertTrue(PendingSyncPolicy(emptyList()).progress(watch))
    }

    @Test fun aLateReadMustConfirmBothTheOriginalAndTheLatestCursor() {
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(held, watch, null))
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(held, watch, phone))
        assertTrue(PendingSyncPolicy.lateProgressConfirmed(held, null, watch))
        assertTrue(PendingSyncPolicy.lateProgressConfirmed(held, watch, watch.copy(episodeNumber = 4)))
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(held, watch.copy(episodeNumber = 4), watch))
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(held, watch, watch.copy(seriesId = "7100002")))
    }

    @Test fun historyAndFavoriteActionsDoNotBlockEachOther() {
        val star = FavoriteEntity(watch.seriesId, watch.seriesTitle, "", "APP", 12, 50)
        val pendingStar = SyncConflict(watch.seriesId, favorite = true, localStar = star)
        val policy = PendingSyncPolicy(listOf(pendingStar))
        assertFalse(policy.favorite(watch.seriesId, true))
        assertTrue(policy.favorite(watch.seriesId, false))
        assertTrue(policy.progress(watch))
        assertTrue(automatic.favorite(watch.seriesId, true))
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(pendingStar, null, watch))
    }

    @Test fun anIncompleteReadCannotAcknowledgeADeletion() {
        val deletion = SyncConflict(watch.seriesId, deletedAt = 100)
        val policy = PendingSyncPolicy(listOf(deletion))
        assertFalse(policy.deletion(watch.seriesId, 100))
        assertTrue(policy.deletion(watch.seriesId, 105))
        assertTrue(policy.progress(watch))
        assertFalse(PendingSyncPolicy.deletionConfirmed(null, 100, true))
        assertTrue(PendingSyncPolicy.deletionConfirmed(null, 100, false))
        assertFalse(PendingSyncPolicy.deletionConfirmed(watch, 100, false))
        assertTrue(PendingSyncPolicy.deletionConfirmed(watch.copy(updatedAt = 101), 100, true))
        assertFalse(PendingSyncPolicy.lateProgressConfirmed(deletion, null, watch))
    }
}
