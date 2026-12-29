// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.R

/** Only binds visible rows. Jump between groups without creating views for every chapter. */
internal class ChapterGroups(val size: Int) {
    init { require(size > 0) }
    val count get() = (size - 1) / STEP + 1
    fun groupOf(index: Int) = index.coerceIn(0, size - 1) / STEP
    fun range(group: Int): IntRange {
        val first = group.coerceIn(0, count - 1) * STEP
        return first until minOf(first + STEP, size)
    }
    fun label(group: Int, ordinal: (Int) -> Int? = { it + 1 }): String {
        val rows = range(group)
        val first = ordinal(rows.first)
        val last = ordinal(rows.last)
        if (first == null || last == null || last < first) return "第 ${group + 1} 组"
        return if (first == last) first.toString() else "$first - $last"
    }
    companion object { const val STEP = 50 }
}

internal fun Activity.chapterDirectory(
    size: Int,
    current: Int,
    title: String = getString(R.string.reader_chapters),
    label: (Int) -> String,
    onCancelled: () -> Unit = {},
    batch: ChapterSelection? = null,
    ordinal: (Int) -> Int? = { it + 1 },
    choose: (Int) -> Unit,
) {
    if (size == 0) return
    val groups = ChapterGroups(size)
    var group = groups.groupOf(current)
    var selectingGroup = false
    val panel = WatchPanel(this, title)
    panel.setOnCancelListener { onCancelled() }
    val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val toolbar = LinearLayout(this).apply { isVisible = groups.count > 1 }
    fun dp(n: Int) = WatchUi.dp(this, n.toFloat())
    fun button(text: String, weight: Float) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 12f
        isFocusable = true
        setBackgroundResource(R.drawable.bg_watch_quiet)
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        toolbar.addView(this, LinearLayout.LayoutParams(0, dp(31), weight).apply {
            if (toolbar.childCount > 0) marginStart = dp(3)
        })
        WatchUi.fitButtonLabel(this)
    }
    val prev = button("‹", 1f).apply { contentDescription = "上一组" }
    val jump = button("", 2.7f)
    val next = button("›", 1f).apply { contentDescription = "下一组" }
    val active = button("当前", 1.45f)
    val list = RecyclerView(this).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
    }
    page.addView(toolbar, -1, -2)
    page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    panel.listBody(page, list)
    val manager = watchListLayout(panel.surface)
    list.layoutManager = manager
    list.enableRectangularMotion()

    var updateButtons: () -> Unit = {}
    if (batch != null) {
        val (toggle, start) = panel.selectionBar(
            toggle = {
                batch.toggleGroup(groups.range(group))
                list.adapter?.notifyItemRangeChanged(0, groups.range(group).count())
                updateButtons()
            },
            submit = {
                if (batch.count > 0) batch.submit { panel.dismiss() }
            },
        )
        updateButtons = {
            val range = groups.range(group)
            toggle.text = if (batch.full(range)) "取消本组" else "全选本组"
            toggle.isEnabled = !selectingGroup && range.any { batch.available(it) }
            toggle.alpha = if (toggle.isEnabled) 1f else .4f
            start.text = "缓存 ${batch.count}"
            start.isEnabled = batch.count > 0
            start.alpha = if (start.isEnabled) 1f else .5f
        }
    }
    fun refresh() {
        updateButtons()
        jump.text = if (selectingGroup) "返回目录" else groups.label(group, ordinal) + " ▾"
        prev.isEnabled = !selectingGroup && group > 0
        next.isEnabled = !selectingGroup && group < groups.count - 1
        prev.alpha = if (prev.isEnabled) 1f else 0.35f
        next.alpha = if (next.isEnabled) 1f else 0.35f
        list.adapter?.notifyDataSetChanged()
        val pos = when {
            selectingGroup -> group
            current in groups.range(group) -> current - groups.range(group).first
            else -> 0
        }
        list.post {
            if (panel.isShowing) manager.scrollToPositionWithOffset(pos, if (pos == 0) 0 else (list.height - dp(40)).coerceAtLeast(0) / 2)
        }
    }
    class Entry(val labelView: TextView) : RecyclerView.ViewHolder(labelView)
    list.adapter = object : RecyclerView.Adapter<Entry>() {
        override fun getItemCount(): Int = if (selectingGroup) groups.count else groups.range(group).count()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Entry(TextView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            minHeight = dp(37)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textSize = 13f
            isFocusable = true
        })

        override fun onBindViewHolder(holder: Entry, position: Int) {
            val groupsShown = selectingGroup
            val index = if (groupsShown) position else groups.range(group).first + position
            val activeRow = if (groupsShown) position == group else batch?.selected(index) ?: (current == index)
            val enabled = groupsShown || batch == null || batch.available(index)
            with(holder.labelView) {
                isEnabled = enabled
                alpha = if (enabled) 1f else .55f
                text = when {
                    groupsShown -> groups.label(position, ordinal)
                    batch == null -> label(index)
                    !enabled -> "已存 · ${label(index)}"
                    activeRow -> "✓  ${label(index)}"
                    else -> "○  ${label(index)}"
                }
                typeface = if (activeRow) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setBackgroundResource(if (activeRow) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setOnClickListener {
                    if (groupsShown) {
                        group = index
                        selectingGroup = false
                        refresh()
                    } else if (batch != null) {
                        batch.toggle(index)
                        notifyItemChanged(position)
                        updateButtons()
                    } else {
                        panel.dismiss()
                        choose(index)
                    }
                }
            }
        }
    }
    prev.setOnClickListener { group--; refresh() }
    next.setOnClickListener { group++; refresh() }
    jump.setOnClickListener { selectingGroup = !selectingGroup; refresh() }
    active.setOnClickListener { group = groups.groupOf(current); selectingGroup = false; refresh() }
    panel.show()
    refresh()
}

internal fun <T> Activity.swipeableListPanel(
    title: String,
    items: MutableList<T>,
    activeIndex: Int,
    label: (T) -> String,
    keyOf: (T) -> Any,
    deleteLabel: Int,
    onDelete: (T) -> Unit,
    onChoose: (T) -> Unit,
) {
    if (items.isEmpty()) return
    val panel = WatchPanel(this, title)
    val list = RecyclerView(this).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
    }
    panel.listBody(list, list)
    val manager = watchListLayout(panel.surface)
    list.layoutManager = manager
    list.enableRectangularMotion()
    val swipe = SwipeRevealTouchListener(list)
    list.addOnItemTouchListener(swipe)

    class Holder(val row: SwipeRevealRow) : RecyclerView.ViewHolder(row) {
        val labelView: TextView = row.findViewById(R.id.rowContent)
    }

    var currentActive = activeIndex
    val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = layoutInflater.inflate(R.layout.item_bookmark_row, parent, false) as SwipeRevealRow
            return Holder(row)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val active = position == currentActive
            holder.labelView.apply {
                text = label(item)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setBackgroundResource(if (active) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet)
                setOnClickListener {
                    if (holder.row.dismissAction()) return@setOnClickListener
                    panel.dismiss()
                    onChoose(item)
                }
            }
            holder.row.bindSwipeAction(
                label = deleteLabel,
                onDelete = {
                    val idx = items.indexOf(item)
                    if (idx >= 0) {
                        items.removeAt(idx)
                        if (idx == currentActive) currentActive = -1
                        else if (idx < currentActive) currentActive--
                        onDelete(item)
                        if (items.isEmpty()) {
                            panel.dismiss()
                        } else {
                            notifyDataSetChanged()
                        }
                    }
                },
                pillText = R.string.library_delete,
                itemKey = keyOf(item),
            )
        }
    }
    list.adapter = adapter
    panel.show()
    if (activeIndex > 0) {
        list.post { if (panel.isShowing) manager.scrollToPosition(activeIndex) }
    }
}
