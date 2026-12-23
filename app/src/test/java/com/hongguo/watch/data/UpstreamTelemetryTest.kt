// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import com.hongguo.watch.upstream.EmptyPlaybackResponseException
import com.hongguo.watch.upstream.PlaybackSourceException
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Test

class UpstreamTelemetryTest {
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
            "playback" to "video_model",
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
