package com.hongguo.watch.player

/**
 * 播放内核：系统 Media3 与 IJK/FFmpeg 兼容软解。
 * UI 文案用「系统播放器 / 兼容软解」，不点名第三方客户端。
 */
enum class PlayerKernel {
    /** 由 WatchDecodePolicy 根据系统和机型选择。 */
    AUTO,
    MEDIA3,
    IJK,
    ;

    companion object {
        fun fromStorage(raw: String?): PlayerKernel =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
    }
}

enum class DecodePath {
    /** 跟随播放内核和设备兼容性。 */
    AUTO,
    HARDWARE,
    SOFTWARE,
    ;

    companion object {
        fun fromStorage(raw: String?): DecodePath =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO
    }
}
