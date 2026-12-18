package io.github.yigui.fulwin.wristlink.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Shared top-bezel page dot rail used consistently across all 4 pages.
 */
object BezelHeaderPainter {
    fun drawPageDots(
        canvas: Canvas,
        context: Context,
        cx: Float,
        topY: Float,
        pageCount: Int,
        activeIndex: Int,
        dotPaint: Paint,
    ) {
        val spacing = WatchTheme.dp(context, 7.5f)
        val totalW = (pageCount - 1) * spacing
        for (i in 0 until pageCount) {
            val active = i == activeIndex
            dotPaint.color = if (active) WatchTheme.TEXT_PRIMARY else WatchTheme.withAlpha(WatchTheme.TEXT_SECONDARY, 0.42f)
            val r = WatchTheme.dp(context, if (active) 2.5f else 1.7f)
            canvas.drawCircle(cx - totalW / 2f + i * spacing, topY, r, dotPaint)
        }
    }
}

/**
 * Page 0 Outer Bezel: Dual symmetric EV Cyan (left) & Fuel Amber (right) instrument arcs
 * hugging the true outermost edge of the 466×466px circular screen.
 */
class HomeBezelView(context: Context) : View(context) {
    var evPercent: Int? = null
        set(value) { field = value?.coerceIn(0, 100); invalidate() }
    var fuelPercent: Int? = null
        set(value) { field = value?.coerceIn(0, 100); invalidate() }
    var showFuelArc: Boolean = false
        set(value) { field = value; invalidate() }
    var channelLabel: String = "4G"
        set(value) { field = value; invalidate() }
    var channelColor: Int = WatchTheme.SIGNAL_EMERALD
        set(value) { field = value; invalidate() }
    var timeText: String = "未同步"
        set(value) { field = value; invalidate() }
    var isStale: Boolean = false
        set(value) { field = value; invalidate() }
    var onTopHeaderTap: (() -> Unit)? = null

    private val strokePx = WatchTheme.dp(context, 4.5f)
    private val insetPx = WatchTheme.dp(context, 3.2f)
    private val arcRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = WatchTheme.sp(context, 9.5f)
        typeface = WatchTheme.boldTypeface
        fontFeatureSettings = "tnum"
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = WatchTheme.sp(context, 10.5f)
        typeface = WatchTheme.mediumTypeface
        color = WatchTheme.TEXT_PRIMARY
        fontFeatureSettings = "tnum"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f - insetPx
        arcRect.set(cx - r, cy - r, cx + r, cy + r)

        // Left EV Cyan Arc: 132° -> 228° (96° sweep upward)
        trackPaint.color = WatchTheme.TRACK_EV
        canvas.drawArc(arcRect, 132f, 96f, false, trackPaint)
        val evVal = evPercent
        if (evVal != null) {
            val evSweep = 96f * (evVal / 100f)
            fillPaint.color = WatchTheme.ELECTRIC_CYAN
            canvas.drawArc(arcRect, 132f, evSweep, false, fillPaint)
            drawArcTip(canvas, cx, cy, r, 132f + evSweep, WatchTheme.ELECTRIC_CYAN)
        }

        // Right Fuel Amber Arc: 48° -> -48° (96° sweep upward, shown for dual-energy PHEV)
        val fuelVal = fuelPercent
        if (showFuelArc || fuelVal != null) {
            trackPaint.color = WatchTheme.TRACK_FUEL
            canvas.drawArc(arcRect, 48f, -96f, false, trackPaint)
            if (fuelVal != null) {
                val fuelSweep = -96f * (fuelVal / 100f)
                fillPaint.color = WatchTheme.AMBER_GOLD
                canvas.drawArc(arcRect, 48f, fuelSweep, false, fillPaint)
                drawArcTip(canvas, cx, cy, r, 48f + fuelSweep, WatchTheme.AMBER_GOLD)
            }
        }

        // Crisp EV / OIL labels vertically centered along the horizontal midline
        val leftX = cx - r + WatchTheme.dp(context, 8f)
        badgePaint.textAlign = Paint.Align.LEFT
        badgePaint.color = WatchTheme.ELECTRIC_CYAN
        canvas.drawText("EV", leftX, cy - WatchTheme.dp(context, 2f), badgePaint)
        badgePaint.color = if (evVal != null) WatchTheme.TEXT_PRIMARY else WatchTheme.TEXT_SECONDARY
        canvas.drawText(evVal?.let { "$it%" } ?: "—", leftX, cy + WatchTheme.dp(context, 10f), badgePaint)

        if (showFuelArc || fuelVal != null) {
            val rightX = cx + r - WatchTheme.dp(context, 8f)
            badgePaint.textAlign = Paint.Align.RIGHT
            badgePaint.color = WatchTheme.AMBER_GOLD
            canvas.drawText("OIL", rightX, cy - WatchTheme.dp(context, 2f), badgePaint)
            badgePaint.color = if (fuelVal != null) WatchTheme.TEXT_PRIMARY else WatchTheme.TEXT_SECONDARY
            canvas.drawText(fuelVal?.let { "$it%" } ?: "—", rightX, cy + WatchTheme.dp(context, 10f), badgePaint)
        }

        // Top unified page dots + live channel/report time (Page index 1 = Home)
        BezelHeaderPainter.drawPageDots(canvas, context, cx, WatchTheme.dp(context, 9f), 4, 1, dotPaint)
        val headerY = WatchTheme.dp(context, 24f)
        val text = "$channelLabel · $timeText"
        headerPaint.color = if (isStale) WatchTheme.STALE_AMBER else WatchTheme.TEXT_PRIMARY
        val textW = headerPaint.measureText(text)
        val dotR = WatchTheme.dp(context, 2.6f)
        val gap = WatchTheme.dp(context, 4.5f)
        val startX = cx - (dotR * 2f + gap + textW) / 2f
        dotPaint.color = if (isStale) WatchTheme.STALE_AMBER else channelColor
        canvas.drawCircle(startX + dotR, headerY - WatchTheme.dp(context, 3f), dotR, dotPaint)
        canvas.drawText(text, startX + dotR * 2f + gap, headerY, headerPaint)
    }

    private fun drawArcTip(canvas: Canvas, cx: Float, cy: Float, r: Float, deg: Float, color: Int) {
        val rad = deg * PI / 180.0
        val x = cx + (cos(rad) * r).toFloat()
        val y = cy + (sin(rad) * r).toFloat()
        dotPaint.color = WatchTheme.withAlpha(color, 0.35f)
        canvas.drawCircle(x, y, WatchTheme.dp(context, 4.8f), dotPaint)
        dotPaint.color = WatchTheme.TEXT_PRIMARY
        canvas.drawCircle(x, y, WatchTheme.dp(context, 2f), dotPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP && event.y <= WatchTheme.dp(context, 36f)) {
            WatchHaptics.tap(context)
            onTopHeaderTap?.invoke()
            return true
        }
        return false
    }
}

/**
 * Page 1 Outer Bezel: Precision 210° climate dial hugging the outermost edge of the circular screen.
 */
class ClimateBezelView(context: Context) : View(context) {
    var temperatureC: Float = 24.0f
        set(value) { field = value.coerceIn(16.0f, 32.0f); invalidate() }
    var acActive: Boolean = false
        set(value) { field = value; invalidate() }
    var tempAdjustable: Boolean = true
        set(value) { field = value; invalidate() }

    private val strokePx = WatchTheme.dp(context, 4.8f)
    private val insetPx = WatchTheme.dp(context, 3.4f)
    private val arcRect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = WatchTheme.SURFACE_ELEVATED
    }
    private val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 1f)
        strokeCap = Paint.Cap.ROUND
        color = WatchTheme.withAlpha(WatchTheme.TEXT_SECONDARY, 0.35f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f - insetPx
        arcRect.set(cx - r, cy - r, cx + r, cy + r)

        val startAngle = 165f
        val totalSweep = 210f
        canvas.drawArc(arcRect, startAngle, totalSweep, false, trackPaint)

        // Subtle radial ticks inside outermost arc
        val innerR = r - WatchTheme.dp(context, 6f)
        val tickLen = WatchTheme.dp(context, 3f)
        for (i in 0..16) {
            val deg = startAngle + (totalSweep * i / 16f)
            val rad = deg * PI / 180.0
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            canvas.drawLine(
                cx + c * innerR, cy + s * innerR,
                cx + c * (innerR - tickLen), cy + s * (innerR - tickLen),
                tickPaint,
            )
        }

        val frac = ((temperatureC - 16f) / 16f).coerceIn(0f, 1f)
        gradPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(WatchTheme.THERMAL_CORAL, WatchTheme.ELECTRIC_CYAN, WatchTheme.ELECTRIC_CYAN, WatchTheme.AMBER_GOLD, WatchTheme.THERMAL_CORAL),
            floatArrayOf(0f, 0.44f, 0.66f, 0.84f, 1f),
        )
        gradPaint.alpha = when {
            !tempAdjustable -> 95
            acActive -> 255
            else -> 165
        }
        canvas.drawArc(arcRect, startAngle, totalSweep * frac, false, gradPaint)

        val thumbDeg = startAngle + totalSweep * frac
        val rad = thumbDeg * PI / 180.0
        val tx = cx + (cos(rad) * r).toFloat()
        val ty = cy + (sin(rad) * r).toFloat()
        val accent = when {
            temperatureC <= 22.0f -> WatchTheme.ELECTRIC_CYAN
            temperatureC >= 26.0f -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.AMBER_GOLD
        }
        dotPaint.color = WatchTheme.withAlpha(accent, 0.45f)
        canvas.drawCircle(tx, ty, WatchTheme.dp(context, 6.5f), dotPaint)
        dotPaint.color = WatchTheme.TEXT_PRIMARY
        canvas.drawCircle(tx, ty, WatchTheme.dp(context, 3.2f), dotPaint)

        BezelHeaderPainter.drawPageDots(canvas, context, cx, WatchTheme.dp(context, 16f), 4, 2, dotPaint)
    }
}

/**
 * Clean top-pinned page dots over a subtle black fade scrim for scrollable pages (Charging & Settings).
 * No decorative inner circle ring so cards never collide with or clip a ring.
 */
class TopPageDotsOverlay(context: Context, private val pageIndex: Int) : View(context) {
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        scrimPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(WatchTheme.PURE_BLACK, WatchTheme.withAlpha(WatchTheme.PURE_BLACK, 0.85f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
        BezelHeaderPainter.drawPageDots(canvas, context, w / 2f, WatchTheme.dp(context, 10f), 4, pageIndex, dotPaint)
    }
}
