package io.github.yigui.fulwin.wristlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import io.github.yigui.fulwin.wristlink.ProximityTrigger.*

class BleProximityEngineTest {
    private val enabled = ProximitySettings(enabled = true)
    private val engine = BleProximityEngine(enabled)

    @Test fun silenceAfterAuthenticationDoesNotSynthesizeDeparture() {
        engine.onAdvertisement(-70, 0)
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-70, 1400))
        assertEquals(NONE, engine.onTick(60_000, allowSignalLoss = false))
        assertEquals(ProximityZone.NEAR, engine.currentZone)
        assertEquals(NONE, engine.onAdvertisement(-95, 61_000))
        assertEquals(NONE, engine.onAdvertisement(-95, 63_000))
        assertEquals(LEAVE_LOCK, engine.onAdvertisement(-95, 65_000))
    }

    @Test fun isolatedSpikeCannotUnlock() {
        assertEquals(NONE, engine.onAdvertisement(-40, 0))
        for (time in 1L..8L) {
            assertEquals(NONE, engine.onAdvertisement(if (time == 5L) -40 else -95, time * 1_200))
        }
        assertEquals(ProximityZone.FAR, engine.currentZone)
    }

    @Test fun approachNeedsElapsedTimeAndFiresOnceDuringStay() {
        assertEquals(NONE, engine.onAdvertisement(-77, 0))
        assertEquals(NONE, engine.onAdvertisement(-77, 1199))
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-77, 1200))
        for (i in 2L..40L) assertEquals(NONE, engine.onAdvertisement(-77, i * 1000))
        assertEquals(ProximityZone.NEAR, engine.currentZone)
    }

    @Test fun threeWeakSmoothedSamplesLockOnce() {
        engine.onAdvertisement(-70, 0)
        engine.onAdvertisement(-70, 1200)
        engine.onAdvertisement(-70, 21_500)
        assertEquals(NONE, engine.onAdvertisement(-95, 22_000))
        assertEquals(NONE, engine.onAdvertisement(-95, 22_500))
        // One strong and one weak initially yield a weak lower median.
        assertEquals(LEAVE_LOCK, engine.onAdvertisement(-95, 23_000))
        assertEquals(NONE, engine.onAdvertisement(-95, 23_500))
    }

    @Test fun timeoutLocksOnlyFromNearAndOnlyOnce() {
        engine.onAdvertisement(-75, 0)
        engine.onAdvertisement(-75, 1200)
        engine.onAdvertisement(-75, 12_000)
        assertEquals(NONE, engine.onTick(23_999))
        assertEquals(LEAVE_LOCK, engine.onTick(24_000))
        assertNull(engine.smoothedRssi)
        assertEquals(NONE, engine.onTick(60_000))
    }

    @Test fun cooldownDefersLeaveLockUntilExpiry() {
        engine.onAdvertisement(-75, 0)
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-75, 1200))
        // Depart within 20s cooldown: enter FAR and defer LEAVE_LOCK
        assertEquals(NONE, engine.onTick(13_200))
        assertEquals(ProximityZone.FAR, engine.currentZone)
        // Once cooldown expires while still FAR, emit the deferred LEAVE_LOCK once
        assertEquals(LEAVE_LOCK, engine.onTick(21_200))
        assertEquals(NONE, engine.onTick(25_000))
        // After next cooldown expires, re-approaching triggers APPROACH_UNLOCK again
        assertEquals(NONE, engine.onAdvertisement(-75, 42_000))
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-75, 43_200))
    }

    @Test fun disabledActionsStillTrackEdges() {
        engine.updateSettings(enabled.copy(autoUnlockOnApproach = false, autoLockOnLeave = false))
        engine.onAdvertisement(-70, 0)
        assertEquals(NONE, engine.onAdvertisement(-70, 1200))
        assertEquals(ProximityZone.NEAR, engine.currentZone)
        assertEquals(NONE, engine.onTick(21_200))
        assertEquals(ProximityZone.FAR, engine.currentZone)
        engine.updateSettings(ProximitySettings())
        engine.onAdvertisement(-60, 30_000)
        assertEquals(NONE, engine.onAdvertisement(-60, 32_000))
        assertEquals(ProximityZone.UNKNOWN, engine.currentZone)
    }

    @Test fun allSensitivityBoundaries() {
        for ((preset, thresholds) in listOf(
            ProximitySensitivity.CLOSE to listOf(-72, -88, 12_000),
            ProximitySensitivity.STANDARD to listOf(-78, -90, 12_000),
            ProximitySensitivity.FAR to listOf(-84, -94, 15_000)
        )) {
            val (near, far, lost) = thresholds
            engine.reset()
            engine.updateSettings(enabled.copy(sensitivity = preset))
            engine.onAdvertisement(near - 1, 0)
            assertEquals(NONE, engine.onAdvertisement(near - 1, 1200))
            engine.onAdvertisement(near, 7000)
            assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(near, 8200))
            for (i in 30L..33L) assertEquals(NONE, engine.onAdvertisement(far + 1, i * 1000))
            assertEquals(NONE, engine.onAdvertisement(far, 34_000))
            assertEquals(NONE, engine.onAdvertisement(far, 35_000))
            assertEquals(NONE, engine.onAdvertisement(far, 36_000))
            assertEquals(LEAVE_LOCK, engine.onAdvertisement(far, 37_000))
            engine.reset()
            engine.onAdvertisement(near, 0)
            assertEquals(NONE, engine.onTick(lost.toLong() - 1))
            assertEquals(ProximityZone.UNKNOWN, engine.currentZone)
            assertEquals(NONE, engine.onTick(lost.toLong()))
            assertEquals(ProximityZone.FAR, engine.currentZone)
        }
    }

    @Test fun staleOrInvalidSamplesCannotCompleteNearStreak() {
        engine.onAdvertisement(-70, 0)
        assertEquals(NONE, engine.onAdvertisement(127, 2000))
        assertEquals(NONE, engine.onAdvertisement(-70, 5001))
        assertEquals(NONE, engine.onAdvertisement(-70, 4999))
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-70, 6201))
    }

    @Test fun resetForNewVehicleClearsCooldownAndZone() {
        engine.onAdvertisement(-75, 0)
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-75, 1200))
        engine.reset()
        assertEquals(ProximityZone.UNKNOWN, engine.currentZone)
        assertNull(engine.smoothedRssi)
        // The next vehicle must not be blocked by the previous vehicle's 20s cooldown.
        assertEquals(NONE, engine.onAdvertisement(-75, 2_000))
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-75, 3_200))
    }

    @Test fun resetForNewVehicleDropsDeferredLeaveLock() {
        engine.onAdvertisement(-75, 0)
        assertEquals(APPROACH_UNLOCK, engine.onAdvertisement(-75, 1200))
        assertEquals(NONE, engine.onTick(13_200))
        assertEquals(ProximityZone.FAR, engine.currentZone)
        engine.reset()
        // The old car's deferred lock must not fire after switching vehicles.
        assertEquals(NONE, engine.onTick(60_000))
        assertEquals(ProximityZone.UNKNOWN, engine.currentZone)
    }
}
