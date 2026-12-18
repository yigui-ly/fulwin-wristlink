package io.github.yigui.fulwin.wristlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import io.github.yigui.fulwin.digitalkey.BleVehicleContext
import io.github.yigui.fulwin.digitalkey.KeySnapshot
import io.github.yigui.fulwin.digitalkey.WatchDigitalKeyController

/** One process-wide session binding, including when the activity has been destroyed. */
object WatchDigitalKeyRuntime {
    @Volatile private var instance: WatchDigitalKeyController? = null

    fun currentSnapshot(): KeySnapshot? = instance?.currentSnapshot()

    @Synchronized
    fun controller(context: Context): WatchDigitalKeyController {
        instance?.let { return it }
        val app = context.applicationContext
        val controller = WatchDigitalKeyController(app)
        instance = controller
        val bind = Runnable {
            var selected: BleVehicleContext? = null
            var offlineScope: String? = null
            var backgroundTarget: BleVehicleContext? = null
            var backgroundReason: String? = "no_vehicle"
            WatchCloudSession.addListener { session ->
                val next = session.selectedKeyVehicle()
                val offline = session.accountScope.takeIf { session.canRestoreOffline }
                if (selected != next || offlineScope != offline) {
                    selected = next
                    offlineScope = offline
                    if (offline != null) controller.restoreOfflineVehicle(offline)
                    else controller.updateVehicleContext(next)
                }
                val credentials = WatchCloudSession.digitalKeyCredentials
                controller.updateSessionCredentials(credentials?.phone, credentials?.sdkToken,
                    credentials?.dtspUserId, credentials?.accessToken)
            }
            controller.addListener { key ->
                val reason = key.backgroundDisabledReason(WatchCloudSession.state)
                val next = key.vehicle.takeIf { reason == null }
                if (next != backgroundTarget || reason != backgroundReason) {
                    backgroundTarget = next
                    backgroundReason = reason
                    BleProximityRuntime.syncWithSettings(app)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) bind.run() else Handler(Looper.getMainLooper()).post(bind)
        return controller
    }

    fun supportsBle(action: CloudAction): Boolean = CommandChannelRouter.keyAction(action) != null

    fun canUseBle(action: CloudAction): Boolean {
        val key = instance?.currentSnapshot() ?: return false
        return key.canSendCommand &&
            CommandChannelRouter.route(action, WatchCloudSession.state, key, online = false) == CommandChannel.BLE
    }

    /** Main thread. The return value selects a channel. Vehicle receipts arrive through its listener. */
    fun submitAction(context: Context, action: CloudAction): CommandChannel =
        submit(context, action, automatic = false) { true }

    internal fun submit(context: Context, action: CloudAction, automatic: Boolean = false,
                        stillValid: () -> Boolean): CommandChannel {
        check(Looper.myLooper() == Looper.getMainLooper())
        val controller = controller(context)
        val key = controller.currentSnapshot()
        val session = WatchCloudSession.state
        val online = if (key.canSendCommand && supportsBle(action) && session.matchesKey(key.vehicle)) false
        else runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            manager.getNetworkCapabilities(manager.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)
        val channel = CommandChannelRouter.route(action, session, key, online, automatic)
        CommandChannelRouter.keyAction(action)?.let {
            controller.logEvent("COMMAND", "action=$it source=${if (automatic) "auto" else "manual"} channel=$channel")
        }
        when (channel) {
            CommandChannel.BLE -> {
                val target = requireNotNull(key.vehicle)
                controller.performForVehicle(target, requireNotNull(CommandChannelRouter.keyAction(action)),
                    requireConnected = automatic || key.canSendCommand, automatic = automatic) {
                    val current = WatchCloudSession.state
                    !current.pending && !current.submittingCommand && current.matchesKey(target) && stillValid()
                }
            }
            CommandChannel.CLOUD -> WatchCloudSession.submitAction(action)
            CommandChannel.UNAVAILABLE -> Unit
        }
        return channel
    }
}
