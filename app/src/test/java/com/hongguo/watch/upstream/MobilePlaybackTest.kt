package com.hongguo.watch.upstream

import com.hongguo.watch.data.PlaybackRoutePreference
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePlaybackTest {
    @org.junit.Before
    @org.junit.After
    fun clearRouteHealth() = ApiHostHealth.playback.reset()

    private val device = mapOf("device_id" to "123456", "iid" to "654321", "cdid" to "test-device")

    private fun model(
        id: String = "123",
        typed: Boolean = false,
        stringModel: Boolean = false,
        videoTab: Boolean = false,
    ): String {
        val modelObj =
            """{"video_list":[{"video_meta":{"codec_type":"bytevc2","vwidth":720,"vheight":1280},"main_url":"https://example.org/unsupported"},{"video_meta":{"codec_type":"h264","vwidth":720,"vheight":1280},"main_url":"https://example.org/video"}]}"""
        val videoModel = if (stringModel) {
            "\"" + modelObj.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        } else {
            modelObj
        }
        val entries = """{"$id":{"video_model":$videoModel}}"""
        val data = when {
            videoTab -> """{"video_model_data":$entries}"""
            typed -> """{"1004":$entries}"""
            else -> entries
        }
        return """{"code":0,"data":$data}"""
    }

    private fun http(
        bodies: List<String>,
        statusCodes: List<Int> = emptyList(),
        inspect: (okhttp3.Request) -> Unit = {},
    ): OkHttpClient {
        val index = AtomicInteger(0)
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                inspect(chain.request())
                val responseIndex = index.getAndIncrement()
                val body = bodies.getOrElse(responseIndex) { bodies.last() }
                val status = statusCodes.getOrElse(responseIndex) { 200 }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message(if (status == 200) "OK" else "upstream failure")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()
    }

    private val passthroughSigner = MobilePlaybackSigner { url, _, _ -> MobileSignedRequest(url, emptyMap()) }

    @Test fun emptyMultiFirstAttemptsHealthySingleModelBeforeOtherCopies() {
        val seen = mutableListOf<String>()
        val selected = MobilePlayback.ladder(
            "123", device, http(listOf(overCapOnlyModel(typed = true),
                overCapOnlyModel(videoTab = true), "", inCapAvcModel())),
            passthroughSigner, 1000, preferMaxQuality = 480, onAttempt = { seen.add(it.route) },
        )
        assertEquals(listOf("preload", "video-tab", "primary-a", "video-model"), seen)
        assertEquals(480, selected.renditions.single().quality)
    }

    @Test fun emptySingleStillPermitsLaterUsableReplicaWithoutRepeatingTheSingle() {
        val seen = mutableListOf<String>()
        val selected = MobilePlayback.ladder(
            "123", device, http(listOf(overCapOnlyModel(typed = true),
                overCapOnlyModel(videoTab = true), "") + List(MobilePlayback.videoModelHosts().size) { "" } + inCapAvcModel()),
            passthroughSigner, 1000, preferMaxQuality = 480, onAttempt = { seen.add(it.route) },
        )
        assertEquals(listOf("preload", "video-tab", "primary-a", "video-model", "primary-b"), seen)
        assertEquals(480, selected.renditions.single().quality)
    }

    @Test fun coolingSingleIsNotMovedAheadOfOthers() {
        val seen = mutableListOf<String>()
        MobilePlayback.videoModelHosts().forEach { host ->
            repeat(2) { ApiHostHealth.playback.record(PlaybackEndpoint.SINGLE_MODEL.key(host), "empty") }
        }
        MobilePlayback.ladder("123", device, http(listOf(overCapOnlyModel(typed = true),
            overCapOnlyModel(videoTab = true), "", inCapAvcModel())), passthroughSigner, 1000,
            preferMaxQuality = 480, onAttempt = { seen.add(it.route) })
        assertEquals(listOf("preload", "video-tab", "primary-a", "primary-b"), seen)
    }

    @Test
    fun supportsBothLiveResponseShapesWithoutSelectingOtherEpisodes() {
        for (typed in listOf(false, true)) {
            for (stringModel in listOf(false, true)) {
                val rows = MobilePlayback.ladder(
                    "123",
                    device,
                    http(listOf(model(typed = typed, stringModel = stringModel))),
                    passthroughSigner,
                    1000,
                    PlaybackRoutePreference.PRIMARY,
                ).renditions
                assertEquals(1, rows.size)
                assertEquals(720, rows.single().quality)
                assertEquals("https://example.org/video", rows.single().url)
            }
        }
        assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf(model("456"))),
                passthroughSigner,
                1000,
                PlaybackRoutePreference.PRIMARY,
            )
        }
    }

    @Test
    fun repeatedEmptyPreloadsDeprioritizeHostButKeepManualSelection() {
        repeat(2) {
            val hits = mutableListOf<String>()
            MobilePlayback.ladder("123", device, http(listOf("", model(videoTab = true))) {
                hits += it.url.host
            }, passthroughSigner, 1000)
            assertEquals(MobilePlayback.preloadHost(), hits.first())
        }
        val hits = mutableListOf<String>()
        MobilePlayback.ladder("123", device, http(listOf(model(videoTab = true))) {
            hits += it.url.host
        }, passthroughSigner, 1000)
        assertEquals(UpstreamEndpoints.videoTabHost(), hits.first())
        MobilePlayback.ladder("123", device, http(listOf(model(typed = true))) {
            hits += it.url.host
        }, passthroughSigner, 1000, PlaybackRoutePreference.PRELOAD)
        assertEquals(MobilePlayback.preloadHost(), hits.last())
    }

    @Test
    fun oneHostServingMultipleEndpointsHasIndependentCooldowns() {
        val host = UpstreamEndpoints.videoTabHost()
        val health = ApiHostHealth.playback
        val tab = PlaybackEndpoint.VIDEO_TAB.key(host)
        val multi = PlaybackEndpoint.MULTI_MODEL.key(host)
        val preload = PlaybackEndpoint.PRELOAD.key(host)
        val single = PlaybackEndpoint.SINGLE_MODEL.key(host)
        val baseline = listOf(multi, tab, preload, single)
        repeat(2) {
            health.record(multi, "empty")
            health.record(tab, "none")
            health.record(preload, "none")
        }
        assertEquals(listOf(tab, preload, single, multi), health.ordered(baseline))
        health.record(multi, "none")
        assertEquals(baseline, health.ordered(baseline))
    }

    @Test
    fun repeatedMultiModelEmptiesBringSuccessfulSingleModelForward() {
        val routes = mutableListOf<String>()
        val firstBody = overCapOnlyModel(typed = true)
        val tabBody = overCapOnlyModel(videoTab = true)
        val bodies = listOf(firstBody, tabBody, "", inCapAvcModel())
        repeat(3) { round ->
            val requests = mutableListOf<String>()
            val inputs = if (round < 2) bodies else listOf(firstBody, tabBody, inCapAvcModel())
            val ladder = MobilePlayback.ladder("123", device, http(inputs) { requests += it.url.encodedPath },
                passthroughSigner, 1000, preferMaxQuality = 480, onRoute = { routes += it })
            assertEquals(480, ladder.renditions.single().quality)
            assertEquals(if (round < 2) 4 else 3, requests.size)
            assertTrue(requests.last().endsWith("/player/video_model/v1/"))
        }
        assertEquals(List(3) { "video-model" }, routes)
        var explicitHost = ""
        MobilePlayback.ladder("123", device, http(listOf(inCapAvcModel())) { explicitHost = it.url.host },
            passthroughSigner, 1000, PlaybackRoutePreference.PRIMARY_HL, preferMaxQuality = 480)
        assertEquals(MobilePlayback.modelHosts()[2], explicitHost)
    }

    @Test
    fun emptyModelResponseIsNotDiagnosedAsAnExplicitRateLimit() {
        val error = assertThrows(EmptyPlaybackResponseException::class.java) {
            MobilePlayback.ladder("123", device, http(listOf("")), passthroughSigner, 1000)
        }
        assertFalse(error.message.orEmpty().contains("限流"))
        assertFalse(PlaybackSourceException(PlaybackSourceException.Reason.NO_CONTENT, 204).message.orEmpty().contains("限流"))
        assertTrue(PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, 429).message.orEmpty().contains("频繁"))
    }

    @Test
    fun autoPrefersPreloadOnReadingHost() {
        val requests = mutableListOf<Pair<String, String>>()
        val rows = MobilePlayback.ladder(
            "123",
            device,
            http(listOf(model(typed = true))) { request ->
                requests += request.url.host to (request.url.encodedPath to request.method).toString()
                assertEquals(MobilePlayback.PRELOAD_HOST, request.url.host)
                assertEquals("/novel/player/multi_video_model/preload/v1", request.url.encodedPath)
                assertEquals("POST", request.method)
            },
            passthroughSigner,
            1000,
        ).renditions
        assertEquals(1, rows.size)
        assertEquals("https://example.org/video", rows.single().url)
        assertEquals(1, requests.size)
    }

    @Test
    fun emptyPreloadFallsBackToVideoTabThenOfficialV1() {
        val requests = mutableListOf<Pair<String, String>>()
        val hosts = MobilePlayback.modelHosts()
        val rows = MobilePlayback.ladder(
            "123",
            device,
            http(listOf("", "", model(typed = true))) { request ->
                requests += request.url.host to request.method
            },
            passthroughSigner,
            1000,
        ).renditions
        assertEquals(1, rows.size)
        assertEquals("https://example.org/video", rows.single().url)
        assertEquals(
            listOf(
                MobilePlayback.PRELOAD_HOST to "POST",
                "api5-normal-sinfonlineb.fqnovel.com" to "GET",
                hosts[0] to "POST",
            ),
            requests,
        )
    }

    @Test
    fun serverFailureAdvancesHostButAuthAndRateLimitDoNot() {
        val advancedHosts = mutableListOf<String>()
        MobilePlayback.ladder(
            "123",
            device,
            http(listOf("", "", model(typed = true)), listOf(503, 503, 200)) { request ->
                advancedHosts += request.url.host
            },
            passthroughSigner,
            1000,
        )
        // preload 503 鈫?video_tab 503 鈫?primary-a accepts typed model.
        assertTrue(advancedHosts.size >= 2)
        assertEquals(MobilePlayback.PRELOAD_HOST, advancedHosts.first())
        assertEquals(MobilePlayback.modelHosts().first(), advancedHosts.last())

        for (status in listOf(401, 403, 429)) {
            // Each status is an independent first request, unrelated to the 503 scenario.
            clearRouteHealth()
            val hosts = mutableListOf<String>()
            val error = assertThrows(PlaybackSourceException::class.java) {
                MobilePlayback.ladder(
                    "123",
                    device,
                    http(listOf(""), listOf(status)) { request -> hosts += request.url.host },
                    passthroughSigner,
                    1000,
                )
            }
            assertEquals(status, error.upstreamCode)
            assertEquals(listOf(MobilePlayback.PRELOAD_HOST), hosts)
        }
    }

    @Test
    fun allHostsEmptySurfacesAggregatedDiagnostic() {
        val hosts = MobilePlayback.modelHosts()
        val modelHosts = MobilePlayback.videoModelHosts()
        // preload + video_tab + primary hosts + video_model hosts
        val error = assertThrows(EmptyPlaybackResponseException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(List(1 + 1 + hosts.size + modelHosts.size) { "" }),
                passthroughSigner,
                1000,
            )
        }
        assertTrue(error.detail.orEmpty().contains("empty_hosts="))
        assertTrue(error.detail.orEmpty().contains("stage=video-model") || error.detail.orEmpty().contains("video_model="))
        assertTrue(error.detail.orEmpty().contains("stage=video-tab"))
        assertTrue(error.detail.orEmpty().contains("stage=preload"))
        assertTrue(error.allCompatibilityModelsEmpty)
    }

    @Test
    fun signsAndSendsIdenticalCompressedBytesWithMatchingIdentityAndDigest() {
        var signed: ByteArray? = null
        var url: String? = null
        val signing = MobilePlaybackSigner { target, bytes, identity ->
            assertEquals("123456", identity["device_id"])
            assertEquals("654321", identity["iid"])
            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, identity["version_code"])
            signed = requireNotNull(bytes).copyOf()
            url = target
            MobileSignedRequest(target, mapOf("X-Argus" to "test-signature"))
        }
        MobilePlayback.ladder(
            "123",
            device,
            http(listOf(model(typed = true))) { request ->
                val bytes = Buffer().apply { request.body!!.writeTo(this) }.readByteArray()
                org.junit.Assert.assertArrayEquals(signed, bytes)
                assertEquals(url, request.url.toString())
                assertEquals("/novel/player/multi_video_model/v1", request.url.encodedPath)
                assertEquals("123456", request.url.queryParameter("device_id"))
                assertEquals("654321", request.url.queryParameter("iid"))
                assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("version_code"))
                assertEquals(MobilePlayback.PLAYBACK_VERSION_NAME, request.url.queryParameter("version_name"))
                assertEquals("update_64", request.url.queryParameter("channel"))
                assertEquals("gzip", request.header("Content-Encoding"))
                assertEquals("test-signature", request.header("X-Argus"))
                assertTrue(request.header("User-Agent")!!.startsWith("com.phoenix.read/" + MobilePlayback.PLAYBACK_VERSION_CODE + " "))
                assertNull(request.header("Cookie"))
                assertEquals(
                    MessageDigest.getInstance("MD5").digest(bytes)
                        .joinToString("") { "%02X".format(it) },
                    request.header("x-ss-stub"),
                )
                val inflated = GZIPInputStream(bytes.inputStream()).reader().readText()
                assertTrue(inflated.contains("\"device_level\":1"))
                assertTrue(inflated.contains("\"1004\":[\"123\"]"))
                assertTrue(!inflated.contains("dr_scene"))
            },
            signing,
            1000,
            PlaybackRoutePreference.PRIMARY,
        )
    }

    @Test
    fun preloadRouteUsesReadingHostDeviceLevel2AndDrScene() {
        MobilePlayback.ladder(
            "123",
            device,
            http(listOf(model(typed = true))) { request ->
                assertEquals(MobilePlayback.PRELOAD_HOST, request.url.host)
                assertEquals("/novel/player/multi_video_model/preload/v1", request.url.encodedPath)
                assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("version_code"))
                assertEquals("update_64", request.url.queryParameter("channel"))
                val compressed = Buffer().apply { request.body!!.writeTo(this) }.readByteArray()
                val inflated = GZIPInputStream(compressed.inputStream()).reader().readText()
                assertTrue(inflated.contains("\"device_level\":2"))
                assertTrue(inflated.contains("\"dr_scene\":\"preload\""))
            },
            passthroughSigner,
            1000,
            PlaybackRoutePreference.PRELOAD,
        )
    }

    @Test
    fun registerCookiesAreAttachedOnOfficialPlayTransport() {
        val cookies = mapOf("install_id" to "654321", "store-region" to "cn", "ttreq" to "1")
        MobilePlayback.ladder(
            "123",
            device,
            http(listOf(model(typed = true))) { request ->
                assertEquals("install_id=654321; store-region=cn; ttreq=1", request.header("Cookie"))
                assertEquals("cn", request.header("x-tt-store-region"))
                assertEquals("did", request.header("x-tt-store-region-src"))
            },
            passthroughSigner,
            1000,
            PlaybackRoutePreference.PRELOAD,
            registerCookies = cookies,
        )
    }

    @Test
    fun sessionCookiesAreStrippedFromRegisterCookieJar() {
        val cookies = mapOf(
            "install_id" to "654321",
            "sessionid" to "account-session",
            "ttreq" to "1",
        )
        assertEquals(
            mapOf("install_id" to "654321", "ttreq" to "1"),
            MobilePlayback.sanitizeRegisterCookies(cookies),
        )
    }

    @Test
    fun emptyVideoTabThenOfficialHostsThenLegacyVideoModel() {
        val paths = mutableListOf<String>()
        var signedVideoModel = false
        var signedVideoTab = false
        var fallbackSuccessCount = 0
        val signer = MobilePlaybackSigner { target, body, profile ->
            when {
                target.contains("/novel/player/video_model/v1/") -> {
                    assertTrue(body != null && body.isNotEmpty())
                    assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, profile["version_code"])
                    assertEquals("123456", profile["device_id"])
                    signedVideoModel = true
                }
                target.contains("/reading/bookapi/video_tab/video_model/v1/") ||
                    target.contains("/reading/bookapi/video_tab/multi_video_model/v1/") -> {
                    assertNotNull(body)
                    assertTrue(body!!.isEmpty())
                    assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, profile["version_code"])
                    assertEquals(MobilePlayback.PLAYBACK_VERSION_NAME, profile["version_name"])
                    assertEquals("123456", profile["device_id"])
                    signedVideoTab = true
                }
            }
            MobileSignedRequest(target, mapOf("X-Test-Signature" to "signed"))
        }
        val hostEmpties = List(MobilePlayback.modelHosts().size) { "" }
        val modelEmpties = List(MobilePlayback.videoModelHosts().size) { "" }
        // preload empty + video_tab empty + primary hosts empty + video_model empties (last succeeds)
        val rows =
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf("", "") + hostEmpties + modelEmpties.dropLast(1) + model()) { request ->
                    paths += request.url.encodedPath
                    when (request.url.encodedPath) {
                        "/novel/player/video_model/v1/" -> {
                            assertEquals("POST", request.method)
                            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("version_code"))
                            assertEquals("signed", request.header("X-Test-Signature"))
                            val compressed = Buffer().apply { request.body!!.writeTo(this) }.readByteArray()
                            val payload = GZIPInputStream(compressed.inputStream()).reader().readText()
                            assertTrue(payload.contains("\"video_id\":\"123\""))
                            assertTrue(payload.contains("\"content_type\":1004"))
                            assertTrue(payload.contains("\"video_platform\":3"))
                        }
                        "/reading/bookapi/video_tab/video_model/v1/",
                        "/reading/bookapi/video_tab/multi_video_model/v1/" -> {
                            assertEquals("GET", request.method)
                            assertEquals(null, request.body)
                            assertEquals("123", request.url.queryParameter("video_id"))
                            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("version_code"))
                            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("manifest_version_code"))
                            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("update_version_code"))
                            assertTrue(request.header("User-Agent")!!.startsWith("com.phoenix.read/" + MobilePlayback.PLAYBACK_VERSION_CODE + " "))
                            assertEquals("signed", request.header("X-Test-Signature"))
                        }
                        "/novel/player/multi_video_model/v1" -> {
                            assertEquals("POST", request.method)
                            assertEquals(MobilePlayback.PLAYBACK_VERSION_CODE, request.url.queryParameter("version_code"))
                        }
                        "/novel/player/multi_video_model/preload/v1" -> {
                            assertEquals("POST", request.method)
                            assertEquals(MobilePlayback.PRELOAD_HOST, request.url.host)
                        }
                    }
                },
                signer,
                1000,
            ) { _ -> fallbackSuccessCount++ }.renditions
        assertEquals(1, rows.size)
        assertEquals("https://example.org/video", rows.single().url)
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.first())
        assertTrue(paths.any { it == "/reading/bookapi/video_tab/multi_video_model/v1/" })
        assertTrue(paths.any { it == "/novel/player/multi_video_model/v1" })
        assertTrue(paths.any { it == "/novel/player/video_model/v1/" })
        assertEquals("/novel/player/video_model/v1/", paths.last())
        assertTrue(signedVideoModel)
        assertTrue(signedVideoTab)
        assertEquals(1, fallbackSuccessCount)
    }

    @Test
    fun autoTriesPreloadFirstThenVideoTabAndSpareV1() {
        val paths = mutableListOf<String>()
        val emptyAfterPreload = 1 + MobilePlayback.modelHosts().size + MobilePlayback.videoModelHosts().size
        // preload empty 鈫?video_tab empty 鈫?primary hosts empty 鈫?video_model empties 鈫?last video_model ok
        val bodies = List(emptyAfterPreload) { "" } + model(typed = true, stringModel = true)
        val rows = MobilePlayback.ladder(
            "123",
            device,
            http(bodies) { request ->
                paths += request.url.encodedPath
                if (request.url.encodedPath == "/novel/player/multi_video_model/preload/v1") {
                    assertEquals("POST", request.method)
                    assertEquals(MobilePlayback.PRELOAD_HOST, request.url.host)
                    val compressed = Buffer().apply { request.body!!.writeTo(this) }.readByteArray()
                    val payload = GZIPInputStream(compressed.inputStream()).reader().readText()
                    assertTrue(payload.contains("\"dr_scene\":\"preload\""))
                    assertTrue(payload.contains("\"device_level\":2"))
                    assertTrue(payload.contains("\"1004\":[\"123\"]"))
                }
            },
            passthroughSigner,
            1000,
        ) { _ -> }
        assertEquals("https://example.org/video", rows.renditions.single().url)
        assertEquals(emptyAfterPreload + 1, paths.size)
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.first())
        assertTrue(paths.contains("/reading/bookapi/video_tab/multi_video_model/v1/"))
        assertTrue(paths.contains("/novel/player/multi_video_model/v1"))
        assertEquals("/novel/player/video_model/v1/", paths.last())
    }

    @Test
    fun temporaryFailureOnPreloadStillAllowsVideoTabAndPrimary() {
        val paths = mutableListOf<String>()
        // preload 503 鈫?video_tab empty 鈫?primary ok
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf("temporarily unavailable", "", model(typed = true)),
                listOf(503, 200, 200),
            ) { request -> paths += request.url.encodedPath },
            passthroughSigner,
            1000,
        )
        assertEquals("https://example.org/video", ladder.renditions.single().url)
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.first())
        assertTrue(paths.contains("/reading/bookapi/video_tab/multi_video_model/v1/"))
        assertEquals("/novel/player/multi_video_model/v1", paths.last())
    }

    @Test
    fun rateLimitOnPreloadDoesNotContinueLadder() {
        val paths = mutableListOf<String>()
        val error = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf(""), listOf(429)) { request -> paths += request.url.encodedPath },
                passthroughSigner,
                1000,
            )
        }
        assertEquals(429, error.upstreamCode)
        assertEquals(listOf("/novel/player/multi_video_model/preload/v1"), paths)
    }

    @Test
    fun fetchesAnEpisodeBoundFollowupOnceBeforeMovingToAnotherRoute() {
        val followupUrl = "https://${MobilePlayback.modelHosts().first()}/video/model/v1/?v=1"
        val stub =
            """{"code":0,"data":{"video_model_data":{"123":{"video_model":{"video_id":"media-123","fallback_api":"$followupUrl"}}}}}"""
        val emptyFollowup = """{"video_info":{"data":{"video_id":"media-123","video_list":[]}}}"""
        val paths = mutableListOf<String>()
        // Explicit VIDEO_TAB: after empty followup, retries alt host, then spare v1.
        val ladder = MobilePlayback.ladder(
            "123", device,
            http(listOf(stub, emptyFollowup, "", model(typed = true))) { paths += it.url.encodedPath },
            passthroughSigner, 1000, PlaybackRoutePreference.VIDEO_TAB,
        )
        assertEquals("https://example.org/video", ladder.renditions.single().url)
        assertEquals(
            listOf(
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/video/model/v1/",
                "/reading/bookapi/video_tab/video_model/v1/",
                "/novel/player/multi_video_model/preload/v1",
            ),
            paths,
        )
    }

    @Test
    fun keyedPrimaryAndVideoTabFollowTheExactFplayUrlForTheRequestedEpisode() {
        val url = "https://vas-lf-x.snssdk.com/video/fplay/1/1234ABcd5678ef00/123?v=%2Fa%2Bb&v=2"
        val entries = """{"123":{"video_model":{"video_id":"media-123","fallback_api":"$url"}}}"""
        val mediaUrl = "https://v1.qznovelvod.com/episode.mp4"
        val reply = """{"data":{"video_info":{"video_id":"media-123","video_list":[{"main_url":"$mediaUrl","codec_type":"h264"}]}}}"""
        val cases = listOf(
            Triple(PlaybackRoutePreference.PRIMARY, "/novel/player/multi_video_model/v1", """{"1004":$entries}"""),
            Triple(
                PlaybackRoutePreference.VIDEO_TAB,
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                """{"video_model_data":$entries}""",
            ),
        )
        for ((preference, firstPath, data) in cases) {
            val paths = mutableListOf<String>()
            val ladder = MobilePlayback.ladder(
                "123", device,
                http(listOf("""{"code":0,"data":$data}""", reply)) { request ->
                    paths += request.url.encodedPath
                    if (paths.size == 2) {
                        assertEquals("GET", request.method)
                        assertEquals(url, request.url.toString())
                    }
                },
                passthroughSigner, 1000, preference,
            )
            assertEquals(listOf(firstPath, "/video/fplay/1/1234ABcd5678ef00/123"), paths)
            assertEquals(mediaUrl, ladder.renditions.single().url)
            assertTrue(ladder.renditions.single().isCdnBackup)
        }
    }

    @Test
    fun unkeyedVideoTabModelNeverFollowsItEvenWhenTheUrlMatchesItsInternalId() {
        val url = "https://vas-lf-x.snssdk.com/video/fplay/1/1234ABcd5678ef00/media-123"
        val stub = """{"code":0,"data":{"video_model":{"video_id":"media-123","fallback_api":"$url"}}}"""
        val paths = mutableListOf<String>()
        val ladder = MobilePlayback.ladder(
            "123", device,
            http(listOf(stub, model(typed = true))) { paths += it.url.encodedPath },
            passthroughSigner, 1000, PlaybackRoutePreference.VIDEO_TAB,
        )
        assertEquals(
            listOf(
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/reading/bookapi/video_tab/video_model/v1/",
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/novel/player/multi_video_model/preload/v1",
            ),
            paths,
        )
        assertEquals("https://example.org/video", ladder.renditions.single().url)
    }

    @Test
    fun laterEmptyResponsesDoNotHideAnEarlierServiceFailure() {
        // preload 503, then video_tab + spare hosts empty 鈥?earlier 503 must surface.
        val afterPreload = 1 + MobilePlayback.modelHosts().size + MobilePlayback.videoModelHosts().size
        val paths = mutableListOf<String>()
        val statuses = listOf(503) + List(afterPreload) { 200 }
        val bodies = listOf("temporarily unavailable") + List(afterPreload) { "" }
        val error = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(bodies, statuses) { paths += it.url.encodedPath },
                passthroughSigner,
                1000,
            )
        }
        assertEquals(PlaybackSourceException.Reason.TEMPORARY_UNAVAILABLE, error.reason)
        assertEquals(503, error.upstreamCode)
        assertEquals(1 + afterPreload, paths.size)
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.first())
        val empty = error.suppressed.single() as EmptyPlaybackResponseException
        assertTrue(empty.allCompatibilityModelsEmpty)
        assertTrue(empty.detail.orEmpty().contains("stage=video-tab") || empty.detail.orEmpty().contains("stage=preload"))
    }

    @Test
    fun laterEmptyResponsesDoNotHideAnEarlierSocketTimeout() {
        val afterPreload = 1 + MobilePlayback.modelHosts().size + MobilePlayback.videoModelHosts().size
        var attempts = 0
        val error = assertThrows(SocketTimeoutException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(List(1 + afterPreload) { "" }) {
                    if (++attempts <= 1) throw SocketTimeoutException("upstream read timeout")
                },
                passthroughSigner,
                1000,
            )
        }
        assertEquals(1 + afterPreload, attempts)
        assertTrue((error.suppressed.single() as EmptyPlaybackResponseException).allCompatibilityModelsEmpty)
    }

    @Test(timeout = 8000)
    fun aHungPreloadCallIsCancelledAndVideoTabGetsTheNextAttempt() {
        val requests = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().method
            paths += chain.request().url.encodedPath
            if (requests.size == 1) {
                val stopWaitingAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < stopWaitingAt) {
                    Thread.sleep(10)
                }
                assertTrue("route deadline did not cancel the stalled call", chain.call().isCanceled())
                throw IOException("Canceled")
            }
            httpResponse(chain.request(), model(videoTab = true))
        }.build()
        val result = RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(12)) {
            MobilePlayback.ladder("123", device, client, passthroughSigner, 1000)
        }
        assertEquals(listOf("POST", "GET"), requests)
        assertEquals("/reading/bookapi/video_tab/multi_video_model/v1/", paths.last())
        assertEquals("https://example.org/video", result.renditions.single().url)
    }

    @Test
    fun lowRemainingBudgetStillReachesVideoTabPreference() {
        val methods = mutableListOf<String>()
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)) {
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf(model(videoTab = true))) { methods += it.method },
                passthroughSigner,
                1000,
                PlaybackRoutePreference.VIDEO_TAB,
            )
        }
        assertEquals(listOf("GET"), methods)
    }

    @Test
    fun lowRemainingBudgetStillHonorsAnExplicitFirstChoice() {
        val hosts = mutableListOf<String>()
        RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(2)) {
            MobilePlayback.ladder(
                "123", device, http(listOf(model(typed = true))) { hosts += it.url.host },
                passthroughSigner, 1000, PlaybackRoutePreference.PRIMARY_A,
            )
        }
        assertEquals(listOf(MobilePlayback.modelHosts()[1]), hosts)
    }

    @Test
    fun cancellingPlaybackDoesNotStartAnAlternateRequest() {
        val scope = RequestScope()
        var attempts = 0
        val client = http(listOf(model(videoTab = true))) {
            attempts++
            scope.cancel()
            throw InterruptedIOException("request cancelled while taking source")
        }
        assertThrows(InterruptedIOException::class.java) {
            scope.run { MobilePlayback.ladder("123", device, client, passthroughSigner, 1000) }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun routePreferenceSelectsThatExactHostOrInterfaceFirst() {
        val primaryPreferences = listOf(
            PlaybackRoutePreference.PRIMARY,
            PlaybackRoutePreference.PRIMARY_A,
            PlaybackRoutePreference.PRIMARY_HL,
            PlaybackRoutePreference.PRIMARY_LF,
        )
        for ((index, preference) in primaryPreferences.withIndex()) {
            val hosts = mutableListOf<String>()
            MobilePlayback.ladder(
                "123", device, http(listOf(model(typed = true))) { hosts += it.url.host },
                passthroughSigner, 1000, preference,
            )
            assertEquals(listOf(MobilePlayback.modelHosts()[index]), hosts)
        }
        val videoTab = mutableListOf<String>()
        MobilePlayback.ladder(
            "123", device, http(listOf(model(videoTab = true))) { videoTab += it.method },
            passthroughSigner, 1000, PlaybackRoutePreference.VIDEO_TAB,
        )
        assertEquals(listOf("GET"), videoTab)

        val preload = mutableListOf<String>()
        MobilePlayback.ladder(
            "123",
            device,
            // preload 404 鈫?video_tab empty 鈫?primary-a accepts typed model
            http(listOf("", "", model(typed = true)), listOf(404, 200, 200)) {
                preload += it.url.encodedPath
            },
            passthroughSigner, 1000, PlaybackRoutePreference.PRELOAD,
        )
        assertEquals(
            listOf(
                "/novel/player/multi_video_model/preload/v1",
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/novel/player/multi_video_model/v1",
            ),
            preload,
        )

        val videoModel = mutableListOf<String>()
        MobilePlayback.ladder(
            "123", device, http(listOf(model())) { videoModel += it.url.encodedPath },
            passthroughSigner, 1000, PlaybackRoutePreference.VIDEO_MODEL,
        )
        assertEquals(listOf("/novel/player/video_model/v1/"), videoModel)
    }

    @Test
    fun temporaryFailureOnVideoTabStillTriesOfficialPosts() {
        val methods = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val result = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    "temporarily unavailable",
                    "temporarily unavailable",
                    "temporarily unavailable",
                    model(typed = true),
                ),
                listOf(503, 503, 503, 200),
            ) {
                methods += it.method
                paths += it.url.encodedPath
            },
            passthroughSigner,
            1000,
            PlaybackRoutePreference.VIDEO_TAB,
        )
        assertEquals(listOf("GET", "GET", "GET", "POST"), methods)
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.last())
        assertEquals("https://example.org/video", result.renditions.single().url)
    }

    private fun httpResponse(request: okhttp3.Request, body: String) =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody())
            .build()

    @Test
    fun noContentAndUnusableModelTryAnAlternateEndpointWithDiagnostic() {
        val cases = listOf(
            Triple(204, "", "no_content"),
            Triple(200, " ", "no_content"),
            Triple(200, model("456"), "no_playable_source"),
            Triple(404, "not found", "http_rejected"),
        )
        for ((status, body, outcome) in cases) {
            val reports = mutableListOf<PlaybackRouteAttempt>()
            val methods = mutableListOf<String>()
            // Only NO_PLAYABLE_SOURCE retries video_tab alt bases; 204/404/blank stop the tab route.
            val retryTab = outcome == "no_playable_source"
            val bodies = if (retryTab) {
                listOf(body, body, body, model(typed = true))
            } else {
                listOf(body, model(typed = true))
            }
            val statuses = if (retryTab) listOf(status, status, status, 200) else listOf(status, 200)
            val ladder = MobilePlayback.ladder(
                "123",
                device,
                http(bodies, statuses) { methods += it.method },
                passthroughSigner,
                1000,
                PlaybackRoutePreference.VIDEO_TAB,
                onAttempt = { reports += it },
            )
            assertEquals("https://example.org/video", ladder.renditions.single().url)
            if (retryTab) {
                assertEquals(listOf("GET", "GET", "GET", "POST"), methods)
            } else {
                assertEquals(listOf("GET", "POST"), methods)
            }
            // After video_tab, next spare is preload (TV contour).
            assertEquals(listOf("video-tab", "preload"), reports.map { it.route })
            assertEquals(listOf(outcome, "ok"), reports.map { it.outcome })
            assertEquals(if (outcome == "no_playable_source") null else status, reports.first().code)
        }
    }

    @Test
    fun allNoContentStatusesDoNotMasqueradeAsEmpty200IdentityFailure() {
        val attempts = 1 + MobilePlayback.modelHosts().size + MobilePlayback.videoModelHosts().size + 1
        val failure = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123", device, http(List(attempts) { "" }, List(attempts) { 204 }),
                passthroughSigner, 1000,
            )
        }
        assertEquals(PlaybackSourceException.Reason.NO_CONTENT, failure.reason)
        assertEquals(204, failure.upstreamCode)
    }

    @Test
    fun emptyModelsAndUnusableVideoTabRetainDistinctDiagnosticCauses() {
        val cases = listOf(
            """{"code":0,"data":{"video_model_data":{}}}""" to
                PlaybackSourceException.ModelIssue.MODEL_MISSING,
            """{"code":0,"data":{"video_model_data":{"123":{"video_model":"not a model"}}}}""" to
                PlaybackSourceException.ModelIssue.MODEL_INVALID,
            """{"code":0,"data":{"video_model_data":{"123":{"video_model":{"video_list":[]}}}}}""" to
                PlaybackSourceException.ModelIssue.NO_RENDITIONS,
            """{"code":0,"data":{"video_model_data":{"123":{"video_model":{"video_list":[{"codec_type":"bytevc2"}]}}}}}""" to
                PlaybackSourceException.ModelIssue.UNUSABLE_RENDITIONS,
        )
        val expectedRoutes = listOf(
            "video-tab", "preload", "primary-a", "primary-b", "primary-hl", "primary-lf", "video-model",
        )
        val empties = List(1 + MobilePlayback.modelHosts().size + MobilePlayback.videoModelHosts().size) { "" }
        for ((videoTabBody, issue) in cases) {
            clearRouteHealth()
            val reports = mutableListOf<PlaybackRouteAttempt>()
            val error = assertThrows(PlaybackSourceException::class.java) {
                MobilePlayback.ladder(
                    "123",
                    device,
                    // All video_tab bases must see the unusable model (alt bases are retried).
                    http(listOf(videoTabBody, videoTabBody, videoTabBody) + empties),
                    passthroughSigner,
                    1000,
                    PlaybackRoutePreference.VIDEO_TAB,
                    onAttempt = { reports += it },
                )
            }
            assertEquals(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE, error.reason)
            assertEquals(issue, error.modelIssue)
            assertEquals(expectedRoutes, reports.map { it.route })
            assertEquals(
                listOf("no_playable_source", "empty", "empty", "empty", "empty", "empty", "empty"),
                reports.map { it.outcome },
            )
            assertEquals(issue, reports.single { it.route == "video-tab" }.modelIssue)
            assertEquals(6, reports.count { it.outcome == "empty" && it.code == 200 && it.modelIssue == null })
            assertTrue((error.suppressed.single() as EmptyPlaybackResponseException).allCompatibilityModelsEmpty)
        }
    }

    @Test
    fun malformedOrUnrecognizedBodyStopsWithoutRotating() {
        val paths = mutableListOf<String>()
        val failure = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123", device, http(listOf("<html>not a playback response</html>")) { paths += it.url.encodedPath },
                passthroughSigner, 1000,
            )
        }
        assertEquals(1, paths.size)
        assertEquals(PlaybackSourceException.Reason.INVALID_RESPONSE, failure.reason)
    }

    @Test
    fun rejectsBusinessErrorsAndOversizeResponse() {
        val error = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf("""{"code":110001}""")),
                passthroughSigner,
                1000,
            )
        }
        assertEquals(110001, error.upstreamCode)
        assertThrows(IOException::class.java) {
            MobilePlayback.ladder(
                "123",
                device,
                http(listOf(" ".repeat(2 * 1024 * 1024 + 1))),
                passthroughSigner,
                1000,
            )
        }
    }

    @Test
    fun rejectsEpisodeModelWithBusinessDenialEvenWhenItHasPlayableMedia() {
        for (videoTab in listOf(false, true)) {
            val requests = mutableListOf<String>()
            val denied = model(videoTab = videoTab)
                .replace("\"video_model\":{", "\"video_model\":{\"Code\":0,\"code\":110001,")
            val error = assertThrows(PlaybackSourceException::class.java) {
                MobilePlayback.ladder(
                    "123", device, http(listOf(denied)) { requests += it.url.encodedPath },
                    passthroughSigner, 1000,
                    preference = if (videoTab) PlaybackRoutePreference.VIDEO_TAB else PlaybackRoutePreference.PRIMARY,
                )
            }
            assertEquals(1, requests.size)
            assertEquals(PlaybackSourceException.Reason.REJECTED, error.reason)
            assertEquals(110001, error.upstreamCode)
        }
    }

    /** 璇婃柇褰㈡€侊細360/480 bytevc2 + 浠?1080 bytevc1 KEEP銆?*/
    private fun overCapOnlyModel(typed: Boolean = false, videoTab: Boolean = false): String {
        val list =
            """[{"video_meta":{"codec_type":"bytevc2","definition":"360p","vwidth":360,"vheight":640},"main_url":"https://example.org/360-bvc2"},""" +
                """{"video_meta":{"codec_type":"bytevc2","definition":"480p","vwidth":480,"vheight":854},"main_url":"https://example.org/480-bvc2"},""" +
                """{"video_meta":{"codec_type":"bytevc1","definition":"1080p","vwidth":1080,"vheight":1920},"main_url":"https://example.org/1080-hevc"}]"""
        val entries = """{"123":{"video_model":{"video_list":$list}}}"""
        val data = when {
            videoTab -> """{"video_model_data":$entries}"""
            typed -> """{"1004":$entries}"""
            else -> entries
        }
        return """{"code":0,"data":$data}"""
    }

    private fun inCapHevcModel(typed: Boolean = false, videoTab: Boolean = false): String {
        val list =
            """[{"video_meta":{"codec_type":"bytevc1","definition":"480p","vwidth":480,"vheight":854},"main_url":"https://example.org/480-hevc"}]"""
        val entries = """{"123":{"video_model":{"video_list":$list}}}"""
        val data = when {
            videoTab -> """{"video_model_data":$entries}"""
            typed -> """{"1004":$entries}"""
            else -> entries
        }
        return """{"code":0,"data":$data}"""
    }

    private fun inCapAvcModel(videoTab: Boolean = false): String {
        val list =
            """[{"video_meta":{"codec_type":"h264","definition":"480p","vwidth":480,"vheight":854},"main_url":"https://example.org/480-avc"}]"""
        val entries = """{"123":{"video_model":{"video_list":$list}}}"""
        val data = if (videoTab) """{"video_model_data":$entries}""" else entries
        return """{"code":0,"data":$data}"""
    }

    @Test
    fun preferAvcContinuesPastExactHevcToLaterRoute() {
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    inCapHevcModel(typed = true),
                    inCapAvcModel(videoTab = true),
                ),
            ),
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            preferAvc = true,
        )

        assertEquals("https://example.org/480-avc", ladder.renditions.single().url)
    }

    @Test
    fun verifiedHevcStopsAtOneRequestButColdOrFailedPlaybackStillLooksForAvc() {
        for (search in HevcSearch.entries) {
            var calls = 0
            val ladder = MobilePlayback.ladder(
                "123", device, http(listOf(inCapHevcModel())) { calls++ },
                passthroughSigner, 1000, preferMaxQuality = 480, hevcSearch = search,
            )
            val expectedCalls = when (search) {
                HevcSearch.VERIFIED -> 1
                HevcSearch.BRIEF -> 2
                HevcSearch.FULL -> 7
            }
            assertEquals(expectedCalls, calls)
            assertTrue(ladder.renditions.single().isHevc)
        }
    }

    @Test
    fun briefSearchGivesAvcOneChanceAndKeepsTheFirstHevcIfItTimesOut() {
        val avc = MobilePlayback.ladder(
            "123", device, http(listOf(inCapHevcModel(), inCapAvcModel(videoTab = true))),
            passthroughSigner, 1000, preferMaxQuality = 480, hevcSearch = HevcSearch.BRIEF,
        )
        assertTrue(avc.renditions.single().isAvc)
        val attempts = mutableListOf<PlaybackRouteAttempt>()
        val hevc = MobilePlayback.ladder(
            "123", device, http(listOf(inCapHevcModel())) {
                if (attempts.isNotEmpty()) throw SocketTimeoutException("test")
            },
            passthroughSigner, 1000, preferMaxQuality = 480, hevcSearch = HevcSearch.BRIEF,
            onAttempt = { attempts += it },
        )
        assertTrue(hevc.renditions.single().isHevc)
        assertEquals(listOf("hevc_ready", "timeout"), attempts.map { it.outcome })
    }

    @Test(timeout = 5000)
    fun briefSearchCancelsAHungSpareAndPreservesTheKnownCandidate() {
        val timeouts = mutableListOf<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val remaining = chain.call().timeout().deadlineNanoTime() - System.nanoTime()
            timeouts += TimeUnit.NANOSECONDS.toMillis(remaining)
            if (timeouts.size == 1) {
                httpResponse(chain.request(), inCapHevcModel())
            } else {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!chain.call().isCanceled() && System.nanoTime() < end) Thread.sleep(10L)
                assertTrue(chain.call().isCanceled())
                throw IOException("Canceled")
            }
        }.build()
        val result = MobilePlayback.ladder(
            "123", device, client, passthroughSigner, 1000,
            preferMaxQuality = 480, hevcSearch = HevcSearch.BRIEF,
        )
        assertEquals(2, timeouts.size)
        assertTrue(timeouts[1] in 1..800L)
        assertTrue(result.renditions.single().isHevc)
    }

    @Test
    fun verifiedHevcCannotOverrideQualityAvcOrAnExcludedSource() {
        val lowerAvc = translatedModel(listOf(360 to "avc", 480 to "hevc"))
        val rejected = StreamFailover.key("480p", "bytevc1", "https://example.org/480-hevc")
        fun check(first: String, avcOnly: Boolean = false, excluded: Set<String> = emptySet()) {
            var calls = 0
            val ladder = MobilePlayback.ladder(
                "123", device, http(listOf(first, inCapAvcModel(videoTab = true))) { calls++ },
                passthroughSigner, 1000, preferMaxQuality = 480, hevcSearch = HevcSearch.VERIFIED,
                avcOnly = avcOnly, excludeKeys = excluded,
            )
            assertEquals(2, calls)
            assertEquals("https://example.org/480-avc", ladder.renditions.single().url)
        }
        check(inCapHevcModel(), avcOnly = true)
        check(inCapHevcModel(), excluded = setOf(rejected))
        check(lowerAvc)
        check(translatedModel(listOf(360 to "hevc")))
        check(translatedModel(listOf(720 to "hevc")))
    }

    @Test
    fun avcOnlyContinuesPastHevcOnlyRouteToLaterRoute() {
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    inCapHevcModel(typed = true),
                    inCapAvcModel(videoTab = true),
                ),
            ),
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            avcOnly = true,
        )

        assertEquals("https://example.org/480-avc", ladder.renditions.single().url)
    }

    @Test
    fun excludedExactRenditionDoesNotStopRouteSearch() {
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    inCapAvcModel().replace("https://example.org/480-avc", "https://example.org/failed-480"),
                    inCapAvcModel(videoTab = true),
                ),
            ),
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            excludeKeys = setOf("480|h264|https://example.org/failed-480"),
        )

        assertEquals("https://example.org/480-avc", ladder.renditions.single().url)
    }

    @Test
    fun preferMaxQualitySkipsOverCapOnlySourceForNextRoute() {
        val outcomes = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    overCapOnlyModel(typed = true), // preload锛氫粎 1080 KEEP
                    inCapHevcModel(videoTab = true), // video_tab锛?80 HEVC
                ),
            ) { paths += it.url.encodedPath },
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            preferAvc = false,
            onAttempt = { outcomes += "${it.route}:${it.outcome}" },
        )
        assertTrue(ladder.hasPreferredPlayable(480))
        assertEquals(480, ladder.renditions.single().quality)
        assertEquals("https://example.org/480-hevc", ladder.renditions.single().url)
        // 鍚堝苟 preload 澹版槑妗ｏ紙鍚?bytevc2 DROP锛? video_tab 480
        assertTrue(ladder.offeredQualities().containsAll(setOf(360, 480, 1080)))
        assertTrue(outcomes.any { it == "preload:over_cap" })
        assertTrue(outcomes.any { it == "video-tab:ok" })
        assertEquals("/novel/player/multi_video_model/preload/v1", paths.first())
        assertTrue(paths.contains("/reading/bookapi/video_tab/multi_video_model/v1/"))
    }

    @Test
    fun preferMaxQualityContinuesPastPartialToExactBand() {
        // preload 鍙湁 360锛坧artial锛夛紝video_tab 鏈夌簿纭?480 鈫?搴斿榻愬畼鏂瑰垏鍒?480 婧?
        fun only360(typed: Boolean = false, videoTab: Boolean = false): String {
            val list =
                """[{"video_meta":{"codec_type":"bytevc1","definition":"360p","vwidth":360,"vheight":640},"main_url":"https://example.org/360-only"}]"""
            val entries = """{"123":{"video_model":{"video_list":$list}}}"""
            val data = when {
                videoTab -> """{"video_model_data":$entries}"""
                typed -> """{"1004":$entries}"""
                else -> entries
            }
            return """{"code":0,"data":$data}"""
        }
        val outcomes = mutableListOf<String>()
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            http(
                listOf(
                    only360(typed = true),
                    inCapHevcModel(videoTab = true),
                ),
            ),
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            preferAvc = false,
            onAttempt = { outcomes += "${it.route}:${it.outcome}" },
        )
        assertEquals(480, ladder.renditions.single().quality)
        assertTrue(outcomes.any { it == "preload:partial" })
        assertTrue(outcomes.any { it == "video-tab:ok" })
    }

    @Test
    fun preferMaxQualityReturnsOverCapAfterAllRoutesExhausted() {
        val outcomes = mutableListOf<String>()
        val ladder = MobilePlayback.ladder(
            "123",
            device,
            // 鍚勭嚎璺鐢ㄣ€屼粎 1080銆嶅搷搴旓紱绌峰敖鍚庡洖钀借闃舵
            http(listOf(overCapOnlyModel(typed = true))),
            passthroughSigner,
            1000,
            preferMaxQuality = 480,
            onAttempt = { outcomes += "${it.route}:${it.outcome}" },
        )
        assertFalse(ladder.hasPlayableAtOrBelow(480))
        assertEquals(1080, ladder.renditions.single().quality)
        assertTrue(outcomes.any { it.endsWith(":over_cap") })
        assertTrue(outcomes.none { it.endsWith(":ok") })
    }

    private fun translatedModel(codecs: List<Pair<Int, String>>): String {
        val entries = codecs.joinToString(",") { (quality, codec) ->
            """{"quality_desc":"${quality}p","codec_type":"$codec","main_url":"https://example.org/$quality-$codec"}"""
        }
        return """{"code":0,"data":{"123":{"video_model":{"video_list":[$entries]}}}}"""
    }

    private val softwareOnly = translatedModel(listOf(360, 480, 540, 720, 1080).map { it to "bytevc2" })

    @Test
    fun translatedArm64PrefersStandardCodecOnAnotherRoute() {
        val attempts = mutableListOf<PlaybackRouteAttempt>()
        val ladder = MobilePlayback.ladder(
            "123", device, http(listOf(softwareOnly, softwareOnly, inCapHevcModel())),
            passthroughSigner, 1000, preferMaxQuality = 480,
            byteVc2 = ByteVc2Policy.TRANSLATED_ARM64, onAttempt = { attempts += it },
        )
        assertEquals(listOf("deferred_bytevc2", "deferred_bytevc2", "ok"), attempts.map { it.outcome })
        assertEquals("bytevc1", ladder.renditions.single().codec)
        assertEquals(listOf(360, 480, 540, 720, 1080), ladder.offeredQualities().sorted())
    }

    @Test
    fun translatedFallbackSurvivesEveryRouteOfferingOnlyByteVc2() {
        for (cap in listOf(360, 480, 1080)) {
            val attempts = mutableListOf<PlaybackRouteAttempt>()
            val ladder = MobilePlayback.ladder(
                "123", device, http(listOf(softwareOnly)), passthroughSigner, 1000,
                preferMaxQuality = cap, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64,
                onAttempt = { attempts += it },
            )
            assertEquals(7, attempts.size)
            assertTrue(attempts.all { it.outcome == "deferred_bytevc2" })
            val chosen = ladder.select(cap, allowAboveCap = false)
            assertEquals(360, chosen?.quality)
            assertEquals("bytevc2", chosen?.codec)
            assertTrue(ladder.parseResult().summaryLine(cap, preferAvc = true, avcOnly = false)
                .contains("total=5 keep=1 drop=1 policyFiltered=3"))
        }
    }

    @Test
    fun translatedDeviceHandlesMixedCodecAndNeverPrefersAnOverCapStream() {
        val mixed = translatedModel(listOf(360 to "h264", 480 to "bytevc2", 1080 to "bytevc1"))
        val normal = MobilePlayback.ladder(
            "123", device, http(listOf(mixed)), passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64,
        )
        assertEquals("h264", normal.select(480, allowAboveCap = false)?.codec)
        val emergency = MobilePlayback.ladder(
            "123", device, http(listOf(overCapOnlyModel())), passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64,
        )
        assertEquals(360, emergency.select(480, allowAboveCap = false)?.quality)
    }

    @Test
    fun translatedFallbackSkipsFailuresAndDoesNotRelaxAnAvcOnlySession() {
        val rejected = StreamFailover.key("360p", "bytevc2", "https://example.org/360-bytevc2")
        val normal = MobilePlayback.ladder(
            "123", device, http(listOf(softwareOnly)), passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64, excludeKeys = setOf(rejected),
        )
        assertEquals(480, normal.renditions.single().quality)
        val avc = MobilePlayback.ladder(
            "123", device, http(listOf(softwareOnly, inCapAvcModel())), passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64, avcOnly = true,
        )
        assertTrue(avc.renditions.single().isAvc)
    }

    @Test
    fun pendingSoftwareFallbackCannotOverrideAnUpstreamRejection() {
        val error = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123", device, http(listOf(softwareOnly, ""), listOf(200, 403)), passthroughSigner, 1000,
                preferMaxQuality = 480, byteVc2 = ByteVc2Policy.TRANSLATED_ARM64,
            )
        }
        assertEquals(PlaybackSourceException.Reason.HTTP_REJECTED, error.reason)
        assertEquals(403, error.upstreamCode)
    }

    @Test
    fun arm32KeepsOnlyALightFallbackAndPrefersARegularSource() {
        fun fetch(vararg bodies: String, exclude: Set<String> = emptySet()) =
            MobilePlayback.ladder(
                "123", device, http(bodies.toList()), passthroughSigner, 1000, preferMaxQuality = 480,
                byteVc2 = ByteVc2Policy.ARM32, excludeKeys = exclude,
            )
        val fallback = fetch(softwareOnly)
        assertEquals(360, fallback.renditions.single().quality)
        assertEquals(3, fallback.diag.count { it.filterReason == "unsupported_bytevc2" })
        val failed = StreamFailover.key("360p", "bytevc2", "https://example.org/360-bytevc2")
        assertEquals(480, fetch(softwareOnly, exclude = setOf(failed)).renditions.single().quality)
        assertTrue(fetch(softwareOnly, inCapAvcModel(videoTab = true)).renditions.single().isAvc)
        assertTrue(fetch(softwareOnly, inCapHevcModel()).renditions.single().isHevc)
        val tooLarge = translatedModel(listOf(720 to "bytevc2", 1080 to "bytevc2"))
        assertThrows(PlaybackSourceException::class.java) { fetch(tooLarge) }
        assertFalse(ByteVc2Policy.ARM32.supportsSize(720, 1280))
        assertTrue(ByteVc2Policy.ARM32.supportsSize(854, 480))
        assertTrue(ByteVc2Policy.ARM32.supportsSize(480, 854))
        assertFalse(ByteVc2Policy.DISABLED.supportsSize(360, 640))
        assertFalse(ByteVc2Policy.DISABLED.supportsCache(0))
        assertTrue(ByteVc2Policy.ARM32.supportsCache(480))
        assertFalse(ByteVc2Policy.ARM32.supportsCache(540))
        assertTrue(ByteVc2Policy.ARM64.supportsCache(720))
    }

    @Test(timeout = 5000)
    fun arm32UsesItsInCapFallbackIfTheOuterBudgetEndsDuringAStalledSpare() {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (++requests == 1) {
                httpResponse(chain.request(), softwareOnly)
            } else {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!chain.call().isCanceled() && System.nanoTime() < end) Thread.sleep(10L)
                assertTrue(chain.call().isCanceled())
                throw InterruptedIOException("deadline")
            }
        }.build()
        val result = RequestScope.withDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600)) {
            MobilePlayback.ladder(
                "123", device, client, passthroughSigner, 1000,
                preference = PlaybackRoutePreference.PRELOAD, preferMaxQuality = 480,
                byteVc2 = ByteVc2Policy.ARM32,
            )
        }
        assertEquals(2, requests)
        assertEquals(360, result.renditions.single().quality)
    }

    @Test
    fun arm32KeepsSeparateBudgetForARegularSourceAndDoesNotMaskARejection() {
        val limits = mutableListOf<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            limits += TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().deadlineNanoTime() - System.nanoTime())
            httpResponse(chain.request(), softwareOnly)
        }.build()
        MobilePlayback.ladder(
            "123", device, client, passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.ARM32,
        )
        assertTrue(limits[1] in 1..1_250L)
        assertTrue(limits[2] in 1..2_500L)
        val rejection = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123", device, http(listOf(softwareOnly, ""), listOf(200, 403)),
                passthroughSigner, 1000, preferMaxQuality = 480, byteVc2 = ByteVc2Policy.ARM32,
            )
        }
        assertEquals(403, rejection.upstreamCode)
    }

    @Test
    fun nativeArm64StillUsesRequestedByteVc2QualityOnFirstRoute() {
        val attempts = mutableListOf<PlaybackRouteAttempt>()
        val ladder = MobilePlayback.ladder(
            "123", device, http(listOf(softwareOnly)), passthroughSigner, 1000,
            preferMaxQuality = 480, byteVc2 = ByteVc2Policy.ARM64, onAttempt = { attempts += it },
        )
        assertEquals("ok", attempts.single().outcome)
        assertEquals(480, ladder.select(480, allowAboveCap = false)?.quality)
        assertEquals(720, ladder.renditions.maxOf { it.quality })
    }

    @Test
    fun unsupportedCodecIsDiagnosableWithoutLeakingModelFields() {
        val attempts = mutableListOf<PlaybackRouteAttempt>()
        val error = assertThrows(PlaybackSourceException::class.java) {
            MobilePlayback.ladder(
                "123", device, http(listOf(softwareOnly)), passthroughSigner, 1000,
                preferMaxQuality = 1080, byteVc2 = ByteVc2Policy.DISABLED, onAttempt = { attempts += it },
            )
        }
        assertEquals(PlaybackSourceException.ModelIssue.UNUSABLE_RENDITIONS, error.modelIssue)
        assertTrue(error.message.orEmpty().contains("ByteVC2"))
        assertTrue(attempts.all { it.drops == RenditionDrops(5, 5, 0, 0) })
        assertFalse(attempts.toString().contains("example.org"))
    }

    @Test
    fun modelHostsPreferOfficialAThenFallbacks() {
        val hosts = MobilePlayback.modelHosts()
        assertEquals("api5-normal-sinfonlinea.fqnovel.com", hosts.first())
        assertTrue(hosts.contains("api5-normal-sinfonlineb.fqnovel.com"))
        assertEquals(hosts.distinct(), hosts)
    }

    @Test
    fun realSignedDemotedPathStillReplacesWithPlayerSigner() {
        val signed = MobilePlayback.realSigned(
            "https://example.org/path?aid=8662&_rticket=1000000",
            mapOf(
                "User-Agent" to "ua",
                "x-helios" to "placeholder",
                "x-medusa" to "placeholder",
                "x-argus" to "old",
            ),
            null,
        )
        assertEquals("ua", signed.headers["User-Agent"])
        assertNull(signed.headers["x-helios"])
        assertNull(signed.headers["x-medusa"])
        assertTrue(signed.headers["x-argus"].orEmpty().isNotEmpty())
        assertTrue(signed.headers["x-ladon"].orEmpty().isNotEmpty())
        assertTrue(signed.headers.containsKey("x-khronos"))
        assertTrue(signed.headers.containsKey("x-ss-req-ticket"))
    }

    @Test
    fun defaultSignerKeepsMedusaV5HeadersNotPlayerSigner() {
        assertEquals(369, V5Constants.field21)
        val query = linkedMapOf(
            "aid" to "8662",
            "version_code" to "74932",
            "version_name" to "7.4.9.32",
            "channel" to "update_64",
            "device_id" to "1",
            "iid" to "2",
            "cdid" to "3",
            "os_version" to "16",
            "device_type" to "25053RT47C",
            "_rticket" to "1000000",
        )
        val url = "https://reading.snssdk.com/novel/player/multi_video_model/preload/v1".toHttpUrl()
            .newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
            .toString()
        val signed = MobilePlayback.signer.sign(url, ByteArray(0), device)
        assertTrue(signed.headers["x-helios"].orEmpty().isNotEmpty())
        assertTrue(signed.headers["x-medusa"].orEmpty().isNotEmpty())
        assertTrue(signed.headers.containsKey("x-khronos"))
        assertNull(signed.headers["x-argus"])
        assertNull(signed.headers["x-ladon"])
        assertNull(signed.headers["x-gorgon"])
    }
}
