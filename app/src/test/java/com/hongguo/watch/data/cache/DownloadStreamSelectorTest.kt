// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import com.hongguo.watch.data.NoPlayableRenditionException
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.upstream.Rendition
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadStreamSelectorTest {
    @Test
    fun acceptsOnceAndUsesOneLookupPerEpisodeAcrossFiftyDownloads() = runBlocking {
        val expectedQualities = List(50) { index ->
            when (index % 5) {
                0 -> 480
                1 -> 720
                2 -> 1080
                3 -> 540
                else -> 360
            }
        }
        val fixture = BatchFixture(expectedQualities.mapIndexed { index, quality ->
            val higherQuality = if (quality < 1080) 1080 else 1440
            index.toString() to listOf(higherQuality, quality)
        }.toMap())
        val selector = fixture.selector(accept = true)

        for ((index, quality) in expectedQualities.withIndex()) {
            val picked = checkNotNull(selector.select(index.toString()))
            assertEquals(maxOf(480, quality), picked.usedMax)
            assertEquals("${quality}p", picked.stream.quality)
        }

        assertEquals(listOf(720), fixture.prompts)
        assertEquals(expectedQualities.indices.map { it.toString() to 480 }, fixture.requests)
        assertEquals(expectedQualities.filter { it > 480 }, fixture.reselected)
    }

    @Test
    fun skipsOnlyAboveCapEpisodesAndAsksAgainForNewBatch() = runBlocking {
        val fixture = BatchFixture(mapOf(
            "first" to listOf(720),
            "second" to listOf(480, 1080),
            "third" to listOf(1080),
        ))
        val skipBatch = fixture.selector(accept = false)

        assertNull(skipBatch.select("first"))
        assertEquals("480p", skipBatch.select("second")?.stream?.quality)
        assertNull(skipBatch.select("third"))
        assertEquals(listOf(720), fixture.prompts)
        assertEquals(listOf("first" to 480, "second" to 480, "third" to 480), fixture.requests)

        val nextBatch = fixture.selector(accept = true)
        assertEquals(1080, nextBatch.select("third")?.usedMax)
        assertEquals(listOf(720, 1080), fixture.prompts)
        assertEquals("third" to 480, fixture.requests.last())
        assertEquals(listOf(1080), fixture.reselected)
    }

    @Test
    fun invalidRenditionsAndUnrelatedErrorsDoNotPrompt() {
        val errors = listOf(
            unavailable(listOf(0, 1440)),
            unavailable(emptyList(), offered = listOf(480, 720, 1080)),
            IOException("Unavailable"),
        )
        for (failure in errors) {
            val selector = DownloadStreamSelector(
                settingsCap = 480,
                confirmAboveCap = { error("No usable higher quality to confirm") },
                selectFromLadder = { _, _ -> error("No ladder should be reused") },
                resolve = { _, cap ->
                    assertEquals(480, cap)
                    throw failure
                },
            )

            val thrown = assertThrows(failure.javaClass) {
                runBlocking { selector.select("episode") }
            }
            assertSame(failure, thrown)
        }
    }

    private class BatchFixture(private val available: Map<String, List<Int>>) {
        val prompts = mutableListOf<Int>()
        val requests = mutableListOf<Pair<String, Int>>()
        val reselected = mutableListOf<Int>()

        fun selector(accept: Boolean) = DownloadStreamSelector(
            settingsCap = 480,
            confirmAboveCap = { quality ->
                prompts += quality
                accept
            },
            selectFromLadder = { error, cap ->
                reselected += cap
                val selected = error.renditions.single { it.quality == cap }
                StreamInfo(url = selected.url, quality = "${selected.quality}p")
            },
            resolve = { episodeId, cap ->
                requests += episodeId to cap
                val qualities = available.getValue(episodeId)
                val quality = qualities.filter { it in 1..cap }.maxOrNull()
                    ?: throw unavailable(qualities)
                StreamInfo(url = "https://example.test/$episodeId/$quality", quality = "${quality}p")
            },
        )
    }

    companion object {
        private fun unavailable(qualities: List<Int>, offered: List<Int> = qualities) =
            NoPlayableRenditionException(
                "No compatible rendition",
                qualities.map { quality ->
                    Rendition(quality, "h264", null, quality, "https://example.test/$quality", null)
                },
                offered,
            )
    }
}
