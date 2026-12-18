package io.github.yigui.fulwin.wristlink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleConnectAlertPolicyTest {
    @Test
    fun alertsOnlyOnFirstAuthenticationInSession() {
        val policy = BleConnectAlertPolicy()
        val session = policy.session

        assertTrue(policy.onBackgroundAuthenticated(session))
        assertFalse(policy.onBackgroundAuthenticated(session))
    }

    @Test
    fun disconnectAllowsAlertForNextConnection() {
        val policy = BleConnectAlertPolicy()
        assertTrue(policy.onBackgroundAuthenticated(policy.session))

        policy.onDisconnected()

        assertTrue(policy.onBackgroundAuthenticated(policy.session))
    }

    @Test
    fun repeatedDisconnectedSnapshotKeepsPendingRequestValid() {
        val policy = BleConnectAlertPolicy()
        val session = policy.session

        policy.onDisconnected()

        assertTrue(policy.onBackgroundAuthenticated(session))
    }

    @Test
    fun targetChangeRejectsLateAuthenticationWithoutConsumingNewSessionAlert() {
        val policy = BleConnectAlertPolicy()
        val previousSession = policy.session

        policy.reset()

        assertFalse(policy.onBackgroundAuthenticated(previousSession))
        assertTrue(policy.onBackgroundAuthenticated(policy.session))
    }
}
