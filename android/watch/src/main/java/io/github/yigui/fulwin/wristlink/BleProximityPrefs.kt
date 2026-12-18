package io.github.yigui.fulwin.wristlink

import android.content.Context

/**
 * Proximity consent is scoped to the signed-in account and the selected VIN. Switching
 * vehicles must never silently inherit auto-unlock/auto-lock permission from another car.
 *
 * A restored local vehicle may supply the VIN when the same account is offline. When no account/VIN is
 * known yet (cold start before session restoration) reads return defaults and writes are ignored,
 * so a transient START stage cannot erase saved enablement.
 */
object BleProximityPrefs {
    private const val FILE = "wristlink_proximity_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_AUTO_UNLOCK = "autoUnlockOnApproach"
    private const val KEY_AUTO_LOCK = "autoLockOnLeave"
    private const val KEY_SENSITIVITY = "sensitivity"

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** `"{accountScope}_{vin}_"`, or null when the scope is not known yet. */
    internal fun scopePrefix(accountScope: String, vin: String): String? {
        val account = accountScope.trim()
        val vehicle = vin.trim()
        return if (account.isEmpty() || vehicle.isEmpty()) null else "${account}_${vehicle}_"
    }

    fun read(context: Context): ProximitySettings = read(context, WatchCloudSession.state)

    fun read(context: Context, session: SessionUiModel): ProximitySettings =
        read(context, session.accountScope, session.proximityTarget(WatchDigitalKeyRuntime.currentSnapshot())?.vin.orEmpty())

    fun read(context: Context, accountScope: String, vin: String): ProximitySettings {
        val prefix = scopePrefix(accountScope, vin) ?: return ProximitySettings()
        return with(prefs(context)) {
            ProximitySettings(
                enabled = getBoolean(prefix + KEY_ENABLED, false),
                autoUnlockOnApproach = getBoolean(prefix + KEY_AUTO_UNLOCK, true),
                autoLockOnLeave = getBoolean(prefix + KEY_AUTO_LOCK, true),
                sensitivity = ProximitySensitivity.entries.find {
                    it.name == getString(prefix + KEY_SENSITIVITY, null)
                } ?: ProximitySensitivity.STANDARD
            )
        }
    }

    fun write(context: Context, settings: ProximitySettings) =
        write(context, WatchCloudSession.state, settings)

    fun write(context: Context, session: SessionUiModel, settings: ProximitySettings) =
        write(context, session.accountScope, session.proximityTarget(WatchDigitalKeyRuntime.currentSnapshot())?.vin.orEmpty(), settings)

    fun write(context: Context, accountScope: String, vin: String, settings: ProximitySettings) {
        val prefix = scopePrefix(accountScope, vin) ?: return
        prefs(context).edit()
            .putBoolean(prefix + KEY_ENABLED, settings.enabled)
            .putBoolean(prefix + KEY_AUTO_UNLOCK, settings.autoUnlockOnApproach)
            .putBoolean(prefix + KEY_AUTO_LOCK, settings.autoLockOnLeave)
            .putString(prefix + KEY_SENSITIVITY, settings.sensitivity.name)
            .apply()
    }
}
