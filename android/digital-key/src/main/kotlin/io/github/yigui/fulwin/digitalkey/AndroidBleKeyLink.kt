package io.github.yigui.fulwin.digitalkey

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothGattCharacteristic.*
import android.bluetooth.le.*
import android.content.*
import android.os.Build
import java.util.Collections
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal data class ProbeUpdate(val state: BleLinkState, val result: BleProbeResult? = null)
internal interface ProbeLink : AutoCloseable {
    fun start(vehicle: BleVehicleContext, receive: (ProbeUpdate) -> Unit)
    fun disconnect()
}

/** The diagnostic probe and the continuous, MAC-filtered watch scan must never overlap. */
object BleDiscoveryLease {
    private var owner: Any? = null
    @Synchronized fun acquire(client: Any): Boolean {
        if (owner != null && owner !== client) return false
        owner = client
        return true
    }
    @Synchronized fun release(client: Any) {
        if (owner === client) owner = null
    }
}

/** Foreground discovery only. Owner must disconnect on leaving the foreground and close on disposal. */
@SuppressLint("MissingPermission")
class AndroidBleKeyLink(context: Context,
                        private val onProbeUpdate: (BleLinkState, BleProbeResult?) -> Unit = { _, _ -> }) : AutoCloseable {
    private val app = context.applicationContext
    private val diag = BleDiagLogger.forApp(app)
    private val adapter get() = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val environment = BleEnvironmentChecker(app)
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var generation = 0L
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var receiver: BroadcastReceiver? = null
    private var gatt: BluetoothGatt? = null
    private var deadline: ScheduledFuture<*>? = null
    private var listener: ((BleLinkState, BleProbeResult?) -> Unit)? = null
    private var candidate: ScanResult? = null
    private var identified = false
    private var closed = false

    @Synchronized private fun post(block: () -> Unit) {
        if (!closed) worker.execute(block)
    }
    private fun guarded(token: Long, block: () -> Unit) {
        if (token != generation) return
        try { block() } catch (e: SecurityException) { failure(e); finish("系统权限已变更") }
        catch (e: RuntimeException) { failure(e); finish("蓝牙服务不可用") }
    }

    private fun failure(e: Throwable) = diag.log("BLE_ERROR", e.javaClass.simpleName)

    fun startProbeAndConnect(vehicle: BleVehicleContext, onUpdate: (BleLinkState, BleProbeResult?) -> Unit = onProbeUpdate) = post {
        release()
        val token = generation
        listener = onUpdate
        guarded(token) {
            val env = environment.check()
            diag.log("SCAN", "maskedVin=${vehicle.maskedVin()} maskedMac=${vehicle.maskedMac()} maskedHostName=${vehicle.maskedHostName()} dkType=${vehicle.dkType} dkVersion=${vehicle.dkVersion} platform=${vehicle.platform} bluetooth=${env.bluetooth} location=${env.location} missing=${env.missing}")
            if (env.blocker != KeyBlocker.NONE) {
                finish("当前蓝牙环境无法探测")
                return@guarded
            }
            if (!BleDiscoveryLease.acquire(this)) return@guarded finish("后台已在扫描目标车辆")
            val stateReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    diag.log("ADAPTER", "state=${intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)}")
                    if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) in
                        listOf(BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF))
                        post { guarded(token) { finish("蓝牙正在关闭或已关闭") } }
                }
            }
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(stateReceiver, filter, Context.RECEIVER_EXPORTED)
            else app.registerReceiver(stateReceiver, filter)
            receiver = stateReceiver
            val activeScanner = adapter?.bluetoothLeScanner
            if (activeScanner == null) {
                finish("系统未提供 BLE 扫描器")
                return@guarded
            }
            val scan = object : ScanCallback() {
                private val seen = mutableSetOf<String>()
                override fun onScanResult(callbackType: Int, result: ScanResult) = post {
                    guarded(token) {
                        if (callback !== this) return@guarded
                        val exact = normalizeMac(vehicle.bleMac)?.let { it == normalizeMac(result.device.address) }
                            ?: (vehicle.matches(result.device.address, result.scanRecord?.deviceName) ||
                                vehicle.matches(result.device.address, result.device.name))
                        if (seen.size < 80) logFingerprint(result, exact, seen)
                        if (exact) {
                            candidate = result
                            identified = true
                            connect(result, token)
                        } else {
                            val previous = candidate
                            if (previous == null || priority(result) > priority(previous) ||
                                (priority(result) == priority(previous) && result.rssi > previous.rssi)) candidate = result
                        }
                    }
                }
                override fun onScanFailed(errorCode: Int) = post {
                    guarded(token) { if (callback === this) finish("系统扫描失败（$errorCode）") }
                }
            }
            candidate = null
            scanner = activeScanner
            callback = scan
            listener?.invoke(BleLinkState.SCANNING, null)
            activeScanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
            timeout(token) {
                val found = candidate
                when {
                    found != null && priority(found) > 0 ->
                        finish("附近广播含 FFF0，但车辆身份未确认，已跳过连接")
                    found != null -> finish("附近广播观测；未确认目标车辆")
                    else -> finish("扫描结束，未发现附近 BLE 广播")
                }
            }
        }
    }

    private fun logFingerprint(result: ScanResult, matched: Boolean, seen: MutableSet<String>) {
        val record = result.scanRecord
        val mac = mask(normalizeMac(result.device.address))
        val name = record?.deviceName.orEmpty().let {
            if (it.length <= 4) "••••" else it.take(2) + "••••" + it.takeLast(2)
        }
        val manufacturers = record?.manufacturerSpecificData
        val ids = manufacturers?.let { data -> (0 until data.size()).map { index ->
            "0x%04X".format(java.util.Locale.ROOT, data.keyAt(index)) + "/" + data.valueAt(index).size
        } }.orEmpty()
        val fingerprint = "maskedMac=$mac name=$name serviceUuids=${record?.serviceUuids.orEmpty()} manufacturer=$ids txPowerLevel=${record?.txPowerLevel} advertiseFlags=${record?.advertiseFlags} isConnectable=${result.isConnectable}"
        if (seen.add(fingerprint)) diag.logGattMetadata("ADV", "$fingerprint rssi=${result.rssi} matchedTarget=$matched")
    }

    private fun priority(result: ScanResult): Int =
        if (result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_CLASSIC_FFF0 } == true) 1 else 0

    private fun timeout(token: Long, block: () -> Unit) {
        deadline?.cancel(false)
        deadline = worker.schedule({ guarded(token, block) }, 10, TimeUnit.SECONDS)
    }
    private fun stopScan() {
        callback?.let { runCatching { scanner?.stopScan(it) }.onFailure(::failure) }
        callback = null
        scanner = null
    }
    private fun connect(found: ScanResult, token: Long) {
        stopScan()
        listener?.invoke(BleLinkState.CONNECTING, null)
        val events = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(client: BluetoothGatt, status: Int, newState: Int) = post {
                guarded(token) {
                    if (client !== gatt) return@guarded
                    diag.log("GATT", "status=$status state=$newState bondState=${client.device.bondState}")
                    when {
                        status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED ->
                            finish("GATT 连接结束（$status）")
                        newState == BluetoothProfile.STATE_CONNECTED -> {
                            listener?.invoke(BleLinkState.DISCOVERING_SERVICES, null)
                            val accepted = client.discoverServices()
                            diag.log("GATT", "discoverServices=$accepted")
                            if (accepted) timeout(token) { finish("服务发现超时") }
                            else finish("系统未受理服务发现")
                        }
                    }
                }
            }
            override fun onServicesDiscovered(client: BluetoothGatt, status: Int) = post {
                guarded(token) {
                    if (client !== gatt) return@guarded
                    diag.log("GATT", "servicesDiscovered status=$status")
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        for (service in client.services) {
                            diag.logGattMetadata("SERVICE", service.uuid.toString())
                            for (c in service.characteristics) {
                                val flags = listOf(PROPERTY_READ to "READ", PROPERTY_WRITE to "WRITE",
                                    PROPERTY_WRITE_NO_RESPONSE to "WRITE_NR", PROPERTY_NOTIFY to "NOTIFY",
                                    PROPERTY_INDICATE to "INDICATE").filter { c.properties and it.first != 0 }
                                diag.logGattMetadata("CHAR", "service=${service.uuid} uuid=${c.uuid} properties=${c.properties} ${flags.joinToString { it.second }}")
                            }
                        }
                        finish(if (identified) "目标广播匹配，已完成只读服务发现" else "附近 FFF0 候选，车辆身份未确认", client.services)
                    } else finish("服务发现失败（$status）")
                }
            }
        }
        diag.log("GATT", "connect bondState=${found.device.bondState}")
        gatt = found.device.connectGatt(app, false, events, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) finish("系统未创建 GATT 连接") else timeout(token) { finish("连接超时") }
    }

    private fun finish(message: String, services: List<BluetoothGattService> = emptyList()) {
        diag.log("END", message)
        val notify = listener
        val result = try {
            val found = candidate
            val classic = services.firstOrNull { it.uuid == SERVICE_CLASSIC_FFF0 }
            val bond = when (runCatching { found?.device?.bondState }.onFailure(::failure).getOrNull()) {
                BluetoothDevice.BOND_BONDED -> "BONDED"
                BluetoothDevice.BOND_BONDING -> "BONDING"
                BluetoothDevice.BOND_NONE -> "NONE"
                else -> "UNKNOWN"
            }
            fun supports(characteristic: BluetoothGattCharacteristic?, flags: Int) =
                ((characteristic?.properties ?: 0) and flags) != 0
            val deviceName = runCatching { found?.scanRecord?.deviceName }.onFailure(::failure).getOrNull()
                ?: runCatching { found?.device?.name }.onFailure(::failure).getOrNull()
            val maskedAddress = runCatching { found?.device?.address }.onFailure(::failure).getOrNull()?.let { mask(normalizeMac(it)) }
            val rssi = runCatching { found?.rssi }.onFailure(::failure).getOrNull()
            val hasFff0 = classic != null ||
                runCatching { found?.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_CLASSIC_FFF0 } == true }.onFailure(::failure).getOrDefault(false)
            BleProbeResult(
                matchedName = deviceName,
                deviceAddressMasked = maskedAddress,
                rssi = rssi,
                bondState = bond,
                discoveredServiceUuids = Collections.unmodifiableList(services.map { it.uuid.toString() }),
                hasClassicServiceFff0 = hasFff0,
                hasWriteFff1 = supports(classic?.getCharacteristic(CHAR_WRITE_FFF1), PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE),
                hasNotifyFff2 = supports(classic?.getCharacteristic(CHAR_NOTIFY_FFF2), PROPERTY_NOTIFY or PROPERTY_INDICATE),
                hasObserveFfe1 = services.any { supports(it.getCharacteristic(CHAR_OBSERVE_FFE1), PROPERTY_NOTIFY or PROPERTY_INDICATE or PROPERTY_READ) },
                probedAtEpochMs = System.currentTimeMillis(),
                summary = message,
            )
        } finally {
            release()
        }
        notify?.invoke(BleLinkState.DISCONNECTED, result)
    }
    private fun release() {
        generation++
        deadline?.cancel(false)
        deadline = null
        stopScan()
        gatt?.let {
            runCatching { it.disconnect() }.onFailure(::failure)
            runCatching { it.close() }.onFailure(::failure)
        }
        gatt = null
        BleDiscoveryLease.release(this)
        receiver?.let { runCatching { app.unregisterReceiver(it) }.onFailure(::failure) }
        receiver = null
        listener = null
        candidate = null
        identified = false
    }
    fun disconnect() = post { release() }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        worker.execute(::release)
        worker.shutdown()
    }
}
