package io.github.yigui.fulwin.wristlink

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import io.github.yigui.fulwin.digitalkey.BackgroundConnectResult
import io.github.yigui.fulwin.digitalkey.BleDiagLogger
import io.github.yigui.fulwin.digitalkey.BleDiscoveryLease
import io.github.yigui.fulwin.digitalkey.BleLinkState
import io.github.yigui.fulwin.digitalkey.BleVehicleContext
import io.github.yigui.fulwin.digitalkey.KeySnapshot
import io.github.yigui.fulwin.digitalkey.normalizeMac
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import kotlin.math.abs

data class ProximityRuntimeState(
    val running: Boolean = false,
    val zone: ProximityZone = ProximityZone.UNKNOWN,
    val smoothedRssi: Int? = null,
    val lastSeenEpochMs: Long? = null,
    val targetMaskedMac: String = "",
    val lastTriggerText: String = "",
    val lastError: String? = null,
    val backgroundLocationGranted: Boolean = false,
    val ignoringBatteryOptimizations: Boolean = false,
    val settings: ProximitySettings = ProximitySettings(),
    val scanning: Boolean = false,
    val backgroundKeyEnabled: Boolean = false,
    /** Stable reason code while discovery is inactive. See lastError for user-facing failures. */
    val scanPauseReason: String? = null
)

private fun Context.granted(permission: String) =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun Context.scanAllowed() = if (Build.VERSION.SDK_INT >= 31) {
    granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
} else granted(Manifest.permission.ACCESS_FINE_LOCATION)

private fun Context.backgroundLocationGranted() = Build.VERSION.SDK_INT !in 29..30 ||
    granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

private fun backgroundScanBlocked(interactive: Boolean): Boolean {
    if (!interactive) return true
    val process = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(process)
    return process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}

/** UI and service entry points run on the main thread. */
object BleProximityRuntime {
    @Volatile private var state = ProximityRuntimeState()
    private val listeners = CopyOnWriteArraySet<(ProximityRuntimeState) -> Unit>()
    internal var refreshService: (() -> Unit)? = null
    @Volatile private var lastSyncDiagLine: String? = null
    fun currentState(): ProximityRuntimeState = state

    private fun logSyncDiag(diag: BleDiagLogger, line: String) {
        if (line == lastSyncDiagLine) return
        lastSyncDiagLine = line
        diag.log("BLE_SCAN", line)
    }

    fun addListener(listener: (ProximityRuntimeState) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (ProximityRuntimeState) -> Unit) {
        listeners.remove(listener)
    }

    internal fun publish(value: ProximityRuntimeState) {
        if (value == state) return
        state = value
        listeners.toList().forEach { it(value) }
    }

    fun checkRetentionHealth(context: Context): ProximityRuntimeState {
        publish(state.copy(
            settings = BleProximityPrefs.read(context),
            backgroundLocationGranted = context.backgroundLocationGranted(),
            ignoringBatteryOptimizations = context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        ))
        return state
    }

    fun syncWithSettings(context: Context) {
        checkRetentionHealth(context)
        val intent = Intent(context, BleProximityService::class.java)
        val session = WatchCloudSession.state
        val key = WatchDigitalKeyRuntime.controller(context).currentSnapshot()
        val disabled = key.backgroundDisabledReason(session)
        val background = disabled == null
        val enabled = background || (state.settings.enabled && !session.demo && session.stage == AuthStage.COCKPIT)
        val diag = BleDiagLogger.forApp(context)
        if (!enabled || !context.scanAllowed()) {
            refreshService = null
            context.stopService(intent)
            publish(state.copy(running = false, scanning = false, backgroundKeyEnabled = false,
                scanPauseReason = if (enabled) "missing_permission" else disabled,
                lastError = if (enabled) "缺少蓝牙/定位权限，蓝牙扫描已暂停" else null))
            logSyncDiag(diag, "sync stop reason=${state.scanPauseReason} ${state.scanDiagnostics(key)}")
            return
        }
        logSyncDiag(diag, "sync enabled backgroundReason=${disabled ?: "ready"} " +
            state.copy(backgroundKeyEnabled = background).scanDiagnostics(key))
        refreshService?.let { it(); return }
        try {
            context.startForegroundService(intent)
        } catch (_: RuntimeException) {
            publish(state.copy(running = false, scanning = false, backgroundKeyEnabled = false,
                scanPauseReason = "service_failed", lastError = "无法启动前台服务"))
            logSyncDiag(diag, "failed reason=service_failed ${state.scanDiagnostics(key)}")
        }
    }

    /**
     * Stop the foreground runtime without touching saved enablement. Used when the session is
     * still restoring (cold-start [AuthStage.START]) or the car selection is transient.
     */
    fun pauseRuntime(context: Context) {
        refreshService = null
        context.stopService(Intent(context, BleProximityService::class.java))
        publish(state.copy(running = false, scanning = false, backgroundKeyEnabled = false,
            scanPauseReason = "runtime_paused"))
        WatchDigitalKeyRuntime.currentSnapshot()?.let {
            BleDiagLogger.forApp(context).log("BLE_SCAN", "stop reason=runtime_paused ${state.scanDiagnostics(it)}")
        }
    }

    /** Disable automation only. The selected local key can still connect for manual actions. */
    fun disableAndStop(context: Context) {
        val session = WatchCloudSession.state
        val vin = session.selectedCar?.vin ?: session.proximityTarget(WatchDigitalKeyRuntime.currentSnapshot())?.vin.orEmpty()
        BleProximityPrefs.write(
            context,
            session.accountScope,
            vin,
            BleProximityPrefs.read(context, session.accountScope, vin).copy(enabled = false),
        )
        syncWithSettings(context)
    }

    /** Kept for MainActivity, which pauses on [AuthStage.START]; it must not erase saved consent. */
    fun stop(context: Context) = syncWithSettings(context)
}

@SuppressLint("MissingPermission")
class BleProximityService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val runtime = BleProximityRuntime
    private val state get() = runtime.currentState()
    private val engine = BleProximityEngine(ProximitySettings())
    private val controller by lazy { WatchDigitalKeyRuntime.controller(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val adapter get() = getSystemService(BluetoothManager::class.java)?.adapter
    private val reconnect = BleReconnectPolicy()
    private val connectAlert = BleConnectAlertPolicy()
    private val rejections = ScanRejections()
    private var previousKey: KeySnapshot? = null
    private var lastRssi: Int? = null
    private var lastSync = ""
    private val scanWorker = Executors.newSingleThreadExecutor()
    private var target: BleVehicleContext? = null
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val preparationLocks = mutableSetOf<PowerManager.WakeLock>()
    @Volatile private var started = false
    private var nextRetry = 0L
    private var displayed = ""
    private var waitingUnlockUntil = 0L
    private var lastSignalMs = 0L
    private var appliedSettings = ProximitySettings()
    @Volatile private var scanEpoch = Any()
    @Volatile private var observation = Any()

    private val sessionListener: (SessionUiModel) -> Unit = { session ->
        if (session.submittingCommand || session.pending) waitingUnlockUntil = 0L
        reconcile()
        if (!session.busy && !session.pending) releaseWakeLock()
    }

    private val keyListener: (KeySnapshot) -> Unit = { key ->
        if (key.commandInFlight || key.autoConnectPaused) waitingUnlockUntil = 0L
        reconcile()
        if (key.canSendCommand) finishWaitingUnlock()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            controller.refreshKeyStatus()
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                reconnect.reset()
                nextRetry = 0L
            }
            reconcile()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            val now = SystemClock.elapsedRealtime()
            val key = controller.currentSnapshot()
            if (key.localKey?.expiresMs?.let { it <= System.currentTimeMillis() } == true &&
                key.hasLocalBleKey) controller.refreshKeyStatus()
            ensureScan()
            if (state.running && state.lastError == null) {
                val connected = key.vehicle == target && key.link == BleLinkState.AUTHENTICATED
                if (connected) {
                    val token = observation
                    controller.readConnectedRssi { rssi ->
                        if (started && token === observation && state.running && state.lastError == null) {
                            observe(rssi, SystemClock.elapsedRealtime())
                        }
                    }
                }
                consume(engine.onTick(now, allowSignalLoss = state.scanning && !connected && !key.backgroundSession))
                finishWaitingUnlock()
                publishObservation()
            }
            updateNotification()
            main.postDelayed(this, if (state.running) 2_000L else 12_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "蓝牙钥匙", NotificationManager.IMPORTANCE_LOW))
        try {
            val initial = notification("正在同步蓝牙钥匙")
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(ID, initial)
            displayed = ""
        } catch (_: RuntimeException) {
            stopScan("service_failed")
            report("无法启动前台服务，请检查蓝牙权限")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) {
            disablePersistedEnablement(intent)
            val key = controller.currentSnapshot()
            val vehicle = key.vehicle
            if (vehicle != null && vehicle.accountScope == intent.getStringExtra(EXTRA_ACCOUNT) &&
                vehicle.vin == intent.getStringExtra(EXTRA_VIN)) controller.pauseBackground(vehicle)
            runtime.checkRetentionHealth(this)
            stopSelf()
            return START_NOT_STICKY
        }
        runtime.checkRetentionHealth(this)
        if (!started) {
            started = true
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(LocationManager.MODE_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_EXPORTED)
            else registerReceiver(receiver, filter)
            WatchCloudSession.init(this)
            controller.addListener(keyListener)
            WatchCloudSession.addListener(sessionListener)
            main.post(tick)
            main.postDelayed({
                if (started && !state.running && !state.backgroundKeyEnabled) stopSelf()
            }, 30_000L)
        }
        runtime.refreshService = ::reconcile
        reconcile()
        return START_STICKY
    }

    private fun reconcile() {
        if (!started) return
        val session = WatchCloudSession.state
        val key = controller.currentSnapshot()
        val disabled = key.backgroundDisabledReason(session)
        val background = disabled == null
        val selected = session.proximityTarget(key)
        val settings = if (selected != null) BleProximityPrefs.read(this, session) else ProximitySettings()
        val next = selected ?: key.vehicle.takeIf { background }
        val previous = previousKey
        previousKey = key
        val disconnected = previous != null && previous.vehicle == key.vehicle &&
            previous.link != BleLinkState.DISCONNECTED && key.link == BleLinkState.DISCONNECTED
        if (next != target || (disconnected && key.vehicle == target)) {
            connectAlert.reset()
            notifications.cancel(CONNECT_ALERT_ID)
        } else if (key.vehicle == target && key.link == BleLinkState.DISCONNECTED) {
            // Controller listener updates can coalesce during a short connection.
            connectAlert.onDisconnected()
            notifications.cancel(CONNECT_ALERT_ID)
        }
        val signal = lastRssi
        val wasScanning = callback != null
        runtime.publish(state.copy(settings = settings, running = settings.enabled, backgroundKeyEnabled = background,
            backgroundLocationGranted = backgroundLocationGranted()))
        val sync = "reconcile backgroundReason=${disabled ?: "ready"} ${state.scanDiagnostics(key)}"
        if (sync != lastSync) {
            controller.logEvent("BLE_SCAN", sync)
            lastSync = sync
        }
        if (next != target) {
            stopScan(if (next == null) disabled ?: "no_vehicle" else "target_changed")
            clearObservation()
            rejections.reset()
            lastRssi = null
            engine.reset()
            reconnect.reset()
            nextRetry = 0L
            target = next
            runtime.publish(state.copy(targetMaskedMac = next?.maskedMac().orEmpty(), lastTriggerText = ""))
        }
        if (!settings.enabled || !settings.autoUnlockOnApproach) waitingUnlockUntil = 0L
        if (settings != appliedSettings) {
            observation = Any()
            waitingUnlockUntil = 0L
            if (!settings.enabled) clearObservation()
            appliedSettings = settings
        }
        engine.updateSettings(settings)
        if (key.vehicle == target && key.link == BleLinkState.AUTHENTICATED) reconnect.reset()
        if (!background && !settings.enabled) {
            stopScan(disabled ?: "disabled")
            clearObservation()
            // START_STICKY may be waiting for asynchronous vault/session restoration.
            if (!session.busy && key.vehicle == null && !session.canRestoreOffline) stopSelf()
        } else {
            ensureScan()
            updateNotification()
        }
        if (disconnected) {
            logScan("disconnect previous=${previous?.link} lastRssi=${signal ?: "unknown"} " +
                "restartRequested=${!wasScanning && callback != null} reason=${state.scanPauseReason ?: "scanning"}")
        }
    }

    private fun logScan(event: String) =
        controller.logEvent("BLE_SCAN", "$event ${state.scanDiagnostics(controller.currentSnapshot())}")

    private fun ensureScan() {
        if (!state.running && !state.backgroundKeyEnabled) return
        val vehicle = target ?: return stopScan("no_vehicle")
        val mac = normalizeMac(vehicle.bleMac)?.chunked(2)?.joinToString(":")
        val locationGranted = backgroundLocationGranted()
        if (locationGranted != state.backgroundLocationGranted)
            runtime.publish(state.copy(backgroundLocationGranted = locationGranted))
        val problem = when {
            !scanAllowed() -> "missing_permission" to "缺少蓝牙/定位权限"
            Build.VERSION.SDK_INT < 31 && !locationEnabled() -> "location_off" to "系统定位已关闭，无法扫描"
            runCatching { adapter?.isEnabled }.getOrNull() != true -> "bluetooth_off" to "蓝牙未开启"
            mac == null -> "missing_mac" to "车辆未返回蓝牙 MAC，无法扫描"
            !locationGranted && backgroundScanBlocked(power.isInteractive) ->
                "background_location" to "熄屏或后台扫描需要后台定位权限"
            else -> null
        }
        if (problem != null) {
            stopScan(problem.first)
            clearObservation()
            if (state.lastError != problem.second) controller.refreshKeyStatus()
            report(problem.second)
            return
        }
        val key = controller.currentSnapshot()
        val pause = key.link.scanPauseReason()
        if (key.vehicle == vehicle && pause != null) {
            stopScan(pause)
            report(null)
            return
        }
        if (callback != null) return
        if (SystemClock.elapsedRealtime() < nextRetry) return stopScan("scan_failed")
        val active = runCatching { adapter?.bluetoothLeScanner }.getOrNull()
        if (active == null) {
            stopScan("scanner_unavailable")
            report("蓝牙扫描器不可用")
            return
        }
        val epoch = Any()
        scanEpoch = epoch
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (callback !== this) return
                if (!scanAllowed()) return ensureScan()
                if (runCatching { result.device.address }.getOrNull() != mac) return
                val now = SystemClock.elapsedRealtime()
                val seen = result.timestampNanos / 1_000_000L
                val current = controller.currentSnapshot()
                val reason = reconnect.rejectionReason(now, seen, result.rssi, state.backgroundKeyEnabled,
                    current, vehicle, result.isConnectable) {
                    runCatching { result.device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
                }
                if (reason != null) {
                    rejections.record(reason, now)?.let { hits ->
                        logScan("reject reason=$reason hits=$hits ageMs=${now - seen} rssi=${result.rssi} blocker=${current.blocker}")
                    }
                    if (reason == "stale" || reason == "invalid_rssi") return
                } else {
                    requestConnection(vehicle, seen, result.rssi)
                }
                lastRssi = result.rssi
                // Extending the connection window must not extend the age limit for vehicle actions.
                if (state.running && now - seen <= 5_000L) observe(result.rssi, seen)
            }

            override fun onScanFailed(errorCode: Int) {
                if (callback === this) scanFailed("扫描失败（$errorCode）", errorCode)
            }
        }
        scanner = active
        callback = cb
        runtime.publish(state.copy(scanPauseReason = "starting"))
        logScan("start requested")
        // Scanner registration can wait on the Bluetooth stack. Start and stop on one serial worker.
        scanWorker.execute {
            if (epoch !== scanEpoch) return@execute
            if (!BleDiscoveryLease.acquire(cb)) {
                main.post { if (callback === cb) stopScan("discovery_busy") }
                return@execute
            }
            try {
                val filters = listOf(ScanFilter.Builder().setDeviceAddress(mac).build())
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
                active.startScan(filters, settings, cb)
                main.post {
                    if (callback === cb) {
                        engine.resumeSignalLossWindow(SystemClock.elapsedRealtime())
                        runtime.publish(state.copy(scanning = true, lastError = null, scanPauseReason = null))
                        logScan("started")
                    }
                }
            } catch (_: RuntimeException) {
                main.post { if (callback === cb) scanFailed("无法开始扫描") }
            }
        }
    }

    private fun requestConnection(vehicle: BleVehicleContext, seen: Long, rssi: Int) {
        val alertSession = connectAlert.session
        val lock = runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WristLink:BlePrepare").apply {
                setReferenceCounted(false)
                acquire(10_000L)
            }
        }.onFailure { logScan("prepare wake_lock_unavailable") }.getOrNull()
        if (lock != null) preparationLocks.add(lock)
        try {
            logScan("connect requested source=auto rssi=$rssi")
            controller.connectInBackground(vehicle) {
                val age = SystemClock.elapsedRealtime() - seen
                val reason = when {
                    !scanAllowed() || state.scanPauseReason in INVALID_PREPARE_SCAN_REASONS ->
                        state.scanPauseReason ?: "scan_unavailable"
                    else -> state.requestRejection(started, vehicle, controller.currentSnapshot(), WatchCloudSession.state, age)
                }
                if (reason != null) logScan("prepare rejected reason=$reason ageMs=$age")
                reason == null
            }.whenComplete { result, _ ->
                main.post {
                    releasePreparationLock(lock)
                    if (!started || target != vehicle) return@post
                    when (result) {
                        BackgroundConnectResult.AUTHENTICATED -> {
                            reconnect.reset()
                            // The result can arrive before the controller publishes AUTHENTICATED.
                            val key = controller.currentSnapshot()
                            if (key.vehicle == vehicle && key.backgroundSession &&
                                connectAlert.onBackgroundAuthenticated(alertSession)) showConnectAlert()
                        }
                        BackgroundConnectResult.FAILED -> reconnect.failed(SystemClock.elapsedRealtime(), rssi)
                        else -> Unit
                    }
                }
            }
        } catch (_: RuntimeException) {
            releasePreparationLock(lock)
            logScan("prepare rejected reason=submission_failed")
        }
    }

    private fun releasePreparationLock(lock: PowerManager.WakeLock?) {
        if (lock != null && preparationLocks.remove(lock) && lock.isHeld) runCatching { lock.release() }
    }

    private fun locationEnabled(): Boolean {
        val manager = getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 28) manager.isLocationEnabled
        else manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    private fun disablePersistedEnablement(intent: Intent) {
        val account = intent.getStringExtra(EXTRA_ACCOUNT).orEmpty()
        val vin = intent.getStringExtra(EXTRA_VIN).orEmpty()
        BleProximityPrefs.write(this, account, vin, BleProximityPrefs.read(this, account, vin).copy(enabled = false))
    }

    private fun scanFailed(message: String, errorCode: Int? = null) {
        stopScan("scan_failed")
        logScan("failed code=${errorCode ?: "registration"} retryMs=31000")
        clearObservation()
        nextRetry = SystemClock.elapsedRealtime() + 31_000L
        report(message)
    }

    private fun report(message: String?) {
        if (state.lastError != message) runtime.publish(state.copy(lastError = message))
    }

    private fun stopScan(reason: String) {
        val cb = callback
        if (cb == null && state.scanPauseReason == reason) return
        if (cb != null) {
            scanEpoch = Any()
            callback = null
            val active = scanner
            scanner = null
            scanWorker.execute {
                runCatching { active?.stopScan(cb) }
                BleDiscoveryLease.release(cb)
            }
        }
        runtime.publish(state.copy(scanning = false, scanPauseReason = reason))
        logScan("${if (cb == null) "inactive" else "stop"} reason=$reason")
    }

    private fun clearObservation() {
        observation = Any()
        lastSignalMs = 0L
        waitingUnlockUntil = 0L
        engine.clearObservation()
        runtime.publish(state.copy(zone = engine.currentZone, smoothedRssi = null, lastSeenEpochMs = null))
    }

    private fun observe(rssi: Int, seen: Long) {
        if (seen < lastSignalMs) return
        lastRssi = rssi
        lastSignalMs = seen
        val trigger = engine.onAdvertisement(rssi, seen)
        publishObservation()
        consume(trigger)
        finishWaitingUnlock()
    }

    private fun publishObservation() {
        val rssi = engine.smoothedRssi
        val previous = state.smoothedRssi
        if (engine.currentZone == state.zone && (rssi == previous ||
                (rssi != null && previous != null && abs(rssi - previous) < RSSI_PUBLISH_DELTA))) return
        val seen = lastSignalMs.takeIf { it > 0 }?.let { System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it) }
        runtime.publish(state.copy(zone = engine.currentZone, smoothedRssi = rssi, lastSeenEpochMs = seen))
    }

    private fun consume(trigger: ProximityTrigger) {
        if (trigger == ProximityTrigger.NONE) return
        waitingUnlockUntil = 0L
        observation = Any()
        val key = controller.currentSnapshot()
        if (trigger == ProximityTrigger.APPROACH_UNLOCK && key.backgroundSession && !key.canSendCommand) {
            // Wait for the existing handshake, not a second connect-and-unlock operation.
            waitingUnlockUntil = SystemClock.elapsedRealtime() + 10_000L
            return
        }
        dispatch(trigger)
    }

    private fun finishWaitingUnlock() {
        if (waitingUnlockUntil == 0L) return
        val key = controller.currentSnapshot()
        val now = SystemClock.elapsedRealtime()
        if (now < waitingUnlockUntil && ((key.backgroundSession && !key.canSendCommand) ||
                now - lastSignalMs > 5_000L)) return
        waitingUnlockUntil = 0L
        if (engine.currentZone == ProximityZone.NEAR && now - lastSignalMs <= 5_000L &&
            (engine.smoothedRssi ?: -128) >= state.settings.sensitivity.nearThresholdDbm) {
            dispatch(ProximityTrigger.APPROACH_UNLOCK)
        }
    }

    private fun dispatch(trigger: ProximityTrigger) {
        val unlock = trigger == ProximityTrigger.APPROACH_UNLOCK
        val action = if (unlock) CloudAction.Unlock else CloudAction.Lock
        val session = WatchCloudSession.state
        val settings = BleProximityPrefs.read(this, session)
        val expected = target ?: return
        if (session.demo || session.proximityTarget(controller.currentSnapshot()) != expected || !settings.enabled ||
            (unlock && !settings.autoUnlockOnApproach) || (!unlock && !settings.autoLockOnLeave)) return
        val snap = session.snapshot
        val age = snap?.reportEpochMs?.let { System.currentTimeMillis() - it }
        val lastBleOp = controller.currentSnapshot().lastOperation
        val recentBleUnlocked = !unlock &&
            lastBleOp?.action == io.github.yigui.fulwin.digitalkey.KeyAction.UNLOCK.name &&
            lastBleOp.status == io.github.yigui.fulwin.digitalkey.KeyOperationStatus.VEHICLE_ACKED &&
            lastBleOp.submittedAtEpochMs >= (snap?.reportEpochMs ?: 0L)
        val token = observation
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        val text = if (!WatchDigitalKeyRuntime.canUseBle(action) && !recentBleUnlocked && age != null &&
            age in 0L..120_000L && snap.status.locked == !unlock) {
            "跳过自动${action.label}，车锁已是目标状态"
        } else {
            releaseWakeLock()
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WristLink:Proximity").apply {
                setReferenceCounted(false)
                acquire(15_000L)
            }
            val channel = WatchDigitalKeyRuntime.submit(this, action, automatic = true) {
                observation === token && SystemClock.elapsedRealtime() <= deadline &&
                    WatchCloudSession.state.proximityTarget(controller.currentSnapshot()) == expected &&
                    BleProximityPrefs.read(applicationContext, session) == settings
            }
            when (channel) {
                CommandChannel.BLE -> "已通过蓝牙发起自动${action.label}"
                CommandChannel.CLOUD -> "已通过云控发起自动${action.label}"
                CommandChannel.UNAVAILABLE -> {
                    releaseWakeLock()
                    "跳过自动${action.label}，通道不可用或有待确认指令"
                }
            }
        }
        runtime.publish(state.copy(lastTriggerText = text))
        updateNotification()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, BleProximityService::class.java)
                .setAction(STOP)
                .putExtra(EXTRA_ACCOUNT, target?.accountScope.orEmpty())
                .putExtra(EXTRA_VIN, target?.vin.orEmpty()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("蓝牙钥匙").setContentText(text).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build()).build()
    }

    private fun showConnectAlert() {
        val notificationPermitted = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
        var shouldVibrateManually = true
        if (notificationPermitted) {
            runCatching {
                notifications.createNotificationChannel(
                    NotificationChannel(CONNECT_ALERT_CHANNEL, "蓝牙钥匙连接提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                        setSound(null, null)
                        enableVibration(false)
                    }
                )
                val channel = notifications.getNotificationChannel(CONNECT_ALERT_CHANNEL)
                val channelEnabled = notifications.areNotificationsEnabled() &&
                    channel?.importance != NotificationManager.IMPORTANCE_NONE
                if (!channelEnabled) {
                    shouldVibrateManually = false
                    return
                }
                if (channel?.shouldVibrate() == true) {
                    shouldVibrateManually = false
                }
                val openApp = PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE,
                )
                val alert = Notification.Builder(this, CONNECT_ALERT_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .setContentTitle("蓝牙钥匙已连接")
                    .setContentText("已自动连接到车辆，可直接使用蓝牙车控")
                    .setContentIntent(openApp)
                    .setAutoCancel(true)
                    .build()
                notifications.notify(CONNECT_ALERT_ID, alert)
            }.onFailure { logScan("connect alert notification_failed") }
        }
        if (shouldVibrateManually) vibrateConnectAlert()
    }

    @Suppress("DEPRECATION")
    private fun vibrateConnectAlert() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            val amplitude = if (vibrator.hasAmplitudeControl()) 190 else VibrationEffect.DEFAULT_AMPLITUDE
            val effect = VibrationEffect.createOneShot(80L, amplitude)
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            } else {
                val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
                vibrator.vibrate(effect, attributes)
            }
        }.onFailure { logScan("connect alert vibration_failed") }
    }

    private fun updateNotification() {
        val zone = when (state.zone) {
            ProximityZone.UNKNOWN -> if (controller.currentSnapshot().canSendCommand) "蓝牙钥匙已连接" else "等待车辆信号"
            ProximityZone.NEAR -> "靠近车辆"
            ProximityZone.FAR -> "远离车辆"
        }
        val text = state.lastError ?: listOfNotNull(zone, state.lastTriggerText.takeIf { it.isNotEmpty() }).joinToString(" · ")
        if (displayed != text) {
            notifications.notify(ID, notification(text))
            displayed = text
        }
    }

    override fun onDestroy() {
        if (started) {
            started = false
            runtime.refreshService = null
            main.removeCallbacksAndMessages(null)
            WatchCloudSession.removeListener(sessionListener)
            controller.removeListener(keyListener)
            controller.stopBackgroundConnection()
            unregisterReceiver(receiver)
        }
        stopScan(state.scanPauseReason?.takeUnless { it == "starting" } ?: "service_stopped")
        scanWorker.shutdown()
        preparationLocks.toList().forEach(::releasePreparationLock)
        clearObservation()
        releaseWakeLock()
        runtime.publish(state.copy(running = false, backgroundKeyEnabled = false, targetMaskedMac = ""))
        notifications.cancel(CONNECT_ALERT_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val CHANNEL = "ble_proximity"
        const val ID = 1730
        const val CONNECT_ALERT_CHANNEL = "ble_connect_alert"
        const val CONNECT_ALERT_ID = 1731
        const val STOP = "io.github.yigui.fulwin.wristlink.STOP_PROXIMITY"
        const val EXTRA_ACCOUNT = "proximity_account"
        const val EXTRA_VIN = "proximity_vin"
        const val RSSI_PUBLISH_DELTA = 2
        val INVALID_PREPARE_SCAN_REASONS = setOf(
            "scan_failed",
            "missing_permission",
            "background_location",
            "bluetooth_off",
            "scanner_unavailable",
            "service_failed",
            "service_stopped",
            "discovery_busy",
        )
    }
}
