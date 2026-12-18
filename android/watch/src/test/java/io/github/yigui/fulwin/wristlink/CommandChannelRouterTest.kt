package io.github.yigui.fulwin.wristlink

import io.github.yigui.fulwin.digitalkey.*
import io.github.yigui.fulwin.wristlink.CommandChannel.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommandChannelRouterTest {
    private val car = CloudCar("fixture", "fixture", "test", 1, true, true, bleMac = "ab:cd:12:34:56:78")
    private val cloud = SessionUiModel(stage = AuthStage.COCKPIT, selectedCar = car, accountScope = "family",
        loggedIn = true, offlineBleMode = false,
        snapshot = cloudSnapshot(JSONObject(), 1, VehicleCapabilities(true, canUnlock = true, canLock = true,
            canFindCar = true, canTailgate = true, tailgateModes = setOf(true))))
    private val target = requireNotNull(cloud.selectedKeyVehicle()).copy(bleMac = "ABCD12345678")
    private val key = KeySnapshot(vehicle = target, provisioning = ProvisioningState.LOCAL_MATERIAL_READY,
        blocker = KeyBlocker.NONE, bluetoothEnabled = true, link = BleLinkState.AUTHENTICATED,
        localKey = LocalKeySummary("fixture", null, null, true, "snowball"), canSendCommand = true,
        passiveModeEnabled = true)
    private val router = CommandChannelRouter

    @Test fun scanReasonsExplainDisabledBackgroundWithoutChangingConsent() {
        assertNull(key.backgroundDisabledReason(cloud))
        assertEquals("auto_paused", key.copy(autoConnectPaused = true).backgroundDisabledReason(cloud))
        assertEquals("passive_disabled", key.copy(passiveModeEnabled = false).backgroundDisabledReason(cloud))
        assertEquals("vehicle_mismatch", key.backgroundDisabledReason(cloud.copy(accountScope = "other")))
        assertEquals("no_vehicle", KeySnapshot().backgroundDisabledReason(cloud))
        assertEquals("no_local_key", key.copy(localKey = null).backgroundDisabledReason(cloud))
        val line = ProximityRuntimeState(settings = ProximitySettings(enabled = true)).scanDiagnostics(key)
        for (field in listOf("passiveModeEnabled=true", "autoConnectPaused=false", "backgroundKeyEnabled=false",
            "proximityEnabled=true", "backgroundLocationGranted=false", "scanning=false", "link=AUTHENTICATED"))
            assertTrue(line.contains(field))
        for (privateField in listOf(target.vin, target.accountScope, target.bleMac!!))
            assertFalse(line.contains(privateField))
    }

    @Test fun onlyEligibleAdvertisementsReserveRetriesAndReadBondState() {
        val policy = BleReconnectPolicy()
        val idle = key.copy(link = BleLinkState.DISCONNECTED, canSendCommand = false)
        var reads = 0
        fun reason(current: KeySnapshot = idle, seen: Long = 10_000L, rssi: Int = -60,
                   enabled: Boolean = true, connectable: Boolean = true, bonded: Boolean = true) =
            policy.rejectionReason(10_000L, seen, rssi, enabled, current, target, connectable) {
                reads++
                bonded
            }
        assertEquals("stale", reason(seen = 1999))
        assertEquals("stale", reason(seen = 10001))
        assertEquals("invalid_rssi", reason(rssi = 0))
        assertEquals("weak_rssi", reason(rssi = -93))
        assertEquals("link_busy", reason(idle.copy(backgroundSession = true)))
        assertEquals("bg_disabled", reason(enabled = false))
        assertEquals("vehicle_mismatch", reason(idle.copy(vehicle = target.copy(vin = "other"))))
        assertEquals("cannot_connect_locally", reason(idle.copy(bluetoothEnabled = false)))
        assertEquals("link_busy", reason(key))
        assertEquals("not_connectable", reason(connectable = false))
        assertEquals(0, reads)
        assertEquals("not_bonded", reason(bonded = false))
        assertNull(reason(seen = 2000))
        assertEquals("backoff", reason())
    }

    @Test fun scanRejectionsAreCountedPerReasonAcrossInterleavedBursts() {
        val rejections = ScanRejections()
        assertEquals(1L, rejections.record("link_busy", 0))
        assertEquals(1L, rejections.record("backoff", 1))
        repeat(9999) {
            assertNull(rejections.record("link_busy", it + 1L))
            assertNull(rejections.record("backoff", it + 2L))
        }
        assertEquals(10001L, rejections.record("link_busy", 10_000))
        assertEquals(10001L, rejections.record("backoff", 10_001))
        rejections.reset()
        assertEquals(1L, rejections.record("link_busy", 10_002))
    }

    @Test fun actionsMatchActualProtocolAndTailgateStaysCloudOnly() {
        val actions = mapOf(CloudAction.Lock to KeyAction.LOCK, CloudAction.Unlock to KeyAction.UNLOCK,
            CloudAction.FindCar to KeyAction.FIND_VEHICLE)
        actions.forEach { (action, mapped) ->
            assertEquals(mapped, router.keyAction(action))
            assertEquals(BLE, router.route(action, cloud, key, true))
            assertEquals(BLE, router.route(action, cloud.copy(snapshot = null, busy = true), key, false))
            assertEquals(BLE, router.route(action, SessionUiModel(), key, false))
        }
        assertNull(router.keyAction(CloudAction.Tailgate(true)))
        assertEquals(CLOUD, router.route(CloudAction.Tailgate(true), cloud, key, true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Tailgate(true), cloud, key, false))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Tailgate(true), cloud.copy(loggedIn = false), key, true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Tailgate(true), cloud.copy(offlineBleMode = true), key, true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.WindowOpen, cloud, key, true))
    }

    @Test fun readinessIncludesMatchingVaultIdentityAndRealPermissions() {
        for (invalid in listOf(key.copy(vehicle = target.copy(accountScope = "other")),
            key.copy(vehicle = target.copy(vin = "another")), key.copy(vehicle = target.copy(bleMac = "1234567890AB")),
            key.copy(missingPermissions = listOf("scan")), key.copy(bluetoothEnabled = false),
            key.copy(localKey = key.localKey!!.copy(source = "classic")),
            key.copy(provisioning = ProvisioningState.EXPIRED), key.copy(provisioning = ProvisioningState.REVOKED))) {
            assertEquals(CLOUD, router.route(CloudAction.Lock, cloud, invalid, true))
            assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, cloud, invalid, false))
        }
        assertFalse(key.backgroundEnabled(cloud.copy(demo = true)))
        assertFalse(key.backgroundEnabled(cloud.copy(stage = AuthStage.CAR_PICKER)))
        assertFalse(key.copy(autoConnectPaused = true).backgroundEnabled(cloud))
        assertTrue(key.backgroundEnabled(SessionUiModel()))
    }

    @Test fun offlineManualCanConnectButAutomaticCannotQueueDelayedUnlock() {
        val idle = key.copy(canSendCommand = false, link = BleLinkState.DISCONNECTED)
        assertEquals(BLE, router.route(CloudAction.Unlock, SessionUiModel(), idle, false))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Unlock, SessionUiModel(), key, false, true))
        val failedRestore = cloud.copy(stage = AuthStage.CAR_PICKER, selectedCar = null,
            cars = listOf(car), errorMessage = "offline")
        assertEquals(BLE, router.route(CloudAction.Lock, failedRestore, key, false))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, failedRestore.copy(cars = listOf(
            car.copy(vin = "different"))), key, false))
        assertEquals(BLE, router.route(CloudAction.Unlock, cloud, idle, false))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Unlock, cloud, idle, true, automatic = true))
        assertEquals(CLOUD, router.route(CloudAction.Lock, cloud, idle, true, automatic = true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Unlock, cloud, idle, false, automatic = true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, cloud.copy(pending = true), key, true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, cloud.copy(submittingCommand = true), key, true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, cloud, key.copy(commandInFlight = true), true))
        assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, cloud.copy(demo = true), key, true, true))
    }

    @Test fun coldOfflineAutomationNeedsTheSameSignedInAccountAndAValidKey() {
        val offline = cloud.copy(selectedCar = null, snapshot = null, offlineBleMode = true)
        assertEquals(target, offline.proximityTarget(key))
        assertEquals(BLE, router.route(CloudAction.Lock, offline, key, false, automatic = true))
        for (other in listOf(offline.copy(accountScope = "other"), offline.copy(loggedIn = false),
            offline.copy(stage = AuthStage.LOGIN), offline.copy(demo = true))) {
            assertNull(other.proximityTarget(key))
            assertEquals(UNAVAILABLE, router.route(CloudAction.Lock, other, key, false, automatic = true))
        }
        assertNull(offline.proximityTarget(key.copy(provisioning = ProvisioningState.REVOKED)))
    }

    @Test fun pausingScanForHandshakeKeepsTheRequestValidAndDisconnectResumesDiscovery() {
        val runtime = ProximityRuntimeState(backgroundKeyEnabled = true, scanning = false)
        for (link in listOf(BleLinkState.CONNECTING, BleLinkState.DISCOVERING_SERVICES,
            BleLinkState.AWAITING_BOND, BleLinkState.AUTHENTICATING)) {
            assertEquals("connecting", link.scanPauseReason())
            val connecting = key.copy(link = link, backgroundSession = true, canSendCommand = false)
            assertNull(runtime.requestRejection(true, target, connecting, cloud, 9_000))
            assertEquals("auto_paused", runtime.requestRejection(true, target,
                connecting.copy(autoConnectPaused = true), cloud, 9_000))
        }
        assertEquals("authenticated", BleLinkState.AUTHENTICATED.scanPauseReason())
        assertNull(BleLinkState.DISCONNECTED.scanPauseReason())
        assertNull(BleLinkState.IDLE.scanPauseReason())
        assertNull(runtime.requestRejection(true, target, key, cloud, 8_000))
        assertEquals("stale", runtime.requestRejection(true, target, key, cloud, 8_001))
        assertEquals("service_stopped", runtime.requestRejection(false, target, key, cloud, 1))
        assertEquals("bg_disabled", runtime.copy(backgroundKeyEnabled = false)
            .requestRejection(true, target, key, cloud, 1))
        assertEquals("auto_paused", runtime.requestRejection(true, target, key.copy(autoConnectPaused = true), cloud, 1))
        assertEquals("vehicle_mismatch", runtime.requestRejection(true, target, key, cloud.copy(accountScope = "other"), 1))
    }

    @Test fun onlyFreshBondedStrongSignalsCanBreakDistantBackoffAfterDebounce() {
        val policy = BleReconnectPolicy()
        val idle = key.copy(link = BleLinkState.DISCONNECTED, canSendCommand = false)
        fun reason(now: Long, rssi: Int, age: Long = 0, connectable: Boolean = true, bonded: Boolean = true) =
            policy.rejectionReason(now, now - age, rssi, true, idle, target, connectable) { bonded }
        assertNull(reason(0, -92))
        policy.failed(500, -92)
        assertEquals("backoff", reason(2_999, -70))
        assertEquals("backoff", reason(3_000, -76))
        assertEquals("stale", reason(9_000, -75, age = 8_001))
        assertEquals("not_connectable", reason(9_000, -75, connectable = false))
        assertEquals("not_bonded", reason(9_000, -75, bonded = false))
        assertNull(reason(9_000, -75))
        policy.failed(10_000, -75)
        // Consecutive failure count is preserved across bands (2nd failure in NEAR -> 6s backoff),
        // and the single near-range override has already been consumed.
        assertEquals("backoff", reason(15_999, -65))
        assertNull(reason(16_000, -75))
        policy.failed(17_000, -86)
        assertEquals("backoff", reason(20_000, -65))
    }

    @Test fun resumeSignalLossWindowPreventsFalseLeaveLockAfterScanPause() {
        val engine = BleProximityEngine(
            ProximitySettings(enabled = true, autoUnlockOnApproach = true, autoLockOnLeave = true),
        )
        engine.onAdvertisement(-60, 0)
        assertEquals(ProximityTrigger.APPROACH_UNLOCK, engine.onAdvertisement(-60, 1_500))
        // Simulate a 20s scan pause during handshake, then scan resumes at t=21_500.
        engine.resumeSignalLossWindow(21_500)
        assertEquals(ProximityTrigger.NONE, engine.onTick(21_600, allowSignalLoss = true))
        assertEquals(ProximityTrigger.NONE, engine.onTick(33_499, allowSignalLoss = true))
        // Only after a full lostTimeoutMs (12_000ms) from scan resume should LEAVE_LOCK fire.
        assertEquals(ProximityTrigger.LEAVE_LOCK, engine.onTick(33_500, allowSignalLoss = true))
    }

    @Test fun repeatedReservationsAloneNeverIncreaseTheFailureDelay() {
        val policy = BleReconnectPolicy()
        repeat(8) { assertTrue(policy.reserve(3_000L * it, -90)) }
        policy.failed(45_000, -90)
        assertFalse(policy.reserve(59_999, -90))
        assertTrue(policy.reserve(60_000, -90))
        policy.reset()
        assertTrue(policy.reserve(60_001, -90))
    }

    @Test fun consecutiveFailuresBackOffFromDisconnectAndCapBySignalRange() {
        for ((rssi, delays) in listOf(
            -75 to listOf(3_000, 6_000, 12_000, 15_000, 15_000),
            -85 to listOf(5_000, 10_000, 20_000, 30_000, 30_000),
            -86 to listOf(15_000, 30_000, 60_000, 60_000))) {
            val policy = BleReconnectPolicy()
            var now = 0L
            assertTrue(policy.reserve(now, rssi))
            for (delay in delays) {
                now += 45_000
                policy.failed(now, rssi)
                now += delay
                assertFalse(policy.reserve(now - 1, rssi))
                assertTrue(policy.reserve(now, rssi))
            }
        }
    }
}
