package io.github.yigui.fulwin.wristlink

import java.text.NumberFormat
import java.util.Locale

enum class CarBodyColor(val id: String, val label: String, val bodyHex: Int, val highlightHex: Int) {
    BASALT_GRAY("basalt_gray", "玄武灰", 0xFF474C54.toInt(), 0xFF848B97.toInt()),
    OBSIDIAN_BLACK("obsidian_black", "墨石黑", 0xFF202126.toInt(), 0xFF51545F.toInt()),
    AURORA_GREEN("aurora_green", "极光绿", 0xFF365D53.toInt(), 0xFF759689.toInt()),
    STAR_SILVER("star_silver", "星瀚银", 0xFF9EA6AE.toInt(), 0xFFD9E0E5.toInt()),
    CHERRY_RED("cherry_red", "车厘子红", 0xFF761C33.toInt(), 0xFFB44C61.toInt()),
    ROYAL_PURPLE("royal_purple", "云烟紫", 0xFF5A5268.toInt(), 0xFF938AA2.toInt())
}

data class CloudCar(
    val vin: String,
    val label: String,
    val modelName: String,
    val platform: Int,
    val supportControl: Boolean,
    val hasBleConfig: Boolean,
    val dkType: String? = null,
    val dkVersion: String? = null,
    val bleMac: String? = null,
    val hostName: String? = null,
    val seriesName: String = "",
    val licensePlate: String = ""
) {
    val displayModelName: String
        get() = seriesName.takeIf { it.isNotBlank() }
            ?: label.substringBefore(" · ").takeIf { it.isNotBlank() && it != "授权车辆" }
            ?: modelName

    val displayPlateOrVin: String
        get() = licensePlate.takeIf { it.isNotBlank() } ?: "尾号 ${vin.takeLast(4)}"

    override fun toString(): String =
        "CloudCar(vin=••••${vin.takeLast(4)}, model=$displayModelName, platform=$platform, hasBleConfig=$hasBleConfig)"
}

enum class SeatZone(internal val wirePrefix: String, internal val label: String, internal val rear: Boolean) {
    DRIVER("m", "主驾", false),
    PASSENGER("p", "副驾", false),
    REAR_LEFT("bl", "左后座", true),
    REAR_RIGHT("br", "右后座", true)
}

enum class SeatMode { OFF, VENT, HEAT }

@ConsistentCopyVisibility
data class VehicleCapabilities internal constructor(
    val supportControl: Boolean,
    val canFindCar: Boolean = false,
    val canLock: Boolean = false,
    val canUnlock: Boolean = false,
    val canAirControl: Boolean = false,
    val canAirTemp: Boolean = false,
    val canRapidCool: Boolean = false,
    val canRapidHeat: Boolean = false,
    val canFrontSeatHeat: Boolean = false,
    val canFrontSeatVent: Boolean = false,
    val canRearSeatHeat: Boolean = false,
    val canRearSeatVent: Boolean = false,
    val canSeatMassage: Boolean = false,
    val canWindowClose: Boolean = false,
    val canWindowOpen: Boolean = false,
    val canWindowVent: Boolean = false,
    val canSunroof: Boolean = false,
    val canTailgate: Boolean = false,
    val canMirrorFold: Boolean = false,
    val canSpoiler: Boolean = false,
    val canChargeStartStop: Boolean = false,
    val canChargeLimit: Boolean = false,
    val canSteeringWheelHeat: Boolean = false,
    val canSentryMode: Boolean = false,
    val canChargeSchedule: Boolean = false,
    val permissionsValid: Boolean = false,
    val declaredCount: Int = 0,
    val permissionSummary: String = "权限未知",
    val rawPermissionCodes: Set<String> = emptySet(),
    internal val heatZones: Set<SeatZone> = emptySet(),
    internal val ventZones: Set<SeatZone> = emptySet(),
    private val sunroofModes: Set<String> = emptySet(),
    private val tailgateModes: Set<Boolean> = emptySet(),
    private val canCombineSeatModes: Boolean = false
) {
    val hasClimatePage get() = canAirControl || canRapidCool || canRapidHeat || hasSeats
    val hasBodyPage get() = canWindowClose || canWindowOpen || canWindowVent || canSunroof || canTailgate || canMirrorFold || canSpoiler || canSentryMode
    val hasSeats get() = canFrontSeatHeat || canFrontSeatVent || canRearSeatHeat || canRearSeatVent || canSeatMassage || canSteeringWheelHeat

    fun canHeat(zone: SeatZone): Boolean = zone in heatZones
    fun canVent(zone: SeatZone): Boolean = zone in ventZones
    fun canControlSeat(zone: SeatZone): Boolean = canHeat(zone) || canVent(zone)
    fun supportedSunroofModes(): Set<String> = sunroofModes
    fun supportedTailgateModes(): Set<Boolean> = tailgateModes

    fun seatOffAction(zone: SeatZone, currentMode: SeatMode): CloudAction.Seat? {
        val mode = when {
            canCombineSeatModes -> SeatMode.OFF
            currentMode != SeatMode.OFF -> currentMode
            canHeat(zone) && !canVent(zone) -> SeatMode.HEAT
            canVent(zone) && !canHeat(zone) -> SeatMode.VENT
            else -> return null
        }
        return CloudAction.Seat(zone, mode, 0).takeIf(::supports)
    }

    /** Checks an individual operation when a module contains several controls. */
    fun supports(action: CloudAction): Boolean = supportControl && when (action) {
        CloudAction.FindCar -> canFindCar
        CloudAction.Lock -> canLock
        CloudAction.Unlock -> canUnlock
        is CloudAction.AirOn -> canAirControl && (canAirTemp || action.temperatureC == 24f)
        CloudAction.AirOff -> canAirControl
        is CloudAction.RapidCool -> canRapidCool
        is CloudAction.RapidHeat -> canRapidHeat
        CloudAction.WindowClose -> canWindowClose
        CloudAction.WindowOpen -> canWindowOpen
        CloudAction.WindowVent -> canWindowVent
        is CloudAction.Sunroof -> action.mode in sunroofModes
        is CloudAction.Tailgate -> action.open in tailgateModes
        is CloudAction.Seat -> when (action.mode) {
            SeatMode.HEAT -> action.zone in heatZones
            SeatMode.VENT -> action.zone in ventZones
            SeatMode.OFF -> {
                val heat = action.zone in heatZones
                val vent = action.zone in ventZones
                if (canCombineSeatModes) heat || vent else heat != vent
            }
        }
        is CloudAction.SteeringWheelHeat -> canSteeringWheelHeat
        is CloudAction.SentryMode -> canSentryMode
        is CloudAction.ChargeSchedule -> canChargeSchedule
        is CloudAction.ChargeStartStop -> canChargeStartStop
        is CloudAction.ChargeLimit -> canChargeLimit
    }
}

data class SeatStatus(val mode: SeatMode, val level: Int)

data class ChargePlanStatus(
    val enabled: Boolean?,
    val startMinute: Int?,
    val durationMinutes: Int?,
    val repeatDays: List<Int>?,
    val targetSoc: Int?
)

data class VehicleStatus(
    val locked: Boolean? = null,
    val driverDoorOpen: Boolean? = null,
    val passengerDoorOpen: Boolean? = null,
    val rearLeftDoorOpen: Boolean? = null,
    val rearRightDoorOpen: Boolean? = null,
    val trunkOpen: Boolean? = null,
    val hoodOpen: Boolean? = null,
    val sunroofOpen: Boolean? = null,
    val anyWindowOpen: Boolean? = null,
    val acRunning: Boolean? = null,
    val acTargetTempC: Double? = null,
    val charging: Boolean? = null,
    val chargePowerKw: Double? = null,
    val chargeRemainMinutes: Int? = null,
    val chargeLimitPercent: Int? = null,
    val sentryMode: Boolean? = null,
    val steeringWheelHeat: Boolean? = null,
    val seats: Map<SeatZone, SeatStatus> = emptyMap(),
    val rapidCool: Boolean? = null,
    val rapidHeat: Boolean? = null,
    val chargeScheduleEnabled: Boolean? = null,
    val chargePlans: List<ChargePlanStatus>? = null,
    val frontLeftWindowOpen: Boolean? = null,
    val frontRightWindowOpen: Boolean? = null,
    val rearLeftWindowOpen: Boolean? = null,
    val rearRightWindowOpen: Boolean? = null
) {
    val hasOpenAlert get() = driverDoorOpen == true || passengerDoorOpen == true ||
        rearLeftDoorOpen == true || rearRightDoorOpen == true || trunkOpen == true ||
        hoodOpen == true || sunroofOpen == true || anyWindowOpen == true
}

data class WheelTyre(val pressureBar: Float? = null, val warning: Boolean? = null, val lowPressure: Boolean? = null)

data class TyreTelemetry(
    val fl: WheelTyre = WheelTyre(),
    val fr: WheelTyre = WheelTyre(),
    val rl: WheelTyre = WheelTyre(),
    val rr: WheelTyre = WheelTyre(),
    val anyWarning: Boolean? = null
)

data class CloudSnapshot(
    val batteryPercent: Double?,
    val electricRangeKm: Double?,
    val fuelPercent: Double?,
    val fuelRangeKm: Double?,
    val totalRangeKm: Double?,
    val cabinTempC: Double?,
    val outsideTempC: Double?,
    val reportTime: String,
    val reportEpochMs: Long?,
    val permissions: String,
    val capabilities: VehicleCapabilities,
    val status: VehicleStatus,
    val platformLabel: String,
    val tyreWarning: Boolean?,
    val tyres: TyreTelemetry = TyreTelemetry()
) {
    val battery get() = formatMetric(batteryPercent, "%")
    val range get() = formatMetric(electricRangeKm, " km")
    val fuel get() = fuelPercent?.let { formatMetric(it, "%") } ?: formatMetric(fuelRangeKm, " km")
    val totalRange get() = formatMetric(totalRangeKm, " km")
    val cabinTemp get() = formatMetric(cabinTempC, "°C")
    val hasDualEnergy get() = fuelPercent != null || fuelRangeKm != null
}

sealed class CloudAction(val label: String, val riskLevel: Int) {
    data object FindCar : CloudAction("鸣笛闪灯寻车", 1)
    data object Lock : CloudAction("锁车", 1)
    data object Unlock : CloudAction("解锁", 3)
    data class AirOn(val temperatureC: Float = 24f, val minutes: Int = 10) :
        CloudAction("开启空调", 1)
    data object AirOff : CloudAction("关闭空调", 1)
    data class RapidCool(val enabled: Boolean) : CloudAction(if (enabled) "一键降温" else "关闭一键降温", 1)
    data class RapidHeat(val enabled: Boolean) : CloudAction(if (enabled) "一键升温" else "关闭一键升温", 1)
    data object WindowClose : CloudAction("关闭车窗", 2)
    data object WindowOpen : CloudAction("打开车窗", 2)
    data object WindowVent : CloudAction("车窗通风", 2)
    data class Tailgate(val open: Boolean) : CloudAction(if (open) "开启尾门" else "关闭尾门", 2)
    data class Sunroof(val mode: String) : CloudAction(
        when (mode) { "close" -> "关闭天窗"; "vent" -> "天窗通风"; "open" -> "开启天窗"; else -> "天窗" },
        2
    )
    data class Seat(val zone: SeatZone, val mode: SeatMode, val level: Int) : CloudAction(
        zone.label + when (mode) {
            SeatMode.OFF -> "关闭座椅功能"
            SeatMode.VENT -> if (level == 0) "关闭座椅通风" else "座椅通风"
            SeatMode.HEAT -> if (level == 0) "关闭座椅加热" else "座椅加热"
        },
        1
    )
    data class SteeringWheelHeat(val enabled: Boolean) : CloudAction(if (enabled) "开启方向盘加热" else "关闭方向盘加热", 1)
    data class SentryMode(val enabled: Boolean) : CloudAction(if (enabled) "开启哨兵模式" else "关闭哨兵模式", 1)
    data class ChargeSchedule(
        val enabled: Boolean, val startMinute: Int, val durationMinutes: Int,
        val repeatDays: List<Int>, val targetSoc: Int = 90
    ) : CloudAction(if (enabled) "设置预约充电" else "关闭预约充电", 1)
    data class ChargeStartStop(val start: Boolean) : CloudAction(if (start) "开始充电" else "停止充电", 2)
    data class ChargeLimit(val soc: Int) : CloudAction("设置充电上限", 1)
}

private fun formatMetric(number: Double?, unit: String): String {
    if (number == null) return "—"
    val format = NumberFormat.getNumberInstance(Locale.CHINA).apply { maximumFractionDigits = 1 }
    return format.format(number) + unit
}
