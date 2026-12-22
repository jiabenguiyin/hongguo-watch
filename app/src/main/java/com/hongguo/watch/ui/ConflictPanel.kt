// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.redfruit.ProgressChoice
import com.hongguo.watch.data.redfruit.SyncConflict

private fun cursor(row: WatchHistoryEntity?): String {
    if (row == null) return "无记录"
    val seconds = row.positionMs.coerceAtLeast(0) / 1000
    return "第 ${row.episodeNumber} 集 · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

private fun SyncConflict.side(mine: Boolean): String {
    if (!favorite) return cursor(if (mine) local else remote)
    return if ((if (mine) localStar else remoteStar) != null) "已收藏" else "未收藏"
}

private class ReviewRow(val card: LinearLayout, val title: TextView, val detail: TextView, val check: CheckBox) :
    RecyclerView.ViewHolder(card)

internal fun Activity.reviewConflicts(
    issues: List<SyncConflict>, resolve: (List<SyncConflict>, ProgressChoice) -> Unit,
) {
    if (issues.isEmpty()) return
    val review = WatchPanel(this, "待确认 · ${issues.size}")
    val selected = linkedSetOf<Pair<Boolean, String>>()
    val list = RecyclerView(this)
    review.listBody(list, list)
    list.layoutManager = watchListLayout(review.surface)
    list.enableRectangularMotion()
    list.itemAnimator = null
    fun choose(rows: List<SyncConflict>) {
        if (rows.isEmpty()) return
        val one = rows.singleOrNull()
        val menu = WatchPanel(this, one?.title ?: "已选 ${rows.size} 项")
        fun action(choice: ProgressChoice, title: String) {
            menu.option(title, selected = choice == ProgressChoice.SMART) {
                val warning = when (choice) {
                    ProgressChoice.SMART -> "保留更高集数，同集取更远位置。收藏保留两端已有的项目。"
                    ProgressChoice.LOCAL -> "用本机记录更新红果云端，手机也会受影响。"
                    ProgressChoice.CLOUD -> "用红果云端记录替换本机，不修改云端。"
                }
                val removedHistory = rows.count { !it.favorite && it.removes(choice) }
                val removedStars = rows.count { it.favorite && it.removes(choice) }
                val target = if (choice == ProgressChoice.LOCAL) "云端" else "本机"
                val backwards = rows.count {
                    val from = if (choice == ProgressChoice.LOCAL) it.remote else it.local
                    val to = if (choice == ProgressChoice.LOCAL) it.local else it.remote
                    choice != ProgressChoice.SMART && from != null && to != null &&
                        (to.episodeNumber < from.episodeNumber ||
                            (to.episodeNumber == from.episodeNumber && to.positionMs < from.positionMs))
                }
                val impact = buildString {
                    append(one?.title ?: "共 ${rows.size} 项").append("\n").append(warning)
                    if (rows.any { it.local != null && it.preferLocal(choice) }) {
                        append("\n提交的进度可能排到手机历史前面。")
                    }
                    if (backwards > 0) append("\n有 ${backwards} 项会回退进度。")
                    if (removedHistory > 0) append("\n将移除${target}的 ${removedHistory} 条历史。")
                    if (removedStars > 0) append("\n将取消${target}的 ${removedStars} 项收藏。")
                }
                WatchPanel(this, title).apply {
                    message(impact)
                    actions("确认") {
                        dismiss()
                        review.dismiss()
                        resolve(rows, choice)
                    }
                    show()
                }
            }
        }
        if (one != null) menu.message("本机  ${one.side(true)}\n云端  ${one.side(false)}")
        action(ProgressChoice.SMART, "智能合并")
        action(ProgressChoice.LOCAL, "采用本机")
        action(ProgressChoice.CLOUD, "采用云端")
        menu.show()
    }
    fun updateFooter(toggle: TextView, apply: TextView) {
        toggle.text = if (selected.size == issues.size) "取消全选" else "全选"
        apply.text = if (selected.isEmpty()) "处理全部" else "处理 ${selected.size} 项"
    }
    lateinit var buttons: Pair<TextView, TextView>
    buttons = review.selectionBar({
        if (selected.size == issues.size) selected.clear() else selected.addAll(issues.map { it.key })
        list.adapter?.notifyItemRangeChanged(0, issues.size)
        updateFooter(buttons.first, buttons.second)
    }, {
        choose(if (selected.isEmpty()) issues else issues.filter { it.key in selected })
    })
    updateFooter(buttons.first, buttons.second)
    fun dp(n: Int) = WatchUi.dp(this, n.toFloat())
    list.adapter = object : RecyclerView.Adapter<ReviewRow>() {
        override fun getItemCount() = issues.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ReviewRow {
            val card = LinearLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(5) }
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_watch_surface)
                setPadding(dp(7), dp(7), dp(3), dp(7))
            }
            val labels = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(parent.context).apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            }
            val detail = TextView(parent.context).apply {
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setPadding(0, dp(3), 0, 0)
            }
            val check = CheckBox(parent.context).apply {
                buttonTintList = ContextCompat.getColorStateList(context, R.color.watch_rose)
            }
            labels.addView(title)
            labels.addView(detail)
            card.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(check, dp(32), dp(38))
            return ReviewRow(card, title, detail, check)
        }
        override fun onBindViewHolder(holder: ReviewRow, position: Int) {
            val item = issues[position]
            holder.title.text = item.title
            holder.detail.text = "本机  ${item.side(true)}\n云端  ${item.side(false)}"
            holder.card.setOnClickListener { choose(listOf(item)) }
            holder.check.apply {
                contentDescription = "选择${item.title}"
                setOnCheckedChangeListener(null)
                isChecked = item.key in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(item.key) else selected.remove(item.key)
                    updateFooter(buttons.first, buttons.second)
                }
            }
        }
    }
    review.show()
}
