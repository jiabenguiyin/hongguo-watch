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
    private var slowPath: Path? = null
    private var slowFrom = 0
    private var slowUntil = 0L

    /** 出过首帧不等于后续流畅。同一路径同档及以上暂时恢复完整 AVC 搜索，仍允许 HEVC 兜底。 */
    fun recordStutter(path: Path, codec: String, quality: Int): Boolean {
        if (quality <= 0 || !CodecLabels.isHevc(codec)) return false
        val now = nowMs()
        val alreadySlow = path == slowPath && now < slowUntil
        val oldLimit = slowFrom
        slowPath = path
        slowFrom = if (alreadySlow) minOf(slowFrom, quality) else quality
        slowUntil = now + 120_000L
        return !alreadySlow || quality < oldLimit
    }

    fun recordFrame(path: Path, codec: String, decodedQuality: Int, cap: Int) {
        if (!CodecLabels.isHevc(codec) || decodedQuality !in 1..cap) return
        highestQuality = maxOf(limitFor(path), decodedQuality)
        verifiedPath = path
        lastFrameMs = nowMs()
        failed = false
    }

    fun limitFor(path: Path): Int =
        if (path == verifiedPath && nowMs() - lastFrameMs in 0..600_000L) highestQuality else 0

    fun search(
        path: Path,
        target: Int,
        recovering: Boolean,
        automaticWatch: Boolean = false,
    ): HevcSearch = when {
        recovering || failed -> HevcSearch.FULL
        path == slowPath && target >= slowFrom && nowMs() < slowUntil -> HevcSearch.FULL
        target in 1..limitFor(path) -> HevcSearch.VERIFIED
        // At watch resolutions, allow one short AVC probe when an exact HEVC stream
        // is already available. Only a rendered frame can skip that probe entirely.
        path.kernel == PlayerKernel.IJK && path.soft && target in 1..480 -> HevcSearch.BRIEF
        automaticWatch && path.kernel == PlayerKernel.MEDIA3 && !path.soft &&
            path.mode == WatchDecodePolicy.VideoCodecMode.Default && target in 1..480 -> HevcSearch.BRIEF
        else -> HevcSearch.FULL
    }

    fun clear(afterFailure: Boolean = false) {
        failed = afterFailure
        verifiedPath = null
        highestQuality = 0
        slowPath = null
    }
}
