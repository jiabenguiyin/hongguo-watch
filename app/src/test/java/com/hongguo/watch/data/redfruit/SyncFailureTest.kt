package com.hongguo.watch.data.redfruit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import com.hongguo.watch.data.db.WatchHistoryEntity
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class SyncFailureTest {
    @Test fun currentNetworkIsNotARecoveryAndSwitchOnlyFiresOnce() {
        val events = SyncNetworkTransitions("wifi")
        assertFalse(events.available("wifi"))
        assertTrue(events.available("cell"))
        events.lost("wifi")
        assertFalse(events.available("cell"))
        events.lost("cell")
        assertTrue(events.available("cell"))
        assertFalse(events.available("cell"))
        assertTrue(SyncNetworkTransitions<String>(null).available("wifi"))
    }

    @Test fun unconfirmedOrRejectedWritesDoNotTriggerAnAutomaticMerge() {
        for (issue in listOf(SyncIssue.HISTORY, SyncIssue.FAVORITES, SyncIssue.BOTH, SyncIssue.SESSION,
            SyncIssue.RATE_LIMIT, SyncIssue.STORAGE, SyncIssue.SERVICE)) {
            val failure = RedfruitCloudException("test", issue = issue)
            assertFalse(RedfruitSyncRetryPolicy.isRetryableError(failure))
            assertFalse(RedfruitSyncRetryPolicy.recoverWrite(true, true, issue, false))
            assertFalse(RedfruitSyncRetryPolicy.recoverWrite(true, true, issue, true))
        }
        assertEquals(SyncIssue.HISTORY, SyncIssue.unconfirmed(true, false))
        assertEquals(SyncIssue.FAVORITES, SyncIssue.unconfirmed(false, true))
        assertEquals(SyncIssue.BOTH, SyncIssue.unconfirmed(true, true))
    }

    @Test fun realNetworkRecoveryRequiresEnabledSync() {
        for (e in listOf(UnknownHostException(), SocketTimeoutException(), java.io.IOException())) {
            val issue = SyncIssue.classify(e)
            assertTrue(RedfruitSyncRetryPolicy.recoverWrite(true, true, issue, true))
            assertFalse(RedfruitSyncRetryPolicy.recoverWrite(true, true, issue, false))
            assertFalse(RedfruitSyncRetryPolicy.recoverWrite(false, true, issue, true))
        }
        assertTrue(RedfruitSyncRetryPolicy.recoverWrite(true, false, null, false))
        assertFalse(RedfruitSyncRetryPolicy.isRetryableError(RedfruitCloudException("bad", httpStatus = 400)))
        assertTrue(RedfruitSyncRetryPolicy.isRetryableError(RedfruitCloudException("down", httpStatus = 502)))
    }

    @Test fun readTimeoutIsReportedWithoutSwallowingCancellation() = runBlocking {
        val timed = runCatching { boundedLibraryRead(30) { delay(10_000); "late" } }
        assertTrue(timed.exceptionOrNull() is SocketTimeoutException)
        assertEquals("ok", boundedLibraryRead(500) { "ok" })
        val cancelled = runCatching { boundedLibraryRead<String>(500) { throw CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    @Test fun episodeThenPositionWinsRegardlessOfWhichDeviceHasTheNewerClock() {
        val phone = WatchHistoryEntity("100001", "测试", "", "200002", 2, 50000, 60000, 800, "APP")
        val watch = phone.copy(episodeId = "200003", episodeNumber = 3, positionMs = 5000, updatedAt = 200)
        val further = watch.copy(positionMs = 35000, updatedAt = 100)
        for ((behind, ahead) in listOf(phone to watch, watch to further)) {
            assertEquals(ahead, RedfruitSyncPolicy.mergedHistory(listOf(behind), listOf(ahead)).single())
            assertEquals(ahead, RedfruitSyncPolicy.mergedHistory(listOf(ahead), listOf(behind)).single())
            assertEquals(listOf(ahead), RedfruitSyncPolicy.progressToUpload(listOf(ahead, behind), listOf(behind)))
            assertTrue(RedfruitSyncPolicy.progressToUpload(listOf(behind), listOf(ahead)).isEmpty())
            assertTrue(RedfruitSyncPolicy.confirmsAtLeastAsNew(behind, ahead))
            assertFalse(RedfruitSyncPolicy.confirmsAtLeastAsNew(ahead, behind))
        }
        assertFalse(RedfruitSyncPolicy.confirmsAtLeastAsNew(phone, watch.copy(seriesId = "100002")))
    }

    @Test fun confirmedHistoryIsNotSentTwiceWhileAnOlderRowRemainsPending() {
        val first = WatchHistoryEntity("100001", "本地", "", "200001", 2, 8000, 60000, 200, "APP")
        val second = first.copy(seriesId = "100002", episodeId = "200002")
        val remote = listOf(first)
        val rows = RedfruitSyncPolicy.mergedHistory(
            listOf(first, second), remote, replaceLocal = true, preserveLocalIds = setOf(second.seriesId),
        )
        assertEquals(setOf(first, second), rows.toSet())
        assertEquals(listOf(second), RedfruitSyncPolicy.progressToUpload(rows, remote))
        assertTrue(RedfruitSyncPolicy.progressToUpload(rows, listOf(first, second)).isEmpty())
    }
}
