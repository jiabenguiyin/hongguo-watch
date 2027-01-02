package com.hongguo.watch.ui

import android.os.Bundle
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.TimeLockStore
import com.hongguo.watch.data.ViewingReminders
import com.hongguo.watch.databinding.PanelBedtimeBinding
import com.hongguo.watch.databinding.ActivityTimeLockBinding
import com.hongguo.watch.databinding.PanelTimePinBinding
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 手表深色「时间管理」：时间锁开关、单日时长、PIN 确认。 */
class TimeLockActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityTimeLockBinding
    private lateinit var toolbarClock: WatchToolbarClock
    private val timeLock get() = (application as HongguoWatchApp).container.timeLock
    private var suppressSwitch = false
    private var reminders = ViewingReminders()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTimeLockBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.useRoundLayout(this)) {
            (binding.timeLockScroll.getChildAt(0) as android.widget.LinearLayout).splitRoundSettingsGroups()
        }
        binding.timeLockScroll.useWatchScroll(binding.root, cards = true)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.timeLockRoot, topChrome = binding.timeLockToolbar,
            scrollBodies = listOf(binding.timeLockScroll),
        )
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)

        binding.backButton.setOnClickListener { finish() }
        binding.dailyLimitButton.setOnClickListener { showLimitDialog() }
        binding.restIntervalButton.setOnClickListener { showRestInterval() }
        binding.sleepTimeButton.setOnClickListener { showBedtime() }
        binding.timeLockSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (checked) {
                // 先收回开关，设好 PIN 再打开
                setSwitchQuiet(false)
                promptEnableWithPin()
            } else {
                setSwitchQuiet(true)
                promptDisableWithPin()
            }
        }
        binding.restReminderSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch { timeLock.setRestReminder(checked) }
        }
        binding.sleepReminderSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch { timeLock.setSleepReminder(checked) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.timeLockRoot, topChrome = binding.timeLockToolbar,
            scrollBodies = listOf(binding.timeLockScroll),
        )
        refreshUi()
    }

    private fun setSwitchQuiet(checked: Boolean) {
        suppressSwitch = true
        binding.timeLockSwitch.isChecked = checked
        suppressSwitch = false
    }

    private fun refreshUi() {
        lifecycleScope.launch {
            val enabled = timeLock.enabledNow()
            val limit = timeLock.dailyLimitMinutesNow()
            val used = timeLock.usedMsToday()
            reminders = timeLock.reminders.first()
            suppressSwitch = true
            binding.timeLockSwitch.isChecked = enabled
            binding.restReminderSwitch.isChecked = reminders.restEnabled
            binding.sleepReminderSwitch.isChecked = reminders.bedtimeEnabled
            binding.restIntervalValue.text = getString(R.string.menu_rest_minutes, reminders.restMinutes)
            binding.sleepTimeValue.text = ViewingReminders.clockLabel(reminders.bedtime)
            suppressSwitch = false
            binding.dailyLimitStatus.text = TimeLockStore.formatLimitLabel(limit)
            binding.usageLabel.text = if (enabled) {
                getString(R.string.menu_time_today, used / 60_000L)
            } else getString(R.string.menu_time_off)
            binding.usageLimit.text = getString(R.string.menu_time_limit, TimeLockStore.formatLimitLabel(limit))
            binding.usageBar.isVisible = enabled
            binding.usageBar.progress = WatchPresentation.episodeProgress(used, limit * 60_000L) ?: 0
        }
    }

    private fun promptEnableWithPin() {
        askPin(
            title = R.string.time_lock_set_pin_title,
            hint = R.string.time_lock_set_pin_hint,
            positive = R.string.update_ok,
        ) { firstPin ->
            confirmEnablePin(firstPin)
        }
    }

    private fun confirmEnablePin(firstPin: String) {
        askPin(
            title = R.string.time_lock_confirm_pin_title,
            hint = R.string.time_lock_confirm_pin_hint,
            positive = R.string.time_lock_enable_action,
        ) { secondPin ->
            if (firstPin != secondPin) {
                Toast.makeText(this, R.string.time_lock_pin_mismatch, Toast.LENGTH_SHORT).show()
                return@askPin
            }
            lifecycleScope.launch {
                timeLock.enableWithPin(firstPin)
                Toast.makeText(this@TimeLockActivity, R.string.time_lock_enabled_toast, Toast.LENGTH_SHORT)
                    .show()
                refreshUi()
            }
        }
    }

    private fun promptDisableWithPin() {
        askPin(
            title = R.string.time_lock_enter_pin_title,
            hint = R.string.time_lock_set_pin_hint,
            positive = android.R.string.ok,
            onCancel = { refreshUi() },
        ) { pin ->
            lifecycleScope.launch {
                if (timeLock.disable(pin)) {
                    Toast.makeText(this@TimeLockActivity, R.string.time_lock_disabled_toast, Toast.LENGTH_SHORT)
                        .show()
                    refreshUi()
                } else {
                    Toast.makeText(this@TimeLockActivity, R.string.time_lock_pin_wrong, Toast.LENGTH_SHORT).show()
                    refreshUi()
                }
            }
        }
    }

    private fun showLimitDialog() {
        val options = TimeLockStore.LIMIT_OPTIONS_MINUTES
        lifecycleScope.launch {
            val current = timeLock.dailyLimitMinutesNow()
            val checked = options.indexOf(TimeLockStore.normalizeLimit(current)).coerceAtLeast(0)
            showWatchChoice(
                R.string.time_lock_daily_limit, options.map { TimeLockStore.formatLimitLabel(it) },
                checked, allowPairs = true,
            ) { index ->
                lifecycleScope.launch {
                    timeLock.setDailyLimitMinutes(options[index])
                    refreshUi()
                }
            }
        }
    }

    private fun showRestInterval() {
        val options = ViewingReminders.intervals
        showWatchChoice(
            R.string.time_lock_rest_interval,
            options.map { getString(R.string.menu_rest_minutes, it) },
            options.indexOf(reminders.restMinutes),
            allowPairs = true,
        ) { index ->
            lifecycleScope.launch {
                timeLock.setRestMinutes(options[index])
                refreshUi()
            }
        }
    }

    private fun showBedtime() {
        val panel = WatchPanel(this, getText(R.string.time_lock_sleep_time))
        val picker = PanelBedtimeBinding.inflate(layoutInflater)
        val formatter = android.widget.NumberPicker.Formatter { it.toString().padStart(2, '0') }
        picker.bedHour.apply {
            minValue = 0
            maxValue = 23
            setFormatter(formatter)
            value = reminders.bedtime / 60
        }
        picker.bedMinute.apply {
            minValue = 0
            maxValue = 59
            setFormatter(formatter)
            value = reminders.bedtime % 60
        }
        panel.body(picker.root)
        panel.actions(getText(R.string.display_apply)) {
            val time = picker.bedHour.value * 60 + picker.bedMinute.value
            panel.dismiss()
            lifecycleScope.launch {
                timeLock.setSleepMinute(time)
                refreshUi()
            }
        }
        panel.show()
    }

    private fun askPin(
        title: Int,
        hint: Int,
        positive: Int,
        onCancel: (() -> Unit)? = null,
        onOk: (String) -> Unit,
    ) {
        val fields = PanelTimePinBinding.inflate(layoutInflater)
        fields.pinHint.setText(hint)
        val panel = WatchPanel(this, getText(title))
        panel.body(fields.root)
        panel.setOnCancelListener { onCancel?.invoke() }
        panel.actions(getText(positive)) {
            val pin = fields.pinInput.text?.toString().orEmpty()
            if (!TimeLockStore.isValidPin(pin)) {
                fields.pinError.isVisible = true
                fields.pinInput.requestFocus()
            } else {
                panel.dismiss()
                onOk(pin)
            }
        }
        panel.show()
        fields.pinInput.requestFocus()
    }
}
