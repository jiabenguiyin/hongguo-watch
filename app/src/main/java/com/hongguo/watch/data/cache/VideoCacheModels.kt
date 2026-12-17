package com.hongguo.watch.data.cache

/**
 * 本地短剧集缓存条目（解密后的可播文件）。
 * [listReady] 供 T-57 离线列表复用；本 PR 仅展示用量与清空。
 */
data class VideoCacheEntry(
    val seriesId: String,
    val episodeId: String,
    val seriesTitle: String,
    val episodeNumber: Int,
    val quality: String,
    val codec: String,
    val fileName: String,
    val sizeBytes: Long,
    val lastAccessMs: Long,
    val ready: Boolean,
    val cover: String = "",
) {
    val id: String get() = cacheId(seriesId, episodeId)

    companion object {
        fun cacheId(seriesId: String, episodeId: String): String =
            "${seriesId.trim()}::${episodeId.trim()}"
    }
}

/** 发起缓存所需的剧集元数据（不含流地址）。 */
data class VideoCacheRequest(
    val seriesId: String,
    val episodeId: String,
    val seriesTitle: String,
    val episodeNumber: Int,
    val cover: String = "",
)

enum class VideoCachePriority {
    /** 详情页用户发起的下载（单集 / 多选 / 全季） */
    CURRENT,
    /** 保留旧枚举兼容；下一集预加载仅使用内存，不进入离线下载队列。 */
    NEXT,
}

/** 离线列表头 / 设置页空间摘要。 */
data class VideoCacheSpaceSummary(
    val usedBytes: Long,
    val budgetBytes: Long,
    val freeBytes: Long,
    val entryCount: Int,
) {
    val usedLabel: String get() = VideoCacheManager.formatBytes(usedBytes)
    val budgetLabel: String get() = VideoCacheManager.formatBytes(budgetBytes)
    val freeLabel: String get() = VideoCacheManager.formatBytes(freeBytes.coerceAtLeast(0L))
    /** 0–100，相对预算占用。 */
    val usedPercentOfBudget: Int =
        if (budgetBytes <= 0L) 0
        else ((usedBytes * 100L) / budgetBytes).toInt().coerceIn(0, 100)
}

/** 离线缓存按剧分组。 */
data class VideoCacheSeriesGroup(
    val seriesId: String,
    val seriesTitle: String,
    val episodeCount: Int,
    val totalBytes: Long,
    val episodes: List<VideoCacheEntry>,
    val cover: String = "",
) {
    val sizeLabel: String get() = VideoCacheManager.formatBytes(totalBytes)
}
