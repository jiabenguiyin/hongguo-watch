package com.hongguo.watch.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.core.view.updatePadding
import com.hongguo.watch.R
import kotlin.math.roundToInt

/** Slides the foreground just far enough to uncover the action at the right edge. */
internal class SwipeRevealRow(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private lateinit var content: View
    private lateinit var delete: View
    private val actionClip = Rect()
    private var onDelete: (() -> Unit)? = null
    private var animator: ValueAnimator? = null
    private var restingLeftPadding = 0
    val revealDistance = (
        resources.getDimensionPixelSize(R.dimen.library_swipe_action_width) +
            resources.getDimensionPixelSize(R.dimen.library_swipe_action_gap)
        ).toFloat()
    private val leadingShift = resources.getDimension(R.dimen.watch_pad_tight)

    val canRevealAction: Boolean get() = onDelete != null
    var actionProgress = 0f
        private set
    var isActionRevealed: Boolean = false
        private set

    override fun onFinishInflate() {
        super.onFinishInflate()
        content = findViewById(R.id.rowContent)
        delete = findViewById(R.id.swipeDeleteAction)
        restingLeftPadding = content.paddingLeft
        delete.setOnClickListener {
            val action = onDelete ?: return@setOnClickListener
            if (dismissAction()) action()
        }
    }

    fun bindSwipeAction(@StringRes label: Int, onDelete: (() -> Unit)?) {
        this.onDelete = onDelete
        delete.contentDescription = context.getString(label)
        settleAction(reveal = false, animate = false)
    }

    fun dragAction(progress: Float) {
        if (!canRevealAction) return
        animator?.cancel()
        render(progress)
    }

    fun dismissAction(animate: Boolean = true): Boolean {
        if (!isActionRevealed) return false
        settleAction(reveal = false, animate = animate)
        return true
    }

    fun settleAction(reveal: Boolean, animate: Boolean = true) {
        animator?.cancel()
        isActionRevealed = reveal && canRevealAction
        val target = if (isActionRevealed) 1f else 0f
        delete.isEnabled = isActionRevealed
        delete.isFocusable = isActionRevealed
        delete.importantForAccessibility =
            if (isActionRevealed) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO
        if (!animate || actionProgress == target || !isAttachedToWindow) {
            render(target)
            return
        }
        animator = ValueAnimator.ofFloat(actionProgress, target).apply {
            duration = 170L
            interpolator = DecelerateInterpolator()
            addUpdateListener { render(it.animatedValue as Float) }
            start()
        }
    }

    private fun render(progress: Float) {
        actionProgress = progress
        val offset = revealDistance * progress
        content.translationX = -offset
        isActivated = offset > 0f
        // Keep a small inset at the left edge as the translated foreground is clipped.
        val leftPadding = restingLeftPadding + (offset - leadingShift * progress).roundToInt()
        if (leftPadding != content.paddingLeft) content.updatePadding(left = leftPadding)
        delete.visibility = when {
            !canRevealAction -> GONE
            offset > 0f -> VISIBLE
            else -> INVISIBLE
        }
        clipDeleteAction(offset)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (actionProgress > 0f) clipDeleteAction(revealDistance * actionProgress)
    }

    private fun clipDeleteAction(offset: Float) {
        val covered = (delete.width - offset.roundToInt()).coerceAtLeast(0)
        actionClip.set(covered, 0, delete.width, delete.height)
        delete.clipBounds = actionClip
    }

    override fun onDetachedFromWindow() {
        settleAction(reveal = false, animate = false)
        super.onDetachedFromWindow()
    }
}
