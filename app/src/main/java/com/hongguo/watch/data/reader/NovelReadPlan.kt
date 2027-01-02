// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

internal object NovelReadPlan {
    /** Only the manual picker can use a local snapshot. Do not hide announced new chapters
     * or report that a serial is complete solely on the basis of its old directory. */
    fun selectionSnapshot(
        book: Novel,
        cached: NovelDirectory?,
        currentId: String?,
        savedIds: Set<String>,
    ): NovelDirectory? {
        if (cached == null || cached.book.id != book.id || savedIds.isEmpty()) return null
        if (book.count > cached.chapters.size || cached.chapters.none { it.id in savedIds }) return null
        if (!currentId.isNullOrBlank() && cached.chapters.none { it.id == currentId }) return null
        return cached.takeIf { it.chapters.any { ch -> ch.id !in savedIds } }
    }

    /** 断网时保留旧目录用于选章。联网后重试明确指定的新章节时，过时目录不能挡住刷新。 */
    fun reusable(current: NovelDirectory?, requested: String, online: Boolean): NovelDirectory? =
        current?.takeIf { !online || requested.isBlank() || it.chapters.any { chapter -> chapter.id == requested } }

    /** Prefer a usable local directory for an explicit cached chapter or a disconnected watch.
     * With connectivity, keep ordinary cloud resume and allow short catalogue refreshes. */
    suspend fun directory(
        online: Boolean,
        cached: NovelDirectory?,
        requested: String?,
        requestedReady: Boolean,
        refreshMs: Long = 1800L,
        load: suspend () -> NovelDirectory,
    ): NovelDirectory {
        if (!online) return cached ?: throw InvalidBook("当前离线，本机还没有这本书的目录")
        val usable = cached?.takeIf { requested.isNullOrBlank() || it.chapters.any { ch -> ch.id == requested } }
        if (usable != null && !requested.isNullOrBlank() && requestedReady) return usable
        return try {
            if (usable == null) load() else withTimeoutOrNull(refreshMs) { load() } ?: usable
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            usable ?: throw e
        }
    }

    fun savedIndexes(directory: NovelDirectory, savedIds: Set<String>): List<Int> =
        directory.chapters.indices.filter { directory.chapters[it].id in savedIds }
}
