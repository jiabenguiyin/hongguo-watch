// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class Bvc2Mp4IndexTest {
    @Test
    fun findsBvc2AndItsConfigInsideVideoSampleDescription() {
        val config = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val file = fastStartMp4(sampleEntryType = "bvc2", config = config)

        val tracks = Bvc2Mp4Index.parse(file)
        val track = tracks.getValue(7)

        assertEquals(7, track.id)
        assertEquals("bvc2", String(file, track.sampleEntryTypeOffset, 4, Charsets.US_ASCII))
        assertArrayEquals(config, track.config)
    }

    @Test
    fun ignoresFourccTextOutsideSampleDescription() {
        val file =
            fastStartMp4(sampleEntryType = "avc1", config = byteArrayOf(1, 2, 3, 4)) +
                atom("mdat", "bvc2bv2C".toByteArray(Charsets.US_ASCII))

        assertTrue(Bvc2Mp4Index.parse(file).isEmpty())
    }

    @Test
    fun patchingInputRewritesFourccToM1vSpaceEvenAcrossSingleByteReads() {
        val config = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte())
        val file = fastStartMp4(sampleEntryType = "bvc2", config = config)
        val track = Bvc2Mp4Index.parse(file).getValue(7)
        val offsets = intArrayOf(track.sampleEntryTypeOffset)

        // Full read
        val fullOut = ByteArray(file.size)
        Bvc2PatchingInput(byteArrayExtractorInput(file), offsets).readFully(fullOut, 0, fullOut.size)
        assertEquals("m1v ", String(fullOut, track.sampleEntryTypeOffset, 4, Charsets.US_ASCII))

        // 1-byte split reads
        val splitInput = Bvc2PatchingInput(byteArrayExtractorInput(file), offsets)
        val splitOut = ByteArray(file.size)
        for (i in splitOut.indices) {
            splitInput.readFully(splitOut, i, 1)
        }
        assertArrayEquals(fullOut, splitOut)
        // Everything outside the 4-byte sample entry type stays byte-for-byte identical.
        for (i in file.indices) {
            if (i !in track.sampleEntryTypeOffset until track.sampleEntryTypeOffset + 4) {
                assertEquals("byte $i should not be modified", file[i], splitOut[i])
            }
        }
    }

    @Test
    fun extractorSniffMatchesFastStartBvc2Mp4() {
        val config = byteArrayOf(0x01, 0x23, 0x45, 0x67)
        val file = fastStartMp4(sampleEntryType = "bvc2", config = config)
        val extractor = Bvc2Mp4Extractor()
        assertTrue(extractor.sniff(byteArrayExtractorInput(file)))
    }

    @Test
    fun extractorsFactoryProvidesFallbackSoMedia3RunsSniff() {
        val extractors = Bvc2ExtractorsFactory().createExtractors()
        assertEquals(2, extractors.size)
        assertTrue(extractors.first() is Bvc2Mp4Extractor)
    }

    private fun byteArrayExtractorInput(bytes: ByteArray): DefaultExtractorInput {
        val stream = ByteArrayInputStream(bytes)
        val reader = DataReader { buffer, offset, length ->
            val n = stream.read(buffer, offset, length)
            if (n < 0) C.RESULT_END_OF_INPUT else n
        }
        return DefaultExtractorInput(reader, 0L, bytes.size.toLong())
    }

    private fun playableMinimalBvc2Mp4(
        trackId: Int,
        width: Int,
        height: Int,
        config: ByteArray,
    ): ByteArray {
        val visualSampleEntry = ByteArray(78)
        visualSampleEntry[24] = ((width ushr 8) and 0xff).toByte()
        visualSampleEntry[25] = (width and 0xff).toByte()
        visualSampleEntry[26] = ((height ushr 8) and 0xff).toByte()
        visualSampleEntry[27] = (height and 0xff).toByte()
        visualSampleEntry[28] = 0x00
        visualSampleEntry[29] = 0x48 // horizresolution 72.0
        visualSampleEntry[32] = 0x00
        visualSampleEntry[33] = 0x48 // vertresolution 72.0
        visualSampleEntry[41] = 0x01 // frame_count = 1
        visualSampleEntry[74] = 0x00
        visualSampleEntry[75] = 0x18 // depth = 24
        visualSampleEntry[76] = 0xff.toByte()
        visualSampleEntry[77] = 0xff.toByte()

        val sampleEntry = atom("bvc2", visualSampleEntry + atom("bv2C", config))
        val stsd = atom("stsd", ByteArray(4) + int32(1) + sampleEntry)
        val stts = atom("stts", ByteArray(4) + int32(1) + int32(1) + int32(1000))
        val stsc = atom("stsc", ByteArray(4) + int32(1) + int32(1) + int32(1) + int32(1))
        val stsz = atom("stsz", ByteArray(4) + int32(0) + int32(1) + int32(4))

        val mvhdPayload = ByteArray(100)
        // timescale = 30000 at offset 12, duration = 1000 at offset 16
        int32(30000).copyInto(mvhdPayload, 12)
        int32(1000).copyInto(mvhdPayload, 16)
        val mvhd = atom("mvhd", mvhdPayload)

        val tkhdPayload = ByteArray(84)
        tkhdPayload[3] = 3 // flags = enabled | in_movie
        int32(trackId).copyInto(tkhdPayload, 12)
        int32(1000).copyInto(tkhdPayload, 20)
        int32(0x00010000).copyInto(tkhdPayload, 40)
        int32(0x00010000).copyInto(tkhdPayload, 56)
        int32(0x40000000).copyInto(tkhdPayload, 72)
        int32(width shl 16).copyInto(tkhdPayload, 76)
        int32(height shl 16).copyInto(tkhdPayload, 80)
        val tkhd = atom("tkhd", tkhdPayload)

        val mdhdPayload = ByteArray(24)
        int32(30000).copyInto(mdhdPayload, 12)
        int32(1000).copyInto(mdhdPayload, 16)
        val mdhd = atom("mdhd", mdhdPayload)
        val hdlr = atom("hdlr", ByteArray(8) + "vide".toByteArray(Charsets.US_ASCII) + ByteArray(13))
        val vmhd = atom("vmhd", ByteArray(12))

        fun buildWithChunkOffset(offset: Int): ByteArray {
            val stco = atom("stco", ByteArray(4) + int32(1) + int32(offset))
            val stbl = atom("stbl", stsd + stts + stsc + stsz + stco)
            val minf = atom("minf", vmhd + stbl)
            val mdia = atom("mdia", mdhd + hdlr + minf)
            val trak = atom("trak", tkhd + mdia)
            val moov = atom("moov", mvhd + trak)
            val ftyp = atom("ftyp", "isom".toByteArray(Charsets.US_ASCII) + int32(0) + "isom".toByteArray(Charsets.US_ASCII))
            val mdat = atom("mdat", byteArrayOf(0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 0xdd.toByte()))
            return ftyp + moov + mdat
        }

        val placeholder = buildWithChunkOffset(0)
        val mdatPayloadOffset = placeholder.size - 4
        return buildWithChunkOffset(mdatPayloadOffset)
    }

    private fun fastStartMp4(sampleEntryType: String, config: ByteArray): ByteArray {
        val visualSampleEntry = ByteArray(78)
        visualSampleEntry[24] = 0x01
        visualSampleEntry[25] = 0xe0.toByte() // 480
        visualSampleEntry[26] = 0x03
        visualSampleEntry[27] = 0x56 // 854
        val sampleEntry =
            atom(sampleEntryType, visualSampleEntry + atom("bv2C", config))
        val stsd = atom("stsd", ByteArray(4) + int32(1) + sampleEntry)
        val stbl = atom("stbl", stsd)
        val minf = atom("minf", stbl)
        val hdlr = atom("hdlr", ByteArray(8) + "vide".toByteArray(Charsets.US_ASCII))
        val mdia = atom("mdia", hdlr + minf)
        val tkhdPayload = ByteArray(16)
        tkhdPayload[15] = 7
        val trak = atom("trak", atom("tkhd", tkhdPayload) + mdia)
        val moov = atom("moov", trak)
        val ftyp = atom("ftyp", "isom".toByteArray(Charsets.US_ASCII) + ByteArray(4))
        return ftyp + moov
    }

    private fun atom(type: String, payload: ByteArray): ByteArray =
        int32(payload.size + 8) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun int32(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )
}
