// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.R
import com.hongguo.watch.data.NoticeClient
import com.hongguo.watch.databinding.ActivityAboutBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 微信式「功能介绍」：应用内滚动展示版本与功能要点；
 * 更新说明 / 历史版本均在应用内打开，不跳系统浏览器。
 */
class AboutActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.useRoundLayout(this)) {
            (binding.aboutScroll.getChildAt(0) as android.widget.LinearLayout).splitRoundSettingsGroups()
        }
        binding.aboutScroll.useWatchScroll(binding.root, cards = true,
            fixed = setOf(binding.aboutFeatures, binding.aboutBlurb))
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(
            binding.aboutRoot, topChrome = binding.aboutToolbar,
            scrollBodies = listOf(binding.aboutScroll),
        )
        WatchToolbarClock(this, binding.toolbarClock)

        binding.backButton.setOnClickListener { finish() }
        binding.aboutVersion.text = getString(
            R.string.about_version_line,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
        binding.releaseNotesButton.setOnClickListener {
            startActivity(Intent(this, ReleaseNotesActivity::class.java))
        }
        binding.releaseHistoryButton.setOnClickListener {
            startActivity(Intent(this, ReleaseHistoryActivity::class.java))
        }
        binding.noticeButton.setOnClickListener { checkNotice() }
        if (BuildConfig.SUPPORT_ENABLED) {
            binding.supportButton.isVisible = true
            binding.supportButton.setOnClickListener { showSupportPanel() }
        }
    }

    private fun checkNotice() {
        binding.noticeButton.isEnabled = false
        binding.noticeLabel.setText(R.string.notice_loading)
        lifecycleScope.launch {
            try {
                val notice = NoticeClient.latest()
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !hasWindowFocus()) return@launch
                val preferences = getSharedPreferences(FIRST_RUN_NOTICE_PREFS, MODE_PRIVATE)
                if (notice == null || (notice.firstRunOnly && notice.id != preferences.getString(LAST_READ_NOTICE, null))) {
                    Toast.makeText(this@AboutActivity, R.string.notice_empty, Toast.LENGTH_SHORT).show()
                } else showAppNotice(notice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (hasWindowFocus()) {
                    Toast.makeText(this@AboutActivity, R.string.notice_error, Toast.LENGTH_SHORT).show()
                }
            } finally {
                binding.noticeButton.isEnabled = true
                binding.noticeLabel.setText(R.string.notice_latest)
            }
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
            binding.aboutRoot, topChrome = binding.aboutToolbar,
            scrollBodies = listOf(binding.aboutScroll),
        )
    }
}
