package com.hongguo.watch.data.cache

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoCacheModelsTest {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    @Test
    fun seriesGroupUsesCoverFallbackAndBackwardCompatibleIndex() {
        val dir = tmp.newFolder("vc_cover")
        val file1 = File(dir, "ep1.mp4").apply { writeBytes(ByteArray(32)) }
        val file2 = File(dir, "ep2.mp4").apply { writeBytes(ByteArray(64)) }

        // Legacy entry without cover + newer entry with cover
        val index = JSONArray()
            .put(
                JSONObject()
                    .put("seriesId", "s1")
                    .put("episodeId", "e1")
                    .put("seriesTitle", "测试短剧")
                    .put("episodeNumber", 1)
                    .put("quality", "480p")
                    .put("codec", "h264")
                    .put("fileName", file1.name)
                    .put("sizeBytes", 32L)
                    .put("lastAccessMs", 100L)
                    .put("ready", true),
            )
            .put(
                JSONObject()
                    .put("seriesId", "s1")
                    .put("episodeId", "e2")
                    .put("seriesTitle", "测试短剧")
                    .put("episodeNumber", 2)
                    .put("quality", "480p")
                    .put("codec", "h264")
                    .put("fileName", file2.name)
                    .put("sizeBytes", 64L)
                    .put("lastAccessMs", 200L)
                    .put("ready", true)
                    .put("cover", "https://example.com/poster.jpg"),
            )
        File(dir, "index.json").writeText(index.toString())

        val parsed = buildList {
            for (i in 0 until index.length()) {
                val o = index.getJSONObject(i)
                add(
                    VideoCacheEntry(
                        seriesId = o.optString("seriesId"),
                        episodeId = o.optString("episodeId"),
                        seriesTitle = o.optString("seriesTitle"),
                        episodeNumber = o.optInt("episodeNumber"),
                        quality = o.optString("quality"),
                        codec = o.optString("codec"),
                        fileName = o.optString("fileName"),
                        sizeBytes = o.optLong("sizeBytes"),
                        lastAccessMs = o.optLong("lastAccessMs"),
                        ready = o.optBoolean("ready", true),
                        cover = o.optString("cover"),
                    ),
                )
            }
        }
        assertEquals("", parsed[0].cover)
        assertEquals("https://example.com/poster.jpg", parsed[1].cover)

        val group = VideoCacheSeriesGroup(
            seriesId = "s1",
            seriesTitle = "测试短剧",
            episodeCount = parsed.size,
            totalBytes = parsed.sumOf { it.sizeBytes },
            episodes = parsed,
            cover = parsed.firstOrNull { it.cover.isNotBlank() }?.cover.orEmpty(),
        )
        assertEquals("https://example.com/poster.jpg", group.cover)
        assertTrue(group.totalBytes == 96L)
    }
}
