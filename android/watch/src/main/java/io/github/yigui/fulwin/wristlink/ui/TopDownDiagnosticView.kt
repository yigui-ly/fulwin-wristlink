package io.github.yigui.fulwin.wristlink.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import io.github.yigui.fulwin.wristlink.CarBodyColor
import io.github.yigui.fulwin.wristlink.R
import io.github.yigui.fulwin.wristlink.WheelTyre
import java.util.Locale

private fun CarBodyColor.topDrawableRes(): Int = when (this) {
    CarBodyColor.BASALT_GRAY -> R.drawable.a9l_top_basalt_gray
    CarBodyColor.OBSIDIAN_BLACK -> R.drawable.a9l_top_obsidian_black
    CarBodyColor.AURORA_GREEN -> R.drawable.a9l_top_aurora_green
    CarBodyColor.STAR_SILVER -> R.drawable.a9l_top_star_silver
    CarBodyColor.CHERRY_RED -> R.drawable.a9l_top_cherry_red
    CarBodyColor.ROYAL_PURPLE -> R.drawable.a9l_top_royal_purple
}

/**
 * Full-screen orthographic top-down vehicle diagnostic view (opened by tapping the 3/4 car on Home).
 * Displays photorealistic top-down Fulwin A9L + 4-corner TPMS pressures + pulsing Thermal Coral
 * indicators for any open doors, windows, or tailgate.
 */
class TopDownDiagnosticView(context: Context) : FrameLayout(context) {
    private val haloCanvas: DiagnosticOverlayCanvas
    private val topCarImage: ImageView
    private val headerPill: TextView
    private val hintText: TextView

    var onDismiss: (() -> Unit)? = null

    private var currentState = CockpitState()
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        topCarImage = ImageView(context).apply {
            setImageResource(R.drawable.a9l_top_basalt_gray)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        addView(
            topCarImage,
            LayoutParams(WatchTheme.dpInt(context, 76f), WatchTheme.dpInt(context, 162f)).apply {
                gravity = Gravity.CENTER
            },
        )

        haloCanvas = DiagnosticOverlayCanvas(context)
        addView(haloCanvas, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        headerPill = TextView(context).apply {
            textSize = 11f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            val hPad = WatchTheme.dpInt(context, 10f)
            val vPad = WatchTheme.dpInt(context, 4f)
            setPadding(hPad, vPad, hPad, vPad)
        }
        addView(
            headerPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = WatchTheme.dpInt(context, 14f)
            },
        )

        hintText = TextView(context).apply {
            text = "点击或下滑返回"
            textSize = 10f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
        }
        addView(
            hintText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = WatchTheme.dpInt(context, 10f)
            },
        )
    }

    fun show(state: CockpitState) {
        render(state)
        visibility = View.VISIBLE
        alpha = 0f
        scaleX = 0.92f
        scaleY = 0.92f
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .start()
        WatchHaptics.tap(context)
    }

    fun render(state: CockpitState) {
        currentState = state
        topCarImage.setImageResource(state.bodyColor.topDrawableRes())
        haloCanvas.state = state

        val alerts = buildList {
            if (state.driverDoorOpen == true) add("主驾门未关")
            if (state.passengerDoorOpen == true) add("副驾门未关")
            if (state.rearLeftDoorOpen == true) add("左后门未关")
            if (state.rearRightDoorOpen == true) add("右后门未关")
            if (state.trunkOpen == true) add("尾门开启")
            if (state.hoodOpen == true) add("前机盖未关")
            if (state.sunroofOpen == true) add("天窗未关")
            if (state.windowsOpen == true) add("车窗未关")
            if (state.tyres.anyWarning == true) add("胎压异常")
        }
        val allDoorsWindowsKnown = state.driverDoorOpen != null && state.passengerDoorOpen != null &&
            state.rearLeftDoorOpen != null && state.rearRightDoorOpen != null &&
            state.trunkOpen != null && state.windowsOpen != null
        val tyreKnown = state.tyres.anyWarning != null
        if (alerts.isEmpty()) {
            val (label, accent) = when {
                allDoorsWindowsKnown && tyreKnown -> "门窗已关 · 胎压正常" to WatchTheme.SIGNAL_EMERALD
                allDoorsWindowsKnown -> "门窗已关 · 胎压未知" to WatchTheme.SIGNAL_EMERALD
                tyreKnown -> "胎压正常 · 门窗未知" to WatchTheme.TEXT_SECONDARY
                else -> "部分车况未上报" to WatchTheme.TEXT_SECONDARY
            }
            headerPill.text = label
            headerPill.setTextColor(accent)
            val fill = if (accent == WatchTheme.SIGNAL_EMERALD) 0xFF0E2E24.toInt() else WatchTheme.SURFACE_DARK
            headerPill.background = WatchTheme.pillDrawable(
                context,
                fill,
                accent,
                1f,
                16f,
            )
        } else {
            headerPill.text = alerts.take(2).joinToString(" · ")
            headerPill.setTextColor(WatchTheme.TEXT_PRIMARY)
            headerPill.background = WatchTheme.pillDrawable(
                context,
                WatchTheme.DANGER_SURFACE,
                WatchTheme.THERMAL_CORAL,
                1.2f,
                16f,
            )
        }
    }

    fun dismiss() {
        if (visibility != View.VISIBLE) return
        animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .setDuration(160L)
            .withEndAction {
                visibility = View.GONE
                onDismiss?.invoke()
            }
            .start()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dy = event.y - downY
                if (dy > WatchTheme.dp(context, 36f) || kotlin.math.abs(dy) < touchSlop * 2f) {
                    WatchHaptics.tick(context)
                    dismiss()
                }
                return true
            }
        }
        return true
    }

    /**
     * Draws 4-wheel TPMS pressure badges, subtle callout leader lines, and pulsing Thermal Coral
     * overlays on open doors / windows / tailgate right over the top-down Fulwin A9L image.
     */
    private class DiagnosticOverlayCanvas(context: Context) : View(context) {
        var state: CockpitState = CockpitState()
            set(value) {
                field = value
                syncPulse()
                invalidate()
            }

        private var pulseAlpha = 1f
        private var pulseAnimator: ValueAnimator? = null
        private var isAggregatedVisible = true

        private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = WatchTheme.dp(context, 1.1f)
        }
        private val tpmsValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = WatchTheme.sp(context, 12f)
            typeface = WatchTheme.boldTypeface
            fontFeatureSettings = "tnum"
            textAlign = Paint.Align.CENTER
        }
        private val tpmsUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = WatchTheme.sp(context, 8.5f)
            typeface = WatchTheme.regularTypeface
            color = WatchTheme.TEXT_SECONDARY
            textAlign = Paint.Align.CENTER
        }
        private val alertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = WatchTheme.dp(context, 2.8f)
            strokeCap = Paint.Cap.ROUND
        }
        private val leaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = WatchTheme.dp(context, 1f)
            color = WatchTheme.withAlpha(WatchTheme.TEXT_SECONDARY, 0.45f)
        }
        private val rect = RectF()

        private fun syncPulse() {
            if (state.hasOpenAlert && isAggregatedVisible && isAttachedToWindow) {
                if (pulseAnimator == null) {
                    pulseAnimator = ValueAnimator.ofFloat(0.35f, 1f).apply {
                        duration = 800L
                        repeatMode = ValueAnimator.REVERSE
                        repeatCount = ValueAnimator.INFINITE
                        addUpdateListener {
                            pulseAlpha = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
                }
            } else {
                pulseAnimator?.cancel()
                pulseAnimator = null
                pulseAlpha = 1f
            }
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            isAggregatedVisible = isVisible
            syncPulse()
        }

        override fun onDetachedFromWindow() {
            pulseAnimator?.cancel()
            pulseAnimator = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val cx = w / 2f
            val cy = h / 2f

            // 4-Corner TPMS badges (no colliding circle ring)
            val t = state.tyres
            val leftX = cx - WatchTheme.dp(context, 70f)
            val rightX = cx + WatchTheme.dp(context, 70f)
            val frontY = cy - WatchTheme.dp(context, 38f)
            val rearY = cy + WatchTheme.dp(context, 42f)

            drawTpmsBadge(canvas, leftX, frontY, t.fl, isLeft = true, cx = cx)
            drawTpmsBadge(canvas, rightX, frontY, t.fr, isLeft = false, cx = cx)
            drawTpmsBadge(canvas, leftX, rearY, t.rl, isLeft = true, cx = cx)
            drawTpmsBadge(canvas, rightX, rearY, t.rr, isLeft = false, cx = cx)

            // Pulsing Thermal Coral highlights around car doors / windows / trunk / hood / sunroof
            val carHalfW = WatchTheme.dp(context, 32f)
            val carHalfH = WatchTheme.dp(context, 68f)
            alertPaint.color = WatchTheme.withAlpha(WatchTheme.THERMAL_CORAL, pulseAlpha)

            if (state.driverDoorOpen == true) {
                canvas.drawLine(cx - carHalfW, cy - carHalfH * 0.35f, cx - carHalfW - WatchTheme.dp(context, 14f), cy - carHalfH * 0.02f, alertPaint)
            }
            if (state.passengerDoorOpen == true) {
                canvas.drawLine(cx + carHalfW, cy - carHalfH * 0.35f, cx + carHalfW + WatchTheme.dp(context, 14f), cy - carHalfH * 0.02f, alertPaint)
            }
            if (state.rearLeftDoorOpen == true) {
                canvas.drawLine(cx - carHalfW, cy + carHalfH * 0.05f, cx - carHalfW - WatchTheme.dp(context, 14f), cy + carHalfH * 0.38f, alertPaint)
            }
            if (state.rearRightDoorOpen == true) {
                canvas.drawLine(cx + carHalfW, cy + carHalfH * 0.05f, cx + carHalfW + WatchTheme.dp(context, 14f), cy + carHalfH * 0.38f, alertPaint)
            }
            if (state.windowsOpen == true) {
                canvas.drawLine(cx - carHalfW - 2f, cy - carHalfH * 0.25f, cx - carHalfW - 2f, cy + carHalfH * 0.32f, alertPaint)
                canvas.drawLine(cx + carHalfW + 2f, cy - carHalfH * 0.25f, cx + carHalfW + 2f, cy + carHalfH * 0.32f, alertPaint)
            }
            if (state.hoodOpen == true) {
                rect.set(cx - carHalfW * 0.85f, cy - carHalfH - WatchTheme.dp(context, 6f), cx + carHalfW * 0.85f, cy - carHalfH * 0.65f)
                canvas.drawArc(rect, 200f, 140f, false, alertPaint)
            }
            if (state.sunroofOpen == true) {
                rect.set(cx - carHalfW * 0.45f, cy - carHalfH * 0.18f, cx + carHalfW * 0.45f, cy + carHalfH * 0.18f)
                canvas.drawRoundRect(rect, WatchTheme.dp(context, 5f), WatchTheme.dp(context, 5f), alertPaint)
            }
            if (state.trunkOpen == true) {
                rect.set(cx - carHalfW * 0.85f, cy + carHalfH * 0.65f, cx + carHalfW * 0.85f, cy + carHalfH + WatchTheme.dp(context, 6f))
                canvas.drawArc(rect, 20f, 140f, false, alertPaint)
            }
        }

        private fun drawTpmsBadge(
            canvas: Canvas,
            x: Float,
            y: Float,
            wheel: WheelTyre,
            isLeft: Boolean,
            cx: Float,
        ) {
            val bw = WatchTheme.dp(context, 48f)
            val bh = WatchTheme.dp(context, 30f)
            rect.set(x - bw / 2f, y - bh / 2f, x + bw / 2f, y + bh / 2f)

            val alert = wheel.lowPressure == true || wheel.warning == true
            val carEdgeX = if (isLeft) cx - WatchTheme.dp(context, 31f) else cx + WatchTheme.dp(context, 31f)
            val badgeEdgeX = if (isLeft) rect.right else rect.left
            leaderPaint.color = if (alert) WatchTheme.withAlpha(WatchTheme.THERMAL_CORAL, 0.7f) else WatchTheme.withAlpha(WatchTheme.TEXT_SECONDARY, 0.35f)
            canvas.drawLine(badgeEdgeX, y, carEdgeX, y, leaderPaint)

            badgeBgPaint.color = if (alert) WatchTheme.DANGER_SURFACE else WatchTheme.SURFACE_DARK
            badgeStrokePaint.color = if (alert) WatchTheme.THERMAL_CORAL else WatchTheme.BORDER_SUBTLE
            val r = WatchTheme.dp(context, 12f)
            canvas.drawRoundRect(rect, r, r, badgeBgPaint)
            canvas.drawRoundRect(rect, r, r, badgeStrokePaint)

            val valueText = wheel.pressureBar?.let { String.format(Locale.CHINA, "%.1f", it) } ?: "—"
            val unitText = when {
                wheel.lowPressure == true -> "偏低"
                wheel.warning == true -> "异常"
                else -> "bar"
            }
            tpmsValPaint.color = when {
                alert -> WatchTheme.THERMAL_CORAL
                wheel.pressureBar != null -> WatchTheme.TEXT_PRIMARY
                else -> WatchTheme.TEXT_SECONDARY
            }
            canvas.drawText(valueText, x, y + WatchTheme.dp(context, 1f), tpmsValPaint)
            canvas.drawText(unitText, x, y + WatchTheme.dp(context, 11f), tpmsUnitPaint)
        }
    }
}
