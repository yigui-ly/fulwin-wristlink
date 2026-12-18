package io.github.yigui.fulwin.digitalkey

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import java.util.Collections

data class BleEnvironment(val supported: Boolean, val missing: List<String>, val bluetooth: Boolean,
                          val location: Boolean, val requiresLocation: Boolean = true) {
    val blocker get() = when {
        !supported -> KeyBlocker.BLE_NOT_SUPPORTED
        missing.isNotEmpty() -> KeyBlocker.MISSING_PERMISSIONS
        !bluetooth -> KeyBlocker.BLUETOOTH_DISABLED
        requiresLocation && !location -> KeyBlocker.LOCATION_DISABLED
        else -> KeyBlocker.NONE
    }
}

class BleEnvironmentChecker(context: Context) {
    private val app = context.applicationContext
    fun requiredRuntimePermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31)
        arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT) else arrayOf(ACCESS_FINE_LOCATION)

    @SuppressLint("MissingPermission")
    fun check(): BleEnvironment {
        val missing = requiredRuntimePermissions().filter { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val location = if (Build.VERSION.SDK_INT >= 28) app.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
            else Settings.Secure.getInt(app.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
        val canReadAdapter = Build.VERSION.SDK_INT < 31 || BLUETOOTH_CONNECT !in missing
        val enabled = canReadAdapter && try { adapter?.isEnabled == true } catch (_: SecurityException) { false }
        return BleEnvironment(adapter != null && app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            Collections.unmodifiableList(missing), enabled, location, Build.VERSION.SDK_INT < 31)
    }
}
