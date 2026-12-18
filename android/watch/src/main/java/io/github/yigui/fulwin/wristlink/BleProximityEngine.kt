package io.github.yigui.fulwin.wristlink

enum class ProximitySensitivity(val nearThresholdDbm: Int, val farThresholdDbm: Int, val lostTimeoutMs: Long) {
    CLOSE(-72, -88, 12_000L),
    STANDARD(-78, -90, 12_000L),
    FAR(-84, -94, 15_000L)
}

data class ProximitySettings(
    val enabled: Boolean = false,
    val autoUnlockOnApproach: Boolean = true,
    val autoLockOnLeave: Boolean = true,
    val sensitivity: ProximitySensitivity = ProximitySensitivity.STANDARD
)

enum class ProximityZone { UNKNOWN, NEAR, FAR }
enum class ProximityTrigger { NONE, APPROACH_UNLOCK, LEAVE_LOCK }

/** Supply monotonic milliseconds for both advertisements and ticks. */
class BleProximityEngine(settings: ProximitySettings, private val cooldownMs: Long = 20_000L) {
    var currentZone = ProximityZone.UNKNOWN
        private set
    var smoothedRssi: Int? = null
        private set
    private var settings = settings
    private val samples = ArrayDeque<Pair<Long, Int>>(3)
    private var nearSince: Long? = null
    private var farHits = 0
    private var lastSeen: Long? = null
    private var lastTrigger: Long? = null
    private var pendingLeaveLock = false

    fun updateSettings(value: ProximitySettings) {
        if (settings.sensitivity != value.sensitivity) clearSamples()
        if (settings.enabled != value.enabled) reset()
        if (!value.autoLockOnLeave) pendingLeaveLock = false
        settings = value
    }

    private fun clearSamples() {
        samples.clear()
        smoothedRssi = null
        nearSince = null
        farHits = 0
    }

    fun reset() {
        clearObservation()
        lastTrigger = null
    }

    internal fun clearObservation() {
        currentZone = ProximityZone.UNKNOWN
        clearSamples()
        lastSeen = null
        pendingLeaveLock = false
    }

    private fun prune(nowMs: Long) {
        while (samples.isNotEmpty() && nowMs - samples.first().first > 5_000L) samples.removeFirst()
        if (samples.isEmpty()) clearSamples()
        else {
            val sorted = samples.map { it.second }.sorted()
            // Use the lower median while the window fills so one strong packet cannot unlock.
            smoothedRssi = sorted[(sorted.size - 1) / 2]
        }
    }

    fun onAdvertisement(rssi: Int, nowMs: Long): ProximityTrigger {
        if (!settings.enabled || rssi !in -127..-1 || lastSeen?.let { nowMs < it } == true)
            return ProximityTrigger.NONE
        prune(nowMs)
        if (samples.size == 3) samples.removeFirst()
        samples.addLast(nowMs to rssi)
        lastSeen = nowMs
        prune(nowMs)
        val signal = requireNotNull(smoothedRssi)
        val thresholds = settings.sensitivity
        if (signal >= thresholds.nearThresholdDbm) {
            farHits = 0
            val since = nearSince
            if (since == null) nearSince = nowMs
            else if (nowMs - since >= 1_200L) return enter(ProximityZone.NEAR, nowMs)
        } else {
            nearSince = null
            if (signal <= thresholds.farThresholdDbm) {
                farHits = (farHits + 1).coerceAtMost(3)
                if (farHits == 3) return enter(ProximityZone.FAR, nowMs)
            } else farHits = 0
        }
        return ProximityTrigger.NONE
    }

    private var signalLossResumeAt: Long = 0L

    fun resumeSignalLossWindow(nowMs: Long) {
        signalLossResumeAt = nowMs
    }

    fun onTick(nowMs: Long, allowSignalLoss: Boolean = true): ProximityTrigger {
        prune(nowMs)
        if (pendingLeaveLock && currentZone == ProximityZone.FAR && settings.enabled && settings.autoLockOnLeave) {
            if (lastTrigger?.let { nowMs - it < cooldownMs } != true) {
                pendingLeaveLock = false
                lastTrigger = nowMs
                return ProximityTrigger.LEAVE_LOCK
            }
        }
        // A connected car may stop advertising. Missing GATT samples are not evidence of departure.
        if (!allowSignalLoss) return ProximityTrigger.NONE
        val seen = lastSeen ?: return ProximityTrigger.NONE
        val lossAnchor = maxOf(seen, signalLossResumeAt)
        if (nowMs - lossAnchor < settings.sensitivity.lostTimeoutMs) return ProximityTrigger.NONE
        return enter(ProximityZone.FAR, nowMs)
    }

    private fun enter(zone: ProximityZone, nowMs: Long): ProximityTrigger {
        val old = currentZone
        currentZone = zone
        if (zone == ProximityZone.NEAR) pendingLeaveLock = false
        if (zone == old) return ProximityTrigger.NONE
        val inCooldown = lastTrigger?.let { nowMs - it < cooldownMs } == true
        if (inCooldown) {
            if (old == ProximityZone.NEAR && zone == ProximityZone.FAR && settings.autoLockOnLeave) {
                pendingLeaveLock = true
            }
            return ProximityTrigger.NONE
        }
        val trigger = when {
            zone == ProximityZone.NEAR && settings.autoUnlockOnApproach -> ProximityTrigger.APPROACH_UNLOCK
            old == ProximityZone.NEAR && settings.autoLockOnLeave -> ProximityTrigger.LEAVE_LOCK
            else -> return ProximityTrigger.NONE
        }
        lastTrigger = nowMs
        return trigger
    }
}

/** Attempts are driven by fresh advertisements, never by a reconnect timer alone. */
internal class BleReconnectPolicy {
    private enum class Range(val firstMs: Long, val capMs: Long) {
        NEAR(3_000, 15_000), MIDDLE(5_000, 30_000), FAR(15_000, 60_000)
    }

    private fun range(rssi: Int) = when {
        rssi >= -75 -> Range.NEAR
        rssi < -85 -> Range.FAR
        else -> Range.MIDDLE
    }

    private var pendingUntil = 0L
    private var retryAfter = 0L
    private var failedRssi: Int? = null
    private var failures = 0
    private var nearOverrideUsed = false

    fun reset() {
        pendingUntil = 0L
        retryAfter = 0L
        failedRssi = null
        failures = 0
        nearOverrideUsed = false
    }

    // A queued or rejected request only debounces advertisements. It is not a failed handshake.
    fun reserve(now: Long, rssi: Int): Boolean {
        if (now < pendingUntil) return false
        val previous = failedRssi
        if (now < retryAfter && previous != null) {
            val canBreak = !nearOverrideUsed && range(previous) != Range.NEAR &&
                range(rssi) == Range.NEAR && rssi - previous >= 10
            if (!canBreak) return false
            nearOverrideUsed = true
        }
        pendingUntil = now + 3_000L
        return true
    }

    fun failed(now: Long, rssi: Int) {
        failures = (failures + 1).coerceAtMost(8)
        val band = range(rssi)
        val delayMs = (band.firstMs shl (failures - 1).coerceAtMost(4)).coerceAtMost(band.capMs)
        failedRssi = rssi
        retryAfter = now + delayMs
    }
}
