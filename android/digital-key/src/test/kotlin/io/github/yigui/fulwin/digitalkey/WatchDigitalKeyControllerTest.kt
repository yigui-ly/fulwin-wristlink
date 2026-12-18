package io.github.yigui.fulwin.digitalkey

import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchDigitalKeyControllerTest {
    private val vehicle = BleVehicleContext("family-scope", "EXAMPLE-VIN", "fixture", bleMac = "ab:cd:ef:98:76:54",
        hostName = "test-host", hasBleConfig = true)
    private val direct = Executor { it.run() }
    private var starts = 0
    private var reads = 0
    private var writes = 0
    private var stored = VaultStatus()
    private var granted = true
    private lateinit var receive: (ProbeUpdate) -> Unit
    @get:Rule val temp = TemporaryFolder()
    private val controller = createController()
    private fun createController(legacyCardFile: File? = null) = WatchDigitalKeyController(
        { BleEnvironment(true, if (granted) emptyList() else listOf("scan"), true, true) },
        object : KeyStoreView {
            override fun status(vehicle: BleVehicleContext): VaultStatus { reads++; return stored }
            override fun deleteKey(vehicle: BleVehicleContext): Boolean {
                writes++
                val existed = stored != VaultStatus()
                stored = VaultStatus()
                return existed
            }
            override fun setPassive(vehicle: BleVehicleContext, enabled: Boolean) {
                writes++
                stored = stored.copy(passive = enabled)
            }
        }, object : ProbeLink {
            override fun start(vehicle: BleVehicleContext, receive: (ProbeUpdate) -> Unit) {
                starts++
                this@WatchDigitalKeyControllerTest.receive = receive
            }
            override fun disconnect() {}
            override fun close() {}
        }, direct, direct, loadConfig = { BleLocalConfig.parse(fixtureConfig(), 1000) }, deviceId = { "test-watch-5678" },
        legacyCardFile = legacyCardFile, listKeys = { _, _, _, _ -> fail("unexpected cloud request"); emptyList() })
    private fun state() = controller.currentSnapshot()

    @Test fun scannerLeaseCannotBeReleasedByAStaleOwner() {
        val service = Any()
        val probe = Any()
        try {
            assertTrue(BleDiscoveryLease.acquire(service))
            assertFalse(BleDiscoveryLease.acquire(probe))
            BleDiscoveryLease.release(probe)
            assertFalse(BleDiscoveryLease.acquire(probe))
            BleDiscoveryLease.release(service)
            assertTrue(BleDiscoveryLease.acquire(probe))
        } finally {
            BleDiscoveryLease.release(service)
            BleDiscoveryLease.release(probe)
        }
    }

    @Test fun deleteLocalKeyRemovesOnlyMatchingLegacyFileAndInvalidatesProbe() {
        val file = temp.newFile("card.json")
        val selected = createController(file)
        selected.updateVehicleContext(vehicle)
        for (json in listOf("""{"vin":"OTHER"}""", """{"vin":"EXAMPLE-VIN","accountScope":"other"}""", "{}")) {
            file.writeText(json)
            selected.deleteLocalKey()
            assertEquals(json, file.readText())
            assertEquals(KeyOperationStatus.REJECTED, selected.currentSnapshot().lastOperation?.status)
        }
        for (json in listOf("""{"vin":"EXAMPLE-VIN"}""", """{"vin":"EXAMPLE-VIN","accountScope":"family-scope"}""")) {
            file.writeText(json)
            selected.startProbeOrConnect()
            selected.deleteLocalKey()
            receive(ProbeUpdate(BleLinkState.CONNECTING))
            assertFalse(file.exists())
            assertEquals(BleLinkState.DISCONNECTED, selected.currentSnapshot().link)
            assertEquals(KeyOperationStatus.VERIFIED, selected.currentSnapshot().lastOperation?.status)
        }
    }

    @Test fun keyManagementRequiresRealVehicle() {
        controller.deleteLocalKey()
        controller.refreshRemoteKeys()
        assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
        assertTrue(state().remoteStatusSummary!!.contains("选择车辆"))
        controller.updateVehicleContext(vehicle.copy(accountScope = WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE,
            vin = "A".repeat(17)))
        controller.updateSessionCredentials("phone", "sdk", "user")
        controller.deleteLocalKey()
        controller.refreshRemoteKeys()
        assertTrue(state().remoteStatusSummary!!.contains("演示"))
        assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
        assertEquals(0, reads + writes + starts)
    }

    @Test fun localReloadAndRemoteQueryReportActualPrerequisites() {
        controller.updateVehicleContext(vehicle.copy(vin = "A".repeat(17)))
        controller.queryRemoteKeyStatus()
        assertTrue(state().remoteStatusSummary!!.contains("配置"))
        controller.reloadLocalConfig()
        assertTrue(state().localConfigLoaded)
        assertEquals("••••5678", state().deviceIdMasked)
        assertNull(state().remoteStatusSummary)
        controller.queryRemoteKeyStatus()
        assertTrue(state().remoteStatusSummary!!.contains("手机号"))
        controller.updateSessionCredentials("0".repeat(11), "fixture-session", "fixture-user")
        controller.queryRemoteKeyStatus()
        assertTrue(state().remoteStatusSummary!!.contains("已初始化"))
        controller.updateVehicleContext(vehicle.copy(accountScope = "another", vin = "A".repeat(17)))
        assertNull(state().remoteStatusSummary)
        controller.queryRemoteKeyStatus()
        assertTrue(state().remoteStatusSummary!!.contains("手机号"))
        assertEquals(0, writes + starts)
    }

    @Test fun advertisingMatchAndRedaction() {
        assertTrue(vehicle.matches("ABCDEF987654", null))
        assertTrue(vehicle.matches(null, " TEST-HOST "))
        assertFalse(vehicle.matches("ef:98:76:54", null))
        assertFalse(vehicle.copy(bleMac = "xx", hostName = null).matches("xx", null))
        assertFalse(vehicle.toString().contains(vehicle.vin))
        assertFalse(vehicle.toString().contains(vehicle.accountScope))
        assertFalse(vehicle.maskedMac().contains("ABCD"))
        assertTrue(vehicle.maskedMac().endsWith("7654"))
    }
    @Test fun readOnlyRefreshAndActivationGate() {
        controller.updateVehicleContext(vehicle)
        controller.refreshKeyStatus()
        assertEquals(0, writes)
        assertEquals(0, starts)
        assertNull(state().lastOperation)
        controller.activateInvitedKey()
        assertEquals(ProvisioningState.MISSING_CONFIG, state().provisioning)
        assertEquals(KeyBlocker.MISSING_PROVISIONING_CONFIG, state().blocker)
        assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
        controller.perform(KeyAction.UNLOCK)
        assertEquals(KeyBlocker.NOT_AUTHENTICATED, state().blocker)
        assertEquals("BLE", state().lastOperation?.channel)
        assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
    }
    @Test fun oldCallbacksCannotChangeNewAccountOrVehicle() {
        controller.updateVehicleContext(vehicle)
        controller.startProbeOrConnect()
        receive(ProbeUpdate(BleLinkState.DISCOVERING_SERVICES))
        assertEquals(BleLinkState.DISCOVERING_SERVICES, state().link)
        controller.updateVehicleContext(vehicle.copy(accountScope = "second-scope"))
        receive(ProbeUpdate(BleLinkState.CONNECTING))
        assertEquals(BleLinkState.IDLE, state().link)
        assertNull(state().probe)
        assertNull(state().lastOperation)
    }
    @Test fun demoUsesNeitherVaultNorRadioAndNeverCarriesOver() {
        controller.setDemoSimulation(true)
        controller.updateVehicleContext(vehicle.copy(accountScope = WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE))
        controller.startProbeOrConnect()
        controller.setPassiveMode(true)
        assertTrue(state().probe!!.summary.contains("演示"))
        assertEquals(0, reads + writes + starts)
        controller.perform(KeyAction.FIND_VEHICLE)
        assertEquals("DEMO", state().lastOperation?.channel)
        controller.updateVehicleContext(vehicle)
        controller.setDemoSimulation(true)
        assertFalse(state().demoSimulation)
        assertFalse(state().passiveModeEnabled)
        assertNull(state().probe)
        assertNull(state().lastOperation)
        controller.startProbeOrConnect()
        assertEquals(1, starts)
    }
    @Test fun pendingReconciliationSurvivesActivationAndLocalMaterialDoesNotAuthenticate() {
        stored = VaultStatus(ProvisioningState.OUTCOME_UNKNOWN)
        controller.updateVehicleContext(vehicle)
        controller.activateInvitedKey()
        assertEquals(ProvisioningState.OUTCOME_UNKNOWN, state().provisioning)
        stored = VaultStatus(ProvisioningState.LOCAL_MATERIAL_READY)
        controller.refreshKeyStatus()
        assertEquals(KeyBlocker.VENDOR_SDK_REQUIRED, state().blocker)
        controller.perform(KeyAction.LOCK)
        assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
    }
    @Test fun listenerRemovalAndPermissionGate() {
        var calls = 0
        val observer: (KeySnapshot) -> Unit = { calls++ }
        controller.addListener(observer)
        controller.updateVehicleContext(vehicle)
        assertEquals(2, calls)
        controller.removeListener(observer)
        granted = false
        controller.startProbeOrConnect()
        assertEquals(KeyBlocker.MISSING_PERMISSIONS, state().blocker)
        assertEquals(0, starts)
        assertEquals(2, calls)
    }

    @Test fun authenticatedCallbackNeedsCurrentMaterialAndUnknownCommandsStayRejected() {
        controller.updateVehicleContext(vehicle)
        controller.startProbeOrConnect()
        receive(ProbeUpdate(BleLinkState.AUTHENTICATED))
        assertEquals(BleLinkState.DISCONNECTED, state().link)

        stored = VaultStatus(ProvisioningState.LOCAL_MATERIAL_READY)
        controller.startProbeOrConnect()
        receive(ProbeUpdate(BleLinkState.AUTHENTICATED))
        assertEquals(BleLinkState.AUTHENTICATED, state().link)
        for (action in KeyAction.entries) {
            controller.perform(action)
            assertEquals(KeyOperationStatus.REJECTED, state().lastOperation?.status)
        }
        stored = VaultStatus(ProvisioningState.EXPIRED)
        controller.refreshKeyStatus()
        assertEquals(BleLinkState.DISCONNECTED, state().link)
        receive(ProbeUpdate(BleLinkState.AUTHENTICATED))
        assertEquals(BleLinkState.DISCONNECTED, state().link)
    }
}
