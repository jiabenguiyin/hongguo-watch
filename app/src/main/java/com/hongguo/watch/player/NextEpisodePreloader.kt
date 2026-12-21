// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import com.hongguo.watch.data.StreamSelection
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.CodecLabels
import com.hongguo.watch.upstream.MediaRangeHttpException
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.StreamInfo as RemoteInfo
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * 一个播放器页面只持有下一集的一个内存分段。所有状态变更都在页面主线程发生。
 * 切集不等待预读完成；已有选流结果可以单独接管，未完成的网络请求立即撤销。
 */
internal class NextEpisodePreloader(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val report: (String) -> Unit = {},
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    data class Target(val series: String, val episode: String, val cap: Int, val avcOnly: Boolean)

    class Prepared(val selection: StreamSelection, private var video: RemoteVideo?) : Closeable {
        /** 切集时可能因 CDN 冷却改用镜像。字节只交给完全相同的流，且只交接一次。 */
        fun takeVideo(stream: StreamInfo): RemoteVideo? {
            val original = selection.stream
            if (stream.url != original.url || stream.isCdnBackup != original.isCdnBackup ||
                stream.codec != original.codec || !stream.decryptionKey.contentEquals(original.decryptionKey)
            ) return null
            return video.also { video = null }
        }

        override fun close() {
            video?.close()
            video = null
        }
    }

    private class Entry(val target: Target, val startedAt: Long) {
        var job: Job? = null
        var selection: StreamSelection? = null
        var video: RemoteVideo? = null

        fun fresh(now: Long): Boolean = now - startedAt in 0..180_000L
    }

    private var entry: Entry? = null
    val hasAttempt: Boolean get() = entry != null
    val isLoading: Boolean get() = entry?.job?.isActive == true

    fun start(
        target: Target,
        onWifi: Boolean,
        stillAllowed: () -> Boolean,
        select: suspend () -> StreamSelection,
    ) {
        if (entry?.target == target) return
        clear()
        val current = Entry(target, now())
        entry = current
        current.job = scope.launch {
            var pending: RemoteVideo? = null
            try {
                val completed = withTimeoutOrNull(10_000L) {
                    if (entry !== current || !stillAllowed()) return@withTimeoutOrNull
                    val selected = select()
                    val stream = selected.stream
                    if (entry !== current || !stillAllowed() || stream.isPreview ||
                        CacheQualityLabel.heightOrZero(stream.quality) !in 1..target.cap ||
                        (target.avcOnly && !CodecLabels.isAvc(stream.codec))
                    ) return@withTimeoutOrNull
                    current.selection = selected
                    val info = RemoteInfo(stream.url, stream.decryptionKey, stream.quality, stream.isCdnBackup)
                    val video = if (stream.decryptionKey == null && !stream.isCdnBackup) {
                        RemoteVideo(http, info, stream.userAgent ?: "HongguoWatch/0.1", stream.referer)
                    } else RemoteVideo(http, info)
                    pending = video
                    val bytes = if (onWifi) NextEpisodePolicy.WIFI_BYTES else NextEpisodePolicy.DATA_BYTES
                    withContext(Dispatchers.IO) {
                        suspendCancellableCoroutine { continuation ->
                            continuation.invokeOnCancellation { video.close() }
                            continuation.resumeWith(runCatching { video.stageNext(bytes) })
                        }
                    }
                    if (entry === current && stillAllowed()) {
                        current.video = video
                        pending = null
                        report("next episode ready prefix=${video.cachedBytes(0)}")
                    }
                }
                if (completed == null) report("next episode timeout")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                report("next episode skipped type=${error.javaClass.simpleName}")
                // 直连服务器忽略 Range 时仍能走原播放内核。拒绝或坏流不能污染正片选流。
                if (error !is MediaRangeHttpException || error.statusCode != 200 ||
                    pending?.info?.key != null || pending?.info?.isCdnBackup != false
                ) current.selection = null
            } finally {
                pending?.close()
            }
        }
    }

    /** 先按剧集淘汰，再在播放时复核清晰度和解码限制。 */
    fun retainFor(series: String, episode: String): Boolean {
        val current = entry ?: return false
        if (current.target.series != series || current.target.episode != episode || !current.fresh(now())) {
            clear()
            return false
        }
        return current.video != null
    }

    fun take(target: Target): Prepared? {
        val current = entry ?: return null
        if (current.target != target || !current.fresh(now())) {
            clear()
            return null
        }
        entry = null
        current.job?.cancel()
        val selected = current.selection ?: return null
        return Prepared(selected, current.video)
    }

    /** 弱网反复缓冲时停止抢带宽，但保留本次尝试，避免每次恢复都重下首段。 */
    fun stopLoading() {
        entry?.job?.cancel()
    }

    /** 不让已预取的同档 HEVC 跳过卡顿后的重新选源。保留已选好的 AVC 或更低档。 */
    fun invalidateSlowHevc(quality: Int) {
        val current = entry ?: return
        if (current.target.cap < quality) return
        val selected = current.selection?.stream
        if (selected != null && (!CodecLabels.isHevc(selected.codec) ||
                CacheQualityLabel.heightOrZero(selected.quality) < quality)
        ) return
        clear()
    }

    fun clear() {
        val old = entry ?: return
        entry = null
        old.job?.cancel()
        old.video?.close()
    }
}
