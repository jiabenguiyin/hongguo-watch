// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.content.Context
import android.util.SparseBooleanArray
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.WrapperListAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.hongguo.watch.R

/**
 * 手表深色弹窗：统一 Builder / 近全宽展示，并在列表适配器层强制浅色字，
 * 避免个别 ROM 忽略 theme 的 textColorAlertDialogListItem（黑底黑字）。
 *
 * 包装 adapter 时必须保留 ListView 的单选/多选勾选态，否则设置项打开后右侧空圈。
 */
object WatchAlertDialogs {
    fun builder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(context, R.style.Theme_HongguoWatch_AlertDialog)

    /**
     * 展示手表弹窗：近全宽、深色底、按钮非全大写，并对 list/single/multi 列表项钉白字。
     * 不覆盖调用方已设置的 [AlertDialog.setOnShowListener]。
     */
    fun show(activity: Activity, dialog: AlertDialog): AlertDialog {
        dialog.show()
        dialog.window?.let { window ->
            window.setLayout(
                WatchUi.dialogContentWidthPx(activity),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
            window.setBackgroundDrawableResource(R.drawable.bg_alert_dialog)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isAllCaps = false
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isAllCaps = false
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isAllCaps = false
        ensureListContrast(dialog)
        dialog.listView?.post { ensureListContrast(dialog) }
        return dialog
    }

    /** 包装 ListView adapter，保证每一行 text1 / TextView 为浅色，并保留勾选。 */
    fun ensureListContrast(dialog: AlertDialog) {
        val listView = dialog.listView ?: return
        val color = ContextCompat.getColor(dialog.context, R.color.text_primary)
        val current = listView.adapter ?: return
        if (current is HighContrastListAdapter) {
            tintVisible(listView, color)
            return
        }
        val base = if (current is WrapperListAdapter) {
            current.wrappedAdapter ?: current
        } else {
            current
        }
        val snapshot = ChoiceSnapshot.capture(listView)
        listView.adapter = HighContrastListAdapter(base, color)
        snapshot.restore(listView)
        tintVisible(listView, color)
    }

    private fun tintVisible(listView: ViewGroup, color: Int) {
        for (index in 0 until listView.childCount) {
            tintRow(listView.getChildAt(index), color)
        }
    }

    private fun tintRow(row: View?, color: Int) {
        if (row == null) return
        (row as? TextView)?.setTextColor(color)
        row.findViewById<TextView>(android.R.id.text1)?.setTextColor(color)
    }

    /** 替换 adapter 前记下勾选，setAdapter 会清空 choice。 */
    internal data class ChoiceSnapshot(
        val choiceMode: Int,
        val checkedPosition: Int,
        val checkedPositions: IntArray,
    ) {
        fun restore(listView: ListView) {
            when (choiceMode) {
                AbsListView.CHOICE_MODE_SINGLE -> {
                    if (checkedPosition >= 0) listView.setItemChecked(checkedPosition, true)
                }
                AbsListView.CHOICE_MODE_MULTIPLE,
                AbsListView.CHOICE_MODE_MULTIPLE_MODAL,
                -> {
                    for (position in checkedPositions) {
                        listView.setItemChecked(position, true)
                    }
                }
            }
        }

        companion object {
            fun capture(listView: ListView): ChoiceSnapshot {
                val mode = listView.choiceMode
                val single = listView.checkedItemPosition
                val multi = checkedKeys(listView.checkedItemPositions)
                return ChoiceSnapshot(mode, single, multi)
            }

            private fun checkedKeys(positions: SparseBooleanArray?): IntArray {
                if (positions == null || positions.size() == 0) return IntArray(0)
                val out = ArrayList<Int>(positions.size())
                for (index in 0 until positions.size()) {
                    if (positions.valueAt(index)) out.add(positions.keyAt(index))
                }
                return out.toIntArray()
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ChoiceSnapshot) return false
            return choiceMode == other.choiceMode &&
                checkedPosition == other.checkedPosition &&
                checkedPositions.contentEquals(other.checkedPositions)
        }

        override fun hashCode(): Int {
            var result = choiceMode
            result = 31 * result + checkedPosition
            result = 31 * result + checkedPositions.contentHashCode()
            return result
        }
    }

    private class HighContrastListAdapter(
        private val delegate: ListAdapter,
        private val textColor: Int,
    ) : ListAdapter by delegate {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = delegate.getView(position, convertView, parent)
            tintRow(view, textColor)
            return view
        }
    }
}
