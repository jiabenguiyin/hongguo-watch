package com.hongguo.watch.data

import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private fun response(
        code: Int,
        length: Long,
        data: Buffer,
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
