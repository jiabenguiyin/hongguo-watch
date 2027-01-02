// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.Audience
import com.hongguo.watch.data.InterestGroup
import com.hongguo.watch.data.ViewingInterests
import com.hongguo.watch.data.ViewingState
import com.hongguo.watch.databinding.ActivityViewingInterestsBinding
import kotlinx.coroutines.launch

class ViewingInterestsActivity : WatchDisplayActivity() {
    private lateinit var ui: ActivityViewingInterestsBinding
    private val store get() = (application as HongguoWatchApp).container.viewingInterests
    private var state = ViewingState()
    private var draft = ViewingInterests()
    private var group = InterestGroup.THEME
    private var dirty = false
    private var editVersion = 0L
    private var saving = false
    private val compact by lazy { WatchUi.isCompactWatch(this) }
    private fun dp(n: Int) = WatchUi.dp(this, n.toFloat())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityViewingInterestsBinding.inflate(layoutInflater)
        setContentView(ui.root)
        if (compact) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(ui.root, topChrome = ui.toolbar, bottomChrome = ui.actions,
            pillHeight = ui.save.minimumHeight)
        WatchToolbarClock(this, ui.toolbarClock)
        listOf(ui.title, ui.clear, ui.save, ui.askXiaoguo).forEach(WatchUi::fitButtonLabel)
        ui.scroll.useWatchScroll(ui.root, cards = WatchUi.useRoundLayout(this),
            roundGroups = listOf(ui.choices))
        ui.back.setOnClickListener { finish() }
        ui.askXiaoguo.setOnClickListener { XiaoguoActivity.suggest(this) }
        ui.clear.setOnClickListener {
            // Clearing visible likes must not erase hidden phone-side dislikes.
            draft = ViewingInterests(avoided = state.value.avoided)
            changed()
            render()
        }
        ui.save.setOnClickListener {
            if (!store.isCurrent(state)) return@setOnClickListener
            if (state.signedIn) {
                state.unavailable(draft)?.let { tag ->
                    Toast.makeText(this, getString(R.string.interests_removed, tag), Toast.LENGTH_LONG).show()
                    group = draft.labels.getValue(tag)
                    render()
                    ui.scroll.scrollTo(0, 0)
                    return@setOnClickListener
                }
                val original = state
                val target = draft
                val message = getString(R.string.interests_cloud_confirm) +
                    if (target.audience != original.value.audience) "\n" + getString(R.string.interests_channel_notice) else ""
                confirmWatchAction(R.string.interests_title, message, R.string.interests_cloud_save) {
                    if (saving || original.scope != state.scope) return@confirmWatchAction
                    saving = true
                    render()
                    lifecycleScope.launch {
                        try {
                            if (store.saveToCloud(original, target)) {
                                Toast.makeText(this@ViewingInterestsActivity, R.string.interests_cloud_done, Toast.LENGTH_SHORT).show()
                                finish()
                            } else Toast.makeText(this@ViewingInterestsActivity,
                                R.string.interests_cloud_failed, Toast.LENGTH_LONG).show()
                        } finally {
                            saving = false
                            render()
                        }
                    }
                }
            } else if (store.saveGuest(state.scope, draft)) {
                Toast.makeText(this, R.string.interests_saved, Toast.LENGTH_SHORT).show()
                finish()
            } else Toast.makeText(this, R.string.interests_changed, Toast.LENGTH_SHORT).show()
        }
        ui.source.setOnClickListener {
            if (!state.signedIn || state.loading || saving) return@setOnClickListener
            val slot = state.scope
            fun refresh() {
                if (state.scope != slot) return
                lifecycleScope.launch {
                    val version = editVersion
                    store.inherit(slot)
                    val result = store.state.value
                    if (result.scope != slot || !store.isCurrent(result)) return@launch
                    if (result.source == ViewingState.Source.CLOUD && !result.failed) {
                        draft = if (version == editVersion) result.value
                            else result.value.withEdits(state.value, draft)
                        dirty = draft != result.value
                        state = result
                        render()
                    } else Toast.makeText(this@ViewingInterestsActivity,
                        R.string.interests_failed_local, Toast.LENGTH_SHORT).show()
                }
            }
            if (dirty) {
                confirmWatchAction(R.string.interests_title, getText(R.string.interests_reload),
                    R.string.interests_refresh, onConfirm = ::refresh)
            } else refresh()
        }
        group = InterestGroup.entries.firstOrNull { it.name == savedInstanceState?.getString("section") }
            ?: InterestGroup.THEME
        savedInstanceState?.getString("draft")?.let { raw ->
            ViewingInterests.decode(raw)?.let { restored ->
                state = ViewingState(
                    scope = savedInstanceState.getString("scope").orEmpty(),
                    value = ViewingInterests.decode(savedInstanceState.getString("base")) ?: ViewingInterests(),
                )
                draft = restored
                dirty = true
            }
        }
        store.bind(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                store.state.collect { update ->
                    if (!store.isCurrent(update)) return@collect
                    if (update.scope != state.scope) dirty = false
                    if (!dirty) draft = update.value
                    else if (!saving && update.value != state.value) {
                        draft = update.value.withEdits(state.value, draft)
                        dirty = draft != update.value
                    }
                    state = update
                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("section", group.name)
        if (dirty) {
            outState.putString("draft", draft.encode())
            outState.putString("base", state.value.encode())
            outState.putString("scope", state.scope)
        }
    }

    private fun render(): Unit = with(ui) {
        val inherited = state.source == ViewingState.Source.CLOUD
        source.setText(when {
            saving -> R.string.interests_cloud_busy
            state.source == ViewingState.Source.LOADING || state.loading -> R.string.interests_busy
            !state.signedIn -> R.string.interests_guest
            state.source == ViewingState.Source.CACHED -> R.string.interests_cached
            inherited && state.value.empty -> R.string.interests_no_selection
            inherited -> R.string.interests_inherit
            else -> R.string.interests_failed
        })
        source.isEnabled = state.signedIn && !state.loading && !saving
        source.minHeight = dp(if (state.signedIn) 32 else 22)
        source.setTextColor(getColor(if (source.isEnabled) R.color.watch_blue else R.color.watch_label))
        audiences.removeAllViews()
        Audience.entries.forEach { option ->
            addChip(audiences, option.label, option == draft.audience) {
                draft = draft.copy(audience = option)
                changed()
                audiences.children.forEachIndexed { i, view -> view.isSelected = i == option.ordinal }
                refreshActions()
            }
        }
        sections.removeAllViews()
        val groups = InterestGroup.entries.filter { state.choices(it, draft).isNotEmpty() }
        if (group !in groups) group = groups.firstOrNull() ?: InterestGroup.THEME
        groups.forEach { section ->
            val chip = addChip(sections, if (compact) section.short else section.title, group == section) {
                if (group != section) {
                    group = section
                    render()
                }
            }
            chip.contentDescription = section.title
            chip.setBackgroundResource(R.drawable.bg_watch_action_press)
            chip.setTextColor(getColor(if (section == group) R.color.watch_rose else R.color.watch_label))
            if (section == group) chip.typeface = Typeface.DEFAULT_BOLD
        }
        choices.removeAllViews()
        val cells = state.choices(group, draft)
        val columns = if (WatchUi.dialogContentWidthPx(this@ViewingInterestsActivity) < dp(164)) 2 else 3
        cells.chunked(columns).forEach { labels ->
            val row = LinearLayout(this@ViewingInterestsActivity)
            for (label in labels) {
                addChip(row, label, label in draft.labels) { view ->
                    val next = draft.toggle(label, group)
                    if (next == draft) {
                        Toast.makeText(this@ViewingInterestsActivity,
                            getString(R.string.interests_max, ViewingInterests.MAX_LABELS), Toast.LENGTH_SHORT).show()
                    } else {
                        draft = next
                        changed()
                        if (state.options.isNotEmpty() && state.options[group]?.contains(label) != true) {
                            render()
                            return@addChip
                        }
                        view.isSelected = label in next.labels
                        refreshActions()
                    }
                }
            }
            repeat(columns - labels.size) { row.addView(Space(row.context), cellParams()) }
            choices.addView(row, -1, -2)
        }
        refreshActions()
    }

    private fun changed() {
        editVersion++
        dirty = draft != state.value
    }

    private fun refreshActions() {
        // Keep the grid fixed while selecting. A disappearing shortcut moves the next chip under a finger.
        ui.askXiaoguo.isEnabled = !saving
        ui.clear.isEnabled = (draft.labels.isNotEmpty() || draft.audience != null) && !saving
        ui.save.isEnabled = !saving && dirty && state.canSubmit(draft)
        ui.clear.alpha = if (ui.clear.isEnabled) 1f else .46f
        ui.save.alpha = if (ui.save.isEnabled) 1f else .46f
        ui.save.text = when {
            state.signedIn && draft.labels.isNotEmpty() -> getString(R.string.interests_sync_count, draft.labels.size)
            state.signedIn -> getString(R.string.interests_sync)
            draft.labels.isEmpty() -> getString(R.string.interests_commit)
            else -> getString(R.string.interests_commit_count, draft.labels.size)
        }
    }

    private fun cellParams() = LinearLayout.LayoutParams(0, dp(if (compact) 34 else 44), 1f).apply {
        setMargins(dp(2), dp(2), dp(2), dp(2))
    }

    private fun addChip(parent: LinearLayout, label: String, selected: Boolean, click: (View) -> Unit): TextView {
        val chip = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            includeFontPadding = false
            textSize = if (compact) 12f else 15f
            setTextColor(getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_menu_option)
            isSelected = selected
            isEnabled = !saving
            isFocusable = true
            setPadding(dp(2), 0, dp(2), 0)
            WatchUi.fitButtonLabel(this)
            setOnClickListener { click(it) }
        }
        val params = cellParams()
        if (compact && parent === ui.sections) {
            params.height = dp(30)
            params.topMargin = 0
            params.bottomMargin = 0
        }
        parent.addView(chip, params)
        return chip
    }
}
