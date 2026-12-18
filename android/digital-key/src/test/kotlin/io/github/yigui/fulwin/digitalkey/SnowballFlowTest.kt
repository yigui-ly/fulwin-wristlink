package io.github.yigui.fulwin.digitalkey

import java.util.Base64
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnowballFlowTest {
    @get:Rule val temp = TemporaryFolder()
    private val vehicle = BleVehicleContext("family", "A".repeat(17), "fixture", bleMac = "abcdef123456")
    private val direct = Executor { it.run() }
    private val card = """{"dKey":"fixture"}"""
    private var item = JSONObject()
    private val relays = mutableListOf<FakeRelay>()
    private var cached = ""
    private var legacyReads = 0
    private var legacy: String? = null
    private var failIssue = false
    private var rejectApply = false
    private var failStart = false
    private var denied = false
    private var issues = 0
    private var remote = emptyList<RemoteKeyItem>()
    private var failList = false
    private val calibration = "AB".repeat(32)
    private var fetched: String? = calibration
    private var failCalibrationSave = false
    private var fetches = 0
    private var fetchExecutor = direct
    private var offline = false
    private val vault = object : KeyStoreView {
        override fun status(vehicle: BleVehicleContext) = if (vehicle == this@SnowballFlowTest.vehicle)
            item.vaultStatus() else VaultStatus()
        override fun setPassive(vehicle: BleVehicleContext, enabled: Boolean) { item.put("passive", enabled) }
        override fun offlineVehicle() = vehicle.takeIf { item.vaultStatus().snowball }
        override fun deleteKey(vehicle: BleVehicleContext): Boolean {
            assertEquals(this@SnowballFlowTest.vehicle, vehicle)
            val root = JSONObject().put("accounts", JSONObject().put(vehicle.accountScope, JSONObject().put(vehicle.vin, item)))
            return root.removeKeyRecord(vehicle).also { item = JSONObject() }
        }
        override fun snowballCardJson(vehicle: BleVehicleContext) =
            if (vehicle == this@SnowballFlowTest.vehicle) item.snowballJson() else null
        override fun snowballDeviceId(vehicle: BleVehicleContext, onResolved: (String, Int) -> Unit): String? {
            assertEquals(this@SnowballFlowTest.vehicle, vehicle)
            return item.snowballDeviceId({ cached }, { "serial" }, onResolved)
        }
        override fun allowsLegacyCard() = JSONObject().put("accounts",
            JSONObject().put(vehicle.accountScope, JSONObject().put(vehicle.vin, item))).allowsLegacySnowball()
        override fun beginProvisioning(vehicle: BleVehicleContext): String {
            item.put("pending", "test-operation")
            return "test-operation"
        }
        override fun reconcileRejected(vehicle: BleVehicleContext, operationId: String) {
            assertEquals(operationId, item.remove("pending"))
        }
        override fun saveSnowballCard(vehicle: BleVehicleContext, operationId: String, cardJsonWithDKey: String,
                                      metadata: String, validFrom: Long, expires: Long, issuerVerified: Boolean,
                                      deviceId: String, calibrationHex: String) {
            assertEquals(this@SnowballFlowTest.vehicle, vehicle)
            item.storeSnowball(operationId, cardJsonWithDKey, metadata, validFrom, expires, issuerVerified,
                deviceId, calibrationHex)
        }
        override fun calibrationHex(vehicle: BleVehicleContext) = item.calibrationHex()
        override fun saveCalibration(vehicle: BleVehicleContext, calibrationHex: String) {
            assertEquals(this@SnowballFlowTest.vehicle, vehicle)
            if (failCalibrationSave) throw java.io.IOException("vault unavailable")
            item.storeCalibration(calibrationHex)
        }
    }
    private inner class FakeRelay(val action: KeyAction?, val deviceId: String, var hex: String) : KeyRelay {
        override var gattAttempted = true
        override fun updateCalibration(hex: String) { this.hex = hex }
        override var onLink: (BleLinkState) -> Unit = {}
        override var onOutcome: (Boolean, String) -> Unit = { _, _ -> }
        override var onLog: ((String) -> Unit)? = null
        var stops = 0
        var silent = false
        val commands = mutableListOf<KeyAction>()
        val commandSources = mutableListOf<Boolean>()
        var retryAllowed: () -> Boolean = { false }
        override fun startBackground(mac: String, canRetry: () -> Boolean) {
            retryAllowed = canRetry
            silent = true
            start(mac, 45)
        }
        override fun sendAction(action: KeyAction, automatic: Boolean): Boolean {
            commandSources.add(automatic)
            return commands.add(action)
        }
        override fun readRssi(receive: (Int) -> Unit) = receive(-68)
        override fun start(mac: String, seconds: Long) {
            assertEquals("AB:CD:EF:12:34:56", mac)
            if (failStart) error("start")
        }
        override fun stop() { stops++ }
    }
    private val controller = createController()
    private fun createController(diag: BleDiagLogger = BleDiagLogger(null)) = WatchDigitalKeyController(
        { BleEnvironment(true, if (denied) listOf("scan") else emptyList(), true, true) },
        vault, object : ProbeLink {
            override fun start(vehicle: BleVehicleContext, receive: (ProbeUpdate) -> Unit) = error("probe")
            override fun disconnect() = Unit
            override fun close() = Unit
        }, direct, direct, diag = diag,
        snbpsAuthToken = { assertEquals(vehicle.accountScope, it); "cached" },
        cacheSnbpsAuthToken = { scope, token -> assertEquals(vehicle.accountScope, scope); cached = token },
        snbpsSerialNumber = { "serial" },
        issueCard = { selected, credentials, token, serial, beforeApply ->
            assertEquals(vehicle, selected)
            assertEquals("sdk", credentials.sdkToken)
            assertEquals("phone", credentials.phone)
            assertEquals("cached", token)
            assertEquals("serial", serial)
            issues++
            beforeApply()
            if (rejectApply) throw SnbpsProvisionException("apply", 200, "rejected", "private-error")
            if (failIssue) throw SnbpsProvisionException("execute2", message = "private-error")
            IssuedCard(card, "fixture-id", "vse", "uuid", "{}", "refreshed", deviceId = "issued-device",
                calibrationHex = calibration)
        },
        calibrationWorker = Executor { fetchExecutor.execute(it) },
        fetchCalibration = { vin, cardId, session, token, serial ->
            fetches++
            assertEquals(vehicle.vin, vin)
            assertEquals("fixture-id", cardId)
            assertEquals("sdk", session.sdkToken)
            assertEquals("cached", token)
            assertEquals("serial", serial)
            if (offline) throw java.io.IOException("offline")
            fetched
        },
        newHceRelay = { json, _, action, deviceId, hex ->
            assertEquals(card, json)
            FakeRelay(action, deviceId, hex).also(relays::add)
        },
        legacyCard = { legacyReads++; legacy },
        listKeys = { vin, credentials, token, serial ->
            assertEquals(vehicle.vin, vin)
            assertEquals("sdk", credentials.sdkToken)
            assertEquals("cached", token)
            assertEquals("serial", serial)
            if (failList) error("private-error")
            remote
        }
    )

    init {
        controller.updateVehicleContext(vehicle)
        controller.updateSessionCredentials("phone", "sdk", "user")
    }

    private fun snapshot() = controller.currentSnapshot()

    @Test fun retriesOnlyApplyToConnectOnlyHandshakes() {
        fun delays(background: Boolean) = (0..3).map { handshakeRetryDelayMs(background, true, true, it) }
        assertEquals(listOf(1_000L, null, null, null), delays(true))
        assertEquals(listOf(1_200L, 2_500L, 5_000L, null), delays(false))
        for (background in listOf(true, false)) {
            assertNull(handshakeRetryDelayMs(background, false, true, 0))
            assertNull(handshakeRetryDelayMs(background, true, false, 0))
        }
    }

    @Test fun resultOnlyCountsTerminalBackgroundHandshakeFailures() {
        controller.activateInvitedKey()
        val attempt = controller.connectInBackground(vehicle)
        val relay = relays.single()
        assertTrue(relay.retryAllowed())
        assertEquals(BackgroundConnectResult.CANCELLED, controller.connectInBackground(vehicle).getNow(null))
        relay.onLink(BleLinkState.DISCOVERING_SERVICES)
        relay.onLink(BleLinkState.CONNECTING)
        assertFalse(attempt.isDone)
        relay.onLink(BleLinkState.DISCONNECTED)
        relay.onOutcome(false, "disconnected")
        assertEquals(BackgroundConnectResult.FAILED, attempt.getNow(null))
        val next = controller.connectInBackground(vehicle)
        relays.last().onLink(BleLinkState.AUTHENTICATED)
        relays.last().onOutcome(false, "disconnected")
        assertEquals(BackgroundConnectResult.AUTHENTICATED, next.getNow(null))
        val paused = controller.connectInBackground(vehicle)
        controller.pauseBackground(vehicle)
        assertFalse(relays.last().retryAllowed())
        assertEquals(BackgroundConnectResult.CANCELLED, paused.getNow(null))
        controller.setPassiveMode(true)
        val manualStop = controller.connectInBackground(vehicle)
        controller.disconnect()
        assertFalse(relays.last().retryAllowed())
        assertEquals(BackgroundConnectResult.CANCELLED, manualStop.getNow(null))
    }

    @Test fun latePreparationRejectionLogsElapsedTimeAndReleasesRequest() {
        val controller = createController(BleDiagLogger(temp.root))
        controller.updateVehicleContext(vehicle)
        controller.updateSessionCredentials("phone", "sdk", "user")
        controller.activateInvitedKey()
        var checks = 0
        val result = controller.connectInBackground(vehicle) { ++checks < 3 }
        assertEquals(3, checks)
        assertTrue(relays.isEmpty())
        assertEquals(BackgroundConnectResult.CANCELLED, result.getNow(null))
        val log = temp.root.resolve("ble-diag-current.log").readText()
        assertTrue(log.contains("reason=expired_request"))
        assertTrue(log.contains("elapsedMs="))
        assertFalse(log.contains(vehicle.vin))
        val noBond = controller.connectInBackground(vehicle)
        relays.single().gattAttempted = false
        relays.single().onOutcome(false, "bond-required")
        assertEquals(BackgroundConnectResult.CANCELLED, noBond.getNow(null))
        failStart = true
        assertEquals(BackgroundConnectResult.CANCELLED, controller.connectInBackground(vehicle).getNow(null))
        controller.close()
        assertEquals(BackgroundConnectResult.CANCELLED, controller.connectInBackground(vehicle).getNow(null))
    }

    @Test fun passivePreferenceSurvivesRestoreAndExplicitEnableClearsPause() {
        controller.activateInvitedKey()
        controller.connectInBackground(vehicle)
        controller.setPassiveMode(false)
        assertEquals(1, relays.single().stops)
        assertFalse(item.getBoolean("passive"))
        assertFalse(snapshot().passiveModeEnabled)
        controller.updateVehicleContext(null)
        controller.restoreOfflineVehicle(vehicle.accountScope)
        controller.refreshKeyStatus()
        assertFalse(snapshot().passiveModeEnabled)
        controller.connectInBackground(vehicle)
        assertEquals(1, relays.size)
        controller.setPassiveMode(true)
        controller.disconnect()
        assertTrue(snapshot().autoConnectPaused)
        controller.setPassiveMode(true)
        assertTrue(item.getBoolean("passive"))
        assertTrue(snapshot().passiveModeEnabled)
        assertFalse(snapshot().autoConnectPaused)
        controller.connectInBackground(vehicle)
        assertTrue(relays.last().silent)
        assertEquals(2, relays.size)
    }

    @Test fun commandSourceIsIndependentOfConnectionAndAutomationNeverStartsACommandLink() {
        val controller = createController(BleDiagLogger(temp.root))
        controller.updateVehicleContext(vehicle)
        controller.updateSessionCredentials("phone", "sdk", "user")
        controller.activateInvitedKey()
        controller.performForVehicle(vehicle, KeyAction.UNLOCK, requireConnected = false, automatic = true)
        assertTrue(relays.isEmpty())
        controller.connectBleKey()
        val manual = relays.single()
        manual.onLink(BleLinkState.AUTHENTICATED)
        controller.performForVehicle(vehicle, KeyAction.LOCK, requireConnected = true, automatic = true)
        manual.onOutcome(true, "vehicle-acked")
        controller.performForVehicle(vehicle, KeyAction.UNLOCK, requireConnected = true)
        assertEquals(listOf(true, false), manual.commandSources)
        assertEquals(listOf(KeyAction.LOCK, KeyAction.UNLOCK), manual.commands)
        manual.onOutcome(true, "vehicle-acked")
        manual.onOutcome(false, "disconnected")
        controller.connectInBackground(vehicle)
        val log = temp.root.resolve("ble-diag-current.log").readText()
        assertTrue(log.contains("start action=CONNECT source=manual"))
        assertTrue(log.contains("sendAction action=LOCK source=auto"))
        assertTrue(log.contains("sendAction action=UNLOCK source=manual"))
        assertTrue(log.contains("start action=CONNECT source=auto"))
        for (secret in listOf(vehicle.vin, vehicle.bleMac!!, "AB:CD:EF:12:34:56", card, "issued-device"))
            assertFalse(log.contains(secret, ignoreCase = true))
    }

    @Test fun backgroundIsConnectOnlyAndOfflineCommandsReuseOneAuthenticatedGatt() {
        controller.activateInvitedKey()
        controller.updateSessionCredentials(null, null, null)
        val previous = snapshot().lastOperation
        controller.connectInBackground(vehicle)
        controller.connectInBackground(vehicle)
        controller.startProbeOrConnect()
        val relay = relays.single()
        assertTrue(relay.silent)
        assertNull(relay.action)
        assertTrue(snapshot().backgroundSession)
        assertFalse(snapshot().canSendCommand)
        relay.onLink(BleLinkState.AUTHENTICATED)
        assertTrue(snapshot().canSendCommand)
        assertEquals(previous, snapshot().lastOperation)
        var rssi = 0
        controller.readConnectedRssi { rssi = it }
        assertEquals(-68, rssi)
        controller.performForVehicle(vehicle.copy(accountScope = "other"), KeyAction.UNLOCK, true)
        controller.performForVehicle(vehicle, KeyAction.UNLOCK, true) { false }
        assertTrue(relay.commands.isEmpty())
        for (action in KeyAction.entries) {
            controller.performForVehicle(vehicle, action, true)
            assertTrue(snapshot().commandInFlight)
            assertFalse(snapshot().canSendCommand)
            controller.performForVehicle(vehicle, action, true)
            relay.onOutcome(true, "vehicle-acked")
            assertTrue(snapshot().canSendCommand)
            assertEquals(KeyOperationStatus.VEHICLE_ACKED, snapshot().lastOperation?.status)
        }
        assertEquals(KeyAction.entries.toList(), relay.commands)
        assertTrue(relay.commandSources.none { it })
        assertEquals(1, relays.size)
        val receipt = snapshot().lastOperation
        relay.onOutcome(false, "disconnected")
        controller.performForVehicle(vehicle, KeyAction.UNLOCK, true)
        assertEquals(1, relays.size)
        assertEquals(receipt, snapshot().lastOperation)
        assertFalse(snapshot().backgroundSession)
    }

    @Test fun backgroundDoesNotPairWithMissingOrUnusableKeysAndHonorsExplicitStop() {
        controller.connectInBackground(vehicle)
        controller.activateInvitedKey()
        controller.connectInBackground(vehicle.copy(bleMac = "000000000000"))
        denied = true
        controller.connectInBackground(vehicle)
        denied = false
        controller.setPassiveMode(false)
        controller.connectInBackground(vehicle)
        assertTrue(relays.isEmpty())
        controller.setPassiveMode(true)
        controller.connectInBackground(vehicle)
        controller.disconnect()
        controller.connectInBackground(vehicle)
        assertEquals(1, relays.single().stops)
        controller.connectBleKey()
        controller.stopBackgroundConnection()
        assertEquals(0, relays.last().stops)
        assertFalse(relays.last().silent)
    }

    @Test fun serviceShutdownDefersClosingUntilReceiptAndNeverResendsOnLoss() {
        controller.activateInvitedKey()
        controller.connectInBackground(vehicle)
        val relay = relays.single()
        relay.onLink(BleLinkState.AUTHENTICATED)
        controller.performForVehicle(vehicle, KeyAction.LOCK, true)
        controller.stopBackgroundConnection()
        assertEquals(0, relay.stops)
        relay.onOutcome(false, "disconnected")
        assertEquals(1, relay.stops)
        assertEquals(KeyOperationStatus.UNKNOWN, snapshot().lastOperation?.status)
        controller.connectInBackground(vehicle)
        relays.last().onLink(BleLinkState.AUTHENTICATED)
        assertTrue(relays.last().commands.isEmpty())
        assertEquals(KeyOperationStatus.UNKNOWN, snapshot().lastOperation?.status)
    }

    @Test fun staleScanAndNotificationCannotAffectNewTargetOrResumeAfterPause() {
        controller.activateInvitedKey()
        controller.connectInBackground(vehicle) { false }
        assertTrue(relays.isEmpty())
        controller.connectInBackground(vehicle)
        controller.pauseBackground(vehicle.copy(vin = "another"))
        assertEquals(0, relays.single().stops)
        controller.pauseBackground(vehicle)
        assertEquals(1, relays.single().stops)
        controller.connectInBackground(vehicle)
        assertEquals(1, relays.size)
        controller.connectBleKey()
        assertFalse(snapshot().autoConnectPaused)
        assertEquals(2, relays.size)
    }

    @Test fun vaultRestoresOnlySelectedVerifiedValidSnowballCard() {
        controller.activateInvitedKey()
        val selection = JSONObject().put("scope", vehicle.accountScope).put("vin", vehicle.vin).put("mac", vehicle.bleMac)
        val root = JSONObject().put("selection", selection).put("accounts",
            JSONObject().put(vehicle.accountScope, JSONObject().put(vehicle.vin, item)))
        assertEquals(vehicle.vin, root.offlineVehicle()?.vin)
        controller.restoreOfflineVehicle("another")
        assertNull(snapshot().vehicle)
        controller.restoreOfflineVehicle()
        assertEquals(vehicle, snapshot().vehicle)
        selection.put("scope", "another")
        assertNull(root.offlineVehicle())
        selection.put("scope", vehicle.accountScope)
        item.put("issuerVerified", false)
        assertNull(root.offlineVehicle())
        item.put("issuerVerified", true).put("expires", 1L)
        assertNull(root.offlineVehicle())
        item.put("expires", Long.MAX_VALUE).put("pending", "issue")
        assertNull(root.offlineVehicle())
        item.remove("pending")
        root.removeKeyRecord(vehicle)
        assertNull(root.offlineVehicle())
    }

    private fun installOlderCard() {
        item.put("pending", "id").storeSnowball("id", card, "fixture-id", 0, Long.MAX_VALUE, true)
        item.remove("calibration")
        controller.refreshKeyStatus()
    }

    @Test fun calibrationIsStoredWithTheCardAndUsedOfflineWithoutAnotherFetch() {
        controller.activateInvitedKey()
        assertEquals(calibration, JSONObject(item.toString()).calibrationHex())
        controller.refreshRemoteKeys()
        controller.updateSessionCredentials(null, null, null)
        controller.connectBleKey()
        assertEquals(calibration, relays.single().hex)
        assertEquals(0, fetches)
        assertFalse(snapshot().toString().contains(calibration))
        assertThrows(IllegalArgumentException::class.java) { item.storeCalibration("00") }
        assertEquals(calibration, item.calibrationHex())
        assertThrows(IllegalArgumentException::class.java) { JSONObject().storeCalibration(calibration) }
    }

    @Test fun remoteRefreshBackfillsExistingCardAndNextActionUsesTheCache() {
        installOlderCard()
        assertNull(item.calibrationHex())
        controller.refreshRemoteKeys()
        assertEquals(calibration, JSONObject(item.toString()).calibrationHex())
        controller.refreshRemoteKeys()
        controller.perform(KeyAction.LOCK)
        assertEquals(calibration, relays.single().hex)
        assertEquals(1, fetches)
        assertEquals(0, issues)
        assertEquals(card, item.snowballJson())
    }

    @Test fun localConnectionRetriesMissingCalibrationWithoutBlockingOfflineUse() {
        installOlderCard()
        controller.updateSessionCredentials("phone", null, "user")
        controller.connectBleKey()
        assertEquals("", relays.single().hex)
        assertEquals(0, fetches)
        controller.disconnect()
        controller.updateSessionCredentials("phone", "sdk", "user")
        offline = true
        controller.perform(KeyAction.LOCK)
        assertEquals("", relays.last().hex)
        assertEquals(BleLinkState.CONNECTING, snapshot().link)
        assertNull(item.calibrationHex())
        controller.disconnect()
        offline = false
        controller.connectBleKey()
        assertEquals(calibration, relays.last().hex)
        assertEquals(calibration, item.calibrationHex())
        assertEquals(2, fetches)
    }

    @Test fun slowLookupIsSharedWithTheConnectingRelayAndCannotRestoreDeletedCards() {
        installOlderCard()
        val queued = mutableListOf<Runnable>()
        fetchExecutor = Executor { queued.add(it) }
        controller.refreshRemoteKeys()
        controller.connectBleKey()
        assertEquals("", relays.single().hex)
        assertEquals(BleLinkState.CONNECTING, snapshot().link)
        queued.single().run()
        assertEquals(calibration, relays.single().hex)
        assertEquals(calibration, item.calibrationHex())
        controller.disconnect()
        item.remove("calibration")
        controller.connectBleKey()
        assertEquals(2, queued.size)
        controller.deleteLocalKey()
        queued.last().run()
        assertNull(item.calibrationHex())
        assertEquals("", relays.last().hex)
    }

    @Test fun malformedCalibrationDoesNotFailListOrBleAndIsNeverCached() {
        installOlderCard()
        fetched = "xx".repeat(32)
        remote = listOf(RemoteKeyItem("fixture-id", "watch", "active", "—"))
        controller.refreshRemoteKeys()
        assertTrue(snapshot().remoteKeys.single().isCurrentDevice)
        controller.connectBleKey()
        assertEquals("", relays.single().hex)
        assertNull(item.calibrationHex())
    }

    @Test fun switchingAccountsOrVehiclesDiscardsQueuedLookupsBeforeSendingThem() {
        installOlderCard()
        val queued = mutableListOf<Runnable>()
        fetchExecutor = Executor { queued.add(it) }
        controller.refreshRemoteKeys()
        controller.updateSessionCredentials(null, null, null)
        queued.single().run()
        assertNull(item.calibrationHex())
        controller.updateSessionCredentials("phone", "sdk", "user")
        controller.connectBleKey()
        controller.updateVehicleContext(vehicle.copy(vin = "B".repeat(17)))
        assertEquals(2, queued.size)
        queued.last().run()
        assertEquals(0, fetches)
        assertNull(item.calibrationHex())
        assertEquals("", relays.single().hex)
    }

    @Test fun cacheWriteFailureStillAllowsUsingFreshCalibration() {
        installOlderCard()
        failCalibrationSave = true
        controller.connectBleKey()
        assertNull(item.calibrationHex())
        assertEquals(calibration, relays.single().hex)
        assertEquals(BleLinkState.CONNECTING, snapshot().link)
    }

    @Test fun localKeySummaryReportsExpiredAndIncompleteMetadataWithoutExposingMaterial() {
        assertNull(item.put("passive", true).localKeySummary())
        assertNull(item.put("pending", "op").localKeySummary())
        item.storeSnowball("op", card, "fixture-id", 10, 20, false)
        val expected = LocalKeySummary("fixture-id", 10, 20, false, "snowball")
        assertEquals(expected, item.localKeySummary())
        controller.refreshKeyStatus()
        assertEquals(ProvisioningState.EXPIRED, snapshot().provisioning)
        assertEquals(expected, snapshot().localKey)
        assertFalse(snapshot().toString().contains("fixture-id"))
        val partial = JSONObject().put("material", "private").put("validFrom", JSONObject.NULL)
            .put("expires", "bad").put("issuerVerified", "false")
        assertEquals(LocalKeySummary("—", null, null, null, "classic"), partial.localKeySummary())
    }

    @Test fun deleteLocalKeyStopsRelayAndIgnoresItsLateReceipts() {
        controller.activateInvitedKey()
        assertEquals("fixture-id", snapshot().localKey?.cardId)
        assertNotNull(snapshot().localKey?.validFromMs)
        assertNull(snapshot().localKey?.expiresMs)
        remote = listOf(RemoteKeyItem("fixture-id", "watch", "active", "—"))
        controller.refreshRemoteKeys()
        assertTrue(snapshot().remoteKeys.single().isCurrentDevice)
        controller.perform(KeyAction.LOCK)
        val relay = relays.single()
        controller.deleteLocalKey()
        relay.onOutcome(true, "vehicle-acked")
        relay.onLink(BleLinkState.AUTHENTICATED)
        assertEquals(1, relay.stops)
        assertEquals(BleLinkState.DISCONNECTED, snapshot().link)
        assertNull(snapshot().localKey)
        assertNull(snapshot().issuerVerified)
        assertNull(item.snowballJson())
        assertEquals("fixture-id", snapshot().remoteKeys.single().keyId)
        val result = requireNotNull(snapshot().lastOperation)
        assertEquals("DELETE", result.action)
        assertEquals("LOCAL", result.channel)
        assertEquals(KeyOperationStatus.VERIFIED, result.status)
        assertEquals("已清除本表蓝牙钥匙（不影响手机原钥匙）", result.detail)
        controller.perform(KeyAction.LOCK)
        assertEquals(1, relays.size)
        assertEquals(1, issues)
    }

    @Test fun deleteOnlyRemovesSelectedRecordAndNeverClearsPendingIssuance() {
        val vehicles = JSONObject().put(vehicle.vin, item).put("other-vin", JSONObject())
        val other = JSONObject().put(vehicle.vin, JSONObject())
        val root = JSONObject().put("accounts", JSONObject().put(vehicle.accountScope, vehicles).put("other", other))
            .put("identity", "watch")
        assertTrue(root.removeKeyRecord(vehicle))
        assertFalse(root.removeKeyRecord(vehicle))
        assertFalse(vehicles.has(vehicle.vin))
        assertTrue(vehicles.has("other-vin"))
        assertTrue(other.has(vehicle.vin))
        assertEquals("watch", root.getString("identity"))

        failIssue = true
        controller.activateInvitedKey()
        controller.deleteLocalKey()
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
        assertEquals(ProvisioningState.OUTCOME_UNKNOWN, snapshot().provisioning)
        assertTrue(item.has("pending"))
    }

    @Test fun remoteKeysAreClearedOnFailureOrSessionChangeAndNeverIssueCards() {
        controller.refreshRemoteKeys()
        assertTrue(snapshot().remoteKeys.isEmpty())
        assertTrue(snapshot().remoteStatusSummary!!.contains("暂无"))
        remote = listOf(RemoteKeyItem("private-id", "private-name", "active", "—"))
        controller.refreshRemoteKeys()
        assertEquals(remote, snapshot().remoteKeys)
        assertNull(snapshot().remoteStatusSummary)
        assertFalse(snapshot().toString().contains("private-"))
        failList = true
        controller.refreshRemoteKeys()
        assertTrue(snapshot().remoteKeys.isEmpty())
        assertTrue(snapshot().remoteStatusSummary!!.contains("失败"))
        assertFalse(snapshot().toString().contains("private-error"))
        failList = false
        controller.refreshRemoteKeys()
        controller.updateSessionCredentials(null, null, null)
        assertTrue(snapshot().remoteKeys.isEmpty())
        assertEquals(0, issues)
    }

    @Test fun activationStoresOnlyValidatedMaterialAndPreventsDuplicateIssues() {
        val states = mutableListOf<ProvisioningState>()
        controller.addListener { states.add(it.provisioning) }
        controller.activateInvitedKey()
        assertTrue(ProvisioningState.PROVISIONING in states)
        assertEquals(ProvisioningState.LOCAL_MATERIAL_READY, states.last())
        assertEquals(KeyBlocker.NONE, snapshot().blocker)
        assertEquals(KeyOperationStatus.VERIFIED, snapshot().lastOperation?.status)
        assertEquals("refreshed", cached)
        assertEquals("fixture-id", item.getString("metadata"))
        assertTrue(item.getBoolean("issuerVerified"))
        assertEquals(card, item.snowballJson())
        assertFalse(item.has("pending"))
        controller.activateInvitedKey()
        assertEquals(1, issues)
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
    }

    private fun tokenFor(deviceId: String): String {
        val payload = JSONObject().put("deviceId", deviceId).toString().toByteArray()
        return "header.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload)}.signature"
    }

    @Test fun legacyTokenFallbackIsReadOnlyAndNeverOverridesScopedToken() {
        val legacyToken = tokenFor("old-device")
        val scopedToken = tokenFor("scoped-device")
        val root = JSONObject().put("snbpsAuthToken", legacyToken)
        assertEquals(legacyToken, root.snbpsAuthToken("family"))
        assertFalse(root.has("snbpsTokens"))
        val scoped = JSONObject().put("other", scopedToken)
        root.put("snbpsTokens", scoped)
        for (value in listOf(null, JSONObject.NULL, "", "  ")) {
            scoped.put("family", value)
            val before = root.toString()
            assertEquals("old-device", item.snowballDeviceId({ root.snbpsAuthToken("family") }, { error("no serial") }))
            assertEquals(before, root.toString())
        }
        scoped.put("family", scopedToken)
        assertEquals(scopedToken, root.snbpsAuthToken("family"))
        assertEquals(legacyToken, root.getString("snbpsAuthToken"))
        root.remove("snbpsAuthToken")
        assertNull(root.snbpsAuthToken("missing"))
    }

    @Test fun deviceIdDiagnosticsReportOnlyTheSelectedSourceAndLength() {
        val diagnostics = mutableListOf<Pair<String, Int>>()
        fun resolve() = item.snowballDeviceId({ cached }, { "fallback" }) { source, length ->
            diagnostics.add(source to length)
        }
        item.put("deviceId", "fixture")
        cached = tokenFor("claim")
        assertEquals("fixture", resolve())
        item.remove("deviceId")
        assertEquals("claim", resolve())
        cached = ""
        assertEquals("fallback", resolve())
        assertEquals(listOf("card" to 7, "jwt" to 5, "serial" to 8), diagnostics)
    }

    @Test fun issuedDeviceIdStaysWithCardAcrossTokenChangesAndBothRelayModes() {
        controller.activateInvitedKey()
        assertEquals("issued-device", item.getString("deviceId"))
        cached = tokenFor("another-device")
        controller.connectBleKey()
        assertNull(relays.single().action)
        assertEquals("issued-device", relays.single().deviceId)
        controller.disconnect()
        controller.perform(KeyAction.LOCK)
        assertEquals(KeyAction.LOCK, relays.last().action)
        assertEquals("issued-device", relays.last().deviceId)
        assertFalse(snapshot().toString().contains("issued-device"))
    }

    @Test fun legacyCardUsesTokenClaimThenSerialWhenClaimIsUnavailable() {
        item.put("pending", "id").storeSnowball("id", card, "fixture-id", 0, Long.MAX_VALUE, true)
        item.remove("deviceId")
        cached = tokenFor("token-device")
        controller.connectBleKey()
        assertEquals("token-device", relays.single().deviceId)
        controller.disconnect()
        item.put("deviceId", "  ")
        cached = tokenFor("  ")
        controller.perform(KeyAction.LOCK)
        assertEquals("serial", relays.last().deviceId)
        assertEquals("serial", item.snowballDeviceId({ "invalid" }, { "serial" }))
        assertNull(item.snowballDeviceId({ null }, { " " }))
    }

    @Test fun failedIssuanceRequiresReconciliationAndNeverFallsBack() {
        legacy = card
        failIssue = true
        controller.activateInvitedKey()
        assertEquals(ProvisioningState.OUTCOME_UNKNOWN, snapshot().provisioning)
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
        assertFalse(snapshot().toString().contains("private-error"))
        assertNull(item.snowballJson())
        controller.activateInvitedKey()
        controller.perform(KeyAction.UNLOCK)
        assertEquals(1, issues)
        assertEquals(0, legacyReads)
        assertTrue(relays.isEmpty())
    }

    @Test fun actionsReportLinkAndVehicleOutcomeSeparately() {
        controller.activateInvitedKey()
        for (action in KeyAction.entries) {
            controller.perform(action)
            val relay = relays.last()
            assertEquals(action, relay.action)
            assertEquals(BleLinkState.CONNECTING, snapshot().link)
            for (state in listOf(BleLinkState.AUTHENTICATING, BleLinkState.AUTHENTICATED)) {
                relay.onLink(state)
                assertEquals(state, snapshot().link)
                assertEquals(KeyOperationStatus.SUBMITTED, snapshot().lastOperation?.status)
            }
            relay.onOutcome(true, "vehicle-acked")
            assertEquals(BleLinkState.DISCONNECTED, snapshot().link)
            assertEquals(action.name, snapshot().lastOperation?.action)
            assertEquals(KeyOperationStatus.VEHICLE_ACKED, snapshot().lastOperation?.status)
            relay.onOutcome(false, "late")
            assertEquals(KeyOperationStatus.VEHICLE_ACKED, snapshot().lastOperation?.status)
        }
        assertEquals(0, legacyReads)
    }

    @Test fun stopsOnLifecycleChangesAndIgnoresCallbacksFromPreviousSessions() {
        controller.activateInvitedKey()
        controller.perform(KeyAction.LOCK)
        val first = relays.last()
        controller.disconnect()
        controller.disconnect()
        assertEquals(1, first.stops)
        controller.perform(KeyAction.FIND_VEHICLE)
        first.onOutcome(true, "late")
        first.onLink(BleLinkState.AUTHENTICATED)
        assertEquals(BleLinkState.CONNECTING, snapshot().link)
        val second = relays.last()
        second.onLink(BleLinkState.DISCONNECTED)
        controller.updateSessionCredentials("phone", "changed-token", "user")
        assertEquals(0, second.stops)
        controller.updateSessionCredentials("new-phone", "sdk", "new-user")
        assertEquals(1, second.stops)
        controller.perform(KeyAction.UNLOCK)
        val third = relays.last()
        controller.updateVehicleContext(vehicle.copy(accountScope = "other"))
        third.onOutcome(true, "late")
        assertEquals(1, third.stops)
        assertNull(snapshot().lastOperation)
        legacy = card
        controller.perform(KeyAction.UNLOCK)
        assertEquals(0, legacyReads)
        controller.updateVehicleContext(vehicle)
        controller.perform(KeyAction.LOCK)
        controller.close()
        controller.close()
        assertEquals(4, relays.size)
        assertEquals(1, relays.last().stops)
    }

    @Test fun legacyOnlyWhenEmptyAndRadioAllowed() {
        legacy = card
        denied = true
        controller.perform(KeyAction.LOCK)
        assertEquals(KeyBlocker.MISSING_PERMISSIONS, snapshot().blocker)
        denied = false
        controller.updateVehicleContext(vehicle.copy(bleMac = "bad"))
        controller.perform(KeyAction.UNLOCK)
        assertEquals(0, legacyReads)
        controller.updateVehicleContext(vehicle)
        controller.perform(KeyAction.LOCK)
        assertEquals(1, legacyReads)
        relays.single().onOutcome(false, "vehicle-rejected")
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
        item.put("pending", "id").storeSnowball("id", card, "test", 10, 20, true)
        assertNull(item.snowballJson())
        controller.perform(KeyAction.UNLOCK)
        assertEquals(1, legacyReads)
        assertEquals(1, relays.size)
    }

    @Test fun definitiveRejectionAllowsRetryWithoutSavingAnInvalidCard() {
        rejectApply = true
        controller.activateInvitedKey()
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
        assertFalse(item.has("pending"))
        assertFalse(item.has("material"))
        rejectApply = false
        controller.activateInvitedKey()
        assertEquals(KeyOperationStatus.VERIFIED, snapshot().lastOperation?.status)
    }

    @Test fun losingPermissionsStopsActiveRelayAndDoesNotLeaveSubmittedOperation() {
        controller.activateInvitedKey()
        controller.perform(KeyAction.LOCK)
        denied = true
        controller.refreshKeyStatus()
        assertEquals(1, relays.single().stops)
        assertEquals(KeyBlocker.MISSING_PERMISSIONS, snapshot().blocker)
        assertEquals(BleLinkState.DISCONNECTED, snapshot().link)
        assertEquals(KeyOperationStatus.UNKNOWN, snapshot().lastOperation?.status)
    }

    @Test fun invalidMaterialAndWrongTransactionDoNotClearPendingRecord() {
        item.put("pending", "id")
        assertThrows(IllegalArgumentException::class.java) {
            item.storeSnowball("other", card, "test", 10, 20, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            item.storeSnowball("id", "{}", "test", 10, 20, true, deviceId = "uncommitted")
        }
        assertEquals("id", item.getString("pending"))
        assertFalse(item.has("material"))
        assertFalse(item.has("deviceId"))
        item.storeSnowball("id", card, "test", 10, 20, true)
        assertEquals(ProvisioningState.UNKNOWN, item.vaultStatus(9).provisioning)
        assertEquals(ProvisioningState.LOCAL_MATERIAL_READY, item.vaultStatus(10).provisioning)
        assertEquals(ProvisioningState.EXPIRED, item.vaultStatus(20).provisioning)
    }

    @Test fun failedStartStopsPartialRelay() {
        controller.activateInvitedKey()
        failStart = true
        controller.perform(KeyAction.UNLOCK)
        assertEquals(1, relays.single().stops)
        assertEquals(BleLinkState.DISCONNECTED, snapshot().link)
        assertEquals(KeyOperationStatus.REJECTED, snapshot().lastOperation?.status)
    }

    @Test fun confirmCompletionRequiresBothSuccessfulWritesOnTheSameCharacteristic() {
        for (failure in listOf("apdu", "confirm", null)) {
            val queue = RelayWrites()
            val target = Any()
            var confirmations = 0
            val reply = RelayWrites.Job(target, "apdu", byteArrayOf())
            val confirm = RelayWrites.Job(target, "confirm", SnowballWire.CONFIRM_BODY) { confirmations++ }
            queue.enqueue(reply)
            queue.enqueue(confirm)
            assertSame(reply, queue.startNext())
            assertSame(reply, queue.acknowledge(target, failure != "apdu"))
            assertEquals(0, confirmations)
            if (failure != "apdu") {
                assertSame(confirm, queue.startNext())
                assertNull(queue.acknowledge(Any(), true))
                assertEquals(0, confirmations)
                assertSame(confirm, queue.acknowledge(target, failure != "confirm"))
            }
            assertNull(queue.startNext())
            assertNull(queue.acknowledge(target, true))
            assertEquals(if (failure == null) 1 else 0, confirmations)
        }
    }

    @Test fun mixedWritesWaitForMatchingCallbackAndResetDropsPendingWork() {
        val queue = RelayWrites()
        val descriptor = RelayWrites.Job(Any(), "cccd", byteArrayOf())
        val reply = RelayWrites.Job(Any(), "reply", byteArrayOf())
        queue.enqueue(descriptor)
        assertSame(descriptor, queue.startNext())
        queue.enqueue(reply)
        assertNull(queue.startNext())
        assertNull(queue.acknowledge(reply.target, true))
        assertNull(queue.startNext())
        assertSame(descriptor, queue.acknowledge(descriptor.target, true))
        assertSame(reply, queue.startNext())
        assertNull(queue.acknowledge(descriptor.target, true))
        queue.enqueue(reply)
        queue.clear()
        assertNull(queue.acknowledge(reply.target, true))
        assertNull(queue.startNext())
    }

    @Test fun mergeReplacesExistingKeyAndPreservesNestedFields() {
        val raw = """{"dKey":"old","inner":{"dKey":"nested","value":"}"}}"""
        val updated = JSONObject(SnbpsWire.mergeDKey(raw, "new"))
        assertEquals(2, updated.length())
        assertEquals("new", updated.getString("dKey"))
        assertEquals("nested", updated.getJSONObject("inner").getString("dKey"))
        assertThrows(org.json.JSONException::class.java) { SnbpsWire.mergeDKey("[]", "new") }
    }

    @Test fun invalidCmacRejectsCiphertextBeforeDecryption() {
        val key = ByteArray(16) { it.toByte() }
        val ciphertext = ByteArray(32) { it.toByte() }
        val mac = SnbpsWire.aesCmac(key, SnbpsWire.sha256(ciphertext))
        verifyCardCmac(key, ciphertext, mac)
        ciphertext[0] = 1
        for (invalid in listOf(mac, mac.copyOf(8), byteArrayOf())) {
            val error = assertThrows(SnbpsProvisionException::class.java) {
                verifyCardCmac(key, ciphertext, invalid)
            }
            assertEquals("execute2", error.stage)
            assertFalse(error.message.orEmpty().contains(SnbpsWire.hex(mac)))
        }
    }

    @Test fun actionsUseTheSameFunctionAndStateInCommandAndExecute() {
        val expected = mapOf(KeyAction.UNLOCK to "0002810101", KeyAction.LOCK to "0002810100",
            KeyAction.FIND_VEHICLE to "0608810103")
        for (action in KeyAction.entries) {
            val (func, state) = SnowballWire.rke(action)
            val command = SnowballWire.rkePlain(func, state)
            val execute = SnowballWire.executePlain(func, state, ByteArray(4))
            assertEquals(expected[action], BleFrameCodec.hex(command.copyOfRange(7, 12)))
            assertArrayEquals(command.copyOfRange(7, 12), execute.copyOfRange(7, 12))
        }
    }

    @Test fun handshakeDeadlineOnlyExpiresDuringHandshakeAfterElapsedDeadline() {
        assertFalse(handshakeDeadlineExceeded(nowMs = 44_999L, deadlineMs = 45_000L, inHandshake = true))
        assertTrue(handshakeDeadlineExceeded(nowMs = 45_000L, deadlineMs = 45_000L, inHandshake = true))
        assertTrue(handshakeDeadlineExceeded(nowMs = 75_345L, deadlineMs = 45_000L, inHandshake = true))
        assertFalse(handshakeDeadlineExceeded(nowMs = 75_345L, deadlineMs = 45_000L, inHandshake = false))
        assertFalse(handshakeDeadlineExceeded(nowMs = 75_345L, deadlineMs = 0L, inHandshake = true))
    }
}
