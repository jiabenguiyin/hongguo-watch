package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import androidx.activity.addCallback
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.db.FavoriteEntity
import com.hongguo.watch.data.db.WatchHistoryEntity
import com.hongguo.watch.data.redfruit.RedfruitAccountError
import com.hongguo.watch.data.redfruit.RedfruitAccountState
import com.hongguo.watch.data.redfruit.RedfruitInitialMergeChoice
import com.hongguo.watch.data.redfruit.RedfruitLoginMode
import com.hongguo.watch.data.redfruit.RedfruitWriteSyncStatus
import com.hongguo.watch.data.redfruit.SyncIssue
import com.hongguo.watch.databinding.ActivityAccountSyncBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AccountSyncActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAccountSyncBinding
    private val container get() = (application as HongguoWatchApp).container
    private val account get() = container.redfruitAccount
    private val cloudAdapter by lazy { RedfruitCloudAdapter(::openCloudRow, ::openCloudDetail) }
    private var cloudMode: CloudMode? = null
    private var visibleLoginMode: RedfruitLoginMode? = null
    private var shownQr: ByteArray? = null
    private var initialMergePromptShown = false
    private var showingAccountManagement = false
    private var dashboardScrollY = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountSyncBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cloudMode = CloudMode.entries.firstOrNull { it.name == savedInstanceState?.getString(STATE_CLOUD_MODE) }
        showingAccountManagement = savedInstanceState?.getBoolean(STATE_MANAGE_ACCOUNT) == true
        dashboardScrollY = savedInstanceState?.getInt(STATE_DASHBOARD_SCROLL_Y) ?: 0
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.accountSyncRoot, topChrome = binding.accountToolbar,
            scrollBodies = listOf(binding.accountScroll, binding.cloudLibraryList),
        )
        binding.accountScroll.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) resizeQr()
        }
        WatchToolbarClock(this, binding.toolbarClock)
        if (WatchUi.useRoundLayout(this)) {
            for (field in listOf(binding.phoneNumber, binding.smsCode, binding.sendSmsButton)) {
                field.updateLayoutParams { height = WatchUi.dp(this@AccountSyncActivity, 36f) }
            }
            binding.cancelPhoneButton.updateLayoutParams { height = WatchUi.dp(this@AccountSyncActivity, 32f) }
        }
        binding.accountScroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitLoginBrand() }

        binding.accountScroll.useWatchScroll(
            binding.root, cards = WatchUi.useRoundLayout(this),
            roundGroups = listOf(binding.loginMethods, binding.accountDashboard, binding.manageAccountPanel),
            allowCards = { !binding.pairingPanel.isVisible && !binding.phonePanel.isVisible },
        )
        binding.accountScroll.useRectangularScroll(
            groups = listOf(binding.accountDashboard, binding.manageAccountPanel), includeDirectRows = false,
        )
        binding.cloudLibraryList.enableRectangularMotion()
        binding.cloudLibraryList.layoutManager = watchListLayout(binding.root)
        if (WatchUi.useRoundLayout(this)) binding.cloudLibraryList.itemAnimator = null
        binding.cloudLibraryList.adapter = cloudAdapter
        onBackPressedDispatcher.addCallback(this) { navigateBack() }
        binding.backButton.setOnClickListener { navigateBack() }
        binding.pairButton.setOnClickListener { account.startQr() }
        binding.phoneButton.setOnClickListener { account.startPhone() }
        binding.specialLoginButton.setOnClickListener {
            startActivity(Intent(this, SpecialLoginActivity::class.java))
        }
        binding.exportLoginButton.setOnClickListener {
            startActivity(Intent(this, SpecialLoginActivity::class.java)
                .putExtra(SpecialLoginActivity.EXTRA_EXPORT, true))
        }
        binding.retryQrButton.setOnClickListener { account.startQr() }
        binding.cancelPairingButton.setOnClickListener { account.cancelLogin() }
        binding.cancelPhoneButton.setOnClickListener {
            hideKeyboard()
            account.cancelLogin()
        }
        binding.sendSmsButton.setOnClickListener {
            hideKeyboard()
            account.sendSms(binding.phoneNumber.text?.toString().orEmpty())
        }
        binding.verifySmsButton.setOnClickListener {
            hideKeyboard()
            account.verifySms(binding.smsCode.text?.toString().orEmpty())
        }
        binding.checkMfaButton.setOnClickListener { account.checkMfa() }
        binding.cloudHistoryButton.setOnClickListener { showCloud(CloudMode.HISTORY) }
        binding.cloudFavoritesButton.setOnClickListener { showCloud(CloudMode.FAVORITES) }
        binding.cloudHistoryTab.setOnClickListener { showCloud(CloudMode.HISTORY) }
        binding.cloudFavoritesTab.setOnClickListener { showCloud(CloudMode.FAVORITES) }
        binding.syncButton.setOnClickListener {
            if (account.status.value.needsInitialMergeChoice) {
                showInitialMergePrompt(account.status.value)
            } else if (account.status.value.autoSyncEnabled) {
                account.syncLocalNow()
            } else {
                account.refresh()
            }
        }
        binding.cloudRefreshButton.setOnClickListener { account.refresh() }
        binding.reviewConflictsButton.setOnClickListener {
            reviewConflicts(account.status.value.conflicts, account::resolveConflicts)
        }
        binding.syncLocalButton.setOnClickListener { confirmLocalSync() }
        binding.autoSyncSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !account.status.value.autoSyncEnabled) {
                binding.autoSyncSwitch.isChecked = false
                confirmEnableAutoSync()
            } else {
                account.setAutoSyncEnabled(checked)
            }
        }
        binding.signOutButton.setOnClickListener { confirmSignOut() }
        binding.manageAccountButton.setOnClickListener {
            dashboardScrollY = binding.accountScroll.scrollY
            showingAccountManagement = true
            render(account.status.value)
            binding.accountScroll.scrollTo(0, 0)
        }

        render(account.status.value)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { account.status.collect(::render) }
                launch {
                    while (isActive) {
                        val state = account.status.value
                        if (state.mode == RedfruitLoginMode.PHONE && state.smsRetryAt > 0) updateSmsButton(state)
                        delay(1_000)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        account.onForeground()
        recreateForDisplaySizeChange()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CLOUD_MODE, cloudMode?.name)
        outState.putBoolean(STATE_MANAGE_ACCOUNT, showingAccountManagement)
        outState.putInt(STATE_DASHBOARD_SCROLL_Y, dashboardScrollY)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    private fun navigateBack() {
        if (showingAccountManagement) {
            showingAccountManagement = false
            render(account.status.value)
            binding.accountScroll.post { binding.accountScroll.scrollTo(0, dashboardScrollY) }
            return
        }
        if (binding.cloudLibraryPanel.isVisible) {
            cloudMode = null
            render(account.status.value)
            return
        }
        if (account.status.value.mode != RedfruitLoginMode.CHOICE) {
            hideKeyboard()
            account.cancelLogin()
        }
        finish()
    }

    private fun fitLoginBrand() {
        binding.loginBrand.isVisible = binding.loginMethods.isVisible &&
            binding.accountScroll.height >= WatchUi.dp(this, 270f)
    }

    private fun render(state: RedfruitAccountState) {
        if (!::binding.isInitialized) return
        val signedIn = !state.accountName.isNullOrBlank()
        val qrMode = !signedIn && state.mode == RedfruitLoginMode.QR
        val phoneMode = !signedIn && state.mode == RedfruitLoginMode.PHONE
        val hasQr = qrMode && state.qrImage != null
        if (visibleLoginMode != state.mode) {
            visibleLoginMode = state.mode
            binding.accountScroll.scrollTo(0, 0)
            if (!phoneMode) binding.smsCode.text?.clear()
        }
        binding.accountStatus.isVisible = !signedIn && state.mode == RedfruitLoginMode.CHOICE
        binding.accountStatus.setText(
            if (state.restoring) R.string.account_sync_busy else R.string.redfruit_login_prompt,
        )
        binding.syncBusy.isVisible = !signedIn && state.busy && !hasQr && !state.restoring
        binding.syncBusy.setText(if (qrMode) R.string.redfruit_qr_loading else R.string.account_sync_busy)
        binding.syncError.isVisible = state.error != null
        state.error?.let { binding.syncError.setText(errorText(it)) }

        binding.loginMethods.isVisible = !signedIn && !state.restoring && state.mode == RedfruitLoginMode.CHOICE
        binding.phoneScanHint.isVisible = binding.loginMethods.isVisible ||
            (phoneMode && !state.smsRequested && !state.busy && state.error == null)
        binding.accountContent.gravity = if (binding.loginMethods.isVisible) Gravity.CENTER_VERTICAL else Gravity.TOP
        fitLoginBrand()
        binding.pairButton.isEnabled = !state.busy
        binding.phoneButton.isEnabled = !state.busy
        binding.specialLoginButton.isEnabled = !state.busy
        binding.specialLoginButton.alpha = if (state.busy) 0.55f else 1f
        binding.pairButton.alpha = if (state.busy) 0.55f else 1f
        binding.phoneButton.alpha = if (state.busy) 0.55f else 1f

        binding.pairingPanel.isVisible = qrMode
        binding.pairQr.isVisible = hasQr
        binding.retryQrButton.isVisible = qrMode && !hasQr && !state.busy
        binding.pairInstructions.isVisible = hasQr
        binding.pairInstructions.setText(
            if (state.qrScanned) R.string.redfruit_qr_scanned else R.string.redfruit_qr_instructions,
        )
        showQr(state.qrImage)

        binding.phonePanel.isVisible = phoneMode
        binding.phoneNumber.isEnabled = !state.busy && !state.smsRequested
        if (phoneMode) updateSmsButton(state)
        binding.smsCode.isVisible = state.smsRequested
        binding.verifySmsButton.isVisible = state.smsRequested
        binding.verifySmsButton.isEnabled = !state.busy
        binding.mfaMessage.isVisible = state.mfa != null
        binding.checkMfaButton.isVisible = state.mfa != null
        binding.checkMfaButton.isEnabled = !state.busy
        state.mfa?.let {
            binding.mfaMessage.text = getString(R.string.redfruit_sms_challenge, it.number, it.content)
        }

        if (!signedIn && !state.restoring) {
            cloudMode = null
            showingAccountManagement = false
        }
        val section = cloudMode.takeIf { signedIn }
        val inCloud = section != null
        val inManagement = signedIn && showingAccountManagement
        binding.accountScroll.isVisible = !inCloud
        binding.cloudLibraryPanel.isVisible = inCloud
        binding.toolbarClock.isVisible = WatchUi.useRoundLayout(this) || (!inCloud && WatchUi.availableWidthDp(this) >= 165)
        binding.cloudRefreshButton.isVisible = inCloud
        binding.accountTitle.setText(
            when {
                inCloud -> R.string.redfruit_cloud_title
                inManagement -> R.string.redfruit_manage_account
                qrMode -> R.string.redfruit_qr_login
                phoneMode -> R.string.redfruit_phone_login
                else -> R.string.account_sync_title
            },
        )

        binding.accountDashboard.isVisible = signedIn && !inCloud && !inManagement
        binding.manageAccountPanel.isVisible = inManagement
        if (!signedIn) cloudAdapter.submitList(emptyList())
        if (section != null) renderCloud(state, section)
        else if (inManagement) {
            binding.manageAccountName.text = state.accountName
            val canSignOut = !state.busy && state.writeSyncStatus != RedfruitWriteSyncStatus.RUNNING
            binding.signOutButton.isEnabled = canSignOut
            binding.exportLoginButton.isEnabled = canSignOut
            binding.signOutButton.alpha = if (canSignOut) 1f else 0.55f
        }
        else if (signedIn) renderDashboard(state)
    }

    private fun issueText(issue: SyncIssue): String = getString(when (issue) {
        SyncIssue.TIMEOUT -> R.string.sync_problem_timeout
        SyncIssue.CONNECTION -> R.string.account_sync_network_error
        SyncIssue.DNS -> R.string.sync_problem_dns
        SyncIssue.SESSION -> R.string.sync_problem_session
        SyncIssue.RATE_LIMIT -> R.string.sync_problem_limit
        SyncIssue.HISTORY -> R.string.sync_problem_history
        SyncIssue.FAVORITES -> R.string.sync_problem_favorites
        SyncIssue.BOTH -> R.string.sync_problem_both
        SyncIssue.SERVICE -> R.string.sync_problem_service
        SyncIssue.STORAGE -> R.string.account_sync_storage_error
    })

    private fun renderDashboard(state: RedfruitAccountState) {
        binding.accountAvatar.bindAccountAvatar(state.accountAvatarUrl)
        binding.accountName.text = state.accountName.orEmpty().ifBlank { getString(R.string.account_sync_title) }
        val failed = state.historyFailed || state.favoritesFailed
        val syncBusy = state.writeSyncStatus == RedfruitWriteSyncStatus.RUNNING
        binding.cloudOverviewStatus.text = when {
            state.historyLoading || state.favoritesLoading -> getString(R.string.redfruit_cloud_refreshing)
            syncBusy -> getString(R.string.redfruit_sync_running)
            state.writeSyncStatus == RedfruitWriteSyncStatus.FAILED && state.writeIssue != null ->
                issueText(state.writeIssue)
            failed && state.readIssue != null -> issueText(state.readIssue)
            state.historyFailed && state.favoritesFailed -> getString(R.string.redfruit_cloud_failed)
            failed -> getString(R.string.redfruit_cloud_partial)
            state.writeSyncStatus == RedfruitWriteSyncStatus.FAILED -> getString(R.string.redfruit_sync_failed)
            state.conflicts.isNotEmpty() -> getString(R.string.sync_review_needed)
            state.writeSyncStatus == RedfruitWriteSyncStatus.SUCCESS &&
                (state.uploadedHistoryCount > 0 || state.uploadedFavoriteCount > 0) -> getString(
                R.string.redfruit_sync_success_counts,
                state.uploadedHistoryCount,
                state.uploadedFavoriteCount,
            )
            // The result of a merge and the completeness of the history list are independent.
            state.writeSyncStatus == RedfruitWriteSyncStatus.SUCCESS &&
                state.history != null && state.favorites != null -> getString(R.string.redfruit_sync_success)
            state.history != null && state.favorites != null -> getString(R.string.redfruit_cloud_ready)
            else -> getString(R.string.redfruit_cloud_pending)
        }
        binding.cloudHistoryButton.text = cloudLabel(R.string.redfruit_cloud_history, state.history)
        binding.cloudFavoritesButton.text = cloudLabel(R.string.redfruit_cloud_favorites, state.favorites)
        if (binding.autoSyncSwitch.isChecked != state.autoSyncEnabled) {
            binding.autoSyncSwitch.isChecked = state.autoSyncEnabled
        }
        binding.autoSyncSwitch.isEnabled = !state.busy && !syncBusy
        binding.reviewConflictsButton.apply {
            isVisible = state.conflicts.isNotEmpty() && !state.needsInitialMergeChoice
            isEnabled = !state.busy && !syncBusy
            if (isVisible) text = getString(R.string.sync_review_count, state.outstandingCount)
        }
        binding.syncLocalButton.isVisible = !state.autoSyncEnabled
        binding.syncLocalButton.isEnabled = !state.busy && !syncBusy
        binding.syncLocalButton.alpha = if (state.busy || syncBusy) 0.55f else 1f
        // 自动同步开启时，常规核对状态已收进顶部头卡；仅在关闭自动同步或失败时单独提示
        val secondaryWriteStatus = when {
            state.reviewChanged && state.conflicts.isNotEmpty() -> getString(R.string.sync_review_changed)
            state.reviewBehind > 0 && state.conflicts.isNotEmpty() -> getString(R.string.sync_review_behind, state.reviewBehind)
            state.conflicts.isNotEmpty() -> null
            !state.autoSyncEnabled -> getString(R.string.redfruit_sync_disabled)
            state.writeSyncStatus == RedfruitWriteSyncStatus.SUCCESS && state.uploadedHistoryCount > 0 ->
                getString(R.string.redfruit_sync_phone_hint)
            else -> null
        }
        binding.writeSyncStatus.isVisible = secondaryWriteStatus != null
        if (secondaryWriteStatus != null) {
            binding.writeSyncStatus.text = secondaryWriteStatus
        }
        binding.syncButton.setText(
            when {
                syncBusy -> R.string.sync_in_progress
                state.autoSyncEnabled -> R.string.account_sync_sync_now
                else -> R.string.redfruit_cloud_refresh
            },
        )
        binding.syncButton.setBackgroundResource(
            if (state.autoSyncEnabled) R.drawable.bg_watch_primary else R.drawable.bg_watch_quiet,
        )
        binding.syncButton.paint.isFakeBoldText = state.autoSyncEnabled
        binding.syncButton.isEnabled = !state.busy && !syncBusy
        binding.syncButton.alpha = if (state.busy || syncBusy) 0.55f else 1f

        val recent = state.history.orEmpty().firstOrNull { it.episodeId.isNotBlank() || it.episodeNumber > 0 }
        binding.cloudResumeButton.isVisible = recent != null
        binding.cloudResumeButton.setOnClickListener(
            recent?.let { item -> android.view.View.OnClickListener { openCloudRow(historyRow(item)) } },
        )
        if (recent != null) {
            binding.cloudResumeButton.text = if (recent.episodeNumber > 0) {
                getString(R.string.redfruit_cloud_continue_episode, recent.episodeNumber, recent.seriesTitle)
            } else {
                getString(R.string.redfruit_cloud_continue_title, recent.seriesTitle)
            }
        }
        if (!state.needsInitialMergeChoice) {
            initialMergePromptShown = false
        } else {
            if (
                !state.accountName.isNullOrBlank() &&
                !state.busy &&
                state.writeSyncStatus != RedfruitWriteSyncStatus.RUNNING &&
                !initialMergePromptShown
            ) {
                showInitialMergePrompt(state)
            }
        }
    }

    private fun showInitialMergePrompt(state: RedfruitAccountState) {
        initialMergePromptShown = true
        val message = getString(
            R.string.redfruit_initial_merge_message,
            state.localHistoryCount,
            state.localFavoriteCount,
        )
        WatchPanel(this, getText(R.string.redfruit_initial_merge_title)).apply {
            message(message)
            option(context.getText(R.string.redfruit_initial_merge)) {
                account.resolveInitialMerge(RedfruitInitialMergeChoice.MERGE)
            }
            option(context.getText(R.string.redfruit_cloud_only)) {
                account.resolveInitialMerge(RedfruitInitialMergeChoice.CLOUD_ONLY)
            }
            option(context.getText(R.string.redfruit_initial_merge_later)) {}
            show()
        }
    }

    private fun confirmSignOut() {
        confirmWatchAction(
            R.string.redfruit_cloud_sign_out_confirm, getText(R.string.redfruit_cloud_sign_out_message),
            R.string.account_sync_sign_out,
        ) { account.signOut() }
    }

    private fun confirmEnableAutoSync() {
        confirmWatchAction(
            R.string.redfruit_auto_sync_confirm_title, getText(R.string.redfruit_auto_sync_confirm_message),
            R.string.redfruit_auto_sync,
        ) { account.setAutoSyncEnabled(true) }
    }

    private fun confirmLocalSync() {
        confirmWatchAction(
            R.string.redfruit_sync_local_confirm_title, getText(R.string.redfruit_sync_local_confirm_message),
            R.string.redfruit_sync_local,
        ) { account.syncLocalNow() }
    }

    private fun updateSmsButton(state: RedfruitAccountState) {
        val remaining = state.smsRetryAt - SystemClock.elapsedRealtime()
        val retrySeconds = (remaining.coerceAtLeast(0) + 999) / 1_000
        binding.sendSmsButton.isEnabled = !state.busy && remaining <= 0
        val label = if (retrySeconds > 0) getString(R.string.redfruit_send_delay, retrySeconds)
            else getString(R.string.redfruit_send_sms)
        if (binding.sendSmsButton.text.toString() != label) binding.sendSmsButton.text = label
    }

    private fun showCloud(mode: CloudMode) {
        if (cloudMode == mode) return
        cloudMode = mode
        render(account.status.value)
        binding.cloudLibraryList.scrollToPosition(0)
    }

    private fun renderCloud(state: RedfruitAccountState, mode: CloudMode) {
        val history = mode == CloudMode.HISTORY
        val rows = if (history) state.history?.map(::historyRow) else state.favorites?.map(::favoriteRow)
        val loading = if (history) state.historyLoading else state.favoritesLoading
        val failed = if (history) state.historyFailed else state.favoritesFailed
        val hasRows = !rows.isNullOrEmpty()
        val message = when {
            loading -> getString(R.string.redfruit_cloud_refreshing)
            failed && hasRows -> getString(R.string.redfruit_cloud_stale, rows.orEmpty().size)
            failed -> getString(R.string.redfruit_cloud_failed)
            rows == null -> getString(R.string.redfruit_cloud_pending)
            history && state.historyRead?.partial == true -> {
                val read = state.historyRead
                if (read.reported > read.received) {
                    getString(R.string.history_partial_counts, read.reported, read.received)
                } else getString(R.string.history_partial_detail)
            }
            rows.isEmpty() -> getString(
                if (history) R.string.redfruit_cloud_history_empty else R.string.redfruit_cloud_favorites_empty,
            )
            else -> null
        }
        binding.cloudLibraryList.isVisible = hasRows
        cloudAdapter.submitList(rows.orEmpty())
        binding.cloudLibraryStatus.isVisible = hasRows && message != null
        binding.cloudLibraryStatus.text = message
        binding.cloudEmpty.isVisible = !hasRows && message != null
        binding.cloudEmpty.text = message

        val active = ContextCompat.getColor(this, R.color.text_primary)
        val inactive = ContextCompat.getColor(this, R.color.text_secondary)
        binding.cloudHistoryTab.isSelected = history
        binding.cloudFavoritesTab.isSelected = !history
        binding.cloudHistoryTab.setTextColor(if (history) active else inactive)
        binding.cloudFavoritesTab.setTextColor(if (history) inactive else active)
        binding.cloudHistoryTab.text = cloudLabel(R.string.redfruit_cloud_history_tab, state.history)
        binding.cloudFavoritesTab.text = cloudLabel(R.string.redfruit_cloud_favorites_tab, state.favorites)
        binding.cloudRefreshButton.isEnabled = !state.busy
        binding.cloudRefreshButton.alpha = if (state.busy) 0.55f else 1f
    }

    private fun cloudLabel(label: Int, list: List<*>?): String =
        if (list == null) getString(label)
        else getString(R.string.redfruit_cloud_tab_count, getString(label), list.size)

    private fun historyRow(row: WatchHistoryEntity): RedfruitCloudRow {
        val total = if (row.episodeCount > 0) maxOf(row.episodeCount, row.episodeNumber) else 0
        val meta = when {
            row.episodeNumber > 0 && total > 0 ->
                getString(R.string.redfruit_cloud_episode_progress, row.episodeNumber, total)
            row.episodeNumber > 0 ->
                getString(R.string.redfruit_cloud_episode, row.episodeNumber)
            else ->
                getString(R.string.redfruit_cloud_history)
        }
        val progress = when {
            row.episodeNumber > 0 && total > 0 ->
                ((row.episodeNumber * 100) / total).coerceIn(1, 100)
            row.durationMs > 0 && row.positionMs > 0 ->
                ((row.positionMs.coerceIn(0, row.durationMs) * 100) / row.durationMs).toInt().takeIf { it > 0 }
            else -> null
        }
        return RedfruitCloudRow(
            seriesId = row.seriesId,
            title = row.seriesTitle,
            cover = row.cover,
            meta = meta,
            source = row.source,
            episodeId = row.episodeId,
            episodeNumber = row.episodeNumber,
            positionMs = container.repository.resumePositionMs(row),
            progressPercent = progress,
        )
    }

    private fun favoriteRow(row: FavoriteEntity): RedfruitCloudRow = RedfruitCloudRow(
        seriesId = row.seriesId,
        title = row.seriesTitle,
        cover = row.cover,
        meta = if (row.episodeCount > 0) {
            getString(R.string.favorite_progress_total, row.episodeCount)
        } else {
            getString(R.string.redfruit_cloud_favorites)
        },
        source = row.source,
    )

    private fun openCloudDetail(row: RedfruitCloudRow) {
        startActivity(
            Intent(this, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_SERIES_ID, row.seriesId)
                putExtra(DetailActivity.EXTRA_SERIES_TITLE, row.title)
                putExtra(DetailActivity.EXTRA_COVER, row.cover)
                putExtra(DetailActivity.EXTRA_SOURCE, row.source)
            },
        )
    }

    private fun openCloudRow(row: RedfruitCloudRow) {
        val intent = if (row.canResume) {
            Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_SERIES_ID, row.seriesId)
                putExtra(PlayerActivity.EXTRA_SERIES_TITLE, row.title)
                putExtra(PlayerActivity.EXTRA_COVER, row.cover)
                putExtra(PlayerActivity.EXTRA_SOURCE, row.source)
                putExtra(PlayerActivity.EXTRA_EPISODE_ID, row.episodeId.takeIf { it.isNotBlank() })
                putExtra(PlayerActivity.EXTRA_EPISODE_NUMBER, row.episodeNumber)
                putExtra(PlayerActivity.EXTRA_START_POSITION_MS, row.positionMs)
            }
        } else {
            Intent(this, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_SERIES_ID, row.seriesId)
                putExtra(DetailActivity.EXTRA_SERIES_TITLE, row.title)
                putExtra(DetailActivity.EXTRA_COVER, row.cover)
                putExtra(DetailActivity.EXTRA_SOURCE, row.source)
            }
        }
        startActivity(intent)
    }

    private fun showQr(bytes: ByteArray?) {
        if (bytes == null) {
            if (shownQr != null) {
                shownQr = null
                binding.pairQr.setImageDrawable(null)
            }
            return
        }
        if (shownQr?.contentEquals(bytes) == true) return
        shownQr = bytes
        binding.pairQr.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    private fun resizeQr() {
        val scroll = binding.accountScroll
        if (scroll.width <= 0 || scroll.height <= 0) return
        val margin = resources.getDimensionPixelSize(R.dimen.watch_pad)
        val maxSize = WatchUi.dp(this, if (WatchUi.isCompactWatch(this)) 156f else 196f)
        // Leave space for the panel's inset so the entire code is visible before scrolling.
        val size = minOf(scroll.width - 2 * margin, maxOf(scroll.height - 2 * margin, WatchUi.dp(this, 96f)), maxSize)
            .coerceAtLeast(1)
        val params = binding.pairQr.layoutParams
        if (params.width != size || params.height != size) {
            params.width = size
            params.height = size
            binding.pairQr.layoutParams = params
        }
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun errorText(error: RedfruitAccountError): Int = when (error) {
        RedfruitAccountError.NETWORK -> R.string.account_sync_network_error
        RedfruitAccountError.SERVICE -> R.string.account_sync_service_error
        RedfruitAccountError.QR_EXPIRED -> R.string.account_sync_pairing_expired
        RedfruitAccountError.PHONE_NUMBER -> R.string.redfruit_phone_number_error
        RedfruitAccountError.PHONE_CODE -> R.string.redfruit_phone_code_error
        RedfruitAccountError.PHONE_EXPIRED -> R.string.redfruit_phone_expired
        RedfruitAccountError.PHONE_WAIT -> R.string.redfruit_phone_wait
        RedfruitAccountError.VERIFY_REQUIRED -> R.string.redfruit_verify_required
        RedfruitAccountError.CLOUD_SESSION -> R.string.redfruit_account_unavailable
        RedfruitAccountError.STORAGE -> R.string.account_sync_storage_error
    }

    private enum class CloudMode { HISTORY, FAVORITES }

    private companion object {
        const val STATE_CLOUD_MODE = "redfruit_cloud_mode"
        const val STATE_MANAGE_ACCOUNT = "redfruit_manage_account"
        const val STATE_DASHBOARD_SCROLL_Y = "redfruit_dashboard_scroll_y"
    }
}
