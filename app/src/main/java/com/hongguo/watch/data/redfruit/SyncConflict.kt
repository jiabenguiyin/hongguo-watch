// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity

internal enum class ProgressChoice { SMART, LOCAL, CLOUD }

/** A missing side is an explicit absence, not a failed read. */
internal data class SyncConflict(
    val id: String,
    val local: WatchHistoryEntity? = null,
    val remote: WatchHistoryEntity? = null,
    val deletedAt: Long? = null,
    val favorite: Boolean = false,
    val localStar: FavoriteEntity? = null,
    val remoteStar: FavoriteEntity? = null,
) {
    val key get() = favorite to id
    val title get() = sequenceOf(local?.seriesTitle, remote?.seriesTitle, localStar?.seriesTitle,
        remoteStar?.seriesTitle).firstOrNull { !it.isNullOrBlank() } ?: "剧集 $id"

    fun preferLocal(choice: ProgressChoice) = when (choice) {
        ProgressChoice.LOCAL -> true
        ProgressChoice.CLOUD -> false
        ProgressChoice.SMART -> when {
            favorite -> localStar != null && remoteStar == null
            local == null -> false
            remote == null -> true
            else -> RedfruitSyncPolicy.compareProgress(local, remote) > 0
        }
    }

    fun removes(choice: ProgressChoice): Boolean {
        val fromLocal = preferLocal(choice)
        return if (favorite) (if (fromLocal) localStar else remoteStar) == null
            else (if (fromLocal) local else remote) == null
    }

    fun currentLocal(row: WatchHistoryEntity?, star: FavoriteEntity?) =
        if (favorite) sameStar(localStar, star) else sameCursor(local, row)

    fun currentCloud(row: WatchHistoryEntity?, star: FavoriteEntity?) =
        if (favorite) sameStar(remoteStar, star) else sameCursor(remote, row)

    fun smartCloudWins(row: WatchHistoryEntity?): Boolean =
        local != null && row != null && row.seriesId == id &&
            (row.episodeNumber > local.episodeNumber ||
                (row.episodeNumber == local.episodeNumber && row.positionMs > local.positionMs))

    fun matchesProgress(row: WatchHistoryEntity?): Boolean {
        val wanted = local ?: return row == null
        return row != null && row.seriesId == id && row.episodeNumber == wanted.episodeNumber &&
            (row.episodeId.isEmpty() || row.episodeId == wanted.episodeId) &&
            kotlin.math.abs(row.positionMs - wanted.positionMs) <= 2_000 &&
            (row.positionMs == wanted.positionMs || !sameCursor(row, remote))
    }

    private fun sameStar(a: FavoriteEntity?, b: FavoriteEntity?) =
        a?.seriesId == b?.seriesId && a?.updatedAt == b?.updatedAt && a?.source == b?.source

    private fun sameCursor(a: WatchHistoryEntity?, b: WatchHistoryEntity?) =
        a?.seriesId == b?.seriesId && a?.episodeNumber == b?.episodeNumber && a?.episodeId == b?.episodeId &&
            a?.positionMs == b?.positionMs && a?.updatedAt == b?.updatedAt && a?.source == b?.source
}

/** A manual decision is a new sync event. Keep the on-device playback timestamps intact.
 * Preserve the relative ordering of the selected titles; do not synthesize future times.
 */
internal fun manualProgressWrites(sending: List<SyncConflict>, now: Long): List<WatchHistoryEntity> {
    val rows = sending.mapNotNull { it.local }.sortedBy { it.updatedAt }
    return rows.mapIndexed { index, row -> row.copy(updatedAt = now - rows.lastIndex + index) }
}
