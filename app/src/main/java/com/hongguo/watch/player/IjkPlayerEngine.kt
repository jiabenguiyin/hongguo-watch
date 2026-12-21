package com.hongguo.watch.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.RemoteVideo
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 轻量 IJK 会话：TextureView 出画、软/硬解开关、速度、seek。
 * 画面用 [VideoAspectHelper] 按 [VideoResizeMode] + 用户缩放变换。
 * 不重写主播放器架构；由 PlayerActivity 在手表路径选用。
 */
class IjkPlayerEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val softDecode: Boolean,
    private val listener: Listener,
    /** 低配手表的软解策略，按清晰度区分解码负担。 */
    private val lightSoftLoad: Boolean = false,
) {
    interface Listener {
        fun onPrepared()
        fun onFirstFrame()
        fun onFramePresented()
        fun onSurfaceChanged()
        fun onBuffering(buffering: Boolean)
        fun onCompletion()
        fun onError(what: Int, extra: Int, message: String?)
        fun onVideoSize(width: Int, height: Int, sarNum: Int, sarDen: Int)
    }

    private var player: IjkMediaPlayer? = null
    private var surface: Surface? = null
    private var surfaceListener: TextureView.SurfaceTextureListener? = null
    private var remote: RemoteVideo? = null
    private val released = AtomicBoolean(false)
    private var firstFrameNotified = false
    @Volatile
    private var buffering = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var sarNum = 1
    private var sarDen = 1
    private var resizeMode: VideoResizeMode = VideoResizeMode.FIT
    private var transform = VideoAspectHelper.Transform()

    fun start(
        stream: StreamInfo,
        remoteVideo: RemoteVideo?,
        positionMs: Long,
        speed: Float,
    ) {
        release()
        released.set(false)
        firstFrameNotified = false
        buffering = false
        videoWidth = 0
        videoHeight = 0
        sarNum = 1
        sarDen = 1
        remote = remoteVideo
        ensureLibs()
        val ijk = IjkMediaPlayer()
        player = ijk
        applyOptions(ijk, softDecode, lightSoftLoad, stream.quality)
        ijk.setOnPreparedListener {
            if (released.get()) return@setOnPreparedListener
            buffering = false
            if (positionMs > 0) ijk.seekTo(positionMs)
            ijk.setSpeed(speed.coerceIn(0.5f, 3.0f))
            // 先 start 再回调：否则 Activity 读 isPlaying 仍为 false，播放键会卡在「播放」态
            ijk.start()
            listener.onPrepared()
        }
        ijk.setOnInfoListener { _, what, _ ->
            when (what) {
                IMediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                    buffering = true
                    listener.onBuffering(true)
                }
                IMediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                    buffering = false
                    listener.onBuffering(false)
                }
                IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                    buffering = false
                    if (!firstFrameNotified) {
                        firstFrameNotified = true
                        listener.onFirstFrame()
                    }
                }
            }
            false
        }
        ijk.setOnCompletionListener {
            buffering = false
            listener.onCompletion()
        }
        ijk.setOnErrorListener { _, what, extra ->
            buffering = false
            listener.onError(what, extra, "ijk error what=$what extra=$extra")
            true
        }
        ijk.setOnVideoSizeChangedListener { _, width, height, num, den ->
            if (width <= 0 || height <= 0) return@setOnVideoSizeChangedListener
            videoWidth = width
            videoHeight = height
            sarNum = if (num > 0) num else 1
            sarDen = if (den > 0) den else 1
            applyAspect()
            listener.onVideoSize(width, height, sarNum, sarDen)
        }
        bindSurface(ijk)
        if (remoteVideo != null) {
            ijk.setDataSource(IjkRemoteDataSource(remoteVideo))
        } else {
            val headers = HashMap<String, String>()
            stream.userAgent?.takeIf { it.isNotBlank() }?.let { headers["User-Agent"] = it }
            stream.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
            ijk.setDataSource(context, Uri.parse(stream.url), headers)
        }
        PlayerDiagLog.i(
            "ijk prepare soft=$softDecode light=$lightSoftLoad " +
                "codec=${stream.codec.ifBlank { "?" }} q=${stream.quality}",
        )
        ijk.prepareAsync()
    }

    fun setAspect(mode: VideoResizeMode, transform: VideoAspectHelper.Transform) {
        resizeMode = mode
        this.transform = transform
        applyAspect()
    }

    fun videoViewport(mode: VideoResizeMode): VideoAspectHelper.Viewport? {
        val width = textureView.width.toFloat()
        val height = textureView.height.toFloat()
        val (scaleX, scaleY) = VideoAspectHelper.scaleFor(
            mode, width, height, videoWidth, videoHeight, sarNum, sarDen,
        ) ?: return null
        return VideoAspectHelper.Viewport(width, height, width * scaleX, height * scaleY)
    }

    /** 旋转 / 布局 / 模式 / 缩放变化后由 Activity 再调。 */
    fun applyAspect() {
        if (released.get()) return
        if (videoWidth <= 0 || videoHeight <= 0) return
        val apply = {
            VideoAspectHelper.applyTransform(
                textureView,
                resizeMode,
                videoWidth,
                videoHeight,
                sarNum,
                sarDen,
                transform,
            )
        }
        if (textureView.width > 0 && textureView.height > 0) {
            apply()
        } else {
            textureView.post(apply)
        }
    }

    /** @deprecated 使用 [applyAspect] */
    fun applyAspectFit() = applyAspect()

    fun play() {
        player?.start()
    }

    fun pause() {
        player?.pause()
    }

    fun isPlaying(): Boolean = player?.isPlaying == true

    fun isBuffering(): Boolean = buffering

    /** 仅异常时读取，避免给每帧引入额外的原生调用。 */
    internal data class FrameStats(val decodedFps: Int, val outputFps: Int, val videoBufferMs: Long, val audioBufferMs: Long)

    internal fun frameStats(): FrameStats? {
        val ijk = player ?: return null
        return runCatching {
            FrameStats(
                ijk.videoDecodeFramesPerSecond.toInt(), ijk.videoOutputFramesPerSecond.toInt(),
                ijk.videoCachedDuration, ijk.audioCachedDuration,
            )
        }.getOrNull()
    }

    fun currentPosition(): Long = player?.currentPosition?.coerceAtLeast(0L) ?: 0L

    fun duration(): Long = player?.duration?.coerceAtLeast(0L) ?: 0L

    fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun setSpeed(speed: Float) {
        player?.setSpeed(speed.coerceIn(0.5f, 3.0f))
    }

    /** 播放器侧增益（配合系统 STREAM 档做 1% 级细调）；左右声道同增益。 */
    fun setVolume(gain: Float) {
        val v = gain.coerceIn(0f, 1f)
        player?.setVolume(v, v)
    }

    fun release() {
        released.set(true)
        buffering = false
        if (surfaceListener != null && textureView.surfaceTextureListener === surfaceListener) {
            textureView.surfaceTextureListener = null
        }
        surfaceListener = null
        // Cancel outstanding HTTP reads before native player teardown waits for the reader.
        remote?.close()
        remote = null
        runCatching { player?.stop() }
        runCatching { player?.reset() }
        runCatching { player?.release() }
        player = null
        surface?.release()
        surface = null
    }

    private fun bindSurface(ijk: IjkMediaPlayer) {
        // 切集时 TextureView 通常已经就绪，也必须将后续的销毁/重建回调交给新引擎。
        val callbacks = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, w: Int, h: Int) {
                if (released.get()) return
                listener.onSurfaceChanged()
                surface?.release()
                surface = Surface(surfaceTexture)
                ijk.setSurface(surface)
                applyAspect()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
                applyAspect()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                listener.onSurfaceChanged()
                player?.setSurface(null)
                this@IjkPlayerEngine.surface?.release()
                this@IjkPlayerEngine.surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (firstFrameNotified && !released.get()) listener.onFramePresented()
            }
        }
        surfaceListener = callbacks
        textureView.surfaceTextureListener = callbacks
        textureView.surfaceTexture?.let {
            callbacks.onSurfaceTextureAvailable(it, textureView.width, textureView.height)
        }
    }

    companion object {
        private val libsLoaded = AtomicBoolean(false)

        fun ensureLibs() {
            if (libsLoaded.get()) return
            synchronized(libsLoaded) {
                if (libsLoaded.get()) return
                IjkMediaPlayer.loadLibrariesOnce(null)
                IjkMediaPlayer.native_setLogLevel(IjkMediaPlayer.IJK_LOG_WARN)
                libsLoaded.set(true)
            }
        }

        /**
         * 仅在脆弱 SoC 软解高清晰度（>540p，例如手动切 720p/1080p）时才静态跳过非参考帧(B帧)；
         * 360p/480p/540p 全帧解码（skip_frame=0），仅靠动态 framedrop 在真落后时丢帧，
         * 避免 25fps 短剧被硬砍成 ~17fps 抽帧。
         */
        internal fun shouldDiscardNonRefFrames(
            softDecode: Boolean,
            lightSoftLoad: Boolean,
            qualityLabel: String,
        ): Boolean {
            if (!softDecode || !lightSoftLoad) return false
            val height = Regex("(\\d{3,4})").find(qualityLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: return false
            return height > 540
        }

        fun applyOptions(
            player: IjkMediaPlayer,
            softDecode: Boolean,
            lightSoftLoad: Boolean = false,
            qualityLabel: String = "",
        ) {
            // 手表路径默认软解：mediacodec=0 → FFmpeg 软解（含标准 HEVC / bytevc1）
            player.setOption(
                IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                "mediacodec",
                if (softDecode) 0L else 1L,
            )
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 0)
            player.setOption(
                IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                "mediacodec-handle-resolution-change",
                0,
            )
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1)
            // 缓冲保持与默认同级（或略大），避免中途缓冲退化；软解减负靠动态丢帧，不靠砍缓冲
            player.setOption(
                IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                "max-buffer-size",
                if (softDecode && lightSoftLoad) 8 * 1024 * 1024 else 6 * 1024 * 1024,
            )
            player.setOption(
                IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                "max_cached_duration",
                if (softDecode && lightSoftLoad) 8_000L else 6_000L,
            )
            // 预读停止条件，非首帧起播条件。5 包时音频常只剩几百毫秒，
            // 网络分段或存储短时没有数据就会停播。保留上面的字节上限，不增加解码帧队列。
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "min-frames", 96)
            val discardNonRef = shouldDiscardNonRefFrames(softDecode, lightSoftLoad, qualityLabel)
            if (discardNonRef) {
                // 软解 720p/1080p：强丢帧 + 跳 B 帧，防久播发热/PPT
                player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 8)
                // skip_frame: 8 = AVDISCARD_NONREF
                player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_frame", 8)
                player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48)
            } else {
                // ≤540p 全帧解码（skip_frame=0），仅在真落后音画时由 framedrop 动态追帧
                player.setOption(
                    IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "framedrop",
                    if (softDecode && lightSoftLoad) 5 else 4,
                )
                player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_frame", 0)
                player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48)
            }
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 100)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_clear", 1)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "fflags", "flush_packets")
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1)
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", 8_000_000L)
            player.setOption(
                IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                "user_agent",
                "HongguoWatch/${BuildConfig.VERSION_NAME}",
            )
        }

        fun isAbiSupported(): Boolean {
            val abis = android.os.Build.SUPPORTED_ABIS
            return abis.any {
                it.equals("armeabi-v7a", true) || it.equals("arm64-v8a", true)
            }
        }
    }
}
