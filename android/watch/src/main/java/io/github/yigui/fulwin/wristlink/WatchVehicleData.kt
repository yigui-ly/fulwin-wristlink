package io.github.yigui.fulwin.wristlink

import io.github.cheryvehiclesdk.CheryFeatures
import io.github.cheryvehiclesdk.ControlCatalog
import io.github.cheryvehiclesdk.STSPFeatures
import io.github.cheryvehiclesdk.VehicleEnergy
import io.github.cheryvehiclesdk.VehicleHealth
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject

private val nativeCommands by lazy { ControlCatalog.all() }
private val stspFeatures by lazy { STSPFeatures.catalog().getJSONObject("features") }
private val roofModes = setOf("close", "vent", "open")

internal val seatHeatKeys = mapOf(
    SeatZone.DRIVER to "dSeatHeatingState",
    SeatZone.PASSENGER to "pSeatHeatingState",
    SeatZone.REAR_LEFT to "lSeatHeatingState2",
    SeatZone.REAR_RIGHT to "rSeatHeatingState2",
)
internal val seatVentKeys = mapOf(
    SeatZone.DRIVER to "dSeatVentilateState",
    SeatZone.PASSENGER to "pSeatVentilateState",
    SeatZone.REAR_LEFT to "lSeatVentilateState2",
    SeatZone.REAR_RIGHT to "rSeatVentilateState2",
)

internal fun JSONObject.declaresRemoteControl(): Boolean =
    opt("supportControl") in listOf(true, "true", 1, "1")

internal fun vehicleCapabilities(
    row: JSONObject,
    raw: Any?,
    failureMessage: String? = null,
    state: JSONObject? = null
): VehicleCapabilities {
    // The SDK profile parser accepts alphanumeric STSP codes. Two documented wire codes
    // contain underscores. Validate those exact entries separately before profiling the rest.
    val funs = (raw as? JSONObject)?.optJSONArray("funs")
    val extensionCodes = mutableSetOf<String>()
    val standardFuns = JSONArray()
    var duplicates = false
    if (row.optInt("platform", -1) == 2 && funs != null && funs.length() in 1..4096) {
        for (index in 0 until funs.length()) {
            val item = funs.opt(index)
            val code = (item as? JSONObject)?.opt("cmdCode") as? String
            if (code == "STEERING_WHEEL_HEATING" || code == "REMOTE_SENTINE_MODE") {
                if (!extensionCodes.add(code)) duplicates = true
            } else standardFuns.put(item)
        }
    }
    val extended = extensionCodes.isNotEmpty() && !duplicates
    val profile = CheryFeatures.profile(row, if (extended) JSONObject().put("funs", standardFuns) else raw)
    val platform = profile.optInt("platform", -1)
    val stsp = platform == 2
    val list = if (stsp) (raw as? JSONObject)?.optJSONArray("funs") else raw as? JSONArray
    val count = list?.length() ?: 0
    val valid = profile.getBoolean("permissions_valid") || (extended && standardFuns.length() == 0)
    val summary = when {
        failureMessage != null -> "未取得权限 · $failureMessage"
        list == null -> "权限未知"
        count == 0 -> "未返回权限项"
        valid -> "服务列出 $count 项"
        else -> "权限格式待确认"
    }
    val codes = if (valid && list != null) {
        Collections.unmodifiableSet((0 until count).mapTo(linkedSetOf()) { i ->
            val item = list.getJSONObject(i)
            if (stsp) item.getString("cmdCode") else {
                val id = item.get("id")
                if (id is Number) id.toLong().toString() else id.toString()
            }
        })
    } else emptySet()
    val remote = row.declaresRemoteControl()
    if (!remote || platform !in 0..2) {
        return VehicleCapabilities(remote, permissionsValid = valid, declaredCount = count,
            permissionSummary = summary, rawPermissionCodes = codes)
    }

    // Legacy code is optional. An exact command identifier is evidence when present.
    // On real NTSP vehicles (platform=0), /permissions often returns V_C_* menu/status codes
    // instead of SDK command names while supportControl=true indicates remote control availability.
    val nativeCodes = if (!stsp && valid && list != null) (0 until count).mapNotNull {
        list.getJSONObject(it).opt("code") as? String
    }.toSet() else emptySet()
    val ntspMenuCatalog = platform == 0 && valid && nativeCodes.isNotEmpty() &&
        nativeCodes.all { it.startsWith("V_C_") }
    fun hasAnyMenuCode(vararg menuCodes: String): Boolean =
        ntspMenuCatalog && menuCodes.any { it in nativeCodes }
    fun ntspControl(vcCodes: List<String>, legacyIds: List<String> = emptyList()): Boolean =
        platform == 0 && valid && (vcCodes.any { it in nativeCodes } || legacyIds.any { it in codes })
    fun declared(nativeCode: String, vararg stspCodes: String): Boolean =
        if (stsp) stspCodes.any { it in codes } else nativeCode in nativeCodes
    val fallback = !valid && failureMessage == null
    val airType = row.optString("airType")
    val airDeclared = declared("air", "1010", "AutoAirConditioner") ||
        ntspControl(listOf("V_C_20601", "V_C_20602", "V_C_206"), listOf("20601", "20602", "206")) ||
        hasAnyMenuCode("V_C_20206", "V_C_30206")
    val air = nativeCommands.has("air") && (!stsp || airType in setOf("", "0", "null")) &&
        (airDeclared || fallback)
    val window = nativeCommands.has("window")
    val lock = nativeCommands.has("lock")

    val features = profile.getJSONObject("features")
    fun bodyFeature(name: String, route: String): JSONObject? = features.getJSONObject(name).takeIf {
        nativeCommands.has(route) && it.optBoolean("remote_sdk_supported")
    }
    fun JSONObject.hasAction(mode: String): Boolean {
        val actions = getJSONObject("remote_actions")
        // An explicit subset takes precedence over the family entry.
        return if (actions.keys().asSequence().any { actions.optBoolean(it) }) actions.optBoolean(mode)
            else optBoolean("remote_listed")
    }
    val tailgate = bodyFeature("electric_tailgate", "tailgate")
    val tailgateModes = listOf(false, true).filterTo(linkedSetOf()) { open ->
        tailgate?.hasAction(if (open) "open" else "close") == true || (
            nativeCommands.has("tailgate") && (
                ntspControl(
                    if (open) listOf("V_C_20701") else listOf("V_C_20702"),
                    if (open) listOf("20701") else listOf("20702"),
                ) || hasAnyMenuCode("V_C_20207", "V_C_30207")
            )
        )
    }
    val sunroof = bodyFeature("sunroof", "sunroof")
    val roofType = profile.getJSONObject("vehicle_configuration").optString("sunroof_type")
    val sunroofModes = if (stsp && roofType == "1") emptySet()
        else roofModes.filterTo(linkedSetOf()) { sunroof?.hasAction(it) == true }

    // Per-zone seat capability gating:
    // - Explicit P0 NTSP control codes (21301/21302/21305/21306 heat; 21303/21304 front vent) & STSP codes.
    // - For NTSP menu catalogs without granular 213xx codes, infer front/rear heat and front vent
    //   when telemetry reports a valid 0..3 level, but NEVER infer rear seat ventilation from
    //   placeholder telemetry keys (A9L reports lSeatVentilateState2/rSeatVentilateState2 = "0" without hardware).
    val ntspHeatCodes = mapOf(
        SeatZone.DRIVER to ("V_C_21301" to "21301"),
        SeatZone.PASSENGER to ("V_C_21302" to "21302"),
        SeatZone.REAR_LEFT to ("V_C_21305" to "21305"),
        SeatZone.REAR_RIGHT to ("V_C_21306" to "21306"),
    )
    val ntspVentCodes = mapOf(
        SeatZone.DRIVER to ("V_C_21303" to "21303"),
        SeatZone.PASSENGER to ("V_C_21304" to "21304"),
    )
    val stspHeatCodes = mapOf(SeatZone.DRIVER to "LEFTHEAT", SeatZone.PASSENGER to "RIGHTHEAT",
        SeatZone.REAR_LEFT to "BACKLEFTHEAT", SeatZone.REAR_RIGHT to "BACKRIGHTHEAT")
    val stspVentCodes = mapOf(SeatZone.DRIVER to "LEFTBLOW", SeatZone.PASSENGER to "RIGHTBLOW")
    fun zones(
        fieldSuffix: String,
        ntspMap: Map<SeatZone, Pair<String, String>>,
        stspCodes: Map<SeatZone, String>,
        stateKeys: Map<SeatZone, String>,
        allowRearTelemetryInference: Boolean,
    ): Set<SeatZone> =
        if (!nativeCommands.has("seat")) emptySet() else SeatZone.entries.filterTo(linkedSetOf()) { zone ->
            val ntspPair = ntspMap[zone]
            declared(zone.wirePrefix + fieldSuffix, stspCodes[zone].orEmpty()) ||
                (ntspPair != null && ntspControl(listOf(ntspPair.first), listOf(ntspPair.second))) ||
                (
                    ntspMenuCatalog && state != null &&
                        (allowRearTelemetryInference || !zone.rear) &&
                        stateKeys[zone]?.let { state.integer(3, it) != null } == true
                )
        }
    val heat = zones("SeatHeating", ntspHeatCodes, stspHeatCodes, seatHeatKeys, allowRearTelemetryInference = true)
    val vent = zones("SeatAiry", ntspVentCodes, stspVentCodes, seatVentKeys, allowRearTelemetryInference = false)

    val ntspLock = hasAnyMenuCode("V_C_10205", "V_C_20205", "V_C_30205")
    val ntspWindow = hasAnyMenuCode("V_C_20208", "V_C_30208")
    val ntspCharge = hasAnyMenuCode("V_C_10211", "V_C_10212", "V_C_10213")

    return VehicleCapabilities(
        supportControl = remote,
        canFindCar = nativeCommands.has("find_car") && (
            declared("find_car", "00625", "FindCar") ||
                ntspControl(listOf("V_C_20401", "V_C_204"), listOf("20401", "204")) ||
                ntspMenuCatalog || fallback
        ),
        canLock = lock && (
            declared("lock", "00623", "Fortification") ||
                ntspControl(listOf("V_C_20503", "V_C_205"), listOf("20503")) ||
                ntspLock
        ),
        canUnlock = lock && (
            declared("unlock", "00623", "Fortification") ||
                ntspControl(listOf("V_C_20501", "V_C_205"), listOf("20501")) ||
                ntspLock
        ),
        canAirControl = air,
        canAirTemp = air && airDeclared,
        canRapidCool = when (platform) {
            0 -> nativeCommands.has("cooling_control") && (
                declared("cooling_control") ||
                    ntspControl(listOf("V_C_50602", "V_C_506"), listOf("50602", "506")) ||
                    (ntspMenuCatalog && airDeclared)
            )
            2 -> stspFeatures.has("rapid_cool") && declared("rapid_cool", "quickCoolDown")
            else -> false
        },
        canRapidHeat = when (platform) {
            0 -> nativeCommands.has("heating_control") && (
                declared("heating_control") ||
                    ntspControl(listOf("V_C_50502", "V_C_505"), listOf("50502", "505")) ||
                    (ntspMenuCatalog && airDeclared)
            )
            2 -> stspFeatures.has("rapid_heat") && declared("rapid_heat", "quickWarmUp")
            else -> false
        },
        canFrontSeatHeat = heat.any { !it.rear },
        canFrontSeatVent = vent.any { !it.rear },
        canRearSeatHeat = heat.any { it.rear },
        canRearSeatVent = vent.any { it.rear },
        canWindowClose = window && (
            declared("window_close", "00715") ||
                ntspControl(listOf("V_C_20803", "V_C_208"), listOf("20803")) ||
                ntspWindow
        ),
        canWindowOpen = window && (
            declared("window_open", "00715") ||
                ntspControl(listOf("V_C_20801", "V_C_208"), listOf("20801")) ||
                ntspWindow
        ),
        canWindowVent = window && (
            declared("window_vent", "00715") ||
                ntspControl(listOf("V_C_20802", "V_C_208"), listOf("20802")) ||
                ntspWindow
        ),
        canSunroof = sunroofModes.isNotEmpty(),
        canTailgate = tailgateModes.isNotEmpty(),
        canChargeStartStop = platform != 1 && nativeCommands.has("charge_start_stop_control") &&
            (declared("charge_start_stop_control", "00749") || ntspCharge),
        canChargeLimit = when (platform) {
            0 -> nativeCommands.has("charge_depth_control") && (declared("charge_depth_control") || ntspCharge)
            2 -> stspFeatures.has("charge_limit") && declared("charge_limit", "00784")
            else -> false
        },
        canSteeringWheelHeat = platform != 1 && nativeCommands.has("steering_wheel_control") && (
            declared("steering_wheel_control", "STEERING_WHEEL_HEATING") ||
                ntspControl(listOf("V_C_20081", "V_C_20082", "V_C_2008"), listOf("20081", "20082", "2008")) ||
                (ntspMenuCatalog && state != null &&
                    (state.flag("steeringWheelState") != null || state.flag("steeringWheelHeat") != null))
        ),
        canSentryMode = when (platform) {
            0 -> nativeCommands.has("sentinel_mode") &&
                (declared("sentinel_mode") || (ntspMenuCatalog && state != null &&
                    (state.flag("sentinelMode") != null || state.flag("sentryMode") != null)))
            2 -> stspFeatures.has("sentinel_mode") && declared("sentinel_mode", "REMOTE_SENTINE_MODE")
            else -> false
        },
        canChargeSchedule = when (platform) {
            0 -> nativeCommands.has("charge_appoint_control") && (declared("charge_appoint_control") || ntspCharge)
            2 -> stspFeatures.has("charge_schedule") && declared("charge_schedule", "00720")
            else -> false
        },
        permissionsValid = valid,
        declaredCount = count,
        permissionSummary = summary,
        rawPermissionCodes = codes,
        heatZones = Collections.unmodifiableSet(heat),
        ventZones = Collections.unmodifiableSet(vent),
        sunroofModes = Collections.unmodifiableSet(sunroofModes),
        tailgateModes = Collections.unmodifiableSet(tailgateModes),
        canCombineSeatModes = !stsp
    )
}

internal fun cloudSnapshot(
    state: JSONObject, platform: Int, capabilities: VehicleCapabilities, chargeSchedule: JSONObject? = null
): CloudSnapshot {
    val energy = VehicleEnergy.fromState(state)
    val protocol = when (platform) { 0 -> "ntsp"; 1 -> "dtsp"; 2 -> "stsp"; else -> null }
    val epoch = reportEpoch(state.opt("time")) ?: reportEpoch(state.opt("reportTime"))
    val reportTime = when {
        epoch != null -> Instant.ofEpochMilli(epoch).atZone(REPORT_ZONE).format(REPORT_FORMAT)
        else -> "未知"
    }
    fun ntspWindowOpen(key: String): Boolean? = if (platform != 0) null else when (state.opt(key)?.toString()) {
        "0", "2" -> false
        "1", "3" -> true
        else -> null
    }
    val windowStates = listOf(
        state.open("leftFrontWindowOpen", "leftFrontWindowState") ?: ntspWindowOpen("frontLeftWindowState"),
        state.open("rightFrontWindowOpen", "rightFrontWindowState") ?: ntspWindowOpen("frontRightWindowState"),
        state.open("leftRearWindowOpen", "leftRearWindowState") ?: ntspWindowOpen("backLeftWindowState"),
        state.open("rightRearWindowOpen", "rightRearWindowState") ?: ntspWindowOpen("backRightWindowState")
    )
    val windowSummary = state.open("anyWindowOpen", "windowStatus") ?: if (platform == 0) {
        when (state.optString("windowStatus")) {
            "0" -> false
            "1", "2" -> true
            else -> null
        }
    } else null
    val status = VehicleStatus(
        locked = state.flag("locked") ?: state.enumFlag("doorLock", "0", "1"),
        driverDoorOpen = state.open("driverDoorOpen", "leftFrontDoor") ?:
            if (platform == 0) state.enumFlag("frontLeftDoor", "1", "0") else null,
        passengerDoorOpen = state.open("passengerDoorOpen", "rightFrontDoor") ?:
            if (platform == 0) state.enumFlag("frontRightDoor", "1", "0") else null,
        rearLeftDoorOpen = state.open("rearLeftDoorOpen", "leftRearDoor") ?:
            if (platform == 0) state.enumFlag("backLeftDoor", "1", "0") else null,
        rearRightDoorOpen = state.open("rearRightDoorOpen", "rightRearDoor") ?:
            if (platform == 0) state.enumFlag("backRightDoor", "1", "0") else null,
        trunkOpen = state.open("trunkOpen", "trunkDoor") ?:
            if (platform == 0 || platform == 2) state.enumFlag("trunkDoor", "1", "0") else null,
        hoodOpen = state.open("hoodOpen", "hoodState") ?:
            if (platform == 0) state.enumFlag("hood", "1", "0") else null,
        sunroofOpen = state.open("sunroofOpen", "sunroofState"),
        frontLeftWindowOpen = windowStates[0],
        frontRightWindowOpen = windowStates[1],
        rearLeftWindowOpen = windowStates[2],
        rearRightWindowOpen = windowStates[3],
        anyWindowOpen = when {
            windowStates.any { it == true } -> true
            windowSummary != null -> windowSummary
            else -> false.takeIf { windowStates.all { it == false } }
        },
        acRunning = state.flag("acRunning") ?:
            if (platform == 0 || platform == 1) state.enumFlag("airState", "0", "1") else null,
        acTargetTempC = state.metric(0.0, 60.0, "acTargetTempC", "airTargetTemperature", "mainAcTemperature", "lAreaTemp"),
        charging = state.flag("charging") ?: (state.opt("chargingState") as? Boolean) ?:
            state.enumFlag("chargingState", "charging", "not_charging"),
        chargePowerKw = state.metric(0.0, 1500.0, "chargePowerKw"),
        chargeRemainMinutes = state.integer(60 * 24 * 30, "chargeRemainMinutes", "remainingChargeMinutes", "remainingCharge"),
        chargeLimitPercent = state.integer(100, "chargeLimitPercent", "targetSoc"),
        sentryMode = state.flag("sentinelMode") ?: state.flag("sentryMode"),
        steeringWheelHeat = state.flag("steeringWheelState") ?: state.flag("steeringWheelHeat"),
        seats = state.reportedSeats(),
        rapidCool = state.flag("rapidCool"),
        rapidHeat = state.flag("rapidHeat"),
        chargeScheduleEnabled = chargeSchedule?.flag("mainSwitch") ?: state.flag("chargeScheduleEnabled"),
        chargePlans = (chargeSchedule?.optJSONArray("chargeAppointPlans")
            ?: state.optJSONArray("chargeAppointPlans"))?.readChargePlans()
    )
    val health = protocol?.let { VehicleHealth.normalize(state, it) }
    val wheels = health?.getJSONArray("tyres") ?: JSONArray()
    val byPosition = (0 until wheels.length()).associate {
        val wheel = wheels.getJSONObject(it)
        wheel.getString("position") to WheelTyre(
            pressureBar = wheel.metric(0.0, 1000.0, "pressure_kpa")?.let { kpa -> (kpa / 100).toFloat() },
            warning = wheel.opt("warning") as? Boolean,
            lowPressure = wheel.opt("low_pressure_warning") as? Boolean
        )
    }
    val warning = health?.opt("tyre_warning") as? Boolean
    return CloudSnapshot(
        batteryPercent = energy.batteryPercent,
        electricRangeKm = energy.electricRange,
        fuelPercent = state.metric(0.0, 100.0, "oilSurplus", "fuelPercent"),
        fuelRangeKm = state.metric(0.0, 100_000.0, "fuelRangeKm", "fuelRange", "fuelMileage", "oilEnduranceMileage", "fuelEnduranceMileage", "vcuFuelWltc", "fuelMileageCltc"),
        totalRangeKm = state.metric(0.0, 100_000.0, "totalRangeKm", "totalEnduranceMileage", "totalRange", "combinedRangeKm", "comprehensiveMileage", "comprehensiveMileageWltc", "comprehensiveMileageCltc"),
        cabinTempC = state.metric(-60.0, 100.0, "cabinTempC", "cabinTemperature", "inCarTemperature", "insideTemperature", "interiorTemperature"),
        outsideTempC = state.metric(-80.0, 80.0, "outsideTempC", "outsideTemperature", "exteriorTemperature"),
        reportTime = reportTime,
        reportEpochMs = epoch,
        permissions = capabilities.permissionSummary,
        capabilities = capabilities,
        status = status,
        platformLabel = protocol?.uppercase(java.util.Locale.ROOT) ?: "未知平台",
        tyreWarning = warning,
        tyres = TyreTelemetry(
            byPosition["front_left"] ?: WheelTyre(), byPosition["front_right"] ?: WheelTyre(),
            byPosition["rear_left"] ?: WheelTyre(), byPosition["rear_right"] ?: WheelTyre(), warning
        )
    )
}

private fun JSONObject.reportedSeats(): Map<SeatZone, SeatStatus> = buildMap {
    for (zone in SeatZone.entries) {
        val heat = integer(3, seatHeatKeys.getValue(zone))
        val vent = integer(3, seatVentKeys.getValue(zone))
        // One inactive channel cannot establish that the entire seat is off.
        val status = when {
            heat == 0 && vent == 0 -> SeatStatus(SeatMode.OFF, 0)
            heat != null && heat > 0 && (vent == null || vent == 0) -> SeatStatus(SeatMode.HEAT, heat)
            vent != null && vent > 0 && (heat == null || heat == 0) -> SeatStatus(SeatMode.VENT, vent)
            else -> continue
        }
        put(zone, status)
    }
}

private fun JSONArray.readChargePlans(): List<ChargePlanStatus>? = (0 until length()).map { index ->
    val plan = optJSONObject(index) ?: return null
    val days = plan.optJSONArray("cycleData")?.let { array ->
        (0 until array.length()).map { array.opt(it)?.toString()?.toIntOrNull() }
            .takeIf { values -> values.all { it != null && it in 1..7 } && values.distinct().size == values.size }
            ?.filterNotNull()
    }
    ChargePlanStatus(plan.flag("switchStatus"), plan.integer(1439, "startTime"),
        plan.integer(1440, "timeConsuming")?.takeIf { it > 0 }, days, plan.integer(100, "targetSoc"))
}

// Keep diagnostics useful for unknown enum codes without ever serializing arbitrary response data.
private val diagnosticFields = listOf("sentinelMode", "sentryMode", "guardMode", "steeringWheelState",
    "steeringWheelHeat", "rapidCool", "rapidHeat", "quickCoolDown", "quickWarmUp", "chargeScheduleEnabled",
    "chargeAppointState", "chargeAppointSwitch", "rapidCoolState", "rapidHeatState") +
    seatHeatKeys.values + seatVentKeys.values
private val diagnosticEnum = Regex("""(?i)(?:-?[0-9]{1,5}|0x[0-9a-f]{1,4}|true|false|on|off)""")

internal fun controlStateDiagnostic(state: JSONObject, platform: Int, chargeSchedule: JSONObject? = null): String {
    val values = JSONObject()
    fun add(source: JSONObject, key: String, label: String = key) {
        if (!source.has(key)) return
        val raw = source.opt(key)
        val safe = when (raw) {
            JSONObject.NULL -> JSONObject.NULL
            is Number, is Boolean, is String -> raw.takeIf { diagnosticEnum.matches(it.toString()) }
            else -> null
        }
        values.put(label, safe ?: "<redacted>")
    }
    for (key in diagnosticFields) add(state, key)
    if (chargeSchedule != null) add(chargeSchedule, "mainSwitch", "charge.mainSwitch")
    return "platform=$platform $values"
}

private val REPORT_ZONE = ZoneId.of("Asia/Shanghai")
private val REPORT_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    .withResolverStyle(ResolverStyle.STRICT)

private fun reportEpoch(raw: Any?): Long? {
    val value = raw?.toString()?.trim() ?: return null
    value.toLongOrNull()?.let {
        return when (value.length) { 10 -> it * 1000; 13 -> it; else -> null }
    }
    return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching {
            val local = LocalDateTime.parse(value, if ('T' in value) DateTimeFormatter.ISO_LOCAL_DATE_TIME else REPORT_FORMAT)
            local.atZone(REPORT_ZONE).toInstant().toEpochMilli()
        }.getOrNull()
}

private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)")

private fun JSONObject.metric(min: Double, max: Double, vararg keys: String): Double? =
    keys.firstNotNullOfOrNull { key ->
        val value = opt(key)
        val number = when (value) {
            is Number -> value.toDouble()
            is String -> value.trim().takeIf(decimal::matches)?.toDoubleOrNull()
            else -> null
        }
        number?.takeIf { it.isFinite() && it in min..max && it != 65535.0 }
    }

private fun JSONObject.integer(max: Int, vararg keys: String): Int? =
    metric(0.0, max.toDouble(), *keys)?.takeIf { it % 1 == 0.0 }?.toInt()

private fun JSONObject.enumFlag(key: String, positive: String, negative: String): Boolean? =
    when (opt(key)?.toString()) { positive -> true; negative -> false; else -> null }

private fun JSONObject.flag(key: String): Boolean? =
    when (opt(key)?.toString()?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "1", "true", "on" -> true
        "0", "false", "off" -> false
        else -> null
    }

// Protocol-specific contact enums are unknown. Use explicit open flags or literal open/closed states.
private fun JSONObject.open(flagKey: String, stateKey: String): Boolean? =
    flag(flagKey) ?: opt(stateKey) as? Boolean ?: enumFlag(stateKey, "open", "closed")
