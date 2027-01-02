package com.hongguo.watch.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.hongguo.watch.R
import com.hongguo.watch.databinding.ActivityPlayerBinding

/** 只调整圆形表盘的浮层。方屏继续沿用原有的直达按键和弹层位置。 */
internal class RoundPlayerMenus(private val ui: ActivityPlayerBinding) {
    private val context = ui.root.context
    private fun dp(value: Int) = WatchUi.dp(context, value.toFloat())

    init {
        with(ui) {
            sheetScrim.setBackgroundColor(0xC0000000.toInt())
            moreTitle.setText(R.string.menu_player_title)
            moreAspectRow.setText(R.string.menu_picture)
            morePreviousButton.setText(R.string.menu_previous)
            moreLockButton.setText(R.string.menu_lock)
            listOf(qualitySheetBack, aspectSheetBack, speedSheetBack, episodesSheetBack).forEach {
                it.isVisible = true
            }
            qualitySheetTitle.setText(R.string.quality)
            danmakuSheetTitle.setText(R.string.menu_danmaku)
            listOf(qualitySheetTitle, aspectSheetTitle, speedSheetTitle, episodesSheetTitle).forEach {
                it.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                it.maxLines = 2
                it.ellipsize = android.text.TextUtils.TruncateAt.END
            }
            WatchUi.fitButtonLabel(moreTitle)
            moreScroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                val height = bottom - top
                if (height > 0 && height != oldBottom - oldTop) fitGrid(height)
            }
            style(moreQualityButton, R.drawable.ic_settings_quality, R.color.watch_rose)
            style(moreSpeedButton, R.drawable.ic_speed, R.color.watch_rose)
            style(moreAspectRow, R.drawable.ic_aspect, R.color.watch_rose)
            style(moreCommentsButton, R.drawable.ic_comment, R.color.watch_blue)
            style(moreRotateButton, R.drawable.ic_rotate, R.color.watch_blue)
            style(moreDanmakuRow, R.drawable.ic_menu_danmaku, R.color.watch_blue)
            style(morePreviousButton, R.drawable.ic_prev, R.color.watch_label)
            style(moreLockButton, R.drawable.ic_lock, R.color.watch_label)
            style(moreSleepTimerRow, R.drawable.ic_settings_screen_off, R.color.watch_violet)
            listOf(qualitySheet, aspectSheet, speedSheet, moreSheet, episodesSheet, danmakuSheet).forEach {
                it.setBackgroundResource(R.drawable.bg_discussion)
                it.setPadding(dp(5), dp(2), dp(5), dp(5))
                it.isClickable = true
            }
            listOf(qualityRow1, qualityRow2, aspectFit.parent as View, aspectZoomReset).forEach { row ->
                row.updateLayoutParams<LinearLayout.LayoutParams> { topMargin = dp(5) }
            }
            listOf(quality360, quality480, quality540, quality720, quality1080,
                aspectFit, aspectFill, aspectStretch, aspectZoomReset).forEach { chip ->
                chip.updateLayoutParams<LinearLayout.LayoutParams> { height = dp(38) }
                chip.setPadding(dp(3), 0, dp(3), 0)
                chip.textSize = 12f
            }
            listOf(moreScroll, episodePicker, danmakuSettingsScroll).forEach { list ->
                list.updateLayoutParams<LinearLayout.LayoutParams> {
                    height = 0
                    weight = 1f
                    topMargin = 0
                }
            }
            moreScroll.useWatchScroll(root, cards = true)
            danmakuSettingsScroll.useWatchScroll(root, cards = true)
            speedScroll.useWatchScroll(root, cards = true, roundGroups = listOf(speedGrid.root))
        }
    }

    fun fit(horizontal: Int, vertical: Int) = with(ui) {
        val size = WatchUi.windowSize(context)
        val auto = WatchDisplaySettings.load(context).horizontalPercent == WatchDisplaySettings.AUTO_MARGIN
        val extra = RoundListMotion.cardExpansion(
            minOf(size.x, size.y), context.resources.displayMetrics.density,
            horizontal, 0, auto && moreScroll.hasRoundCards(),
        )
        listOf(qualitySheet, speedSheet, aspectSheet, moreSheet, episodesSheet, danmakuSheet).forEach { sheet ->
            val full = sheet === moreSheet || sheet === danmakuSheet
            val scrolling = full || sheet === episodesSheet || sheet === speedSheet
            val side = if (scrolling) horizontal - extra else horizontal
            if (scrolling) {
                val header = sheet.getChildAt(0)
                val hp = header.layoutParams as LinearLayout.LayoutParams
                if (hp.leftMargin != extra || hp.rightMargin != extra) {
                    hp.leftMargin = extra
                    hp.rightMargin = extra
                    header.layoutParams = hp
                }
            }
            val lp = sheet.layoutParams as FrameLayout.LayoutParams
            val height = if (full) FrameLayout.LayoutParams.MATCH_PARENT else FrameLayout.LayoutParams.WRAP_CONTENT
            if (lp.gravity != Gravity.CENTER || lp.height != height || lp.leftMargin != side ||
                lp.rightMargin != side || lp.topMargin != vertical || lp.bottomMargin != vertical
            ) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = height
                lp.gravity = Gravity.CENTER
                lp.setMargins(side, vertical, side, vertical)
                sheet.layoutParams = lp
            }
        }
    }

    /** 离线只有一两集时面板按行数收起，长剧仍可在安全区里滚动。 */
    fun fitEpisodes(count: Int, columns: Int) {
        val sheet = ui.episodesSheet.layoutParams as FrameLayout.LayoutParams
        val available = ui.root.height - sheet.topMargin - sheet.bottomMargin - dp(44)
        ui.episodePicker.updateLayoutParams<LinearLayout.LayoutParams> {
            weight = 0f
            height = WatchPresentation.pickerHeight(count, columns, available, context.resources.displayMetrics.density)
        }
    }

    private fun fitGrid(heightPx: Int) {
        val spec = WatchPresentation.roundMenuRow(heightPx, context.resources.displayMetrics.density)
        ui.moreXiaoguo.updateLayoutParams<LinearLayout.LayoutParams> { topMargin = spec.gap }
        ui.moreActions.children.filterIsInstance<LinearLayout>().forEach { row ->
            row.updateLayoutParams<LinearLayout.LayoutParams> {
                height = spec.height
                topMargin = spec.gap
            }
            row.children.filterIsInstance<TextView>().forEach { button ->
                button.compoundDrawablesRelative[1]?.let { icon ->
                    icon.setBounds(0, 0, spec.icon, spec.icon)
                    button.setCompoundDrawablesRelative(null, icon, null, null)
                }
            }
        }
    }

    private fun style(view: TextView, icon: Int, tint: Int) {
        val drawable = ContextCompat.getDrawable(context, icon)?.mutate()
        drawable?.setTint(ContextCompat.getColor(context, tint))
        drawable?.setBounds(0, 0, dp(16), dp(16))
        view.setCompoundDrawablesRelative(null, drawable, null, null)
        view.compoundDrawablePadding = dp(1)
        view.textSize = 11f
        view.minHeight = dp(30)
        view.minimumHeight = dp(30)
        view.setPadding(dp(3), dp(1), dp(3), dp(1))
        view.setBackgroundResource(R.drawable.bg_player_menu_action)
        WatchUi.fitButtonLabel(view)
    }
}
