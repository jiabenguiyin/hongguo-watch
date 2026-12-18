// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.data.NoPlayableRenditionException
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.player.PlayerSleepTimer
import com.hongguo.watch.upstream.CodecLabels
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.StreamInfo as UpstreamStreamInfo
import com.hongguo.watch.upstream.prepareForPlayback
import okhttp3.OkHttpClient

internal class IncompatibleCastSource : Exception()

internal data class CastItem(val media: CastMedia, val quality: Int, val codec: String)

internal fun castQualityCodec(codec: String, activeCodec: String): Boolean =
    !CodecLabels.isByteVc2(codec) &&
        (CodecLabels.isAvc(codec) || CodecLabels.isHevc(codec) && CodecLabels.isHevc(activeCodec))

internal fun castQualityRenditions(renditions: List<Rendition>, activeCodec: String): List<Rendition> =
    renditions.filter { it.quality in 240..1080 && it.url.isNotBlank() && castQualityCodec(it.codec, activeCodec) }

/** 仅持有应用级依赖与本次播放信息，不捕获 Activity、View 或播放器内核。 */
internal class CastQueue(
    private val app: AppContainer,
    episodes: List<Episode>,
    val source: SeriesSource,
    val offlineOnly: Boolean,
    val initial: CastProgress,
    val sleepTimer: PlayerSleepTimer,
    private val http: OkHttpClient,
    private var firstStream: StreamInfo?,
) {
    private val playlist = CastPlaylist(CastSeason(episodes, source))
    val episodes get() = playlist.episodes
    fun sectionAt(index: Int) = playlist.sectionAt(index)

    // Same official explicit +1 season lookup as the on-device player.
    suspend fun resolveFollowing(index: Int): CastSeason? {
        if (offlineOnly || index != episodes.lastIndex) return null
        val current = episodes.getOrNull(index) ?: return null
        val work = app.repository.resolveNextSeason(current.seriesId, current.seriesTitle) ?: return null
        if (playlist.containsSeries(work.series.id)) return null
        return confirmedCastSeason(work, app.repository.detail(work.series.id))
    }

    fun appendFollowing(index: Int, candidate: CastSeason): Boolean =
        !offlineOnly && playlist.appendFollowing(index, candidate)

    suspend fun prepare(index: Int): CastItem {
        val episode = episodes.getOrNull(index) ?: throw IncompatibleCastSource()
        val id = episode.id
        val series = episode.seriesId
        val reuse = firstStream
        firstStream = null
        readyCache(episode)?.let { entry ->
            app.videoCache.resolvePlayFile(series, id)?.let { file ->
                return CastItem(CastMedia.Local(file), CacheQualityLabel.heightOrZero(entry.quality), entry.codec)
            }
        }
        if (offlineOnly) throw IncompatibleCastSource()
        val stream = reuse?.takeIf {
            index == initial.index && !CodecLabels.isByteVc2(it.codec) && !it.isPreview
        } ?: try {
            app.repository.stream(series, id, maxHeight = app.settings.maxQualityNow(), allowAboveCap = false, allowByteVc2 = false)
        } catch (_: NoPlayableRenditionException) {
            throw IncompatibleCastSource()
        }
        return prepareStream(stream)
    }

    private fun readyCache(episode: Episode) = app.videoCache.findReady(episode.seriesId, episode.id)
        ?.takeUnless { CodecLabels.isByteVc2(it.codec) }

    suspend fun qualityOptions(index: Int, activeCodec: String): List<Int> {
        val episode = episodes.getOrNull(index) ?: return emptyList()
        val cached = readyCache(episode)
        val cacheQuality = cached?.takeIf { castQualityCodec(it.codec, activeCodec) }
            ?.let { CacheQualityLabel.heightOrZero(it.quality) }?.takeIf { it > 0 }
        if (offlineOnly) return listOfNotNull(cacheQuality)
        // declared/offered 里也可能有服务器声明了但无法播放的档，不用它来生成选项。
        val renditions = castLadder(episode, 1080)
        return (castQualityRenditions(renditions, activeCodec).map { it.quality } + listOfNotNull(cacheQuality))
            .distinct().sorted()
    }

    suspend fun prepareQuality(index: Int, height: Int, activeCodec: String): CastItem {
        require(height in 240..1080)
        val episode = episodes.getOrNull(index) ?: throw IncompatibleCastSource()
        val entry = readyCache(episode)?.takeIf {
            CacheQualityLabel.heightOrZero(it.quality) == height && castQualityCodec(it.codec, activeCodec)
        }
        if (entry != null) {
            app.videoCache.resolvePlayFile(episode.seriesId, episode.id)?.let { file ->
                return CastItem(CastMedia.Local(file), height, entry.codec)
            }
        }
        if (offlineOnly) throw IncompatibleCastSource()
        val variants = castQualityRenditions(castLadder(episode, height), activeCodec).filter { it.quality == height }
        if (variants.isEmpty()) throw IncompatibleCastSource()
        val stream = app.repository.selectFromLadder(variants, height, allowAboveCap = false).stream
        if (CacheQualityLabel.heightOrZero(stream.quality) != height) throw IncompatibleCastSource()
        return prepareStream(stream)
    }

    private suspend fun castLadder(episode: Episode, height: Int): List<Rendition> = try {
        app.repository.streamSelection(
            episode.seriesId, episode.id, maxHeight = height, allowAboveCap = false, allowByteVc2 = false,
        ).renditions
    } catch (failure: NoPlayableRenditionException) {
        failure.renditions
    }

    private suspend fun prepareStream(stream: StreamInfo): CastItem {
        if (stream.isPreview || CodecLabels.isByteVc2(stream.codec)) throw IncompatibleCastSource()
        val info = UpstreamStreamInfo(stream.url, stream.decryptionKey, stream.quality, stream.isCdnBackup)
        val remote = if (stream.decryptionKey == null && !stream.isCdnBackup) {
            RemoteVideo(http, info, stream.userAgent ?: "HongguoWatch/0.1", stream.referer)
        } else RemoteVideo(http, info)
        return try {
            CastItem(CastMedia.Online(remote.prepareForPlayback()), CacheQualityLabel.heightOrZero(stream.quality), stream.codec)
        } catch (error: Exception) {
            remote.close()
            throw error
        }
    }

    suspend fun save(progress: CastProgress, force: Boolean) {
        val episode = episodes[progress.index]
        val section = checkNotNull(sectionAt(progress.index))
        app.repository.saveProgress(
            seriesId = episode.seriesId, seriesTitle = episode.seriesTitle, cover = episode.cover,
            episodeId = episode.id, episodeNumber = episode.number, positionMs = progress.position,
            durationMs = progress.duration, source = section.season.source,
            episodeCount = section.season.episodes.size, forceCloudSync = force,
        )
    }

    suspend fun mayContinue(elapsed: Long): Boolean {
        if (elapsed > 0) app.timeLock.addUsage(elapsed)
        return !sleepTimer.isTimeExpired() && !app.timeLock.isBlocked()
    }
}
