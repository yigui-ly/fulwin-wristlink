package io.github.yigui.fulwin.wristlink

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchVehicleDataTest {
    private fun status(state: JSONObject, platform: Int, schedule: JSONObject? = null) =
        cloudSnapshot(state, platform, VehicleCapabilities(false), schedule).status

    @Test fun reportedSwitchesUseExplicitBinaryValuesOnAllPlatforms() {
        for (platform in 0..2) {
            for ((raw, enabled) in listOf(1 to true, "1" to true, true to true, "true" to true,
                "on" to true, 0 to false, "0" to false, false to false, "false" to false, "off" to false)) {
                val state = JSONObject().put("sentinelMode", raw).put("steeringWheelState", raw)
                    .put("rapidCool", raw).put("rapidHeat", raw).put("chargeScheduleEnabled", raw)
                val actual = status(state, platform)
                assertEquals(List(5) { enabled }, listOf(actual.sentryMode, actual.steeringWheelHeat,
                    actual.rapidCool, actual.rapidHeat, actual.chargeScheduleEnabled))
            }
        }
    }

    @Test fun absentInvalidAndCommandOnlyFieldsRemainUnknown() {
        for (platform in 0..2) {
            val state = JSONObject("""{"mainSwitch":1,"controlType":1,"REMOTE_SENTINE_MODE":1,"mSeatHeating":2,
                "guardMode":1,"quickCoolDown":1,"quickWarmUp":1}""")
            assertEquals(VehicleStatus(), status(state, platform))
            for (value in listOf(2, -1, 65535, "unknown", JSONObject.NULL)) {
                state.put("sentinelMode", value).put("steeringWheelState", value)
                    .put("chargeScheduleEnabled", value).put("rapidCool", value)
                assertEquals(VehicleStatus(), status(state, platform))
            }
        }
    }

    @Test fun seatReportsKeepPositionsAndLevelsIndependent() {
        val state = JSONObject("""{"dSeatHeatingState":3,"pSeatVentilateState":"2",
            "lSeatHeatingState2":0,"lSeatVentilateState2":0,"rSeatVentilateState2":1}""")
        for (platform in 0..2) {
            assertEquals(mapOf(SeatZone.DRIVER to SeatStatus(SeatMode.HEAT, 3),
                SeatZone.PASSENGER to SeatStatus(SeatMode.VENT, 2),
                SeatZone.REAR_LEFT to SeatStatus(SeatMode.OFF, 0),
                SeatZone.REAR_RIGHT to SeatStatus(SeatMode.VENT, 1)), status(state, platform).seats)
            val ambiguous = JSONObject("""{"dSeatHeatingState":0,"pSeatVentilateState":"8",
                "lSeatHeatingState2":2,"lSeatVentilateState2":1,"rSeatHeatingState2":1.5}""")
            assertTrue(status(ambiguous, platform).seats.isEmpty())
        }
    }

    @Test fun appointmentReadKeepsMasterSwitchAndIndividualPlansIndependent() {
        val schedule = JSONObject("""{"mainSwitch":"0","chargeAppointPlans":[
            {"switchStatus":1,"startTime":1380,"timeConsuming":180,"cycleData":[1,3,6],"targetSoc":85},
            {"startTime":1440,"timeConsuming":0,"cycleData":[1,8],"targetSoc":101}]}""")
        val actual = status(JSONObject("""{"targetSoc":90}"""), 0, schedule)
        assertEquals(false, actual.chargeScheduleEnabled)
        assertEquals(90, actual.chargeLimitPercent)
        assertEquals(listOf(ChargePlanStatus(true, 1380, 180, listOf(1,3,6), 85),
            ChargePlanStatus(null, null, null, null, null)), actual.chargePlans)
        assertNull(status(JSONObject(), 0).chargePlans)
        assertEquals(emptyList<ChargePlanStatus>(), status(JSONObject("""{"chargeAppointPlans":[]}"""), 0).chargePlans)
    }

    @Test fun individualWindowsAndAggregateUseDifferentEncodings() {
        val state = JSONObject("""{"frontLeftWindowState":2,"frontRightWindowState":3,
            "backLeftWindowState":0,"backRightWindowState":1,"windowStatus":"0"}""")
        val actual = status(state, 0)
        assertEquals(listOf(false,true,false,true,true), listOf(actual.frontLeftWindowOpen, actual.frontRightWindowOpen,
            actual.rearLeftWindowOpen, actual.rearRightWindowOpen, actual.anyWindowOpen))
        assertTrue(status(JSONObject("""{"windowStatus":2}"""), 0).anyWindowOpen == true)
        assertNull(status(state, 2).anyWindowOpen)
        assertNull(status(JSONObject("""{"frontLeftWindowState":2}"""), 0).anyWindowOpen)
    }

    @Test fun diagnosticsOnlyIncludeWhitelistedScalarEnums() {
        val state = JSONObject("""{"sentinelMode":"2","steeringWheelState":65535,"dSeatHeatingState":null,
            "rapidHeat":"secret text","rapidCool":{"vin":"private"},"pSeatHeatingState":12345678901,
            "lat":42,"lon":38,"vin":"private","phone":"private","address":"private"}""")
        val message = controlStateDiagnostic(state, 0, JSONObject("""{"mainSwitch":true,"location":"private"}"""))
        val fields = JSONObject(message.substringAfter("platform=0 "))
        assertEquals(setOf("sentinelMode","steeringWheelState","dSeatHeatingState","rapidHeat","rapidCool",
            "pSeatHeatingState","charge.mainSwitch"), fields.keys().asSequence().toSet())
        assertEquals("2", fields.get("sentinelMode"))
        assertEquals(65535, fields.get("steeringWheelState"))
        assertTrue(fields.isNull("dSeatHeatingState"))
        assertEquals(true, fields.get("charge.mainSwitch"))
        listOf("rapidHeat","rapidCool","pSeatHeatingState").forEach { assertEquals("<redacted>", fields.get(it)) }
    }

    @Test fun ntspRealPermissionsGateRearSeatVentAndDistinguishStatusFromControl() {
        val row = JSONObject("""{"platform":0,"supportControl":true,"airType":"0"}""")
        val menuCatalogPerms = org.json.JSONArray("""[
            {"id":20205,"code":"V_C_20205"},
            {"id":20206,"code":"V_C_20206"},
            {"id":20207,"code":"V_C_20207"},
            {"id":20208,"code":"V_C_20208"}
        ]""")
        val stateWithPlaceholders = JSONObject("""{
            "sentinelMode":"0","steeringWheelState":"0",
            "dSeatHeatingState":"0","dSeatVentilateState":"0",
            "pSeatHeatingState":"0","pSeatVentilateState":"0",
            "lSeatHeatingState2":"0","lSeatVentilateState2":"0",
            "rSeatHeatingState2":"0","rSeatVentilateState2":"0"
        }""")
        val menuCaps = vehicleCapabilities(row, menuCatalogPerms, state = stateWithPlaceholders)
        assertTrue(menuCaps.canLock)
        assertTrue(menuCaps.canUnlock)
        assertTrue(menuCaps.canAirControl)
        assertTrue(menuCaps.canTailgate)
        assertTrue(menuCaps.canWindowClose)
        assertTrue(menuCaps.canSteeringWheelHeat)
        assertTrue(menuCaps.canSentryMode)
        assertTrue(menuCaps.canFrontSeatHeat)
        assertTrue(menuCaps.canFrontSeatVent)
        assertTrue(menuCaps.canRearSeatHeat)
        assertFalse(menuCaps.canRearSeatVent)
        assertFalse(menuCaps.canVent(SeatZone.REAR_LEFT))
        assertFalse(menuCaps.canVent(SeatZone.REAR_RIGHT))

        val a9lControlPerms = org.json.JSONArray("""[
            {"id":20401,"code":"V_C_20401"},
            {"id":20501,"code":"V_C_20501"},
            {"id":20503,"code":"V_C_20503"},
            {"id":20601,"code":"V_C_20601"},
            {"id":20701,"code":"V_C_20701"},
            {"id":20702,"code":"V_C_20702"},
            {"id":20801,"code":"V_C_20801"},
            {"id":20802,"code":"V_C_20802"},
            {"id":20803,"code":"V_C_20803"},
            {"id":20081,"code":"V_C_20081"},
            {"id":50502,"code":"V_C_50502"},
            {"id":50602,"code":"V_C_50602"},
            {"id":21301,"code":"V_C_21301"},
            {"id":21302,"code":"V_C_21302"},
            {"id":21303,"code":"V_C_21303"},
            {"id":21304,"code":"V_C_21304"},
            {"id":21305,"code":"V_C_21305"},
            {"id":21306,"code":"V_C_21306"}
        ]""")
        val a9lCaps = vehicleCapabilities(row, a9lControlPerms, state = stateWithPlaceholders)
        assertTrue(a9lCaps.canFindCar)
        assertTrue(a9lCaps.canLock)
        assertTrue(a9lCaps.canUnlock)
        assertTrue(a9lCaps.canAirControl)
        assertTrue(a9lCaps.canRapidCool)
        assertTrue(a9lCaps.canRapidHeat)
        assertTrue(a9lCaps.canSteeringWheelHeat)
        assertTrue(a9lCaps.canFrontSeatHeat)
        assertTrue(a9lCaps.canFrontSeatVent)
        assertTrue(a9lCaps.canRearSeatHeat)
        assertFalse(a9lCaps.canRearSeatVent)
        assertFalse(a9lCaps.canVent(SeatZone.REAR_LEFT))
        assertFalse(a9lCaps.canVent(SeatZone.REAR_RIGHT))
        assertTrue(a9lCaps.canHeat(SeatZone.REAR_LEFT))
        assertTrue(a9lCaps.canHeat(SeatZone.REAR_RIGHT))
    }
}
