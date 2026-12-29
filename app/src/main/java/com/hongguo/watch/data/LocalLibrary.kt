package com.hongguo.watch.data

import androidx.room.withTransaction
import com.hongguo.watch.data.db.AppDatabase
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.LibraryChangeEntity
import com.hongguo.watch.data.db.LibraryChangeEntity.Companion.FAVORITE
import com.hongguo.watch.data.db.LibraryChangeEntity.Companion.HISTORY
import com.hongguo.watch.data.db.LibraryChangeEntity.Companion.HISTORY_CLEAR
import com.hongguo.watch.data.db.LibraryChangeEntity.Companion.REDFRUIT_PROGRESS
import com.hongguo.watch.data.db.LibrarySyncState
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.redfruit.RedfruitSyncPolicy
import com.hongguo.watch.data.redfruit.SyncConflict
import kotlinx.coroutines.flow.Flow

/** Keeps the visible library and the unsent local changes in the same Room transaction. */
internal class LocalLibrary(
    private val database: AppDatabase,
    private val redfruitAccount: Boolean = false,
) {
    val history = database.watchHistoryDao()
    val favorites = database.favoriteDao()
    private val changes = database.libraryChangeDao()
    private val state = database.librarySyncStateDao()

    suspend fun saveProgress(record: WatchHistoryEntity): Boolean = database.withTransaction {
        val pending = redfruitAccount && record.isOfficialRedfruitRow() && record.episodeId.isOfficialRedfruitId()
        // Check in the same transaction as the upsert, including after a concurrent cloud refresh.
        if (pending) {
            val previous = history.find(record.seriesId)
            if (previous != null && RedfruitSyncPolicy.isUploadableWatchRecord(previous) &&
                RedfruitSyncPolicy.compareProgress(previous, record) > 0
            ) return@withTransaction false
        }
        history.upsert(record)
        recordChange(if (pending) REDFRUIT_PROGRESS else HISTORY, record.seriesId, deleted = false)
        true
    }

    suspend fun pendingWatchProgress(): List<WatchHistoryEntity> = database.withTransaction {
        val ids = changes.pendingKind(REDFRUIT_PROGRESS).map { it.seriesId }
        ids.chunked(KEY_CHUNK_SIZE).flatMap { history.findAll(it) }
            .filter { RedfruitSyncPolicy.isUploadableWatchRecord(it) }
    }

    /** Compare and apply only reviewed keys. Never turn a cloud choice into a new upload. */
    suspend fun settleConflicts(
        reviewed: List<SyncConflict>,
        remote: Map<String, WatchHistoryEntity>,
        stars: Map<String, FavoriteEntity>,
        keepLocal: Set<Pair<Boolean, String>>,
    ): List<SyncConflict> = database.withTransaction {
        check(redfruitAccount)
        reviewed.filter { item ->
            val id = item.id
            if (item.favorite) {
                if (!item.currentLocal(null, favorites.find(id))) return@filter false
                if (item.key !in keepLocal) {
                    val star = stars[id]
                    if (star == null) favorites.delete(id) else favorites.upsert(star)
                }
            } else {
                if (!item.currentLocal(history.find(id), null)) return@filter false
                if (item.key !in keepLocal) {
                    val row = remote[id]
                    if (row == null) history.deleteAll(listOf(id)) else history.upsert(row)
                }
                changes.discardSeries(REDFRUIT_PROGRESS, listOf(id))
            }
            true
        }
    }

    suspend fun forgetPendingWatchProgress() = changes.discardKind(REDFRUIT_PROGRESS)

    suspend fun clearHistory() = database.withTransaction {
        history.clear()
        changes.discardKind(HISTORY)
        if (redfruitAccount) forgetPendingWatchProgress()
        recordChange(HISTORY_CLEAR, "", deleted = true)
    }

    suspend fun deleteHistory(seriesId: String) = database.withTransaction {
        val id = seriesId.trim()
        if (id.isEmpty()) return@withTransaction
        history.deleteAll(listOf(id))
        changes.discardSeries(HISTORY, listOf(id))
        if (redfruitAccount) changes.discardSeries(REDFRUIT_PROGRESS, listOf(id))
        recordChange(HISTORY, id, deleted = true)
    }

    /** Null result means a concurrent refresh has already applied the requested state. */
    suspend fun changeFavorite(record: FavoriteEntity, desired: Boolean? = null): Boolean? =
        database.withTransaction {
            val current = favorites.exists(record.seriesId)
            val added = favoriteChange(current, desired) ?: return@withTransaction null
            if (added) favorites.upsert(record) else favorites.delete(record.seriesId)
            recordChange(FAVORITE, record.seriesId, deleted = !added)
            added
        }

    private suspend fun recordChange(kind: String, seriesId: String, deleted: Boolean) {
        val base = changes.baseCursorFor(kind, seriesId) ?: syncState().cursor
        changes.record(LibraryChangeEntity(kind = kind, seriesId = seriesId, deleted = deleted, baseCursor = base))
    }

    fun observePending(): Flow<Long> = changes.observePending()

    suspend fun syncState(): LibrarySyncState = state.read() ?: LibrarySyncState()

    /** Reads the entire local library and the journal together for an explicit import. */
    suspend fun snapshot(): Snapshot = database.withTransaction {
        Snapshot(history.allForSync(), favorites.allForSync(), changes.allInOrder())
    }

    /** Removes official Redfruit rows after they have been moved into an account library. */
    suspend fun removeOfficialRedfruitRows() = database.withTransaction {
        val officialHistoryIds = history.allForSync()
            .filter { it.isOfficialRedfruitRow() }
            .map { it.seriesId }
            .distinct()
        val officialFavoriteIds = favorites.allForSync()
            .filter { it.isOfficialRedfruitRow() }
            .map { it.seriesId }
            .distinct()
        officialHistoryIds.chunked(KEY_CHUNK_SIZE).forEach {
            history.deleteAll(it)
            changes.discardSeries(HISTORY, it)
        }
        officialFavoriteIds.chunked(KEY_CHUNK_SIZE).forEach {
            favorites.deleteAll(it)
            changes.discardSeries(FAVORITE, it)
        }
    }

    /**
     * Materializes the official Redfruit cloud snapshot in the active local
     * library without creating self-sync journal entries. This keeps the
     * library view and the Redfruit account view on the same rows.
     *
     * A normal merge unions favorites and chooses progress by episode first,
     * then position and finally timestamp. [replaceLocal] is used only for the
     * explicit "use cloud data" choice during the first account login.
     */
    suspend fun mergeOfficialCloud(
        remoteHistory: List<WatchHistoryEntity>,
        remoteFavorites: List<FavoriteEntity>,
        replaceLocal: Boolean = false,
        replaceLocalHistory: Boolean = replaceLocal,
        keepMissingHistory: Boolean = false,
        preserveHistoryIds: Set<String> = emptySet(),
        replaceLocalFavorites: Boolean = replaceLocal,
        preserveFavoriteIds: Set<String> = emptySet(),
    ) = database.withTransaction {
        val localHistory = history.allForSync()
        val localFavorites = favorites.allForSync()
        val officialLocalHistory = localHistory.filter { it.isOfficialRedfruitRow() }
        val officialLocalFavorites = localFavorites.filter { it.isOfficialRedfruitRow() }
        val officialRemoteHistory = remoteHistory.filter { it.isOfficialRedfruitRow() }
        val officialRemoteFavorites = remoteFavorites.filter { it.isOfficialRedfruitRow() }

        // Check the durable journal inside the merge transaction. A playback save may
        // have committed while the server response was in flight, before its UI callback.
        val protectedIds = if (keepMissingHistory) preserveHistoryIds + officialLocalHistory.map { it.seriesId } else preserveHistoryIds
        val keepHistoryIds = if (redfruitAccount && replaceLocalHistory && !replaceLocal) {
            val pending = changes.pendingKind(REDFRUIT_PROGRESS)
            val localById = officialLocalHistory.associateBy { it.seriesId }
            val remoteById = officialRemoteHistory.associateBy { it.seriesId }
            val (confirmed, unsent) = pending.partition { change ->
                val local = localById[change.seriesId]
                local == null || RedfruitSyncPolicy.confirmsAtLeastAsNew(local, remoteById[change.seriesId])
            }
            confirmed.map { it.sequence }.chunked(KEY_CHUNK_SIZE).forEach { changes.acknowledge(it) }
            protectedIds + unsent.map { it.seriesId }
        } else {
            if (redfruitAccount && replaceLocal && !keepMissingHistory) forgetPendingWatchProgress()
            protectedIds
        }
        val mergedHistory = RedfruitSyncPolicy.mergedHistory(
            local = officialLocalHistory,
            remote = officialRemoteHistory,
            replaceLocal = replaceLocalHistory,
            preserveLocalIds = keepHistoryIds,
            cloudOnly = replaceLocal,
        )
        val remoteHistoryIds = officialRemoteHistory.mapTo(mutableSetOf()) { it.seriesId }
        if (replaceLocalHistory) {
            val remove = officialLocalHistory
                .map { it.seriesId }
                .filter { it !in remoteHistoryIds && it !in keepHistoryIds }
            if (remove.isNotEmpty()) {
                remove.chunked(KEY_CHUNK_SIZE).forEach { history.deleteAll(it) }
            }
        }
        val localHistoryBySeries = officialLocalHistory.associateBy { it.seriesId }
        mergedHistory
            .filter { localHistoryBySeries[it.seriesId] != it }
            .chunked(KEY_CHUNK_SIZE)
            .forEach { history.upsertAll(it) }

        val localFavoriteBySeries = officialLocalFavorites.associateBy { it.seriesId }
        val mergedFavorites = RedfruitSyncPolicy.mergedFavorites(
            local = officialLocalFavorites,
            remote = officialRemoteFavorites,
            replaceLocal = replaceLocalFavorites,
            preserveLocalIds = preserveFavoriteIds,
        )
        val remoteFavoriteIds = officialRemoteFavorites.mapTo(mutableSetOf()) { it.seriesId }
        if (replaceLocalFavorites) {
            val remove = officialLocalFavorites
                .map { it.seriesId }
                .filter { it !in remoteFavoriteIds && it !in preserveFavoriteIds }
            if (remove.isNotEmpty()) {
                remove.chunked(KEY_CHUNK_SIZE).forEach { favorites.deleteAll(it) }
            }
        }
        mergedFavorites
            .filter { localFavoriteBySeries[it.seriesId] != it }
            .chunked(KEY_CHUNK_SIZE)
            .forEach { favorites.upsertAll(it) }
    }

    suspend fun batch(limit: Int): Batch = database.withTransaction {
        require(limit > 0)
        val pending = changes.next(limit)
        val historyIds = pending.filter { it.kind == HISTORY && !it.deleted }.map { it.seriesId }
        val favoriteIds = pending.filter { it.kind == FAVORITE && !it.deleted }.map { it.seriesId }
        Batch(
            cursor = syncState().cursor,
            changes = pending,
            history = historyIds.chunked(KEY_CHUNK_SIZE).flatMap { history.findAll(it) },
            favorites = favoriteIds.chunked(KEY_CHUNK_SIZE).flatMap { favorites.findAll(it) },
        )
    }

    suspend fun applySync(
        cursor: Long,
        history: List<WatchHistoryEntity>,
        favorites: List<FavoriteEntity>,
        sent: List<LibraryChangeEntity>,
        accepted: Map<Long, Long>,
        initialized: Boolean,
        syncedAt: Long,
    ) = database.withTransaction {
        for (change in sent) {
            val revision = accepted[change.sequence] ?: continue
            if (change.kind == HISTORY_CLEAR) {
                changes.rebaseAfterClear(change.sequence, revision)
            } else {
                changes.rebaseNewer(change.kind, change.seriesId, change.sequence, revision)
            }
        }
        // A conflict consumes the sent operation. A local edit after capture has a different sequence.
        for (sequences in sent.map { it.sequence }.chunked(KEY_CHUNK_SIZE)) {
            changes.acknowledge(sequences)
        }

        val pending = changes.allInOrder()
        val visibleHistory = if (pending.any { it.kind == HISTORY_CLEAR }) emptyList() else history
        mergeHistory(visibleHistory, pending.filter { it.kind == HISTORY }.map { it.seriesId }.toSet())
        mergeFavorites(favorites, pending.filter { it.kind == FAVORITE }.map { it.seriesId }.toSet())
        state.save(LibrarySyncState(cursor = cursor, initialized = initialized, lastSyncAt = syncedAt))
    }

    private suspend fun mergeHistory(remote: List<WatchHistoryEntity>, pending: Set<String>) {
        val local = history.allForSync().associateBy { it.seriesId }
        val removed = local.keys - remote.map { it.seriesId }.toSet() - pending
        for (keys in removed.chunked(KEY_CHUNK_SIZE)) {
            history.deleteAll(keys)
        }
        val changed = remote.filter { it.seriesId !in pending && local[it.seriesId] != it }
        if (changed.isNotEmpty()) history.upsertAll(changed)
    }

    private suspend fun mergeFavorites(remote: List<FavoriteEntity>, pending: Set<String>) {
        val local = favorites.allForSync().associateBy { it.seriesId }
        val removed = local.keys - remote.map { it.seriesId }.toSet() - pending
        for (keys in removed.chunked(KEY_CHUNK_SIZE)) {
            favorites.deleteAll(keys)
        }
        // Enriched display metadata is local. updatedAt changes when the favorite is added again.
        val changed = remote.filter { it.seriesId !in pending && local[it.seriesId]?.updatedAt != it.updatedAt }
        if (changed.isNotEmpty()) favorites.upsertAll(changed)
    }

    data class Snapshot(
        val history: List<WatchHistoryEntity>,
        val favorites: List<FavoriteEntity>,
        val changes: List<LibraryChangeEntity>,
    )

    data class Batch(
        val cursor: Long,
        val changes: List<LibraryChangeEntity>,
        val history: List<WatchHistoryEntity>,
        val favorites: List<FavoriteEntity>,
    )

    private companion object {
        const val KEY_CHUNK_SIZE = 500
    }
}

/** An explicit action can become a no-op if cloud sync won the race. */
internal fun favoriteChange(current: Boolean, desired: Boolean?): Boolean? =
    if (desired == current) null else !current

private fun WatchHistoryEntity.isOfficialRedfruitRow(): Boolean =
    source == "APP" && seriesId.isOfficialRedfruitId()

private fun FavoriteEntity.isOfficialRedfruitRow(): Boolean =
    source == "APP" && seriesId.isOfficialRedfruitId()

private fun String.isOfficialRedfruitId(): Boolean =
    length in 1..30 && all { it in '0'..'9' } && any { it != '0' }
