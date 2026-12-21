// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedfruitSyncPolicyTest {
    @Test
    fun furtherCloudProgressWinsAndLocalOnlyOrFurtherRowsUpload() {
        val local = listOf(
            history("older-cloud", updatedAt = 100),
            history("newer-local", updatedAt = 300, positionMs = 18_000),
            history("local-only", updatedAt = 200),
        )
        val remote = listOf(
            history("older-cloud", updatedAt = 150),
            history("newer-local", updatedAt = 250),
        )

        assertEquals(
            listOf("local-only", "newer-local"),
            RedfruitSyncPolicy.progressToUpload(local, remote).map { it.seriesId },
        )
    }

    @Test
    fun furthestEpisodeWinsEvenWhenItsTimestampIsOlder() {
        val local = history("series", updatedAt = 900, episodeNumber = 300)
        val remote = history("series", updatedAt = 100, episodeNumber = 350)

        assertEquals(
            350,
            RedfruitSyncPolicy.mergedHistory(listOf(local), listOf(remote)).single().episodeNumber,
        )
        assertEquals(
            emptyList<String>(),
            RedfruitSyncPolicy.progressToUpload(listOf(local), listOf(remote))
                .map { it.seriesId },
        )
    }

    @Test
    fun duplicateCloudRowsAreReducedByEpisodeBeforeTimestamp() {
        val olderEpisode = history("series", updatedAt = 200, episodeNumber = 300)
        val furthestEpisode = history("series", updatedAt = 100, episodeNumber = 350)

        assertEquals(
            350,
            RedfruitSyncPolicy.mergedHistory(
                local = emptyList(),
                remote = listOf(olderEpisode, furthestEpisode),
                replaceLocal = true,
            ).single().episodeNumber,
        )
        assertEquals(
            emptyList<String>(),
            RedfruitSyncPolicy.progressToUpload(
                local = listOf(history("series", updatedAt = 50, episodeNumber = 340)),
                remote = listOf(olderEpisode, furthestEpisode),
            ).map { it.seriesId },
        )
    }

    @Test
    fun initialFavoriteMergeAddsMissingItemsWithoutRemovingCloudItems() {
        val local = listOf(favorite("local-item"), favorite("shared-item"))
        val remote = listOf(favorite("shared-item"), favorite("cloud-only"))

        assertEquals(
            setOf("local-item", "shared-item", "cloud-only"),
            RedfruitSyncPolicy.mergedFavorites(local, remote).map { it.seriesId }.toSet(),
        )
        assertEquals(
            listOf("local-item"),
            RedfruitSyncPolicy.favoritesToAdd(local, remote).map { it.seriesId },
        )
    }

    @Test
    fun cloudFavoriteRefreshRemovesPhoneDeletedItemsButPreservesPendingWatchAdds() {
        val local = listOf(favorite("deleted-on-phone"), favorite("pending-watch-add"))
        val remote = listOf(favorite("cloud-only"))

        assertEquals(
            setOf("cloud-only", "pending-watch-add"),
            RedfruitSyncPolicy.mergedFavorites(
                local = local,
                remote = remote,
                replaceLocal = true,
                preserveLocalIds = setOf("pending-watch-add"),
            ).map { it.seriesId }.toSet(),
        )
    }

    @Test
    fun libraryFavoritesUseCloudAndPreservePendingWatchChanges() {
        val local = listOf(
            favorite("deleted-on-phone"),
            favorite("pending-watch-add"),
            favorite("stale-local-only"),
        )
        val remote = listOf(
            favorite("deleted-on-phone"),
            favorite("cloud-only"),
        )

        assertEquals(
            setOf("cloud-only", "pending-watch-add"),
            RedfruitSyncPolicy.favoritesForLibrary(
                local = local,
                remote = remote,
                pending = mapOf("deleted-on-phone" to false, "pending-watch-add" to true),
            ).map { it.seriesId }.toSet(),
        )
    }

    @Test
    fun libraryFavoritesUseLocalSnapshotUntilCloudHasBeenRead() {
        val local = listOf(favorite("local-cache"))

        assertEquals(
            local,
            RedfruitSyncPolicy.favoritesForLibrary(local, remote = null, pending = emptyMap()),
        )
    }

    @Test
    fun readBackMustShowSameProgressOrAnewerCloudCursor() {
        val local = history("item", updatedAt = 200, positionMs = 10_000)

        assertTrue(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, local.copy(positionMs = 9_000)))
        assertTrue(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, local.copy(updatedAt = 201)))
        assertTrue(
            RedfruitSyncPolicy.confirmsAtLeastAsNew(
                local.copy(episodeNumber = 300, updatedAt = 900),
                local.copy(episodeNumber = 350, updatedAt = 100),
            ),
        )
        assertTrue(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, local.copy(updatedAt = 199)))
        assertFalse(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, null))
    }

    @Test
    fun secondTruncatedCloudTimestampConfirmsAndDoesNotReupload() {
        val local = history("12345", updatedAt = 1_792_500_123_456L, episodeNumber = 8, positionMs = 42_000L)
        val serverSeconds = local.copy(updatedAt = 1_792_500_123_000L)
        val olderSecond = local.copy(updatedAt = 1_792_500_122_000L, positionMs = 38_000L)

        assertTrue(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, serverSeconds))
        assertFalse(RedfruitSyncPolicy.confirmsAtLeastAsNew(local, olderSecond))
        assertEquals(
            emptyList<String>(),
            RedfruitSyncPolicy.progressToUpload(listOf(local), listOf(serverSeconds)).map { it.seriesId },
        )
        assertEquals(
            listOf("12345"),
            RedfruitSyncPolicy.progressToUpload(listOf(local), listOf(olderSecond)).map { it.seriesId },
        )
    }

    @Test
    fun uploadableWatchRecordRejectsInvalidEpisodeTimestampOrOverflowIds() {
        val valid = history("12345", updatedAt = 1_792_500_123_000L, episodeNumber = 1).copy(episodeId = "67890")
        assertTrue(RedfruitSyncPolicy.isUploadableWatchRecord(valid))
        assertFalse(RedfruitSyncPolicy.isUploadableWatchRecord(valid.copy(episodeNumber = 0)))
        assertFalse(RedfruitSyncPolicy.isUploadableWatchRecord(valid.copy(updatedAt = 0L)))
        assertFalse(RedfruitSyncPolicy.isUploadableWatchRecord(valid.copy(episodeId = "episode-12345")))
        assertFalse(RedfruitSyncPolicy.isUploadableWatchRecord(valid.copy(episodeId = "999999999999999999999")))
        assertFalse(RedfruitSyncPolicy.isUploadableWatchRecord(valid.copy(source = "WEB")))
    }

    @Test
    fun cloudHistoryRefreshRemovesCloudDeletedItemsButPreservesPendingWatchProgressAndCovers() {
        val local = listOf(
            history("deleted-on-phone", updatedAt = 500, episodeNumber = 12),
            history("pending-watch", updatedAt = 600, episodeNumber = 3),
            history("shared", updatedAt = 400, episodeNumber = 10).copy(cover = "https://img/local.jpg"),
        )
        val remote = listOf(
            history("shared", updatedAt = 450, episodeNumber = 11).copy(cover = ""),
            history("cloud-only", updatedAt = 700, episodeNumber = 5),
        )

        val merged = RedfruitSyncPolicy.mergedHistory(
            local = local,
            remote = remote,
            replaceLocal = true,
            preserveLocalIds = setOf("pending-watch"),
        )
        assertEquals(
            setOf("pending-watch", "shared", "cloud-only"),
            merged.map { it.seriesId }.toSet(),
        )
        assertEquals(
            "https://img/local.jpg",
            merged.first { it.seriesId == "shared" }.cover,
        )
    }

    @Test
    fun simultaneousDevicesKeepBothTitlesAndTheFurtherEpisodeEvenOnFullRefresh() {
        val watch = history("same", updatedAt = 1_000, episodeNumber = 350)
        val phone = history("same", updatedAt = 2_000, episodeNumber = 300)
        val remote = listOf(phone, history("phone", updatedAt = 3_000))
        val local = listOf(watch, history("watch", updatedAt = 3_500))
        val merged = RedfruitSyncPolicy.mergedHistory(local, remote, true, setOf("watch"))
        assertEquals(setOf("same", "phone", "watch"), merged.map { it.seriesId }.toSet())
        assertEquals(350, merged.single { it.seriesId == "same" }.episodeNumber)
        assertEquals(listOf("same", "watch"), RedfruitSyncPolicy.progressToUpload(
            merged, remote, includeLocalOnly = false, pendingIds = setOf("watch"),
        ).map { it.seriesId })
        val only = RedfruitSyncPolicy.mergedHistory(local, remote, replaceLocal = true, cloudOnly = true)
        assertEquals(300, only.single { it.seriesId == "same" }.episodeNumber)
        assertFalse(only.any { it.seriesId == "watch" })
    }

    @Test
    fun concurrentSameEpisodeUsesPositionBeforeTimestampAndKeepsOnlyItsDuration() {
        val watch = history("same", updatedAt = 10, positionMs = 45_000).copy(durationMs = 72_562)
        val phone = watch.copy(updatedAt = 20, positionMs = 17_321, durationMs = 0)
        fun combine(remote: WatchHistoryEntity) = RedfruitSyncPolicy.mergedHistory(
            listOf(watch), listOf(remote), replaceLocal = true,
        ).single()
        assertEquals(45_000L, combine(phone).positionMs)
        assertEquals(72_562L, combine(phone).durationMs)
        assertEquals(45_000L, combine(phone.copy(updatedAt = 10)).positionMs)
        assertEquals(0L, combine(phone.copy(episodeNumber = watch.episodeNumber + 1, episodeId = "other")).durationMs)
    }

    @Test
    fun routineSyncDoesNotReuploadCloudDeletedHistoryOrFavorites() {
        val localHistory = listOf(
            history("deleted-on-phone", updatedAt = 500, episodeNumber = 12),
            history("pending-watch", updatedAt = 600, episodeNumber = 3),
            history("further-on-watch", updatedAt = 700, episodeNumber = 20),
            history("behind-on-watch", updatedAt = 800, episodeNumber = 5),
        )
        val remoteHistory = listOf(
            history("further-on-watch", updatedAt = 650, episodeNumber = 18),
            history("behind-on-watch", updatedAt = 600, episodeNumber = 10),
        )

        assertEquals(
            listOf("pending-watch", "further-on-watch"),
            RedfruitSyncPolicy.progressToUpload(
                local = localHistory,
                remote = remoteHistory,
                includeLocalOnly = false,
                pendingIds = setOf("pending-watch"),
            ).map { it.seriesId },
        )

        val localFavorites = listOf(
            favorite("deleted-on-phone"),
            favorite("pending-add"),
            favorite("shared"),
        )
        val remoteFavorites = listOf(favorite("shared"))

        assertEquals(
            listOf("pending-add"),
            RedfruitSyncPolicy.favoritesToAdd(
                local = localFavorites,
                remote = remoteFavorites,
                includeLocalOnly = false,
                pendingAddIds = setOf("pending-add"),
            ).map { it.seriesId },
        )
    }

    @Test
    fun dismissedHistoryStaysHiddenUntilCloudAdvancesOrWatchReplays() {
        val remote = listOf(
            history("still-same", updatedAt = 500, episodeNumber = 12),
            history("advanced-ep", updatedAt = 400, episodeNumber = 13),
            history("advanced-time", updatedAt = 600, episodeNumber = 12),
            history("rewatched-on-watch", updatedAt = 500, episodeNumber = 12),
            history("untouched", updatedAt = 500, episodeNumber = 5),
        )
        val dismissed = mapOf(
            "still-same" to DismissedHistoryMark(episodeNumber = 12, updatedAt = 500),
            "advanced-ep" to DismissedHistoryMark(episodeNumber = 12, updatedAt = 500),
            "advanced-time" to DismissedHistoryMark(episodeNumber = 12, updatedAt = 500),
            "rewatched-on-watch" to DismissedHistoryMark(episodeNumber = 12, updatedAt = 500),
        )

        val visible = RedfruitSyncPolicy.filterDismissedHistory(
            remote = remote,
            dismissed = dismissed,
            restoredIds = setOf("rewatched-on-watch"),
        )

        assertEquals(
            listOf("advanced-ep", "advanced-time", "rewatched-on-watch", "untouched"),
            visible.map { it.seriesId },
        )
        assertEquals(
            setOf("still-same", "rewatched-on-watch"),
            RedfruitSyncPolicy.pruneDismissedHistory(remote, dismissed).keys,
        )
    }

    @Test
    fun clearedHistoryWatermarkHidesOlderCloudRowsButAllowsNewActivity() {
        val remote = listOf(
            history("old-before-clear", updatedAt = 1_000, episodeNumber = 20),
            history("at-clear-time", updatedAt = 2_000, episodeNumber = 8),
            history("watched-after-clear", updatedAt = 2_001, episodeNumber = 3),
            history("replayed-on-watch", updatedAt = 1_500, episodeNumber = 5),
        )

        val visible = RedfruitSyncPolicy.filterDismissedHistory(
            remote = remote,
            dismissed = emptyMap(),
            clearedAtMs = 2_000L,
            restoredIds = setOf("replayed-on-watch"),
        )

        assertEquals(
            listOf("watched-after-clear", "replayed-on-watch"),
            visible.map { it.seriesId },
        )
    }

    private fun history(
        seriesId: String,
        updatedAt: Long,
        positionMs: Long = 10_000,
        episodeNumber: Int = 1,
    ) = WatchHistoryEntity(
        seriesId = seriesId,
        seriesTitle = seriesId,
        cover = "",
        episodeId = "episode-$seriesId",
        episodeNumber = episodeNumber,
        positionMs = positionMs,
        durationMs = 20_000,
        updatedAt = updatedAt,
        source = "APP",
    )

    private fun favorite(seriesId: String) = FavoriteEntity(
        seriesId = seriesId,
        seriesTitle = seriesId,
        cover = "",
        source = "APP",
        updatedAt = 1,
    )
}
