package io.github.yigui.fulwin.wristlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleProximityPrefsTest {
    @Test fun scopePrefixCombinesAccountAndVin() {
        assertEquals("13800000000_LSVA1234567890_", BleProximityPrefs.scopePrefix("13800000000", "LSVA1234567890"))
    }

    @Test fun scopesForDifferentVehiclesNeverCollide() {
        val first = BleProximityPrefs.scopePrefix("account", "VIN-A")
        val second = BleProximityPrefs.scopePrefix("account", "VIN-B")
        assertNotEquals(first, second)
    }

    @Test fun missingAccountOrVinIsNotScopable() {
        assertNull(BleProximityPrefs.scopePrefix("", "VIN-A"))
        assertNull(BleProximityPrefs.scopePrefix("account", "  "))
    }
}
