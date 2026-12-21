package com.hongguo.watch.ui

import android.app.Activity
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.hongguo.watch.R
import com.hongguo.watch.data.model.CategorySelectorGroup
import com.hongguo.watch.data.model.RankBoard
import com.hongguo.watch.data.model.RankCatalog
import com.hongguo.watch.data.model.RankQuery

/** One row on the watch. Open only the dimension the user wants to change. */
internal class RankMenu(
    private val activity: Activity,
    private val onSelect: (RankQuery) -> Unit,
) {
    private fun dp(value: Int) = WatchUi.dp(activity, value.toFloat())

    fun bind(
        scroll: HorizontalScrollView,
        row: LinearLayout,
        catalog: RankCatalog,
        query: RankQuery,
        compact: Boolean,
    ) {
        val group = catalog.group(query.group) ?: return
        val board = catalog.board(query) ?: return
        val round = WatchUi.useRoundLayout(activity)
        val tight = compact && board.periods.isNotEmpty() && board.filters.isNotEmpty()
        val side = dp(if (round && !tight) 7 else 1)
        scroll.setPadding(side, 0, side, 0)
        scroll.isFillViewport = true
        row.gravity = Gravity.CENTER
        fun chip(label: String, meaning: String, active: Boolean, action: () -> Unit) {
            val entry = TextView(activity).apply {
                text = label
                contentDescription = "$meaning，$label"
                gravity = Gravity.CENTER
                isFocusable = true
                setSingleLine()
                includeFontPadding = false
                minHeight = dp(if (compact) 25 else 29)
                textSize = if (compact) 10.5f else 12f
                val start = if (tight) 4 else if (compact) 6 else 9
                setPadding(dp(start), dp(3), dp(start - 3), dp(3))
                val color = ContextCompat.getColor(context, if (active) R.color.accent else R.color.text_primary)
                setTextColor(color)
                paint.isFakeBoldText = active
                setBackgroundResource(R.drawable.bg_home_sub_chip)
                isSelected = active
                val arrow = ContextCompat.getDrawable(context, R.drawable.ic_library_expand)?.mutate()
                arrow?.setTint(color)
                val arrowSize = dp(if (tight) 10 else 11)
                arrow?.setBounds(0, 0, arrowSize, arrowSize)
                setCompoundDrawablesRelative(null, null, arrow, null)
                setOnClickListener { action() }
            }
            row.addView(entry, LinearLayout.LayoutParams(-2, -2).apply {
                if (row.childCount > 0) marginStart = dp(if (tight) 3 else 4)
            })
        }

        chip(group.label, "榜单分区", false) {
            choose("榜单分区", catalog.groups.map { it.label }, catalog.groups.indexOf(group)) { index ->
                val selection = catalog.groups[index]
                if (selection.id != group.id) onSelect(selection.choose(board))
            }
        }
        chip(board.label, "切换榜单", true) {
            choose(group.label + " · 榜单", group.boards.map { it.label }, group.boards.indexOf(board), board.description) { index ->
                val selection = group.boards[index]
                if (selection.id != board.id) onSelect(RankQuery(group.id, selection.id))
            }
        }
        val periods = board.periods.flatMap { it.options }
        if (periods.isNotEmpty()) {
            val selected = periods.indexOfFirst { it.id == query.period }
            val label = periods.getOrNull(selected)?.label ?: "榜期"
            chip(label, "选择榜期", false) {
                choose(board.label + " · 榜期", periods.map { it.label }, selected) { index ->
                    val value = periods[index].id
                    if (value != query.period) onSelect(query.copy(period = value, filter = ""))
                }
            }
        }
        if (board.filters.isNotEmpty()) {
            val filtered = query.filter.isNotEmpty()
            val caption = if (filtered) board.filterLabel(query.filter) else null
            chip(caption ?: "筛选", "榜单筛选", filtered) { showFilters(board, query) }
        }
        scroll.scrollTo(0, 0)
    }

    private fun showFilters(board: RankBoard, query: RankQuery) {
        fun options(group: CategorySelectorGroup) {
            choose(group.label, group.options.map { it.label }, group.options.indexOfFirst { it.id == query.filter }) {
                onSelect(query.copy(filter = group.options[it].id))
            }
        }
        WatchPanel(activity, board.label + " · 筛选").apply {
            val (flat, nested) = board.filters.partition { it.key == "other" }
            flat.flatMap { it.options }.forEach { item ->
                option(if (item.id.isBlank()) "不限" else item.label, item.id == query.filter) {
                    onSelect(query.copy(filter = item.id))
                }
            }
            if (flat.none { it.options.any { option -> option.id.isBlank() } }) {
                option("不限", query.filter.isBlank()) { onSelect(query.copy(filter = "")) }
            }
            nested.forEach { group ->
                val current = group.options.firstOrNull { it.id == query.filter }
                option(group.label + (current?.let { " · " + it.label } ?: "  ›"), current != null) { options(group) }
            }
            show()
        }
    }

    private fun choose(
        title: String,
        labels: List<String>,
        checked: Int,
        explanation: String = "",
        onChoice: (Int) -> Unit,
    ) {
        WatchPanel(activity, title).apply {
            if (explanation.isNotBlank()) message(explanation, 11f)
            choices(labels, checked, allowPairs = true, onSelect = onChoice)
            show()
        }
    }
}
