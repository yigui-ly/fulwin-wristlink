package io.github.yigui.fulwin.wristlink.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen circular OLED confirmation modal for L3 high-risk actions (e.g. Unlock, Logout, Acknowledge Unknown).
 * While visible, swipe gestures on the parent container must be locked to prevent accidental dismissal.
 */
class CircularConfirmOverlay(context: Context) : FrameLayout(context) {
    private val titleView: TextView
    private val detailView: TextView
    private val confirmBtn: HoldActionButton
    private val cancelBtn: HoldActionButton
    private var onConfirmAction: (() -> Unit)? = null
    private var onCancelAction: (() -> Unit)? = null
    private var shownAtMs: Long = 0L

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = WatchTheme.dpInt(context, 24f)
            setPadding(pad, pad, pad, pad)
        }

        titleView = TextView(context).apply {
            textSize = 15f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            maxLines = 2
        }

        detailView = TextView(context).apply {
            textSize = 12f
            typeface = WatchTheme.regularTypeface
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(0, WatchTheme.dpInt(context, 6f), 0, WatchTheme.dpInt(context, 14f))
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        cancelBtn = HoldActionButton(context, isPill = false).apply {
            icon = WatchIcon.CLOSE
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { dismiss(confirmed = false) }
        }

        confirmBtn = HoldActionButton(context, isPill = false).apply {
            icon = WatchIcon.CHECK
            accentColor = WatchTheme.SIGNAL_EMERALD
            isActiveState = true
            riskLevel = 1
            onTrigger = { dismiss(confirmed = true) }
        }

        val btnSize = WatchTheme.dpInt(context, 52f)
        val gap = WatchTheme.dpInt(context, 18f)
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(btnSize, btnSize).apply { marginEnd = gap })
        btnRow.addView(confirmBtn, LinearLayout.LayoutParams(btnSize, btnSize))

        col.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(detailView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(btnRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(
        title: String,
        detail: String,
        accentColor: Int = WatchTheme.SIGNAL_EMERALD,
        onConfirm: () -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        titleView.text = title
        detailView.text = detail
        confirmBtn.accentColor = accentColor
        onConfirmAction = onConfirm
        onCancelAction = onCancel
        shownAtMs = SystemClock.uptimeMillis()
        visibility = View.VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(160L).start()
    }

    fun canConfirmViaKey(): Boolean =
        visibility == View.VISIBLE && (SystemClock.uptimeMillis() - shownAtMs) >= 300L

    fun dismiss(confirmed: Boolean = false) {
        if (visibility != View.VISIBLE) return
        visibility = View.GONE
        val action = if (confirmed) onConfirmAction else onCancelAction
        onConfirmAction = null
        onCancelAction = null
        if (confirmed) WatchHaptics.confirm(context)
        action?.invoke()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE
}

/**
 * Compact OLED overlay for pending command receipt verification.
 * Preserves the single-outstanding-ticket safety invariant across all surfaces.
 */
class PendingReceiptOverlay(context: Context) : FrameLayout(context) {
    private val labelView: TextView
    private val queryBtn: HoldActionButton
    private val ackBtn: HoldActionButton
    private val reloginBtn: HoldActionButton

    var onQueryReceipt: (() -> Unit)? = null
    var onAcknowledgeUnknown: (() -> Unit)? = null
    var onRelogin: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = WatchTheme.dpInt(context, 24f)
            setPadding(pad, pad, pad, pad)
        }

        val badge = TextView(context).apply {
            text = "待确认指令"
            textSize = 11.5f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.AMBER_GOLD)
            gravity = Gravity.CENTER
        }

        labelView = TextView(context).apply {
            textSize = 14f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(0, WatchTheme.dpInt(context, 4f), 0, WatchTheme.dpInt(context, 12f))
        }

        queryBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.REFRESH
            label = "查询回执"
            accentColor = WatchTheme.ELECTRIC_CYAN
            isActiveState = true
            riskLevel = 1
            onTrigger = { onQueryReceipt?.invoke() }
        }

        ackBtn = HoldActionButton(context, isPill = true).apply {
            label = "已核实车辆 · 解除"
            accentColor = WatchTheme.AMBER_GOLD
            riskLevel = 1
            onTrigger = { onAcknowledgeUnknown?.invoke() }
        }

        reloginBtn = HoldActionButton(context, isPill = true).apply {
            label = "重新登录（保留回执）"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { onRelogin?.invoke() }
        }

        val pillW = WatchTheme.dpInt(context, 148f)
        val pillH = WatchTheme.dpInt(context, 38f)

        col.addView(badge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        col.addView(labelView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(queryBtn, LinearLayout.LayoutParams(pillW, pillH).apply {
            bottomMargin = WatchTheme.dpInt(context, 6f)
        })
        col.addView(ackBtn, LinearLayout.LayoutParams(pillW, WatchTheme.dpInt(context, 34f)).apply {
            bottomMargin = WatchTheme.dpInt(context, 6f)
        })
        col.addView(reloginBtn, LinearLayout.LayoutParams(pillW, WatchTheme.dpInt(context, 32f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun update(pending: Boolean, pendingLabel: String, canQueryReceipt: Boolean, busy: Boolean) {
        if (!pending) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        labelView.text = pendingLabel.ifBlank { "等待车辆回执" }
        queryBtn.visibility = if (canQueryReceipt) View.VISIBLE else View.GONE
        queryBtn.isLoading = busy
        queryBtn.isEnabled = !busy
        ackBtn.isEnabled = !busy
        reloginBtn.isEnabled = !busy
    }
}

/**
 * Floating capsule feedback banner near the top safe zone for command receipts, timeouts, and errors.
 */
class ToastCapsuleView(context: Context) : TextView(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable {
        animate().alpha(0f).setDuration(200L).withEndAction { visibility = View.GONE }.start()
    }

    init {
        visibility = View.GONE
        gravity = Gravity.CENTER
        textSize = 11.5f
        typeface = WatchTheme.mediumTypeface
        setTextColor(WatchTheme.TEXT_PRIMARY)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        val hPad = WatchTheme.dpInt(context, 12f)
        val vPad = WatchTheme.dpInt(context, 6f)
        setPadding(hPad, vPad, hPad, vPad)
        elevation = WatchTheme.dp(context, 6f)
    }

    fun showMessage(text: String, isError: Boolean = false, isSuccess: Boolean = false) {
        if (text.isBlank()) {
            visibility = View.GONE
            return
        }
        handler.removeCallbacks(hideRunnable)
        this.text = text
        val fill = when {
            isError -> WatchTheme.DANGER_SURFACE
            isSuccess -> 0xFF0E2E24.toInt()
            else -> WatchTheme.SURFACE_ELEVATED
        }
        val stroke = when {
            isError -> WatchTheme.THERMAL_CORAL
            isSuccess -> WatchTheme.SIGNAL_EMERALD
            else -> WatchTheme.BORDER_SUBTLE
        }
        background = WatchTheme.pillDrawable(context, fill, stroke, 1.2f, 20f)
        visibility = View.VISIBLE
        alpha = 1f
        handler.postDelayed(hideRunnable, 3400L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(hideRunnable)
        super.onDetachedFromWindow()
    }
}
