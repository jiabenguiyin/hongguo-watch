package com.hongguo.watch.data.cache

/**
 * 按设备存储动态计算视频缓存预算（纯逻辑，可单测）。
 *
 * 将缓存及在写文件的实际字节数加回分区空闲量。两档共用系统预留：
 * 2 GiB 以下留 1 GiB，2–4 GiB 留一半，4 GiB 起留 2 GiB。
 * 避免跨过 2 GiB 时预算从约 410 MiB 突然归零。
 */
object VideoCacheBudget {
    const val HEADROOM_MIN_BYTES = 128L * 1024L * 1024L
    const val HEADROOM_LOW_FREE_BYTES = 1L * 1024L * 1024L * 1024L
    const val HEADROOM_HIGH_FREE_BYTES = 2L * 1024L * 1024L * 1024L
    const val USABLE_FRACTION = 0.40
    const val TOTAL_FRACTION = 0.20
    const val FLOOR_BYTES = 256L * 1024L * 1024L
    const val CEILING_BYTES = 8L * 1024L * 1024L * 1024L

    fun compute(freeBytes: Long, totalBytes: Long, usedCacheBytes: Long, storeMore: Boolean = false): Long {
        val free = freeBytes.coerceAtLeast(0L)
        val total = totalBytes.coerceAtLeast(0L)
        val used = usedCacheBytes.coerceAtLeast(0L)
        val available = (free + used.coerceAtMost(Long.MAX_VALUE - free))
            .coerceAtMost(if (total > 0L) total else Long.MAX_VALUE)
        val headroom = (available / 2).coerceIn(HEADROOM_LOW_FREE_BYTES, HEADROOM_HIGH_FREE_BYTES)
        val usable = (available - headroom).coerceAtLeast(0L)
        if (usable <= 0L) return 0L

        val fromUsable = (usable * if (storeMore) 0.75 else USABLE_FRACTION).toLong()
        val fromTotal = if (total > 0L) (total * if (storeMore) 0.35 else TOTAL_FRACTION).toLong() else Long.MAX_VALUE
        val ceiling = if (storeMore) 2 * CEILING_BYTES else CEILING_BYTES
        return minOf(usable, fromTotal, ceiling, maxOf(FLOOR_BYTES, fromUsable))
    }
}
