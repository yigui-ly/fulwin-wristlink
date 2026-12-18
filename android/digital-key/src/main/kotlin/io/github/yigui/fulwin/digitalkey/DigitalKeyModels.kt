package io.github.yigui.fulwin.digitalkey

import java.util.Locale

internal fun mask(value: String?, tail: Int = 4): String =
    value?.takeIf { it.isNotBlank() }?.let { if (it.length > tail) "••••" + it.takeLast(tail) else "••••" } ?: "—"

private val compactMac = Regex("[0-9A-F]{12}")
private val separatedMac = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")
fun normalizeMac(value: String?): String? {
    val mac = value?.trim()?.uppercase(Locale.ROOT) ?: return null
    return when {
        compactMac.matches(mac) -> mac
        separatedMac.matches(mac) -> mac.replace(":", "")
        else -> null
    }
}

data class BleVehicleContext(
    val accountScope: String,
    val vin: String,
    val vehicleName: String,
    val platform: String? = null,
    val dkType: String? = null,
    val dkVersion: String? = null,
    val bleMac: String? = null,
    val hostName: String? = null,
    val hasBleConfig: Boolean = false
) {
    init { require(accountScope.isNotBlank() && vin.isNotBlank()) }
    fun maskedMac() = mask(normalizeMac(bleMac))
    fun maskedVin() = mask(vin)
    fun maskedAccountScope() = mask(accountScope)
    fun maskedHostName() = mask(hostName)
    fun matches(address: String?, name: String?): Boolean {
        val mac = normalizeMac(bleMac)
        return (mac != null && mac == normalizeMac(address)) ||
            (!hostName.isNullOrBlank() && hostName.trim().equals(name?.trim(), ignoreCase = true))
    }
    override fun toString() = "BleVehicleContext(account=${maskedAccountScope()}, vin=${maskedVin()}, mac=${maskedMac()})"
}

enum class ProvisioningState { UNKNOWN, MISSING_CONFIG, AWAITING_INVITATION, ELIGIBLE, PROVISIONING, LOCAL_MATERIAL_READY, OUTCOME_UNKNOWN, EXPIRED, REVOKED }
enum class BleLinkState { IDLE, SCANNING, CONNECTING, DISCOVERING_SERVICES, AWAITING_BOND, AUTHENTICATING, AUTHENTICATED, DISCONNECTED }
enum class KeyCapabilityStatus { UNKNOWN, AUTHORIZED, VEHICLE_VERIFIED, UNSUPPORTED }
data class KeyCapability(val status: KeyCapabilityStatus = KeyCapabilityStatus.UNKNOWN, val evidence: String = "暂无本车验证记录")
data class KeyCapabilities(
    val manualUnlock: KeyCapability = KeyCapability(),
    val manualLock: KeyCapability = KeyCapability(),
    val findVehicle: KeyCapability = KeyCapability(),
    val driveAuthorization: KeyCapability = KeyCapability(),
    val passiveEntry: KeyCapability = KeyCapability(),
    val passiveLock: KeyCapability = KeyCapability()
)
enum class KeyBlocker { NONE, NO_VEHICLE_SELECTED, BLE_NOT_SUPPORTED, BLUETOOTH_DISABLED, LOCATION_DISABLED, MISSING_PERMISSIONS, MISSING_PROVISIONING_CONFIG, VENDOR_SDK_REQUIRED, MISSING_KEY_MATERIAL, NOT_AUTHENTICATED, BOND_REQUIRED, ORIGINAL_KEY_RISK }
data class BleProbeResult(
    val matchedName: String?, val deviceAddressMasked: String?, val rssi: Int?,
    val bondState: String, val discoveredServiceUuids: List<String>,
    val hasClassicServiceFff0: Boolean, val hasWriteFff1: Boolean,
    val hasNotifyFff2: Boolean, val hasObserveFfe1: Boolean,
    val probedAtEpochMs: Long, val summary: String
) {
    override fun toString() = "BleProbeResult(device=$deviceAddressMasked, rssi=$rssi, summary=$summary)"
}
enum class KeyAction { UNLOCK, LOCK, FIND_VEHICLE }
enum class KeyOperationStatus { SUBMITTED, VEHICLE_ACKED, VERIFIED, UNKNOWN, REJECTED }
data class KeyOperationRecord(
    val action: String, val channel: String = "BLE", val submittedAtEpochMs: Long,
    val status: KeyOperationStatus, val detail: String
)
data class LocalKeySummary(
    val cardId: String, val validFromMs: Long?, val expiresMs: Long?,
    val issuerVerified: Boolean?, val source: String
) {
    override fun toString() = "LocalKeySummary(cardId=${mask(cardId)}, source=$source)"
}
data class RemoteKeyItem(
    val keyId: String, val deviceName: String, val statusLabel: String,
    val validPeriod: String, val isCurrentDevice: Boolean = false
) {
    override fun toString() = "RemoteKeyItem(keyId=${mask(keyId)}, isCurrentDevice=$isCurrentDevice)"
}
data class KeySnapshot(
    val vehicle: BleVehicleContext? = null,
    val provisioning: ProvisioningState = ProvisioningState.UNKNOWN,
    val link: BleLinkState = BleLinkState.IDLE,
    val capabilities: KeyCapabilities = KeyCapabilities(),
    val blocker: KeyBlocker = KeyBlocker.NO_VEHICLE_SELECTED,
    val blockerMessage: String = "请先选择车辆",
    val probe: BleProbeResult? = null, val lastOperation: KeyOperationRecord? = null,
    val passiveModeEnabled: Boolean = false, val missingPermissions: List<String> = emptyList(),
    val bluetoothEnabled: Boolean = false, val locationEnabled: Boolean = false,
    val updatedAtEpochMs: Long = System.currentTimeMillis(), val demoSimulation: Boolean = false,
    val localConfigLoaded: Boolean = false, val localConfigSummary: String = "未加载",
    val remoteStatusSummary: String? = null, val deviceIdMasked: String = "—", val issuerVerified: Boolean? = null,
    val localKey: LocalKeySummary? = null, val remoteKeys: List<RemoteKeyItem> = emptyList(),
    val backgroundSession: Boolean = false,
    val autoConnectPaused: Boolean = false,
    val commandInFlight: Boolean = false,
    val canSendCommand: Boolean = false
) {
    val hasLocalBleKey: Boolean get() = vehicle != null &&
        vehicle.accountScope != WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE &&
        normalizeMac(vehicle.bleMac) != null && !demoSimulation &&
        provisioning == ProvisioningState.LOCAL_MATERIAL_READY && localKey?.source == "snowball" &&
        localKey.issuerVerified == true

    val canConnectLocally: Boolean get() = hasLocalBleKey && missingPermissions.isEmpty() &&
        bluetoothEnabled && blocker == KeyBlocker.NONE
}

/** Implementations supply evidence from the authorized vendor session for this watch. */
interface DigitalKeyProvider {
    fun activateInvitedKey(vehicle: BleVehicleContext, operationId: String): ProvisioningState
    fun capabilities(vehicle: BleVehicleContext): KeyCapabilities
    fun perform(vehicle: BleVehicleContext, action: KeyAction): KeyOperationRecord
}
