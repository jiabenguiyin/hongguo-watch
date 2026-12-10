package com.hongguo.watch.player

import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.StreamFailover

/** In-memory choices for series played with the current playback settings. */
internal class PlaybackQualityConsent {
    private val choices = mutableMapOf<String, Boolean>()

    @Synchronized
    fun choice(seriesId: String): Boolean? = choices[seriesId]

    @Synchronized
    fun remember(seriesId: String, allow: Boolean) {
        choices[seriesId] = allow
    }

    @Synchronized
    fun clear() {
        choices.clear()
    }

    companion object {
        const val MAX_FALLBACK_QUALITY = 1080

        fun lowestFallback(
            renditions: List<Rendition>,
            cap: Int,
            avcOnly: Boolean,
            excluded: Set<String>,
        ): Int? = renditions.asSequence()
            .filter {
                it.quality > cap && it.quality <= MAX_FALLBACK_QUALITY &&
                    it.url.isNotBlank() && (!avcOnly || it.isAvc) &&
                    StreamFailover.key(it) !in excluded
            }
            .minOfOrNull { it.quality }
    }
}
