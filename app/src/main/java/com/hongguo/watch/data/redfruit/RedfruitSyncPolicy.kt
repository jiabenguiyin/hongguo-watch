// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import kotlin.math.abs

/**
 * 本机删除单条观看历史时的云端水位：
 * 只要云端未推进到更后集数（或同集更新时间戳），刷新时不再让已删条目复活。
 */
internal data class DismissedHistoryMark(
    val episodeNumber: Int,
    val updatedAt: Long,
)

internal object RedfruitSyncPolicy {
    fun filterDismissedHistory(
        remote: List<WatchHistoryEntity>,
        dismissed: Map<String, DismissedHistoryMark>,
        clearedAtMs: Long = 0L,
        restoredIds: Set<String> = emptySet(),
    ): List<WatchHistoryEntity> {
        if (dismissed.isEmpty() && clearedAtMs <= 0L) return remote
        return remote.filter { row ->
            if (row.seriesId in restoredIds) return@filter true
            val mark = dismissed[row.seriesId]
            if (mark != null) {
                hasAdvancedBeyond(row, mark)
            } else if (clearedAtMs > 0L) {
                row.updatedAt > clearedAtMs
            } else {
                true
            }
        }
    }

    /** 清理已不在云端或云端已有新观看进度的隐藏记录，避免标记无限累积。 */
    fun pruneDismissedHistory(
        remote: List<WatchHistoryEntity>,
        dismissed: Map<String, DismissedHistoryMark>,
    ): Map<String, DismissedHistoryMark> {
        if (dismissed.isEmpty()) return emptyMap()
        val remoteBySeries = latestBySeries(remote).associateBy { it.seriesId }
        val kept = linkedMapOf<String, DismissedHistoryMark>()
        for ((seriesId, mark) in dismissed) {
            val remoteRow = remoteBySeries[seriesId] ?: continue
            if (!hasAdvancedBeyond(remoteRow, mark)) {
                kept[seriesId] = mark
            }
        }
        return kept
    }

    private fun hasAdvancedBeyond(
        remote: WatchHistoryEntity,
        mark: DismissedHistoryMark,
    ): Boolean =
        remote.episodeNumber > mark.episodeNumber ||
            (remote.episodeNumber == mark.episodeNumber && remote.updatedAt > mark.updatedAt)

    fun favoritesForLibrary(
        local: List<FavoriteEntity>,
        remote: List<FavoriteEntity>?,
        pending: Map<String, Boolean>,
    ): List<FavoriteEntity> {
        if (remote == null) return local
        return mergedFavorites(
            local = local,
            remote = remote.filter { pending[it.seriesId] != false },
            replaceLocal = true,
            preserveLocalIds = pending.filterValues { it }.keys,
        )
    }

    // A rewatch or a clock offset must never move a synced cursor backwards.
    private val byProgress = compareBy<WatchHistoryEntity> { it.episodeNumber }
        .thenBy { it.positionMs }
        .thenBy { it.updatedAt }

    fun compareProgress(first: WatchHistoryEntity, second: WatchHistoryEntity): Int =
        byProgress.compare(first, second)

    fun mergedHistory(
        local: List<WatchHistoryEntity>,
        remote: List<WatchHistoryEntity>,
        replaceLocal: Boolean = false,
        preserveLocalIds: Set<String> = emptySet(),
        cloudOnly: Boolean = false,
    ): List<WatchHistoryEntity> {
        val localBySeries = local.associateBy { it.seriesId }
        val candidates = when {
            cloudOnly -> remote
            replaceLocal -> {
                // A remote deletion and a phone rewatch are different: only the
                // former may remove an already acknowledged local record.
                val shared = remote.mapTo(hashSetOf()) { it.seriesId }
                remote + local.filter { it.seriesId in preserveLocalIds || it.seriesId in shared }
            }
            else -> local + remote
        }
        return latestBySeries(candidates).map { row ->
            val previous = localBySeries[row.seriesId] ?: return@map row
            val sameEpisode = row.episodeNumber == previous.episodeNumber &&
                row.episodeId.isNotBlank() && row.episodeId == previous.episodeId
            val duration = if (sameEpisode && row.durationMs <= 0L) previous.durationMs else row.durationMs
            if (row.cover.isNotBlank() && duration == row.durationMs) row
            else row.copy(cover = row.cover.ifBlank { previous.cover }, durationMs = duration)
        }
    }

    fun latestBySeries(rows: List<WatchHistoryEntity>): List<WatchHistoryEntity> =
        rows
            .groupBy { it.seriesId }
            .values
            .mapNotNull { entries ->
                val best = entries.maxWithOrNull(byProgress) ?: return@mapNotNull null
                val maxCount = entries.maxOf { it.episodeCount }
                if (maxCount > best.episodeCount) best.copy(episodeCount = maxCount) else best
            }

    fun mergedFavorites(
        local: List<FavoriteEntity>,
        remote: List<FavoriteEntity>,
        replaceLocal: Boolean = false,
        preserveLocalIds: Set<String> = emptySet(),
    ): List<FavoriteEntity> {
        val candidates = if (replaceLocal) {
            remote + local.filter { it.seriesId in preserveLocalIds }
        } else {
            local + remote
        }
        return candidates
            .groupBy { it.seriesId }
            .values
            .map { rows ->
                val preferred = rows.maxByOrNull { it.updatedAt } ?: rows.first()
                val other = rows.firstOrNull { it !== preferred }
                preferred.copy(
                    seriesTitle = preferred.seriesTitle.ifBlank { other?.seriesTitle.orEmpty() },
                    cover = preferred.cover.ifBlank { other?.cover.orEmpty() },
                    episodeCount = maxOf(preferred.episodeCount, other?.episodeCount ?: 0),
                )
            }
    }

    fun isUploadableWatchRecord(row: WatchHistoryEntity): Boolean {
        if (row.source != "APP" || row.episodeNumber <= 0 || row.updatedAt <= 0L) return false
        val seriesNum = row.seriesId.toLongOrNull() ?: return false
        val episodeNum = row.episodeId.toLongOrNull() ?: return false
        return seriesNum > 0L && episodeNum > 0L
    }

    fun progressToUpload(
        local: List<WatchHistoryEntity>,
        remote: List<WatchHistoryEntity>,
        includeLocalOnly: Boolean = true,
        pendingIds: Set<String> = emptySet(),
    ): List<WatchHistoryEntity> {
        val remoteBySeries = latestBySeries(remote).associateBy { it.seriesId }
        return latestBySeries(local)
            .filter { row ->
                val remoteRow = remoteBySeries[row.seriesId]
                if (remoteRow != null) {
                    !confirmsAtLeastAsNew(row, remoteRow)
                } else {
                    includeLocalOnly || row.seriesId in pendingIds
                }
            }
            .sortedBy { it.updatedAt }
    }

    fun favoritesToAdd(
        local: List<FavoriteEntity>,
        remote: List<FavoriteEntity>,
        includeLocalOnly: Boolean = true,
        pendingAddIds: Set<String> = emptySet(),
    ): List<FavoriteEntity> {
        val remoteIds = remote.mapTo(mutableSetOf()) { it.seriesId }
        return local.filter { fav ->
            fav.seriesId !in remoteIds && (includeLocalOnly || fav.seriesId in pendingAddIds)
        }
    }

    fun confirmsAtLeastAsNew(
        local: WatchHistoryEntity,
        remote: WatchHistoryEntity?,
        positionToleranceMs: Long = 2_000L,
    ): Boolean {
        if (remote == null || remote.seriesId != local.seriesId) return false
        if (remote.episodeNumber != local.episodeNumber) return remote.episodeNumber > local.episodeNumber
        // The server can keep its own write time. Equal playback cursors need no re-upload.
        if (remote.positionMs >= local.positionMs) return true
        val sameSecondTruncated = remote.updatedAt >= 1_000_000_000_000L &&
            remote.updatedAt % 1_000L == 0L &&
            (local.updatedAt - remote.updatedAt) in 0L..999L
        return (remote.updatedAt == local.updatedAt || sameSecondTruncated) &&
            remote.episodeId == local.episodeId &&
            abs(remote.positionMs - local.positionMs) <= positionToleranceMs
    }
}
