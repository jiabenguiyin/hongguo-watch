// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.data.RelatedWorks
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.RelatedWork
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastPlaylistTest {
    private fun ep(series: String, id: String, number: Int) =
        Episode(id, number, seriesId = series, seriesTitle = series)
    private fun row(id: String, season: Int, upcoming: Boolean = false) =
        RelatedWork(Series(id = id, title = id), seasonIndex = season, upcoming = upcoming)

    @Test fun canonicalFollowingStaysInExistingOrderAndReportsSeasonLocalProgressIdentity() {
        val a = CastSeason(listOf(ep("a", "a1", 4), ep("a", "a2", 5)), SeriesSource.APP)
        val rows = listOf(row("a", 1), row("c", 3), row("b", 2))
        val canonical = requireNotNull(RelatedWorks.nextSeasonFromSameIp("a", rows))
        val detail = SeriesDetail(canonical.series, listOf(ep("b", "b-first", 5), ep("b", "b-second", 8)))
        val b = requireNotNull(confirmedCastSeason(canonical, detail))
        val playlist = CastPlaylist(a)
        assertFalse(playlist.appendFollowing(0, b))
        assertTrue(playlist.appendFollowing(1, b))
        assertEquals(listOf("a1", "a2", "b-first", "b-second"), playlist.episodes.map(Episode::id))
        assertEquals(listOf(4, 5), playlist.sectionAt(1)!!.season.episodes.map(Episode::number))
        val next = playlist.sectionAt(2)!!
        assertEquals(2, next.startIndex)
        assertEquals(0, next.localIndex(2))
        assertEquals(listOf(5, 8), next.season.episodes.map(Episode::number))
        assertEquals(2, next.season.episodes.size)
        assertFalse(playlist.appendFollowing(3, a))
        assertFalse(playlist.appendFollowing(3, b))
    }

    @Test fun missingDubiousUnreleasedOrRedirectedFollowingDoesNotAddAnything() {
        val a = row("a", 1)
        assertNull(RelatedWorks.nextSeasonFromSameIp("a", listOf(a, row("c", 3))))
        assertNull(RelatedWorks.nextSeasonFromSameIp("a", listOf(a, row("b", 2), row("c", 2))))
        assertNull(RelatedWorks.nextSeasonFromSameIp("a", listOf(a, row("b", 2, upcoming = true))))
        val b = row("b", 2)
        assertNull(confirmedCastSeason(b, SeriesDetail(row("c", 3).series, listOf(ep("c", "1", 1)))))
        assertNull(confirmedCastSeason(b, SeriesDetail(b.series, emptyList())))
        assertNull(confirmedCastSeason(b, SeriesDetail(b.series, listOf(ep("a", "1", 1)))))
        assertEquals(CastCompletion.END, afterCastEpisode(false, false, false, false))
        assertEquals(CastCompletion.END, afterCastEpisode(true, true, false, false))
    }
}
