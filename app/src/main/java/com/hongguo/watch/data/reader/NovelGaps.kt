// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

/**
 * The queue remembers the user's selection, not the most recent catalogue order.
 * Always reconcile against the ready index by ID. A partial response is just one
 * possible reason for a missing chapter.
 */
internal data class MissingChapter(val id: String, val number: Int?, val title: String) {
    val label: String get() = when {
        title.isNotBlank() -> title
        number != null -> "第 ${number} 章"
        else -> "目录已变更，暂未找到本章"
    }
}

internal object NovelGaps {
    private val oldPartial = Regex("""有\s*(\d+)\s*章内容不完整""")
    private val oldSingle = Regex("""第\s*\d+\s*章内容不完整""")

    /** 老体验包只保存了残章数。不能把其余未保存章节都说成网络失败。 */
    fun restoredReason(missing: Int, reason: String, progressChanged: Boolean): String {
        if (missing <= 0) return "已全部缓存"
        if (reason == "当前账号仅返回试读内容，已停止缓存") return "部分章节内容不完整"
        val partial = if (oldSingle.matches(reason)) 1
            else oldPartial.matchEntire(reason)?.groupValues?.get(1)?.toIntOrNull()
        if (progressChanged && (partial != null || reason.startsWith("还缺 ") || reason.startsWith("还有 "))) {
            return "还缺 $missing 章"
        }
        if (partial == null || partial == missing) return reason
        if (partial !in 1 until missing) return "还缺 $missing 章"
        return "还缺 $missing 章 · $partial 章不完整 · ${missing - partial} 章待核对"
    }

    fun list(requested: List<String>, ready: Set<String>, directory: NovelDirectory?): List<MissingChapter> {
        val missing = requested.filterTo(linkedSetOf()) { it !in ready }
        if (missing.isEmpty()) return emptyList()
        return buildList {
            directory?.chapters?.forEachIndexed { index, row ->
                if (missing.remove(row.id)) add(MissingChapter(row.id, index + 1, row.title))
            }
            for (id in missing) add(MissingChapter(id, null, ""))
        }
    }

    fun reason(missing: Int, progress: NovelDownloadProgress?): String {
        if (missing <= 0) return ""
        if (progress == null) return "还有 $missing 章未缓存"
        if (progress.stopReason.isNotBlank()) return progress.stopReason
        val partial = progress.skippedPreviewCount.coerceIn(0, missing)
        val failed = progress.failedCount.coerceIn(0, missing - partial)
        if (partial == missing) return progress.incompleteReason()
        return buildString {
            append("还缺 $missing 章")
            if (partial > 0) append(" · $partial 章不完整")
            if (failed > 0) append(" · $failed 章失败")
            val rest = missing - partial - failed
            if (rest > 0 && (partial > 0 || failed > 0)) append(" · $rest 章待补")
        }
    }
}
