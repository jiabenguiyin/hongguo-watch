package com.hongguo.watch.player

import android.os.Handler
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.hongguo.watch.upstream.ByteVc2Policy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.Locale

internal val deviceByteVc2Policy: ByteVc2Policy by lazy {
    when {
        !ByteVc2Native.isSupported() -> ByteVc2Policy.DISABLED
        !Process.is64Bit() -> ByteVc2Policy.ARM32
        ByteVc2Native.isTranslated() -> ByteVc2Policy.TRANSLATED_ARM64
        else -> ByteVc2Policy.ARM64
    }
}

internal const val BYTE_VC2_MIME_TYPE = "video/x-bytevc2"

/**
 * Media3 renderer for the verified low-resolution ByteVC2 path.
 *
 * Media3 continues to own the playback clock, audio synchronization, surface, and frame dropping.
 * The decoder worker only prepares timestamped YUV frames; the render callback presents them at
 * the timestamps selected by DecoderVideoRenderer.
 */
@UnstableApi
internal class ByteVc2VideoRenderer(
    allowedVideoJoiningTimeMs: Long,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
) : DecoderVideoRenderer(
    allowedVideoJoiningTimeMs,
    eventHandler,
    eventListener,
    MAX_DROPPED_FRAMES_TO_NOTIFY,
) {
    // Media3 serializes drawing and disabling on the playback thread.
    private var surfaceConverter = 0L
    private var fpsWindowStartMs = 0L
    private var fpsWindowPresentedFrames = 0
    private var fpsWindowSkippedFrames = 0
    private var lastReportedDroppedFrames = 0
    private var lastOutputWidth = 0
    private var lastOutputHeight = 0

    override fun getName(): String = "ByteVC2SoftwareRenderer"

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        super.render(positionUs, elapsedRealtimeUs)
        if (getState() == Renderer.STATE_STARTED) logFpsWindowIfDue()
    }

    override fun supportsFormat(format: Format): Int {
        if (format.sampleMimeType != BYTE_VC2_MIME_TYPE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        val policy = deviceByteVc2Policy
        PlayerDiagLog.i(
            "ByteVC2 renderer format=${format.width}x${format.height} " +
                "native=$policy config=${format.initializationData.singleOrNull()?.size ?: 0}",
        )
        if (!policy.supportsSize(format.width, format.height)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        return RendererCapabilities.create(C.FORMAT_HANDLED)
    }

    override fun supportsMixedMimeTypeAdaptation(): Int = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
        if (cryptoConfig != null) {
            throw DecoderException("Encrypted ByteVC2 is not supported")
        }
        val configSize = format.initializationData.singleOrNull()?.size ?: 0
        PlayerDiagLog.i("ByteVC2 decoder create ${format.width}x${format.height} config=$configSize")
        // Librempeg's mov demuxer does not pass the proprietary `bv2C` box as extradata;
        // `cbs_bvc2_split_fragment` expects 4-byte length-prefixed NALUs and reads parameter sets
        // in-band from keyframes.
        return ByteVc2AsyncDecoder(extraData = null, format = format, threads = DECODER_THREADS)
    }

    override fun renderOutputBufferToSurface(
        outputBuffer: VideoDecoderOutputBuffer,
        surface: Surface,
    ) {
        try {
            if (!surface.isValid) {
                return
            }
            val planes = outputBuffer.yuvPlanes
            val strides = outputBuffer.yuvStrides
            check(planes != null && planes.size >= 3 && strides != null && strides.size >= 2) {
                "ByteVC2 decoder returned no YUV frame"
            }
            if (surfaceConverter == 0L) surfaceConverter = ByteVc2Native.createSurfaceConverter()
            check(
                surfaceConverter != 0L && ByteVc2Native.renderYuvToSurface(
                    surfaceConverter,
                    surface,
                    planes[0],
                    planes[1],
                    planes[2],
                    strides[0],
                    strides[1],
                    outputBuffer.width,
                    outputBuffer.height,
                    outputBuffer.colorspace,
                ),
            ) {
                "Unable to render ByteVC2 frame to the playback surface"
            }
            recordPresentedFrame(outputBuffer)
        } catch (error: Throwable) {
            if (!surface.isValid) {
                PlayerDiagLog.w("ByteVC2 skipped frame on released surface")
                return
            }
            throw DecoderException("ByteVC2 surface rendering failed", error)
        } finally {
            outputBuffer.release()
        }
    }

    override fun onDisabled() {
        try {
            super.onDisabled()
        } finally {
            if (surfaceConverter != 0L) {
                ByteVc2Native.releaseSurfaceConverter(surfaceConverter)
                surfaceConverter = 0L
            }
            fpsWindowStartMs = 0L
            fpsWindowPresentedFrames = 0
            fpsWindowSkippedFrames = 0
        }
    }

    override fun setDecoderOutputMode(outputMode: Int) = Unit

    private fun recordPresentedFrame(outputBuffer: VideoDecoderOutputBuffer) {
        val nowMs = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = nowMs
            lastReportedDroppedFrames = decoderCounters.droppedBufferCount
        }
        lastOutputWidth = outputBuffer.width
        lastOutputHeight = outputBuffer.height
        fpsWindowPresentedFrames++
        fpsWindowSkippedFrames += outputBuffer.skippedOutputBufferCount
        logFpsWindowIfDue(nowMs)
    }

    private fun logFpsWindowIfDue(nowMs: Long = SystemClock.elapsedRealtime()) {
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = nowMs
            lastReportedDroppedFrames = decoderCounters.droppedBufferCount
            return
        }
        val elapsedMs = nowMs - fpsWindowStartMs
        if (elapsedMs < FPS_LOG_INTERVAL_MS) return

        val dropped = (decoderCounters.droppedBufferCount - lastReportedDroppedFrames).coerceAtLeast(0)
        val fps = fpsWindowPresentedFrames * 1_000.0 / elapsedMs
        PlayerDiagLog.i(
            "ByteVC2 rendered fps=${String.format(Locale.US, "%.1f", fps)} " +
                "frames=$fpsWindowPresentedFrames skipped=$fpsWindowSkippedFrames " +
                "dropped=$dropped size=${lastOutputWidth}x$lastOutputHeight",
        )
        fpsWindowStartMs = nowMs
        fpsWindowPresentedFrames = 0
        fpsWindowSkippedFrames = 0
        lastReportedDroppedFrames = decoderCounters.droppedBufferCount
    }

    companion object {
        private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
        private const val DECODER_THREADS = 2
        private const val FPS_LOG_INTERVAL_MS = 5_000L
    }
}

@UnstableApi
internal class ByteVc2AsyncDecoder(
    extraData: ByteArray?,
    private val format: Format,
    private val threads: Int,
) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private val alive = AtomicInteger(1)
    private val generation = AtomicInteger(0)
    private val pendingInputs = ArrayBlockingQueue<Bvc2InputBuffer>(INPUT_BUFFER_COUNT)
    private val availableInputs = ArrayBlockingQueue<Bvc2InputBuffer>(INPUT_BUFFER_COUNT)
    private val pendingOutputs =
        ArrayBlockingQueue<VideoDecoderOutputBuffer>(OUTPUT_BUFFER_COUNT)
    private val availableOutputs =
        ArrayBlockingQueue<VideoDecoderOutputBuffer>(OUTPUT_BUFFER_COUNT)
    private val decodeOnlyTimesUs = ConcurrentHashMap.newKeySet<Long>()
    private val extraDataCopy = extraData?.copyOf()
    @Volatile private var outputStartTimeUs = C.TIME_UNSET
    @Volatile private var decoderError: DecoderException? = null
    @Volatile private var outputMode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV
    private val worker = Thread(::runDecoder, "bytevc2-decoder").apply {
        isDaemon = true
        start()
    }

    init {
        repeat(INPUT_BUFFER_COUNT) {
            availableInputs.add(Bvc2InputBuffer())
        }
        repeat(OUTPUT_BUFFER_COUNT) {
            availableOutputs.add(
                VideoDecoderOutputBuffer { output ->
                    output.clear()
                    if (alive.get() != 0) {
                        availableOutputs.offer(output)
                    }
                },
            )
        }
    }

    override fun getName(): String = "librempeg-bytevc2"

    override fun setOutputStartTimeUs(timeUs: Long) {
        outputStartTimeUs = timeUs
    }

    override fun dequeueInputBuffer(): DecoderInputBuffer? {
        decoderError?.let { throw it }
        if (alive.get() == 0) return null
        return availableInputs.poll()
    }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {
        decoderError?.let { throw it }
        val input = inputBuffer as? Bvc2InputBuffer
            ?: throw DecoderException("Unexpected ByteVC2 input buffer")
        input.inputGeneration = generation.get()
        if (!pendingInputs.offer(input)) {
            recycleInput(input)
            throw DecoderException("ByteVC2 input queue is full")
        }
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? {
        decoderError?.let { throw it }
        while (true) {
            val output = pendingOutputs.poll() ?: return null
            if (output.decoderPrivate == generation.get()) return output
            recycleOutput(output)
        }
    }

    override fun flush() {
        if (alive.get() == 0) return
        generation.incrementAndGet()
        decodeOnlyTimesUs.clear()
        decoderError = null
        outputStartTimeUs = C.TIME_UNSET
        while (true) recycleInput(pendingInputs.poll() ?: break)
        while (true) recycleOutput(pendingOutputs.poll() ?: break)
    }

    override fun release() {
        alive.set(0)
        runCatching { worker.join(RELEASE_WAIT_MS) }
        while (true) recycleInput(pendingInputs.poll() ?: break)
        while (true) recycleOutput(pendingOutputs.poll() ?: break)
    }

    private fun runDecoder() {
        var handle = 0L
        var activeGeneration = generation.get()
        try {
            handle = ByteVc2Native.create(extraDataCopy, threads)
            if (handle == 0L) {
                PlayerDiagLog.e("ByteVC2 native decoder create failed config=${extraDataCopy?.size ?: 0}")
                fail(DecoderException("ByteVC2 decoder initialization failed"))
                return
            }

            while (alive.get() != 0) {
                val nextGeneration = generation.get()
                if (nextGeneration != activeGeneration) {
                    ByteVc2Native.flush(handle)
                    activeGeneration = nextGeneration
                    skippedFrames = 0
                }

                val input = pendingInputs.poll(WORK_POLL_MS, TimeUnit.MILLISECONDS)
                if (input == null) continue
                val currentGeneration = generation.get()
                if (input.inputGeneration != currentGeneration) {
                    recycleInput(input)
                    continue
                }
                if (currentGeneration != activeGeneration) {
                    ByteVc2Native.flush(handle)
                    activeGeneration = currentGeneration
                    skippedFrames = 0
                }
                if (input.isEndOfStream) {
                    recycleInput(input)
                    var eosSent = false
                    while (!eosSent && alive.get() != 0 && generation.get() == activeGeneration) {
                        when (val result = ByteVc2Native.signalEos(handle)) {
                            0 -> eosSent = true
                            ByteVc2Native.END_OF_STREAM -> eosSent = true
                            ByteVc2Native.TRY_AGAIN -> {
                                val frames = drainFrames(handle, activeGeneration, ending = false)
                                if (frames == 0) {
                                    throw DecoderException(
                                        "ByteVC2 stalled while signaling end of stream",
                                    )
                                }
                            }
                            else -> throw DecoderException(
                                "ByteVC2 rejected end of stream: $result",
                            )
                        }
                    }
                    drainFrames(handle, activeGeneration, ending = true)
                    continue
                }

                val packet = input.data
                val offset = packet?.position() ?: 0
                val size = packet?.remaining() ?: 0
                if (packet == null || size <= 0) {
                    recycleInput(input)
                    continue
                }
                if (input.isDecodeOnlySample) {
                    decodeOnlyTimesUs.add(input.timeUs)
                }
                try {
                    var sent = false
                    while (!sent && alive.get() != 0 && generation.get() == activeGeneration) {
                        val result = ByteVc2Native.decode(handle, packet, offset, size, input.timeUs)
                        when {
                            result == 0 -> sent = true
                            result == ByteVc2Native.TRY_AGAIN -> {
                                val frames = drainFrames(handle, activeGeneration, ending = false)
                                if (frames == 0) {
                                    throw DecoderException("ByteVC2 decoder stalled while sending a packet")
                                }
                            }
                            else -> throw DecoderException("ByteVC2 rejected a video packet: $result")
                        }
                    }
                    if (sent) drainFrames(handle, activeGeneration, ending = false)
                } finally {
                    recycleInput(input)
                }
            }
        } catch (interrupted: InterruptedException) {
            if (alive.get() != 0) {
                fail(DecoderException("ByteVC2 decoder worker was interrupted", interrupted))
            }
        } catch (error: Throwable) {
            if (alive.get() != 0) {
                PlayerDiagLog.e("ByteVC2 native decoder worker failed", error)
                fail(
                    if (error is DecoderException) error
                    else DecoderException("ByteVC2 decoder failed", error),
                )
            }
        } finally {
            if (handle != 0L) {
                runCatching { ByteVc2Native.release(handle) }
            }
        }
    }

    /** Returns the number of frames consumed, allowing EAGAIN handling to detect a deadlock. */
    @Throws(InterruptedException::class, DecoderException::class)
    private fun drainFrames(handle: Long, workerGeneration: Int, ending: Boolean): Int {
        var drained = 0
        var eosAgainCount = 0
        while (alive.get() != 0 && generation.get() == workerGeneration) {
            when (val result = ByteVc2Native.receive(handle)) {
                0 -> {
                    val width = ByteVc2Native.frameWidth(handle)
                    val height = ByteVc2Native.frameHeight(handle)
                    val timeUs = ByteVc2Native.frameTimeUs(handle)
                    if (!deviceByteVc2Policy.supportsSize(width, height)) {
                        throw DecoderException("ByteVC2 returned invalid frame size ${width}x$height")
                    }
                    if (shouldSkipFrame(timeUs)) {
                        if (!ByteVc2Native.discardFrame(handle)) {
                            throw DecoderException("Unable to discard a preroll ByteVC2 frame")
                        }
                        drained++
                        skippedFrames++
                        decodeOnlyTimesUs.remove(timeUs)
                        // The native decoder keeps its last frame until receive() is called again.
                        continue
                    }
                    var output = availableOutputs.poll(WORK_POLL_MS, TimeUnit.MILLISECONDS)
                    while (
                        output == null &&
                        alive.get() != 0 &&
                        generation.get() == workerGeneration
                    ) {
                        output = availableOutputs.poll(WORK_POLL_MS, TimeUnit.MILLISECONDS)
                    }
                    if (output == null) return drained
                    if (generation.get() != workerGeneration) {
                        recycleOutput(output)
                        return drained
                    }
                    val chromaStride = (width + 1) / 2
                    output.init(timeUs, outputMode, null)
                    output.format = format
                    if (
                        !output.initForYuvFrame(
                            width,
                            height,
                            width,
                            chromaStride,
                            colorSpaceFor(format),
                        )
                    ) {
                        recycleOutput(output)
                        throw DecoderException("ByteVC2 frame is too large for an output buffer")
                    }
                    val planes = output.yuvPlanes
                    val strides = output.yuvStrides
                    check(planes != null && planes.size >= 3 && strides != null && strides.size >= 2)
                    if (
                        !ByteVc2Native.copyYuv(
                            handle,
                            planes[0],
                            planes[1],
                            planes[2],
                            strides[0],
                            strides[1],
                        )
                    ) {
                        recycleOutput(output)
                        throw DecoderException("Unable to copy a ByteVC2 frame")
                    }
                    if (decodeOnlyTimesUs.remove(timeUs)) {
                        skippedFrames++
                        recycleOutput(output)
                        drained++
                        continue
                    }
                    output.decoderPrivate = workerGeneration
                    output.skippedOutputBufferCount = skippedFrames
                    skippedFrames = 0
                    if (!pendingOutputs.offer(output)) {
                        recycleOutput(output)
                        throw DecoderException("ByteVC2 output queue is full")
                    }
                    drained++
                }

                ByteVc2Native.TRY_AGAIN -> {
                    if (!ending) return drained
                    eosAgainCount++
                    if (eosAgainCount > MAX_EOS_RETRIES) {
                        throw DecoderException("ByteVC2 did not drain after end of stream")
                    }
                    Thread.sleep(EOS_RETRY_DELAY_MS)
                }
                ByteVc2Native.END_OF_STREAM -> {
                    if (ending) queueEndOfStream(workerGeneration)
                    return drained
                }

                else -> throw DecoderException("ByteVC2 frame decode failed: $result")
            }
        }
        return drained
    }

    private fun shouldSkipFrame(timeUs: Long): Boolean {
        val startUs = outputStartTimeUs
        if (startUs == C.TIME_UNSET || timeUs >= startUs) return false
        return true
    }

    private fun colorSpaceFor(format: Format?): Int = when (format?.colorInfo?.colorSpace) {
        C.COLOR_SPACE_BT601 -> VideoDecoderOutputBuffer.COLORSPACE_BT601
        C.COLOR_SPACE_BT709 -> VideoDecoderOutputBuffer.COLORSPACE_BT709
        C.COLOR_SPACE_BT2020 -> VideoDecoderOutputBuffer.COLORSPACE_BT2020
        else -> VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN
    }

    private fun queueEndOfStream(workerGeneration: Int) {
        if (generation.get() != workerGeneration || alive.get() == 0) return
        var output = availableOutputs.poll(WORK_POLL_MS, TimeUnit.MILLISECONDS)
        while (
            output == null &&
            alive.get() != 0 &&
            generation.get() == workerGeneration
        ) {
            output = availableOutputs.poll(WORK_POLL_MS, TimeUnit.MILLISECONDS)
        }
        if (output == null || generation.get() != workerGeneration) {
            output?.let(::recycleOutput)
            return
        }
        output.init(C.TIME_UNSET, outputMode, null)
        output.decoderPrivate = workerGeneration
        output.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        output.skippedOutputBufferCount = skippedFrames
        skippedFrames = 0
        if (!pendingOutputs.offer(output)) recycleOutput(output)
    }

    private var skippedFrames = 0

    private fun recycleInput(input: Bvc2InputBuffer) {
        input.clear()
        if (alive.get() != 0) availableInputs.offer(input)
    }

    private fun recycleOutput(output: VideoDecoderOutputBuffer) {
        output.clear()
        if (alive.get() != 0) availableOutputs.offer(output)
    }

    private fun fail(error: DecoderException) {
        decoderError = error
        alive.set(0)
    }

    private class Bvc2InputBuffer :
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT) {
        @Volatile var inputGeneration: Int = 0
        val isDecodeOnlySample: Boolean
            get() = getFlag(DECODE_ONLY_FLAG)
    }

    companion object {
        private const val INPUT_BUFFER_COUNT = 4
        private const val OUTPUT_BUFFER_COUNT = 4
        private const val WORK_POLL_MS = 25L
        private const val RELEASE_WAIT_MS = 2_000L
        private const val DECODE_ONLY_FLAG = Int.MIN_VALUE
        private const val MAX_EOS_RETRIES = 80
        private const val EOS_RETRY_DELAY_MS = 10L
    }
}

@UnstableApi
internal class ByteVc2RenderersFactory(
    context: android.content.Context,
    mode: WatchDecodePolicy.VideoCodecMode,
) : androidx.media3.exoplayer.DefaultRenderersFactory(context.applicationContext) {
    init {
        setEnableDecoderFallback(true)
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_OFF)
        when (mode) {
            WatchDecodePolicy.VideoCodecMode.Default -> Unit
            WatchDecodePolicy.VideoCodecMode.SoftwareFirst ->
                setMediaCodecSelector(WatchDecodePolicy.softwareFirstVideoSelector())
            WatchDecodePolicy.VideoCodecMode.SoftwareOnly ->
                setMediaCodecSelector(WatchDecodePolicy.softwareOnlyVideoSelector())
        }
    }

    override fun buildVideoRenderers(
        context: android.content.Context,
        extensionRendererMode: Int,
        mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<androidx.media3.exoplayer.Renderer>,
    ) {
        out.add(ByteVc2VideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener))
        super.buildVideoRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            allowedVideoJoiningTimeMs,
            out,
        )
    }
}
