package com.hongguo.watch.data

import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import okio.ByteString.Companion.decodeHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException

class UpdateMirrorSpeedTestTest {
    private val apkSize = 4L * 1024L * 1024L
    private val sampleSize = UpdateMirrorSpeedTest.SAMPLE_BYTES.toLong()
    private val correctRange = "bytes 0-${sampleSize - 1}/$apkSize"
    private val apkSample = ByteArray(sampleSize.toInt()).apply {
        "504b0304".decodeHex().toByteArray().copyInto(this)
    }

    @Test
    fun acceptsTheRequestedRange() {
        response(206, sampleSize, Buffer().write(apkSample), correctRange).use {
            var firstByteAt: Long? = null
            val sample = UpdateMirrorSpeedTest.readApkSample(it, apkSize) { at -> firstByteAt = at }
            assertEquals(sampleSize.toInt(), sample?.size)
            assertNotNull(firstByteAt)
        }
    }

    @Test
    fun rejectsAnUnrelatedRangeEvenWithZipMagic() {
        val wrongRange = "bytes 1-$sampleSize/$apkSize"
        response(206, sampleSize, Buffer().write(apkSample), wrongRange).use {
            assertNull(UpdateMirrorSpeedTest.readApkSample(it, apkSize))
        }
    }

    @Test
    fun samplesOnlyThePrefixWhenTheMirrorIgnoresRange() {
        val buffer = Buffer().write(apkSample).writeUtf8("remaining payload")
        response(200, apkSize, buffer).use {
            assertEquals(sampleSize.toInt(), UpdateMirrorSpeedTest.readApkSample(it, apkSize)?.size)
            assertEquals("remaining payload", buffer.readUtf8())
        }
    }

    @Test
    fun rejectsAFullResponseWhenTheSizeDoesNotMatchTheRelease() {
        response(200, sampleSize, Buffer().write(apkSample)).use {
            assertNull(UpdateMirrorSpeedTest.readApkSample(it, apkSize))
        }
    }

    @Test
    fun rejectsSuccessfulHtmlResponse() {
        val html = Buffer().writeUtf8("<html>mirror unavailable</html>")
        response(200, apkSize, html).use {
            assertNull(UpdateMirrorSpeedTest.readApkSample(it, apkSize) {
                throw AssertionError("HTML response reported as a valid APK")
            })
        }
    }

    @Test(expected = EOFException::class)
    fun rejectsATruncatedRangeBody() {
        val shortBody = Buffer().write(apkSample, 0, 8)
        response(206, sampleSize, shortBody, correctRange).use {
            UpdateMirrorSpeedTest.readApkSample(it, apkSize)
        }
    }

    @Test
    fun reusesOnlyAnExactHttpsReleaseAssetOfThisRepository() {
        val name = "hongguo-watch-0.6.9-universal.apk"
        val url = "https://github.com/jiabenguiyin/hongguo-watch/releases/download/v0.6.9/$name"
        val release = UpdateChecker.Result(
            tagName = "v0.6.9",
            versionName = "0.6.9",
            releaseName = "v0.6.9",
            body = "",
            htmlUrl = "https://github.com/jiabenguiyin/hongguo-watch/releases/tag/v0.6.9",
            apkUrl = url,
            apkName = name,
            apkSize = apkSize,
            isNewer = true,
        )
        assertEquals(
            UpdateMirrorSpeedTest.Target("v0.6.9", url, name, apkSize),
            UpdateMirrorSpeedTest.targetFrom(release),
        )
        assertNull(UpdateMirrorSpeedTest.targetFrom(release.copy(apkUrl = url.replace("https:", "http:"))))
        assertNull(UpdateMirrorSpeedTest.targetFrom(release.copy(apkUrl = url.replace("hongguo-watch/releases", "other/releases"))))
        assertNull(UpdateMirrorSpeedTest.targetFrom(release.copy(tagName = "v0.6.8")))
    }

    @Test
    fun budgetKeepsMeteredSamplingBoundedAsNodesAreAdded() {
        val profile = UpdateMirrorSpeedTest.Profile.METERED
        assertEquals(128 * 1024, UpdateMirrorSpeedTest.sampleLimit(profile, 9))
        assertEquals(62_500, UpdateMirrorSpeedTest.sampleLimit(profile, 20))
        assertEquals(128 * 1024, UpdateMirrorSpeedTest.sampleLimit(UpdateMirrorSpeedTest.Profile.QUICK, 3))
    }

    @Test
    fun wifiHashesTwentyMegabytesWithoutReadingTheEntireResponse() {
        val limit = UpdateMirrorSpeedTest.sampleLimit(UpdateMirrorSpeedTest.Profile.WIFI, 9)
        assertEquals(20_000_000, limit)
        val chunk = ByteArray(8 * 1024)
        val fullSize = limit.toLong() + 2L * chunk.size
        var delivered = 0L
        val data = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (delivered >= fullSize) return -1L
                val count = minOf(byteCount, fullSize - delivered, chunk.size.toLong()).toInt()
                if (delivered == 0L) {
                    sink.write("504b0304".decodeHex())
                    sink.write(chunk, 0, count - 4)
                } else {
                    sink.write(chunk, 0, count)
                }
                delivered += count
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        response(200, fullSize, data).use {
            val sample = UpdateMirrorSpeedTest.readApkSample(it, fullSize, limit)
            assertEquals(limit, sample?.size)
            assertEquals("14180eeeb1327485a69e4c9c8adad558b8442fd094f54854e670c66827bb127b", sample?.sha256?.hex())
            // Okio may prefetch one segment. The rest of the response is never consumed.
            assertTrue(delivered in limit.toLong()..(limit.toLong() + chunk.size))
        }
    }

    @Test
    fun wifiAcceptsACompleteApkSmallerThanTheCap() {
        val size = sampleSize
        val range = "bytes 0-${size - 1}/$size"
        response(206, size, Buffer().write(apkSample), range).use {
            val sample = UpdateMirrorSpeedTest.readApkSample(it, size, UpdateMirrorSpeedTest.WIFI_SAMPLE_BYTES)
            assertEquals(size.toInt(), sample?.size)
        }
    }

    private fun response(
        code: Int,
        length: Long,
        data: BufferedSource,
        range: String? = null,
    ): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/update.apk").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Test")
        .apply { range?.let { header("Content-Range", it) } }
        .body(object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = length
            override fun source(): BufferedSource = data
        })
        .build()
}
