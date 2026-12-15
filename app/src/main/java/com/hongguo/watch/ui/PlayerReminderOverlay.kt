package com.hongguo.watch.ui

import android.os.SystemClock
import android.view.Display
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.R
import com.hongguo.watch.data.TimeLockStore
import com.hongguo.watch.data.ViewingReminderClock
import kotlinx.coroutines.launch

/** 只画一条不可点击的短提示，不使用系统通知、闹钟或声音。 */
internal class PlayerReminderOverlay(
    private val activity: PlayerActivity,
    private val bubble: TextView,
    private val store: TimeLockStore,
) {
    private val clock = ViewingReminderClock()
    private val hide = Runnable { bubble.isVisible = false }

    init {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    store.reminders.collect { settings ->
                        clock.configure(settings)
                        if (!settings.enabled) pause()
                    }
                } finally {
                    pause()
                }
            }
        }
    }

    fun tick(playing: () -> Boolean) {
        if (!clock.enabled) return
        val visible = activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
            !activity.isFinishing && activity.hasWindowFocus() &&
            bubble.windowVisibility == View.VISIBLE && bubble.display?.state == Display.STATE_ON && playing()
        if (!visible) {
            pause()
            return
        }
        val notice = clock.tick(true, SystemClock.elapsedRealtime(), System.currentTimeMillis()) ?: return
        val bedtime = notice == ViewingReminderClock.Notice.BEDTIME
        val root = bubble.parent as View
        bubble.maxWidth = (root.width * if (WatchUi.useRoundLayout(activity)) 0.72f else 0.88f).toInt()
        bubble.updateLayoutParams<FrameLayout.LayoutParams> { topMargin = (root.height * 0.31f).toInt() }
        bubble.setText(if (bedtime) R.string.menu_bedtime_notice else R.string.menu_rest_notice)
        bubble.removeCallbacks(hide)
        bubble.isVisible = true
        bubble.postDelayed(hide, 3_500L)
        if (bedtime) {
            val day = clock.lastBedtimeDay
            activity.lifecycleScope.launch {
                try {
                    store.markSleepReminderShown(day)
                } catch (_: java.io.IOException) {
                    // 持久化失败时本次播放仍去重。
                }
            }
        }
    }

    fun pause() {
        clock.pause()
        if (bubble.isVisible) {
            bubble.removeCallbacks(hide)
            bubble.isVisible = false
        }
    }
}
