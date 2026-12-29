package com.hongguo.watch.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DetailRoutePlanTest {
    private fun runPlan(calls: MutableList<String>, ok: String, failure: String = "App 分集接口暂不可用（code=missing）"): String {
        fun attempt(key: String): String {
            calls.add(key)
            if (key != ok) error(failure)
            return key
        }
        return DetailRoutePlan.resolve(listOf("a", "a", "b", "c", "d"), {}, ::attempt,
            { attempt("directory") }, { attempt("legacy") }).value
    }

    @Test fun stopsWhenAUsableResultArrives() {
        val order = listOf("a", "directory", "b", "c", "d", "legacy")
        for (ok in order) {
            val calls = mutableListOf<String>()
            assertEquals(ok, runPlan(calls, ok))
            assertEquals(order.take(order.indexOf(ok) + 1), calls)
        }
    }

    @Test fun aRetiredPathTriesAnIndependentDirectoryBeforeMoreCopies() {
        for (err in listOf("HTTP 404", "HTTP 405", "App 分集接口暂不可用（code=missing）")) {
            val calls = mutableListOf<String>()
            assertEquals("directory", runPlan(calls, "directory", err))
            assertEquals(listOf("a", "directory"), calls)
        }
    }

    @Test fun transientErrorsKeepASecondPrimaryAndOnlyOneDirectoryAttempt() {
        val calls = mutableListOf<String>()
        assertEquals("c", runPlan(calls, "c", "HTTP 503"))
        assertEquals(listOf("a", "b", "directory", "c"), calls)
    }

    @Test fun primaryAfterFailedDirectoryDoesNotReopenTheSameDirectory() {
        var count = 0
        val result = DetailRoutePlan.resolve(listOf("a", "b", "c"), {},
            { host -> if (host == "c") host else error("无 video_data") },
            { count++; error("目录无响应") }, { error("unexpected") })
        assertEquals(1, count)
        assertTrue(result.triedDirectory)
        assertFalse(result.usedFallback)
    }

    @Test fun neverRetriesExplicitDenials() {
        for (err in listOf("HTTP 401", "HTTP 429", "HTTP 403", "App 分集接口暂不可用（code=429）")) {
            val calls = mutableListOf<String>()
            assertThrows(IllegalStateException::class.java) { runPlan(calls, "b", err) }
            assertEquals(listOf("a"), calls)
        }
    }

    @Test fun denialFromDirectoryStopsFurtherReplicas() {
        val calls = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            DetailRoutePlan.resolve<String>(listOf("a", "b", "c"), {},
                { host -> calls += host; error("上游返回空响应") },
                { calls += "directory"; error("目录接口暂不可用（code=429）") },
                { calls += "legacy"; error("unexpected") })
        }
        assertEquals(listOf("a", "b", "directory"), calls)
    }

    @Test fun distinguishAudioAndDetailFailures() {
        assertEquals("schema_missing", UpstreamTelemetryError.classify(IllegalStateException("App 分集接口暂不可用（code=missing）")))
        fun audio(json: String) = UpstreamTelemetryError.content("audio_playinfo", JSONObject(json))
        assertEquals("none", audio("""{"code":0,"data":[{"main_url":"https://example.org/a"}]}"""))
        assertEquals("none", audio("""{"code":0,"data":{"backup_url":"https://example.org/a"}}"""))
        assertEquals("empty", audio("""{"data":[]}"""))
        assertEquals("no_source", audio("""{"data":{}}"""))
        assertEquals("rejected", audio("""{"code":101019}"""))
        assertEquals("no_source", audio("""{"code":0,"data":{"main_url":null}}"""))
        assertEquals("auth", UpstreamTelemetryError.classify(IllegalStateException("multi-detail（code=403）")))
        assertEquals("rate_limit", UpstreamTelemetryError.classify(IllegalStateException("目录接口暂不可用（code=429）")))
        assertEquals("timeout", UpstreamTelemetryError.classify(java.io.InterruptedIOException("播放取流超时")))
        assertEquals("empty", UpstreamTelemetryError.content("directory", JSONObject("""{"code":0,"data":{"item_list":[]}}""")))
        assertEquals("schema_missing", UpstreamTelemetryError.content("directory", JSONObject("""{"code":0,"data":{}}""")))
    }
}
