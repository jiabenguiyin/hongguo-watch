package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import org.junit.Assert.*
import org.junit.Test

class SyncConflictTest {
    private val a = WatchHistoryEntity("7100001", "测试", "", "700003", 3, 23000, 60000, 100, "APP")
    private val b = a.copy(episodeId = "700002", episodeNumber = 2, positionMs = 50000, updatedAt = 200)
    private val issue = SyncConflict(a.seriesId, a, b)

    @Test fun smartKeepsHigherEpisodeAndThenFurtherPosition() {
        assertTrue(issue.preferLocal(ProgressChoice.SMART))
        assertFalse(issue.copy(local = b, remote = a).preferLocal(ProgressChoice.SMART))
        assertTrue(issue.copy(remote = a.copy(positionMs = 5000, updatedAt = 300)).preferLocal(ProgressChoice.SMART))
        assertFalse(issue.copy(remote = a.copy(positionMs = 55000)).preferLocal(ProgressChoice.SMART))
    }

    @Test fun explicitChoiceCanOverrideSmart() {
        assertFalse(issue.preferLocal(ProgressChoice.CLOUD))
        assertTrue(issue.copy(local = b, remote = a).preferLocal(ProgressChoice.LOCAL))
        assertFalse(issue.matchesProgress(b))
        assertTrue(issue.matchesProgress(a.copy(updatedAt = 900)))
        assertFalse(issue.matchesProgress(a.copy(episodeNumber = 4)))
        assertFalse(issue.matchesProgress(null))
    }

    @Test fun missingSideIsNeverDestructiveByDefault() {
        val onlyLocal = issue.copy(remote = null)
        assertTrue(onlyLocal.removes(ProgressChoice.CLOUD))
        assertFalse(onlyLocal.removes(ProgressChoice.SMART))
        val deleted = issue.copy(local = null, deletedAt = 201)
        assertTrue(deleted.removes(ProgressChoice.LOCAL))
        assertFalse(deleted.removes(ProgressChoice.SMART))
        assertTrue(deleted.matchesProgress(null))
    }

    @Test fun historyAndFavoriteHaveIndependentKeys() {
        val star = FavoriteEntity(a.seriesId, a.seriesTitle, "", "APP", 12, 50)
        val f = SyncConflict(a.seriesId, favorite = true, remoteStar = star)
        assertNotEquals(issue.key, f.key)
        assertFalse(f.preferLocal(ProgressChoice.SMART))
        assertTrue(f.removes(ProgressChoice.LOCAL))
        assertFalse(f.currentCloud(null, null))
        assertTrue(f.currentCloud(null, star))
        assertFalse(f.currentCloud(null, star.copy(updatedAt = 70)))
    }

    @Test fun staleSnapshotsCannotOverwriteFreshChanges() {
        assertTrue(issue.currentLocal(a.copy(episodeCount = 30), null))
        assertFalse(issue.currentLocal(a.copy(updatedAt = 300), null))
        assertFalse(issue.currentCloud(b.copy(positionMs = 51000), null))
        assertFalse(issue.currentCloud(null, null))
        assertFalse(issue.matchesProgress(a.copy(seriesId = "7100002")))
    }

    @Test fun threeOlderLocalCursorsBecomeNewDecisionsOnlyWhenSelected() {
        val stale = (1..3).map {
            val row = a.copy(seriesId = "100000$it", updatedAt = it * 10L)
            SyncConflict(row.seriesId, row, b.copy(seriesId = row.seriesId))
        }
        val writes = manualProgressWrites(stale.reversed(), 1000)
        assertEquals(listOf(998L, 999L, 1000L), writes.map { it.updatedAt })
        assertEquals(listOf(10L,20L,30L), stale.map { it.local!!.updatedAt })
        assertTrue(stale.all { it.preferLocal(ProgressChoice.SMART) })
        assertTrue(writes.all { it.episodeNumber == 3 && it.positionMs == 23000L && it.updatedAt > b.updatedAt })
        assertEquals(listOf("1000002"), manualProgressWrites(listOf(stale[1]), 1000).map { it.seriesId })
    }

    @Test fun advancedPhoneWinsDuringSmartReadbackWithoutConfirmingUnchangedOlderRows() {
        assertTrue(issue.smartCloudWins(a.copy(episodeNumber = 4, positionMs = 1000)))
        assertTrue(issue.smartCloudWins(a.copy(positionMs = 29000)))
        assertFalse(issue.smartCloudWins(b))
        assertFalse(issue.smartCloudWins(null))
        assertFalse(issue.matchesProgress(b))
        assertFalse(issue.smartCloudWins(a.copy(seriesId = "wrong", positionMs = 90000)))
    }
}
