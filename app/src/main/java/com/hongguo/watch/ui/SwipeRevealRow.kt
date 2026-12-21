package com.hongguo.watch.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.StringRes
import com.hongguo.watch.R
import kotlin.math.roundToInt

/**
 * Wear OS Material 3 (1.7.1) SwipeToReveal 列表项容器：
 * - 左滑在右侧渐显圆角胶囊删除按钮，半滑停驻（可点击删除）
 * - 继续左滑过 56% 阈值触发震动反馈，胶囊动态拉宽并亮出「删除/移除」文字，松手直接触发删除
 */
internal class SwipeRevealRow(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private lateinit var content: View
    private lateinit var delete: View
    private var deleteLabel: TextView? = null
    private val actionClip = Rect()
    private val m3Ease = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var onDelete: (() -> Unit)? = null
    private var boundKey: Any? = null
    private var animator: ValueAnimator? = null
    private var fullSwipeEnabled = true

    val baseActionWidth = resources.getDimensionPixelSize(R.dimen.library_swipe_action_width).toFloat()
    val actionGap = resources.getDimensionPixelSize(R.dimen.library_swipe_action_gap).toFloat()
    val revealDistance = baseActionWidth + actionGap

    val canRevealAction: Boolean get() = onDelete != null
    val isFullSwipeEnabled: Boolean get() = fullSwipeEnabled && canRevealAction
    var currentOffsetPx = 0f
        private set
    val actionProgress: Float
        get() = if (revealDistance > 0f) (currentOffsetPx / revealDistance).coerceAtLeast(0f) else 0f
    var isActionRevealed: Boolean = false
        private set
    var isFullSwipeArmed: Boolean = false
        private set

    override fun onFinishInflate() {
        super.onFinishInflate()
        content = findViewById(R.id.rowContent)
        delete = findViewById(R.id.swipeDeleteAction)
        deleteLabel = findViewById(R.id.swipeDeleteLabel)
        delete.setOnClickListener {
            val action = onDelete ?: return@setOnClickListener
            if (dismissAction()) {
                performConfirmHaptic()
                action()
            }
        }
    }

    fun bindSwipeAction(
        @StringRes label: Int,
        onDelete: (() -> Unit)?,
        @StringRes pillText: Int = R.string.library_delete,
        fullSwipe: Boolean = true,
        itemKey: Any? = null,
    ) {
        val sameActiveItem = itemKey != null && itemKey == boundKey && onDelete != null
        this.onDelete = onDelete
        this.boundKey = itemKey
        this.fullSwipeEnabled = fullSwipe
        delete.contentDescription = context.getString(label)
        deleteLabel?.setText(pillText)
        if (!sameActiveItem) {
            settleAction(reveal = false, animate = false)
        }
    }

    fun dragOffset(offsetPx: Float) {
        if (!canRevealAction) return
        animator?.cancel()
        animator = null
        val maxOffset = SwipeRevealMath.maxDragOffsetPx(width, revealDistance, isFullSwipeEnabled)
        val clamped = offsetPx.coerceIn(0f, maxOffset)
        val nextArmed = SwipeRevealMath.isFullSwipeArmed(
            offsetPx = clamped,
            rowWidthPx = width,
            currentlyArmed = isFullSwipeArmed,
            fullSwipeEnabled = isFullSwipeEnabled,
        )
        if (nextArmed != isFullSwipeArmed) {
            isFullSwipeArmed = nextArmed
            performHapticFeedback(
                if (nextArmed) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK,
            )
        }
        renderOffset(clamped)
    }

    fun dragAction(progress: Float) {
        dragOffset(revealDistance * progress)
    }

    fun dismissAction(animate: Boolean = true): Boolean {
        if (!isActionRevealed && currentOffsetPx <= 0f) return false
        settleAction(reveal = false, animate = animate)
        return true
    }

    fun settleAction(reveal: Boolean, animate: Boolean = true) {
        animator?.cancel()
        animator = null
        isActionRevealed = reveal && canRevealAction
        isFullSwipeArmed = false
        val targetOffset = if (isActionRevealed) revealDistance else 0f
        updateAccessibilityAndEnabled(isActionRevealed)
        if (!animate || currentOffsetPx == targetOffset || !isAttachedToWindow || !animatorsEnabled()) {
            renderOffset(targetOffset)
            return
        }
        val startOffset = currentOffsetPx
        animator = ValueAnimator.ofFloat(startOffset, targetOffset).apply {
            duration = SwipeRevealMath.SETTLE_DURATION_MS
            interpolator = m3Ease
            addUpdateListener { renderOffset(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                }
            })
            start()
        }
    }

    fun commitFullSwipeDelete() {
        val action = onDelete ?: run {
            settleAction(reveal = false, animate = true)
            return
        }
        animator?.cancel()
        animator = null
        isActionRevealed = false
        isFullSwipeArmed = true
        updateAccessibilityAndEnabled(false)
        performConfirmHaptic()
        if (!isAttachedToWindow || width <= 0 || !animatorsEnabled()) {
            isFullSwipeArmed = false
            renderOffset(0f)
            action()
            return
        }
        val startOffset = currentOffsetPx
        val commitOffset = width * 0.90f
        animator = ValueAnimator.ofFloat(startOffset, commitOffset).apply {
            duration = SwipeRevealMath.FULL_SWIPE_COMMIT_DURATION_MS
            interpolator = m3Ease
            addUpdateListener { renderOffset(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                    if (cancelled) return
                    action()
                    if (isAttachedToWindow) {
                        settleAction(reveal = false, animate = true)
                    } else {
                        isFullSwipeArmed = false
                        renderOffset(0f)
                    }
                }
            })
            start()
        }
    }

    private fun updateAccessibilityAndEnabled(revealed: Boolean) {
        delete.isEnabled = revealed
        delete.isFocusable = revealed
        delete.importantForAccessibility =
            if (revealed) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun renderOffset(offsetPx: Float) {
        currentOffsetPx = offsetPx
        content.translationX = -offsetPx
        isActivated = offsetPx > 0f
        delete.isActivated = isFullSwipeArmed
        delete.visibility = when {
            !canRevealAction -> GONE
            offsetPx > 0f -> VISIBLE
            else -> INVISIBLE
        }
        if (offsetPx > 0f && width > 0) {
            delete.alpha = SwipeRevealMath.actionAlpha(offsetPx, width)
            layoutDeletePill(offsetPx)
        } else {
            delete.alpha = 0f
            delete.clipBounds = null
            deleteLabel?.visibility = GONE
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (currentOffsetPx > 0f && width > 0) {
            layoutDeletePill(currentOffsetPx)
        }
    }

    private fun layoutDeletePill(offsetPx: Float) {
        val rowWidth = width
        if (rowWidth <= 0) return
        val pillTop = if (content.height > 0) content.top else 0
        val pillBottom = if (content.height > 0) content.bottom else height
        val pillHeight = (pillBottom - pillTop).coerceAtLeast(1)
        val pillWidth = SwipeRevealMath.actionPillWidthPx(
            offsetPx = offsetPx,
            baseActionWidthPx = baseActionWidth,
            gapPx = actionGap,
            maxWidthPx = rowWidth,
        )
        val showLabel = isFullSwipeArmed && pillWidth >= (baseActionWidth * 1.45f).roundToInt()
        deleteLabel?.visibility = if (showLabel) VISIBLE else GONE
        delete.measure(
            MeasureSpec.makeMeasureSpec(pillWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(pillHeight, MeasureSpec.EXACTLY),
        )
        val pillLeft = rowWidth - pillWidth
        delete.layout(pillLeft, pillTop, rowWidth, pillBottom)

        val visibleSpan = (offsetPx - actionGap).roundToInt().coerceAtLeast(0)
        if (visibleSpan < pillWidth) {
            val covered = (pillWidth - visibleSpan).coerceIn(0, pillWidth)
            actionClip.set(covered, 0, pillWidth, pillHeight)
            delete.clipBounds = actionClip
        } else {
            delete.clipBounds = null
        }
    }

    private fun performConfirmHaptic() {
        val code = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        performHapticFeedback(code)
    }

    private fun animatorsEnabled(): Boolean =
        Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        isActionRevealed = false
        isFullSwipeArmed = false
        boundKey = null
        updateAccessibilityAndEnabled(false)
        renderOffset(0f)
        super.onDetachedFromWindow()
    }
}
