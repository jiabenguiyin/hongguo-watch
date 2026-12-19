// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

/**
 * 播放器省电节拍策略（纯函数，无 Android 依赖，便于单测）。
 *
 * 将原本固定 200ms（5Hz）且退后台也不停的进度轮询，按当前可见性与播放态分级：
 * - 前台且控件可见且播放中：250ms（4Hz），保证拖拽/实时进度条顺滑；
 * - 前台隐藏控件 / 锁屏态 / 暂停中：1000ms（1Hz），底部细进度条依旧跟手，重绘降 5 倍；
 * - 息屏续听（退后台播放）：2000ms（0.5Hz），不刷新任何 View，仅维护睡眠定时/时间锁/落盘。
 */
internal object PlayerPowerPolicy {
    const val FOREGROUND_CONTROLS_TICK_MS = 250L
    const val FOREGROUND_IDLE_TICK_MS = 1_000L
    const val SCREEN_OFF_CONTINUE_TICK_MS = 2_000L
    const val HISTORY_SAVE_INTERVAL_MS = 15_000L
    const val PRELOAD_CHECK_INTERVAL_MS = 2_000L
    const val DANMAKU_30FPS_DELAY_MS = 24L
    const val DANMAKU_MAX_WAKE_DELAY_MS = 2_000L
    private const val DANMAKU_VSYNC_HEADROOM_MS = 8L

    /**
     * 计算距离下一次需要绘制弹幕帧的 `Choreographer.postFrameCallbackDelayed` 延迟（ms）。
     * 预留 8ms 余量确保无论 60Hz / 90Hz / 120Hz 屏都不会跨过目标 VSync 掉到 20fps；
     * 剩余不足 12ms 时返回 0（直接挂下一 VSync）。
     */
    fun danmakuNextFrameDelayMs(remainingNs: Long): Long {
        if (remainingNs <= 0L) return 0L
        val remainingMs = remainingNs / 1_000_000L
        if (remainingMs <= 12L) return 0L
        return (remainingMs - DANMAKU_VSYNC_HEADROOM_MS).coerceAtLeast(1L)
    }

    fun progressTickDelayMs(
        foreground: Boolean,
        controlsVisible: Boolean,
        locked: Boolean,
        activelyPlaying: Boolean,
    ): Long = when {
        !foreground -> SCREEN_OFF_CONTINUE_TICK_MS
        controlsVisible && !locked && activelyPlaying -> FOREGROUND_CONTROLS_TICK_MS
        else -> FOREGROUND_IDLE_TICK_MS
    }

    fun shouldRunProgressLoopInStop(continueScreenOff: Boolean): Boolean = continueScreenOff

    fun shouldUpdateFullSeekWidgets(
        foreground: Boolean,
        controlsVisible: Boolean,
        locked: Boolean,
    ): Boolean = foreground && controlsVisible && !locked

    fun shouldUpdateMiniProgress(
        foreground: Boolean,
        controlsVisible: Boolean,
        locked: Boolean,
    ): Boolean = foreground && !controlsVisible && !locked

    fun danmakuWakeDelayMs(
        mediaWaitMs: Long,
        playbackSpeed: Float,
    ): Long {
        if (mediaWaitMs <= 0L) return 16L
        val speed = playbackSpeed.coerceIn(0.5f, 3.0f)
        return (mediaWaitMs / speed).toLong().coerceIn(16L, DANMAKU_MAX_WAKE_DELAY_MS)
    }
}
