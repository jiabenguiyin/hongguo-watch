package com.hongguo.watch.ui

import android.app.Activity
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.R
import com.hongguo.watch.data.TimeLockStore
import com.hongguo.watch.databinding.PanelTimePinBinding
import java.lang.ref.WeakReference
import kotlinx.coroutines.launch

/**
 * 时间锁门禁（防沉迷）：每日观看额度用尽后锁定应用，直到输入 4 位 PIN。
 */
object TimeLockGate {
    // 页面重建、读设置协程被取消时，旧窗口不能阻止新页面显示密码框。
    private var current = WeakReference<WatchPanel>(null)
    private fun showingOn(activity: Activity) =
        current.get()?.let { it.ownerActivity === activity && it.isShowing } == true

    /** 若已超额则弹出锁定对话框。 */
    fun enforceIfBlocked(
        activity: Activity,
        timeLock: TimeLockStore,
        onUnlocked: (() -> Unit)? = null,
        finishIfCancel: Boolean = false,
    ) {
        if (showingOn(activity)) return
        val owner = activity as? LifecycleOwner ?: return
        owner.lifecycleScope.launch {
            if (!timeLock.isBlocked()) return@launch
            showLockDialog(
                activity = activity,
                timeLock = timeLock,
                onUnlocked = onUnlocked,
                onCancel = {
                    if (finishIfCancel) activity.finish()
                },
            )
        }
    }

    fun showLockDialog(
        activity: Activity,
        timeLock: TimeLockStore,
        onUnlocked: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
    ) {
        if (showingOn(activity)) return
        val owner = activity as? LifecycleOwner ?: return
        owner.lifecycleScope.launch {
            val limitLabel = TimeLockStore.formatLimitLabel(timeLock.dailyLimitMinutesNow())
            if (activity.isFinishing || activity.isDestroyed || showingOn(activity)) return@launch
            val fields = PanelTimePinBinding.inflate(activity.layoutInflater)
            fields.pinHint.text = activity.getString(R.string.time_lock_limit_reached_body, limitLabel)
            val dialog = WatchPanel(
                activity, activity.getText(R.string.time_lock_limit_reached_title), showBack = false,
            )
            dialog.body(fields.root)
            dialog.setCancelable(false)
            dialog.setOnCancelListener { onCancel?.invoke() }
            var checking = false
            dialog.actions(activity.getText(R.string.cd_unlock), activity.getText(R.string.update_later)) {
                if (checking) return@actions
                val pin = fields.pinInput.text?.toString().orEmpty()
                if (!TimeLockStore.isValidPin(pin)) {
                    fields.pinError.setText(R.string.time_lock_set_pin_hint)
                    fields.pinError.isVisible = true
                    return@actions
                }
                checking = true
                owner.lifecycleScope.launch checkPin@{
                    try {
                        if (timeLock.unlockToday(pin)) {
                            if (!dialog.isShowing) return@checkPin
                            dialog.dismiss()
                            Toast.makeText(activity, R.string.time_lock_unlocked_toast, Toast.LENGTH_SHORT).show()
                            onUnlocked?.invoke()
                        } else {
                            fields.pinInput.text?.clear()
                            fields.pinError.setText(R.string.time_lock_pin_wrong)
                            fields.pinError.isVisible = true
                        }
                    } finally {
                        checking = false
                    }
                }
            }
            dialog.show()
            current = WeakReference(dialog)
            fields.pinInput.requestFocus()
        }
    }
}
