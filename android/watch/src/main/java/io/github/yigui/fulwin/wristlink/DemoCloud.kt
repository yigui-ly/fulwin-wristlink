package io.github.yigui.fulwin.wristlink

import android.content.Context
import io.github.cheryvehiclesdk.CheryClient
import io.github.cheryvehiclesdk.CommandTicket
import io.github.cheryvehiclesdk.Config
import io.github.cheryvehiclesdk.HTTPResponse
import io.github.cheryvehiclesdk.HTTPTransport
import io.github.cheryvehiclesdk.Session
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/** An offline synthetic PHEV. Its mock NTSP platform and IDs describe only the fixture. */
object DemoCloud {
    private const val VIN = "LAAAAAAAAAAAAAAAA"

    fun create(context: Context): CheryClient = create(context) { }

    internal fun create(context: Context, beforeSubmit: (CommandTicket) -> Unit): CheryClient =
        CheryClient(Config.bundled(context), DemoTransport(), beforeSubmit = beforeSubmit).apply {
            importSession(
                Session(
                    phone = "00000000000",
                    deviceId = "offline-demo-device",
                    app = JSONObject().put("accessToken", "offline-demo-app"),
                    sdk = JSONObject().put("sdk_token", "offline-demo-sdk").put("userId", "offline-demo-user")
                )
            )
        }

    private class DemoTransport : HTTPTransport {
        private val acceptedSequences = mutableSetOf<String>()
        private val schedule = JSONObject().put("mainSwitch", 0).put("chargeAppointPlans", JSONArray())
        private val windowKeys = listOf("frontLeftWindowState", "frontRightWindowState", "backLeftWindowState", "backRightWindowState")
        private val state = JSONObject(
            """{"vin":"$VIN","electricitySurplus":82,"electricitymileage":213,"oilSurplus":65,
                "fuelRangeKm":1067,"totalRangeKm":1280,"cabinTempC":24,"outsideTempC":19,
                "doorLock":"0","driverDoorOpen":false,"passengerDoorOpen":false,"rearLeftDoorOpen":false,
                "rearRightDoorOpen":false,"trunkOpen":false,"sunroofOpen":false,"hoodOpen":false,
                "sentinelMode":0,"steeringWheelState":0,"rapidCool":false,"rapidHeat":false,
                "anyWindowOpen":false,"airState":"1","acTargetTempC":24,"charging":false,
                "chargePowerKw":0,"chargeLimitPercent":90,"time":"2025-01-01 08:00:00",
                "lFrontTyre":2.4,"rFrontTyre":2.4,"lRearTyre":2.5,"rRearTyre":2.5,
                "lFrontTyreCall":0,"rFrontTyreCall":0,"lRearTyreCall":0,"rRearTyreCall":0}"""
        ).apply {
            (seatHeatKeys.values + seatVentKeys.values).forEach { put(it, 0) }
            windowKeys.forEach { put(it, 2) }
        }
        private val permissions = JSONArray().apply {
            listOf(
                "find_car", "lock", "unlock", "air", "window_close", "window_open", "window_vent", "cooling_control",
                "heating_control", "mSeatHeating", "pSeatHeating", "mSeatAiry", "pSeatAiry",
                "blSeatHeating", "brSeatHeating", "blSeatAiry", "brSeatAiry", "charge_start_stop_control",
                "charge_depth_control", "tailgate", "sunroof", "sentinel_mode", "steering_wheel_control", "charge_appoint_control"
            ).forEachIndexed { index, code ->
                val id = when (code) { "tailgate" -> "207"; "sunroof" -> "209"; else -> (99001 + index).toString() }
                put(JSONObject().put("id", id).put("code", code))
            }
        }

        override fun request(
            method: String, url: String, headers: Map<String, String>, body: String?, timeoutMillis: Int
        ): HTTPResponse {
            val path = URL(url).path
            if (method == "GET" && path == "/web/chery/car-service/v2/car-manage/list") {
                return HTTPResponse(200, """{"status":200,"data":[{"vin":"$VIN","platform":0,
                    "vehicleTypeId":"demo-type","autMethod":"1","carName":"风云A9L",
                    "seriesName":"风云A9L","modelName":"E01 插电式混合动力","licensePlate":"皖A·DEMO8",
                    "supportControl":true,"airType":"0","sunroofType":"0"}]}""")
            }
            val request = JSONObject(body ?: "{}")
            check(method == "POST" && request.optString("vin") == VIN)
            val response = when (path) {
                "/asd/v1/rt/data" -> payload(state)
                "/asd/v1/vehicle/charge" -> payload(schedule)
                "/asd/v1/baseData/vehicle/permissions" -> payload(permissions)
                "/asd/v1/vehicle/control/result" -> receipt(request)
                else -> accept(path, request)
            }
            return HTTPResponse(200, response)
        }

        private fun payload(value: Any): String = JSONObject().put("code", "000000").put("body", value).toString()

        private fun receipt(request: JSONObject): String {
            val seq = request.getString("seq")
            check(seq in acceptedSequences)
            val data = JSONObject().put("vin", VIN).put("seq", seq).put("result", "5")
            return payload(JSONObject().put("content", JSONObject().put("data", data)))
        }

        private fun accept(path: String, request: JSONObject): String {
            val seq = request.getString("seq")
            check(request.getInt("clientType") == 1 && seq.startsWith("$VIN-") && seq !in acceptedSequences)
            when (path) {
                "/asc/v1/vc/findCar" -> check(request.getInt("controlType") == 3)
                "/asc/v1/vc/lockControl" -> state.put("doorLock", request.getString("lockType"))
                "/asc/v1/vc/airControl" -> {
                    val on = request.getString("airControlType") == "1"
                    state.put("airState", if (on) "0" else "1")
                    state.put("rapidCool", false).put("rapidHeat", false)
                    if (on) state.put("acTargetTempC", request.getDouble("temperature"))
                }
                "/asc/v1/vc/coolingControl", "/asc/v1/vc/heatingControl" -> {
                    val on = request.getInt("mainSwitch") == 1
                    val cooling = path.endsWith("coolingControl")
                    state.put(if (cooling) "rapidCool" else "rapidHeat", on)
                    if (on) {
                        state.put(if (cooling) "rapidHeat" else "rapidCool", false)
                        state.put("acTargetTempC", if (cooling) 18 else 28)
                    }
                    state.put("airState", if (state.getBoolean("rapidCool") || state.getBoolean("rapidHeat")) "0" else "1")
                }
                "/asc/v1/vc/windowControl" -> {
                    val mode = request.getString("controlType")
                    state.put("anyWindowOpen", mode != "0")
                    windowKeys.forEach { state.put(it, when (mode) { "0" -> 2; "1" -> 3; else -> 1 }) }
                }
                "/asc/v1/vc/tailgateControl" -> state.put("trunkOpen", request.getString("controlType") == "1")
                "/asc/v1/vc/skylightControl" -> state.put("sunroofOpen", request.getString("controlType") != "0")
                "/asc/v1/vc/seatControl" -> for (zone in SeatZone.entries) {
                    val heat = seatHeatKeys.getValue(zone)
                    val vent = seatVentKeys.getValue(zone)
                    for ((suffix, key) in listOf("SeatHeating" to heat, "SeatAiry" to vent)) {
                        val field = zone.wirePrefix + suffix
                        if (request.has(field)) {
                            val level = request.getInt(field)
                            state.put(key, level)
                            if (level > 0) state.put(if (key == heat) vent else heat, 0)
                        }
                    }
                }
                "/asc/v1/vc/chargeStartStopControl" -> {
                    val charging = request.getString("controlType") == "1"
                    state.put("charging", charging).put("chargePowerKw", if (charging) 6.6 else 0)
                    if (charging) state.put("chargeRemainMinutes", 35) else state.remove("chargeRemainMinutes")
                }
                "/asc/v1/vc/steeringWheelControl" -> state.put("steeringWheelState", request.getInt("controlType"))
                "/asc/v1/vc/sentinel/mode" -> state.put("sentinelMode", request.getInt("controlType"))
                "/asc/v1/vc/chargeAppointControl" -> {
                    val enabled = request.getInt("mainSwitch") == 1
                    schedule.put("mainSwitch", request.getInt("mainSwitch"))
                    if (enabled) schedule.put("chargeAppointPlans", request.getJSONArray("chargeAppointPlans"))
                }
                "/asc/v1/vc/chargeDepthControl" -> state.put("chargeLimitPercent", request.getInt("depth"))
                else -> error("Unsupported offline demo request: $path")
            }
            acceptedSequences += seq
            return """{"code":"A00079","body":{}}"""
        }
    }
}
