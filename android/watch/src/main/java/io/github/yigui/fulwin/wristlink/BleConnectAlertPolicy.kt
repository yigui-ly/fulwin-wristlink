package io.github.yigui.fulwin.wristlink

/** Main-thread state for one background connection session. */
internal class BleConnectAlertPolicy {
    var session = Any()
        private set
    private var alerted = false

    fun onBackgroundAuthenticated(requestSession: Any): Boolean {
        if (requestSession !== session || alerted) return false
        alerted = true
        return true
    }

    fun onDisconnected() {
        if (alerted) reset()
    }

    fun reset() {
        session = Any()
        alerted = false
    }
}
