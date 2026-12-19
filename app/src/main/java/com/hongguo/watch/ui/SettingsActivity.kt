package com.hongguo.watch.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import coil.imageLoader
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.DiagUploader
import com.hongguo.watch.data.PlaybackRoutePreference
import com.hongguo.watch.data.ReservationNotificationCenter
import com.hongguo.watch.data.SettingsStore
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.databinding.ActivitySettingsBinding
import com.hongguo.watch.databinding.PanelPlaybackProxyBinding
import com.hongguo.watch.player.DanmakuArea
import com.hongguo.watch.player.DecodePath
import com.hongguo.watch.player.NextEpisodeMode
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.player.PlayerKernel
import com.hongguo.watch.player.VideoResizeMode
import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.upstream.MetaSecPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.URI

class SettingsActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var toolbarClock: WatchToolbarClock
    private val container get() = (application as HongguoWatchApp).container
    private var currentQuality = 480
    private var defaultAspect = VideoResizeMode.FIT
    private var currentKernel = PlayerKernel.AUTO
    private var currentDecode = DecodePath.AUTO
    private var currentRoute = PlaybackRoutePreference.AUTO
    private var nextEpisodeMode = NextEpisodeMode.ASK_ON_DATA
    private var currentProxyUrl = ""
    private var currentProxyToken = ""
    private var currentMetasecExperimental = false
    private var currentDanmakuEnabled = true
    private var currentDanmakuArea = DanmakuArea.TOP
    private var currentDanmakuOpacity = 0.85f
    private var currentDanmakuTextScale = 0.85f
    private var currentDanmakuSpeed = "normal"
    private var currentDanmakuMerge = true
    private var showingDanmakuSettings = false
    private var updateChecking = false
    private var reservationChecking = false
    private val roundLayout by lazy { WatchUi.useRoundLayout(this) }
    private val updateDialogs by lazy { UpdateDialogs(this) }

    private val requestReservationNotifyPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshReservationNotifyStatus()
        if (!granted) {
            Toast.makeText(this, R.string.settings_reservation_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.settingsRoot, topChrome = binding.settingsToolbar,
            scrollBodies = listOf(binding.settingsScroll, binding.danmakuSettingsScroll),
        )
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)

        onBackPressedDispatcher.addCallback(this) {
            if (showingDanmakuSettings) displayDanmakuSettings(false) else finish()
        }
        binding.backButton.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.danmakuSettingsButton.setOnClickListener { displayDanmakuSettings(true) }
        binding.sectionPicker.setOnClickListener { showSettingsSections() }
        if (roundLayout) {
            separateRoundRows()
            binding.danmakuSettingsScroll.useWatchScroll(binding.root)
            binding.wifiOnlySwitch.setText(R.string.watch_wifi_short)
            binding.screenOffHint.setText(R.string.watch_screen_off_short)
            binding.reservationNotifyHint.setText(R.string.settings_reservation_notify_short)
            fitRoundSwitches()
            binding.settingsScroll.useWatchScroll(binding.root, cards = true)
        } else {
            val groups = (binding.settingsScroll.getChildAt(0) as ViewGroup).children
                .filterIsInstance<LinearLayout>().toList()
            binding.settingsScroll.useRectangularScroll(groups, includeDirectRows = false)
            binding.danmakuSettingsScroll.useRectangularScroll()
        }
        displayDanmakuSettings(savedInstanceState?.getBoolean(STATE_DANMAKU_SETTINGS) == true)
        binding.displaySettingsButton.setOnClickListener {
            startActivity(Intent(this, DisplaySettingsActivity::class.java))
        }
        binding.timeLockButton.setOnClickListener {
            startActivity(Intent(this, TimeLockActivity::class.java))
        }
        binding.versionLabel.text =
            getString(R.string.setting_version_status, BuildConfig.VERSION_NAME)

        lifecycleScope.launch {
            binding.wifiOnlySwitch.isChecked = container.settings.wifiOnly.first()
            binding.screenOffContinueSwitch.isChecked =
                container.settings.screenOffContinue.first()
            binding.libraryLayoutListSwitch.isChecked =
                container.settings.libraryLayoutList.first()
            binding.reservationNotifySwitch.isChecked =
                container.settings.reservationNotifyEnabled.first()
            binding.wifiOnlySwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch { container.settings.setWifiOnly(checked) }
            }
            binding.screenOffContinueSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch { container.settings.setScreenOffContinue(checked) }
            }
            binding.libraryLayoutListSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        container.settings.setLibraryLayoutList(checked)
                    }
                }
            }
            binding.reservationNotifySwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    container.settings.setReservationNotifyEnabled(checked)
                    container.reservationMonitor.syncSchedule()
                    refreshReservationNotifyStatus()
                    if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !ReservationNotificationCenter.hasRuntimePermission(this@SettingsActivity)
                    ) {
                        requestReservationNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
            binding.wifiOnlySwitch.isEnabled = true
            binding.screenOffContinueSwitch.isEnabled = true
            binding.libraryLayoutListSwitch.isEnabled = true
            binding.reservationNotifySwitch.isEnabled = true
            refreshReservationNotifyStatus()
            binding.checkReservationNowButton.setOnClickListener { checkReservationsNow() }
            if (EpisodeWheel.findSensor(this@SettingsActivity) != null) {
                binding.episodeWheelSwitch.isChecked = container.settings.episodeWheelEnabled.first()
                binding.episodeWheelSwitch.setOnCheckedChangeListener { _, checked ->
                    lifecycleScope.launch { container.settings.setEpisodeWheelEnabled(checked) }
                }
                binding.episodeWheelRow.visibility = View.VISIBLE
            }
            currentQuality = container.settings.maxQuality.first()
            defaultAspect = container.settings.defaultResizeModeNow()
            currentKernel = container.settings.playerKernel.first()
            currentDecode = container.settings.decodePath.first()
            currentRoute = container.settings.playbackRouteNow()
            nextEpisodeMode = container.settings.nextEpisodePolicy.first().mode
            binding.nextPreloadStatus.setText(preloadLabel(nextEpisodeMode))
            binding.nextPreloadButton.setOnClickListener { showNextPreloadDialog() }
            binding.nextPreloadButton.isEnabled = true
            currentProxyUrl = container.settings.playbackProxyUrlNow()
            currentProxyToken = container.settings.playbackProxyTokenNow()
            val hasMetaSec = MetaSecPlayback.isNativePresent()
            binding.metasecExperimentalRow.isVisible = hasMetaSec
            currentMetasecExperimental = hasMetaSec && container.settings.metasecExperimentalNow()
            currentDanmakuEnabled = container.settings.danmakuEnabledNow()
            currentDanmakuArea = container.settings.danmakuAreaNow()
            currentDanmakuOpacity = container.settings.danmakuOpacityNow()
            currentDanmakuTextScale = container.settings.danmakuTextScaleNow()
            currentDanmakuSpeed = container.settings.danmakuSpeedNow()
            currentDanmakuMerge = container.settings.danmakuMergeNow()
            refreshPlaybackLabels()
            refreshPlaybackRouteLabel()
            refreshPlaybackProxyLabel()
            refreshDanmakuLabels()
            binding.qualityButton.setOnClickListener { showQualityDialog() }
            binding.defaultAspectButton.setOnClickListener { showDefaultAspectDialog() }
            binding.kernelButton.setOnClickListener { showKernelDialog() }
            binding.decodeButton.setOnClickListener { showDecodeDialog() }
            binding.playbackRouteButton.setOnClickListener { showPlaybackRouteDialog() }
            binding.playbackProxyButton.setOnClickListener { showPlaybackProxyDialog() }
            binding.updateMirrorButton.setOnClickListener { UpdateMirrorActivity.open(this@SettingsActivity) }
            binding.metasecExperimentalSwitch.isChecked = currentMetasecExperimental
            binding.metasecExperimentalSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    currentMetasecExperimental = checked
                    container.settings.setMetasecExperimental(checked)
                    MetaSecPlayback.setExperimentalEnabled(checked)
                }
            }
            binding.danmakuEnabledSwitch.isChecked = currentDanmakuEnabled
            binding.danmakuMergeSwitch.isChecked = currentDanmakuMerge
            binding.danmakuEnabledSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    currentDanmakuEnabled = checked
                    container.settings.setDanmakuEnabled(checked)
                    refreshDanmakuLabels()
                }
            }
            binding.danmakuMergeSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    currentDanmakuMerge = checked
                    container.settings.setDanmakuMerge(checked)
                }
            }
            binding.danmakuAreaButton.setOnClickListener { showDanmakuAreaDialog() }
            binding.danmakuOpacityButton.setOnClickListener { showDanmakuOpacityDialog() }
            binding.danmakuTextScaleButton.setOnClickListener { showDanmakuTextScaleDialog() }
            binding.danmakuSpeedButton.setOnClickListener { showDanmakuSpeedDialog() }
            binding.qualityButton.isEnabled = true
            binding.defaultAspectButton.isEnabled = true
            binding.kernelButton.isEnabled = true
            binding.decodeButton.isEnabled = true
            binding.playbackRouteButton.isEnabled = true
            binding.playbackProxyButton.isEnabled = true
            binding.metasecExperimentalSwitch.isEnabled = hasMetaSec
            binding.updateMirrorButton.isEnabled = true
            binding.danmakuEnabledSwitch.isEnabled = true
            binding.danmakuMergeSwitch.isEnabled = true
            binding.danmakuAreaButton.isEnabled = true
            binding.danmakuOpacityButton.isEnabled = true
            binding.danmakuTextScaleButton.isEnabled = true
            binding.danmakuSpeedButton.isEnabled = true
            refreshDanmakuDetailEnabled()
        }

        binding.manageOfflineButton.setOnClickListener {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_OPEN_LIBRARY_OFFLINE, true)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
        }

        binding.aboutButton.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        binding.checkUpdateButton.setOnClickListener { checkForUpdate() }
        binding.uploadDiagButton.setOnClickListener { confirmUploadDiagnostics() }

        binding.clearHistoryButton.setOnClickListener {
            val detail = if (container.redfruitAccount.isLoggedIn()) {
                R.string.settings_clear_watch_history_logged_in_message
            } else R.string.menu_history_detail
            confirmWatchAction(
                R.string.settings_clear_watch_history_confirm, getText(detail), R.string.clear_history,
            ) {
                lifecycleScope.launch {
                    container.repository.clearHistory()
                    Toast.makeText(this@SettingsActivity, R.string.history_cleared, Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.clearCacheButton.setOnClickListener {
            confirmWatchAction(R.string.menu_cache_confirm, getText(R.string.menu_cache_detail), R.string.menu_clear) {
                imageLoader.memoryCache?.clear()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        @Suppress("OPT_IN_USAGE")
                        imageLoader.diskCache?.clear()
                        // 只清临时缓存。视频和离线弹幕在 filesDir 中。
                        cacheDir.listFiles()?.forEach { child ->
                            if (!child.name.startsWith("hongguo_watch.db")) child.deleteRecursively()
                        }
                    }
                    Toast.makeText(this@SettingsActivity, R.string.cache_cleared, Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 底部 QQ 群：轻量展示；点按/长按复制群号
        val copyQq = View.OnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("qq", "1130845653"))
            Toast.makeText(this, R.string.qq_group_copied, Toast.LENGTH_SHORT).show()
        }
        binding.qqGroupLabel.setOnClickListener(copyQq)
        binding.qqGroupLabel.setOnLongClickListener {
            copyQq.onClick(it)
            true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DANMAKU_SETTINGS, showingDanmakuSettings)
    }

    private fun refreshReservationNotifyStatus() {
        val needsPerm = binding.reservationNotifySwitch.isChecked &&
            !ReservationNotificationCenter.canPostNotifications(this)
        binding.checkReservationNowStatus.setText(
            when {
                reservationChecking -> R.string.settings_reservation_check_checking
                needsPerm -> R.string.settings_reservation_notify_status_no_perm
                else -> R.string.settings_reservation_notify_status_idle
            },
        )
    }

    private fun checkReservationsNow() {
        if (reservationChecking) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            binding.reservationNotifySwitch.isChecked &&
            !ReservationNotificationCenter.hasRuntimePermission(this)
        ) {
            requestReservationNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        reservationChecking = true
        refreshReservationNotifyStatus()
        lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    container.reservationMonitor.checkNow(force = true)
                }
                val message = when {
                    outcome.alerts.isNotEmpty() ->
                        getString(R.string.settings_reservation_check_found, outcome.alerts.size)
                    outcome.errorMessage != null ->
                        getString(R.string.settings_reservation_check_failed)
                    else ->
                        getString(R.string.settings_reservation_check_none)
                }
                Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    R.string.settings_reservation_check_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                reservationChecking = false
                refreshReservationNotifyStatus()
            }
        }
    }

    /** 一组播放选项可能比表盘还高。圆屏只拆开外层分组，保留每项的说明和原控件。 */
    private fun separateRoundRows() {
        val column = binding.settingsScroll.getChildAt(0) as LinearLayout
        val gap = WatchUi.dp(this, 4f)
        for (i in column.childCount - 1 downTo 0) {
            val group = column.getChildAt(i) as? LinearLayout ?: continue
            if (group.showDividers != LinearLayout.SHOW_DIVIDER_MIDDLE) continue
            column.removeViewAt(i)
            for (j in group.childCount - 1 downTo 0) {
                val row = group.getChildAt(j)
                group.removeViewAt(j)
                (row.layoutParams as LinearLayout.LayoutParams).bottomMargin = gap
                row.setBackgroundResource(R.drawable.bg_round_setting)
                row.clipToOutline = true
                column.addView(row, i)
            }
        }
    }

    private fun fitRoundSwitches() = with(binding) {
        val switches = listOf(
            libraryLayoutListSwitch, reservationNotifySwitch, wifiOnlySwitch,
            screenOffContinueSwitch, episodeWheelSwitch,
            metasecExperimentalSwitch, danmakuEnabledSwitch, danmakuMergeSwitch,
        )
        switches.forEach { toggle ->
            toggle.doOnLayout {
                if (toggle.lineCount > 1) {
                    val row = toggle.parent as ViewGroup
                    row.children.filterIsInstance<ImageView>().firstOrNull()?.isVisible = false
                }
            }
        }
    }

    private fun showSettingsSections() = with(binding) {
        val headings = listOf(
            sectionLibrary, sectionPlayback, sectionNetwork, sectionStorage, sectionCompatibility, sectionHelp,
        )
        val labels = if (resources.configuration.fontScale > 1.1f || WatchUi.availableWidthDp(this@SettingsActivity) < 150) {
            resources.getStringArray(R.array.watch_short_sections).toList()
        } else headings.map { it.text }
        WatchPanel(this@SettingsActivity, getString(R.string.watch_settings_jump)).apply {
            optionsGrid(labels) { index -> settingsScroll.smoothScrollTo(0, headings[index].top) }
            show()
        }
    }

    private fun displayDanmakuSettings(show: Boolean) {
        showingDanmakuSettings = show
        binding.settingsScroll.isVisible = !show
        binding.danmakuSettingsScroll.isVisible = show
        binding.settingsTitle.setText(if (show) R.string.settings_danmaku_title else R.string.tab_settings)
        binding.sectionPicker.isVisible = roundLayout && !show
        binding.toolbarClock.isVisible = roundLayout || !show || WatchUi.availableWidthDp(this) >= 165
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.settingsRoot, topChrome = binding.settingsToolbar,
            scrollBodies = listOf(binding.settingsScroll, binding.danmakuSettingsScroll),
        )
        val display = WatchDisplaySettings.load(this)
        binding.displaySettingsStatus.text = when (display.scaleMode) {
            WatchDisplaySettings.ScaleMode.SYSTEM -> getString(R.string.watch_scale_follow)
            WatchDisplaySettings.ScaleMode.MANUAL -> getString(R.string.display_scale_value, display.scalePercent)
            WatchDisplaySettings.ScaleMode.AUTO -> getString(
                if (display == WatchDisplaySettings()) R.string.display_shape_auto else R.string.settings_display_custom,
            )
        }
        refreshVideoCacheUi()
        refreshTimeLockStatus()
        refreshReservationNotifyStatus()
        lifecycleScope.launch {
            val preference = container.settings.updateMirrorPreferenceNow()
            binding.updateMirrorStatus.text = if (preference.mode == UpdateMirrorPolicy.Mode.AUTO) {
                getText(R.string.update_mirror_auto)
            } else {
                UpdateMirrorPolicy.displayLabel(preference)
            }
        }
    }

    private fun refreshTimeLockStatus() {
        lifecycleScope.launch {
            val lock = container.timeLock
            if (lock.enabledNow()) {
                binding.timeLockStatus.text = getString(
                    R.string.time_lock_status_on,
                    com.hongguo.watch.data.TimeLockStore.formatLimitLabel(lock.dailyLimitMinutesNow()),
                )
            } else {
                binding.timeLockStatus.setText(R.string.time_lock_status_off)
            }
        }
    }


    private fun checkForUpdate() {
        if (updateChecking) return
        updateChecking = true
        binding.checkUpdateButton.isEnabled = false
        binding.checkUpdateLabel.setText(R.string.checking_update)
        val updates = (application as HongguoWatchApp).appUpdates
        lifecycleScope.launch {
            try {
                val outcome = updates.checkManually()
                lifecycle.withResumed {
                    if (!isFinishing) {
                        outcome.onSuccess { result ->
                            updates.markManualResultShown()
                            if (result.isNewer) updateDialogs.showAvailable(result) else updateDialogs.showLatest()
                        }.onFailure {
                            confirmWatchAction(
                                R.string.menu_check_failed, getText(R.string.error_network), R.string.watch_try_again,
                            ) { checkForUpdate() }
                        }
                    }
                }
            } finally {
                updateChecking = false
                binding.checkUpdateButton.isEnabled = true
                binding.checkUpdateLabel.setText(R.string.check_update)
            }
        }
    }

    private fun confirmUploadDiagnostics() {
        if (!binding.uploadDiagButton.isEnabled) return
        binding.uploadDiagButton.isEnabled = false
        lifecycleScope.launch {
            val result = try {
                val explanation = buildString {
                    append(getString(R.string.diag_upload_confirm_body))
                    if (!DiagUploader.hasTerminalEndpoint()) append(getString(R.string.diag_upload_public_warning))
                }
                val approved = awaitWatchApproval(
                    R.string.diag_upload_confirm_title, explanation,
                    R.string.diag_upload_confirm_action, R.string.update_cancel,
                )
                if (!approved) return@launch
                binding.uploadDiagLabel.setText(R.string.diag_uploading)
                withContext(Dispatchers.IO) {
                    PlayerDiagLog.uploadDiagnostics(applicationContext, reason = "manual_settings")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = (error as? DiagUploader.UploadFailedException)?.message?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.diag_upload_failed)
                Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_LONG).show()
                return@launch
            } finally {
                binding.uploadDiagLabel.setText(R.string.upload_diagnostics)
                binding.uploadDiagButton.isEnabled = true
            }
            showUploadResult(result)
        }
    }

    private fun showUploadResult(result: DiagUploader.Result) {
        if (result.channel == "terminal" || result.url.isBlank()) {
            val body = if (result.uploadedEventCount == 0) {
                getString(R.string.diag_uploaded_empty)
            } else {
                getString(R.string.diag_uploaded_submitted)
            }
            WatchPanel(this@SettingsActivity, getText(R.string.diag_uploaded_title)).apply {
                message(body)
                confirm(context.getText(R.string.update_ok)) {}
                show()
            }
        } else {
            confirmWatchAction(
                R.string.diag_uploaded_title, getString(R.string.diag_uploaded_body, result.url),
                R.string.diag_copy_link, R.string.update_ok,
            ) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("diag", result.url))
                Toast.makeText(this@SettingsActivity, R.string.update_ok, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showQualityDialog() {
        val options = SettingsStore.QUALITY_OPTIONS
        showWatchChoice(
            R.string.max_quality, options.map(::qualityLabel), options.indexOf(currentQuality), allowPairs = true,
        ) { index ->
            val chosen = options[index]
            if (chosen != currentQuality &&
                WatchDecodePolicy.needsAboveCapConfirm(this, chosen)
            ) {
                confirmWatchAction(
                    R.string.quality_above_cap_title,
                    getString(R.string.quality_above_cap_message, WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY, chosen),
                    R.string.quality_above_cap_continue,
                    R.string.quality_above_cap_cancel,
                ) {
                    PlayerDiagLog.i(
                        "settings quality above-cap confirmed user=${chosen}p " +
                            "defaultCap=${WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY}p",
                    )
                    commitMaxQuality(chosen)
                }
            } else {
                commitMaxQuality(chosen)
            }
        }
    }

    private fun commitMaxQuality(height: Int) {
        lifecycleScope.launch {
            currentQuality = SettingsStore.normalizeQuality(height)
            container.settings.setMaxQuality(currentQuality)
            refreshPlaybackLabels()
        }
    }

    private fun showDefaultAspectDialog() {
        val options = VideoResizeMode.entries
        WatchPanel(this, getText(R.string.settings_default_aspect)).apply {
            choices(options.map { getText(it.hintRes) }, options.indexOf(defaultAspect), allowPairs = false) { index ->
                val chosen = options[index]
                if (chosen == defaultAspect) return@choices
                lifecycleScope.launch {
                    binding.defaultAspectButton.isEnabled = false
                    try {
                        withContext(NonCancellable) { container.settings.setDefaultResizeMode(chosen) }
                        defaultAspect = chosen
                        binding.defaultAspectStatus.setText(chosen.labelRes)
                    } catch (_: IOException) {
                        Toast.makeText(this@SettingsActivity, R.string.settings_default_aspect_failed, Toast.LENGTH_SHORT).show()
                    } finally {
                        binding.defaultAspectButton.isEnabled = true
                    }
                }
            }
            message(getText(R.string.settings_default_aspect_hint), sizeSp = 11f)
            show()
        }
    }

    private fun showKernelDialog() {
        val options = PlayerKernel.entries
        val labels = options.map { getText(kernelLabel(it)) }
        showWatchChoice(R.string.player_kernel_label, labels, options.indexOf(currentKernel)) { index ->
            lifecycleScope.launch {
                currentKernel = options[index]
                container.settings.setPlayerKernel(currentKernel)
                refreshPlaybackLabels()
            }
        }
    }

    private fun showDecodeDialog() {
        val options = DecodePath.entries
        val labels = options.map { getText(decodeLabel(it)) }
        showWatchChoice(R.string.decode_path_label, labels, options.indexOf(currentDecode)) { index ->
            lifecycleScope.launch {
                currentDecode = options[index]
                container.settings.setDecodePath(currentDecode)
                refreshPlaybackLabels()
            }
        }
    }

    private fun showPlaybackRouteDialog() {
        val options = PlaybackRoutePreference.entries
        val labels = options.map { getText(playbackRouteLabel(it)) }
        showWatchChoice(R.string.playback_route_label, labels, options.indexOf(currentRoute)) { index ->
            lifecycleScope.launch {
                currentRoute = options[index]
                container.settings.setPlaybackRoute(currentRoute)
                refreshPlaybackRouteLabel()
            }
        }
    }

    private fun preloadLabel(mode: NextEpisodeMode): Int = when (mode) {
        NextEpisodeMode.OFF -> R.string.next_preload_off
        NextEpisodeMode.ALL -> R.string.next_preload_all
        NextEpisodeMode.ASK_ON_DATA -> R.string.next_preload_initial
        NextEpisodeMode.WIFI -> R.string.next_preload_wifi
    }

    private fun showNextPreloadDialog() {
        val options = listOf(NextEpisodeMode.OFF, NextEpisodeMode.WIFI, NextEpisodeMode.ALL)
        val hint = when {
            binding.wifiOnlySwitch.isChecked -> R.string.next_preload_wifi_limit
            nextEpisodeMode == NextEpisodeMode.ASK_ON_DATA -> R.string.next_preload_hint
            else -> R.string.next_preload_hint_chosen
        }
        WatchPanel(this, getText(R.string.next_preload_title)).apply {
            choices(options.map { getText(preloadLabel(it)) }, options.indexOf(nextEpisodeMode), allowPairs = false) { index ->
                val mode = options[index]
                lifecycleScope.launch {
                    withContext(NonCancellable) { container.settings.setNextEpisodeMode(mode) }
                    nextEpisodeMode = mode
                    binding.nextPreloadStatus.setText(preloadLabel(mode))
                }
            }
            message(getText(hint), sizeSp = 11f)
            show()
        }
    }

    private fun showPlaybackProxyDialog() {
        val fields = PanelPlaybackProxyBinding.inflate(layoutInflater)
        val panel = WatchPanel(this, getText(R.string.playback_proxy_label))
        panel.body(fields.root)
        fields.proxyUrl.setText(currentProxyUrl)
        fields.proxyToken.setText(currentProxyToken)
        fields.proxyClear.isVisible = currentProxyUrl.isNotEmpty() || currentProxyToken.isNotEmpty()
        var saving = false

        fun save(url: String, token: String) {
            if (saving) return
            saving = true
            lifecycleScope.launch {
                try {
                    container.settings.setPlaybackProxy(url, token)
                    currentProxyUrl = url
                    currentProxyToken = token
                    refreshPlaybackProxyLabel()
                    panel.dismiss()
                    Toast.makeText(this@SettingsActivity, R.string.playback_proxy_saved, Toast.LENGTH_SHORT).show()
                } catch (_: java.io.IOException) {
                    fields.proxyError.setText(R.string.menu_save_failed)
                    fields.proxyError.isVisible = true
                } finally {
                    saving = false
                }
            }
        }

        fields.proxyClear.setOnClickListener {
            confirmWatchAction(
                R.string.menu_proxy_clear_title, getText(R.string.menu_proxy_clear_detail), R.string.menu_clear,
            ) { save("", "") }
        }
        panel.actions(getText(R.string.display_apply)) {
            val raw = fields.proxyUrl.text?.toString().orEmpty().trim()
            val url = SettingsStore.normalizeProxyUrl(raw)
            val token = fields.proxyToken.text?.toString().orEmpty().trim()
            if ((raw.isNotBlank() && url.toHttpUrlOrNull() == null) || (url.isEmpty() && token.isNotBlank())) {
                fields.proxyError.setText(R.string.menu_proxy_error)
                fields.proxyError.isVisible = true
                fields.proxyUrl.requestFocus()
            } else {
                save(url, token)
            }
        }
        panel.show()
    }

    private fun refreshPlaybackRouteLabel() {
        binding.playbackRouteStatus.setText(
            if (roundLayout && currentRoute == PlaybackRoutePreference.AUTO) R.string.display_shape_auto
            else playbackRouteLabel(currentRoute),
        )
    }

    private fun refreshPlaybackProxyLabel() {
        binding.playbackProxyStatus.text = if (currentProxyUrl.isEmpty()) {
            getString(R.string.playback_proxy_off)
        } else {
            runCatching { URI(currentProxyUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: currentProxyUrl.take(18)
        }
    }

    private fun playbackRouteLabel(route: PlaybackRoutePreference): Int = when (route) {
        PlaybackRoutePreference.AUTO -> R.string.playback_route_auto
        PlaybackRoutePreference.PRIMARY -> R.string.playback_route_primary
        PlaybackRoutePreference.PRIMARY_A -> R.string.playback_route_primary_a
        PlaybackRoutePreference.PRIMARY_HL -> R.string.playback_route_primary_hl
        PlaybackRoutePreference.PRIMARY_LF -> R.string.playback_route_primary_lf
        PlaybackRoutePreference.VIDEO_MODEL -> R.string.playback_route_video_model
        PlaybackRoutePreference.VIDEO_TAB -> R.string.playback_route_video_tab
        PlaybackRoutePreference.PRELOAD -> R.string.playback_route_preload
    }

    private fun refreshVideoCacheUi() {
        val summary = container.videoCache.spaceSummary()
        binding.videoCacheUsage.text = getString(
            R.string.video_cache_usage,
            summary.usedLabel.replace(" ", ""),
            summary.budgetLabel.replace(" ", ""),
        )
    }

    private fun refreshPlaybackLabels() {
        binding.qualityStatus.text = qualityLabel(currentQuality)
        binding.defaultAspectStatus.setText(defaultAspect.labelRes)
        binding.kernelStatus.setText(
            when (currentKernel) {
                PlayerKernel.AUTO -> R.string.player_kernel_auto
                PlayerKernel.MEDIA3 -> R.string.player_kernel_media3
                PlayerKernel.IJK -> R.string.player_kernel_ijk
            },
        )
        binding.decodeStatus.setText(decodeLabel(currentDecode))
    }

    private fun refreshDanmakuLabels() {
        binding.danmakuSettingsStatus.setText(
            if (currentDanmakuEnabled) R.string.settings_danmaku_on else R.string.settings_danmaku_off,
        )
        binding.danmakuAreaStatus.setText(danmakuAreaLabel(currentDanmakuArea))
        binding.danmakuOpacityStatus.text = SettingsStore.formatDanmakuOpacity(currentDanmakuOpacity)
        binding.danmakuTextScaleStatus.text = SettingsStore.formatDanmakuTextScale(currentDanmakuTextScale)
        binding.danmakuSpeedStatus.text = SettingsStore.formatDanmakuSpeed(currentDanmakuSpeed)
        refreshDanmakuDetailEnabled()
    }

    private fun refreshDanmakuDetailEnabled() {
        val on = currentDanmakuEnabled
        binding.danmakuAreaButton.isEnabled = on
        binding.danmakuOpacityButton.isEnabled = on
        binding.danmakuTextScaleButton.isEnabled = on
        binding.danmakuSpeedButton.isEnabled = on
        binding.danmakuMergeSwitch.isEnabled = on
        binding.danmakuAreaButton.alpha = if (on) 1f else 0.45f
        binding.danmakuOpacityButton.alpha = if (on) 1f else 0.45f
        binding.danmakuTextScaleButton.alpha = if (on) 1f else 0.45f
        binding.danmakuSpeedButton.alpha = if (on) 1f else 0.45f
    }

    private fun showDanmakuAreaDialog() {
        val options = listOf(DanmakuArea.SINGLE, DanmakuArea.TOP, DanmakuArea.FULL)
        val labels = options.map { getString(danmakuAreaLabel(it)) }
        showWatchChoice(R.string.danmaku_area, labels, options.indexOf(currentDanmakuArea).coerceAtLeast(0)) { index ->
            lifecycleScope.launch {
                currentDanmakuArea = options[index]
                container.settings.setDanmakuArea(currentDanmakuArea)
                refreshDanmakuLabels()
            }
        }
    }

    private fun showDanmakuOpacityDialog() {
        val options = SettingsStore.DANMAKU_OPACITY_OPTIONS
        val labels = options.map { SettingsStore.formatDanmakuOpacity(it) }
        val checked = options.indexOf(SettingsStore.normalizeDanmakuOpacity(currentDanmakuOpacity)).coerceAtLeast(0)
        showWatchChoice(R.string.danmaku_opacity, labels, checked) { index ->
            lifecycleScope.launch {
                currentDanmakuOpacity = options[index]
                container.settings.setDanmakuOpacity(currentDanmakuOpacity)
                refreshDanmakuLabels()
            }
        }
    }

    private fun showDanmakuTextScaleDialog() {
        val options = SettingsStore.DANMAKU_TEXT_SCALE_OPTIONS
        val labels = options.map { SettingsStore.formatDanmakuTextScale(it) }
        val checked = options.indexOf(SettingsStore.normalizeDanmakuTextScale(currentDanmakuTextScale)).coerceAtLeast(0)
        showWatchChoice(R.string.danmaku_text_scale, labels, checked) { index ->
            lifecycleScope.launch {
                currentDanmakuTextScale = options[index]
                container.settings.setDanmakuTextScale(currentDanmakuTextScale)
                refreshDanmakuLabels()
            }
        }
    }

    private fun showDanmakuSpeedDialog() {
        val options = SettingsStore.DANMAKU_SPEED_OPTIONS
        val labels = options.map { SettingsStore.formatDanmakuSpeed(it) }
        val checked = options.indexOf(SettingsStore.normalizeDanmakuSpeed(currentDanmakuSpeed)).coerceAtLeast(0)
        showWatchChoice(R.string.danmaku_speed, labels, checked) { index ->
            lifecycleScope.launch {
                currentDanmakuSpeed = options[index]
                container.settings.setDanmakuSpeed(currentDanmakuSpeed)
                refreshDanmakuLabels()
            }
        }
    }

    private fun danmakuAreaLabel(area: DanmakuArea): Int = when (area) {
        DanmakuArea.SINGLE -> R.string.danmaku_area_single
        DanmakuArea.TOP -> R.string.danmaku_area_top
        DanmakuArea.FULL -> R.string.danmaku_area_full
        DanmakuArea.OFF -> R.string.danmaku_off
    }

    private fun qualityLabel(height: Int): String = getString(R.string.setting_quality_status, height)

    private fun kernelLabel(kernel: PlayerKernel): Int = when (kernel) {
        PlayerKernel.AUTO -> R.string.setting_kernel_status_auto
        PlayerKernel.MEDIA3 -> R.string.setting_kernel_status_media3
        PlayerKernel.IJK -> R.string.setting_kernel_status_ijk
    }

    private fun decodeLabel(path: DecodePath): Int = when (path) {
        DecodePath.AUTO -> R.string.setting_decode_status_auto
        DecodePath.HARDWARE -> R.string.setting_decode_status_hw
        DecodePath.SOFTWARE -> R.string.setting_decode_status_sw
    }

    private companion object {
        const val STATE_DANMAKU_SETTINGS = "settings_danmaku_page"
    }
}
