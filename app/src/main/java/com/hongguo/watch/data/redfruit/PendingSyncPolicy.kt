// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.redfruit

import com.hongguo.watch.data.db.WatchHistoryEntity

/**
 * A conflict is still durable, but does not belong to the next unrelated automatic write.
 * A clock tick alone is not new viewing progress. An explicit review can always resubmit it.
 */
internal class PendingSyncPolicy(conflicts: List<SyncConflict>) {
    private val held = conflicts.associateBy { it.key }

    fun progress(row: WatchHistoryEntity): Boolean {
        val previous = held[false to row.seriesId]?.local ?: return true
        return row.episodeNumber > previous.episodeNumber ||
            (row.episodeNumber == previous.episodeNumber && row.positionMs > previous.positionMs)
    }

    fun deletion(id: String, time: Long): Boolean = held[false to id]?.deletedAt != time

    fun favorite(id: String, add: Boolean): Boolean {
        val previous = held[true to id] ?: return true
        return (previous.localStar != null) != add
    }

    companion object {
        /** A filtered or truncated history page cannot prove a missing row was deleted. */
        fun deletionConfirmed(remote: WatchHistoryEntity?, deletedAt: Long, partial: Boolean): Boolean =
            if (remote == null) !partial else remote.updatedAt > deletedAt

        fun lateProgressConfirmed(
            item: SyncConflict,
            pending: WatchHistoryEntity?,
            remote: WatchHistoryEntity?,
        ): Boolean {
            val local = item.local ?: return false
            if (item.favorite || item.deletedAt != null || remote == null) return false
            if (pending != null && !RedfruitSyncPolicy.confirmsAtLeastAsNew(pending, remote)) return false
            return RedfruitSyncPolicy.confirmsAtLeastAsNew(local, remote)
        }
    }
}
