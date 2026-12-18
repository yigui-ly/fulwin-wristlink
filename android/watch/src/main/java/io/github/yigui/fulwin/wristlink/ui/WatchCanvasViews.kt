package io.github.yigui.fulwin.wristlink.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Vector icon kinds rendered directly on Canvas for razor-sharp 320dpi watch rendering.
 */
enum class WatchIcon {
    LOCK, UNLOCK, CLIMATE, TRUNK, FIND_CAR,
    WINDOW_CLOSE, WINDOW_VENT, SUNROOF, MIRROR, SPOILER,
    SEAT_VENT, SEAT_HEAT, STEERING_WHEEL, SENTRY,
    CHARGE, REFRESH, CHECK, CLOSE, SETTINGS, CAR
}

/**
 * Draws crisp minimalist stroke icons centered in (cx, cy) with given radius.
 */
object WatchIconPainter {
    fun draw(canvas: Canvas, icon: WatchIcon, cx: Float, cy: Float, r: Float, color: Int, strokeWidth: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        when (icon) {
            WatchIcon.LOCK -> {
                val body = RectF(cx - r * 0.62f, cy - r * 0.08f, cx + r * 0.62f, cy + r * 0.78f)
                canvas.drawRoundRect(body, r * 0.18f, r * 0.18f, p)
                val shackle = RectF(cx - r * 0.36f, cy - r * 0.75f, cx + r * 0.36f, cy + r * 0.08f)
                canvas.drawArc(shackle, 180f, 180f, false, p)
                canvas.drawLine(cx - r * 0.36f, cy - r * 0.34f, cx - r * 0.36f, cy - r * 0.08f, p)
                canvas.drawLine(cx + r * 0.36f, cy - r * 0.34f, cx + r * 0.36f, cy - r * 0.08f, p)
                canvas.drawCircle(cx, cy + r * 0.34f, r * 0.11f, fill)
            }
            WatchIcon.UNLOCK -> {
                val body = RectF(cx - r * 0.62f, cy - r * 0.08f, cx + r * 0.62f, cy + r * 0.78f)
                canvas.drawRoundRect(body, r * 0.18f, r * 0.18f, p)
                val shackle = RectF(cx - r * 0.36f, cy - r * 0.80f, cx + r * 0.36f, cy + r * 0.02f)
                canvas.drawArc(shackle, 190f, 145f, false, p)
                canvas.drawLine(cx - r * 0.36f, cy - r * 0.39f, cx - r * 0.36f, cy - r * 0.08f, p)
                canvas.drawCircle(cx, cy + r * 0.34f, r * 0.11f, fill)
            }
            WatchIcon.CLIMATE -> {
                // Snowflake / fan blades
                for (i in 0 until 3) {
                    val ang = i * 60.0 * PI / 180.0
                    val dx = (cos(ang) * r * 0.82f).toFloat()
                    val dy = (sin(ang) * r * 0.82f).toFloat()
                    canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, p)
                }
                canvas.drawCircle(cx, cy, r * 0.22f, fill)
            }
            WatchIcon.TRUNK -> {
                // Car rear silhouette with open tailgate lid
                val path = Path().apply {
                    moveTo(cx - r * 0.85f, cy + r * 0.35f)
                    lineTo(cx - r * 0.85f, cy - r * 0.05f)
                    lineTo(cx - r * 0.35f, cy - r * 0.45f)
                    lineTo(cx + r * 0.15f, cy - r * 0.45f)
                    moveTo(cx + r * 0.15f, cy - r * 0.45f)
                    lineTo(cx + r * 0.72f, cy - r * 0.72f) // Raised tailgate
                    moveTo(cx - r * 0.85f, cy + r * 0.35f)
                    lineTo(cx + r * 0.82f, cy + r * 0.35f)
                    lineTo(cx + r * 0.82f, cy + r * 0.02f)
                }
                canvas.drawPath(path, p)
                canvas.drawCircle(cx - r * 0.48f, cy + r * 0.48f, r * 0.18f, p)
                canvas.drawCircle(cx + r * 0.45f, cy + r * 0.48f, r * 0.18f, p)
            }
            WatchIcon.FIND_CAR -> {
                // Sound waves / horn beacon
                canvas.drawCircle(cx, cy, r * 0.22f, fill)
                val r1 = RectF(cx - r * 0.52f, cy - r * 0.52f, cx + r * 0.52f, cy + r * 0.52f)
                val r2 = RectF(cx - r * 0.85f, cy - r * 0.85f, cx + r * 0.85f, cy + r * 0.85f)
                canvas.drawArc(r1, -45f, 90f, false, p)
                canvas.drawArc(r1, 135f, 90f, false, p)
                canvas.drawArc(r2, -40f, 80f, false, p)
                canvas.drawArc(r2, 140f, 80f, false, p)
            }
            WatchIcon.WINDOW_CLOSE -> {
                val frame = Path().apply {
                    moveTo(cx - r * 0.7f, cy + r * 0.65f)
                    lineTo(cx - r * 0.7f, cy - r * 0.1f)
                    lineTo(cx - r * 0.15f, cy - r * 0.65f)
                    lineTo(cx + r * 0.7f, cy - r * 0.65f)
                    lineTo(cx + r * 0.7f, cy + r * 0.65f)
                    close()
                }
                canvas.drawPath(frame, p)
                // Up arrow
                canvas.drawLine(cx, cy + r * 0.32f, cx, cy - r * 0.25f, p)
                canvas.drawLine(cx - r * 0.22f, cy - r * 0.04f, cx, cy - r * 0.26f, p)
                canvas.drawLine(cx + r * 0.22f, cy - r * 0.04f, cx, cy - r * 0.26f, p)
            }
            WatchIcon.WINDOW_VENT -> {
                val frame = Path().apply {
                    moveTo(cx - r * 0.7f, cy + r * 0.65f)
                    lineTo(cx - r * 0.7f, cy - r * 0.1f)
                    lineTo(cx - r * 0.15f, cy - r * 0.65f)
                    lineTo(cx + r * 0.7f, cy - r * 0.65f)
                    lineTo(cx + r * 0.7f, cy + r * 0.65f)
                    close()
                }
                canvas.drawPath(frame, p)
                // Down arrow for slight vent gap
                canvas.drawLine(cx, cy - r * 0.25f, cx, cy + r * 0.32f, p)
                canvas.drawLine(cx - r * 0.22f, cy + r * 0.10f, cx, cy + r * 0.32f, p)
                canvas.drawLine(cx + r * 0.22f, cy + r * 0.10f, cx, cy + r * 0.32f, p)
            }
            WatchIcon.SUNROOF -> {
                val roof = RectF(cx - r * 0.75f, cy - r * 0.42f, cx + r * 0.75f, cy + r * 0.42f)
                canvas.drawRoundRect(roof, r * 0.2f, r * 0.2f, p)
                canvas.drawLine(cx - r * 0.35f, cy, cx + r * 0.35f, cy, p)
                canvas.drawLine(cx + r * 0.12f, cy - r * 0.2f, cx + r * 0.35f, cy, p)
                canvas.drawLine(cx + r * 0.12f, cy + r * 0.2f, cx + r * 0.35f, cy, p)
            }
            WatchIcon.MIRROR -> {
                val m = RectF(cx - r * 0.65f, cy - r * 0.45f, cx + r * 0.65f, cy + r * 0.35f)
                canvas.drawRoundRect(m, r * 0.3f, r * 0.3f, p)
                canvas.drawLine(cx - r * 0.25f, cy + r * 0.35f, cx - r * 0.45f, cy + r * 0.72f, p)
            }
            WatchIcon.SPOILER -> {
                canvas.drawLine(cx - r * 0.78f, cy - r * 0.15f, cx + r * 0.78f, cy - r * 0.32f, p)
                canvas.drawLine(cx - r * 0.35f, cy - r * 0.20f, cx - r * 0.45f, cy + r * 0.45f, p)
                canvas.drawLine(cx + r * 0.35f, cy - r * 0.26f, cx + r * 0.45f, cy + r * 0.45f, p)
            }
            WatchIcon.SEAT_VENT -> {
                // Seat outline + cool wave
                val seat = Path().apply {
                    moveTo(cx - r * 0.45f, cy - r * 0.65f)
                    lineTo(cx - r * 0.25f, cy + r * 0.28f)
                    lineTo(cx + r * 0.55f, cy + r * 0.28f)
                }
                canvas.drawPath(seat, p)
                canvas.drawLine(cx + r * 0.05f, cy - r * 0.35f, cx + r * 0.55f, cy - r * 0.35f, p)
                canvas.drawLine(cx + r * 0.15f, cy - r * 0.05f, cx + r * 0.65f, cy - r * 0.05f, p)
            }
            WatchIcon.SEAT_HEAT -> {
                val seat = Path().apply {
                    moveTo(cx - r * 0.45f, cy - r * 0.65f)
                    lineTo(cx - r * 0.25f, cy + r * 0.28f)
                    lineTo(cx + r * 0.55f, cy + r * 0.28f)
                }
                canvas.drawPath(seat, p)
                for (dx in listOf(0.05f, 0.38f)) {
                    val x = cx + r * dx
                    canvas.drawLine(x, cy - r * 0.02f, x + r * 0.1f, cy - r * 0.45f, p)
                }
            }
            WatchIcon.STEERING_WHEEL -> {
                canvas.drawCircle(cx, cy, r * 0.72f, p)
                canvas.drawCircle(cx, cy, r * 0.18f, fill)
                canvas.drawLine(cx - r * 0.68f, cy - r * 0.05f, cx + r * 0.68f, cy - r * 0.05f, p)
                canvas.drawLine(cx, cy + r * 0.12f, cx, cy + r * 0.70f, p)
            }
            WatchIcon.SENTRY -> {
                val eye = Path().apply {
                    moveTo(cx - r * 0.80f, cy)
                    quadTo(cx, cy - r * 0.68f, cx + r * 0.80f, cy)
                    quadTo(cx, cy + r * 0.68f, cx - r * 0.80f, cy)
                    close()
                }
                canvas.drawPath(eye, p)
                canvas.drawCircle(cx, cy, r * 0.24f, fill)
            }
            WatchIcon.CHARGE -> {
                val bolt = Path().apply {
                    moveTo(cx + r * 0.12f, cy - r * 0.80f)
                    lineTo(cx - r * 0.45f, cy + r * 0.08f)
                    lineTo(cx + r * 0.05f, cy + r * 0.08f)
                    lineTo(cx - r * 0.15f, cy + r * 0.80f)
                    lineTo(cx + r * 0.45f, cy - r * 0.08f)
                    lineTo(cx - r * 0.05f, cy - r * 0.08f)
                    close()
                }
                canvas.drawPath(bolt, fill)
            }
            WatchIcon.REFRESH -> {
                val rect = RectF(cx - r * 0.65f, cy - r * 0.65f, cx + r * 0.65f, cy + r * 0.65f)
                canvas.drawArc(rect, -60f, 290f, false, p)
                canvas.drawLine(cx + r * 0.35f, cy - r * 0.62f, cx + r * 0.68f, cy - r * 0.30f, p)
                canvas.drawLine(cx + r * 0.68f, cy - r * 0.68f, cx + r * 0.68f, cy - r * 0.30f, p)
            }
            WatchIcon.CHECK -> {
                canvas.drawLine(cx - r * 0.55f, cy + r * 0.05f, cx - r * 0.12f, cy + r * 0.48f, p)
                canvas.drawLine(cx - r * 0.12f, cy + r * 0.48f, cx + r * 0.62f, cy - r * 0.42f, p)
            }
            WatchIcon.CLOSE -> {
                val d = r * 0.52f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, p)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, p)
            }
            WatchIcon.SETTINGS -> {
                canvas.drawCircle(cx, cy, r * 0.35f, p)
                for (i in 0 until 6) {
                    val ang = i * 60.0 * PI / 180.0
                    canvas.drawLine(
                        cx + (cos(ang) * r * 0.52f).toFloat(),
                        cy + (sin(ang) * r * 0.52f).toFloat(),
                        cx + (cos(ang) * r * 0.78f).toFloat(),
                        cy + (sin(ang) * r * 0.78f).toFloat(),
                        p,
                    )
                }
            }
            WatchIcon.CAR -> {
                val body = RectF(cx - r * 0.45f, cy - r * 0.78f, cx + r * 0.45f, cy + r * 0.78f)
                canvas.drawRoundRect(body, r * 0.32f, r * 0.32f, p)
                canvas.drawLine(cx - r * 0.30f, cy - r * 0.25f, cx + r * 0.30f, cy - r * 0.25f, p)
                canvas.drawLine(cx - r * 0.28f, cy + r * 0.32f, cx + r * 0.28f, cy + r * 0.32f, p)
            }
        }
    }
}

/**
 * Outer circular bezel HUD for the Home Dashboard:
 * - Left EV Cyan arc (110° sweep around 9 o'clock) with curved/aligned EV % label
 * - Right Fuel Amber arc (110° sweep around 3 o'clock) when dual-energy telemetry is present
 * - Top status bar (channel dot + channel text + time) with tap-to-refresh
 * - Bottom page indicator dots
 */
class DualEnergyGaugeView(context: Context) : View(context) {
    var evPercent: Double? = null
        set(value) { field = value; invalidate() }
    var fuelPercent: Double? = null
        set(value) { field = value; invalidate() }
    var hasDualEnergy: Boolean = false
        set(value) { field = value; invalidate() }
    var channelText: String = "4G"
        set(value) { field = value; invalidate() }
    var channelColor: Int = WatchTheme.SIGNAL_EMERALD
        set(value) { field = value; invalidate() }
    var timeText: String = "--:--"
        set(value) { field = value; invalidate() }
    var isStale: Boolean = false
        set(value) { field = value; invalidate() }
    var staleText: String? = null
        set(value) { field = value; invalidate() }
    var pageCount: Int = 1
        set(value) { field = value; invalidate() }
    var activePageIndex: Int = 0
        set(value) { field = value; invalidate() }
    var onHeaderClick: (() -> Unit)? = null

    private val strokePx = WatchTheme.dp(context, 6f)
    private val insetPx = WatchTheme.dp(context, 7f)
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
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = WatchTheme.sp(context, 10.5f)
        typeface = WatchTheme.mediumTypeface
        textAlign = Paint.Align.CENTER
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = WatchTheme.sp(context, 11.5f)
        typeface = WatchTheme.mediumTypeface
        color = WatchTheme.TEXT_PRIMARY
        fontFeatureSettings = "tnum"
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val radius = size / 2f - insetPx
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // Left EV arc: bottom-left (125°) clockwise up to top-left (235°), total 110°
        trackPaint.color = WatchTheme.TRACK_EV
        canvas.drawArc(arcRect, 125f, 110f, false, trackPaint)
        val evFrac = ((evPercent ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
        if (evPercent != null && evFrac > 0f) {
            fillPaint.color = WatchTheme.ELECTRIC_CYAN
            canvas.drawArc(arcRect, 125f, 110f * evFrac, false, fillPaint)
        }

        // Left EV label inside bezel near 9 o'clock
        labelPaint.color = WatchTheme.ELECTRIC_CYAN
        labelPaint.textAlign = Paint.Align.LEFT
        val leftX = cx - radius + WatchTheme.dp(context, 11f)
        canvas.drawText("EV", leftX, cy - WatchTheme.dp(context, 4f), labelPaint)
        labelPaint.color = WatchTheme.TEXT_PRIMARY
        val evLabel = evPercent?.let { "${it.roundToInt()}%" } ?: "—"
        canvas.drawText(evLabel, leftX, cy + WatchTheme.dp(context, 9f), labelPaint)

        // Right Fuel arc: only rendered when vehicle reports dual-energy / fuel telemetry
        if (hasDualEnergy) {
            trackPaint.color = WatchTheme.TRACK_FUEL
            canvas.drawArc(arcRect, 55f, -110f, false, trackPaint)
            val fuelFrac = ((fuelPercent ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
            if (fuelPercent != null && fuelFrac > 0f) {
                fillPaint.color = WatchTheme.AMBER_GOLD
                canvas.drawArc(arcRect, 55f, -110f * fuelFrac, false, fillPaint)
            }
            labelPaint.color = WatchTheme.AMBER_GOLD
            labelPaint.textAlign = Paint.Align.RIGHT
            val rightX = cx + radius - WatchTheme.dp(context, 11f)
            canvas.drawText("OIL", rightX, cy - WatchTheme.dp(context, 4f), labelPaint)
            labelPaint.color = WatchTheme.TEXT_PRIMARY
            val fuelLabel = fuelPercent?.let { "${it.roundToInt()}%" } ?: "—"
            canvas.drawText(fuelLabel, rightX, cy + WatchTheme.dp(context, 9f), labelPaint)
        }

        // Top curved header: [dot] CHANNEL  TIME
        val headerY = cy - radius + WatchTheme.dp(context, 17f)
        val displayStr = if (isStale && !staleText.isNullOrBlank()) {
            "$channelText · $staleText"
        } else {
            "$channelText  $timeText"
        }
        headerPaint.color = if (isStale) WatchTheme.STALE_AMBER else WatchTheme.TEXT_PRIMARY
        val textW = headerPaint.measureText(displayStr)
        val dotR = WatchTheme.dp(context, 3f)
        val gap = WatchTheme.dp(context, 5f)
        val totalW = dotR * 2f + gap + textW
        val startX = cx - totalW / 2f
        dotPaint.color = if (isStale) WatchTheme.STALE_AMBER else channelColor
        canvas.drawCircle(startX + dotR, headerY - WatchTheme.dp(context, 3.5f), dotR, dotPaint)
        canvas.drawText(displayStr, startX + dotR * 2f + gap, headerY, headerPaint)

        // Bottom page dots
        if (pageCount > 1) {
            val dotRadius = WatchTheme.dp(context, 2.3f)
            val dotSpacing = WatchTheme.dp(context, 8f)
            val dotsW = (pageCount - 1) * dotSpacing
            val dotY = cy + radius - WatchTheme.dp(context, 4f)
            for (i in 0 until pageCount) {
                dotPaint.color = if (i == activePageIndex) WatchTheme.TEXT_PRIMARY else WatchTheme.BORDER_SUBTLE
                canvas.drawCircle(cx - dotsW / 2f + i * dotSpacing, dotY, dotRadius, dotPaint)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            // Top 46dp area triggers quick refresh
            if (event.y <= WatchTheme.dp(context, 46f) && onHeaderClick != null) {
                WatchHaptics.tap(context)
                onHeaderClick?.invoke()
                return true
            }
        }
        return false
    }
}

/**
 * Minimalist top-down Fulwin A9L vector silhouette with dynamic official body color
 * and Thermal Coral pulsing highlight on any open door, window, trunk, or sunroof.
 */
class CarSilhouetteView(context: Context) : View(context) {
    var bodyHex: Int = 0xFF1F242B.toInt()
        set(value) { field = value; invalidate() }
    var highlightHex: Int = 0xFF47505C.toInt()
        set(value) { field = value; invalidate() }

    var driverDoorOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var passengerDoorOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var rearLeftDoorOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var rearRightDoorOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var trunkOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var sunroofOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var anyWindowOpen: Boolean = false
        set(value) { field = value; syncPulse() }
    var acRunning: Boolean = false
        set(value) { field = value; invalidate() }
    var locked: Boolean? = null
        set(value) { field = value; invalidate() }

    private var pulseAlpha = 1f
    private var pulseAnimator: ValueAnimator? = null

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 1.5f)
    }
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF0A0D12.toInt()
    }
    private val alertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 2.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val lightBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 2f)
        strokeCap = Paint.Cap.ROUND
    }

    private var isAggregatedVisible = true

    private fun hasAlert(): Boolean =
        driverDoorOpen || passengerDoorOpen || rearLeftDoorOpen || rearRightDoorOpen ||
            trunkOpen || sunroofOpen || anyWindowOpen

    private fun syncPulse() {
        if (hasAlert() && isAggregatedVisible && isAttachedToWindow) {
            if (pulseAnimator == null) {
                pulseAnimator = ValueAnimator.ofFloat(0.35f, 1f).apply {
                    duration = 850L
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
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        isAggregatedVisible = isVisible
        syncPulse()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncPulse()
    }

    override fun onDetachedFromWindow() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = height.toFloat()
        val w = width.toFloat()
        if (h <= 0f || w <= 0f) return

        val carH = h * 0.90f
        val carW = min(w * 0.78f, carH * 0.48f)
        val cx = w / 2f
        val top = (h - carH) / 2f
        val left = cx - carW / 2f
        val right = cx + carW / 2f
        val bottom = top + carH

        // Fulwin A9L sleek fastback sedan body outline
        val bodyRect = RectF(left, top, right, bottom)
        bodyPaint.shader = LinearGradient(
            left, top, right, bottom,
            intArrayOf(highlightHex, bodyHex, Color.rgb(16, 18, 22)),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        val corner = carW * 0.36f
        canvas.drawRoundRect(bodyRect, corner, corner * 1.15f, bodyPaint)

        // Subtle side mirrors
        val mirrorY = top + carH * 0.28f
        val mirrorW = carW * 0.14f
        val mirrorH = carH * 0.055f
        val mirrorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = highlightHex }
        canvas.drawRoundRect(RectF(left - mirrorW * 0.8f, mirrorY, left + mirrorW * 0.2f, mirrorY + mirrorH), 4f, 4f, mirrorPaint)
        canvas.drawRoundRect(RectF(right - mirrorW * 0.2f, mirrorY, right + mirrorW * 0.8f, mirrorY + mirrorH), 4f, 4f, mirrorPaint)

        // Cabin windshield + panoramic glass roof
        val cabinRect = RectF(
            left + carW * 0.14f,
            top + carH * 0.24f,
            right - carW * 0.14f,
            bottom - carH * 0.20f,
        )
        canvas.drawRoundRect(cabinRect, carW * 0.20f, carW * 0.20f, glassPaint)

        // AC active cabin shimmer
        if (acRunning) {
            val acGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = WatchTheme.withAlpha(WatchTheme.ELECTRIC_CYAN, 0.28f)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(cabinRect, carW * 0.20f, carW * 0.20f, acGlow)
        }

        // Crisp body outline
        strokePaint.color = when {
            hasAlert() -> WatchTheme.withAlpha(WatchTheme.THERMAL_CORAL, 0.75f)
            locked == true -> WatchTheme.withAlpha(WatchTheme.SIGNAL_EMERALD, 0.55f)
            else -> highlightHex
        }
        canvas.drawRoundRect(bodyRect, corner, corner * 1.15f, strokePaint)

        // Front DRL lightbar (Fulwin signature)
        lightBarPaint.color = WatchTheme.withAlpha(WatchTheme.TEXT_PRIMARY, 0.75f)
        canvas.drawLine(left + carW * 0.22f, top + carH * 0.045f, right - carW * 0.22f, top + carH * 0.045f, lightBarPaint)

        // Rear full-width taillight
        lightBarPaint.color = WatchTheme.withAlpha(WatchTheme.THERMAL_CORAL, 0.85f)
        canvas.drawLine(left + carW * 0.20f, bottom - carH * 0.045f, right - carW * 0.20f, bottom - carH * 0.045f, lightBarPaint)

        // Pulsing Thermal Coral overlays for open doors / windows / trunk / sunroof
        alertPaint.color = WatchTheme.withAlpha(WatchTheme.THERMAL_CORAL, pulseAlpha)
        if (driverDoorOpen || anyWindowOpen) {
            canvas.drawLine(left - 2f, top + carH * 0.28f, left - 2f, top + carH * 0.52f, alertPaint)
        }
        if (passengerDoorOpen || anyWindowOpen) {
            canvas.drawLine(right + 2f, top + carH * 0.28f, right + 2f, top + carH * 0.52f, alertPaint)
        }
        if (rearLeftDoorOpen || anyWindowOpen) {
            canvas.drawLine(left - 2f, top + carH * 0.55f, left - 2f, top + carH * 0.78f, alertPaint)
        }
        if (rearRightDoorOpen || anyWindowOpen) {
            canvas.drawLine(right + 2f, top + carH * 0.55f, right + 2f, top + carH * 0.78f, alertPaint)
        }
        if (trunkOpen) {
            canvas.drawArc(
                RectF(left + carW * 0.12f, bottom - carH * 0.16f, right - carW * 0.12f, bottom + 2f),
                20f, 140f, false, alertPaint,
            )
        }
        if (sunroofOpen) {
            val roofAlert = RectF(
                left + carW * 0.22f,
                top + carH * 0.34f,
                right - carW * 0.22f,
                top + carH * 0.62f,
            )
            canvas.drawRoundRect(roofAlert, 6f, 6f, alertPaint)
        }
    }
}

/**
 * Outer upper-semicircle temperature arc (16.0°C – 32.0°C) coupled to rotary crown input.
 */
class RotaryTempArcView(context: Context) : View(context) {
    var temperatureC: Float = 24.0f
        set(value) {
            field = value.coerceIn(16.0f, 32.0f)
            invalidate()
        }
    var acActive: Boolean = false
        set(value) { field = value; invalidate() }

    private val strokePx = WatchTheme.dp(context, 7f)
    private val insetPx = WatchTheme.dp(context, 9f)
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
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = WatchTheme.TEXT_PRIMARY
    }
    private val thumbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f - insetPx
        arcRect.set(cx - r, cy - r, cx + r, cy + r)

        // Sweep from 165° (left-lower) clockwise over top (270°) to 375° (15°, right-lower) -> 210° total
        val startAngle = 165f
        val totalSweep = 210f
        canvas.drawArc(arcRect, startAngle, totalSweep, false, trackPaint)

        val frac = ((temperatureC - 16f) / 16f).coerceIn(0f, 1f)
        gradPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(WatchTheme.THERMAL_CORAL, WatchTheme.ELECTRIC_CYAN, WatchTheme.ELECTRIC_CYAN, WatchTheme.AMBER_GOLD, WatchTheme.THERMAL_CORAL),
            floatArrayOf(0f, 0.45f, 0.65f, 0.85f, 1f),
        )
        gradPaint.alpha = if (acActive) 255 else 170
        canvas.drawArc(arcRect, startAngle, totalSweep * frac, false, gradPaint)

        // Glowing thumb at current temperature angle
        val angleDeg = startAngle + totalSweep * frac
        val rad = angleDeg * PI / 180.0
        val tx = cx + (cos(rad) * r).toFloat()
        val ty = cy + (sin(rad) * r).toFloat()
        val accent = if (temperatureC <= 22f) WatchTheme.ELECTRIC_CYAN else if (temperatureC >= 26f) WatchTheme.THERMAL_CORAL else WatchTheme.AMBER_GOLD
        thumbHaloPaint.color = WatchTheme.withAlpha(accent, 0.45f)
        canvas.drawCircle(tx, ty, WatchTheme.dp(context, 7.5f), thumbHaloPaint)
        canvas.drawCircle(tx, ty, WatchTheme.dp(context, 4.2f), thumbPaint)
    }
}

/**
 * OLED circular or pill action button supporting:
 * - L1 (riskLevel=1): Single tap + optional 2dp spinning loader ring
 * - L2 (riskLevel=2): 0.8s press-and-hold clockwise charge ring + escalating haptics (zero side-effect on early release)
 * - L3 (riskLevel=3): Single tap delegating to full-screen circular confirmation modal
 */
class HoldActionButton @JvmOverloads constructor(
    context: Context,
    private val isPill: Boolean = false,
) : View(context) {
    var icon: WatchIcon? = null
        set(value) { field = value; invalidate() }
    var label: String = ""
        set(value) { field = value; invalidate() }
    var subLabel: String = ""
        set(value) { field = value; invalidate() }
    var accentColor: Int = WatchTheme.ELECTRIC_CYAN
        set(value) { field = value; invalidate() }
    var isActiveState: Boolean = false
        set(value) { field = value; invalidate() }
    var riskLevel: Int = 1
    var isLoading: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startSpinner() else stopSpinner()
            invalidate()
        }
    var staleDimmed: Boolean = false
        set(value) {
            field = value
            alpha = if (value) 0.35f else if (isEnabled) 1f else 0.40f
        }
    var onTrigger: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    private var holdProgress = 0f
    private var spinAngle = 0f
    private var holdStartUptimeMs = 0L
    private var holdActive = false
    private var longPressFired = false
    private var spinAnimator: ValueAnimator? = null
    private var lastPulseStep = -1
    private var triggeredThisPress = false
    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        if (isPressed && riskLevel == 1 && !longPressFired && onLongPress != null) {
            longPressFired = true
            isPressed = false
            animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
            WatchHaptics.confirm(context)
            invalidate()
            onLongPress?.invoke()
        }
    }
    private val holdDurationMs = 800L
    private val holdTickRunnable = object : Runnable {
        override fun run() {
            if (!holdActive) return
            val elapsed = SystemClock.uptimeMillis() - holdStartUptimeMs
            holdProgress = (elapsed.toFloat() / holdDurationMs.toFloat()).coerceIn(0f, 1f)
            val step = (holdProgress * 4f).toInt()
            if (step > lastPulseStep && step < 4) {
                lastPulseStep = step
                WatchHaptics.chargePulse(context, holdProgress)
            }
            if (elapsed >= holdDurationMs && !triggeredThisPress) {
                triggeredThisPress = true
                holdActive = false
                holdProgress = 0f
                WatchHaptics.confirm(context)
                invalidate()
                onTrigger?.invoke()
            } else {
                invalidate()
                handler.postDelayed(this, 16L)
            }
        }
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 1.2f)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = WatchTheme.dp(context, 2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = WatchTheme.TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        typeface = WatchTheme.mediumTypeface
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = WatchTheme.TEXT_SECONDARY
        textAlign = Paint.Align.CENTER
        typeface = WatchTheme.regularTypeface
    }
    private val rect = RectF()

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (staleDimmed) 0.35f else if (enabled) 1f else 0.40f
    }

    private fun startSpinner() {
        spinAnimator?.cancel()
        spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpinner() {
        spinAnimator?.cancel()
        spinAnimator = null
    }

    private fun startHoldCharge() {
        cancelHoldCharge()
        triggeredThisPress = false
        lastPulseStep = -1
        holdActive = true
        holdStartUptimeMs = SystemClock.uptimeMillis()
        handler.post(holdTickRunnable)
    }

    private fun cancelHoldCharge() {
        holdActive = false
        handler.removeCallbacks(holdTickRunnable)
        if (holdProgress > 0f) {
            holdProgress = 0f
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        cancelHoldCharge()
        handler.removeCallbacks(longPressRunnable)
        stopSpinner()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || isLoading) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressFired = false
                parent?.requestDisallowInterceptTouchEvent(riskLevel == 2)
                animate().scaleX(0.93f).scaleY(0.93f).setDuration(80L).start()
                if (riskLevel == 2) {
                    startHoldCharge()
                } else {
                    isPressed = true
                    if (onLongPress != null) {
                        handler.removeCallbacks(longPressRunnable)
                        handler.postDelayed(longPressRunnable, 480L)
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val inside = event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()
                if (!inside) {
                    isPressed = false
                    handler.removeCallbacks(longPressRunnable)
                    animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
                    cancelHoldCharge()
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                handler.removeCallbacks(longPressRunnable)
                animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                val inside = event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()
                isPressed = false
                if (riskLevel == 2) {
                    cancelHoldCharge()
                } else if (inside && !longPressFired) {
                    WatchHaptics.tap(context)
                    onTrigger?.invoke()
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                handler.removeCallbacks(longPressRunnable)
                animate().scaleX(1f).scaleY(1f).setDuration(100L).start()
                isPressed = false
                cancelHoldCharge()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = WatchTheme.dp(context, 2.5f)
        rect.set(pad, pad, w - pad, h - pad)

        // Background fill
        bgPaint.color = when {
            isPressed -> WatchTheme.SURFACE_ELEVATED
            isActiveState -> WatchTheme.withAlpha(accentColor, 0.18f)
            else -> WatchTheme.SURFACE_DARK
        }
        borderPaint.color = if (isActiveState) accentColor else WatchTheme.BORDER_SUBTLE
        borderPaint.strokeWidth = WatchTheme.dp(context, if (isActiveState) 1.6f else 1f)

        val corner = if (isPill) rect.height() / 2f else min(rect.width(), rect.height()) / 2f
        canvas.drawRoundRect(rect, corner, corner, bgPaint)
        canvas.drawRoundRect(rect, corner, corner, borderPaint)

        // L2 Hold charge arc or L1 Loading spinner
        if (holdProgress > 0f) {
            ringPaint.color = accentColor
            if (isPill) {
                // Draw pill perimeter progress bar along bottom/fill
                val fillW = rect.width() * holdProgress
                val chargePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = WatchTheme.withAlpha(accentColor, 0.35f)
                    style = Paint.Style.FILL
                }
                canvas.save()
                val clip = Path().apply { addRoundRect(rect, corner, corner, Path.Direction.CW) }
                canvas.clipPath(clip)
                canvas.drawRect(rect.left, rect.top, rect.left + fillW, rect.bottom, chargePaint)
                canvas.restore()
                canvas.drawRoundRect(rect, corner, corner, ringPaint)
            } else {
                canvas.drawArc(rect, -90f, 360f * holdProgress, false, ringPaint)
            }
        } else if (isLoading) {
            ringPaint.color = accentColor
            if (isPill) {
                val r = rect.height() * 0.30f
                val spinRect = RectF(w / 2f - r, h / 2f - r, w / 2f + r, h / 2f + r)
                canvas.drawArc(spinRect, spinAngle, 120f, false, ringPaint)
                return
            } else {
                canvas.drawArc(rect, spinAngle, 110f, false, ringPaint)
            }
        }

        // Content: Icon + optional Label
        val contentColor = if (isActiveState) accentColor else WatchTheme.TEXT_PRIMARY
        if (isPill) {
            textPaint.color = contentColor
            textPaint.textSize = WatchTheme.sp(context, if (subLabel.isNotEmpty()) 11.5f else 12.5f)
            val iconObj = icon
            if (iconObj != null && label.isNotEmpty()) {
                val iconR = WatchTheme.dp(context, 7f)
                val textW = textPaint.measureText(label)
                val gap = WatchTheme.dp(context, 5f)
                val totalW = iconR * 2f + gap + textW
                val startX = w / 2f - totalW / 2f
                WatchIconPainter.draw(canvas, iconObj, startX + iconR, h / 2f, iconR, contentColor, WatchTheme.dp(context, 1.7f))
                textPaint.textAlign = Paint.Align.LEFT
                val textY = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(label, startX + iconR * 2f + gap, textY, textPaint)
                textPaint.textAlign = Paint.Align.CENTER
            } else if (label.isNotEmpty()) {
                if (subLabel.isNotEmpty()) {
                    canvas.drawText(label, w / 2f, h * 0.46f, textPaint)
                    subTextPaint.textSize = WatchTheme.sp(context, 10f)
                    canvas.drawText(subLabel, w / 2f, h * 0.78f, subTextPaint)
                } else {
                    val textY = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText(label, w / 2f, textY, textPaint)
                }
            }
        } else {
            val iconObj = icon
            if (iconObj != null) {
                val iconR = min(w, h) * 0.22f
                val iconCy = if (label.isNotEmpty()) h * 0.40f else h / 2f
                WatchIconPainter.draw(canvas, iconObj, w / 2f, iconCy, iconR, contentColor, WatchTheme.dp(context, 1.9f))
            }
            if (label.isNotEmpty()) {
                textPaint.color = if (isActiveState) accentColor else WatchTheme.TEXT_SECONDARY
                textPaint.textSize = WatchTheme.sp(context, 10f)
                canvas.drawText(label, w / 2f, h * 0.80f, textPaint)
            }
        }
    }
}
