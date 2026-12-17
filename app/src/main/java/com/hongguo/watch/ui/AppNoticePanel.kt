// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import com.hongguo.watch.player.PanelTouchTrace

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import com.hongguo.watch.data.AppNotice

internal const val FIRST_RUN_NOTICE_PREFS = "first_run_notice"
internal const val FIRST_RUN_NOTICE_SHOWN = "free_distribution_notice_shown"
internal const val LAST_READ_NOTICE = "last_read_announcement"

internal fun Activity.showAppNotice(
    notice: AppNotice,
    includeWelcome: Boolean = false,
    onClosed: () -> Unit = {},
) {
    val prefs = getSharedPreferences(FIRST_RUN_NOTICE_PREFS, Context.MODE_PRIVATE)
    fun acknowledge() {
        prefs.edit().apply {
            putString(LAST_READ_NOTICE, notice.id)
            if (includeWelcome) putBoolean(FIRST_RUN_NOTICE_SHOWN, true)
        }.apply()
    }
    val panel = WatchPanel(this, getString(R.string.notice_header), showBack = false,
        tracePanel = if (includeWelcome) PanelTouchTrace.Panel.WELCOME_NOTICE else PanelTouchTrace.Panel.APP_NOTICE,
    )
    fun section(text: String) {
        panel.body(TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(context, R.color.watch_rose))
            typeface = Typeface.DEFAULT_BOLD
            textSize = 13f
            val pad = WatchUi.dp(context, 3f)
            setPadding(pad, pad, pad, pad)
        })
    }
    section(notice.title)
    panel.message(notice.message)
    if (includeWelcome) {
        section(getString(R.string.first_run_notice_title))
        val welcome = if (WatchUi.useRoundLayout(this)) {
            R.string.first_run_notice_message_compact
        } else R.string.first_run_notice_message
        panel.message(getString(welcome, getString(R.string.qq_group)), sizeSp = 11f)
    }
    panel.setCancelable(!includeWelcome)
    panel.setOnCancelListener { acknowledge() }
    panel.setOnDismissListener { onClosed() }
    panel.confirm(getString(R.string.first_run_notice_acknowledge), PanelTouchTrace.Button.ACKNOWLEDGE) { acknowledge() }
    panel.show()
}
