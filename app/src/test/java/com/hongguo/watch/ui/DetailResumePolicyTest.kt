package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailResumePolicyTest {
    @Test
    fun continueButtonText_withPercent() {
        val text = DetailResumePolicy.continueButtonText(
            continueLabel = "续播",
            episodeNumber = 12,
            percent = 37,
            progressMeta = { ep, pct -> "第 $ep 集 · $pct%" },
        )
        assertEquals("续播 · 第 12 集 · 37%", text)
    }

    @Test
    fun continueButtonText_episodeOnly() {
        val text = DetailResumePolicy.continueButtonText(
            continueLabel = "续播",
            episodeNumber = 3,
            percent = null,
            progressMeta = { ep, pct -> "第 $ep 集 · $pct%" },
        )
        assertEquals("续播 · 3", text)
    }

    @Test
    fun continueButtonText_noProgress() {
        val text = DetailResumePolicy.continueButtonText(
            continueLabel = "续播",
            episodeNumber = 0,
            percent = null,
            progressMeta = { ep, pct -> "第 $ep 集 · $pct%" },
        )
        assertEquals("续播", text)
    }
}
