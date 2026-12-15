// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.hongguo.watch.R

/**
 * 顶栏紧凑时钟：HH:mm，每分钟 [Intent.ACTION_TIME_TICK] 刷新；
 * 兼听 TIME_CHANGED / TIMEZONE_CHANGED；onStart 注册、onStop 注销；resume 时立即刷新。
 */
class WatchToolbarClock(
    private val activity: Activity,
    private val timeView: TextView,
) : DefaultLifecycleObserver {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
        }
    }

    init {
        (activity as LifecycleOwner).lifecycle.addObserver(this)
        refresh()
    }

    fun refresh() {
        timeView.text = WatchStatusFormat.formatClock(System.currentTimeMillis())
    }

    override fun onStart(owner: LifecycleOwner) {
        register()
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        unregister()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        unregister()
        owner.lifecycle.removeObserver(this)
    }

    private fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        // TIME_TICK 等为系统广播，不可由第三方发送 → NOT_EXPORTED
        ContextCompat.registerReceiver(
            activity,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
    }

    private fun unregister() {
        if (!registered) return
        runCatching { activity.unregisterReceiver(receiver) }
        registered = false
    }

    internal companion object {
        /** 把原有时钟移出会被隐藏的标题栏，复用同一个控件和生命周期监听。 */
        fun moveToRoundHeader(root: LinearLayout): TextView? {
            val clock = root.findViewById<TextView>(R.id.toolbarClock) ?: return null
            if (clock.parent !== root) {
                (clock.parent as ViewGroup).removeView(clock)
                root.addView(clock, 0, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
            }
            clock.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            clock.includeFontPadding = false
            clock.maxLines = 1
            return clock
        }

        fun fitRoundHeader(clock: TextView, diameter: Int, cutoutTop: Int, topInset: Int) {
            val layout = WatchPresentation.roundClock(
                diameter, clock.resources.getDimension(R.dimen.watch_meta), cutoutTop,
            )
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, layout.textPx)
            clock.setPadding(0, layout.top, 0, layout.gap)
            // 直接使用原有安全留白。自定义边距过小时由文字撑高，避免盖住下方按钮。
            if (clock.minimumHeight != topInset) clock.minimumHeight = topInset
        }
    }
}
