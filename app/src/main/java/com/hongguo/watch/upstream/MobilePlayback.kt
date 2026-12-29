// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import com.hongguo.watch.data.PlaybackRoutePreference
import com.hongguo.watch.data.UpstreamEmergencyRefresh
import com.hongguo.watch.data.UpstreamTelemetry
import com.hongguo.watch.data.UpstreamTelemetryError
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** How long to keep looking for AVC once the exact HEVC target is usable. */
enum class HevcSearch { FULL, BRIEF, VERIFIED }

/** Signing returns the final URL because ticket selection may adjust `_rticket`. */
internal data class MobileSignedRequest(val url: String, val headers: Map<String, String>)

internal fun interface MobilePlaybackSigner {
    fun sign(url: String, body: ByteArray?, device: Map<String, String>): MobileSignedRequest
}

/** Safe for diagnostic uploads: no request URLs, identifiers, or upstream response body. */
internal data class PlaybackRouteAttempt(
    val route: String,
    val outcome: String,
    val elapsedMs: Long,
    val remainingMs: Long?,
    val code: Int? = null,
    val modelIssue: PlaybackSourceException.ModelIssue? = null,
    val drops: RenditionDrops? = null,
)

/**
 * The same host can serve several independently healthy APIs. Keep only fixed labels
 * in telemetry and in the in-memory cooldown key, never an episode ID or full URL.
 */
internal enum class PlaybackEndpoint(val label: String) {
    PRELOAD("preload"),
    VIDEO_TAB("video_tab"),
    MULTI_MODEL("multi_video_model"),
    SINGLE_MODEL("single_video_model");

    fun key(host: String) = "$label@$host"
}

/** Use the installed playback profile or the APK baseline. An empty 200 is not proof of rate limiting. */
internal object MobilePlayback {
    private const val MULTI_EMPTY_SINGLE_OK = "multi_empty_single_ok"
    private const val AVC_PROBE_MS = 800L
    private const val ARM32_BACKUP_SEARCH_MS = 4_000L
    private val v5Signer = Signer(mobileV5 = true)

    /**
     * Default signer: pure Kotlin Medusa V5 (TV 0.16.15+). Keeps Khronos/Helios/Medusa;
     * does **not** replace them with Argus/Ladon [PlayerSigner] (that path empty-200s).
     */
    val signer = MobilePlaybackSigner { url, body, _ ->
        val parsed = url.toHttpUrl()
        val values = parsed.queryParameterNames.associateWith { parsed.queryParameter(it)!! }
        val now = values.getValue("_rticket").toLong()
        val signed =
            v5Signer.signPlayback(parsed.newBuilder().query(null).build().toString(), values, body, now)
        MobileSignedRequest(signed.url, signed.headers)
    }

    /** Playback keeps an independent remotely configurable version. */
    internal val PLAYBACK_VERSION_CODE: String
        get() = ContentProfile.PLAYBACK.current().versionCode
    internal val PLAYBACK_VERSION_NAME: String
        get() = ContentProfile.PLAYBACK.current().versionName
    private val VERSION_CODE: String
        get() = PLAYBACK_VERSION_CODE
    private val VERSION_NAME: String
        get() = PLAYBACK_VERSION_NAME
    private val PLAYBACK_UA: String
        get() =
        "com.phoenix.read/$VERSION_CODE (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    private val TAB_UA: String
        get() =
        "com.phoenix.read/$VERSION_CODE (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)"

    /** TV current primary model host for preload/v1. Proxy: `PROXY_PRELOAD_HOST`. */
    internal const val PRELOAD_HOST = UpstreamEndpoints.DEFAULT_PRELOAD_HOST

    internal fun preloadHost(): String = UpstreamEndpoints.preloadHost()

    private val PLACEHOLDER_HEADERS = setOf(
        "x-gorgon", "x-helios", "x-medusa", "x-argus", "x-ladon", "x-khronos",
        "x-ss-stub", "x-ss-req-ticket", "x-medias", "x-tt-dt",
    )

    /**
     * Demoted: replace V5 headers with PlayerSigner Argus/Ladon.
     * Kept for diagnostics / optional proxy fallbacks; **not** used by [signer].
     */
    internal fun realSigned(
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): MobileSignedRequest {
        val kept = headers.filterKeys { it.lowercase(Locale.ROOT) !in PLACEHOLDER_HEADERS }
        val query = url.substringAfter('?', "")
        val ticket = query.split('&')
            .firstOrNull { it.startsWith("_rticket=") }
            ?.substringAfter('=')
            ?.toLongOrNull()
        val real = if (ticket != null) {
            PlayerSigner.headers(query, body, ts = ticket / 1000, ticket = ticket)
        } else {
            PlayerSigner.headers(query, body)
        }
        return MobileSignedRequest(url, kept + real)
    }

    private enum class Route(
        val preference: PlaybackRoutePreference,
        val tag: String,
        val timeoutMs: Long,
        val hostIndex: Int? = null,
    ) {
        // TV current primary: POST preload/v1 on reading.snssdk.com.
        PRELOAD(PlaybackRoutePreference.PRELOAD, "preload", 2500),
        VIDEO_TAB(PlaybackRoutePreference.VIDEO_TAB, "video-tab", 3000),
        // Spare POST v1 hosts (no /player/, no dr_scene) — a→b→hl→lf.
        PRIMARY(PlaybackRoutePreference.PRIMARY, "primary-a", 2500, 0),
        PRIMARY_B(PlaybackRoutePreference.PRIMARY_A, "primary-b", 1250, 1),
        PRIMARY_HL(PlaybackRoutePreference.PRIMARY_HL, "primary-hl", 1250, 2),
        PRIMARY_LF(PlaybackRoutePreference.PRIMARY_LF, "primary-lf", 1250, 3),
        // Normally last. A healthy single-model fallback precedes cooling replicas.
        VIDEO_MODEL(PlaybackRoutePreference.VIDEO_MODEL, "video-model", 2000),
    }

    internal fun modelHosts() = UpstreamEndpoints.modelHosts()

    internal fun videoModelHosts() = UpstreamEndpoints.videoModelHosts()

    /**
     * @param preferMaxQuality >0 时：某线路 KEEP 档全高于该上限（例如只剩 1080 HEVC、
     *   低清 bytevc2 已 DROP）则继续换其它线路/源，直到拿到 ≤上限可播档；
     *   穷尽后仍没有，才回落返回「仅更高 rung」的阶梯供上层决定是否越级/失败。
     */
    fun ladder(
        id: String,
        device: Map<String, String>,
        http: OkHttpClient,
        signer: MobilePlaybackSigner,
        now: Long,
        preference: PlaybackRoutePreference = PlaybackRoutePreference.AUTO,
        registerCookies: Map<String, String> = emptyMap(),
        preferMaxQuality: Int = 0,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
        byteVc2: ByteVc2Policy = ByteVc2Policy.DISABLED,
        hevcSearch: HevcSearch = HevcSearch.FULL,
        onAttempt: (PlaybackRouteAttempt) -> Unit = {},
        onRoute: (String) -> Unit = {},
    ): StreamLadder {
        require(id.matches(Regex("[0-9]{1,30}")))
        RequestScope.ensureWithinDeadline()
        val cookies = sanitizeRegisterCookies(registerCookies)
        val hosts = modelHosts()
        val generation = UpstreamRoutes.generation()
        val autoSearch = preference == PlaybackRoutePreference.AUTO && preferMaxQuality > 0
        val routes = Route.entries.filter { it.hostIndex == null || it.hostIndex in hosts.indices }.toMutableList()
        val videoHosts = ApiHostHealth.playback.ordered(videoModelHosts(), PlaybackEndpoint.SINGLE_MODEL::key)
        fun singleAvailable() = !ApiHostHealth.playback.cooling(PlaybackEndpoint.SINGLE_MODEL.key(videoHosts.first()))
        // 两次实测多集空返回、单集成功后，下一集先问单集接口。沿用既有冷却时长，
        // 只改变尝试顺序，下一次配置更新、冷却到期或多集再次成功即可复原。
        if (autoSearch && ApiHostHealth.playback.cooling(MULTI_EMPTY_SINGLE_OK) && singleAvailable()) {
            val multi = routes.indexOfFirst { it.hostIndex != null }
            if (multi >= 0 && routes.remove(Route.VIDEO_MODEL)) routes.add(multi, Route.VIDEO_MODEL)
        }
        val tabBases = ApiHostHealth.playback.ordered(UpstreamEndpoints.videoTabBases().distinct()) {
            PlaybackEndpoint.VIDEO_TAB.key(it.toHttpUrl().host)
        }
        val preload = preloadHost()
        val tabHost = tabBases.first().toHttpUrl().host
        val pending = ArrayDeque(ApiHostHealth.playback.ordered(routes) { route ->
            when (route) {
                Route.PRELOAD -> PlaybackEndpoint.PRELOAD.key(preload)
                Route.VIDEO_TAB -> PlaybackEndpoint.VIDEO_TAB.key(tabHost)
                Route.VIDEO_MODEL -> PlaybackEndpoint.SINGLE_MODEL.key(videoHosts.first())
                else -> PlaybackEndpoint.MULTI_MODEL.key(hosts[requireNotNull(route.hostIndex)])
            }
        })
        val preferred = Route.entries.firstOrNull { it.preference == preference }
        if (preferred != null && preference != PlaybackRoutePreference.AUTO && pending.remove(preferred)) {
            pending.addFirst(preferred)
        }
        var lastTransient: IOException? = null
        val emptyRoutes = linkedMapOf<Route, EmptyPlaybackResponseException>()
        var followupAvailable = true
        val claimFollowup = {
            followupAvailable.also { followupAvailable = false }
        }
        var attempt = 0
        var avcProbeDeadline: Long? = null
        var softwareSearchDeadline: Long? = null
        var probeAttempted = false
        var overCapFallback: Pair<Route, StreamLadder>? = null
        /** 有 ≤cap 可播但未命中目标档：继续换源，保留目前最好的阶梯。 */
        var partialFallback: Pair<Route, StreamLadder>? = null
        // ARM32 和转译软解开销较高。只在普通编码均不可用时采用本集最低负载的可播档。
        val deferByteVc2 = byteVc2.fallbackOnly && !avcOnly && preferMaxQuality > 0
        var softwareFallback: Pair<Route, StreamLadder>? = null
        /** 策略过滤后没有候选时保留原阶梯，让上层返回具体的无可播档错误。 */
        var policyFallback: Pair<Route, StreamLadder>? = null
        /** 各线路声明过的 definition（含 bytevc2 DROP），供面板「有档才显示」。 */
        val offeredAcc = linkedSetOf<Int>()
        fun rememberOffered(ladder: StreamLadder) {
            offeredAcc += ladder.offeredQualities()
        }
        fun finish(route: Route, ladder: StreamLadder): StreamLadder {
            rememberOffered(ladder)
            if (autoSearch) {
                if (route.hostIndex != null) ApiHostHealth.playback.record(MULTI_EMPTY_SINGLE_OK, "none", generation)
                else if (route == Route.VIDEO_MODEL && emptyRoutes.keys.any { it.hostIndex != null }) {
                    ApiHostHealth.playback.record(MULTI_EMPTY_SINGLE_OK, "empty", generation)
                }
            }
            onRoute(route.tag)
            return ladder.withExtraOffered(offeredAcc)
        }
        fun report(
            route: Route,
            outcome: String,
            start: Long,
            code: Int? = null,
            modelIssue: PlaybackSourceException.ModelIssue? = null,
            drops: RenditionDrops? = null,
        ) {
            val finished = System.nanoTime()
            val remaining = RequestScope.remainingNanos(finished)
            onAttempt(
                PlaybackRouteAttempt(
                    route.tag,
                    outcome,
                    TimeUnit.NANOSECONDS.toMillis(finished - start),
                    remaining.takeUnless { it == Long.MAX_VALUE }
                        ?.let { TimeUnit.NANOSECONDS.toMillis(it.coerceAtLeast(0)) },
                    code,
                    modelIssue,
                    drops,
                ),
            )
        }
        fun eligibleRenditions(ladder: StreamLadder): List<Rendition> =
            ladder.renditions.filter {
                StreamFailover.key(it) !in excludeKeys && (!avcOnly || it.isAvc)
            }
        fun selectCandidate(ladder: StreamLadder, allowAboveCap: Boolean): Rendition? {
            val pool = eligibleRenditions(ladder)
            if (pool.isEmpty()) return null
            return StreamLadder(pool).select(
                maxQuality = preferMaxQuality,
                preferAvc = preferAvc,
                avcOnly = avcOnly,
                allowAboveCap = allowAboveCap,
            )
        }
        fun exactHevc(ladder: StreamLadder): Rendition? {
            if (avcOnly || !preferAvc || hevcSearch == HevcSearch.FULL || excludeKeys.isNotEmpty()) return null
            // Use the same pick as playback. Lower AVC rungs, excluded URLs and
            // forced-AVC recovery must not inadvertently take the shortcut.
            return selectCandidate(ladder, allowAboveCap = false)
                ?.takeIf { it.isHevc && it.quality == preferMaxQuality }
        }
        fun preferredCandidate(ladder: StreamLadder): Rendition? {
            val preferAvcForTarget = preferAvc || avcOnly
            val exact = eligibleRenditions(ladder)
                .asSequence()
                .filter { it.quality in StreamLadder.preferredQualityBand(preferMaxQuality) }
                .toList()
            if (hevcSearch == HevcSearch.VERIFIED) exactHevc(ladder)?.let { return it }
            val hasExactAvc = exact.any { it.isAvc }
            return exact.asSequence()
                .filter {
                    !preferAvcForTarget || it.isAvc ||
                        (byteVc2 == ByteVc2Policy.TRANSLATED_ARM64 && deferByteVc2 && it.isHevc) ||
                        (byteVc2 != ByteVc2Policy.DISABLED && !avcOnly && !hasExactAvc && CodecLabels.isByteVc2(it.codec))
                }
                .maxWithOrNull(
                    compareBy<Rendition> { it.quality }.thenBy { if (it.isAvc) 1 else 0 },
                )
        }
        fun compareCandidateQuality(
            left: Rendition,
            right: Rendition,
            allowAboveCap: Boolean,
        ): Int {
            val codecOrder: (Rendition) -> Int = { if (it.isAvc) 1 else 0 }
            val qualityOrder: (Rendition) -> Int = {
                if (allowAboveCap) -it.quality else it.quality
            }
            return if (preferAvc || avcOnly) {
                compareValuesBy(left, right, codecOrder, qualityOrder)
            } else {
                compareValuesBy(left, right, qualityOrder, codecOrder)
            }
        }
        fun recordFallback(
            current: Pair<Route, StreamLadder>?,
            route: Route,
            ladder: StreamLadder,
            allowAboveCap: Boolean,
        ): Pair<Route, StreamLadder> {
            val candidate = selectCandidate(ladder, allowAboveCap) ?: return current ?: (route to ladder)
            val previous = current?.let { selectCandidate(it.second, allowAboveCap) }
            return if (
                previous == null ||
                compareCandidateQuality(candidate, previous, allowAboveCap) > 0
            ) {
                route to ladder
            } else {
                current
            }
        }
        while (pending.isNotEmpty()) {
            RequestScope.ensureActive()
            if (RequestScope.remainingNanos() <= 0L) break
            val start = System.nanoTime()
            val searchEnd = minOf(avcProbeDeadline ?: Long.MAX_VALUE, softwareSearchDeadline ?: Long.MAX_VALUE)
            if (probeAttempted || start >= searchEnd) break
            val route = pending.removeFirst()
            val remaining = RequestScope.remainingNanos(start)
            val firstChoice = route == preferred && attempt == 0
            // Prefer video_tab on AUTO: do not starve it by reserving POST backup budget first.
            val reserve = when {
                route == Route.VIDEO_TAB -> 0L
                route != Route.VIDEO_MODEL && (Route.PRIMARY in pending || Route.VIDEO_TAB in pending) -> {
                    val backupBudget = TimeUnit.MILLISECONDS.toNanos(UpstreamLimits.playbackMs(Route.PRIMARY.timeoutMs) + 100)
                    if (firstChoice) minOf(backupBudget, remaining / 2) else backupBudget
                }
                else -> 0L
            }
            val attemptMs = when {
                firstChoice && route.hostIndex != null -> Route.PRIMARY.timeoutMs
                // Reserve time for a standard model host if video-tab is stuck.
                route == Route.VIDEO_TAB && softwareSearchDeadline != null -> 1_250L
                else -> route.timeoutMs
            }
            val budget = minOf(TimeUnit.MILLISECONDS.toNanos(UpstreamLimits.playbackMs(attemptMs)), remaining - reserve)
            if (budget <= 0L) {
                report(route, "budget", start)
                if (lastTransient == null) lastTransient = PlaybackRouteTimeoutException()
                continue
            }
            val routeDeadline = minOf(start + budget, searchEnd)
            probeAttempted = avcProbeDeadline != null
            val ticket = now + attempt++
            try {
                val source = when (route) {
                    Route.VIDEO_TAB ->
                        ladderOnVideoTab(
                            id, device, http, signer, ticket, routeDeadline, claimFollowup, cookies,
                            tabBases,
                            byteVc2,
                        )
                    Route.VIDEO_MODEL ->
                        ladderOnVideoModel(
                            id, device, http, signer, ticket, routeDeadline, claimFollowup, cookies,
                            videoHosts,
                            byteVc2,
                        )
                    Route.PRELOAD ->
                        ladderOnHost(
                            host = preload,
                            id = id,
                            device = device,
                            http = http,
                            signer = signer,
                            now = ticket,
                            routeDeadline = routeDeadline,
                            preload = true,
                            claimFollowup = claimFollowup,
                            registerCookies = cookies,
                            byteVc2 = byteVc2,
                        )
                    else ->
                        ladderOnHost(
                            host = hosts[route.hostIndex ?: 0],
                            id = id,
                            device = device,
                            http = http,
                            signer = signer,
                            now = ticket,
                            routeDeadline = routeDeadline,
                            preload = false,
                            claimFollowup = claimFollowup,
                            registerCookies = cookies,
                            byteVc2 = byteVc2,
                        )
                }
                rememberOffered(source)
                val ladder = if (deferByteVc2 && source.renditions.any { CodecLabels.isByteVc2(it.codec) }) {
                    val (software, regular) = source.renditions.partition { CodecLabels.isByteVc2(it.codec) }
                    val lightest = software.asSequence()
                        .filter { it.quality in 1..preferMaxQuality && StreamFailover.key(it) !in excludeKeys }
                        .minByOrNull { it.quality }
                    if (lightest != null) {
                        // Once a low-load in-cap fallback exists, a slow network should
                        // not leave an ARM32 watch waiting out the entire 12 s budget.
                        if (byteVc2 == ByteVc2Policy.ARM32 && softwareSearchDeadline == null) {
                            softwareSearchDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ARM32_BACKUP_SEARCH_MS)
                        }
                        val previous = softwareFallback?.second?.renditions?.single()
                        if (previous == null || lightest.quality < previous.quality) {
                            softwareFallback = route to StreamLadder(listOf(lightest), source.diag)
                        }
                        if (regular.isEmpty()) {
                            report(route, "deferred_bytevc2", start, 200)
                            continue
                        }
                    }
                    // 同一线路有普通编码时，避免后续选流或切档重新选中高负载软解。
                    if (regular.isEmpty()) source else StreamLadder(regular, source.diag)
                } else source
                // 官方：need_all_video_definition 一次拿全档，客户端按 definition 切。
                // 当前设备不能解码某些低清档时，继续在后面的线路查找可用画质。
                if (preferMaxQuality > 0) {
                    when {
                        preferredCandidate(ladder) != null -> {
                            report(route, "ok", start, 200)
                            return finish(route, ladder)
                        }
                        selectCandidate(ladder, allowAboveCap = false) != null -> {
                            val probeOnce = hevcSearch == HevcSearch.BRIEF && exactHevc(ladder) != null
                            report(route, if (probeOnce) "hevc_ready" else "partial", start, 200)
                            partialFallback = recordFallback(
                                partialFallback,
                                route,
                                ladder,
                                allowAboveCap = false,
                            )
                            // On a bounded watch startup, give AVC one more chance.
                            // Keep the first usable ladder even if that request times out.
                            if (probeOnce && !probeAttempted) {
                                avcProbeDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AVC_PROBE_MS)
                            }
                            continue
                        }
                        else -> {
                            val overCapCandidate = selectCandidate(ladder, allowAboveCap = true)
                            if (overCapCandidate != null) {
                                report(route, "over_cap", start, 200)
                                overCapFallback = recordFallback(
                                    overCapFallback,
                                    route,
                                    ladder,
                                    allowAboveCap = true,
                                )
                            } else {
                                report(route, "no_eligible", start, 200)
                                if (policyFallback == null) policyFallback = route to ladder
                            }
                            continue
                        }
                    }
                }
                report(route, "ok", start, 200)
                return finish(route, ladder)
            } catch (e: EmptyPlaybackResponseException) {
                emptyRoutes[route] = e
                report(route, "empty", start, 200)
                // 同类型多集接口空包时，先试独立的单集接口。保留其余候选和原画质限制；
                // 用户固定的顺序、冷却中的节点及已经尝试过的线路不动。
                if (route.hostIndex != null && autoSearch &&
                    Route.PRELOAD !in pending && Route.VIDEO_TAB !in pending &&
                    Route.VIDEO_MODEL in pending && singleAvailable() && pending.remove(Route.VIDEO_MODEL)
                ) {
                    pending.addFirst(Route.VIDEO_MODEL)
                }
            } catch (e: IOException) {
                val sourceFailure = e as? PlaybackSourceException
                report(
                    route, outcome(e), start, sourceFailure?.upstreamCode,
                    sourceFailure?.modelIssue, sourceFailure?.drops,
                )
                RequestScope.ensureActive()
                // An outer deadline can expire during a spare request. Owner cancellation
                // was checked above and explicit HTTP/business rejections still propagate.
                if (e is InterruptedIOException && RequestScope.remainingNanos() <= 0L &&
                    (partialFallback != null || softwareFallback != null)
                ) break
                val routeUnavailable = e is PlaybackSourceException && when (e.reason) {
                    PlaybackSourceException.Reason.NO_CONTENT,
                    PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE,
                    -> true
                    PlaybackSourceException.Reason.HTTP_REJECTED -> e.upstreamCode == 404 || e.upstreamCode == 405
                    else -> false
                }
                if (!PlayRetryPlan.temporary(e) && !routeUnavailable) throw e
                lastTransient = e
            }
        }
        // 优先回落「有 ≤cap 可播」的最好阶梯；再才是仅更高 rung（上层 soft/fragile 可拒绝）
        partialFallback?.let { (route, ladder) ->
            return finish(route, ladder)
        }
        softwareFallback?.let { (route, ladder) ->
            return finish(route, ladder)
        }
        overCapFallback?.let { (route, ladder) ->
            return finish(route, ladder)
        }
        policyFallback?.let { (route, ladder) ->
            return finish(route, ladder)
        }
        val emptyFailure = if (emptyRoutes.isEmpty()) {
            null
        } else {
            val detail = buildString {
                val emptyHosts = emptyRoutes.keys.mapNotNull { it.hostIndex?.let(hosts::get) }
                append("stage=mobile-model empty_hosts=")
                    .append(emptyHosts.joinToString(",") { PlayRetryPlan.tag(it) })
                emptyRoutes[Route.VIDEO_TAB]?.detail?.let { append(" video_tab=[$it]") }
                emptyRoutes[Route.VIDEO_MODEL]?.detail?.let { append(" video_model=[$it]") }
                emptyRoutes[Route.PRELOAD]?.detail?.let { append(" preload=[$it]") }
            }
            EmptyPlaybackResponseException(
                detail,
                allCompatibilityModelsEmpty = emptyRoutes.size >= 2,
            )
        }
        lastTransient?.let { failure ->
            emptyFailure?.let(failure::addSuppressed)
            throw failure
        }
        throw emptyFailure ?: IOException("播放服务暂时不可用，请稍后重试")
    }

    private fun outcome(error: IOException): String = when (error) {
        is PlaybackSourceException -> error.reason.name.lowercase(Locale.ROOT)
        is SocketTimeoutException -> "timeout"
        is UnknownHostException -> "dns"
        is SocketException -> "socket"
        is InterruptedIOException -> "interrupted"
        else -> "io"
    }

    /** Build the query from the active playback profile. */
    private fun playbackQuery(device: Map<String, String>, now: Long): LinkedHashMap<String, String> =
        linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to VERSION_CODE,
            "version_name" to VERSION_NAME,
            "update_version_code" to VERSION_CODE,
            "manifest_version_code" to VERSION_CODE,
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to device.getValue("iid"),
            "cdid" to device.getValue("cdid"),
            "device_id" to device.getValue("device_id"),
            "_rticket" to now.toString(),
        )

    /** Anonymous device_register cookies only (install_id / store-region / ttreq …). */
    internal fun sanitizeRegisterCookies(raw: Map<String, String>): Map<String, String> {
        val allow = setOf(
            "install_id", "ttreq", "store-region", "store-region-src", "odin_tt", "uid_tt",
        )
        return raw.filter { (name, value) ->
            name in allow && value.isNotBlank() && value.length <= 512 &&
                value.all { it in ' '..'~' && it != ';' && it != ',' }
        }
    }

    private fun Request.Builder.attachRegisterSession(
        registerCookies: Map<String, String>,
    ): Request.Builder {
        if (registerCookies.isEmpty()) return this
        header("Cookie", registerCookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        registerCookies["store-region"]?.let { header("x-tt-store-region", it) }
        registerCookies["store-region-src"]?.let { header("x-tt-store-region-src", it) }
            ?: registerCookies["store-region"]?.let { header("x-tt-store-region-src", "did") }
        return this
    }

    private fun playTransport(http: OkHttpClient): OkHttpClient =
        http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

    private inline fun <T> measuredPlayback(endpoint: PlaybackEndpoint, host: String, block: () -> T): T {
        val started = System.nanoTime()
        val generation = UpstreamRoutes.generation()
        var category = "cancelled"
        try {
            return block().also { category = "none" }
        } catch (error: Exception) {
            category = UpstreamTelemetryError.classify(error)
            throw error
        } finally {
            if (category != "cancelled") {
                ApiHostHealth.playback.record(endpoint.key(host), category, generation)
                UpstreamTelemetry.record(
                    "playback", endpoint.label, host,
                    ok = category == "none", error = category, requestGeneration = generation,
                    latencyMs = ((System.nanoTime() - started) / 1_000_000L).toInt(),
                )
                if (category != "none") UpstreamEmergencyRefresh.noteFailure()
            }
        }
    }

    private fun ladderOnHost(
        host: String,
        id: String,
        device: Map<String, String>,
        http: OkHttpClient,
        signer: MobilePlaybackSigner,
        now: Long,
        routeDeadline: Long,
        preload: Boolean,
        claimFollowup: () -> Boolean,
        registerCookies: Map<String, String>,
        byteVc2: ByteVc2Policy,
    ): StreamLadder {
    val query = playbackQuery(device, now)
    val path = if (preload) {
        "/${UpstreamRoutes.path("novel/player/multi_video_model/preload/v1")}"
    } else {
        // Spare v1 path (no /player/ segment, no dr_scene).
        "/${UpstreamRoutes.path("novel/player/multi_video_model/v1")}"
    }
        val url = "https://$host$path"
            .toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        // preload uses device_level=2 + dr_scene=preload.
        val payload = if (preload) {
            JSONObject(
                """{"biz_param":{"detail_page_version":0,"device_level":2,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"preload"}""",
            )
        } else {
            JSONObject(
                """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]}}""",
            )
        }
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val bytes = output.toByteArray()
        val request = Request.Builder().url(url)
            .header("User-Agent", PLAYBACK_UA)
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header(
                "x-ss-stub",
                MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) },
            )
            .attachRegisterSession(registerCookies)
        val signed = signer.sign(url.toString(), bytes, query)
        request.url(signed.url)
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        RequestScope.ensureActive()
        request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        // CookieJar.NO_COOKIES: register session is on Cookie header only (no account session).
        val transport = playTransport(http)
        return measuredPlayback(if (preload) PlaybackEndpoint.PRELOAD else PlaybackEndpoint.MULTI_MODEL, host) {
            RequestScope.execute(transport.newCall(request.build()), routeDeadline) { response ->
                val stage = if (preload) "preload" else "mobile-model"
                val data = modelData(response, stage, host)
                directModel(data)?.let {
                    return@execute ladderFromModel(it, http, routeDeadline, id, claimFollowup, byteVc2)
                }
                val entries = data.optJSONObject("1004") ?: data
                val model = PlaybackModels.requireModel(entries, entries.optJSONObject(id))
                ladderFromModel(model, http, routeDeadline, id, claimFollowup, byteVc2)
            }
        }
    }

    private fun directModel(data: JSONObject): JSONObject? = when (val value = data.opt("video_model")) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    private fun ladderOnVideoModel(
        id: String,
        device: Map<String, String>,
        http: OkHttpClient,
        signer: MobilePlaybackSigner,
        now: Long,
        routeDeadline: Long,
        claimFollowup: () -> Boolean,
        registerCookies: Map<String, String>,
        videoHosts: List<String>,
        byteVc2: ByteVc2Policy,
    ): StreamLadder {
        var lastEmpty: EmptyPlaybackResponseException? = null
        var lastTransient: IOException? = null
        for ((index, host) in videoHosts.withIndex()) {
            RequestScope.ensureWithinDeadline()
            val remaining = RequestScope.remainingNanos()
            val perHost = (routeDeadline - System.nanoTime()).coerceAtMost(
                TimeUnit.MILLISECONDS.toNanos(if (index == 0) 1200 else 800),
            )
            if (perHost <= 0L || remaining <= 0L) break
            val hostDeadline = System.nanoTime() + minOf(perHost, remaining)
            try {
                val query = playbackQuery(device, now + index)
                val url = "https://$host/novel/player/video_model/v1/"
                    .toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
                val payload = JSONObject(
                    """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"from_video_id":"","need_all_video_definition":true,"need_mp4_align":false,"source":9,"use_os_player":false,"use_server_dns":false,"video_platform":3},"content_type":1004,"video_id":"$id"}""",
                )
                val output = ByteArrayOutputStream()
                GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val bytes = output.toByteArray()
                val request = Request.Builder().url(url)
                    .header("User-Agent", PLAYBACK_UA)
                    .header("Accept", "application/json")
                    .header("Content-Encoding", "gzip")
                    .attachRegisterSession(registerCookies)
                val signed = signer.sign(url.toString(), bytes, query)
                request.url(signed.url)
                signed.headers.forEach { (k, v) -> request.header(k, v) }
                RequestScope.ensureActive()
                request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                val transport = playTransport(http)
                return measuredPlayback(PlaybackEndpoint.SINGLE_MODEL, host) {
                    RequestScope.execute(transport.newCall(request.build()), hostDeadline) { response ->
                        val data = modelData(response, "video-model", host)
                        directModel(data)?.let {
                            return@execute ladderFromModel(it, http, routeDeadline, id, claimFollowup, byteVc2)
                        }
                        val entries = data.optJSONObject("1004") ?: data
                        val model = PlaybackModels.requireModel(entries, entries.optJSONObject(id))
                        ladderFromModel(model, http, routeDeadline, id, claimFollowup, byteVc2)
                    }
                }
            } catch (e: EmptyPlaybackResponseException) {
                lastEmpty = e
            } catch (e: IOException) {
                if (!PlayRetryPlan.temporary(e)) throw e
                lastTransient = e
            }
        }
        lastTransient?.let { failure ->
            lastEmpty?.let(failure::addSuppressed)
            throw failure
        }
        throw lastEmpty ?: PlaybackRouteTimeoutException()
    }

    private fun ladderOnVideoTab(
        id: String,
        device: Map<String, String>,
        http: OkHttpClient,
        signer: MobilePlaybackSigner,
        now: Long,
        routeDeadline: Long,
        claimFollowup: () -> Boolean,
        registerCookies: Map<String, String>,
        tabBases: List<String>,
        byteVc2: ByteVc2Policy,
    ): StreamLadder {
        // Same playback profile as POST; sign MD5(empty bytes), not a null/zero digest.
        val query = playbackQuery(device, now).apply {
            put("video_id", id)
            put("video_id_type", "0")
            put("device_level", "1")
            put("need_all_video_definition", "1")
            put("need_mp4_align", "0")
            put("use_os_player", "0")
            put("video_platform", "1024")
            put("source", "0")
            put("from_video_id", "")
        }
        var lastTransient: IOException? = null
        for (base in tabBases) {
            RequestScope.ensureWithinDeadline()
            val url =
                base.toHttpUrl().newBuilder().apply {
                    query.forEach { (key, value) -> addQueryParameter(key, value) }
                }.build()
            try {
                val signed = signer.sign(url.toString(), ByteArray(0), query)
                val request = Request.Builder().url(signed.url)
                    .header("User-Agent", TAB_UA)
                    .header("Accept", "application/json; charset=utf-8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .attachRegisterSession(registerCookies)
                signed.headers.forEach { (key, value) -> request.header(key, value) }
                // Empty bytes are signing input only: GET has no body or POST headers.
                request.removeHeader("x-ss-stub")
                request.removeHeader("Content-Type")
                request.removeHeader("Content-Encoding")
                request.get()
                val transport = playTransport(http)
                return measuredPlayback(PlaybackEndpoint.VIDEO_TAB, url.host) {
                    RequestScope.execute(transport.newCall(request.build()), routeDeadline) { response ->
                        val data = modelData(response, "video-tab", url.host)
                        val entries = data.optJSONObject("video_model_data") ?: data
                        val entry = entries.optJSONObject(id)
                        val model =
                            PlaybackModels.requireModel(entries, entry ?: entries.takeIf { it.has("video_model") })
                        val episodeId = id.takeIf { entry != null }
                        ladderFromModel(model, http, routeDeadline, episodeId, claimFollowup, byteVc2)
                    }
                }
            } catch (e: EmptyPlaybackResponseException) {
                // Preserve the empty response without guessing at its cause.
                throw e
            } catch (e: IOException) {
                if (!PlayRetryPlan.temporary(e) &&
                    (e as? PlaybackSourceException)?.reason != PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE
                ) {
                    throw e
                }
                lastTransient = e
            }
        }
        throw lastTransient ?: PlaybackRouteTimeoutException()
    }

    private fun ladderFromModel(
        model: JSONObject,
        http: OkHttpClient,
        routeDeadline: Long,
        episodeId: String?,
        claimFollowup: () -> Boolean,
        byteVc2: ByteVc2Policy,
    ): StreamLadder {
        val parsed = PlaybackModels.parseLadder(model, byteVc2 = byteVc2)
        if (parsed.accepted.isNotEmpty()) return StreamLadder(parsed.accepted, parsed.diag)
        val start = System.nanoTime()
        if (episodeId != null && routeDeadline - start >= TimeUnit.MILLISECONDS.toNanos(200)) {
            val end = minOf(routeDeadline, start + TimeUnit.MILLISECONDS.toNanos(850))
            PlaybackModelFollowup.read(
                model, http, end, episodeId = episodeId, claimAttempt = claimFollowup, byteVc2 = byteVc2,
            )
                ?.let { return it }
        }
        throw PlaybackSourceException(
            PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE,
            modelIssue = if (parsed.diag.isEmpty()) {
                PlaybackSourceException.ModelIssue.NO_RENDITIONS
            } else {
                PlaybackSourceException.ModelIssue.UNUSABLE_RENDITIONS
            },
            drops = RenditionDrops.from(parsed.diag),
        )
    }

    private fun modelData(response: Response, stage: String, host: String): JSONObject {
        if (response.code == 204) {
            throw PlaybackSourceException(PlaybackSourceException.Reason.NO_CONTENT, 204)
        }
        if (response.code != 200) {
            val reason = if (PlayRetryPlan.retryableStatus(response.code)) {
                PlaybackSourceException.Reason.TEMPORARY_UNAVAILABLE
            } else {
                PlaybackSourceException.Reason.HTTP_REJECTED
            }
            throw PlaybackSourceException(reason, response.code)
        }
        val body = response.body
            ?: throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
        val limit = 2 * 1024 * 1024L
        if (body.contentLength() > limit) throw IOException("播放信息过大")
        val source = body.source()
        source.request(limit + 1)
        if (source.buffer.size > limit) throw IOException("播放信息过大")
        val text = source.readUtf8()
        if (text.isEmpty()) {
            val hostTag = PlayRetryPlan.tag(host)
            throw EmptyPlaybackResponseException("stage=$stage host=$hostTag http=200 bytes=0")
        }
        if (text.isBlank()) {
            throw PlaybackSourceException(PlaybackSourceException.Reason.NO_CONTENT, 200)
        }
        val root = try {
            JSONObject(text)
        } catch (_: org.json.JSONException) {
            throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
        }
        val data = root.optJSONObject("data")
        PlaybackModels.checkStatus(root, data)
        return data ?: throw PlaybackSourceException(
            PlaybackSourceException.Reason.INVALID_RESPONSE,
            modelIssue = if (root.has("data")) PlaybackSourceException.ModelIssue.MODEL_INVALID
                else PlaybackSourceException.ModelIssue.MODEL_MISSING,
        )
    }
}
