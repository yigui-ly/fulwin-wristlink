package io.github.yigui.fulwin.wristlink

import io.github.yigui.fulwin.digitalkey.BleLinkState
import io.github.yigui.fulwin.digitalkey.BleVehicleContext
import io.github.yigui.fulwin.digitalkey.KeyAction
import io.github.yigui.fulwin.digitalkey.KeySnapshot
import io.github.yigui.fulwin.digitalkey.normalizeMac

enum class CommandChannel { BLE, CLOUD, UNAVAILABLE }

internal fun SessionUiModel.selectedKeyVehicle(): BleVehicleContext? {
    val car = selectedCar ?: return null
    if (stage != AuthStage.COCKPIT || accountScope.isBlank() || car.vin.isBlank()) return null
    return BleVehicleContext(accountScope, car.vin, car.modelName, car.platform.takeIf { it >= 0 }?.toString(),
        car.dkType, car.dkVersion, car.bleMac, car.hostName, car.hasBleConfig)
}

internal val SessionUiModel.canRestoreOffline: Boolean get() = !demo && selectedCar == null &&
    (stage == AuthStage.COCKPIT || stage == AuthStage.START || stage == AuthStage.LOGIN ||
        (stage == AuthStage.CAR_PICKER && errorMessage != null))

internal fun SessionUiModel.matchesKey(vehicle: BleVehicleContext?): Boolean {
    if (demo || vehicle == null) return false
    if (canRestoreOffline) return (accountScope.isBlank() || accountScope == vehicle.accountScope) &&
        (cars.isEmpty() || cars.any { it.vin == vehicle.vin && normalizeMac(it.bleMac) == normalizeMac(vehicle.bleMac) })
    val selected = selectedKeyVehicle() ?: return false
    return selected.accountScope == vehicle.accountScope && selected.vin == vehicle.vin &&
        normalizeMac(selected.bleMac) != null && normalizeMac(selected.bleMac) == normalizeMac(vehicle.bleMac)
}

internal fun KeySnapshot.backgroundDisabledReason(session: SessionUiModel): String? = when {
    vehicle == null -> "no_vehicle"
    !session.matchesKey(vehicle) -> "vehicle_mismatch"
    !hasLocalBleKey -> "no_local_key"
    autoConnectPaused -> "auto_paused"
    !passiveModeEnabled -> "passive_disabled"
    else -> null
}

internal fun KeySnapshot.backgroundEnabled(session: SessionUiModel) = backgroundDisabledReason(session) == null

/** Cached identity is enough for manual control. Automation also needs the original account scope. */
internal fun SessionUiModel.proximityTarget(key: KeySnapshot?): BleVehicleContext? {
    if (stage != AuthStage.COCKPIT || demo || !loggedIn || accountScope.isBlank()) return null
    selectedKeyVehicle()?.let { return it }
    if (!offlineBleMode || key?.hasLocalBleKey != true || !matchesKey(key.vehicle)) return null
    return key.vehicle
}

/** Decide once, before submission. Never replay a rejected command or uncertain receipt on another channel. */
internal object CommandChannelRouter {
    fun keyAction(action: CloudAction): KeyAction? = when (action) {
        CloudAction.Unlock -> KeyAction.UNLOCK
        CloudAction.Lock -> KeyAction.LOCK
        CloudAction.FindCar -> KeyAction.FIND_VEHICLE
        else -> null
    }

    fun route(action: CloudAction, session: SessionUiModel, key: KeySnapshot, online: Boolean,
              automatic: Boolean = false): CommandChannel {
        val sameTarget = session.matchesKey(key.vehicle)
        if (automatic && session.proximityTarget(key) == null)
            return CommandChannel.UNAVAILABLE
        if (session.pending || session.submittingCommand || (sameTarget && key.commandInFlight))
            return CommandChannel.UNAVAILABLE
        val local = keyAction(action) != null && sameTarget && key.canConnectLocally
        if (local && key.canSendCommand) return CommandChannel.BLE
        // P0 security gate: automatic unlock requires an authenticated BLE key session;
        // unauthenticated RSSI/MAC broadcasts must never trigger cloud unlock.
        if (automatic && action == CloudAction.Unlock) return CommandChannel.UNAVAILABLE
        val cloud = session.stage == AuthStage.COCKPIT && session.selectedCar != null &&
            session.snapshot?.capabilities?.supports(action) == true &&
            (session.demo || (session.loggedIn && !session.offlineBleMode && online))
        if (local && !automatic && !cloud && key.link in setOf(BleLinkState.IDLE, BleLinkState.DISCONNECTED)) {
            return CommandChannel.BLE
        }
        return if (cloud && !session.busy) CommandChannel.CLOUD
            else CommandChannel.UNAVAILABLE
    }
}
