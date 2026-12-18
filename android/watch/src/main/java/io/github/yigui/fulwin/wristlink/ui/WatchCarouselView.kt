package io.github.yigui.fulwin.wristlink.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Pure single-axis horizontal carousel with 1:1 finger tracking, circular depth scale/fade,
 * and velocity-aware spring settling. Eliminates OS top/bottom gesture conflicts on ColorOS Watch.
 */
class WatchCarouselView(context: Context) : FrameLayout(context) {
    private val pages = mutableListOf<View>()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity

    var currentIndex: Int = 0
        private set
    var swipeLocked: Boolean = false
    var onPageChanged: ((Int) -> Unit)? = null
    /** Invoked when user swipes upward on a page that supports a bottom comfort/control drawer. */
    var onSwipeUp: ((Int) -> Boolean)? = null
    var swipeUpEnabledPages: Set<Int> = setOf(0, 1)
    /** Invoked when user pulls downward on a page that supports pull-to-refresh (e.g. Home). */
    var onSwipeDown: ((Int) -> Boolean)? = null
    var swipeDownEnabledPages: Set<Int> = setOf(0)

    private var downX = 0f
    private var downY = 0f
    private var dragOffsetPx = 0f
    private var isDragging = false
    private var trackingVerticalUp = false
    private var trackingVerticalDown = false
    private var pullDownTicked = false
    private val verticalSwipeThreshold = WatchTheme.dp(context, 44f)
    private var velocityTracker: VelocityTracker? = null
    private var settleAnimator: ValueAnimator? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
    }

    fun setPages(views: List<View>) {
        removeAllViews()
        pages.clear()
        pages.addAll(views)
        views.forEachIndexed { idx, view ->
            view.visibility = if (idx == currentIndex) View.VISIBLE else View.GONE
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        applyVisualOffset(0f)
    }

    fun currentPageView(): View? = pages.getOrNull(currentIndex)

    fun setPage(index: Int, animate: Boolean = true) {
        val clamped = index.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        if (clamped == currentIndex && dragOffsetPx == 0f) return
        settleAnimator?.cancel()
        if (!animate || width == 0) {
            currentIndex = clamped
            dragOffsetPx = 0f
            applyVisualOffset(0f)
            onPageChanged?.invoke(currentIndex)
            return
        }
        val targetOffset = (currentIndex - clamped) * width.toFloat()
        animateTo(targetOffset, clamped)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (swipeLocked || pages.size <= 1) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settleAnimator?.cancel()
                downX = ev.x
                downY = ev.y
                isDragging = false
                trackingVerticalUp = false
                trackingVerticalDown = false
                pullDownTicked = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > touchSlop * 1.2f && abs(dx) > abs(dy) * 1.35f) {
                    isDragging = true
                    trackingVerticalUp = false
                    trackingVerticalDown = false
                    downX = ev.x
                    return true
                }
                if (currentIndex in swipeUpEnabledPages && dy < -touchSlop * 1.5f && abs(dy) > abs(dx) * 1.4f) {
                    trackingVerticalUp = true
                    trackingVerticalDown = false
                    isDragging = false
                    return true
                }
                if (currentIndex in swipeDownEnabledPages && dy > touchSlop * 1.5f && abs(dy) > abs(dx) * 1.4f) {
                    trackingVerticalDown = true
                    trackingVerticalUp = false
                    pullDownTicked = false
                    isDragging = false
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                trackingVerticalUp = false
                trackingVerticalDown = false
                pullDownTicked = false
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (swipeLocked || pages.size <= 1) return false
        if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (trackingVerticalUp) return true
                if (trackingVerticalDown) {
                    val dy = (ev.y - downY).coerceAtLeast(0f)
                    val maxPull = WatchTheme.dp(context, 22f)
                    currentPageView()?.translationY = (dy * 0.25f).coerceAtMost(maxPull)
                    if (dy >= verticalSwipeThreshold && !pullDownTicked) {
                        pullDownTicked = true
                        WatchHaptics.tick(context)
                    }
                    return true
                }
                val rawDx = ev.x - downX
                // Elastic rubber-band resistance at first & last page boundaries
                val atStart = currentIndex == 0 && rawDx > 0f
                val atEnd = currentIndex == pages.lastIndex && rawDx < 0f
                dragOffsetPx = if (atStart || atEnd) rawDx * 0.28f else rawDx
                applyVisualOffset(dragOffsetPx)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (trackingVerticalUp) {
                    val dy = ev.y - downY
                    trackingVerticalUp = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    if (ev.actionMasked == MotionEvent.ACTION_UP && dy < -verticalSwipeThreshold) {
                        onSwipeUp?.invoke(currentIndex)
                    }
                    return true
                }
                if (trackingVerticalDown) {
                    val dy = ev.y - downY
                    trackingVerticalDown = false
                    pullDownTicked = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    currentPageView()?.animate()?.translationY(0f)?.setDuration(180L)?.start()
                    if (ev.actionMasked == MotionEvent.ACTION_UP && dy >= verticalSwipeThreshold) {
                        onSwipeDown?.invoke(currentIndex)
                    }
                    return true
                }
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false

                val w = width.toFloat().coerceAtLeast(1f)
                val targetIndex = when {
                    (dragOffsetPx < -w * 0.24f || vx < -minFlingVelocity * 2.5f) && currentIndex < pages.lastIndex ->
                        currentIndex + 1
                    (dragOffsetPx > w * 0.24f || vx > minFlingVelocity * 2.5f) && currentIndex > 0 ->
                        currentIndex - 1
                    else -> currentIndex
                }
                val endOffset = (currentIndex - targetIndex) * w
                animateTo(endOffset, targetIndex)
                return true
            }
        }
        return true
    }

    private fun animateTo(endOffset: Float, targetIndex: Int) {
        val startOffset = dragOffsetPx
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(startOffset, endOffset).apply {
            duration = 230L
            interpolator = DecelerateInterpolator(2.0f)
            addUpdateListener { anim ->
                dragOffsetPx = anim.animatedValue as Float
                applyVisualOffset(dragOffsetPx)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    val changed = currentIndex != targetIndex
                    currentIndex = targetIndex
                    dragOffsetPx = 0f
                    applyVisualOffset(0f)
                    if (changed) {
                        WatchHaptics.tick(context)
                        onPageChanged?.invoke(currentIndex)
                    }
                }
            })
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) applyVisualOffset(dragOffsetPx)
    }

    private fun applyVisualOffset(offsetPx: Float) {
        val w = width.toFloat()
        if (w <= 0f) {
            pages.forEachIndexed { idx, view ->
                view.visibility = if (idx == currentIndex) View.VISIBLE else View.GONE
                view.translationX = 0f
                view.scaleX = 1f
                view.scaleY = 1f
                view.alpha = 1f
            }
            return
        }
        pages.forEachIndexed { idx, view ->
            val relPos = (idx - currentIndex) + (offsetPx / w)
            if (abs(relPos) >= 0.999f) {
                view.visibility = View.GONE
                view.translationX = 0f
            } else {
                view.visibility = View.VISIBLE
                view.translationX = relPos * w
                val dist = abs(relPos).coerceIn(0f, 1f)
                val scale = 1f - 0.10f * dist
                view.scaleX = scale
                view.scaleY = scale
                view.alpha = 1f - 0.45f * dist
            }
        }
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }
}
