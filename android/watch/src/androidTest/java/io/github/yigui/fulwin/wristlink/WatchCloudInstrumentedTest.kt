package io.github.yigui.fulwin.wristlink

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.cheryvehiclesdk.CheryClient
import io.github.cheryvehiclesdk.Config
import io.github.cheryvehiclesdk.HTTPResponse
import io.github.cheryvehiclesdk.HTTPTransport
import java.io.File
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchCloudInstrumentedTest {
    private lateinit var directory: File
    private lateinit var alias: String
    private lateinit var context: Context
    private lateinit var transport: SyntheticTransport

    @Before fun setUp() {
        val target = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID().toString()
        directory = File(target.noBackupFilesDir, "instrumented-test-$id").apply { check(mkdirs()) }
        alias = "wristlink.test.$id"
        context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
        }
        transport = SyntheticTransport()
    }

    @After fun tearDown() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        directory.deleteRecursively()
    }

    private fun cloud() = WatchCloud(context, alias) { beforeSubmit ->
        val config = Config.bundled(context)
        if (transport.platform == 2) {
            config.values.getJSONObject("stsp").put("public_key_base64", transport.stsp.publicKey)
        }
        CheryClient(config, transport, beforeSubmit = beforeSubmit)
    }

    @Test fun demoReadsAndEachCommandNeedsExplicitReceipt() {
        val cloud = cloud()
        cloud.useDemo()
        val car = cloud.vehicles().single()
        assertTrue(car.label.contains("风云A9L 演示"))
        assertEquals("风云A9L", car.modelName)
        val snapshot = cloud.snapshot(car)
        assertEquals("82%", snapshot.battery)
        assertEquals("213 km", snapshot.range)
        assertEquals("65%", snapshot.fuel)
        assertEquals(1067.0, snapshot.fuelRangeKm!!, 0.0)
        assertEquals(1280.0, snapshot.totalRangeKm!!, 0.0)
        assertEquals("24°C", snapshot.cabinTemp)
        assertEquals("2025-01-01 08:00:00", snapshot.reportTime)
        assertEquals(1735689600000L, snapshot.reportEpochMs)
        assertEquals(listOf(2.4f, 2.4f, 2.5f, 2.5f), snapshot.tyres.run {
            listOf(fl.pressureBar, fr.pressureBar, rl.pressureBar, rr.pressureBar)
        })
        assertEquals(false, snapshot.tyreWarning)
        assertEquals(true, snapshot.status.locked)
        assertFalse(snapshot.status.hasOpenAlert)
        assertTrue(snapshot.hasDualEnergy)
        assertTrue(snapshot.capabilities.permissionsValid)
        assertTrue(snapshot.capabilities.hasClimatePage)
        assertTrue(snapshot.capabilities.hasBodyPage)
        assertTrue(snapshot.capabilities.hasSeats)
        val actions = listOf(
            CloudAction.SteeringWheelHeat(true), CloudAction.SteeringWheelHeat(false),
            CloudAction.SentryMode(true), CloudAction.SentryMode(false),
            CloudAction.ChargeSchedule(true, 1380, 180, listOf(1, 3, 6), 85),
            CloudAction.ChargeSchedule(false, 0, 0, emptyList()),
            CloudAction.FindCar, CloudAction.Unlock, CloudAction.Lock,
            CloudAction.AirOn(25.5f, 9), CloudAction.AirOff,
            CloudAction.RapidCool(true), CloudAction.RapidCool(false),
            CloudAction.RapidHeat(true), CloudAction.RapidHeat(false),
            CloudAction.WindowVent, CloudAction.WindowClose,
            CloudAction.Tailgate(true), CloudAction.Tailgate(false),
            CloudAction.Sunroof("open"), CloudAction.Sunroof("vent"), CloudAction.Sunroof("close"),
            CloudAction.Seat(SeatZone.DRIVER, SeatMode.HEAT, 2),
            CloudAction.Seat(SeatZone.PASSENGER, SeatMode.VENT, 3),
            CloudAction.Seat(SeatZone.REAR_LEFT, SeatMode.VENT, 1),
            CloudAction.Seat(SeatZone.REAR_RIGHT, SeatMode.HEAT, 1),
            CloudAction.Seat(SeatZone.DRIVER, SeatMode.OFF, 0),
            CloudAction.ChargeStartStop(true), CloudAction.ChargeStartStop(false), CloudAction.ChargeLimit(85)
        )
        for (action in actions) {
            assertTrue(action.label, snapshot.capabilities.supports(action))
            cloud.submit(car, action)
            assertTrue(cloud.pending)
            assertTrue(cloud.canQueryReceipt)
            assertTrue(cloud.pendingLabel.contains(action.label))
            expectCloudProblem { cloud.submit(car, action) }
            assertEquals("执行成功", cloud.receipt())
            assertFalse(cloud.pending)
            expectCloudProblem { cloud.receipt() }
            val status = cloud.snapshot(car).status
            when (action) {
                CloudAction.Lock -> assertEquals(true, status.locked)
                CloudAction.Unlock -> assertEquals(false, status.locked)
                is CloudAction.AirOn -> {
                    assertEquals(true, status.acRunning)
                    assertEquals(25.5, status.acTargetTempC!!, 0.0)
                }
                CloudAction.AirOff -> assertEquals(false, status.acRunning)
                is CloudAction.SentryMode -> assertEquals(action.enabled, status.sentryMode)
                is CloudAction.SteeringWheelHeat -> assertEquals(action.enabled, status.steeringWheelHeat)
                is CloudAction.ChargeSchedule -> {
                    assertEquals(action.enabled, status.chargeScheduleEnabled)
                    if (action.enabled) assertEquals(ChargePlanStatus(true, action.startMinute,
                        action.durationMinutes, action.repeatDays, action.targetSoc), status.chargePlans?.single())
                }
                is CloudAction.Seat -> assertEquals(SeatStatus(action.mode, action.level), status.seats[action.zone])
                is CloudAction.RapidCool -> {
                    assertEquals(action.enabled, status.rapidCool)
                    assertEquals(action.enabled, status.acRunning)
                }
                is CloudAction.RapidHeat -> {
                    assertEquals(action.enabled, status.rapidHeat)
                    assertEquals(action.enabled, status.acRunning)
                }
                CloudAction.WindowVent -> assertEquals(true, status.anyWindowOpen)
                CloudAction.WindowClose -> assertEquals(false, status.anyWindowOpen)
                is CloudAction.Tailgate -> assertEquals(action.open, status.trunkOpen)
                is CloudAction.Sunroof -> assertEquals(action.mode != "close", status.sunroofOpen)
                is CloudAction.ChargeStartStop -> {
                    assertEquals(action.start, status.charging)
                    assertEquals(if (action.start) 35 else null, status.chargeRemainMinutes)
                }
                is CloudAction.ChargeLimit -> assertEquals(85, status.chargeLimitPercent)
                else -> Unit
            }
        }
        cloud.logout()
        assertFalse(cloud.loggedIn)
        assertFalse(cloud.pending)
        assertEquals(0, transport.calls.size)
    }

    @Test fun syntheticLoginPendingTicketSurvivesRestartAndIsAccountScoped() {
        var cloud = cloud()
        cloud.login("10000000001", "synthetic-password")
        val car = cloud.vehicles().single()
        assertEquals("80%", cloud.snapshot(car).battery)
        cloud.submit(car, CloudAction.FindCar)
        assertTrue(cloud.pending)
        assertEquals(1, transport.submissions)
        expectCloudProblem { cloud.submit(car, CloudAction.FindCar) }
        assertEquals(1, transport.submissions)

        cloud = cloud() // A fresh service instance reloads the encrypted session and ticket.
        assertTrue(cloud.loggedIn)
        assertTrue(cloud.pending)
        assertTrue(cloud.canQueryReceipt)
        cloud.logout()
        assertFalse(cloud.loggedIn)
        assertFalse(cloud.pending)
        cloud.login("10000000002", "synthetic-password")
        assertFalse(cloud.pending)
        cloud.logout()
        cloud.login("10000000001", "synthetic-password")
        assertTrue(cloud.pending)
        assertEquals("执行成功", cloud.receipt())
        assertEquals(1, transport.submissions)
        assertFalse(cloud.pending)
        cloud.logout()
        assertFalse(cloud().loggedIn)
    }

    @Test fun unsupportedActionsNeverSubmitAndUnknownResultsBlockResubmission() {
        val cloud = cloud()
        cloud.login("10000000001", "synthetic-password")
        val car = cloud.vehicles().single()
        expectCloudProblem { cloud.submit(car, CloudAction.Unlock) }
        expectCloudProblem { cloud.submit(car, CloudAction.AirOn(22f)) }
        assertEquals(0, transport.submissions)
        assertFalse(cloud.pending)

        transport.loseResponse = true
        expectCloudProblem { cloud.submit(car, CloudAction.FindCar) }
        assertTrue(cloud.pending)
        assertTrue(cloud.canQueryReceipt)
        expectCloudProblem { cloud.submit(car, CloudAction.FindCar) }
        assertEquals(1, transport.submissions)
        cloud.acknowledgeUnknown()
        assertFalse(cloud.pending)
        assertFalse(cloud().pending)
    }

    @Test fun perPlatformCapabilitiesAndActionSubsets() {
        fun row(platform: Int, enabled: Boolean = true) =
            JSONObject().put("platform", platform).put("supportControl", enabled)
        fun ids(vararg ids: String) = JSONArray(ids.map { JSONObject().put("id", it) })
        fun stsp(vararg codes: String) =
            JSONObject().put("funs", JSONArray(codes.map { JSONObject().put("cmdCode", it) }))

        val legacyIds = ids("207", "20701", "20903", "20502", "1130")
        val ntsp = vehicleCapabilities(row(0), legacyIds)
        assertTrue(ntsp.permissionsValid)
        assertEquals(setOf("close"), ntsp.supportedSunroofModes())
        assertEquals(setOf(true), ntsp.supportedTailgateModes())
        assertFalse(ntsp.canSteeringWheelHeat || ntsp.canSentryMode)
        assertTrue(ntsp.canSunroof)
        assertTrue(ntsp.supports(CloudAction.Sunroof("close")))
        assertFalse(ntsp.supports(CloudAction.Sunroof("open")))
        assertTrue(ntsp.supports(CloudAction.Tailgate(true)))
        assertFalse(ntsp.supports(CloudAction.Tailgate(false)))
        assertFalse(ntsp.canUnlock)
        assertFalse(ntsp.canFindCar)
        val dtsp = vehicleCapabilities(row(1), legacyIds)
        assertFalse(dtsp.canSunroof)
        assertTrue(dtsp.canTailgate)

        val explicit = JSONArray(listOf(
            JSONObject().put("id", 1).put("code", "blSeatAiry"),
            JSONObject().put("id", 2).put("code", "charge_start_stop_control"),
            JSONObject().put("id", 3).put("code", "cooling_control")
        ))
        val dtspExplicit = vehicleCapabilities(row(1), explicit)
        assertTrue(dtspExplicit.supports(CloudAction.Seat(SeatZone.REAR_LEFT, SeatMode.VENT, 2)))
        assertFalse(dtspExplicit.supports(CloudAction.Seat(SeatZone.REAR_RIGHT, SeatMode.VENT, 2)))
        assertFalse(dtspExplicit.canChargeStartStop)
        assertFalse(dtspExplicit.canRapidCool)

        val declared = stsp("00623", "00715", "00714", "00717", "00719", "1010", "00749", "00784", "00720",
            "LEFTHEAT", "LEFTBLOW", "BACKLEFTHEAT", "BACKLEFTBLOW", "quickCoolDown", "MirrorFold", "Spoiler")
        val modern = vehicleCapabilities(row(2), declared)
        assertTrue(modern.permissionsValid)
        assertTrue("00623" in modern.rawPermissionCodes)
        assertTrue(modern.canLock && modern.canUnlock && modern.canAirTemp && modern.canWindowClose && modern.canWindowVent)
        assertTrue(modern.canSunroof && modern.canTailgate && modern.canRapidCool)
        assertTrue(modern.canChargeStartStop && modern.canChargeLimit && modern.canChargeSchedule)
        assertTrue(modern.canFrontSeatVent && modern.canFrontSeatHeat && modern.canRearSeatHeat)
        assertEquals(CloudAction.Seat(SeatZone.DRIVER, SeatMode.VENT, 0),
            modern.seatOffAction(SeatZone.DRIVER, SeatMode.VENT))
        assertNull(modern.seatOffAction(SeatZone.DRIVER, SeatMode.OFF))
        assertNull(modern.seatOffAction(SeatZone.REAR_LEFT, SeatMode.VENT))
        assertFalse(modern.canRearSeatVent || modern.canSeatMassage || modern.canMirrorFold || modern.canSpoiler)
        assertFalse(modern.supports(CloudAction.Seat(SeatZone.DRIVER, SeatMode.OFF, 0)))
        assertTrue(modern.supports(CloudAction.Seat(SeatZone.DRIVER, SeatMode.HEAT, 0)))
        assertFalse(vehicleCapabilities(row(2), stsp("00719")).hasSeats)
        assertFalse(vehicleCapabilities(row(2, false), declared).hasBodyPage)

        val wheelOnly = vehicleCapabilities(row(2), stsp("STEERING_WHEEL_HEATING"))
        assertTrue(wheelOnly.permissionsValid && wheelOnly.canSteeringWheelHeat)
        assertTrue(wheelOnly.hasSeats && wheelOnly.hasClimatePage)
        assertFalse(wheelOnly.canSentryMode)
        assertTrue(vehicleCapabilities(row(2), stsp("REMOTE_SENTINE_MODE")).hasBodyPage)
        for (bad in listOf(stsp("STEERING_WHEEL_HEATING", "STEERING_WHEEL_HEATING"),
            stsp("REMOTE_SENTINE_MODE", "bad code"), stsp())) {
            val unknown = vehicleCapabilities(row(2), bad)
            assertFalse(unknown.permissionsValid || unknown.canSentryMode || unknown.canSteeringWheelHeat)
        }

        val invalid = vehicleCapabilities(row(2), stsp("00623", "00623"))
        assertFalse(invalid.permissionsValid)
        assertEquals(2, invalid.declaredCount)
        assertTrue(invalid.rawPermissionCodes.isEmpty())
        assertTrue(invalid.canFindCar && invalid.canAirControl)
        assertFalse(invalid.canUnlock || invalid.canAirTemp)
        assertFalse(vehicleCapabilities(row(3), null).canFindCar)
    }

    @Test fun telemetryPreservesZeroAndUnknownWithoutReinterpretingRawFields() {
        val caps = VehicleCapabilities(false)
        val state = JSONObject("""{"electricitySurplus":"0","electricitymileage":"65535",
            "oilSurplus":0,"mileageSurplus":500,"cabinTempC":-3.5,"outsideTempC":"NaN",
            "doorLock":"0xFFFF","leftFrontDoor":1,"rightFrontDoor":"open","airState":"0",
            "leftFrontWindowOpen":false,"chargeRemainMinutes":2.5,"targetSoc":0,
            "time":"2024-01-01T00:00:00Z","lFrontTyreCall":2}""")
        val snapshot = cloudSnapshot(state, 1, caps)
        assertEquals("DTSP", snapshot.platformLabel)
        assertEquals("0%", snapshot.battery)
        assertEquals("—", snapshot.range)
        assertEquals("0%", snapshot.fuel)
        assertNull(snapshot.totalRangeKm)
        assertNull(snapshot.fuelRangeKm)
        assertEquals("-3.5°C", snapshot.cabinTemp)
        assertNull(snapshot.outsideTempC)
        assertNull(snapshot.status.locked)
        assertNull(snapshot.status.driverDoorOpen)
        assertEquals(true, snapshot.status.passengerDoorOpen)
        assertEquals(true, snapshot.status.acRunning)
        assertNull(snapshot.status.anyWindowOpen)
        assertNull(snapshot.status.chargeRemainMinutes)
        assertEquals(0, snapshot.status.chargeLimitPercent)
        assertEquals(1704067200000L, snapshot.reportEpochMs)
        assertEquals(true, snapshot.tyreWarning)
        assertTrue(snapshot.status.hasOpenAlert)
        val stsp = cloudSnapshot(JSONObject("""{"trunkDoor":"0","doorLock":"1","time":1704067200}"""), 2, caps)
        assertEquals(false, stsp.status.trunkOpen)
        assertEquals(false, stsp.status.locked)
        assertEquals(1704067200000L, stsp.reportEpochMs)
        assertFalse(stsp.status.hasOpenAlert)
        assertNull(stsp.tyreWarning)
    }

    @Test fun tyresPreserveWheelPositionUnitsAndUnknownAlarms() {
        val caps = VehicleCapabilities(false)
        val raw = JSONObject("""{"leftFrontTyrekPa":243,"rFrontTyre":"2.1","lRearTyre":-1,
            "rRearTyre":65535,"lFrontTyreCall":0,"rFrontTyreLowCall":2,"rRearTyreCall":99}""")
        val tyres = cloudSnapshot(raw, 0, caps).tyres
        assertEquals(WheelTyre(2.43f, false), tyres.fl)
        assertEquals(WheelTyre(2.1f, true, true), tyres.fr)
        assertEquals(WheelTyre(), tyres.rl)
        assertEquals(WheelTyre(), tyres.rr)
        assertEquals(true, tyres.anyWarning)
        val modern = cloudSnapshot(raw.put("rhatPsi", 2.6), 2, caps).tyres
        assertEquals(TyreTelemetry(rr = WheelTyre(2.6f)), modern)
        assertEquals(TyreTelemetry(), cloudSnapshot(raw, -1, caps).tyres)
    }

    @Test fun stspSendsExplicitWheelSentryAndScheduleModes() {
        transport.platform = 2
        val cloud = cloud()
        cloud.login("10000000001", "synthetic-password")
        val car = cloud.vehicles().single()
        fun send(action: CloudAction): JSONObject {
            cloud.submit(car, action)
            val wire = transport.stsp.command.getJSONObject("command")
            assertEquals("执行成功", cloud.receipt())
            return wire
        }
        assertEquals("STEERING_WHEEL_HEATING", send(CloudAction.SteeringWheelHeat(true)).getString("code"))
        assertEquals(2, send(CloudAction.SentryMode(false)).getInt("value"))
        val allDays = (1..7).toList()
        expectCloudProblem { cloud.submit(car, CloudAction.ChargeSchedule(true, 1380, 120, listOf(1, 3))) }
        assertFalse(cloud.pending)
        val plan = send(CloudAction.ChargeSchedule(true, 1380, 120, allDays))
        assertEquals("CHARGE_TYPE", plan.getString("code"))
        val ext = plan.getJSONArray("extCmd")
        assertEquals("000000230000", ext.getJSONObject(0).getString("value"))
        assertEquals("000000010000", ext.getJSONObject(1).getString("value"))
        assertEquals(2, ext.getJSONObject(2).getInt("value"))
        val off = send(CloudAction.ChargeSchedule(false, 0, 0, emptyList(), 83))
        assertEquals(83, off.getJSONArray("extCmd").getJSONObject(0).getInt("value"))
    }

    @Test fun dtspSeatUsesItsOwnRouteAndReceipt() {
        transport.platform = 1
        val cloud = cloud()
        cloud.login("10000000001", "synthetic-password")
        val car = cloud.vehicles().single()
        val action = CloudAction.Seat(SeatZone.REAR_LEFT, SeatMode.VENT, 2)
        cloud.submit(car, action)
        assertTrue(cloud.pending)
        assertEquals("执行成功", cloud.receipt())
        assertFalse(cloud.pending)
        assertEquals(1, transport.submissions)
    }

    @Test fun stspChargeLimitUsesDeclaredFeatureAndRemembersItsLabel() {
        transport.platform = 2
        val cloud = cloud()
        cloud.login("10000000001", "synthetic-password")
        val car = cloud.vehicles().single()
        cloud.submit(car, CloudAction.ChargeLimit(82))
        val wire = transport.stsp.command
        assertEquals("SYNTHETIC_MODEL", wire.getString("modelCode"))
        assertEquals("CHARGE_TYPE", wire.getJSONObject("command").getString("code"))
        val target = wire.getJSONObject("command").getJSONArray("extCmd").getJSONObject(0)
        assertEquals("CHARGETYPE_SOC", target.getString("code"))
        assertEquals(82, target.getInt("value"))
        val restored = cloud()
        assertTrue(restored.pendingLabel.contains("设置充电上限"))
        assertEquals("执行成功", restored.receipt())
        assertFalse(restored.pending)
    }

    private inline fun expectCloudProblem(block: () -> Unit) {
        try { block(); fail("Expected CloudProblem") } catch (_: CloudProblem) { }
    }

    /** No network fallback; every response and credential is synthetic. */
    private class SyntheticTransport : HTTPTransport {
        val calls = mutableListOf<String>()
        var submissions = 0
        var loseResponse = false
        var platform = 0
        val stsp by lazy { SyntheticSTSP() }
        private val sequences = mutableSetOf<String>()

        override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMillis: Int): HTTPResponse {
            val path = URL(url).path
            calls += "$method $path"
            val payload = when (method to path) {
                "POST" to "/api/v1/common/secret" -> """{"status":200,"data":{"random":"0123456789abcdef","iv":"0123456789abcdef"}}"""
                "POST" to "/api/v1/uaa/mobile/token/secret/app" -> """{"status":200,"data":{"accessToken":"synthetic-app"}}"""
                "GET" to "/web/chery/car-service/v2/car-manage/list" -> """{"status":200,"data":[{"vin":"LAAAAAAAAAAAAAAAA","platform":$platform,"vehicleTypeId":"demo","autMethod":"1","carName":"合成车辆","supportControl":true,"modelCode":"SYNTHETIC_MODEL"}]}"""
                "POST" to "/web/chery/car-service/v2/car-appsdk/getTspSdkToken" -> """{"status":200,"data":{"sdk_token":"synthetic-sdk","userId":"synthetic-user","dtspUserId":"dtsp-test","stspUserId":"stsp-test"}}"""
                "POST" to "/asd/v1/rt/data" -> """{"code":"000000","body":{"vin":"LAAAAAAAAAAAAAAAA","electricitySurplus":80,"electricitymileage":85,"time":"2025-01-01 08:00:00"}}"""
                "POST" to "/asd/v1/baseData/vehicle/permissions" -> """{"code":"000000","body":[]}"""
                "POST" to "/asc/v1/vc/findCar" -> {
                    val request = JSONObject(body ?: error("Missing body"))
                    check(request.optString("vin") == "LAAAAAAAAAAAAAAAA" && request.optInt("controlType") == 3)
                    check(sequences.add(request.getString("seq")))
                    submissions++
                    if (loseResponse) throw java.io.IOException("Synthetic lost response")
                    """{"code":"A00079","body":{}}"""
                }
                "POST" to "/asd/v1/vehicle/control/result" -> {
                    val request = JSONObject(body ?: error("Missing body"))
                    check(request.optString("vin") == "LAAAAAAAAAAAAAAAA" && request.getString("seq") in sequences)
                    JSONObject().put("code", "000000").put("body", JSONObject().put("content", JSONObject().put("data", JSONObject().put("vin", "LAAAAAAAAAAAAAAAA").put("seq", request.getString("seq")).put("result", "5")))).toString()
                }
                else -> when {
                    platform == 1 && path.startsWith("/cheryApp") -> dtsp(path, JSONObject(body!!).getString("data"))
                    platform == 2 && path.startsWith("/app-vehicle/") -> stsp.reply(path, JSONObject(body!!))
                    else -> error("Unexpected synthetic request: $method $path")
                }
            }
            return HTTPResponse(200, payload)
        }

        private fun dtsp(path: String, body: String): String {
            val request = JSONObject(body)
            check(request.getString("vin") == "LAAAAAAAAAAAAAAAA")
            val data = when (path) {
                "/cheryAppData/baseData/vehicle/permissionList" ->
                    JSONArray("""[{"id":1,"code":"blSeatAiry"}]""")
                "/cheryAppControl/vehicleRemoteControl/vehicleCommand/airState" -> {
                    check(request.getString("lSeatVentilateState2") == "2" && !request.has("airState"))
                    submissions++
                    JSONObject().put("seq", "dtsp-seq")
                }
                "/cheryAppControl/remoteResult/find" -> {
                    check(request.getString("seq") == "dtsp-seq")
                    JSONObject().put("seq", "dtsp-seq").put("vin", "LAAAAAAAAAAAAAAAA").put("result", 0)
                }
                else -> error("Unexpected DTSP request: $path")
            }
            return JSONObject().put("resultCode", 200).put("data", data).toString()
        }
    }

    private class SyntheticSTSP {
        private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val aes = SecretKeySpec(java.security.MessageDigest.getInstance("MD5")
            .digest("synthetic-aes".toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            .substring(8, 24).toByteArray(), "AES")
        val publicKey: String = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        lateinit var command: JSONObject
            private set

        fun reply(path: String, wire: JSONObject): String {
            val encrypted = if (path.endsWith("sdkAuth")) {
                val auth = """{"userId":"stsp-user","aesKey":"synthetic-aes","rsaPubKey":"fixture-key"}"""
                Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                    init(Cipher.ENCRYPT_MODE, keyPair.private)
                    doFinal(auth.toByteArray())
                }
            } else {
                val body = JSONObject(String(crypt(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(wire.getString("body")))))
                check(body.getString("vin") == "LAAAAAAAAAAAAAAAA")
                val payload = when (path) {
                    "/app-vehicle/v1/appVehicle/getVehFuns" -> """{"funs":[{"cmdCode":"00784"},{"cmdCode":"00720"},{"cmdCode":"REMOTE_SENTINE_MODE"},{"cmdCode":"STEERING_WHEEL_HEATING"}]}"""
                    "/app-vehicle/v1/appVehicle/remoteControl" -> {
                        command = body
                        """{"sendId":"stsp-seq"}"""
                    }
                    "/app-vehicle/v1/appVehicle/remote/result" -> {
                        check(body.getString("sendId") == "stsp-seq")
                        """{"sendId":"stsp-seq","status":"CMD_SUCCEED"}"""
                    }
                    else -> error("Unexpected STSP request: $path")
                }
                crypt(Cipher.ENCRYPT_MODE, payload.toByteArray())
            }
            return JSONObject().put("status", "SUCCEED").put("errorCode", 200)
                .put("body", Base64.getEncoder().encodeToString(encrypted)).toString()
        }

        private fun crypt(mode: Int, data: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(mode, aes)
            doFinal(data)
        }
    }
}
