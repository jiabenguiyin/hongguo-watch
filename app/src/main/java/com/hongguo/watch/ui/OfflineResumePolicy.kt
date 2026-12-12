package com.hongguo.watch.ui

import com.hongguo.watch.data.cache.VideoCacheEntry
import com.hongguo.watch.data.db.WatchHistoryEntity

/**
 * 离线缓存按剧续播目标解析：
 * - 优先命中本地观看历史对应的已缓存分集，并带出断点续播位置；
 * - 若上一集已看到 95% 以上，自动顺延到下一集已缓存分集从头播；
 * - 若历史所在分集未缓存，顺延到最近一集已缓存的后续分集（或首集）。
 */
data class OfflineResumeTarget(
    val entry: VideoCacheEntry,
    val startPositionMs: Long,
    val fromHistory: Boolean,
    val progressPercent: Int?,
)

object OfflineResumePolicy {
    fun resolveResumeTarget(
        episodes: List<VideoCacheEntry>,
        history: WatchHistoryEntity?,
        resumePositionMs: Long,
    ): OfflineResumeTarget? {
        if (episodes.isEmpty()) return null
        val sorted = episodes.sortedBy { it.episodeNumber }
        if (history == null) {
            return OfflineResumeTarget(
                entry = sorted.first(),
                startPositionMs = 0L,
                fromHistory = false,
                progressPercent = null,
            )
        }
        val finished = isEffectivelyFinished(history)
        val exactIndex = sorted.indexOfFirst { matchesHistory(it, history) }
        if (exactIndex >= 0) {
            if (finished) {
                val next = sorted.getOrNull(exactIndex + 1)
                if (next != null) {
                    return OfflineResumeTarget(
                        entry = next,
                        startPositionMs = 0L,
                        fromHistory = true,
                        progressPercent = null,
                    )
                }
                return OfflineResumeTarget(
                    entry = sorted[exactIndex],
                    startPositionMs = 0L,
                    fromHistory = true,
                    progressPercent = null,
                )
            }
            val pos = resumePositionMs.coerceAtLeast(0L)
            return OfflineResumeTarget(
                entry = sorted[exactIndex],
                startPositionMs = pos,
                fromHistory = true,
                progressPercent = progressPercent(pos, history.durationMs),
            )
        }
        val minEpisode = if (finished) history.episodeNumber + 1 else history.episodeNumber
        val fallback = sorted.firstOrNull { it.episodeNumber >= minEpisode } ?: sorted.first()
        return OfflineResumeTarget(
            entry = fallback,
            startPositionMs = 0L,
            fromHistory = false,
            progressPercent = null,
        )
    }

    /** 点播某集离线缓存时，若正好是上次停下的那一集则带回断点进度。 */
    fun episodeStartPositionMs(
        entry: VideoCacheEntry,
        history: WatchHistoryEntity?,
        resumePositionMs: Long,
    ): Long {
        if (history == null) return 0L
        if (!matchesHistory(entry, history)) return 0L
        if (isEffectivelyFinished(history)) return 0L
        return resumePositionMs.coerceAtLeast(0L)
    }

    private fun matchesHistory(entry: VideoCacheEntry, history: WatchHistoryEntity): Boolean {
        if (history.episodeId.isNotBlank() && entry.episodeId == history.episodeId) return true
        return history.episodeNumber > 0 && entry.episodeNumber == history.episodeNumber
    }

    private fun isEffectivelyFinished(history: WatchHistoryEntity): Boolean {
        val duration = history.durationMs
        val pos = history.positionMs.coerceAtLeast(0L)
        return duration > 5_000L && pos >= (duration * 0.95).toLong()
    }

    private fun progressPercent(positionMs: Long, durationMs: Long): Int? {
        if (durationMs <= 0L || positionMs <= 0L) return null
        val pct = ((positionMs * 100L) / durationMs).toInt().coerceIn(0, 99)
        return pct.takeIf { it > 0 }
    }
}
