// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.upstream.MediaRangeHttpException
import java.io.InputStream

/** Start refilling before a slow connection can consume the current episode's reserve. */
internal enum class PlaybackBuffer(val minimumMs: Int, val maximumMs: Int, val afterStallMs: Int) {
    DEFAULT(1_500, 8_000, 1_500),
    WATCH(4_000, 8_000, 1_500),
    WATCH_WIFI(6_500, 12_000, 2_000);

    companion object {
        const val START_MS = 1_000
        const val WATCH_TARGET_BYTES = 4 * 1024 * 1024

        fun select(watch: Boolean, local: Boolean, unmeteredWifi: Boolean): PlaybackBuffer = when {
            !watch || local -> DEFAULT
            unmeteredWifi -> WATCH_WIFI
            else -> WATCH
        }
    }
}

/** Only one stream is open. Reads are incremental and never allocate a full range. */
internal class VideoRangeReader(
    private val unmeteredWifi: () -> Boolean,
    private val open: (Long, Int) -> InputStream,
) {
    private var limited = false
    var size = 0
        private set

    fun openAt(position: Long, remaining: Long): InputStream {
        val extend = !limited && remaining > NORMAL && unmeteredWifi()
        size = minOf(remaining, if (extend) EXTENDED else NORMAL).toInt()
        try {
            return open(position, size)
        } catch (e: MediaRangeHttpException) {
            if (!extend || e.statusCode != 416) throw e
            // A server can reject the larger range. Retry once at the original size
            // and exact byte offset. Other HTTP or transport failures propagate.
            limited = true
            size = NORMAL.toInt()
            return open(position, size)
        }
    }

    private companion object {
        const val NORMAL = 512L * 1024
        const val EXTENDED = 1024L * 1024
    }
}
