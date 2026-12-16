// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.os.Bundle
import android.view.View
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.UpdateChecker
import com.hongguo.watch.data.UpdateMirrorPolicy
import com.hongguo.watch.databinding.ActivityReleaseNotesBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用内展示单条 Release 更新说明（拉取 GitHub body 后排版，不外链浏览器）。
 * 可传入 [EXTRA_TITLE] / [EXTRA_BODY]；缺省则拉取最新正式版。
 */
class ReleaseNotesActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityReleaseNotesBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReleaseNotesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.releaseNotesScroll.useWatchScroll(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.releaseNotesRoot, topChrome = binding.releaseNotesToolbar,
            scrollBodies = listOf(binding.releaseNotesScroll),
        )
        WatchToolbarClock(this, binding.toolbarClock)

        binding.backButton.setOnClickListener { finish() }

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val body = intent.getStringExtra(EXTRA_BODY)
        if (title.isNotBlank()) {
            binding.releaseHeading.visibility = View.VISIBLE
            binding.releaseHeading.text = title
        }
        if (body != null) {
            showBody(body)
        } else {
            loadLatest()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.releaseNotesRoot, topChrome = binding.releaseNotesToolbar,
            scrollBodies = listOf(binding.releaseNotesScroll),
        )
    }

    private fun loadLatest() {
        binding.releaseNotesProgress.visibility = View.VISIBLE
        binding.releaseNotesScroll.visibility = View.GONE
        binding.releaseNotesBody.setOnClickListener(null)
        binding.releaseNotesBody.isClickable = false
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val preference =
                        (application as HongguoWatchApp).container.settings.updateMirrorPreferenceNow()
                    val apiUrls = UpdateMirrorPolicy.apiCandidateUrls(
                        preference = preference,
                        officialApi = UpdateChecker.latestApiUrl(),
                    )
                    UpdateChecker.check(apiUrls = apiUrls)
                }
            }
            binding.releaseNotesProgress.visibility = View.GONE
            binding.releaseNotesScroll.visibility = View.VISIBLE
            result.onSuccess { release ->
                binding.releaseHeading.visibility = View.VISIBLE
                binding.releaseHeading.text = ReleaseNotesFormatter.title(release.releaseName).ifBlank {
                    getString(R.string.about_release_notes_version, release.versionName)
                }
                showBody(release.body)
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                binding.releaseNotesBody.setOnClickListener { loadLatest() }
                binding.releaseNotesBody.setTextColor(
                    ContextCompat.getColor(this@ReleaseNotesActivity, R.color.text_secondary),
                )
                binding.releaseNotesBody.text = getString(R.string.menu_release_retry)
            }
        }
    }

    private fun showBody(raw: String) {
        val colors = ReleaseNotesFormatter.Colors(
            heading = ContextCompat.getColor(this, R.color.text_primary),
            body = ContextCompat.getColor(this, R.color.text_primary),
            muted = ContextCompat.getColor(this, R.color.text_secondary),
        )
        val formatted = ReleaseNotesFormatter.format(raw, colors)
        if (formatted.isBlank()) {
            binding.releaseNotesBody.setTextColor(
                ContextCompat.getColor(this, R.color.text_secondary),
            )
            binding.releaseNotesBody.text = getString(R.string.about_notes_empty)
        } else {
            binding.releaseNotesBody.setTextColor(
                ContextCompat.getColor(this, R.color.text_primary),
            )
            binding.releaseNotesBody.text = formatted
        }
    }

    companion object {
        const val EXTRA_TITLE = "release_notes_title"
        const val EXTRA_BODY = "release_notes_body"
    }
}
