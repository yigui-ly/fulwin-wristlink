package io.github.yigui.fulwin.wristlink.ui

import io.github.yigui.fulwin.wristlink.CarBodyColor
import io.github.yigui.fulwin.wristlink.ProximityRuntimeState
import io.github.yigui.fulwin.wristlink.SeatMode
import io.github.yigui.fulwin.wristlink.SeatZone
import io.github.yigui.fulwin.wristlink.TyreTelemetry
import io.github.yigui.fulwin.wristlink.VehicleCapabilities

enum class ConnectionChannel(val label: String) {
    BLE("BLE"),
    CLOUD_4G("4G"),
    OFFLINE("离线"),
    DEMO("演示"),
}

data class SeatUiState(
    val mode: SeatMode = SeatMode.OFF,
    val level: Int = 2,      // 1..3
    val massage: Boolean = false,
)

/**
 * Unified UI state for the Fulwin A9L Watch Cockpit, projected from real [CloudSnapshot]
 * and [VehicleCapabilities] returned by the vehicle/cloud platform.
 *
 * Nullable telemetry fields represent metrics not reported by the vehicle (rendered as "—").
 */
data class CockpitState(
    val vehicleName: String = "风云 A9L",
    val licensePlate: String = "",
    val vinLast4: String = "",
    val loggedIn: Boolean = false,
    val bleCanControl: Boolean = false,
    val platform: Int = -1,
    val platformLabel: String = "",
    val channel: ConnectionChannel = ConnectionChannel.CLOUD_4G,
    val bodyColor: CarBodyColor = CarBodyColor.BASALT_GRAY,
    val busy: Boolean = false,
    val pending: Boolean = false,
    val autoPolling: Boolean = false,
    val hasSnapshot: Boolean = false,
    val permissionsSummary: String = "权限未知",
    val reportTime: String = "未知",
    val reportEpochMs: Long? = null,
    val capabilities: VehicleCapabilities = VehicleCapabilities(false),
    // Dual energy (PHEV or pure EV)
    val evPercent: Int? = null,
    val evRangeKm: Int? = null,
    val fuelPercent: Int? = null,
    val fuelRangeKm: Int? = null,
    val totalRangeKm: Int? = null,
    val hasDualEnergy: Boolean = false,
    val cabinTempC: Float? = null,
    // Security & body
    val locked: Boolean? = null,
    val trunkOpen: Boolean? = null,
    val hoodOpen: Boolean? = null,
    val sunroofOpen: Boolean? = null,
    val windowsOpen: Boolean? = null,
    val lastWindowMode: String? = null, // "open" | "vent" | "close" | null
    val sentryMode: Boolean = false,
    val mirrorsFolded: Boolean = false,
    val spoilerLevel: Int = 0,
    // Individual door states for full-screen top-down diagnostic view
    val driverDoorOpen: Boolean? = null,
    val passengerDoorOpen: Boolean? = null,
    val rearLeftDoorOpen: Boolean? = null,
    val rearRightDoorOpen: Boolean? = null,
    val tyres: TyreTelemetry = TyreTelemetry(),
    // Climate, seats & steering wheel
    val acRunning: Boolean? = null,
    val targetTempC: Float = 24.0f,
    val rapidMode: String? = null, // "cool" | "heat" | null
    val steeringWheelHeat: Boolean = false,
    val seats: Map<SeatZone, SeatUiState> = mapOf(
        SeatZone.DRIVER to SeatUiState(),
        SeatZone.PASSENGER to SeatUiState(),
        SeatZone.REAR_LEFT to SeatUiState(),
        SeatZone.REAR_RIGHT to SeatUiState(),
    ),
    // Charging & Schedule
    val charging: Boolean? = null,
    val chargePowerKw: Float? = null,
    val chargeRemainMinutes: Int? = null,
    val chargeLimitPercent: Int? = null,
    val chargeScheduleEnabled: Boolean = false,
    val chargeScheduleWindow: String = "23:00 - 07:00",
    val chargeScheduleCycle: String = "每天",
    // Vehicle BLE config presence from cloud profile & local digital key summary
    val hasBleConfig: Boolean = false,
    val digitalKeyBadge: String = "未探测",
    val digitalKeyAuthenticated: Boolean = false,
    val primaryHoldToExecute: Boolean = true,
    val proximity: ProximityRuntimeState = ProximityRuntimeState(),
) {
    val controlsInteractive: Boolean get() = !busy && !pending
    val bleControlsInteractive: Boolean get() = !pending
    val effectiveTotalRangeKm: Int?
        get() = totalRangeKm ?: when {
            evRangeKm != null && fuelRangeKm != null -> evRangeKm + fuelRangeKm
            !hasDualEnergy -> evRangeKm
            else -> null
        }
    val anyDoorOpen: Boolean
        get() = driverDoorOpen == true || passengerDoorOpen == true ||
            rearLeftDoorOpen == true || rearRightDoorOpen == true
    val hasOpenAlert: Boolean
        get() = anyDoorOpen || trunkOpen == true || hoodOpen == true ||
            sunroofOpen == true || windowsOpen == true || tyres.anyWarning == true
    val preferHeating: Boolean get() = targetTempC >= 26.0f || (cabinTempC != null && cabinTempC <= 18.0f)
    val isHeating: Boolean get() = acRunning == true && (rapidMode == "heat" || targetTempC >= 26.0f)
    val isCooling: Boolean get() = acRunning == true && !isHeating
    val reportShortTime: String
        get() = if (reportTime.length >= 16 && reportTime[10] == ' ') reportTime.substring(11, 16) else "未同步"
    val isStale: Boolean
        get() = reportEpochMs != null && (System.currentTimeMillis() - reportEpochMs) > 30L * 60L * 1000L
}
