package com.hongguo.watch.data.cache

import com.hongguo.watch.data.NoPlayableRenditionException
import com.hongguo.watch.data.model.StreamInfo

/** One instance per download batch, used by the serial enqueue loop. */
internal class DownloadStreamSelector(
    private val settingsCap: Int,
    private val confirmAboveCap: suspend (Int) -> Boolean,
    private val selectFromLadder: (NoPlayableRenditionException, Int) -> StreamInfo,
    private val resolve: suspend (episodeId: String, maxHeight: Int) -> StreamInfo,
) {
    data class Pick(val stream: StreamInfo, val usedMax: Int)

    private var allowHigherQuality: Boolean? = null

    suspend fun select(episodeId: String): Pick? {
        return try {
            Pick(resolve(episodeId, settingsCap), settingsCap)
        } catch (error: NoPlayableRenditionException) {
            val fallback = error.renditions
                .asSequence()
                .map { it.quality }
                .filter { it > settingsCap && it <= MAX_FALLBACK_QUALITY }
                .minOrNull()
                ?: throw error
            val allowed = allowHigherQuality ?: confirmAboveCap(fallback).also {
                allowHigherQuality = it
            }
            if (!allowed) return null
            // The rejected selection already carries this episode's complete playable ladder.
            // Reuse it only after consent, at the lowest available higher rung.
            Pick(selectFromLadder(error, fallback), fallback)
        }
    }

    companion object {
        const val MAX_FALLBACK_QUALITY = 1080
    }
}
