// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.RelatedWork
import com.hongguo.watch.data.model.SeriesDetail
import com.hongguo.watch.data.model.SeriesSource

internal data class CastSeason(val episodes: List<Episode>, val source: SeriesSource)
internal data class CastSeasonSection(val startIndex: Int, val season: CastSeason) {
    val lastIndex get() = startIndex + season.episodes.lastIndex
    fun localIndex(index: Int) = index - startIndex
}

/** Stable absolute indexes for the TV; a separate view/count/history for every work. */
internal class CastPlaylist(initial: CastSeason) {
    private val sections = mutableListOf(CastSeasonSection(0, initial))
    var episodes: List<Episode> = initial.episodes.toList()
        private set

    fun sectionAt(index: Int): CastSeasonSection? =
        sections.lastOrNull { index in it.startIndex..it.lastIndex }

    fun containsSeries(id: String) = sections.any { it.season.episodes.firstOrNull()?.seriesId == id }

    fun appendFollowing(tailIndex: Int, next: CastSeason): Boolean {
        if (tailIndex < 0 || tailIndex != episodes.lastIndex || !validCastSeason(next)) return false
        if (containsSeries(next.episodes.first().seriesId)) return false
        sections += CastSeasonSection(episodes.size, next)
        episodes = episodes + next.episodes
        return true
    }
}

private fun validCastSeason(season: CastSeason): Boolean {
    val key = season.episodes.firstOrNull()?.seriesId?.takeIf(String::isNotBlank) ?: return false
    return season.episodes.all { it.seriesId == key && it.id.isNotBlank() } &&
        season.episodes.map { it.id }.toSet().size == season.episodes.size
}

/** The caller gets the work only from ContentRepository.resolveNextSeason (official same IP).
 *  Never substitute a related/result-list item, a redirect, or an empty/unreleased series. */
internal fun confirmedCastSeason(work: RelatedWork, detail: SeriesDetail): CastSeason? {
    if (work.upcoming || work.seasonIndex <= 0 || detail.series.id != work.series.id) return null
    return CastSeason(detail.episodes.map { item ->
        if (item.seriesId.isNotBlank() && item.seriesId != detail.series.id) return null
        item.copy(
            seriesId = detail.series.id,
            seriesTitle = detail.series.title,
            cover = item.cover.ifBlank { detail.series.cover },
        )
    }, detail.series.source).takeIf(::validCastSeason)
}
