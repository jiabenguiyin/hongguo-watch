package com.hongguo.watch.player

import com.hongguo.watch.upstream.CodecLabels
import com.hongguo.watch.upstream.HevcSearch

/** Owned by one player screen. Only an actual HEVC picture can eliminate all extra probes. */
internal class HevcFrameHistory(private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime) {
    data class Path(
        val kernel: PlayerKernel,
        val soft: Boolean,
        val mode: WatchDecodePolicy.VideoCodecMode,
    )

    private var verifiedPath: Path? = null
    private var highestQuality = 0
    private var lastFrameMs = 0L
    private var failed = false

    fun recordFrame(path: Path, codec: String, decodedQuality: Int, cap: Int) {
        if (!CodecLabels.isHevc(codec) || decodedQuality !in 1..cap) return
        highestQuality = maxOf(limitFor(path), decodedQuality)
        verifiedPath = path
        lastFrameMs = nowMs()
        failed = false
    }

    fun limitFor(path: Path): Int =
        if (path == verifiedPath && nowMs() - lastFrameMs in 0..600_000L) highestQuality else 0

    fun search(path: Path, target: Int, recovering: Boolean): HevcSearch = when {
        recovering || failed -> HevcSearch.FULL
        target in 1..limitFor(path) -> HevcSearch.VERIFIED
        // Only the bundled low-resolution software path gets a bounded cold search.
        path.kernel == PlayerKernel.IJK && path.soft && target in 1..480 -> HevcSearch.BRIEF
        else -> HevcSearch.FULL
    }

    fun clear(afterFailure: Boolean = false) {
        failed = afterFailure
        verifiedPath = null
        highestQuality = 0
    }
}
