package io.github.yigui.fulwin.wristlink.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yigui.fulwin.wristlink.CarBodyColor
import io.github.yigui.fulwin.wristlink.CloudAction
import io.github.yigui.fulwin.wristlink.R
import io.github.yigui.fulwin.wristlink.SeatMode
import io.github.yigui.fulwin.wristlink.SeatZone
import io.github.yigui.fulwin.wristlink.VehicleCapabilities
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

private fun CarBodyColor.isoDrawableRes(): Int = when (this) {
    CarBodyColor.BASALT_GRAY -> R.drawable.a9l_iso_basalt_gray
    CarBodyColor.OBSIDIAN_BLACK -> R.drawable.a9l_iso_obsidian_black
    CarBodyColor.AURORA_GREEN -> R.drawable.a9l_iso_aurora_green
    CarBodyColor.STAR_SILVER -> R.drawable.a9l_iso_star_silver
    CarBodyColor.CHERRY_RED -> R.drawable.a9l_iso_cherry_red
    CarBodyColor.ROYAL_PURPLE -> R.drawable.a9l_iso_royal_purple
}

/**
 * Page 0 — Home Cockpit (Rule #1, #2, #4):
 * - Hero: Photorealistic 3/4 axonometric Fulwin A9L (tap -> full-screen top-down diagnostics)
 * - Outer bezel: Left EV Cyan arc & Right Fuel Amber arc (shown when vehicle reports dual energy)
 * - Bottom: 2 core buttons (Lock/Unlock & Tailgate) gated strictly by [VehicleCapabilities]
 * - Bottom edge cue: Swipe up (or tap cue) -> Quick Controls Drawer
 */
class HomeCockpitPage(context: Context) : FrameLayout(context) {
    private val bezel = HomeBezelView(context)
    private val carContainer: FrameLayout
    private val carImage: ImageView
    private val alertDot: View
    private val rangeText: TextView
    private val lockBtn: HoldActionButton
    private val trunkBtn: HoldActionButton
    private val swipeCue: TextView
    private var lastColor: CarBodyColor? = null

    var onRefreshTap: (() -> Unit)? = null
    var onCarTap: (() -> Unit)? = null
    var onLockTap: ((unlock: Boolean) -> Unit)? = null
    var onTrunkHold: ((open: Boolean) -> Unit)? = null
    var onSwipeCueTap: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        bezel.onTopHeaderTap = { onRefreshTap?.invoke() }
        addView(bezel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                WatchTheme.dpInt(context, 24f),
                WatchTheme.dpInt(context, 28f),
                WatchTheme.dpInt(context, 24f),
                WatchTheme.dpInt(context, 8f),
            )
        }

        // Hero 3/4 realistic Fulwin A9L image (tap opens full-screen top-down diagnostic view)
        carContainer = FrameLayout(context).apply {
            setOnClickListener { onCarTap?.invoke() }
        }
        carImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setImageResource(R.drawable.a9l_iso_basalt_gray)
        }
        alertDot = View(context).apply {
            background = WatchTheme.circleDrawable(context, WatchTheme.THERMAL_CORAL, WatchTheme.PURE_BLACK, 1.5f)
            visibility = View.GONE
        }
        carContainer.addView(carImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        carContainer.addView(
            alertDot,
            LayoutParams(WatchTheme.dpInt(context, 10f), WatchTheme.dpInt(context, 10f)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = WatchTheme.dpInt(context, 6f)
                marginEnd = WatchTheme.dpInt(context, 14f)
            },
        )

        rangeText = TextView(context).apply {
            textSize = 14.5f
            typeface = WatchTheme.boldTypeface
            fontFeatureSettings = "tnum"
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, WatchTheme.dpInt(context, 2f), 0, WatchTheme.dpInt(context, 4f))
        }

        val dockRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnW = WatchTheme.dpInt(context, 72f)
        val btnH = WatchTheme.dpInt(context, 40f)
        val gap = WatchTheme.dpInt(context, 10f)

        lockBtn = HoldActionButton(context, isPill = true).apply {
            riskLevel = 1
        }
        trunkBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.TRUNK
            riskLevel = 1
        }

        dockRow.addView(lockBtn, LinearLayout.LayoutParams(btnW, btnH).apply { marginEnd = gap })
        dockRow.addView(trunkBtn, LinearLayout.LayoutParams(btnW, btnH))

        swipeCue = TextView(context).apply {
            text = "⌃ 上滑车控"
            textSize = 10f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(WatchTheme.dpInt(context, 12f), WatchTheme.dpInt(context, 5f), WatchTheme.dpInt(context, 12f), WatchTheme.dpInt(context, 2f))
            setOnClickListener { onSwipeCueTap?.invoke() }
        }

        col.addView(rangeText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(carContainer, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 168f), WatchTheme.dpInt(context, 80f)).apply {
            topMargin = WatchTheme.dpInt(context, 4f)
            bottomMargin = WatchTheme.dpInt(context, 8f)
        })
        col.addView(dockRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(swipeCue, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun flashCarFeedback() {
        carImage.animate().alpha(0.35f).setDuration(140L).withEndAction {
            carImage.animate().alpha(1f).setDuration(160L).withEndAction {
                carImage.animate().alpha(0.45f).setDuration(140L).withEndAction {
                    carImage.animate().alpha(1f).setDuration(180L).start()
                }.start()
            }.start()
        }.start()
    }

    fun render(state: CockpitState) {
        val caps = state.capabilities
        val interactive = state.controlsInteractive

        bezel.evPercent = state.evPercent
        bezel.fuelPercent = state.fuelPercent
        bezel.showFuelArc = state.hasDualEnergy
        bezel.channelLabel = state.channel.label
        bezel.channelColor = when (state.channel) {
            ConnectionChannel.BLE -> WatchTheme.ELECTRIC_CYAN
            ConnectionChannel.CLOUD_4G -> WatchTheme.SIGNAL_EMERALD
            ConnectionChannel.OFFLINE -> WatchTheme.TEXT_SECONDARY
            ConnectionChannel.DEMO -> WatchTheme.AMBER_GOLD
        }
        bezel.timeText = when {
            state.pending && state.autoPolling -> "执行中"
            state.busy -> "同步中"
            !state.loggedIn && state.bleCanControl -> "蓝牙就绪"
            !state.loggedIn -> "未登录"
            else -> state.reportShortTime
        }
        bezel.isStale = !state.busy && !state.autoPolling && state.isStale

        if (lastColor != state.bodyColor) {
            lastColor = state.bodyColor
            carImage.setImageResource(state.bodyColor.isoDrawableRes())
        }
        alertDot.visibility = if (state.hasOpenAlert) View.VISIBLE else View.GONE

        val rangeStr = state.effectiveTotalRangeKm?.let {
            "${NumberFormat.getIntegerInstance(Locale.CHINA).format(it)} km"
        } ?: "— km"
        val tempStr = state.cabinTempC?.let { "${it.roundToInt()}℃" } ?: "—℃"
        rangeText.text = "$rangeStr · $tempStr"

        // Lock / Unlock button: BLE authenticated takes priority and works offline; otherwise cloud capability gated
        val wantUnlock = when {
            state.locked == true -> true
            state.locked == false -> false
            state.bleCanControl -> true
            caps.canLock -> false
            else -> true
        }
        val cloudLockSupported = caps.supportControl && if (wantUnlock) caps.canUnlock else caps.canLock
        val lockActionSupported = state.bleCanControl || cloudLockSupported
        val primaryRisk = if (state.primaryHoldToExecute) 2 else 1
        // When BLE is authenticated (user is beside the vehicle), tap executes immediately without hold-to-execute.
        lockBtn.riskLevel = if (state.digitalKeyAuthenticated) 1 else primaryRisk
        lockBtn.icon = if (state.locked == false) WatchIcon.UNLOCK else WatchIcon.LOCK
        lockBtn.label = when {
            !lockActionSupported -> "门锁"
            wantUnlock -> "解锁"
            else -> "上锁"
        }
        lockBtn.accentColor = when {
            !lockActionSupported -> WatchTheme.TEXT_SECONDARY
            state.bleCanControl -> WatchTheme.ELECTRIC_CYAN
            state.locked == true -> WatchTheme.SIGNAL_EMERALD
            else -> WatchTheme.AMBER_GOLD
        }
        lockBtn.isActiveState = lockActionSupported && (state.bleCanControl || state.locked != null)
        lockBtn.staleDimmed = !lockActionSupported
        lockBtn.isEnabled = (if (state.bleCanControl) state.bleControlsInteractive else interactive) && lockActionSupported
        lockBtn.onTrigger = { onLockTap?.invoke(wantUnlock) }

        // Tailgate button gated strictly by directional VehicleCapabilities.supports(Tailgate)
        val preferredOpen = state.trunkOpen != true
        val resolvedOpen: Boolean? = when {
            caps.supports(CloudAction.Tailgate(preferredOpen)) -> preferredOpen
            caps.supports(CloudAction.Tailgate(!preferredOpen)) -> !preferredOpen
            else -> null
        }
        val trunkSupported = resolvedOpen != null
        trunkBtn.riskLevel = primaryRisk
        trunkBtn.label = when (resolvedOpen) {
            false -> "关尾门"
            true -> "尾门"
            null -> "尾门"
        }
        trunkBtn.accentColor = when {
            !trunkSupported -> WatchTheme.TEXT_SECONDARY
            state.trunkOpen == true -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.ELECTRIC_CYAN
        }
        trunkBtn.isActiveState = trunkSupported && state.trunkOpen == true
        trunkBtn.staleDimmed = !trunkSupported
        trunkBtn.isEnabled = interactive && trunkSupported
        trunkBtn.onTrigger = { resolvedOpen?.let { onTrunkHold?.invoke(it) } }

        swipeCue.text = when {
            state.sentryMode && caps.canSentryMode -> "⌃ 哨兵开启 · 上滑车控"
            !caps.hasBodyPage && !caps.canFindCar -> "⌃ 车况与车控"
            else -> "⌃ 上滑车控"
        }
        swipeCue.setTextColor(
            if (state.sentryMode && caps.canSentryMode) WatchTheme.THERMAL_CORAL else WatchTheme.TEXT_SECONDARY,
        )
    }
}

/**
 * Page 1 — Climate Main Control (Rule #3):
 * AC power + temperature dial (rotary crown ±0.5°C when [VehicleCapabilities.canAirTemp]),
 * rapid cool/heat, and swipe-up seat & steering comfort entry.
 */
class ClimateCockpitPage(context: Context) : FrameLayout(context) {
    private val bezel = ClimateBezelView(context)
    private val subStatus: TextView
    private val minusBtn: TextView
    private val plusBtn: TextView
    private val tempText: TextView
    private val powerBtn: HoldActionButton
    private val rapidBtn: HoldActionButton
    private val comfortPill: HoldActionButton

    var onTempDelta: ((Float) -> Unit)? = null
    var onToggleAc: (() -> Unit)? = null
    var onRapidToggle: ((String) -> Unit)? = null
    var onOpenSeatDrawer: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        addView(bezel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                WatchTheme.dpInt(context, 22f),
                WatchTheme.dpInt(context, 30f),
                WatchTheme.dpInt(context, 22f),
                WatchTheme.dpInt(context, 14f),
            )
        }

        subStatus = TextView(context).apply {
            textSize = 11.5f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val tempRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 2f), 0, WatchTheme.dpInt(context, 6f))
        }

        minusBtn = stepView("−") { onTempDelta?.invoke(-0.5f) }
        plusBtn = stepView("+") { onTempDelta?.invoke(0.5f) }

        tempText = TextView(context).apply {
            textSize = 40f
            typeface = WatchTheme.boldTypeface
            fontFeatureSettings = "tnum"
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(WatchTheme.dpInt(context, 6f), 0, WatchTheme.dpInt(context, 6f), 0)
            setOnClickListener {
                if (isEnabled) {
                    WatchHaptics.tap(context)
                    onToggleAc?.invoke()
                }
            }
        }

        val stepSize = WatchTheme.dpInt(context, 36f)
        tempRow.addView(minusBtn, LinearLayout.LayoutParams(stepSize, stepSize))
        tempRow.addView(tempText, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        tempRow.addView(plusBtn, LinearLayout.LayoutParams(stepSize, stepSize))

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnW = WatchTheme.dpInt(context, 76f)
        val btnH = WatchTheme.dpInt(context, 40f)
        val gap = WatchTheme.dpInt(context, 8f)

        powerBtn = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.CLIMATE
            riskLevel = 1
            onTrigger = { onToggleAc?.invoke() }
        }
        rapidBtn = HoldActionButton(context, isPill = true).apply {
            riskLevel = 1
        }
        btnRow.addView(powerBtn, LinearLayout.LayoutParams(btnW, btnH).apply { marginEnd = gap })
        btnRow.addView(rapidBtn, LinearLayout.LayoutParams(btnW, btnH))

        comfortPill = HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.SEAT_VENT
            label = "座椅与方向盘"
            subLabel = "上滑或点击展开"
            accentColor = WatchTheme.ELECTRIC_CYAN
            riskLevel = 1
            onTrigger = { onOpenSeatDrawer?.invoke() }
        }

        col.addView(subStatus, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(tempRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(btnRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 10f)
        })
        col.addView(comfortPill, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 134f), WatchTheme.dpInt(context, 42f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun stepView(symbol: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = symbol
        textSize = 22f
        typeface = WatchTheme.boldTypeface
        setTextColor(WatchTheme.TEXT_SECONDARY)
        gravity = Gravity.CENTER
        setOnClickListener { if (isEnabled) onClick() }
    }

    /**
     * Zero-allocation fast path for 60fps rotary crown updates.
     */
    fun updateTemperatureFast(snappedTempC: Float, continuousTempC: Float, acRunning: Boolean) {
        bezel.temperatureC = continuousTempC
        bezel.acActive = acRunning
        tempText.text = String.format(Locale.CHINA, "%.1f°", snappedTempC)
        val heating = acRunning && snappedTempC >= 26.0f
        tempText.setTextColor(
            when {
                acRunning && !heating -> WatchTheme.ELECTRIC_CYAN
                heating -> WatchTheme.THERMAL_CORAL
                else -> WatchTheme.TEXT_PRIMARY
            },
        )
    }

    fun render(state: CockpitState) {
        val caps = state.capabilities
        val interactive = state.controlsInteractive
        val canAc = caps.supportControl && caps.canAirControl
        val canTemp = canAc && caps.canAirTemp
        val displayTemp = if (caps.canAirTemp) state.targetTempC else 24.0f

        bezel.temperatureC = displayTemp
        bezel.acActive = state.acRunning == true
        bezel.tempAdjustable = canTemp

        val cabinText = state.cabinTempC?.let { "车内 ${it.roundToInt()}℃" } ?: "车内 —℃"
        subStatus.text = when {
            !caps.supportControl || !caps.hasClimatePage -> "当前车型不支持远程空调"
            state.rapidMode == "cool" -> "极速降温已开启"
            state.rapidMode == "heat" -> "极速暖房已开启"
            !caps.canAirTemp && canAc -> "$cabinText · 固定 24℃"
            state.acRunning == true -> "$cabinText · 空调运行中"
            else -> "$cabinText · 表冠调温"
        }

        val primaryRisk = if (state.primaryHoldToExecute) 2 else 1
        tempText.text = String.format(Locale.CHINA, "%.1f°", displayTemp)
        tempText.isEnabled = interactive && canAc && !state.primaryHoldToExecute
        tempText.alpha = if (canAc) 1f else 0.45f
        tempText.setTextColor(
            when {
                state.isCooling -> WatchTheme.ELECTRIC_CYAN
                state.isHeating -> WatchTheme.THERMAL_CORAL
                else -> WatchTheme.TEXT_PRIMARY
            },
        )

        minusBtn.isEnabled = interactive && canTemp
        plusBtn.isEnabled = interactive && canTemp
        minusBtn.alpha = if (canTemp) 1f else 0.22f
        plusBtn.alpha = if (canTemp) 1f else 0.22f

        powerBtn.riskLevel = primaryRisk
        powerBtn.label = when {
            !canAc -> "空调不可用"
            state.acRunning == true -> "关空调"
            else -> "开空调"
        }
        powerBtn.accentColor = when {
            !canAc -> WatchTheme.TEXT_SECONDARY
            state.isHeating -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.ELECTRIC_CYAN
        }
        powerBtn.isActiveState = canAc && state.acRunning == true
        powerBtn.staleDimmed = !canAc
        powerBtn.isEnabled = interactive && canAc

        val canCool = caps.supportControl && caps.canRapidCool
        val canHeat = caps.supportControl && caps.canRapidHeat
        val rapidSupported = canCool || canHeat
        val suggestHeat = when {
            canHeat && !canCool -> true
            canCool && !canHeat -> false
            else -> state.preferHeating
        }
        val modeKey = state.rapidMode ?: if (suggestHeat) "heat" else "cool"
        val modeSupported = (modeKey == "heat" && canHeat) || (modeKey == "cool" && canCool)
        rapidBtn.riskLevel = primaryRisk
        rapidBtn.label = when {
            !rapidSupported -> "极速不可用"
            state.rapidMode != null -> "停极速"
            modeKey == "heat" -> "极速暖"
            else -> "极速冷"
        }
        rapidBtn.accentColor = when {
            !modeSupported -> WatchTheme.TEXT_SECONDARY
            modeKey == "heat" -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.ELECTRIC_CYAN
        }
        rapidBtn.isActiveState = modeSupported && state.rapidMode != null
        rapidBtn.staleDimmed = !modeSupported
        rapidBtn.isEnabled = interactive && modeSupported
        rapidBtn.onTrigger = { onRapidToggle?.invoke(modeKey) }

        val hasComfort = caps.supportControl && caps.hasSeats
        val activeComfortCount = state.seats.entries.count { (z, s) ->
            caps.canControlSeat(z) && (s.mode != SeatMode.OFF || (s.massage && caps.canSeatMassage))
        } + if (state.steeringWheelHeat && caps.canSteeringWheelHeat) 1 else 0
        comfortPill.label = when {
            !hasComfort -> "座椅不支持"
            activeComfortCount > 0 -> "座椅舒适 · ${activeComfortCount}开"
            caps.canSteeringWheelHeat -> "座椅与方向盘"
            else -> "座椅通风/加热"
        }
        comfortPill.subLabel = when {
            !hasComfort -> "当前车型无此权限"
            state.steeringWheelHeat && caps.canSteeringWheelHeat -> "方向盘加热中 · 上滑展开"
            else -> "⌃ 上滑展开舒适控制"
        }
        comfortPill.isActiveState = hasComfort && activeComfortCount > 0
        comfortPill.accentColor = when {
            !hasComfort -> WatchTheme.TEXT_SECONDARY
            state.steeringWheelHeat && caps.canSteeringWheelHeat -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.ELECTRIC_CYAN
        }
        comfortPill.staleDimmed = !hasComfort
        comfortPill.isEnabled = hasComfort
    }
}

/**
 * Page 2 — Charging Status & Scheduled Charging (Rule #5):
 * Real-time charging status, capability-gated L2 start/stop, SOC limit, and scheduled charging.
 */
class ChargingCockpitPage(context: Context) : FrameLayout(context) {
    private val topDots = TopPageDotsOverlay(context, 3)
    val scrollView: ScrollView
    private val contentCol: LinearLayout

    var onChargeToggleHold: (() -> Unit)? = null
    var onChargeLimitSelect: ((Int) -> Unit)? = null
    var onToggleSchedule: (() -> Unit)? = null
    var onCycleScheduleWindow: (() -> Unit)? = null
    var onCycleScheduleCycle: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)

        scrollView = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = WatchTheme.dpInt(context, 22f)
            setPadding(hPad, WatchTheme.dpInt(context, 26f), hPad, WatchTheme.dpInt(context, 36f))
        }
        scrollView.addView(contentCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(topDots, LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 28f)))
    }

    fun render(state: CockpitState) {
        contentCol.removeAllViews()
        val caps = state.capabilities
        val interactive = state.controlsInteractive

        contentCol.addView(TextView(context).apply {
            text = "充电与预约"
            textSize = 14f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 8f))
        })

        // 1. Live Charging Status & Control Card
        val statusCard = cardBox()
        val isCharging = state.charging == true
        val heroText = if (isCharging) {
            val kw = state.chargePowerKw?.let { String.format(Locale.CHINA, "%.1f kW", it) } ?: "功率未知"
            "充电中 · $kw"
        } else {
            val evPct = state.evPercent?.let { "$it%" } ?: "—%"
            val evKm = state.evRangeKm?.let { "$it km" } ?: "— km"
            "纯电 $evPct · $evKm"
        }
        val subText = if (isCharging) {
            val eta = state.chargeRemainMinutes?.let { "预计 $it 分钟" } ?: "剩余时间未知"
            val limit = state.chargeLimitPercent?.let { "至 $it%" } ?: ""
            "$eta$limit"
        } else {
            val total = state.effectiveTotalRangeKm?.let {
                "${NumberFormat.getIntegerInstance(Locale.CHINA).format(it)} km"
            } ?: "— km"
            val limit = state.chargeLimitPercent?.let { " · 上限 $it%" } ?: ""
            "综合续航 $total$limit"
        }
        statusCard.addView(TextView(context).apply {
            text = heroText
            textSize = 14f
            typeface = WatchTheme.boldTypeface
            fontFeatureSettings = "tnum"
            setTextColor(if (isCharging) WatchTheme.SIGNAL_EMERALD else WatchTheme.ELECTRIC_CYAN)
        })
        statusCard.addView(TextView(context).apply {
            text = subText
            textSize = 11f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            setPadding(0, WatchTheme.dpInt(context, 2f), 0, WatchTheme.dpInt(context, 8f))
        })

        val primaryRisk = if (state.primaryHoldToExecute) 2 else 1
        val canStartStop = caps.supportControl && caps.canChargeStartStop
        statusCard.addView(HoldActionButton(context, isPill = true).apply {
            icon = WatchIcon.CHARGE
            label = when {
                !canStartStop -> "不支持远程启停充电"
                isCharging -> "停止充电"
                else -> "开始充电"
            }
            accentColor = when {
                !canStartStop -> WatchTheme.TEXT_SECONDARY
                isCharging -> WatchTheme.THERMAL_CORAL
                else -> WatchTheme.SIGNAL_EMERALD
            }
            isActiveState = canStartStop && isCharging
            staleDimmed = !canStartStop
            isEnabled = interactive && canStartStop
            riskLevel = primaryRisk
            onTrigger = { onChargeToggleHold?.invoke() }
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 34f)).apply {
            bottomMargin = WatchTheme.dpInt(context, 6f)
        })

        val canLimit = caps.supportControl && caps.canChargeLimit
        val limitRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf(80, 90, 100).forEachIndexed { idx, soc ->
            val pill = HoldActionButton(context, isPill = true).apply {
                label = "$soc%"
                accentColor = if (canLimit) WatchTheme.ELECTRIC_CYAN else WatchTheme.TEXT_SECONDARY
                isActiveState = canLimit && state.chargeLimitPercent == soc
                staleDimmed = !canLimit
                isEnabled = interactive && canLimit
                riskLevel = primaryRisk
                onTrigger = { onChargeLimitSelect?.invoke(soc) }
            }
            limitRow.addView(pill, LinearLayout.LayoutParams(0, WatchTheme.dpInt(context, 28f), 1f).apply {
                if (idx < 2) marginEnd = WatchTheme.dpInt(context, 4f)
            })
        }
        statusCard.addView(limitRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentCol.addView(statusCard, cardLp())

        // 2. Scheduled Off-Peak Charging Card
        val schedCard = cardBox()
        val canSchedule = caps.supportControl && caps.canChargeSchedule
        schedCard.addView(TextView(context).apply {
            text = "预约充电"
            textSize = 12f
            typeface = WatchTheme.boldTypeface
            setTextColor(if (canSchedule) WatchTheme.AMBER_GOLD else WatchTheme.TEXT_SECONDARY)
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 6f))
        })

        if (!canSchedule) {
            schedCard.addView(TextView(context).apply {
                text = "当前车型或平台不支持远程预约充电"
                textSize = 11f
                setTextColor(WatchTheme.TEXT_SECONDARY)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            schedCard.addView(HoldActionButton(context, isPill = true).apply {
                label = if (state.chargeScheduleEnabled) "预约谷电 · 已开启" else "预约谷电 · 下发开启"
                accentColor = WatchTheme.AMBER_GOLD
                isActiveState = state.chargeScheduleEnabled
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onToggleSchedule?.invoke() }
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 32f)).apply {
                bottomMargin = WatchTheme.dpInt(context, 6f)
            })

            val schedRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            schedRow.addView(HoldActionButton(context, isPill = true).apply {
                label = state.chargeScheduleWindow
                accentColor = WatchTheme.ELECTRIC_CYAN
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onCycleScheduleWindow?.invoke() }
            }, LinearLayout.LayoutParams(0, WatchTheme.dpInt(context, 30f), 1.45f).apply {
                marginEnd = WatchTheme.dpInt(context, 5f)
            })
            schedRow.addView(HoldActionButton(context, isPill = true).apply {
                label = state.chargeScheduleCycle
                accentColor = WatchTheme.TEXT_SECONDARY
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onCycleScheduleCycle?.invoke() }
            }, LinearLayout.LayoutParams(0, WatchTheme.dpInt(context, 30f), 1f))
            schedCard.addView(schedRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        contentCol.addView(schedCard, cardLp())
    }

    private fun cardBox() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = WatchTheme.pillDrawable(context, WatchTheme.SURFACE_DARK, WatchTheme.BORDER_SUBTLE, 1f, 20f)
        val p = WatchTheme.dpInt(context, 12f)
        setPadding(p, WatchTheme.dpInt(context, 10f), p, WatchTheme.dpInt(context, 10f))
    }

    private fun cardLp() = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = WatchTheme.dpInt(context, 8f)
    }
}

/**
 * Page -1 (Carousel Index 0, swipe right from Home) — Vehicle Status, Large Digital Key Entry,
 * Account & Personalization Settings.
 */
class SettingsCockpitPage(context: Context) : FrameLayout(context) {
    private val topDots = TopPageDotsOverlay(context, 0)
    val scrollView: ScrollView
    private val contentCol: LinearLayout

    var onColorSelect: ((CarBodyColor) -> Unit)? = null
    var onTogglePrimaryHold: ((Boolean) -> Unit)? = null
    var onOpenDigitalKey: (() -> Unit)? = null
    var onOpenLogin: (() -> Unit)? = null
    var onRefreshSnapshot: (() -> Unit)? = null
    var onSwitchCar: (() -> Unit)? = null
    var onLogout: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)

        scrollView = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = WatchTheme.dpInt(context, 22f)
            setPadding(hPad, WatchTheme.dpInt(context, 26f), hPad, WatchTheme.dpInt(context, 36f))
        }
        scrollView.addView(contentCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(topDots, LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 28f)))
    }

    fun render(state: CockpitState) {
        contentCol.removeAllViews()
        val interactive = !state.busy

        contentCol.addView(TextView(context).apply {
            text = "车辆与设置"
            textSize = 14f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 8f))
        })

        // 1. Connected Vehicle Summary Card (actual vehicle model + license plate)
        val infoCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = WatchTheme.pillDrawable(context, WatchTheme.SURFACE_DARK, WatchTheme.BORDER_SUBTLE, 1f, 20f)
            val p = WatchTheme.dpInt(context, 12f)
            setPadding(p, WatchTheme.dpInt(context, 10f), p, WatchTheme.dpInt(context, 10f))
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(context).apply {
            text = state.vehicleName.ifBlank { "奇瑞风云" }
            textSize = 13f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val plateOrTail = when {
            state.licensePlate.isNotBlank() -> state.licensePlate
            state.vinLast4.isNotBlank() -> "尾号 ${state.vinLast4}"
            else -> ""
        }
        if (plateOrTail.isNotEmpty()) {
            titleRow.addView(TextView(context).apply {
                text = plateOrTail
                textSize = 10f
                typeface = WatchTheme.mediumTypeface
                setTextColor(WatchTheme.ELECTRIC_CYAN)
                maxLines = 1
                background = WatchTheme.pillDrawable(
                    context,
                    fillColor = WatchTheme.withAlpha(WatchTheme.ELECTRIC_CYAN, 0.14f),
                    strokeColor = WatchTheme.withAlpha(WatchTheme.ELECTRIC_CYAN, 0.4f),
                    strokeDp = 0.8f,
                    radiusDp = 8f,
                )
                val hp = WatchTheme.dpInt(context, 6f)
                val vp = WatchTheme.dpInt(context, 2f)
                setPadding(hp, vp, hp, vp)
            }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = WatchTheme.dpInt(context, 6f)
            })
        }
        infoCard.addView(titleRow)

        val metaLine = if (state.loggedIn) {
            buildString {
                if (state.platformLabel.isNotEmpty()) append(state.platformLabel)
                if (state.permissionsSummary.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append(state.permissionsSummary)
                }
            }
        } else {
            "未登录云端 · 蓝牙通道可离线控车"
        }
        infoCard.addView(TextView(context).apply {
            text = metaLine
            textSize = 10f
            setTextColor(if (state.loggedIn) WatchTheme.TEXT_SECONDARY else WatchTheme.AMBER_GOLD)
            setPadding(0, WatchTheme.dpInt(context, 3f), 0, 0)
        })
        if (state.loggedIn && state.reportTime != "未知") {
            infoCard.addView(TextView(context).apply {
                text = "最近同步 ${state.reportTime}"
                textSize = 9.5f
                setTextColor(WatchTheme.TEXT_SECONDARY)
                setPadding(0, WatchTheme.dpInt(context, 2f), 0, 0)
            })
        }
        contentCol.addView(infoCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 9f)
        })

        // 2. Enlarged Featured Bluetooth Digital Key Entry Card (includes Proximity status summary)
        val keyAccent = when {
            state.digitalKeyAuthenticated -> WatchTheme.SIGNAL_EMERALD
            state.digitalKeyBadge in setOf("已就绪", "静默扫描中", "连接中", "认证中") -> WatchTheme.ELECTRIC_CYAN
            state.digitalKeyBadge == "待授权" -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.AMBER_GOLD
        }
        val keyCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    WatchTheme.withAlpha(keyAccent, 0.22f),
                    WatchTheme.SURFACE_DARK,
                ),
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = WatchTheme.dp(context, 22f)
                setStroke(
                    WatchTheme.dpInt(context, 1.2f).coerceAtLeast(1),
                    WatchTheme.withAlpha(keyAccent, 0.55f),
                )
            }
            val p = WatchTheme.dpInt(context, 13f)
            setPadding(p, WatchTheme.dpInt(context, 12f), p, WatchTheme.dpInt(context, 12f))
            isClickable = true
            setOnClickListener {
                WatchHaptics.tap(context)
                onOpenDigitalKey?.invoke()
            }
        }
        val keyTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val keyDot = View(context).apply {
            background = WatchTheme.circleDrawable(context, keyAccent, 0, 0f)
        }
        keyTopRow.addView(keyDot, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 8f), WatchTheme.dpInt(context, 8f)).apply {
            marginEnd = WatchTheme.dpInt(context, 6f)
        })
        keyTopRow.addView(TextView(context).apply {
            text = "蓝牙数字钥匙"
            textSize = 13.5f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        keyTopRow.addView(TextView(context).apply {
            text = state.digitalKeyBadge
            textSize = 10f
            typeface = WatchTheme.boldTypeface
            setTextColor(keyAccent)
            background = WatchTheme.pillDrawable(
                context,
                fillColor = WatchTheme.withAlpha(keyAccent, 0.16f),
                strokeColor = WatchTheme.withAlpha(keyAccent, 0.45f),
                strokeDp = 0.8f,
                radiusDp = 10f,
            )
            val hp = WatchTheme.dpInt(context, 7f)
            val vp = WatchTheme.dpInt(context, 2f)
            setPadding(hp, vp, hp, vp)
        })
        keyCard.addView(keyTopRow)

        keyCard.addView(TextView(context).apply {
            text = when {
                state.digitalKeyAuthenticated -> "已连接车辆 · 控车蓝牙优先"
                state.digitalKeyBadge == "已就绪" || state.digitalKeyBadge == "静默扫描中" -> "后台静默扫描连接 · 点击管理"
                else -> "开通本表蓝牙钥匙与接近自动控车"
            }
            textSize = 10.5f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            setPadding(0, WatchTheme.dpInt(context, 5f), 0, WatchTheme.dpInt(context, 6f))
        })

        val proxEnabled = state.proximity.settings.enabled
        val proxRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        proxRow.addView(TextView(context).apply {
            text = if (proxEnabled) "接近自动控车：已开启" else "接近自动控车：未开启"
            textSize = 10f
            typeface = WatchTheme.mediumTypeface
            setTextColor(if (proxEnabled) WatchTheme.SIGNAL_EMERALD else WatchTheme.TEXT_SECONDARY)
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        proxRow.addView(TextView(context).apply {
            text = "设置 ›"
            textSize = 10.5f
            typeface = WatchTheme.boldTypeface
            setTextColor(keyAccent)
        })
        keyCard.addView(proxRow)

        contentCol.addView(keyCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 9f)
        })

        // 3. All 6 Official Fulwin A9L Paint Colors (2 rows × 3 swatches)
        val paintCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = WatchTheme.pillDrawable(context, WatchTheme.SURFACE_DARK, WatchTheme.BORDER_SUBTLE, 1f, 20f)
            val p = WatchTheme.dpInt(context, 12f)
            setPadding(p, WatchTheme.dpInt(context, 10f), p, WatchTheme.dpInt(context, 10f))
        }
        paintCard.addView(TextView(context).apply {
            text = "官方车色 · ${state.bodyColor.label}"
            textSize = 11.5f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 8f))
        })

        val colors = CarBodyColor.entries
        for (rowIdx in 0 until 2) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val slice = colors.subList(rowIdx * 3, minOf((rowIdx + 1) * 3, colors.size))
            slice.forEachIndexed { idx, color ->
                val selected = color == state.bodyColor
                val item = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setOnClickListener {
                        WatchHaptics.tick(context)
                        onColorSelect?.invoke(color)
                    }
                }
                val dot = View(context).apply {
                    background = WatchTheme.circleDrawable(
                        context,
                        fillColor = color.bodyHex,
                        strokeColor = if (selected) WatchTheme.ELECTRIC_CYAN else color.highlightHex,
                        strokeDp = if (selected) 2.2f else 1f,
                    )
                }
                val name = TextView(context).apply {
                    text = color.label
                    textSize = 9.5f
                    setTextColor(if (selected) WatchTheme.ELECTRIC_CYAN else WatchTheme.TEXT_SECONDARY)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, WatchTheme.dpInt(context, 3f), 0, 0)
                }
                item.addView(dot, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 26f), WatchTheme.dpInt(context, 26f)))
                item.addView(name, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                row.addView(item, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < slice.lastIndex) marginEnd = WatchTheme.dpInt(context, 4f)
                })
            }
            paintCard.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (rowIdx == 0) bottomMargin = WatchTheme.dpInt(context, 8f)
            })
        }
        contentCol.addView(paintCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 9f)
        })

        // 3.5 Primary-Page Hold-to-Execute Anti-Mistouch Toggle Card
        val holdCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = WatchTheme.pillDrawable(context, WatchTheme.SURFACE_DARK, WatchTheme.BORDER_SUBTLE, 1f, 20f)
            val p = WatchTheme.dpInt(context, 12f)
            setPadding(p, WatchTheme.dpInt(context, 10f), p, WatchTheme.dpInt(context, 10f))
        }
        holdCard.addView(TextView(context).apply {
            text = "一级页面防误触"
            textSize = 11.5f
            typeface = WatchTheme.mediumTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
        })
        holdCard.addView(TextView(context).apply {
            text = if (state.primaryHoldToExecute) {
                "已开启 · 主页/空调/充电主控需长按蓄力执行"
            } else {
                "已关闭 · 主页/空调/充电主控单击即可执行"
            }
            textSize = 9.5f
            setTextColor(WatchTheme.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 3f), 0, WatchTheme.dpInt(context, 7f))
        })
        holdCard.addView(
            HoldActionButton(context, isPill = true).apply {
                label = if (state.primaryHoldToExecute) "长按蓄力执行 · 开" else "长按蓄力执行 · 关"
                accentColor = if (state.primaryHoldToExecute) WatchTheme.SIGNAL_EMERALD else WatchTheme.TEXT_SECONDARY
                isActiveState = state.primaryHoldToExecute
                riskLevel = 1
                onTrigger = { onTogglePrimaryHold?.invoke(!state.primaryHoldToExecute) }
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 34f)),
        )
        contentCol.addView(holdCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 9f)
        })

        // 4. Cloud Account & Vehicle Actions
        val pillH = WatchTheme.dpInt(context, 34f)
        val gap = WatchTheme.dpInt(context, 6f)

        if (!state.loggedIn) {
            contentCol.addView(HoldActionButton(context, isPill = true).apply {
                label = "奇瑞账号登录"
                accentColor = WatchTheme.ELECTRIC_CYAN
                isActiveState = true
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onOpenLogin?.invoke() }
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 38f)))
        } else {
            contentCol.addView(HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.REFRESH
                label = "刷新车况与权限"
                accentColor = WatchTheme.ELECTRIC_CYAN
                isLoading = state.busy
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onRefreshSnapshot?.invoke() }
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH).apply { bottomMargin = gap })

            contentCol.addView(HoldActionButton(context, isPill = true).apply {
                label = "切换车辆"
                accentColor = WatchTheme.TEXT_PRIMARY
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onSwitchCar?.invoke() }
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH).apply { bottomMargin = gap })

            contentCol.addView(HoldActionButton(context, isPill = true).apply {
                label = "退出登录"
                accentColor = WatchTheme.THERMAL_CORAL
                isEnabled = interactive
                riskLevel = 1
                onTrigger = { onLogout?.invoke() }
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH))
        }
    }
}

/**
 * Circular OLED detail sheet for per-zone seat mode (vent/heat/off) and level (1–3档),
 * strictly gated by [VehicleCapabilities].
 */
class SeatDetailOverlay(context: Context) : FrameLayout(context) {
    private val titleView: TextView
    private val modeRow: LinearLayout
    private val levelRow: LinearLayout
    private val massageBtn: HoldActionButton
    private val closeBtn: HoldActionButton
    private var activeZone: SeatZone? = null
    private var currentCapabilities = VehicleCapabilities(false)
    private var currentSeat = SeatUiState()
    private var preferHeating = false
    private var interactive = true

    var onDispatchSeatAction: ((CloudAction.Seat) -> Unit)? = null
    var onDismiss: (() -> Unit)? = null

    init {
        setBackgroundColor(WatchTheme.PURE_BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = WatchTheme.dpInt(context, 22f)
            setPadding(pad, pad, pad, pad)
        }

        titleView = TextView(context).apply {
            textSize = 15f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, WatchTheme.dpInt(context, 8f))
        }

        modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        levelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        massageBtn = HoldActionButton(context, isPill = true).apply {
            riskLevel = 1
            visibility = View.GONE
        }

        closeBtn = HoldActionButton(context, isPill = true).apply {
            label = "返回"
            accentColor = WatchTheme.TEXT_SECONDARY
            riskLevel = 1
            onTrigger = { dismiss() }
        }

        col.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(modeRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 8f)
        })
        col.addView(levelRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = WatchTheme.dpInt(context, 10f)
        })
        col.addView(massageBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 132f), WatchTheme.dpInt(context, 34f)).apply {
            bottomMargin = WatchTheme.dpInt(context, 8f)
        })
        col.addView(closeBtn, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 92f), WatchTheme.dpInt(context, 32f)))

        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(
        zone: SeatZone,
        state: SeatUiState,
        capabilities: VehicleCapabilities,
        canInteract: Boolean,
        preferHeatingDefault: Boolean = false,
    ) {
        activeZone = zone
        currentSeat = state
        currentCapabilities = capabilities
        preferHeating = preferHeatingDefault
        interactive = canInteract
        titleView.text = when (zone) {
            SeatZone.DRIVER -> "主驾座椅"
            SeatZone.PASSENGER -> "副驾座椅"
            SeatZone.REAR_LEFT -> "二排左座"
            SeatZone.REAR_RIGHT -> "二排右座"
        }
        renderSheet()
        visibility = View.VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(150L).start()
    }

    private fun renderSheet() {
        modeRow.removeAllViews()
        levelRow.removeAllViews()
        val zone = activeZone ?: return
        val caps = currentCapabilities
        val canVent = caps.canVent(zone)
        val canHeat = caps.canHeat(zone)
        val offAction = caps.seatOffAction(zone, currentSeat.mode)
        val gap = WatchTheme.dpInt(context, 6f)

        val modeButtons = buildList<Triple<String, Int, CloudAction.Seat>> {
            if (preferHeating) {
                if (canHeat) add(Triple("加热", WatchTheme.THERMAL_CORAL, CloudAction.Seat(zone, SeatMode.HEAT, currentSeat.level.coerceIn(1, 3))))
                if (canVent) add(Triple("通风", WatchTheme.ELECTRIC_CYAN, CloudAction.Seat(zone, SeatMode.VENT, currentSeat.level.coerceIn(1, 3))))
            } else {
                if (canVent) add(Triple("通风", WatchTheme.ELECTRIC_CYAN, CloudAction.Seat(zone, SeatMode.VENT, currentSeat.level.coerceIn(1, 3))))
                if (canHeat) add(Triple("加热", WatchTheme.THERMAL_CORAL, CloudAction.Seat(zone, SeatMode.HEAT, currentSeat.level.coerceIn(1, 3))))
            }
            if (offAction != null) {
                add(Triple("关闭", WatchTheme.TEXT_SECONDARY, offAction))
            } else {
                if (canVent) add(Triple("关通风", WatchTheme.TEXT_SECONDARY, CloudAction.Seat(zone, SeatMode.VENT, 0)))
                if (canHeat) add(Triple("关加热", WatchTheme.TEXT_SECONDARY, CloudAction.Seat(zone, SeatMode.HEAT, 0)))
            }
        }
        modeButtons.forEachIndexed { idx, (label, accent, action) ->
            val btn = HoldActionButton(context, isPill = true).apply {
                this.label = label
                accentColor = accent
                isActiveState = action.level > 0 && currentSeat.mode == action.mode
                isEnabled = interactive
                riskLevel = 1
                onTrigger = {
                    onDispatchSeatAction?.invoke(action)
                }
            }
            modeRow.addView(btn, LinearLayout.LayoutParams(0, WatchTheme.dpInt(context, 32f), 1f).apply {
                if (idx < modeButtons.lastIndex) marginEnd = gap
            })
        }

        val activeModeForLevel = when {
            currentSeat.mode == SeatMode.VENT && canVent -> SeatMode.VENT
            currentSeat.mode == SeatMode.HEAT && canHeat -> SeatMode.HEAT
            preferHeating && canHeat -> SeatMode.HEAT
            canVent -> SeatMode.VENT
            canHeat -> SeatMode.HEAT
            else -> null
        }
        val levelAccent = if (activeModeForLevel == SeatMode.HEAT) WatchTheme.THERMAL_CORAL else WatchTheme.ELECTRIC_CYAN
        listOf(1, 2, 3).forEachIndexed { idx, lvl ->
            val btn = HoldActionButton(context, isPill = true).apply {
                label = "${lvl}档"
                accentColor = levelAccent
                isActiveState = currentSeat.mode != SeatMode.OFF && currentSeat.level == lvl
                isEnabled = interactive && activeModeForLevel != null
                staleDimmed = activeModeForLevel == null
                riskLevel = 1
                onTrigger = {
                    if (activeModeForLevel != null) {
                        onDispatchSeatAction?.invoke(CloudAction.Seat(zone, activeModeForLevel, lvl))
                    }
                }
            }
            levelRow.addView(btn, LinearLayout.LayoutParams(0, WatchTheme.dpInt(context, 34f), 1f).apply {
                if (idx < 2) marginEnd = gap
            })
        }

        massageBtn.visibility = if (caps.canSeatMassage) View.VISIBLE else View.GONE
    }

    fun dismiss() {
        if (visibility != View.VISIBLE) return
        visibility = View.GONE
        activeZone = null
        onDismiss?.invoke()
    }

    fun isShowing(): Boolean = visibility == View.VISIBLE
}
