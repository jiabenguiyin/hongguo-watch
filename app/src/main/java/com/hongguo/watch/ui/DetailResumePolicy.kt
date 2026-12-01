package com.hongguo.watch.ui

/**
 * 详情页续播芯片文案：集号 + 可选系列进度百分比。
 */
object DetailResumePolicy {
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
