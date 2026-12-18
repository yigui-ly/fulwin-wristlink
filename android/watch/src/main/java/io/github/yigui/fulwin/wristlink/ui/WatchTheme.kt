package io.github.yigui.fulwin.wristlink.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import kotlin.math.roundToInt

/**
 * OLED-first visual design system tailored for OPPO Watch X2 (466x466px, 320dpi, 1.50" AMOLED)
 * and Fulwin A9L dual-energy PHEV semantics.
 */
object WatchTheme {
    const val PURE_BLACK = 0xFF000000.toInt()
    const val SURFACE_DARK = 0xFF181A1E.toInt()
    const val SURFACE_ELEVATED = 0xFF22262D.toInt()
    const val BORDER_SUBTLE = 0xFF2C3038.toInt()
    const val ELECTRIC_CYAN = 0xFF00D1FF.toInt()
    const val AMBER_GOLD = 0xFFF5A623.toInt()
    const val THERMAL_CORAL = 0xFFFF5733.toInt()
    const val SIGNAL_EMERALD = 0xFF2CE59B.toInt()
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0xFF8E95A2.toInt()
    const val STALE_AMBER = 0xFFD49B38.toInt()
    const val DANGER_SURFACE = 0xFF3E1518.toInt()
    const val TRACK_EV = 0xFF12262E.toInt()
    const val TRACK_FUEL = 0xFF2B2113.toInt()

    fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    fun dpInt(context: Context, value: Float): Int = dp(context, value).roundToInt()

    fun sp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    fun pillDrawable(
        context: Context,
        fillColor: Int = SURFACE_DARK,
        strokeColor: Int = BORDER_SUBTLE,
        strokeDp: Float = 1f,
        radiusDp: Float = 26f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = dp(context, radiusDp)
        if (strokeDp > 0f) {
            setStroke(dpInt(context, strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    fun circleDrawable(
        context: Context,
        fillColor: Int = SURFACE_DARK,
        strokeColor: Int = BORDER_SUBTLE,
        strokeDp: Float = 1f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fillColor)
        if (strokeDp > 0f) {
            setStroke(dpInt(context, strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    val boldTypeface: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
    val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val regularTypeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
}

/** Tactile feedback helper tuned for OPPO Watch X2 linear motor. */
object WatchHaptics {
    private const val CROWN_DETENT_MIN_INTERVAL_MS = 35L
    @Volatile
    private var lastCrownDetentMs = 0L

    private val touchAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    @Suppress("DEPRECATION")
    private fun vibrate(context: Context, durationMs: Long, amplitude: Int) {
        try {
            val vib = vibrator(context) ?: return
            if (!vib.hasVibrator()) return
            val resolvedAmp = if (vib.hasAmplitudeControl()) {
                amplitude.coerceIn(1, 255)
            } else {
                VibrationEffect.DEFAULT_AMPLITUDE
            }
            val effect = VibrationEffect.createOneShot(durationMs, resolvedAmp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vib.vibrate(
                    effect,
                    VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build(),
                )
            } else {
                vib.vibrate(effect, touchAudioAttributes)
            }
        } catch (_: Exception) {
            // Haptics are best-effort and must never interrupt control actions.
        }
    }

    /** Tactile detent for rotary crown 0.5°C steps; throttled so rapid turns don't cancel pulses. */
    fun crownDetent(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCrownDetentMs < CROWN_DETENT_MIN_INTERVAL_MS) return
        lastCrownDetentMs = now
        vibrate(context, 20L, 185)
    }

    /** Crisp detent tick for discrete steps and page snaps. */
    fun tick(context: Context) = vibrate(context, 16L, 165)

    /** Short confirmation for L1 single-tap controls. */
    fun tap(context: Context) = vibrate(context, 14L, 110)

    /** Escalating micro-pulse during L2 0.8s long-press charge. */
    fun chargePulse(context: Context, progress: Float) {
        val amp = (60 + (progress.coerceIn(0f, 1f) * 140)).roundToInt()
        vibrate(context, 10L, amp)
    }

    /** Strong confirmation when L2 hold completes or L3 command dispatches. */
    fun confirm(context: Context) = vibrate(context, 40L, 220)

    /** Distinct error buzz when command fails or times out. */
    fun error(context: Context) = vibrate(context, 55L, 190)
}
