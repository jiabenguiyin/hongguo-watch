package com.hongguo.watch.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Media3 的一次状态快照只产生一次通知。临时失焦保留会话，但不伪报正在播放。 */
internal fun AudiobookPlaybackState.withPlayerState(
    state: Int,
    playWhenReady: Boolean,
    suppression: Int,
): AudiobookPlaybackState {
    val ready = state == Player.STATE_READY
    val buffering = state == Player.STATE_BUFFERING
    return copy(
        isPlaying = playWhenReady && ready && suppression == Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        isLoading = playWhenReady && buffering,
        waitingForFocus = playWhenReady && ready &&
            suppression == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
    )
}

/** 临时断网沿用当前数据源和读取位置，拒绝响应或格式错误不额外重试。 */
@OptIn(UnstableApi::class)
internal class AudiobookLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(NETWORK_RETRIES) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val base = super.getRetryDelayMsFor(loadErrorInfo)
        return delayFor(loadErrorInfo.exception, loadErrorInfo.errorCount, base)
    }

    companion object {
        private const val NETWORK_RETRIES = 5
        private val backoff = longArrayOf(1_000, 2_000, 4_000, 8_000, 12_000)

        private fun isNetworkDrop(error: IOException): Boolean {
            // OkHttp 在响应头到达前断连时会用普通 IOException 包装 EOFException。
            // 只展开普通包装，不把协议、证书、访问拒绝或主动取消当作短暂断网。
            var cause: Throwable? = error
            repeat(5) {
                when (val current = cause) {
                    is SocketTimeoutException, is SocketException, is UnknownHostException, is EOFException -> return true
                    is IOException -> if (current.javaClass == IOException::class.java) cause = current.cause else return false
                    else -> return false
                }
            }
            return false
        }

        fun openingDelayMs(error: IOException, attempt: Int, elapsedMs: Long): Long? {
            val wait = backoff.getOrNull(attempt - 1) ?: return null
            if (attempt > 4 || elapsedMs + wait > 25_000L || !isNetworkDrop(error)) return null
            return wait
        }

        internal fun delayFor(error: IOException, attempt: Int, defaultDelay: Long): Long {
            if (defaultDelay == C.TIME_UNSET) return C.TIME_UNSET
            if (isNetworkDrop(error)) return backoff.getOrNull(attempt - 1) ?: C.TIME_UNSET
            return if (attempt <= DEFAULT_MIN_LOADABLE_RETRY_COUNT) defaultDelay else C.TIME_UNSET
        }
    }
}
