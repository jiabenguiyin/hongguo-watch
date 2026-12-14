package com.hongguo.watch.ui

import com.hongguo.watch.data.model.Episode

/**
 * 详情页续播目标和进度文案。
 */
object DetailResumePolicy {
    /** 以当前目录内的分集 ID 为准。旧历史可能存着上游偏移后的集号。 */
    fun resumeEpisode(episodes: List<Episode>, id: String?, number: Int): Episode? {
        if (!id.isNullOrBlank()) episodes.firstOrNull { it.id == id }?.let { return it }
        return if (number > 0) episodes.firstOrNull { it.number == number } else null
    }

    fun continueButtonText(
        continueLabel: String,
        episodeNumber: Int,
        percent: Int?,
        progressMeta: (episode: Int, percent: Int) -> String,
    ): String {
        val ep = episodeNumber.coerceAtLeast(0)
        val pct = percent?.coerceIn(0, 100)
        return if (ep > 0 && pct != null) {
            "$continueLabel · ${progressMeta(ep, pct)}"
        } else if (ep > 0) {
            "$continueLabel · $ep"
        } else {
            continueLabel
        }
    }
}
