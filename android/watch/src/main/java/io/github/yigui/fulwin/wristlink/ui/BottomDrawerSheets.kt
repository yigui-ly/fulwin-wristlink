package io.github.yigui.fulwin.wristlink.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yigui.fulwin.wristlink.SeatMode
import io.github.yigui.fulwin.wristlink.SeatZone

/**
 * Base circular OLED slide-up sheet with top pull-down handle and swipe-down-to-dismiss.
 */
abstract class BaseSwipeUpDrawer(context: Context, titleText: String) : FrameLayout(context) {
    protected val scrollView: ScrollView
    protected val contentCol: LinearLayout
    var onDismiss: (() -> Unit)? = null

    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val dismissThreshold = WatchTheme.dp(context, 48f)

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }
        contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = WatchTheme.dpInt(context, 22f)
            setPadding(hPad, WatchTheme.dpInt(context, 14f), hPad, WatchTheme.dpInt(context, 34f))
        }

        // Top pull-down indicator pill (tap to dismiss)
        val handle = View(context).apply {
            background = WatchTheme.pillDrawable(context, WatchTheme.BORDER_SUBTLE, 0, 0f, 3f)
            setOnClickListener { dismiss() }
        }
        val title = TextView(context).apply {
            text = titleText
            textSize = 14f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 6f), 0, WatchTheme.dpInt(context, 10f))
            setOnClickListener { dismiss() }
        }

        contentCol.addView(handle, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 32f), WatchTheme.dpInt(context, 4f)))
        contentCol.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        scrollView.addView(contentCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun showAnimated() {
        scrollView.scrollTo(0, 0)
        visibility = View.VISIBLE
        translationY = if (height > 0) height * 0.35f else WatchTheme.dp(context, 90f)
        alpha = 0f
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()
        WatchHaptics.tick(context)
    }

    fun dismiss() {
        if (visibility != View.VISIBLE) return
        animate()
            .translationY(WatchTheme.dp(context, 70f))
            .alpha(0f)
            .setDuration(170L)
            .withEndAction {
                visibility = View.GONE
                translationY = 0f
                onDismiss?.invoke()
            }
            .start()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE

    fun scrollByCrown(deltaPx: Int) {
        scrollView.smoothScrollBy(0, deltaPx)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> downY = ev.y
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - downY
                if (dy > touchSlop * 1.6f && !scrollView.canScrollVertically(-1)) {
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) {
            if (ev.y - downY > dismissThreshold) {
                WatchHaptics.tick(context)
                dismiss()
                return true
            }
        }
        return true
    }
}

/**
 * Swipe-up Quick Controls Drawer opened from Home:
 * Large, high-contrast OLED cards. Grouped controls (Windows, Sunroof) open a clean secondary sheet
 * instead of cluttering the drawer with tiny buttons. Unified tap interaction (riskLevel = 1).
 */
class QuickControlsDrawer(context: Context) : BaseSwipeUpDrawer(context, "快捷车控") {
    private val actionsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }
    private val diagBtn: HoldActionButton

    var onOpenWindowSheet: (() -> Unit)? = null
    var onOpenSunroofSheet: (() -> Unit)? = null
    var onFindCarTap: (() -> Unit)? = null
    var onSentryToggle: (() -> Unit)? = null
    var onSentryForce: ((enabled: Boolean) -> Unit)? = null
    var onMirrorToggle: (() -> Unit)? = null
    var onSpoilerCycle: (() -> Unit)? = null
    var onOpenDiagnostic: (() -> Unit)? = null

    init {
        contentCol.addView(
            actionsContainer,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        diagBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.CAR
            label = "全车俯视车况"
            subLabel = "门窗 · 胎压实时诊断"
            accentColor = WatchTheme.ELECTRIC_CYAN
            riskLevel = 1
            onTrigger = { onOpenDiagnostic?.invoke() }
        }
        contentCol.addView(
            diagBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 48f)),
        )
    }

    fun render(state: CockpitState) {
        actionsContainer.removeAllViews()
        val caps = state.capabilities
        val interactive = state.controlsInteractive
        val gap = WatchTheme.dpInt(context, 9f)
        val cardH = WatchTheme.dpInt(context, 50f)

        val cards = mutableListOf<HoldActionButton>()

        // 1. Grouped Windows Control Card -> Secondary Sheet (Close / Vent / Open)
        val hasAnyWindow = caps.supportControl && (caps.canWindowClose || caps.canWindowOpen || caps.canWindowVent)
        if (hasAnyWindow) {
            val windowSub = when {
                state.windowsOpen == false -> "当前已关窗 · 点击选择 ›"
                state.windowsOpen == true && state.lastWindowMode == "open" -> "当前已开窗 · 点击选择 ›"
                state.windowsOpen == true -> "当前已透气 · 点击选择 ›"
                else -> "关窗 · 透气 · 开窗 ›"
            }
            cards += HoldActionButton(context, isPill = true).apply {
                icon = if (state.windowsOpen == true) WatchIcon.WINDOW_VENT else WatchIcon.WINDOW_CLOSE
                label = "车窗控制"
                subLabel = windowSub
                accentColor = when (state.windowsOpen) {
                    true -> WatchTheme.AMBER_GOLD
                    false -> WatchTheme.SIGNAL_EMERALD
                    null -> WatchTheme.ELECTRIC_CYAN
                }
                isActiveState = state.windowsOpen != null
                riskLevel = 1
                isEnabled = interactive
                onTrigger = { onOpenWindowSheet?.invoke() }
            }
        }

        // 2. Grouped Sunroof Control Card -> Secondary Sheet
        if (caps.supportControl && caps.canSunroof && caps.supportedSunroofModes().isNotEmpty()) {
            cards += HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.SUNROOF
                label = "天窗控制"
                subLabel = when (state.sunroofOpen) {
                    true -> "当前已开启 · 点击选择 ›"
                    false -> "当前已关闭 · 点击选择 ›"
                    null -> "关闭 · 透气 · 开启 ›"
                }
                accentColor = if (state.sunroofOpen == true) WatchTheme.THERMAL_CORAL else WatchTheme.ELECTRIC_CYAN
                isActiveState = state.sunroofOpen == true
                riskLevel = 1
                isEnabled = interactive
                onTrigger = { onOpenSunroofSheet?.invoke() }
            }
        }

        // 3. Find Car (BLE priority, works offline)
        if ((caps.supportControl && caps.canFindCar) || state.bleCanControl) {
            cards += HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.FIND_CAR
                label = if (state.bleCanControl) "蓝牙寻车" else "鸣笛闪灯寻车"
                subLabel = if (state.bleCanControl) "点击立即通过蓝牙寻车" else "点击远程闪灯鸣笛"
                accentColor = WatchTheme.AMBER_GOLD
                riskLevel = 1
                isEnabled = if (state.bleCanControl) state.bleControlsInteractive else interactive
                onTrigger = { onFindCarTap?.invoke() }
            }
        }

        // 4. Sentry Mode
        if (caps.supportControl && caps.canSentryMode) {
            cards += HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.SENTRY
                label = if (state.sentryMode) "哨兵模式 · 已开启" else "哨兵模式 · 已关闭"
                subLabel = if (state.sentryMode) "点击关闭哨兵守护" else "点击开启哨兵守护"
                accentColor = if (state.sentryMode) WatchTheme.THERMAL_CORAL else WatchTheme.ELECTRIC_CYAN
                isActiveState = state.sentryMode
                riskLevel = 1
                isEnabled = interactive
                onTrigger = { onSentryToggle?.invoke() }
                onLongPress = { onSentryForce?.invoke(state.sentryMode) }
            }
        }

        // 5. Mirrors / Spoiler (if ever supported)
        if (caps.supportControl && caps.canMirrorFold) {
            cards += HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.MIRROR
                label = if (state.mirrorsFolded) "后视镜 · 已折叠" else "后视镜 · 已展开"
                subLabel = "点击切换折叠状态"
                accentColor = if (state.mirrorsFolded) WatchTheme.SIGNAL_EMERALD else WatchTheme.ELECTRIC_CYAN
                isActiveState = state.mirrorsFolded
                riskLevel = 1
                isEnabled = interactive
                onTrigger = { onMirrorToggle?.invoke() }
            }
        }
        if (caps.supportControl && caps.canSpoiler) {
            cards += HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.SPOILER
                label = when (state.spoilerLevel) {
                    1 -> "尾翼 · 1档"
                    2 -> "尾翼 · 2档"
                    else -> "尾翼 · 收起"
                }
                subLabel = "点击切换档位"
                accentColor = when (state.spoilerLevel) {
                    2 -> WatchTheme.ELECTRIC_CYAN
                    1 -> WatchTheme.AMBER_GOLD
                    else -> WatchTheme.TEXT_SECONDARY
                }
                isActiveState = state.spoilerLevel > 0
                riskLevel = 1
                isEnabled = interactive
                onTrigger = { onSpoilerCycle?.invoke() }
            }
        }

        if (cards.isEmpty()) {
            actionsContainer.addView(
                TextView(context).apply {
                    text = if (!caps.supportControl) "当前车辆未开放远程控制" else "暂无可用快捷车控"
                    textSize = 11f
                    setTextColor(WatchTheme.TEXT_SECONDARY)
                    gravity = Gravity.CENTER
                    setPadding(0, WatchTheme.dpInt(context, 6f), 0, WatchTheme.dpInt(context, 12f))
                },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        } else {
            cards.forEach { card ->
                actionsContainer.addView(
                    card,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, cardH).apply {
                        bottomMargin = gap
                    },
                )
            }
        }

        diagBtn.accentColor = if (state.hasOpenAlert) WatchTheme.THERMAL_CORAL else WatchTheme.ELECTRIC_CYAN
        diagBtn.isActiveState = state.hasOpenAlert
    }
}

/**
 * Reusable circular OLED secondary action sheet for grouped vehicle controls (e.g., Windows, Sunroof).
 */
data class SubSheetActionItem(
    val icon: WatchIcon?,
    val label: String,
    val subLabel: String = "",
    val accentColor: Int,
    val active: Boolean = false,
    val onClick: () -> Unit,
)

class ControlSubSheetOverlay(context: Context) : FrameLayout(context) {
    private val titleView: TextView
    private val itemsContainer: LinearLayout
    private val closeBtn: HoldActionButton

    var onDismiss: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val hPad = WatchTheme.dpInt(context, 24f)
            val vPad = WatchTheme.dpInt(context, 22f)
            setPadding(hPad, vPad, hPad, vPad)
        }

        titleView = TextView(context).apply {
            textSize = 15f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 10f))
        }

        itemsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        closeBtn = HoldActionButton(context, isPill = true).apply {
            label = "返回"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { dismiss() }
        }

        col.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(itemsContainer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(
            closeBtn,
            LinearLayout.LayoutParams(WatchTheme.dpInt(context, 104f), WatchTheme.dpInt(context, 34f)).apply {
                topMargin = WatchTheme.dpInt(context, 4f)
            },
        )
        scroll.addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(title: String, items: List<SubSheetActionItem>) {
        titleView.text = title
        itemsContainer.removeAllViews()
        val gap = WatchTheme.dpInt(context, 8f)
        val itemH = WatchTheme.dpInt(context, 44f)
        items.forEach { item ->
            val btn = HoldActionButton(context, isPill = true).apply {
                icon = item.icon
                label = item.label
                subLabel = item.subLabel
                accentColor = item.accentColor
                isActiveState = item.active
                riskLevel = 1
                onTrigger = {
                    dismiss()
                    item.onClick()
                }
            }
            itemsContainer.addView(
                btn,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, itemH).apply {
                    bottomMargin = gap
                },
            )
        }
        visibility = View.VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(150L).start()
        WatchHaptics.tick(context)
    }

    fun dismiss() {
        if (visibility != View.VISIBLE) return
        visibility = View.GONE
        onDismiss?.invoke()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE
}

/**
 * Swipe-up Seats & Steering Wheel Comfort Drawer opened from Climate Page (Rule #3):
 * Gated strictly by [VehicleCapabilities] per-zone heat/vent & steering wheel heat permissions.
 */
class SeatComfortDrawer(context: Context) : BaseSwipeUpDrawer(context, "座椅与方向盘") {
    private val steeringBtn: HoldActionButton
    private val frontRow: LinearLayout
    private val rearRow: LinearLayout
    private val seatButtons = mutableMapOf<SeatZone, HoldActionButton>()
    private val hintText: TextView

    var onToggleSteeringHeat: (() -> Unit)? = null
    var onSteeringForce: ((enabled: Boolean) -> Unit)? = null
    var onSeatTap: ((SeatZone) -> Unit)? = null
    var onSeatLongPress: ((SeatZone) -> Unit)? = null

    init {
        val gap = WatchTheme.dpInt(context, 8f)

        steeringBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.STEERING_WHEEL
            label = "方向盘加热"
            accentColor = WatchTheme.THERMAL_CORAL
            riskLevel = 1
            onTrigger = { onToggleSteeringHeat?.invoke() }
            onLongPress = { onSteeringForce?.invoke(steeringBtn.isActiveState) }
        }
        contentCol.addView(
            steeringBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 38f)).apply {
                bottomMargin = WatchTheme.dpInt(context, 10f)
            },
        )

        frontRow = seatRow(SeatZone.DRIVER to "主驾", SeatZone.PASSENGER to "副驾", gap)
        rearRow = seatRow(SeatZone.REAR_LEFT to "二左", SeatZone.REAR_RIGHT to "二右", gap)
        contentCol.addView(
            frontRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = gap
            },
        )
        contentCol.addView(
            rearRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = WatchTheme.dpInt(context, 8f)
            },
        )

        hintText = TextView(context).apply {
            text = "单击切换通风/加热 · 长按调档"
            textSize = 10f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
        }
        contentCol.addView(hintText)
    }

    private fun seatRow(left: Pair<SeatZone, String>, right: Pair<SeatZone, String>, gapPx: Int): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val h = WatchTheme.dpInt(context, 44f)
        listOf(left, right).forEachIndexed { idx, (zone, title) ->
            val btn = HoldActionButton(context, isPill = true).apply {
                label = title
                riskLevel = 1
                onTrigger = { onSeatTap?.invoke(zone) }
                onLongPress = { onSeatLongPress?.invoke(zone) }
            }
            seatButtons[zone] = btn
            row.addView(btn, LinearLayout.LayoutParams(0, h, 1f).apply {
                if (idx == 0) marginEnd = gapPx
            })
        }
        return row
    }

    fun render(state: CockpitState) {
        val caps = state.capabilities
        val interactive = state.controlsInteractive

        steeringBtn.visibility = if (caps.supportControl && caps.canSteeringWheelHeat) View.VISIBLE else View.GONE
        steeringBtn.isEnabled = interactive && caps.canSteeringWheelHeat
        steeringBtn.isActiveState = state.steeringWheelHeat
        steeringBtn.label = if (state.steeringWheelHeat) "方向盘加热 · 开" else "方向盘加热 · 关"

        val hasFront = caps.supportControl && (caps.canControlSeat(SeatZone.DRIVER) || caps.canControlSeat(SeatZone.PASSENGER))
        val hasRear = caps.supportControl && (caps.canControlSeat(SeatZone.REAR_LEFT) || caps.canControlSeat(SeatZone.REAR_RIGHT))
        frontRow.visibility = if (hasFront) View.VISIBLE else View.GONE
        rearRow.visibility = if (hasRear) View.VISIBLE else View.GONE

        val titles = mapOf(
            SeatZone.DRIVER to "主驾",
            SeatZone.PASSENGER to "副驾",
            SeatZone.REAR_LEFT to "二左",
            SeatZone.REAR_RIGHT to "二右",
        )
        for ((zone, btn) in seatButtons) {
            val seat = state.seats[zone] ?: SeatUiState()
            val supported = caps.supportControl && caps.canControlSeat(zone)
            val canVent = caps.canVent(zone)
            val canHeat = caps.canHeat(zone)
            val title = titles[zone] ?: ""
            btn.visibility = if (supported) View.VISIBLE else View.GONE
            btn.staleDimmed = !supported
            btn.isEnabled = interactive && supported
            btn.icon = when {
                !supported -> null
                seat.mode == SeatMode.VENT -> WatchIcon.SEAT_VENT
                seat.mode == SeatMode.HEAT -> WatchIcon.SEAT_HEAT
                else -> null
            }
            btn.label = title
            btn.subLabel = when {
                !supported -> "不支持"
                seat.mode == SeatMode.VENT -> "通风 ${seat.level}档"
                seat.mode == SeatMode.HEAT -> "加热 ${seat.level}档"
                seat.massage && caps.canSeatMassage -> "按摩中"
                canHeat && !canVent -> "加热"
                canVent && !canHeat -> "通风"
                state.preferHeating -> "加热"
                else -> "通风"
            }
            btn.accentColor = when {
                !supported -> WatchTheme.TEXT_SECONDARY
                seat.mode == SeatMode.VENT -> WatchTheme.ELECTRIC_CYAN
                seat.mode == SeatMode.HEAT -> WatchTheme.THERMAL_CORAL
                seat.massage && caps.canSeatMassage -> WatchTheme.SIGNAL_EMERALD
                else -> WatchTheme.TEXT_SECONDARY
            }
            btn.isActiveState = supported && (seat.mode != SeatMode.OFF || (seat.massage && caps.canSeatMassage))
        }

        val defaultModeHint = if (state.preferHeating) "默认优先加热" else "默认优先通风"
        hintText.text = when {
            caps.canSeatMassage -> "单击开关（$defaultModeHint）· 长按调档与按摩"
            else -> "单击开关（$defaultModeHint）· 长按调档"
        }
    }
}
