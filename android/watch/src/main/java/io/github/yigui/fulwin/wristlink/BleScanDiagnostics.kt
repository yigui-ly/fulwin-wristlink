package io.github.yigui.fulwin.wristlink

import io.github.yigui.fulwin.digitalkey.BleLinkState
import io.github.yigui.fulwin.digitalkey.BleVehicleContext
import io.github.yigui.fulwin.digitalkey.KeySnapshot

internal const val ADVERTISEMENT_MAX_AGE_MS = 8_000L

internal fun BleLinkState.scanPauseReason(): String? = when (this) {
    BleLinkState.CONNECTING, BleLinkState.DISCOVERING_SERVICES, BleLinkState.AWAITING_BOND,
    BleLinkState.AUTHENTICATING -> "connecting"
    BleLinkState.AUTHENTICATED -> "authenticated"
    else -> null
}

// A scan registration may end as soon as CONNECTING is published. Its epoch only owns scan callbacks.
internal fun ProximityRuntimeState.requestRejection(
    started: Boolean, vehicle: BleVehicleContext, key: KeySnapshot, session: SessionUiModel, ageMs: Long
): String? = when {
    !started -> "service_stopped"
    key.vehicle != vehicle -> "vehicle_mismatch"
    !backgroundKeyEnabled -> "bg_disabled"
    // Freshness gates initial preparation. One in-session retry can outlive that advertisement.
    !key.backgroundSession && ageMs !in 0L..ADVERTISEMENT_MAX_AGE_MS -> "stale"
    else -> key.backgroundDisabledReason(session)
}

/** Keep bond lookup lazy and reserve a retry only for an otherwise eligible advertisement. */
internal fun BleReconnectPolicy.rejectionReason(
    now: Long, seen: Long, rssi: Int, backgroundEnabled: Boolean, key: KeySnapshot,
    target: BleVehicleContext, connectable: Boolean, bonded: () -> Boolean
): String? = when {
    now - seen !in 0L..ADVERTISEMENT_MAX_AGE_MS -> "stale"
    rssi !in -127..-1 -> "invalid_rssi"
    rssi < -92 -> "weak_rssi"
    !backgroundEnabled -> "bg_disabled"
    key.vehicle != target -> "vehicle_mismatch"
    !key.canConnectLocally -> "cannot_connect_locally"
    key.backgroundSession || (key.link != BleLinkState.IDLE && key.link != BleLinkState.DISCONNECTED) -> "link_busy"
    !connectable -> "not_connectable"
    !bonded() -> "not_bonded"
    !reserve(now, rssi) -> "backoff"
    else -> null
}

/** Per-target counts. Alternating refusal reasons cannot bypass the per-reason limit. */
internal class ScanRejections {
    private class Counter(var hits: Long = 0, var lastLog: Long? = null)
    private val counts = mutableMapOf<String, Counter>()

    fun reset() = counts.clear()

    fun record(reason: String, now: Long): Long? {
        val counter = counts.getOrPut(reason) { Counter() }
        counter.hits++
        if (counter.lastLog?.let { now - it < 10_000L } == true) return null
        counter.lastLog = now
        return counter.hits
    }
}

internal fun ProximityRuntimeState.scanDiagnostics(key: KeySnapshot): String =
    "passiveModeEnabled=${key.passiveModeEnabled} autoConnectPaused=${key.autoConnectPaused} " +
        "backgroundKeyEnabled=$backgroundKeyEnabled proximityEnabled=${settings.enabled} " +
        "backgroundLocationGranted=$backgroundLocationGranted scanning=$scanning link=${key.link}"
