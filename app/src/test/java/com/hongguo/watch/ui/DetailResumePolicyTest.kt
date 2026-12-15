package com.hongguo.watch.ui

import com.hongguo.watch.data.model.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailResumePolicyTest {
    @Test
    fun oldOffsetHistoryFollowsTheVideoIdAndCorrectPage() {
        val catalog = (1..110).map { n ->
            Episode(id = "ep$n", number = n, seriesId = "710001", seriesTitle = "测试")
        }
        val pages = EpisodeExpandPolicy.pages(catalog)
        val resumed = DetailResumePolicy.resumeEpisode(catalog, "ep51", 161)
        assertEquals(51, resumed?.number)
        assertEquals(1, EpisodeExpandPolicy.pageIndexForEpisode(resumed!!.number, pages))
        assertEquals(1, DetailResumePolicy.resumeEpisode(catalog, "ep1", 51)?.number)
        assertEquals(50, DetailResumePolicy.resumeEpisode(catalog, "", 50)?.number)
        assertNull(DetailResumePolicy.resumeEpisode(catalog, "missing", 161))
        assertNull(DetailResumePolicy.resumeEpisode(catalog, null, 0))
    }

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
