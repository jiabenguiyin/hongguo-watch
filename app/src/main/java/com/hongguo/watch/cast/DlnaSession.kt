// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.field
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.Element

internal data class TvPosition(
    val state: String,
    val positionMs: Long?,
    val durationMs: Long?,
    val stateReceivedAtElapsed: Long? = null,
) {
    val stopped get() = state == "STOPPED" || state == "NO_MEDIA_PRESENT"
    val advancing get() = state == "PLAYING" || state == "TRANSITIONING"
}

internal class TvSourceChanged : IOException("TV changed input")
internal data class TvStopResult(val stopped: Boolean, val positionMs: Long? = null)
internal data class TvVariantResult(val applied: Boolean, val position: TvPosition, val restored: Boolean = false)
internal class TvVariantUnavailable : IOException("TV does not expose a safe current position for quality switching")
internal class TvVariantRecoveryFailed(cause: Throwable? = null) : IOException("Could not restore prior TV source", cause)

/** 命令由投屏服务串行调用。电视通过临时地址读到内容后才认为投屏成功。 */
internal class DlnaSession(
    private val local: Inet4Address,
    private val renderer: Renderer,
    private val transport: DlnaTransport,
    private val elapsedRealtime: (() -> Long)? = null,
) : Closeable {
    @Volatile private var relay: CastRelay? = null
    @Volatile private var relayTitle: String? = null
    @Volatile private var trial: CastRelay? = null
    @Volatile private var trialUri: String? = null
    @Volatile private var lastUri: String? = null
    @Volatile private var closed = false

    private suspend fun command(action: String, vararg args: Pair<String, String>) =
        transport.call(renderer, action, args.toMap())

    /** 取得 media 的所有权，失败和取消都关闭。返回值为电视是否接受了续播位置。 */
    suspend fun start(media: CastMedia, title: String, fromMs: Long): Boolean {
        var fresh: CastRelay? = null
        var playing = false
        try {
            withContext(Dispatchers.IO) {
                synchronized(this@DlnaSession) {
                    check(!closed)
                    relay?.close()
                    fresh = CastRelay(local, renderer.address, media)
                    relay = fresh
                }
            }
            val source = checkNotNull(fresh)
            lastUri = source.url
            openSource(source, title)
            val resumed = if (fromMs < 1_000) true else try {
                seek(fromMs)
                true
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                false
            }
            relayTitle = title
            playing = true
            return resumed
        } finally {
            if (!playing) {
                val failed = fresh
                if (failed == null) media.close() else failed.close()
                if (relay === failed) relay = null
            }
        }
    }

    private suspend fun openSource(source: CastRelay, title: String) {
        val metadata = DlnaProtocol.metadata(source.url, title, source.length)
        try {
            command("SetAVTransportURI", "CurrentURI" to source.url, "CurrentURIMetaData" to metadata)
        } catch (fault: DlnaFault) {
            // 部分旧盒子只接受空的 DIDL 元数据。
            if (fault.code !in listOf(402, 714, 716)) throw fault
            command("SetAVTransportURI", "CurrentURI" to source.url, "CurrentURIMetaData" to "")
        }
        try {
            play()
        } catch (fault: DlnaFault) {
            if (fault.code != 701) throw fault
            delay(400)
            play()
        }
        val opened = withTimeoutOrNull(8_000) { source.firstBytes.await() }
        if (opened == null) throw IOException("TV did not request media")
        val accepted = withTimeoutOrNull(5_000) {
            var state = transportState()
            while (state == "STOPPED" || state == "NO_MEDIA_PRESENT") {
                delay(550)
                state = transportState()
            }
            state == "PLAYING" || state == "TRANSITIONING" || state == "PAUSED_PLAYBACK"
        }
        if (accepted != true) throw IOException("TV cannot play this media")
    }

    /**
     * 当前集更换画质。直到新源有真实读回、进度和播放状态获确认，旧中继始终可用。
     * 失败时仅在能核对仍是本会话资源的前提下恢复，不抢别人的投屏。
     */
    suspend fun replaceVariant(media: CastMedia, title: String): TvVariantResult {
        var fresh: CastRelay? = null
        var adopted = false
        var pendingWrite = false
        try {
            val previous = relay ?: throw TvVariantUnavailable()
            val previousTitle = relayTitle ?: throw TvVariantUnavailable()
            val next = withContext(Dispatchers.IO) {
                synchronized(this@DlnaSession) {
                    check(!closed && relay === previous)
                    CastRelay(local, renderer.address, media).also {
                        fresh = it
                        trial = it
                        trialUri = it.url
                    }
                }
            }
            val raw = readPosition()
            if (raw.field("TrackURI") != previous.url) throw TvVariantUnavailable()
            val original = raw.toPosition(transportState())
            val from = original.positionMs ?: throw TvVariantUnavailable()
            if (original.state != "PLAYING" && original.state != "PAUSED_PLAYBACK" ||
                original.durationMs?.let { it - from < 1500L } == true
            ) throw TvVariantUnavailable()
            pendingWrite = true
            val confirmed = try {
                openSource(next, title)
                resumeVariant(next, original, from)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (failure is TvSourceChanged) throw failure
                var restarted = false
                val restored = try {
                    val now = readPosition()
                    val uri = now.field("TrackURI")
                    if (uri != previous.url && uri != next.url) throw TvVariantRecoveryFailed()
                    val saved = now.toPosition(transportState())
                    // SetURI 被拒且旧片仍正常播时，不再重启一次旧片。
                    if (uri == previous.url && saved.state == original.state &&
                        saved.positionMs?.let { it >= from - 1000 } == true
                    ) saved else {
                        restarted = true
                        openSource(previous, previousTitle)
                        resumeVariant(previous, original, from)
                    }
                } catch (recovery: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (recovery is TvSourceChanged) throw recovery
                    throw TvVariantRecoveryFailed(recovery)
                }
                pendingWrite = false
                return TvVariantResult(false, restored, restarted)
            }
            synchronized(this) {
                check(!closed)
                relay = next
                relayTitle = title
                lastUri = next.url
                trial = null
                trialUri = null
                adopted = true
            }
            // 清理旧源不能影响已经完成的换源。
            runCatching { previous.close() }
            return TvVariantResult(true, confirmed)
        } finally {
            if (!adopted) {
                if (fresh == null) media.close() else fresh?.close()
                synchronized(this) {
                    if (trial === fresh) trial = null
                    // 请求可能已经被接收端执行时，保留两个 URI 供明确的停止或断网清理校验。
                    if (!pendingWrite) trialUri = null
                }
            }
        }
    }

    private suspend fun resumeVariant(source: CastRelay, original: TvPosition, from: Long): TvPosition {
        if (from >= 1000L) seek(from)
        if (original.state == "PAUSED_PLAYBACK") pause()
        val start = from / 1000 * 1000
        return withTimeoutOrNull(4_500L) {
            var verified: TvPosition? = null
            repeat(5) {
                val raw = readPosition()
                if (raw.field("TrackURI") == source.url) {
                    val current = raw.toPosition(transportState())
                    val pos = current.positionMs
                    val tolerance = if (original.state == "PLAYING") 4500L else 1500L
                    if (current.state == original.state && pos != null &&
                        pos >= (start - 1000L).coerceAtLeast(0L) && pos <= start + tolerance
                    ) {
                        verified = current
                        return@withTimeoutOrNull verified
                    }
                }
                delay(250L)
            }
            verified
        } ?: throw IOException("TV did not confirm source position and playback state")
    }

    private suspend fun transportState(): String = command("GetTransportInfo").field("CurrentTransportState")

    private fun Element.toPosition(state: String) = TvPosition(
        state,
        DlnaProtocol.millis(field("RelTime")),
        DlnaProtocol.millis(field("TrackDuration"))?.takeIf { it > 0L },
    )

    private fun ownsUri(uri: String) = uri.isNotBlank() && (uri == lastUri || uri == trialUri)

    suspend fun play() {
        command("Play", "Speed" to "1")
    }

    suspend fun pause() {
        command("Pause")
    }

    suspend fun seek(positionMs: Long) {
        command("Seek", "Unit" to "REL_TIME", "Target" to DlnaProtocol.time(positionMs))
    }

    private suspend fun readPosition(): Element {
        val response = command("GetPositionInfo")
        val track = response.field("TrackURI")
        if (track.isNotBlank() && track != "NOT_IMPLEMENTED" && !ownsUri(track)) throw TvSourceChanged()
        return response
    }

    suspend fun position(): TvPosition {
        val state = command("GetTransportInfo").field("CurrentTransportState")
        val stateReceivedAt = elapsedRealtime?.invoke()
        val result = try {
            readPosition()
        } catch (fault: DlnaFault) {
            if (fault.code !in listOf(401, 501, 602)) throw fault
            null
        }
        return TvPosition(
            state,
            result?.field("RelTime")?.let(DlnaProtocol::millis),
            result?.field("TrackDuration")?.let(DlnaProtocol::millis)?.takeIf { it > 0 },
            stateReceivedAt,
        )
    }

    /** 只停止自己的节目。部分电视会先应答 Stop，再停止已缓冲的音视频。 */
    suspend fun stopIfOurs(): TvStopResult {
        if (lastUri == null && trialUri == null) return TvStopResult(true)
        val current = readPosition()
        val ours = ownsUri(current.field("TrackURI"))
        val position = if (ours) DlnaProtocol.millis(current.field("RelTime")) else null
        if (ours) command("Stop")
        repeat(4) { attempt ->
            if (attempt > 0) delay(120)
            val state = command("GetTransportInfo").field("CurrentTransportState")
            if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") return TvStopResult(true, position)
            if (!ours) return TvStopResult(false)
        }
        return TvStopResult(false, position)
    }

    @Synchronized
    override fun close() {
        closed = true
        trial?.close()
        trial = null
        relay?.close()
        relay = null
    }
}
