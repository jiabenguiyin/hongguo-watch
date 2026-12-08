// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.hongguo.watch.R
import com.hongguo.watch.databinding.ActivitySplashBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 由首页在进程冷启动时展示，结束后直接返回已经打开的首页。 */
class SplashActivity : WatchDisplayActivity() {
    override val useCustomDisplaySize: Boolean = false

    private lateinit var binding: ActivitySplashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        val startedAt = SystemClock.uptimeMillis()
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            dismissSplash()
            return
        }

        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        sizeComposition()

        binding.root.doOnPreDraw {
            val visibleMs = SplashTimingPolicy.visibleDurationMs(SystemClock.uptimeMillis() - startedAt)
            if (!reduceMotion() && visibleMs >= SplashTimingPolicy.ENTER_MS) animateEntrance()
            lifecycleScope.launch {
                delay(visibleMs)
                lifecycle.withResumed {
                    if (!isFinishing) dismissSplash()
                }
            }
        }
    }

    override fun onDestroy() {
        if (::binding.isInitialized) binding.splashBrandGroup.animate().cancel()
        super.onDestroy()
    }

    private fun sizeComposition() {
        val metrics = resources.displayMetrics
        val shortest = minOf(metrics.widthPixels, metrics.heightPixels)

        // 按屏幕短边统一缩放红印、字标和行间距。
        val markSize = (shortest * 0.53f).roundToInt()
            .coerceAtMost(resources.getDimensionPixelSize(R.dimen.splash_mark_max_size))
        binding.splashMark.updateLayoutParams<LinearLayout.LayoutParams> {
            width = markSize
            height = markSize
        }
        binding.splashTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, markSize * 0.175f)
        binding.splashTitle.paint.textSkewX = -0.19f
        binding.splashTitle.updateLayoutParams<LinearLayout.LayoutParams> {
            topMargin = (markSize * 0.025f).roundToInt()
        }
        binding.splashSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, markSize * 0.078f)
        binding.splashSubtitle.updateLayoutParams<LinearLayout.LayoutParams> {
            topMargin = (markSize * 0.065f).roundToInt()
        }
        binding.splashBrandGroup.translationY = -markSize * 0.035f
    }

    private fun animateEntrance() {
        val brand = binding.splashBrandGroup
        brand.scaleX = SplashTimingPolicy.ENTER_SCALE_FROM
        brand.scaleY = SplashTimingPolicy.ENTER_SCALE_FROM
        brand.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(SplashTimingPolicy.ENTER_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun dismissSplash() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun reduceMotion(): Boolean = runCatching {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)
}
