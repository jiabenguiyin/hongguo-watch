package com.hongguo.watch.data

import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.ui.EpisodeExpandPolicy
import com.hongguo.watch.ui.DetailResumePolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeNumberingTest {
    private val seriesId = "710001"
    private fun vid(n: Int) = (810000 + n).toString()

    private fun numberedDirectory(
        numbers: List<Int>, declared: Int, edit: (Int, JSONObject) -> Unit = { _, _ -> },
    ): List<Episode> {
        val rows = JSONArray()
        numbers.forEachIndexed { i, n ->
            val row = JSONObject().put("item_id", vid(n)).put("title", "正片 第 $n 集 · 测试").put("order", n)
            edit(i, row)
            rows.put(row)
        }
        val root = JSONObject().put("data", JSONObject().put("item_data_list", rows))
        return BookapiDirectoryDetailParser.parseEpisodes(root, seriesId, "测试", "", declared)
    }

    @Test
    fun shiftedDirectoryMissingOneInteriorRowPreservesTheHoleAndPlaybackIds() {
        val numbers = (216..430).filterNot { it == 217 }
        val episodes = numberedDirectory(numbers.reversed(), 215)
        assertEquals(listOf(1, 3, 4), episodes.take(3).map { it.number })
        assertEquals(215, episodes.last().number)
        assertEquals("正片 第 3 集 · 测试", episodes[1].title)
        assertEquals(numbers.map(::vid), EpisodeExpandPolicy.pages(episodes).flatMap { it.ids })
        assertEquals(3, DetailResumePolicy.resumeEpisode(episodes, vid(218), 218)?.number)
        assertEquals(null, DetailResumePolicy.resumeEpisode(episodes, null, 2))
        val meta = BookapiDirectoryDetailParser.Meta("测试", "", "", 215, 0, "", "")
        val detail = BookapiDirectoryDetailParser.toSeriesDetail(seriesId, meta, episodes)
        assertTrue(detail.partialEpisodeList)
        assertEquals(215, detail.series.episodeCount)
        assertEquals(214, detail.episodes.size)
    }

    @Test
    fun incompleteDirectoriesRequireBothEndpointsAndUnambiguousTitles() {
        val rows = listOf(6, 7, 9, 10)
        assertEquals(listOf(1, 2, 4, 5), numberedDirectory(rows, 5).map { it.number })
        assertEquals(6, numberedDirectory(rows, 0).first().number)
        assertEquals(6, numberedDirectory(rows, 6).first().number)
        assertEquals(7, numberedDirectory(listOf(7, 8, 9, 10), 5).first().number)
        assertEquals(6, numberedDirectory(listOf(6, 7, 8, 9), 5).first().number)
        assertEquals(6, numberedDirectory(listOf(6, 7, 7, 10), 5).first().number)
        assertEquals(6, numberedDirectory(listOf(6, 9, 10), 5).first().number)
        assertEquals(6, numberedDirectory(rows, 5) { i, row -> if (i == 1) row.remove("title") }.first().number)
        assertEquals(6, numberedDirectory(rows, 5) { i, row -> if (i == 1) row.put("item_id", vid(6)) }.first().number)
        assertEquals(6, numberedDirectory(rows, 5) { i, row ->
            if (i == 1) row.put("title", "第7集 第8集")
        }.first().number)
        assertTrue(numberedDirectory(rows, 5) { i, row -> if (i == 1) row.put("series_id", "888888") }.isEmpty())
        assertEquals(6, numberedDirectory((6..10).toList(), 5) { i, row ->
            if (i == 1) row.remove("item_id")
        }.first().number)
    }

    private fun directory(count: Int, declared: Int, offset: Int): List<Episode> {
        val rows = JSONArray()
        for (n in 1..count) {
            rows.put(JSONObject().put("item_id", vid(n)).put("title", "第${n + offset}集"))
        }
        val root = JSONObject().put("data", JSONObject().put("item_data_list", rows))
        return BookapiDirectoryDetailParser.parseEpisodes(root, seriesId, "测试", "", declared)
    }

    @Test
    fun directoryFiftyEpisodesKeepsSameIdsWhenUpstreamAlternatesItsNumbering() {
        val correct = directory(50, 50, 0)
        val shifted = directory(50, 50, 50)
        assertEquals(correct, shifted)
        assertEquals((1..50).map(::vid), shifted.map { it.id })
        val page = EpisodeExpandPolicy.pages(shifted).single()
        assertEquals(1..50, page.labelRange)
        assertEquals("第1集", page.episodes.first().title)
        assertEquals("第50集", page.episodes.last().title)
        assertEquals(correct, directory(50, 50, 0))
    }

    @Test
    fun hundredAndTenEpisodesKeepAllDownloadTargets() {
        val result = directory(110, 110, 110)
        val pages = EpisodeExpandPolicy.pages(result)
        assertEquals(listOf(1..50, 51..100, 101..110), pages.map { it.labelRange })
        assertEquals((1..110).map(::vid), pages.flatMap { it.ids })
        assertEquals((51..100).map(::vid), pages[1].ids)
    }

    @Test
    fun videoDetailAndKeyedFallbackUseTheSameRuleEvenWithUnsortedInput() {
        val rows = JSONArray()
        for (n in 50 downTo 1) {
            rows.put(JSONObject().put("vid", vid(n)).put("vid_index", 50 + n)
                .put("title", "第 ${50 + n} 集 · 标题"))
        }
        val body = JSONObject().put("video_data", JSONObject().put("series_id", seriesId)
            .put("episode_cnt", 50).put("video_list", rows))
        val single = VideoDetailParser.parseSingle(JSONObject().put("code", 0).put("data", body), seriesId)
        val keyed = VideoDetailParser.parseKeyed(
            JSONObject().put("code", 0).put("data", JSONObject().put(seriesId, body)), seriesId,
        )
        assertEquals(single.episodes, keyed.episodes)
        assertEquals((1..50).map(::vid), single.episodes.map { it.id })
        assertEquals((1..50).toList(), single.episodes.map { it.number })
        assertEquals("第 50 集 · 标题", single.episodes.last().title)
    }

    @Test
    fun unknownTotalMissingPrefixAndDifferentSeasonNumbersKeepTheirLabels() {
        assertEquals(51, directory(50, 100, 50).first().number)
        assertEquals(51, directory(50, 0, 50).first().number)
        assertEquals(143, directory(142, 154, 142).first().number)
        assertEquals(51, directory(49, 50, 50).first().number)
        assertEquals(11, directory(50, 50, 10).first().number)
        assertEquals(1, directory(100, 100, 0).first().number)
    }

    @Test
    fun gapsDuplicateIdsMismatchedSeriesAndConflictingTitlesAreNeverRenumbered() {
        val raw = directory(50, 0, 50)
        val variants = listOf(
            raw.last().copy(number = 101),
            raw.last().copy(id = raw.first().id),
            raw.last().copy(seriesId = "710002"),
            raw.last().copy(title = "第33集"),
        )
        for (last in variants) {
            val items = raw.dropLast(1) + last
            assertSame(items, normalizeCompleteEpisodeNumbers(items, 50, 50))
        }
        assertSame(raw, normalizeCompleteEpisodeNumbers(raw, 50, 51))
        assertSame(raw, normalizeCompleteEpisodeNumbers(raw, 0, 50))
    }
}
