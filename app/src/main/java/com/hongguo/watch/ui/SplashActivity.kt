// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import androidx.core.animation.doOnEnd
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.R
import com.hongguo.watch.databinding.ActivitySplashBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * 冷启动开屏（v3）：玻璃红 squircle +「红果终端」+ 副标。
 * Theme 防白闪；首帧就绪后可早于 450ms 收场进 Main；热启动不闪。
 * 开屏路径不发网 / 不启解码器；GPL 仍在 Main RESUMED 后弹出。
 */
class SplashActivity : WatchDisplayActivity() {
    override val useCustomDisplaySize: Boolean = false

    private lateinit var binding: ActivitySplashBinding
    private var artificialStartedAt = 0L
    private var visibleStartedAt = 0L
    private var enterFinished = false
    private var dismissing = false
    private var pollJob: Job? = null
    private var enterAnim: AnimatorSet? = null
    private var arcAnim: ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        artificialStartedAt = SystemClock.uptimeMillis()

        if (!SplashGate.consumeColdSplash()) {
            goMainAndFinish(animated = false)
            return
        }

        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        // 显式钉死文案，避免资源/主题把字色或内容弄丢。
        binding.splashTitle.setText(R.string.app_name)
        binding.splashSubtitle.setText(R.string.splash_subtitle)
        binding.splashTitle.visibility = View.VISIBLE
        binding.splashSubtitle.visibility = View.VISIBLE
        binding.splashBrandGroup.alpha = 1f
        applySafeMargins()
        awaitFirstFrameThenRun()
    }

    override fun onDestroy() {
        enterAnim?.cancel()
        arcAnim?.cancel()
        pollJob?.cancel()
        super.onDestroy()
    }

    private fun applySafeMargins() {
        val round = WatchUi.useRoundLayout(this)
        val shortest = min(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels,
        )
        // 圆：短边约 5–8%；方：约 8–10%
        val fraction = if (round) 0.065f else 0.09f
        val margin = (shortest * fraction).toInt().coerceAtLeast(
            resources.getDimensionPixelSize(R.dimen.splash_ring_margin),
        )
        (binding.splashRing.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.setMargins(margin, margin, margin, margin)
            binding.splashRing.layoutParams = lp
        }

        val density = resources.displayMetrics.density
        val compactTiny = WatchUi.isCompactWatch(this) && shortest <= (240f * density)
        if (compactTiny) {
            binding.splashSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        }
    }

    private fun awaitFirstFrameThenRun() {
        binding.splashRoot.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (binding.splashRoot.viewTreeObserver.isAlive) {
                        binding.splashRoot.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    visibleStartedAt = SystemClock.uptimeMillis()
                    startEnterOrStatic()
                    startDismissPolling()
                    // 入场结束后再标首页就绪，避免首帧 alpha=0 时过早收场。
                    return true
                }
            },
        )
    }

    private fun startEnterOrStatic() {
        if (reduceMotion()) {
            binding.splashBrandGroup.alpha = 1f
            binding.splashBrandGroup.scaleX = 1f
            binding.splashBrandGroup.scaleY = 1f
            binding.splashRing.arcAlpha = 1f
            enterFinished = true
            SplashGate.notifyHomeReady()
            tryDismiss()
            return
        }

        // 从略透明起淡入，避免 0→1 窗口里只见 Theme 红印不见字标。
        binding.splashBrandGroup.alpha = 0.35f
        binding.splashBrandGroup.scaleX = SplashTimingPolicy.ENTER_SCALE_FROM
        binding.splashBrandGroup.scaleY = SplashTimingPolicy.ENTER_SCALE_FROM
        binding.splashRing.arcAlpha = 0f

        val brandAlpha = ObjectAnimator.ofFloat(binding.splashBrandGroup, View.ALPHA, 0.35f, 1f)
        val brandSx = ObjectAnimator.ofFloat(
            binding.splashBrandGroup,
            View.SCALE_X,
            SplashTimingPolicy.ENTER_SCALE_FROM,
            1f,
        )
        val brandSy = ObjectAnimator.ofFloat(
            binding.splashBrandGroup,
            View.SCALE_Y,
            SplashTimingPolicy.ENTER_SCALE_FROM,
            1f,
        )

        enterAnim = AnimatorSet().apply {
            duration = SplashTimingPolicy.ENTER_MS
            interpolator = DecelerateInterpolator()
            playTogether(brandAlpha, brandSx, brandSy)
            doOnEnd {
                enterFinished = true
                SplashGate.notifyHomeReady()
                tryDismiss()
            }
            start()
        }

        arcAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SplashTimingPolicy.ARC_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { binding.splashRing.arcAlpha = it.animatedValue as Float }
            start()
        }
    }

    private fun startDismissPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive && !dismissing) {
                tryDismiss()
                delay(16L)
            }
        }
    }

    private fun tryDismiss() {
        if (dismissing || visibleStartedAt == 0L) return
        val now = SystemClock.uptimeMillis()
        val visible = now - visibleStartedAt
        val artificial = now - artificialStartedAt
        if (!SplashTimingPolicy.shouldDismiss(
                visibleElapsedMs = visible,
                artificialElapsedMs = artificial,
                homeReady = SplashGate.isHomeReady(),
                enterFinished = enterFinished,
            )
        ) {
            return
        }
        dismissToMain()
    }

    private fun dismissToMain() {
        if (dismissing) return
        dismissing = true
        pollJob?.cancel()
        enterAnim?.cancel()
        arcAnim?.cancel()

        val go = {
            goMainAndFinish(animated = false)
        }
        if (reduceMotion() || binding.splashRoot.alpha < 0.05f) {
            go()
            return
        }
        binding.splashRoot.animate()
            .alpha(0f)
            .setDuration(SplashTimingPolicy.FADE_OUT_MS)
            .withEndAction { go() }
            .start()
    }

    private fun goMainAndFinish(animated: Boolean) {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            },
        )
        if (animated) {
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        finish()
    }

    private fun reduceMotion(): Boolean {
        return try {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (_: Throwable) {
            false
        }
    }
}
