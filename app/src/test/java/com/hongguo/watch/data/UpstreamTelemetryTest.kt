// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.EmptyPlaybackResponseException
import com.hongguo.watch.upstream.PlaybackSourceException
import java.io.IOException
import java.net.SocketTimeoutException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class UpstreamTelemetryTest {
    @Test
    fun unavailableNarratorIsReportedButDoesNotSpendTheEmergencyRefresh() {
        for (route in listOf("audio_playinfo", "audio_playurl")) {
            for (code in listOf(101019, 101139)) {
                val item = JSONObject().put("code", code)
                val category = UpstreamTelemetryError.content(route, item)
                assertEquals("rejected", category)
                assertEquals(false, UpstreamTelemetryError.shouldRefreshContent(route, category, item))
                assertEquals(true, UpstreamTelemetryError.shouldRefreshContent("video_detail", category, item))
            }
        }
    }

    @Test
    fun narrationMismatchNeverMasksAuthOrRateLimits() {
        val route = "audio_playinfo"
        for (code in listOf(401, 403, 429, 123)) {
            val item = JSONObject().put("code", code).put("message", "NO_THIS_TONE")
            val category = UpstreamTelemetryError.content(route, item)
            assertEquals(code != 123, UpstreamTelemetryError.shouldRefreshContent(route, category, item))
        }
        assertEquals(true, UpstreamTelemetryError.shouldRefreshContent(route, "rejected", JSONObject().put("code", 123)))
        assertEquals(true, UpstreamTelemetryError.shouldRefreshContent(route, "schema_missing", JSONObject()))
        assertEquals(false, UpstreamTelemetryError.shouldRefreshContent(route, "none", JSONObject()))
    }

    @Test
    fun mapsUrlsToStableModulesAndRoutes() {
        assertEquals(
            "search" to "search",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v?x=1"),
        )
        assertEquals(
            "playback" to "video_tab",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/video_model/v1/?x=1"),
        )
        assertEquals(
            "playback" to "multi_video_model",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-a.fqnovel.com/novel/player/multi_video_model/v1"),
        )
        assertEquals(
            "series_detail" to "video_detail",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-c.fqnovel.com/novel/player/video_detail/v1/"),
        )
        assertEquals(
            "comments_reviews" to "novel_comment",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-a.fqnovel.com/reading/ugc/novel_comment/book/v1/"),
        )
        assertEquals(
            "audiobook" to "audio_playurl",
            UpstreamTelemetryRoutes.forUrl("https://api5-normal-a.fqnovel.com/reading/bookapi/audio/playurl/"),
        )
        assertEquals("other" to "other", UpstreamTelemetryRoutes.forUrl("https://example.com/whatever"))
        assertEquals("other" to "other", UpstreamTelemetryRoutes.forUrl("not a url"))
    }

    @Test
    fun endpointLabelsDoNotMergeDistinctPlaybackProtocols() {
        for ((path, label) in listOf(
            "novel/player/video_model/v1/" to "single_video_model",
            "novel/player/multi_video_model/v1/" to "multi_video_model",
            "novel/player/multi_video_model/preload/v1" to "preload",
            "reading/bookapi/video_tab/multi_video_model/v1/" to "video_tab",
        )) {
            assertEquals("playback" to label, UpstreamTelemetryRoutes.forUrl("https://example.org/$path?x=1"))
        }
        for ((code, label) in listOf(401 to "auth", 403 to "auth", 429 to "rate_limit", 204 to "rejected")) {
            val error = PlaybackSourceException(PlaybackSourceException.Reason.REJECTED, code)
            assertEquals(label, UpstreamTelemetryError.classify(error))
        }
    }

    @Test
    fun separateDetailAndAudioHealthAndClassifyTypedFailures() {
        val health = com.hongguo.watch.upstream.ApiHostHealth { 10L }
        val hosts = listOf("a", "b")
        fun key(route: String, host: String) = UpstreamTelemetryRoutes.contentKey(route, host)
        repeat(2) {
            health.record(key("video_detail", "a"), "schema_missing")
            health.record(key("audio_playinfo", "a"), "none")
        }
        assertEquals(hosts.reversed(), health.ordered(hosts) { key("video_detail", it) })
        assertEquals(hosts, health.ordered(hosts) { key("directory", it) })
        assertEquals(hosts, health.ordered(hosts) { key("audio_playinfo", it) })
        for ((code, expected) in listOf(403 to "auth", 429 to "rate_limit", 101000 to "rejected")) {
            assertEquals(expected, UpstreamTelemetryError.classify(ContentStatusException("any label", code, false)))
        }
        assertEquals("schema_invalid", UpstreamTelemetryError.classify(ContentStatusException("x", null, false)))
        assertEquals("schema_missing", UpstreamTelemetryError.classify(ContentStatusException("x", null, true)))
    }

    @Test
    fun classifiesFailuresWithoutLeakingText() {
        assertEquals("none", UpstreamTelemetryError.classify(null))
        assertEquals("empty", UpstreamTelemetryError.classify(EmptyPlaybackResponseException()))
        assertEquals("rate_limit", UpstreamTelemetryError.classify(IOException("HTTP 429")))
        assertEquals("cancelled", UpstreamTelemetryError.classify(IOException("请求已取消")))
        assertEquals("schema", UpstreamTelemetryError.classify(PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)))
        assertEquals("http_5xx", UpstreamTelemetryError.classify(PlaybackSourceException(PlaybackSourceException.Reason.TEMPORARY_UNAVAILABLE, 503)))
        assertEquals("timeout", UpstreamTelemetryError.classify(SocketTimeoutException("x")))
        assertEquals("network", UpstreamTelemetryError.classify(java.net.UnknownHostException("x")))
        assertEquals("network", UpstreamTelemetryError.classify(IOException("x")))
        assertEquals("auth", UpstreamTelemetryError.classify(IllegalStateException("HTTP 403")))
        assertEquals("rate_limit", UpstreamTelemetryError.classify(IllegalStateException("HTTP 429")))
        assertEquals("http_4xx", UpstreamTelemetryError.classify(IllegalStateException("HTTP 404")))
        assertEquals("http_5xx", UpstreamTelemetryError.classify(IllegalStateException("HTTP 502")))
        assertEquals("empty", UpstreamTelemetryError.classify(IllegalStateException("上游返回空响应")))
        assertEquals("schema", UpstreamTelemetryError.classify(IllegalStateException("JSON 解析失败")))
        assertEquals("other", UpstreamTelemetryError.classify(IllegalStateException("some detail")))
    }
}
