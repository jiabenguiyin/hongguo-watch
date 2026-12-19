package com.hongguo.watch.player

/**
 * 控制播放器切集 / 重载时是否自动弹出控制栏（controlsOverlay）。
 *
 * 短剧单集时长较短，本集播完自动连播下一集 / 下一季或后台自动容错切流时，
 * 不再主动弹出几秒控制栏打断观影；仅首次进入或用户手动切集 / 手动重试 /
 * 切换清晰度时弹出控制栏。
 */
internal object PlayerControlsVisibilityPolicy {
    enum class LoadOrigin {
        /** 首次进入播放器或从后台恢复重载 */
        INITIAL,

        /** 用户手动切集（上一集 / 下一集 / 选集 / 表冠 / 重试 / 切清晰度 / 投屏回接） */
        MANUAL,

        /** 本集播完自动连播下一集或下一季 */
        AUTO_ADVANCE,

        /** 播放中自动容错切流 / CDN 备用 / 解码恢复 */
        AUTO_RECOVERY,
    }

    enum class Action {
        /** 弹出控制栏并暂缓自动隐藏，待起播后再计时隐藏 */
        SHOW_CONTROLS,

        /** 保持当前可见态：若控制栏原本打开则暂缓自动隐藏，原本隐藏则不弹出 */
        KEEP_CURRENT,
    }

    fun onEpisodeLoad(origin: LoadOrigin, locked: Boolean): Action {
        if (locked) return Action.KEEP_CURRENT
        return when (origin) {
            LoadOrigin.INITIAL, LoadOrigin.MANUAL -> Action.SHOW_CONTROLS
            LoadOrigin.AUTO_ADVANCE, LoadOrigin.AUTO_RECOVERY -> Action.KEEP_CURRENT
        }
    }

    fun shouldScheduleAutoHide(locked: Boolean, controlsVisible: Boolean): Boolean =
        !locked && controlsVisible
}
