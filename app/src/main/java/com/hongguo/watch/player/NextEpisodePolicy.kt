package com.hongguo.watch.player

/** 新安装和未选过的旧版用户先用 Wi-Fi。显式选「仅 Wi-Fi」后不再询问。 */
internal enum class NextEpisodeMode {
    ASK_ON_DATA, OFF, WIFI, ALL;

    companion object {
        fun fromStorage(value: String?): NextEpisodeMode =
            if (value == null) ASK_ON_DATA else entries.firstOrNull { it.name == value } ?: WIFI
    }
}

internal data class NextEpisodePolicy(val mode: NextEpisodeMode, val playbackWifiOnly: Boolean) {
    enum class Connection { OFFLINE, WIFI, DATA }
    enum class Decision { SKIP, ASK, LOAD }

    fun candidate(
        episodes: List<String>,
        index: Int,
        offlineOnly: Boolean,
        localPlayback: Boolean,
        stopAfterEpisode: Boolean,
    ): String? {
        if (mode == NextEpisodeMode.OFF || offlineOnly || localPlayback || stopAfterEpisode) return null
        val current = episodes.getOrNull(index) ?: return null
        return episodes.getOrNull(index + 1)?.takeIf { it.isNotBlank() && it != current }
    }

    fun decide(network: Connection): Decision = when {
        mode == NextEpisodeMode.OFF || network == Connection.OFFLINE -> Decision.SKIP
        network == Connection.WIFI -> Decision.LOAD
        playbackWifiOnly || mode == NextEpisodeMode.WIFI -> Decision.SKIP
        mode == NextEpisodeMode.ASK_ON_DATA -> Decision.ASK
        else -> Decision.LOAD
    }

    companion object {
        const val DATA_BYTES = 256 * 1024
        const val WIFI_BYTES = 512 * 1024
        const val PRELOAD_WINDOW_MS = 45_000L

        /**
         * 省电预加载窗口：至少观看到本集过半（且避开起播前 4 秒），并仅在剩余 ≤45 秒时
         * 才预读下一集，避免快速划剧时白白发起网络签名、TLS 握手与 AES 解密。
         */
        fun inWindow(positionMs: Long, durationMs: Long): Boolean =
            durationMs > 0 &&
                positionMs >= maxOf(minOf(4_000L, durationMs / 4), durationMs / 2) &&
                durationMs - positionMs in 1..PRELOAD_WINDOW_MS
    }
}
