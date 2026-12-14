// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException

/**
 * Adds ByteVC2 support to Media3's progressive MP4 path without changing its sample table, seek
 * map, timestamps, audio tracks, or sample payloads.
 *
 * The MP4 sample-entry FourCC is structurally located during sniffing (or lazily on the first
 * read if Media3 skips sniffing) and temporarily exposed to Media3 as `m1v ` (0x6d317620,
 * `Atom.TYPE_m1v_`), a recognized visual entry with no codec-config parser and no NAL conversion.
 * Only that exact four-byte header field is rewritten while Media3 reads the index. The output
 * format is then restored to ByteVC2 and carries the original `bv2C` config payload.
 */
@OptIn(UnstableApi::class)
class Bvc2ExtractorsFactory : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> {
        bvc2DiagInfo("ByteVC2 extractor instance created")
        // Return >1 extractors so Media3's BundledExtractorsAdapter runs sniff() and can fall
        // back to standard Mp4Extractor if the stream is not ByteVC2.
        return arrayOf(
            Bvc2Mp4Extractor(),
            Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
        )
    }
}

private fun bvc2DiagInfo(message: String) {
    runCatching { PlayerDiagLog.i(message) }
}

private fun bvc2DiagWarn(message: String) {
    runCatching { PlayerDiagLog.w(message) }
}

@OptIn(UnstableApi::class)
internal class Bvc2Mp4Extractor : Extractor {
    private val delegate = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)
    private var indexed = false
    private var tracks: Map<Int, Bvc2Mp4Track> = emptyMap()
    private var sampleEntryTypeOffsets: IntArray = intArrayOf()
    private var lastInput: ExtractorInput? = null
    private var lastWrappedInput: Bvc2PatchingInput? = null

    private fun ensureIndexed(input: ExtractorInput) {
        if (indexed) return
        indexed = true
        if (input.position != 0L) return
        bvc2DiagInfo("ByteVC2 extractor index start length=${input.length}")
        tracks = Bvc2Mp4Index.read(input)
        sampleEntryTypeOffsets = tracks.values.map { it.sampleEntryTypeOffset }.toIntArray()
        if (tracks.isEmpty()) {
            bvc2DiagWarn(
                "ByteVC2 MP4 sample entry not found during bounded fast-start index " +
                    "position=${input.position} length=${input.length}",
            )
        } else {
            bvc2DiagInfo("ByteVC2 MP4 sample entry found trackIds=${tracks.keys.joinToString(",")}")
        }
    }

    override fun sniff(input: ExtractorInput): Boolean {
        ensureIndexed(input)
        if (tracks.isEmpty()) return false
        val sniffed = delegate.sniff(Bvc2PatchingInput(input, sampleEntryTypeOffsets))
        bvc2DiagInfo("ByteVC2 MP4 delegate sniff=$sniffed")
        return sniffed
    }

    override fun init(output: ExtractorOutput) {
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val downstream = output.track(id, type)
                    if (type != C.TRACK_TYPE_VIDEO) return downstream
                    return object : TrackOutput {
                        override fun format(format: Format) {
                            val trackId = format.id?.toIntOrNull()
                            val bvc2 =
                                (trackId?.let { tracks[it] }
                                    ?: tracks[id]
                                    ?: tracks.values.singleOrNull())
                                    ?.takeIf { format.sampleMimeType == MimeTypes.VIDEO_MPEG }
                            if (bvc2 == null) {
                                downstream.format(format)
                                return
                            }
                            bvc2DiagInfo(
                                "ByteVC2 MP4 format track=${trackId ?: id} " +
                                    "shim=${format.sampleMimeType ?: "?"} " +
                                    "size=${format.width}x${format.height} config=${bvc2.config.size}",
                            )
                            val builder = format.buildUpon()
                                .setSampleMimeType(MIME_BYTEVC2)
                                .setCodecs("bvc2")
                            if (bvc2.config.isNotEmpty()) {
                                builder.setInitializationData(listOf(bvc2.config))
                            }
                            downstream.format(builder.build())
                        }

                        override fun sampleData(
                            input: androidx.media3.common.DataReader,
                            length: Int,
                            allowEndOfInput: Boolean,
                            sampleDataPart: Int,
                        ): Int =
                            downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)

                        override fun sampleData(
                            data: ParsableByteArray,
                            length: Int,
                            sampleDataPart: Int,
                        ) = downstream.sampleData(data, length, sampleDataPart)

                        override fun sampleMetadata(
                            timeUs: Long,
                            flags: Int,
                            size: Int,
                            offset: Int,
                            cryptoData: TrackOutput.CryptoData?,
                        ) = downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                    }
                }

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            }
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!indexed) {
            ensureIndexed(input)
            lastInput = null
            lastWrappedInput = null
        }
        if (lastInput !== input) {
            lastInput = input
            lastWrappedInput = Bvc2PatchingInput(input, sampleEntryTypeOffsets)
        }
        return delegate.read(checkNotNull(lastWrappedInput), seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

    override fun release() = delegate.release()
}

private const val MIME_BYTEVC2 = "video/x-bytevc2"

internal data class Bvc2Mp4Track(
    val id: Int,
    val sampleEntryTypeOffset: Int,
    val config: ByteArray,
)

/**
 * Finds `bvc2` and its `bv2C` child by walking MP4 containers, never by scanning for matching byte
 * strings. This is deliberately limited to fast-start MP4 files: they are the app's progressive
 * playback format and place `moov` before `mdat`.
 */
@OptIn(UnstableApi::class)
internal object Bvc2Mp4Index {
    private const val MAX_INDEX_BYTES = 8 * 1024 * 1024
    private const val MAX_CHILD_BOXES = 4096
    private const val FOURCC_FTYP = "ftyp"
    private const val FOURCC_MOOV = "moov"

    fun read(input: ExtractorInput): Map<Int, Bvc2Mp4Track> {
        val index = peekFastStartIndex(input) ?: return emptyMap()
        return parse(index)
    }

    private fun peekFastStartIndex(input: ExtractorInput): ByteArray? {
        input.resetPeekPosition()
        try {
            val first = peekBoxHeader(input, 0) ?: return null
            if (first.type != FOURCC_FTYP) return null
            var cursor = first.end
            while (cursor < MAX_INDEX_BYTES) {
                val atom = peekBoxHeader(input, cursor) ?: return null
                if (atom.type == FOURCC_MOOV) {
                    if (atom.end > MAX_INDEX_BYTES || atom.end > Int.MAX_VALUE) return null
                    val length = atom.end.toInt()
                    if (input.length != C.LENGTH_UNSET.toLong() && atom.end > input.length) return null
                    val index = ByteArray(length)
                    input.resetPeekPosition()
                    if (!input.peekFully(index, 0, length, true)) return null
                    return index
                }
                // `mdat` before `moov` defeats bounded prefix parsing. Do not walk a whole video.
                if (atom.type == "mdat" || atom.end <= cursor || atom.end > MAX_INDEX_BYTES) return null
                cursor = atom.end
            }
            return null
        } catch (_: IOException) {
            return null
        } finally {
            input.resetPeekPosition()
        }
    }

    private fun peekBoxHeader(input: ExtractorInput, absoluteStart: Int): Mp4Box? {
        val bytes = ByteArray(16)
        input.resetPeekPosition()
        if (absoluteStart > 0 && !input.advancePeekPosition(absoluteStart, true)) return null
        if (!input.peekFully(bytes, 0, 8, true)) return null
        val headerSize = if (readU32(bytes, 0, 8) == 1L) 16 else 8
        if (headerSize == 16 && !input.peekFully(bytes, 8, 8, true)) return null
        return parseBoxHeader(bytes, 0, headerSize, absoluteStart)
    }

    internal fun parse(data: ByteArray): Map<Int, Bvc2Mp4Track> {
        val root = children(data, 0, data.size) ?: return emptyMap()
        val moov = root.firstOrNull { it.type == FOURCC_MOOV } ?: return emptyMap()
        val tracks = linkedMapOf<Int, Bvc2Mp4Track>()
        for (trak in children(data, moov.body, moov.end).orEmpty().filter { it.type == "trak" }) {
            val trackId = trackId(data, trak) ?: continue
            val mdia = child(data, trak, "mdia") ?: continue
            if (handlerType(data, mdia) != "vide") continue
            val minf = child(data, mdia, "minf") ?: continue
            val stbl = child(data, minf, "stbl") ?: continue
            val stsd = child(data, stbl, "stsd") ?: continue
            if (stsd.body + 8 > stsd.end) continue
            var cursor = stsd.body + 8 // FullBox header and entry_count.
            val entryCount = readU32(data, stsd.body + 4, stsd.end)?.toInt() ?: continue
            if (entryCount !in 1..64) continue
            for (entryIndex in 0 until entryCount) {
                val entry = box(data, cursor, stsd.end) ?: break
                cursor = entry.end
                if (entry.type != "bvc2" || entry.end - entry.body < VISUAL_SAMPLE_ENTRY_BYTES) {
                    continue
                }
                val childrenStart = entry.body + VISUAL_SAMPLE_ENTRY_BYTES
                val configAtom =
                    children(data, childrenStart, entry.end)
                        ?.firstOrNull { it.type == "bv2C" }
                val config =
                    if (configAtom != null && configAtom.body < configAtom.end) {
                        data.copyOfRange(configAtom.body, configAtom.end)
                    } else {
                        ByteArray(0)
                    }
                tracks[trackId] =
                    Bvc2Mp4Track(
                        id = trackId,
                        sampleEntryTypeOffset = entry.start + 4,
                        config = config,
                    )
            }
        }
        return tracks
    }

    private fun trackId(data: ByteArray, trak: Mp4Box): Int? {
        val tkhd = child(data, trak, "tkhd") ?: return null
        if (tkhd.body + 4 > tkhd.end) return null
        val version = data[tkhd.body].toInt() and 0xff
        val offset = tkhd.body + if (version == 1) 20 else 12
        return readU32(data, offset, tkhd.end)?.toInt()
    }

    private fun handlerType(data: ByteArray, mdia: Mp4Box): String? {
        val hdlr = child(data, mdia, "hdlr") ?: return null
        val at = hdlr.body + 8
        return if (at + 4 <= hdlr.end) fourcc(data, at) else null
    }

    private fun child(data: ByteArray, parent: Mp4Box, type: String): Mp4Box? =
        children(data, parent.body, parent.end)?.firstOrNull { it.type == type }

    private fun children(data: ByteArray, start: Int, end: Int): List<Mp4Box>? {
        if (start < 0 || end < start || end > data.size) return null
        val result = mutableListOf<Mp4Box>()
        var cursor = start
        while (cursor < end) {
            if (result.size >= MAX_CHILD_BOXES) return null
            val box = box(data, cursor, end) ?: return null
            result += box
            cursor = box.end
        }
        return result
    }

    private fun box(data: ByteArray, start: Int, limit: Int): Mp4Box? {
        if (start < 0 || start + 8 > limit || limit > data.size) return null
        var headerSize = 8
        val size32 = readU32(data, start, limit) ?: return null
        val size =
            when (size32) {
                0L -> (limit - start).toLong()
                1L -> {
                    if (start + 16 > limit) return null
                    headerSize = 16
                    readI64(data, start + 8, limit) ?: return null
                }
                else -> size32
            }
        if (size < headerSize || size > limit - start) return null
        val end = start + size.toInt()
        return Mp4Box(start, start + headerSize, end, fourcc(data, start + 4), headerSize)
    }

    private fun parseBoxHeader(
        data: ByteArray,
        start: Int,
        limit: Int,
        absoluteStart: Int,
    ): Mp4Box? {
        if (start < 0 || start + 8 > limit) return null
        val size32 = readU32(data, start, limit) ?: return null
        val type = fourcc(data, start + 4)
        var headerSize = 8
        val size =
            when (size32) {
                0L -> return null
                1L -> {
                    if (start + 16 > limit) return null
                    headerSize = 16
                    readI64(data, start + 8, limit) ?: return null
                }
                else -> size32
            }
        if (size < headerSize || size > Int.MAX_VALUE - absoluteStart) return null
        return Mp4Box(
            absoluteStart,
            absoluteStart + headerSize,
            absoluteStart + size.toInt(),
            type,
            headerSize,
        )
    }

    private fun fourcc(data: ByteArray, start: Int): String =
        String(data, start, 4, Charsets.US_ASCII)

    private fun readU32(data: ByteArray, start: Int, limit: Int): Long? {
        if (start < 0 || start + 4 > limit) return null
        return ((data[start].toLong() and 0xff) shl 24) or
            ((data[start + 1].toLong() and 0xff) shl 16) or
            ((data[start + 2].toLong() and 0xff) shl 8) or
            (data[start + 3].toLong() and 0xff)
    }

    private fun readI64(data: ByteArray, start: Int, limit: Int): Long? {
        if (start < 0 || start + 8 > limit) return null
        var result = 0L
        repeat(8) { result = (result shl 8) or (data[start + it].toLong() and 0xff) }
        return result
    }

    private data class Mp4Box(
        val start: Int,
        val body: Int,
        val end: Int,
        val type: String,
        val headerSize: Int,
    )

    private const val VISUAL_SAMPLE_ENTRY_BYTES = 78
}

@OptIn(UnstableApi::class)
internal class Bvc2PatchingInput(
    private val delegate: ExtractorInput,
    private val patchOffsets: IntArray,
) : ExtractorInput {
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        val start = delegate.position
        val count = delegate.read(target, offset, length)
        if (count > 0) patch(target, offset, start, count)
        return count
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int) {
        val start = delegate.position
        delegate.readFully(target, offset, length)
        patch(target, offset, start, length)
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val start = delegate.position
        val read = delegate.readFully(target, offset, length, allowEndOfInput)
        if (read) patch(target, offset, start, length)
        return read
    }

    override fun skip(length: Int) = delegate.skip(length)

    override fun skipFully(length: Int) = delegate.skipFully(length)

    override fun skipFully(length: Int, allowEndOfInput: Boolean) =
        delegate.skipFully(length, allowEndOfInput)

    override fun peek(target: ByteArray, offset: Int, length: Int): Int {
        val start = delegate.peekPosition
        val count = delegate.peek(target, offset, length)
        if (count > 0) patch(target, offset, start, count)
        return count
    }

    override fun peekFully(target: ByteArray, offset: Int, length: Int) {
        val start = delegate.peekPosition
        delegate.peekFully(target, offset, length)
        patch(target, offset, start, length)
    }

    override fun peekFully(
        target: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean {
        val start = delegate.peekPosition
        val read = delegate.peekFully(target, offset, length, allowEndOfInput)
        if (read) patch(target, offset, start, length)
        return read
    }

    override fun advancePeekPosition(length: Int) = delegate.advancePeekPosition(length)

    override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean) =
        delegate.advancePeekPosition(length, allowEndOfInput)

    override fun resetPeekPosition() = delegate.resetPeekPosition()

    override fun getPeekPosition() = delegate.peekPosition

    override fun getPosition() = delegate.position

    override fun getLength() = delegate.length

    override fun <E : Throwable> setRetryPosition(position: Long, e: E) =
        delegate.setRetryPosition(position, e)

    private fun patch(target: ByteArray, targetOffset: Int, streamOffset: Long, count: Int) {
        val streamEnd = streamOffset + count
        for (patchOffset in patchOffsets) {
            val patchStart = patchOffset.toLong()
            val patchEnd = patchStart + SHIM_FOURCC.size
            if (patchEnd <= streamOffset || patchStart >= streamEnd) continue
            val overlapStart = maxOf(patchStart, streamOffset)
            val overlapEnd = minOf(patchEnd, streamEnd)
            // The MP4 parser sees a supported inert video entry (`m1v `, Atom.TYPE_m1v_ = 0x6d317620).
            // Samples remain byte-for-byte intact because this patch is limited to the header
            // FourCC's exact absolute byte positions, even across split reads.
            for (pos in overlapStart until overlapEnd) {
                val srcIdx = (pos - patchStart).toInt()
                val dstIdx = targetOffset + (pos - streamOffset).toInt()
                target[dstIdx] = SHIM_FOURCC[srcIdx]
            }
        }
    }

    private companion object {
        val SHIM_FOURCC = byteArrayOf(
            'm'.code.toByte(),
            '1'.code.toByte(),
            'v'.code.toByte(),
            ' '.code.toByte(),
        )
    }
}
