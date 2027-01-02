// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.data.UpdateMirrorSpeedTest
import com.hongguo.watch.databinding.ActivityUpdateMirrorsBinding
import com.hongguo.watch.databinding.ItemUpdateMirrorBinding
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Date

class UpdateMirrorActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityUpdateMirrorsBinding
    private val settings get() = (application as HongguoWatchApp).container.settings
    private val nodes = listOf(UpdateMirrorPolicy.OFFICIAL_NODE) + UpdateMirrorPolicy.BUILT_IN_NODES
    private var preference: UpdateMirrorPolicy.Preference? = null
    private var target: UpdateMirrorSpeedTest.Target? = null
    private var testJob: Job? = null
    private var speedSort = true
    private var statusMessage: Int? = null
    private var testProgress: String? = null
    private val liveResults = LinkedHashMap<String, UpdateMirrorSpeedTest.Result>()

    private data class Measurement(
        val network: Network,
        val target: UpdateMirrorSpeedTest.Target?,
        val results: Map<String, UpdateMirrorSpeedTest.Result>,
        val time: Long = System.currentTimeMillis(),
        val uptime: Long = SystemClock.elapsedRealtime(),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityUpdateMirrorsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mirrorScroll.useWatchScroll(binding.root, cards = WatchUi.useRoundLayout(this),
            roundGroups = listOf(binding.mirrorList))
        binding.mirrorScroll.useRectangularScroll(groups = listOf(binding.mirrorList), includeDirectRows = false)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.mirrorRoot, topChrome = binding.mirrorToolbar, scrollBodies = listOf(binding.mirrorScroll),
        )
        if (WatchUi.useRoundLayout(this)) {
            binding.toolbarClock.isVisible = true
            WatchToolbarClock(this, binding.toolbarClock)
        }
        target = readTarget()

        binding.mirrorBack.setOnClickListener { finish() }
        binding.mirrorMode.setOnClickListener { showModePicker() }
        binding.mirrorTest.setOnClickListener {
            val running = testJob
            if (running != null) running.cancel() else confirmSpeedTest()
        }
        binding.mirrorSortSpeed.setOnClickListener {
            speedSort = true
            render()
        }
        binding.mirrorSortLatency.setOnClickListener {
            speedSort = false
            render()
        }
        render()
        lifecycleScope.launch {
            preference = settings.updateMirrorPreferenceNow()
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onStop() {
        testJob?.cancel()
        super.onStop()
    }

    private fun showModePicker() {
        val modes = listOf(UpdateMirrorPolicy.Mode.AUTO, UpdateMirrorPolicy.Mode.OFFICIAL)
        showWatchChoice(
            R.string.menu_mirror_method,
            listOf(getText(R.string.update_mirror_auto), getText(R.string.update_mirror_official_only)),
            modes.indexOfFirst { it == preference?.mode },
        ) { index -> choose(modes[index], UpdateMirrorPolicy.DEFAULT_MIRROR_BASE) }
    }

    private fun confirmSpeedTest() {
        val connection = UpdateTestNetwork.capture(this)
        if (connection == null) {
            statusMessage = R.string.update_mirror_test_offline
            render()
            return
        }
        if (!connection.metered) {
            startSpeedTest(connection)
            return
        }
        confirmWatchAction(
            R.string.update_mirror_test_metered_title, getText(R.string.update_mirror_test_metered_message),
            R.string.update_mirror_test_continue,
        ) { startSpeedTest(connection) }
    }

    private fun startSpeedTest(connection: UpdateTestNetwork) {
        val current = UpdateTestNetwork.capture(this)
        if (current == null || current.network != connection.network ||
            (!connection.metered && current.metered)
        ) {
            notify(R.string.update_mirror_test_network_changed)
            return
        }

        val profile = if (current.isUnmeteredWifi) {
            UpdateMirrorSpeedTest.Profile.WIFI
        } else {
            UpdateMirrorSpeedTest.Profile.METERED
        }
        statusMessage = null
        liveResults.clear()
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val results = UpdateMirrorSpeedTest.measure(
                    network = current.network,
                    target = target,
                    profile = profile,
                    onProgress = { completed, total ->
                        if (!current.isCurrent || (profile == UpdateMirrorSpeedTest.Profile.WIFI && !current.isUnmeteredWifi)) {
                            statusMessage = R.string.update_mirror_test_network_changed
                            cancel()
                        } else {
                            testProgress = getString(R.string.update_mirror_test_progress_count, completed, total)
                            binding.mirrorSummary.text = testProgress
                        }
                    },
                    onResult = { nodeResult ->
                        liveResults[nodeResult.base] = nodeResult
                        render()
                    },
                )
                if (!current.isCurrent) {
                    statusMessage = R.string.update_mirror_test_network_changed
                    return@launch
                }
                lastMeasurement = Measurement(current.network, target, results.associateBy { it.base })
                val best = results.firstOrNull { it.elapsedMs != null }
                if (best == null) {
                    statusMessage = R.string.update_mirror_test_no_match
                } else if (!saveChoice(UpdateMirrorPolicy.Mode.PREFERRED, best.base)) {
                    statusMessage = R.string.update_mirror_save_failed
                }
            } catch (_: IOException) {
                statusMessage = R.string.update_mirror_test_unavailable
            } finally {
                testJob = null
                testProgress = null
                liveResults.clear()
                render()
            }
        }
        testJob = job
        render()
        job.start()
    }

    private fun choose(mode: UpdateMirrorPolicy.Mode, base: String) {
        if (testJob != null) return
        lifecycleScope.launch {
            if (saveChoice(mode, base)) {
                statusMessage = null
                render()
            } else {
                notify(R.string.update_mirror_save_failed)
            }
        }
    }

    private suspend fun saveChoice(mode: UpdateMirrorPolicy.Mode, base: String): Boolean {
        val selected = UpdateMirrorPolicy.Preference(mode, base)
        return try {
            settings.setUpdateMirrorPreference(selected)
            preference = selected
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun render() {
        val connection = UpdateTestNetwork.capture(this)
        val snapshot = lastMeasurement?.takeIf {
            it.target == target && connection?.network == it.network &&
                SystemClock.elapsedRealtime() - it.uptime <= MEASUREMENT_MAX_AGE_MS
        }
        val current = preference
        val selected = when (current?.mode) {
            UpdateMirrorPolicy.Mode.OFFICIAL -> UpdateMirrorPolicy.GITHUB_HOME
            UpdateMirrorPolicy.Mode.AUTO -> if (UpdateMirrorPolicy.isLikelyMainlandChina()) {
                current.mirrorBase
            } else {
                UpdateMirrorPolicy.GITHUB_HOME
            }
            UpdateMirrorPolicy.Mode.PREFERRED -> current.mirrorBase
            null -> null
        }
        val running = testJob != null
        binding.mirrorTest.isEnabled = current != null
        binding.mirrorMode.isEnabled = current != null && !running
        binding.mirrorTest.setText(
            when {
                running -> R.string.update_mirror_test_stop
                snapshot != null -> R.string.update_mirror_test_again
                else -> R.string.update_mirror_speed_test
            },
        )
        binding.mirrorMode.contentDescription = getString(R.string.menu_mirror_method)
        binding.mirrorSortSpeed.isSelected = speedSort
        binding.mirrorSortLatency.isSelected = !speedSort
        binding.mirrorSummary.text = when {
            running -> testProgress ?: getText(R.string.update_mirror_test_progress)
            statusMessage != null -> getText(checkNotNull(statusMessage))
            snapshot != null -> getString(
                R.string.update_mirror_test_time,
                DateFormat.getTimeFormat(this).format(Date(snapshot.time)),
            )
            connection?.isUnmeteredWifi == true -> {
                val sampleMb = UpdateMirrorSpeedTest.WIFI_SAMPLE_BYTES / 1_000_000
                getString(R.string.update_mirror_test_wifi_hint, sampleMb, sampleMb * nodes.size)
            }
            connection == null -> getText(R.string.update_mirror_test_offline)
            else -> getText(R.string.update_mirror_test_pending)
        }

        val results = if (running) liveResults else snapshot?.results.orEmpty()
        val sorted = nodes.sortedBy { node ->
            val measurement = results[node.base]
            if (speedSort) measurement?.elapsedMs ?: Long.MAX_VALUE
            else measurement?.firstByteMs ?: Long.MAX_VALUE
        }
        binding.mirrorList.removeAllViews()
        for (node in sorted) {
            val row = ItemUpdateMirrorBinding.inflate(layoutInflater, binding.mirrorList, false)
            row.mirrorName.text = if (node.base == UpdateMirrorPolicy.GITHUB_HOME) {
                getString(R.string.update_mirror_official)
            } else {
                node.key
            }
            val result = results[node.base]
            row.mirrorMetrics.isVisible = result != null || running
            row.mirrorMetrics.text = metricLabel(result)
            row.mirrorMetrics.setTextColor(ContextCompat.getColor(
                this, if (result?.elapsedMs != null) R.color.watch_teal else R.color.watch_label,
            ))
            val isSelected = node.base == selected
            row.mirrorSelected.visibility = if (isSelected) View.VISIBLE else View.GONE
            row.root.isSelected = isSelected
            ViewCompat.setStateDescription(
                row.root,
                if (isSelected) getText(R.string.update_mirror_selected_a11y) else null,
            )
            row.root.isEnabled = current != null && !running
            row.root.setOnClickListener { choose(UpdateMirrorPolicy.Mode.PREFERRED, node.base) }
            binding.mirrorList.addView(row.root)
        }
    }

    private fun metricLabel(result: UpdateMirrorSpeedTest.Result?): CharSequence {
        if (result == null) return getText(R.string.update_mirror_test_pending)
        val speed = result.effectiveBytesPerSecond
        val latency = result.firstByteMs
        if (speed != null && latency != null) {
            return getString(R.string.update_mirror_test_metrics, speed * 8.0 / 1_000_000, latency)
        }
        return getText(
            when (result.failure) {
                UpdateMirrorSpeedTest.Failure.TIMEOUT -> R.string.update_mirror_test_timeout
                UpdateMirrorSpeedTest.Failure.INVALID_RESPONSE -> R.string.update_mirror_test_invalid
                else -> R.string.update_mirror_test_failed_node
            },
        )
    }

    private fun notify(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun readTarget(): UpdateMirrorSpeedTest.Target? {
        val tag = intent.getStringExtra(EXTRA_TAG) ?: return null
        val url = intent.getStringExtra(EXTRA_URL) ?: return null
        val name = intent.getStringExtra(EXTRA_NAME) ?: return null
        return UpdateMirrorSpeedTest.Target(tag, url, name, intent.getLongExtra(EXTRA_SIZE, 0))
    }

    companion object {
        private const val EXTRA_TAG = "mirror_release_tag"
        private const val EXTRA_URL = "mirror_release_url"
        private const val EXTRA_NAME = "mirror_release_asset"
        private const val EXTRA_SIZE = "mirror_release_size"
        private const val MEASUREMENT_MAX_AGE_MS = 10 * 60 * 1000L
        private var lastMeasurement: Measurement? = null

        fun open(activity: Activity, release: UpdateChecker.Result? = null) {
            val intent = Intent(activity, UpdateMirrorActivity::class.java)
            release?.let(UpdateMirrorSpeedTest::targetFrom)?.let { target ->
                intent.putExtra(EXTRA_TAG, target.tag)
                intent.putExtra(EXTRA_URL, target.url)
                intent.putExtra(EXTRA_NAME, target.name)
                intent.putExtra(EXTRA_SIZE, target.size)
            }
            activity.startActivity(intent)
        }
    }
}

/** Snapshot the network before asking permission for a metered connection. */
internal class UpdateTestNetwork private constructor(
    private val connectivity: ConnectivityManager,
    val network: Network,
    val metered: Boolean,
) {
    val isCurrent: Boolean get() = network == connectivity.activeNetwork

    val isUnmeteredWifi: Boolean
        get() {
            if (!isCurrent || connectivity.isActiveNetworkMetered) return false
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

    companion object {
        fun capture(context: Context): UpdateTestNetwork? {
            val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = connectivity.activeNetwork ?: return null
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
            val metered = connectivity.isActiveNetworkMetered ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            return UpdateTestNetwork(connectivity, network, metered)
        }
    }
}
