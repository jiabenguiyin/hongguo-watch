package com.hongguo.watch.upstream

import com.hongguo.watch.data.NoPlayableRenditionException
import com.hongguo.watch.data.SettingsStore
import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.ui.QualitySheetOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CD_Watch 诊断回归：360–720 bytevc2 DROP、仅 1080 bytevc1 KEEP →
 * 不得越级 1080 软解；换线路要 480 可播；面板按声明档显示；标签跟实播。
 */
class CdWatchLadderCapScenarioTest {

    /** 诊断 snapshot 形态（含 720）。 */
    private fun cdWatchOverCapModel(): JSONObject {
        val list = JSONArray()
            .put(entry("bytevc2", 360, 640))
            .put(entry("bytevc2", 480, 854))
            .put(entry("bytevc2", 720, 1282))
            .put(entry("bytevc1", 1080, 1924))
        return JSONObject().put("video_list", list)
    }

    private fun playable480Model(): JSONObject {
        val list = JSONArray().put(entry("bytevc1", 480, 854))
        return JSONObject().put("video_list", list)
    }

    private fun entry(codec: String, shortEdge: Int, longEdge: Int): JSONObject =
        JSONObject()
            .put(
                "video_meta",
                JSONObject()
                    .put("codec_type", codec)
                    .put("definition", "${shortEdge}p")
                    .put("vwidth", shortEdge)
                    .put("vheight", longEdge),
            )
            .put("main_url", "https://example.org/${shortEdge}-$codec")

    @Test
    fun refuseAboveCapOnDiagLadder() {
        val ladder = StreamLadder(
            PlaybackModels.parseLadder(cdWatchOverCapModel()).accepted,
            PlaybackModels.parseLadder(cdWatchOverCapModel()).diag,
        )
        assertEquals(setOf(360, 480, 720, 1080), ladder.offeredQualities())
        assertEquals(1, ladder.renditions.size)
        assertEquals(1080, ladder.renditions.single().quality)
        assertNull(ladder.select(480, preferAvc = true, allowAboveCap = false))
        // soft / 硬解偏好均不得静默越级（旧洞：soft=false 时仍 allowAboveCap→1080p兼容）
        assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = true,
                fragileSoc = true,
                effectiveMaxQuality = WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY,
            ),
        )
        assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = false,
                fragileSoc = true,
                effectiveMaxQuality = WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY,
            ),
        )
        assertFalse(
            WatchDecodePolicy.allowAboveCapEscalation(
                softDecode = true,
                fragileSoc = false,
                effectiveMaxQuality = WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY,
            ),
        )
    }

    @Test
    fun qualitySheetShowsDeclaredDefinitionsEvenWhenOnly1080Playable() {
        val offered = setOf(360, 480, 720, 1080)
        val visible = QualitySheetOptions.visibleOptions(
            offeredQualities = offered,
            playableQualities = listOf(1080),
        )
        assertEquals(listOf(480, 720, 1080), visible)
        assertEquals(SettingsStore.QUALITY_OPTIONS, visible)
    }

    @Test
    fun selectInCapAfterRouteSwapMatchesPlayingLabel() {
        val over = PlaybackModels.parseLadder(cdWatchOverCapModel())
        val good = PlaybackModels.parseLadder(playable480Model())
        val merged = StreamLadder(good.accepted, good.diag)
            .withExtraOffered(StreamLadder(over.accepted, over.diag).offeredQualities())
        assertTrue(merged.hasPreferredPlayable(480))
        val pick = merged.select(480, preferAvc = true, allowAboveCap = false)
        assertNotNull(pick)
        assertEquals(480, pick!!.quality)
        // 实播标签与选流一致（无「1080p（兼容）」）
        assertEquals("480p", "${pick.quality}p")
        assertEquals(
            listOf(480, 720, 1080),
            QualitySheetOptions.visibleOptions(merged.offeredQualities()),
        )
    }

    @Test
    fun exhaustedOverCapThrowsWithOfferedForUi() {
        val over = PlaybackModels.parseLadder(cdWatchOverCapModel())
        val ladder = StreamLadder(over.accepted, over.diag)
        val selected = StreamFailover.pick(
            renditions = ladder.renditions,
            maxQuality = 480,
            excludeKeys = emptySet(),
            allowAboveCap = false,
        )
        assertNull(selected)
        val ex = NoPlayableRenditionException(
            "没有可用的 ≤480p 片源（低清档编码不支持，已拒绝越级软解）",
            ladder.renditions,
            ladder.offeredQualities().sorted(),
        )
        assertEquals(listOf(360, 480, 720, 1080), ex.offeredQualities)
        assertEquals(
            listOf(480, 720, 1080),
            QualitySheetOptions.visibleOptions(ex.offeredQualities),
        )
    }
}
