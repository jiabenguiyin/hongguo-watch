// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

/** Optional host overrides. The watch uses the built-in defaults. */
internal object UpstreamEndpoints {
    const val DEFAULT_REGISTER_HOST = "https://log5-applog-lf.fqnovel.com"
    const val DEFAULT_PRELOAD_HOST = "reading.snssdk.com"
    const val DEFAULT_VIDEO_TAB_HOST = "api5-normal-sinfonlineb.fqnovel.com"

    val DEFAULT_MODEL_HOSTS =
        listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )

    val DEFAULT_VIDEO_MODEL_HOSTS =
        listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlinec.fqnovel.com",
        )

    private fun env(name: String): String? =
        System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseHosts(raw: String, fallback: List<String>): List<String> {
        val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return parts.ifEmpty { fallback }
    }

    fun registerBaseUrl(): String =
        env("PROXY_REGISTER_HOST")?.trimEnd('/')
            ?: "https://${UpstreamRoutes.hosts("register", listOf(DEFAULT_REGISTER_HOST.removePrefix("https://"))).first()}"

    fun preloadHost(): String =
        env("PROXY_PRELOAD_HOST")
            ?: UpstreamRoutes.hosts("preload", listOf(DEFAULT_PRELOAD_HOST)).first()

    fun modelHosts(): List<String> {
        val raw = env("PROXY_MODEL_HOSTS")
        if (raw != null) return parseHosts(raw, DEFAULT_MODEL_HOSTS)
        return UpstreamRoutes.hosts("playback_model", DEFAULT_MODEL_HOSTS)
    }

    fun videoModelHosts(): List<String> {
        val raw = env("PROXY_VIDEO_MODEL_HOSTS")
        if (raw != null) return parseHosts(raw, DEFAULT_VIDEO_MODEL_HOSTS)
        return UpstreamRoutes.hosts("playback_video_model", DEFAULT_VIDEO_MODEL_HOSTS)
    }

    fun videoTabHost(): String =
        env("PROXY_VIDEO_TAB_HOST")
            ?: UpstreamRoutes.hosts("video_tab", listOf(DEFAULT_VIDEO_TAB_HOST)).first()

    /** Bases tried for GET video_tab ladder (host + reading fallback). */
    fun videoTabBases(): List<String> {
        val tab = videoTabHost()
        val reading = preloadHost()
        return listOf(
            "https://$tab/${UpstreamRoutes.path("reading/bookapi/video_tab/multi_video_model/v1/")}",
            "https://$tab/${UpstreamRoutes.path("reading/bookapi/video_tab/video_model/v1/")}",
            "https://$reading/${UpstreamRoutes.path("reading/bookapi/video_tab/multi_video_model/v1/")}",
        )
    }

    /** Snapshot for `/health` (no secrets). */
    fun healthSnapshot(): Map<String, Any> =
        mapOf(
            "register_host" to registerBaseUrl(),
            "preload_host" to preloadHost(),
            "model_hosts" to modelHosts(),
            "video_model_hosts" to videoModelHosts(),
            "video_tab_host" to videoTabHost(),
        )
}
