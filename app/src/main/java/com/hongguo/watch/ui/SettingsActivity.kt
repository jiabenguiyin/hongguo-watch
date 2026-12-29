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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import coil.imageLoader
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.BookShortcuts
import com.hongguo.watch.data.DiagUploader
import com.hongguo.watch.data.PlaybackRoutePreference
import com.hongguo.watch.data.ReservationNotificationCenter
import com.hongguo.watch.data.SettingsStore
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.data.cache.CacheStorageKind
import com.hongguo.watch.data.cache.CacheStorageOption
import com.hongguo.watch.data.audio.AudiobookCacheManager
import com.hongguo.watch.data.cache.CacheStoragePolicy
import com.hongguo.watch.data.cache.DanmakuCacheStore
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.cache.ResolvedCacheLocation
import com.hongguo.watch.data.cache.SwitchCacheLocationResult
import com.hongguo.watch.data.cache.VideoCacheManager
import com.hongguo.watch.data.cache.WriteCheckFailure
import com.hongguo.watch.data.cache.WriteCheckResult
import com.hongguo.watch.databinding.ActivitySettingsBinding
import com.hongguo.watch.databinding.SettingsDanmakuBinding
import com.hongguo.watch.databinding.SettingsHelpBinding
import com.hongguo.watch.databinding.SettingsNetworkStorageBinding
import com.hongguo.watch.databinding.SettingsPlaybackBinding
import com.hongguo.watch.databinding.PanelCachePathBinding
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.net.URI

class SettingsActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var playback: SettingsPlaybackBinding
    private lateinit var networkStorage: SettingsNetworkStorageBinding
    private lateinit var helpSettings: SettingsHelpBinding
    private lateinit var danmaku: SettingsDanmakuBinding
    private lateinit var values: SettingsStore.ScreenValues
    private val rectangularGroups = mutableListOf<LinearLayout>()
    private var cacheSummaryJob: Job? = null
    private var cacheLocationJob: Job? = null
    private var pendingJump: Int? = null
    private var restoreScrollY: Int? = null
    private var firstLayoutReady = false
    private var lastDisplay: WatchDisplaySettings? = null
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
    private var cacheLocationSwitching = false
    private var pendingStorageTarget: File? = null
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

    private val requestLegacyStoragePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val target = pendingStorageTarget
        pendingStorageTarget = null
        if (granted && target != null) {
            beginSwitchCacheLocation(target, isDefault = false)
        } else if (!granted) {
            Toast.makeText(this, R.string.cache_location_permission_denied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsPadding()
        toolbarClock = WatchToolbarClock(this, binding.toolbarClock)

        onBackPressedDispatcher.addCallback(this) {
            if (showingDanmakuSettings) displayDanmakuSettings(false) else finish()
        }
        binding.backButton.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.sectionPicker.setOnClickListener { showSettingsSections() }
        binding.displaySettingsButton.setOnClickListener {
            startActivity(Intent(this, DisplaySettingsActivity::class.java))
        }
        binding.viewingInterestsButton.setOnClickListener {
            startActivity(Intent(this, ViewingInterestsActivity::class.java))
        }
        // Show the already loaded preference without making Settings start another cloud read.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val preferences = container.viewingInterests
                preferences.state.collect { snapshot ->
                    val value = snapshot.value
                    binding.viewingInterestsStatus.text = when {
                        !preferences.isCurrent(snapshot) -> ""
                        value.labels.isNotEmpty() -> getString(R.string.interests_count, value.labels.size)
                        value.audience != null -> value.audience.label
                        snapshot.failed || snapshot.loading -> ""
                        else -> getString(R.string.interests_default)
                    }
                }
            }
        }
        prepareRows(0)
        if (roundLayout) {
            binding.reservationNotifySwitch.setText(R.string.settings_reservation_notify_title_short)
            binding.reservationNotifyHint.setText(R.string.settings_reservation_notify_short)
            fitRoundSwitches(binding.libraryLayoutListSwitch, binding.reservationCardSwitch, binding.reservationNotifySwitch)
            binding.settingsScroll.useWatchScroll(binding.root, cards = true)
        } else {
            binding.settingsScroll.useRectangularScroll(rectangularGroups, includeDirectRows = false)
        }

        // 系统恢复滚动位置之前，先还原原有视图层级。普通进入只创建首屏。
        if (savedInstanceState != null) {
            restoreScrollY = savedInstanceState.getInt(STATE_SETTINGS_SCROLL).takeIf { it > 0 }
            while (!::helpSettings.isInitialized) appendNextSection()
        }
        displayDanmakuSettings(savedInstanceState?.getBoolean(STATE_DANMAKU_SETTINGS) == true)
        binding.root.doOnPreDraw {
            firstLayoutReady = true
            scheduleSections()
        }
        lifecycleScope.launch {
            values = container.settings.screenValues()
            bindGeneral()
            if (::playback.isInitialized) bindPlayback()
            if (::networkStorage.isInitialized) bindNetworkStorage()
            if (::helpSettings.isInitialized) bindHelp()
            if (::danmaku.isInitialized) bindDanmaku()
            // 选项状态换行或硬件专属行显示后，初次布局可能已将原滚动位置截短。
            if (restoreScrollY != null) {
                binding.settingsScroll.doOnLayout { scroll ->
                    restoreScrollY?.let { y -> if (scroll.scrollY < y) scroll.scrollTo(0, y) }
                    restoreScrollY = null
                }
            }
        }
    }

    private fun applySettingsPadding() {
        WatchUi.applySafePadding(
            binding.settingsRoot, topChrome = binding.settingsToolbar,
            scrollBodies = listOfNotNull(binding.settingsScroll, if (::danmaku.isInitialized) danmaku.root else null),
        )
    }

    /** 先把首屏和点击焦点交给用户，避免后台分组的布局抢在焦点回调之前。 */
    private fun scheduleSections() {
        if (!firstLayoutReady || ::helpSettings.isInitialized) return
        binding.root.removeCallbacks(appendSection)
        // 悬浮窗可能持续占用焦点。只要设置页仍在前台，就不能无限等待系统回调。
        if (hasWindowFocus()) binding.root.postOnAnimation(appendSection)
        else binding.root.postOnAnimationDelayed(appendSection, FOCUS_GRACE_MS)
    }

    /** 每帧只追加一组。离开页面就停，回来从尚未创建的部分继续。 */
    private val appendSection = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) return
            if (::helpSettings.isInitialized) return
            appendNextSection()
            if (::helpSettings.isInitialized) {
                pendingJump?.let { jumpToSection(it) }
            } else {
                binding.root.postOnAnimation(this)
            }
        }
    }

    private fun appendNextSection() {
        val column = binding.settingsContent
        val first = column.childCount
        when {
            !::playback.isInitialized -> {
                playback = SettingsPlaybackBinding.inflate(layoutInflater, column)
                prepareRows(first)
                if (roundLayout) {
                    playback.screenOffHint.setText(R.string.watch_screen_off_short)
                    fitRoundSwitches(playback.screenOffContinueSwitch, playback.episodeWheelSwitch)
                }
                if (::values.isInitialized) bindPlayback()
            }
            !::networkStorage.isInitialized -> {
                networkStorage = SettingsNetworkStorageBinding.inflate(layoutInflater, column)
                prepareRows(first)
                if (roundLayout) {
                    networkStorage.wifiOnlySwitch.setText(R.string.watch_wifi_short)
                    fitRoundSwitches(networkStorage.wifiOnlySwitch)
                }
                if (::values.isInitialized) bindNetworkStorage()
            }
            !::helpSettings.isInitialized -> {
                helpSettings = SettingsHelpBinding.inflate(layoutInflater, column)
                prepareRows(first)
                if (roundLayout) fitRoundSwitches(helpSettings.metasecExperimentalSwitch)
                if (::values.isInitialized) bindHelp()
            }
        }
    }

    private fun bindGeneral() {
        bindBookShortcuts(values.bookShortcuts)
        binding.libraryLayoutListSwitch.isChecked = values.libraryLayoutList
        binding.reservationCardSwitch.isChecked = values.reservationCardVisible
        binding.reservationNotifySwitch.isChecked = values.reservationNotifyEnabled
        binding.libraryLayoutListSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                withContext(NonCancellable) {
                    container.settings.setLibraryLayoutList(checked)
                }
            }
        }
        binding.reservationCardSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                withContext(NonCancellable) { container.settings.setReservationCardVisible(checked) }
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
        binding.libraryLayoutListSwitch.isEnabled = true
        binding.reservationCardSwitch.isEnabled = true
        binding.reservationNotifySwitch.isEnabled = true
        refreshReservationNotifyStatus()
        binding.checkReservationNowButton.setOnClickListener { checkReservationsNow() }
    }

    private fun bindBookShortcuts(current: BookShortcuts) {
        fun label(item: BookShortcuts) = getText(when (item) {
            BookShortcuts.ALL -> R.string.book_entry_all
            BookShortcuts.AUDIO -> R.string.book_entry_audio
            BookShortcuts.NOVELS -> R.string.book_entry_novels
            BookShortcuts.HIDDEN -> R.string.book_entry_hidden
        })
        binding.bookEntryStatus.text = label(current)
        binding.bookEntryButton.isEnabled = true
        binding.bookEntryButton.setOnClickListener {
            WatchPanel(this, getText(R.string.book_entry_title)).apply {
                val items = BookShortcuts.entries
                choices(items.map(::label), items.indexOf(current), allowPairs = true) { index ->
                    val choice = items[index]
                    if (choice == current) return@choices
                    binding.bookEntryButton.isEnabled = false
                    lifecycleScope.launch {
                        try {
                            withContext(NonCancellable) { container.settings.setBookShortcuts(choice) }
                            bindBookShortcuts(choice)
                        } catch (_: java.io.IOException) {
                            binding.bookEntryButton.isEnabled = true
                            Toast.makeText(this@SettingsActivity, R.string.book_entry_save_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                message(getString(R.string.book_entry_explain), 11f)
                show()
            }
        }
    }

    private fun bindPlayback() {
        playback.danmakuSettingsButton.setOnClickListener { displayDanmakuSettings(true) }
        playback.timeLockButton.setOnClickListener {
            startActivity(Intent(this, TimeLockActivity::class.java))
        }
        playback.screenOffContinueSwitch.isChecked = values.screenOffContinue
        playback.screenOffContinueSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch { container.settings.setScreenOffContinue(checked) }
        }
        playback.screenOffContinueSwitch.isEnabled = true
        val fingerprintWheel = EpisodeWheel.findSensor(this@SettingsActivity) != null
        if (fingerprintWheel || EpisodeWheel.offersRotary(this@SettingsActivity)) {
            if (!fingerprintWheel) playback.episodeWheelSwitch.setText(R.string.settings_crown_episode)
            playback.episodeWheelSwitch.isChecked = values.episodeWheelEnabled
            playback.episodeWheelSwitch.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch { container.settings.setEpisodeWheelEnabled(checked) }
            }
            playback.episodeWheelRow.visibility = View.VISIBLE
        }
        currentQuality = values.maxQuality
        defaultAspect = values.defaultResizeMode
        bindDefaultSpeed(
            playback.defaultSpeedButton, playback.defaultSpeedStatus, container.settings, values.videoSpeed,
        )
        currentKernel = values.playerKernel
        currentDecode = values.decodePath
        currentRoute = values.playbackRoute
        nextEpisodeMode = values.nextEpisodePolicy.mode
        playback.nextPreloadStatus.setText(preloadLabel(nextEpisodeMode))
        playback.nextPreloadButton.setOnClickListener { showNextPreloadDialog() }
        playback.nextPreloadButton.isEnabled = true
        currentDanmakuEnabled = values.danmakuEnabled
        currentDanmakuArea = values.danmakuArea
        currentDanmakuOpacity = values.danmakuOpacity
        currentDanmakuTextScale = values.danmakuTextScale
        currentDanmakuSpeed = values.danmakuSpeed
        currentDanmakuMerge = values.danmakuMerge
        refreshPlaybackLabels()
        refreshPlaybackRouteLabel()
        refreshDanmakuLabels()
        playback.qualityButton.setOnClickListener { showQualityDialog() }
        playback.defaultAspectButton.setOnClickListener { showDefaultAspectDialog() }
        playback.playbackRouteButton.setOnClickListener { showPlaybackRouteDialog() }
        playback.qualityButton.isEnabled = true
        playback.defaultAspectButton.isEnabled = true
        playback.playbackRouteButton.isEnabled = true
        refreshTimeLockStatus()
    }

    private fun bindNetworkStorage() {
        networkStorage.wifiOnlySwitch.isChecked = values.wifiOnly
        networkStorage.wifiOnlySwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch { container.settings.setWifiOnly(checked) }
        }
        networkStorage.wifiOnlySwitch.isEnabled = true
        currentProxyUrl = values.playbackProxyUrl
        currentProxyToken = values.playbackProxyToken
        refreshPlaybackProxyLabel()
        networkStorage.playbackProxyButton.setOnClickListener { showPlaybackProxyDialog() }
        networkStorage.playbackProxyButton.isEnabled = true
        networkStorage.manageOfflineButton.setOnClickListener {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_OPEN_LIBRARY_OFFLINE, true)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
        }
        networkStorage.downloadModeButton.setOnClickListener { showDownloadMode() }
        networkStorage.videoBudgetButton.setOnClickListener { showVideoBudget() }
        networkStorage.cacheLocationButton.setOnClickListener { showCacheLocationPicker() }
        networkStorage.clearHistoryButton.setOnClickListener {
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
        networkStorage.clearCacheButton.setOnClickListener {
            confirmWatchAction(R.string.menu_cache_confirm, getText(R.string.menu_cache_detail), R.string.menu_clear) {
                imageLoader.memoryCache?.clear()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        @Suppress("OPT_IN_USAGE")
                        imageLoader.diskCache?.clear()
                        // 只清临时缓存。视频和离线弹幕位于当前设置的离线缓存目录中。
                        cacheDir.listFiles()?.forEach { child ->
                            if (!child.name.startsWith("hongguo_watch.db")) child.deleteRecursively()
                        }
                    }
                    Toast.makeText(this@SettingsActivity, R.string.cache_cleared, Toast.LENGTH_SHORT).show()
                }
            }
        }
        refreshStorage()
    }

    private fun bindHelp() {
        helpSettings.versionLabel.text =
            getString(R.string.setting_version_status, BuildConfig.VERSION_NAME)
        helpSettings.aboutButton.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        if (com.hongguo.watch.BuildConfig.ISOLATED_75132) {
            helpSettings.checkUpdateButton.visibility = android.view.View.GONE
        } else {
            helpSettings.checkUpdateButton.setOnClickListener { checkForUpdate() }
        }
        helpSettings.uploadDiagButton.setOnClickListener { confirmUploadDiagnostics() }
        val hasMetaSec = MetaSecPlayback.isNativePresent()
        helpSettings.metasecExperimentalRow.isVisible = hasMetaSec
        currentMetasecExperimental = hasMetaSec && values.metasecExperimental
        helpSettings.kernelButton.setOnClickListener { showKernelDialog() }
        helpSettings.decodeButton.setOnClickListener { showDecodeDialog() }
        helpSettings.updateMirrorButton.setOnClickListener { UpdateMirrorActivity.open(this@SettingsActivity) }
        helpSettings.metasecExperimentalSwitch.isChecked = currentMetasecExperimental
        helpSettings.metasecExperimentalSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                currentMetasecExperimental = checked
                container.settings.setMetasecExperimental(checked)
                MetaSecPlayback.setExperimentalEnabled(checked)
            }
        }
        helpSettings.kernelButton.isEnabled = true
        helpSettings.decodeButton.isEnabled = true
        helpSettings.metasecExperimentalSwitch.isEnabled = hasMetaSec
        helpSettings.updateMirrorButton.isEnabled = true
        refreshPlaybackLabels()
        refreshMirror()
        // 底部 QQ 群：轻量展示；点按/长按复制群号
        val copyQq = View.OnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("qq", "1130845653"))
            Toast.makeText(this, R.string.qq_group_copied, Toast.LENGTH_SHORT).show()
        }
        helpSettings.qqGroupLabel.setOnClickListener(copyQq)
        helpSettings.qqGroupLabel.setOnLongClickListener {
            copyQq.onClick(it)
            true
        }
    }

    private fun bindDanmaku() {
        danmaku.danmakuEnabledSwitch.isChecked = currentDanmakuEnabled
        danmaku.danmakuMergeSwitch.isChecked = currentDanmakuMerge
        danmaku.danmakuEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                currentDanmakuEnabled = checked
                container.settings.setDanmakuEnabled(checked)
                refreshDanmakuLabels()
            }
        }
        danmaku.danmakuMergeSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                currentDanmakuMerge = checked
                container.settings.setDanmakuMerge(checked)
            }
        }
        danmaku.danmakuAreaButton.setOnClickListener { showDanmakuAreaDialog() }
        danmaku.danmakuOpacityButton.setOnClickListener { showDanmakuOpacityDialog() }
        danmaku.danmakuTextScaleButton.setOnClickListener { showDanmakuTextScaleDialog() }
        danmaku.danmakuSpeedButton.setOnClickListener { showDanmakuSpeedDialog() }
        danmaku.danmakuEnabledSwitch.isEnabled = true
        refreshDanmakuLabels()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
            scheduleSections()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        restoreScrollY = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DANMAKU_SETTINGS, showingDanmakuSettings)
        outState.putInt(STATE_SETTINGS_SCROLL, restoreScrollY ?: binding.settingsScroll.scrollY)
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
    private fun prepareRows(first: Int) {
        val column = binding.settingsContent
        if (!roundLayout) {
            for (i in first until column.childCount) {
                (column.getChildAt(i) as? LinearLayout)?.let { rectangularGroups.add(it) }
            }
            return
        }
        val gap = WatchUi.dp(this, 4f)
        for (i in column.childCount - 1 downTo first) {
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

    private fun fitRoundSwitches(vararg switches: TextView) {
        switches.forEach { toggle ->
            toggle.doOnLayout {
                if (toggle.lineCount > 1) {
                    val row = toggle.parent as ViewGroup
                    row.children.filterIsInstance<ImageView>().firstOrNull()?.isVisible = false
                }
            }
        }
    }

    private fun showSettingsSections() {
        val labels = if (resources.configuration.fontScale > 1.1f || WatchUi.availableWidthDp(this) < 150) {
            resources.getStringArray(R.array.watch_short_sections).toList()
        } else listOf(
            R.string.settings_section_library, R.string.settings_section_playback, R.string.settings_section_network,
            R.string.settings_section_storage, R.string.settings_section_compatibility, R.string.settings_section_help,
        ).map { getText(it) }
        WatchPanel(this, getString(R.string.watch_settings_jump)).apply {
            optionsGrid(labels, ::jumpToSection)
            show()
        }
    }

    private fun jumpToSection(index: Int) {
        if (!::helpSettings.isInitialized) {
            pendingJump = index
            return
        }
        pendingJump = null
        val heading = listOf(
            binding.sectionLibrary, playback.sectionPlayback, networkStorage.sectionNetwork,
            networkStorage.sectionStorage, helpSettings.sectionCompatibility, helpSettings.sectionHelp,
        ).getOrNull(index) ?: return
        binding.settingsScroll.doOnLayout { binding.settingsScroll.smoothScrollTo(0, heading.top) }
    }

    private fun displayDanmakuSettings(show: Boolean) {
        if (show && !::danmaku.isInitialized) {
            danmaku = SettingsDanmakuBinding.inflate(layoutInflater, binding.root, true)
            if (roundLayout) {
                fitRoundSwitches(danmaku.danmakuEnabledSwitch, danmaku.danmakuMergeSwitch)
                danmaku.root.useWatchScroll(binding.root)
            } else {
                danmaku.root.useRectangularScroll()
            }
            applySettingsPadding()
            if (::values.isInitialized) bindDanmaku()
        }
        showingDanmakuSettings = show
        binding.settingsScroll.isVisible = !show
        if (::danmaku.isInitialized) danmaku.root.isVisible = show
        binding.settingsTitle.setText(if (show) R.string.settings_danmaku_title else R.string.tab_settings)
        binding.sectionPicker.isVisible = roundLayout && !show
        binding.toolbarClock.isVisible = roundLayout || !show || WatchUi.availableWidthDp(this) >= 165
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        val display = WatchDisplaySettings.load(this)
        if (lastDisplay != null && display != lastDisplay) applySettingsPadding()
        binding.displaySettingsStatus.text = when (display.scaleMode) {
            WatchDisplaySettings.ScaleMode.SYSTEM -> getString(R.string.watch_scale_follow)
            WatchDisplaySettings.ScaleMode.MANUAL -> getString(R.string.display_scale_value, display.scalePercent)
            WatchDisplaySettings.ScaleMode.AUTO -> getString(
                if (display == WatchDisplaySettings()) R.string.display_shape_auto else R.string.settings_display_custom,
            )
        }
        if (lastDisplay != null && ::values.isInitialized) {
            refreshReservationNotifyStatus()
            if (::playback.isInitialized) refreshTimeLockStatus()
            if (::networkStorage.isInitialized) refreshStorage()
            if (::helpSettings.isInitialized) refreshMirror()
        }
        lastDisplay = display
        scheduleSections()
    }

    override fun onPause() {
        binding.root.removeCallbacks(appendSection)
        super.onPause()
    }

    private fun refreshStorage() {
        refreshCacheLocationUi()
        refreshVideoCacheUi()
    }

    private fun refreshMirror() {
        lifecycleScope.launch {
            val preference = container.settings.updateMirrorPreferenceNow()
            helpSettings.updateMirrorStatus.text = if (preference.mode == UpdateMirrorPolicy.Mode.AUTO) {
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
                playback.timeLockStatus.text = getString(
                    R.string.time_lock_status_on,
                    com.hongguo.watch.data.TimeLockStore.formatLimitLabel(lock.dailyLimitMinutesNow()),
                )
            } else {
                playback.timeLockStatus.setText(R.string.time_lock_status_off)
            }
        }
    }


    private fun checkForUpdate() {
        if (updateChecking) return
        updateChecking = true
        helpSettings.checkUpdateButton.isEnabled = false
        helpSettings.checkUpdateLabel.setText(R.string.checking_update)
        val updates = (application as HongguoWatchApp).appUpdates
        lifecycleScope.launch {
            try {
                val outcome = updates.checkManually()
                lifecycle.withResumed {
                    if (!isFinishing) {
                        outcome.onSuccess { result ->
                            updates.markManualResultShown()
                            if (result.isNewer) updateDialogs.showAvailable(result) else updateDialogs.showLatest(result)
                        }.onFailure {
                            updateDialogs.showCheckFailed { checkForUpdate() }
                        }
                    }
                }
            } finally {
                updateChecking = false
                helpSettings.checkUpdateButton.isEnabled = true
                helpSettings.checkUpdateLabel.setText(R.string.check_update)
            }
        }
    }

    private fun confirmUploadDiagnostics() {
        if (!helpSettings.uploadDiagButton.isEnabled) return
        helpSettings.uploadDiagButton.isEnabled = false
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
                helpSettings.uploadDiagLabel.setText(R.string.diag_uploading)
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
                helpSettings.uploadDiagLabel.setText(R.string.upload_diagnostics)
                helpSettings.uploadDiagButton.isEnabled = true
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
                    playback.defaultAspectButton.isEnabled = false
                    try {
                        withContext(NonCancellable) { container.settings.setDefaultResizeMode(chosen) }
                        defaultAspect = chosen
                        playback.defaultAspectStatus.setText(chosen.labelRes)
                    } catch (_: IOException) {
                        Toast.makeText(this@SettingsActivity, R.string.settings_default_aspect_failed, Toast.LENGTH_SHORT).show()
                    } finally {
                        playback.defaultAspectButton.isEnabled = true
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
        val wifiOnly = if (::networkStorage.isInitialized) networkStorage.wifiOnlySwitch.isChecked else values.wifiOnly
        val hint = when {
            wifiOnly -> R.string.next_preload_wifi_limit
            nextEpisodeMode == NextEpisodeMode.ASK_ON_DATA -> R.string.next_preload_hint
            else -> R.string.next_preload_hint_chosen
        }
        WatchPanel(this, getText(R.string.next_preload_title)).apply {
            choices(options.map { getText(preloadLabel(it)) }, options.indexOf(nextEpisodeMode), allowPairs = false) { index ->
                val mode = options[index]
                lifecycleScope.launch {
                    withContext(NonCancellable) { container.settings.setNextEpisodeMode(mode) }
                    nextEpisodeMode = mode
                    playback.nextPreloadStatus.setText(preloadLabel(mode))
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
        playback.playbackRouteStatus.setText(
            if (roundLayout && currentRoute == PlaybackRoutePreference.AUTO) R.string.display_shape_auto
            else playbackRouteLabel(currentRoute),
        )
    }

    private fun refreshPlaybackProxyLabel() {
        networkStorage.playbackProxyStatus.text = if (currentProxyUrl.isEmpty()) {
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
        networkStorage.downloadModeStatus.setText(
            if (container.cacheStorage.smartDownloads.value) R.string.download_mode_smart else R.string.download_mode_single,
        )
        networkStorage.videoBudgetStatus.setText(
            if (container.cacheStorage.storeMore) R.string.video_budget_more else R.string.video_budget_auto,
        )
        cacheSummaryJob?.cancel()
        cacheSummaryJob = lifecycleScope.launch {
            val (used, budget) = withContext(Dispatchers.IO) {
                val cache = container.videoCache
                cache.formatUsedLabel() to VideoCacheManager.formatBytes(cache.budgetBytes())
            }
            networkStorage.videoCacheUsage.text = getString(
                R.string.video_cache_usage, used.replace(" ", ""), budget.replace(" ", ""),
            )
        }
    }

    private fun showDownloadMode() {
        val storage = container.cacheStorage
        WatchPanel(this, getText(R.string.download_mode_title)).apply {
            choices(
                listOf(getText(R.string.download_mode_smart), getText(R.string.download_mode_single)),
                if (storage.smartDownloads.value) 0 else 1, allowPairs = false,
            ) { index ->
                storage.setSmartDownloads(index == 0)
                refreshVideoCacheUi()
            }
            message(getText(R.string.download_mode_hint), sizeSp = 11f)
            show()
        }
    }

    private fun showVideoBudget() {
        lifecycleScope.launch {
            val storage = container.cacheStorage
            val cache = container.videoCache
            val sizes = withContext(Dispatchers.IO) { listOf(cache.budgetBytes(false), cache.budgetBytes(true)) }
            if (isFinishing || isDestroyed) return@launch
            val labels = listOf(R.string.video_budget_auto, R.string.video_budget_more).mapIndexed { index, label ->
                getString(R.string.video_budget_choice, getString(label), VideoCacheManager.formatBytes(sizes[index]))
            }
            WatchPanel(this@SettingsActivity, getText(R.string.video_budget_title)).apply {
                choices(labels, if (storage.storeMore) 1 else 0, allowPairs = false) { index ->
                    storage.storeMore = index == 1
                    refreshVideoCacheUi()
                }
                message(getText(if (sizes.last() == 0L) R.string.video_budget_low else R.string.video_budget_hint), sizeSp = 11f)
                show()
            }
        }
    }

    private fun refreshCacheLocationUi() {
        cacheLocationJob?.cancel()
        if (cacheLocationSwitching) {
            networkStorage.cacheLocationStatus.setText(R.string.cache_location_status_switching)
            networkStorage.cacheLocationButton.isEnabled = false
            return
        }
        networkStorage.cacheLocationButton.isEnabled = true
        if (container.cacheStorage.configuredPath().isEmpty()) {
            networkStorage.cacheLocationStatus.setText(R.string.cache_location_status_internal)
            return
        }
        cacheLocationJob = lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val loc = container.cacheStorage.resolveActiveLocation()
                val currentBase = container.videoCache.rootDirectory().parentFile
                    ?: container.cacheStorage.internalBaseDir()
                if (!loc.fallbackToInternal &&
                    !CacheStoragePolicy.isSameLocation(currentBase, loc.activeBaseDir) &&
                    !hasActiveOfflineTransfers()
                ) {
                    runCatching {
                        container.videoCache.switchRootDirectory(
                            File(loc.activeBaseDir, VideoCacheManager.DIR_NAME),
                        )
                        container.danmakuCache.switchRootDirectory(
                            File(loc.activeBaseDir, DanmakuCacheStore.DIR_NAME),
                        )
                        container.audiobookCache.switchRootDirectory(
                            File(loc.activeBaseDir, AudiobookCacheManager.DIR_NAME),
                        )
                    }
                }
                loc
            }
            if (isFinishing || isDestroyed || cacheLocationSwitching) return@launch
            networkStorage.cacheLocationStatus.text = formatLocationStatus(resolved)
            refreshVideoCacheUi()
        }
    }

    private fun hasActiveOfflineTransfers(): Boolean {
        val hasQueued = container.downloads.tasks.value.any { it.status == DownloadStatus.QUEUED }
        val hasProgress = container.downloads.progress.value.isNotEmpty()
        return hasQueued || hasProgress || container.bookDownloads.tasks.value.any { it.audio } ||
            container.audiobookCache.isDownloading() ||
            container.videoCache.activeDownloadCount() > 0 ||
            container.offlineDanmaku.activeCount() > 0
    }

    private fun formatLocationStatus(location: ResolvedCacheLocation): String = when {
        location.fallbackToInternal -> getString(R.string.cache_location_status_fallback)
        location.kind == CacheStorageKind.INTERNAL -> getString(R.string.cache_location_status_internal)
        location.kind == CacheStorageKind.EXTERNAL_APP -> getString(R.string.cache_location_status_external_app)
        location.kind == CacheStorageKind.EXTERNAL_SD -> {
            if (location.optionIndex > 1) {
                getString(R.string.cache_location_status_sd_indexed, location.optionIndex)
            } else {
                getString(R.string.cache_location_status_sd)
            }
        }
        else -> {
            val leaf = location.activeBaseDir.name.ifBlank {
                CacheStoragePolicy.formatCompactPath(location.activeBaseDir.absolutePath, 14)
            }
            getString(R.string.cache_location_status_custom, leaf.take(14))
        }
    }

    private fun formatPresetOptionLabel(option: CacheStorageOption): String {
        val freeLabel = VideoCacheManager.formatBytes(option.freeBytes).replace(" ", "")
        return when (option.kind) {
            CacheStorageKind.INTERNAL -> getString(R.string.cache_location_option_internal, freeLabel)
            CacheStorageKind.EXTERNAL_APP -> getString(R.string.cache_location_option_external_app, freeLabel)
            CacheStorageKind.EXTERNAL_SD -> when {
                option.requiresPermission -> getString(
                    R.string.cache_location_option_sd_legacy,
                    option.volumeTag.ifBlank { "SD" },
                    freeLabel,
                )
                option.index > 1 -> getString(
                    R.string.cache_location_option_sd_app_indexed,
                    option.index,
                    freeLabel,
                )
                else -> getString(R.string.cache_location_option_sd_app, freeLabel)
            }
            CacheStorageKind.CUSTOM -> getString(
                R.string.cache_location_option_custom_current,
                CacheStoragePolicy.formatCompactPath(option.baseDir.absolutePath, 22),
                freeLabel,
            )
        }
    }

    private fun showCacheLocationPicker() {
        if (cacheLocationSwitching) return
        if (hasActiveOfflineTransfers()) {
            Toast.makeText(this, R.string.cache_location_busy_downloading, Toast.LENGTH_SHORT).show()
            return
        }
        networkStorage.cacheLocationButton.isEnabled = false
        lifecycleScope.launch {
            val (resolved, presets) = try {
                withContext(Dispatchers.IO) {
                    container.cacheStorage.resolveActiveLocation() to
                        container.cacheStorage.discoverPresetOptions()
                }
            } finally {
                if (!cacheLocationSwitching) networkStorage.cacheLocationButton.isEnabled = true
            }
            if (isFinishing || isDestroyed) return@launch

            val activeDir = container.videoCache.rootDirectory().parentFile
                ?: container.cacheStorage.internalBaseDir()
            val choiceEntries = ArrayList<CacheStorageOption?>(presets.size + 2)
            val labels = ArrayList<CharSequence>(presets.size + 2)
            var checkedIndex = -1

            presets.forEach { option ->
                choiceEntries += option
                labels += formatPresetOptionLabel(option)
                if (!resolved.fallbackToInternal &&
                    CacheStoragePolicy.isSameLocation(option.baseDir, activeDir)
                ) {
                    checkedIndex = choiceEntries.lastIndex
                }
            }

            if (checkedIndex < 0 && !resolved.fallbackToInternal &&
                resolved.kind == CacheStorageKind.CUSTOM
            ) {
                val customOption = CacheStorageOption(
                    kind = CacheStorageKind.CUSTOM,
                    baseDir = resolved.activeBaseDir,
                    freeBytes = runCatching {
                        VideoCacheManager.availableBytes(resolved.activeBaseDir)
                    }.getOrDefault(0L),
                    totalBytes = runCatching {
                        VideoCacheManager.totalBytes(resolved.activeBaseDir)
                    }.getOrDefault(0L),
                    removable = false,
                    requiresPermission = false,
                )
                choiceEntries += customOption
                labels += formatPresetOptionLabel(customOption)
                checkedIndex = choiceEntries.lastIndex
            }

            choiceEntries += null // 手动输入自定义路径
            labels += getText(R.string.cache_location_option_custom_input)

            WatchPanel(this@SettingsActivity, getText(R.string.settings_cache_location)).apply {
                if (resolved.fallbackToInternal) {
                    message(
                        getString(
                            R.string.cache_location_fallback_notice,
                            CacheStoragePolicy.formatCompactPath(resolved.configuredPath, 34),
                        ),
                        sizeSp = 11f,
                    )
                } else {
                    message(
                        getString(
                            R.string.cache_location_current_path,
                            CacheStoragePolicy.formatCompactPath(activeDir.absolutePath, 36),
                        ),
                        sizeSp = 11f,
                    )
                }
                choices(labels, checkedIndex, allowPairs = false) { index ->
                    val picked = choiceEntries[index]
                    if (picked == null) {
                        showCustomCachePathDialog(resolved)
                    } else {
                        beginSwitchCacheLocation(
                            targetDir = picked.baseDir,
                            isDefault = picked.kind == CacheStorageKind.INTERNAL,
                        )
                    }
                }
                message(getText(R.string.cache_location_picker_hint), sizeSp = 11f)
                show()
            }
        }
    }

    private fun showCustomCachePathDialog(resolved: ResolvedCacheLocation) {
        val fields = PanelCachePathBinding.inflate(layoutInflater)
        val panel = WatchPanel(this, getText(R.string.settings_cache_location))
        panel.body(fields.root)
        val initialText = resolved.configuredPath.ifBlank {
            container.videoCache.rootDirectory().parentFile?.absolutePath.orEmpty()
        }
        fields.cachePathInput.setText(initialText)
        fields.cachePathInput.setSelection(initialText.length)
        fields.cachePathReset.isVisible = resolved.configuredPath.isNotEmpty()
        fields.cachePathReset.setOnClickListener {
            panel.dismiss()
            beginSwitchCacheLocation(
                targetDir = container.cacheStorage.internalBaseDir(),
                isDefault = true,
            )
        }
        panel.actions(getText(R.string.display_apply)) {
            val raw = fields.cachePathInput.text?.toString().orEmpty()
            val normalized = CacheStoragePolicy.normalizeCustomPath(raw)
            if (normalized == null) {
                fields.cachePathError.setText(R.string.cache_location_invalid_path)
                fields.cachePathError.isVisible = true
                fields.cachePathInput.requestFocus()
                return@actions
            }
            val target = File(normalized)
            val currentBase = container.videoCache.rootDirectory().parentFile
                ?: container.cacheStorage.internalBaseDir()
            if (!CacheStoragePolicy.isSameLocation(currentBase, target) &&
                CacheStoragePolicy.pathsOverlap(currentBase, target)
            ) {
                fields.cachePathError.setText(R.string.cache_location_nested_path)
                fields.cachePathError.isVisible = true
                fields.cachePathInput.requestFocus()
                return@actions
            }
            panel.dismiss()
            beginSwitchCacheLocation(
                targetDir = target,
                isDefault = CacheStoragePolicy.isSameLocation(target, container.cacheStorage.internalBaseDir()),
            )
        }
        panel.show()
    }

    private fun beginSwitchCacheLocation(targetDir: File, isDefault: Boolean) {
        if (cacheLocationSwitching) return
        if (hasActiveOfflineTransfers()) {
            Toast.makeText(this, R.string.cache_location_busy_downloading, Toast.LENGTH_SHORT).show()
            return
        }
        if (!isDefault && container.cacheStorage.needsPermissionFor(targetDir)) {
            pendingStorageTarget = targetDir
            requestLegacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        lifecycleScope.launch {
            val check = withContext(Dispatchers.IO) {
                if (isDefault) WriteCheckResult(ok = true)
                else container.cacheStorage.checkTargetPath(targetDir)
            }
            if (isFinishing || isDestroyed) return@launch
            if (!check.ok) {
                showCacheLocationBlocked(check)
                return@launch
            }
            val currentBase = container.videoCache.rootDirectory().parentFile
                ?: container.cacheStorage.internalBaseDir()
            val configured = container.cacheStorage.configuredPath()
            if (CacheStoragePolicy.isSameLocation(currentBase, targetDir)) {
                if (isDefault && configured.isNotEmpty()) {
                    executeSwitchCacheLocation(targetDir = null, migrateExisting = false)
                } else {
                    Toast.makeText(this@SettingsActivity, R.string.cache_location_already_active, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            val (videoCount, usedBytes, danmakuCount) = withContext(Dispatchers.IO) {
                Triple(
                    container.videoCache.listReady().size,
                    container.videoCache.usedBytes(),
                    container.danmakuCache.snapshotMeta().size,
                )
            }
            if (isFinishing || isDestroyed) return@launch
            if (videoCount == 0 && danmakuCount == 0) {
                executeSwitchCacheLocation(
                    targetDir = if (isDefault) null else targetDir,
                    migrateExisting = false,
                )
                return@launch
            }

            val detail = if (videoCount > 0) {
                getString(
                    R.string.cache_location_migrate_body_video,
                    videoCount,
                    VideoCacheManager.formatBytes(usedBytes).replace(" ", ""),
                )
            } else {
                getString(R.string.cache_location_migrate_body_danmaku, danmakuCount)
            }
            WatchPanel(this@SettingsActivity, getText(R.string.cache_location_migrate_title)).apply {
                message(detail)
                option(getText(R.string.cache_location_migrate_move), selected = true) {
                    executeSwitchCacheLocation(
                        targetDir = if (isDefault) null else targetDir,
                        migrateExisting = true,
                    )
                }
                option(getText(R.string.cache_location_migrate_only_switch), selected = false) {
                    executeSwitchCacheLocation(
                        targetDir = if (isDefault) null else targetDir,
                        migrateExisting = false,
                    )
                }
                show()
            }
        }
    }

    private fun executeSwitchCacheLocation(targetDir: File?, migrateExisting: Boolean) {
        if (cacheLocationSwitching) return
        cacheLocationSwitching = true
        refreshCacheLocationUi()
        lifecycleScope.launch {
            val result = try {
                withContext(NonCancellable) {
                    container.cacheStorage.switchLocation(
                        targetBaseDir = targetDir,
                        migrateExisting = migrateExisting,
                        videoCache = container.videoCache,
                        danmakuCache = container.danmakuCache,
                    )
                }
            } finally {
                cacheLocationSwitching = false
            }
            if (isFinishing || isDestroyed) return@launch
            refreshVideoCacheUi()
            refreshCacheLocationUi()
            when (result) {
                is SwitchCacheLocationResult.Success -> {
                    container.audiobookCache.switchRootDirectory(
                        File(result.location.activeBaseDir, AudiobookCacheManager.DIR_NAME),
                    )
                    val m = result.migration
                    val toastText = when {
                        m != null && m.videoFilesCopied > 0 ->
                            getString(R.string.cache_location_switched_migrated, m.videoFilesCopied)
                        m != null && m.danmakuFilesCopied > 0 ->
                            getString(R.string.cache_location_switched_migrated_danmaku, m.danmakuFilesCopied)
                        result.location.isDefaultInternal ->
                            getString(R.string.cache_location_restored_default)
                        else ->
                            getString(R.string.cache_location_switched)
                    }
                    Toast.makeText(this@SettingsActivity, toastText, Toast.LENGTH_SHORT).show()
                }
                is SwitchCacheLocationResult.AlreadyActive -> {
                    val msg = if (result.location.isDefaultInternal) {
                        R.string.cache_location_restored_default
                    } else {
                        R.string.cache_location_already_active
                    }
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                }
                is SwitchCacheLocationResult.Blocked -> showCacheLocationBlocked(result.check)
                is SwitchCacheLocationResult.Failed -> {
                    val msg = if (result.lowStorage) {
                        getString(R.string.cache_location_low_storage)
                    } else {
                        getString(R.string.cache_location_switch_failed, result.message.ifBlank { "未知错误" })
                    }
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showCacheLocationBlocked(check: WriteCheckResult) {
        when (check.failure) {
            WriteCheckFailure.SCOPED_STORAGE_BLOCKED -> {
                WatchPanel(this, getText(R.string.cache_location_scoped_blocked_title)).apply {
                    message(getText(R.string.cache_location_scoped_blocked_body))
                    confirm(getText(R.string.update_ok)) {}
                    show()
                }
            }
            WriteCheckFailure.PERMISSION_DENIED -> {
                Toast.makeText(this, R.string.cache_location_permission_denied, Toast.LENGTH_LONG).show()
            }
            else -> {
                Toast.makeText(
                    this,
                    getString(R.string.cache_location_not_writable, check.detail.ifBlank { "权限不足" }),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun refreshPlaybackLabels() {
        playback.qualityStatus.text = qualityLabel(currentQuality)
        playback.defaultAspectStatus.setText(defaultAspect.labelRes)
        if (!::helpSettings.isInitialized) return
        helpSettings.kernelStatus.setText(
            when (currentKernel) {
                PlayerKernel.AUTO -> R.string.player_kernel_auto
                PlayerKernel.MEDIA3 -> R.string.player_kernel_media3
                PlayerKernel.IJK -> R.string.player_kernel_ijk
            },
        )
        helpSettings.decodeStatus.setText(decodeLabel(currentDecode))
    }

    private fun refreshDanmakuLabels() {
        if (::playback.isInitialized) playback.danmakuSettingsStatus.setText(
            if (currentDanmakuEnabled) R.string.settings_danmaku_on else R.string.settings_danmaku_off,
        )
        if (!::danmaku.isInitialized) return
        danmaku.danmakuAreaStatus.setText(danmakuAreaLabel(currentDanmakuArea))
        danmaku.danmakuOpacityStatus.text = SettingsStore.formatDanmakuOpacity(currentDanmakuOpacity)
        danmaku.danmakuTextScaleStatus.text = SettingsStore.formatDanmakuTextScale(currentDanmakuTextScale)
        danmaku.danmakuSpeedStatus.text = SettingsStore.formatDanmakuSpeed(currentDanmakuSpeed)
        refreshDanmakuDetailEnabled()
    }

    private fun refreshDanmakuDetailEnabled() {
        val on = currentDanmakuEnabled
        danmaku.danmakuAreaButton.isEnabled = on
        danmaku.danmakuOpacityButton.isEnabled = on
        danmaku.danmakuTextScaleButton.isEnabled = on
        danmaku.danmakuSpeedButton.isEnabled = on
        danmaku.danmakuMergeSwitch.isEnabled = on
        danmaku.danmakuAreaButton.alpha = if (on) 1f else 0.45f
        danmaku.danmakuOpacityButton.alpha = if (on) 1f else 0.45f
        danmaku.danmakuTextScaleButton.alpha = if (on) 1f else 0.45f
        danmaku.danmakuSpeedButton.alpha = if (on) 1f else 0.45f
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
        const val FOCUS_GRACE_MS = 300L
        const val STATE_SETTINGS_SCROLL = "settings_scroll_y"
        const val STATE_DANMAKU_SETTINGS = "settings_danmaku_page"
    }
}
