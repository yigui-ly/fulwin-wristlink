package io.github.yigui.fulwin.digitalkey

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal fun triggerSource(automatic: Boolean) = if (automatic) "auto" else "manual"

internal fun handshakeRetryDelayMs(
    background: Boolean, handshaking: Boolean, connectOnly: Boolean, retries: Int
): Long? {
    if (!handshaking || !connectOnly) return null
    if (background) return if (retries == 0) 1_000L else null
    return when (retries) {
        0 -> 1_200L
        1 -> 2_500L
        2 -> 5_000L
        else -> null
    }
}

internal fun handshakeDeadlineExceeded(nowMs: Long, deadlineMs: Long, inHandshake: Boolean): Boolean =
    deadlineMs > 0L && inHandshake && nowMs >= deadlineMs

internal interface KeyRelay {
    /** Local card preparation and a missing bond must not penalize radio retries. */
    val gattAttempted: Boolean
    var onLink: (BleLinkState) -> Unit
    /** A vehicle result leaves a connect-only relay open. All other outcomes end the session. */
    var onOutcome: (Boolean, String) -> Unit
    var onLog: ((String) -> Unit)?
    fun start(mac: String, seconds: Long = 180)
    fun startBackground(mac: String, canRetry: () -> Boolean) = start(mac, 45)
    fun readRssi(receive: (Int) -> Unit) = Unit
    fun updateCalibration(hex: String) = Unit
    /** Accept at most one command on an idle, authenticated connect-only relay. */
    fun sendAction(action: KeyAction, automatic: Boolean = false): Boolean = false
    fun stop()
}

/**
 * A null action authenticates only. Otherwise the supplied action runs once after authentication.
 * BLE callbacks and timers run on a shared serial handler.
 * The stateful native applet has its own process-wide worker, including across reconnects.
 * 注意：默认动作会自动解锁。仅连接时必须显式传入 action = null。
 */
@SuppressLint("MissingPermission")
internal class HceRelay(
    context: Context,
    private val initialCard: String,
    private val selfTest: Boolean = false,
    private val action: KeyAction? = KeyAction.UNLOCK,
    private val deviceId: String,
    private val calibrationHex: String = "",
) : KeyRelay {
    private companion object {
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val KEY_SERVICE: UUID = UUID.fromString("0000ffef-0000-1000-8000-00805f9b34fb")
        val KEY_WRITE: UUID = UUID.fromString("0000fffd-0000-1000-8000-00805f9b34fb")
        val KEY_NOTIFY: UUID = UUID.fromString("0000fffe-0000-1000-8000-00805f9b34fb")
        const val SELECT_APDU = "00A404000DA00000086849434345444B7631"
        val relayThread = HandlerThread("snowball-ble").apply { start() }
        val appletThread = Executors.newSingleThreadExecutor { Thread(it, "snowball-applet") }
        var current: HceRelay? = null
    }

    override var gattAttempted = false
        private set
    override var onLink: (BleLinkState) -> Unit = {}
    override var onOutcome: (Boolean, String) -> Unit = { _, _ -> }
    override var onLog: ((String) -> Unit)? = null
    private val app = context.applicationContext
    private val handler = Handler(relayThread.looper)
    private val cancelled = AtomicBoolean()
    private val acceptingAction = AtomicBoolean()
    private var command: SnowballWire.Rke? = null
    private val evidence = RelayEvidence()
    private val transcript = StringBuilder()
    private val writes = RelayWrites()
    private var background = false
    private var rssiListener: ((Int) -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var target = ""
    private var started = false
    private var done = false
    private var retries = 0
    private var retryAllowed: () -> Boolean = { true }
    private var startedMs = 0L
    private var handshakeDeadlineMs = 0L
    private var stageMs = 0L
    private var bondReceiver: BroadcastReceiver? = null
    private var gatt: BluetoothGatt? = null
    @Volatile private var generation = 0
    private var mtu = 23
    private var mtuAttempts = 0
    private var mtuSettled = false
    private val pendingFrames = ArrayDeque<ByteArray>()
    private var discovering = false
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var lastFrame: ByteArray? = null
    private var lastFrameMs = 0L
    private var busy = false
    private enum class Phase { HANDSHAKE, CONFIRMING, READY, SEALING_COMMAND, WAITING_CHALLENGE, SEALING_EXECUTE, WAITING_RESULT }
    private var phase = Phase.HANDSHAKE
    private var activeCalibration = calibrationHex

    // A background fetch may finish while BLE is still connecting. Keep writes on the relay thread.
    override fun updateCalibration(hex: String) = post { activeCalibration = hex }

    private fun log(line: String) {
        if (transcript.length < 64_000) transcript.append(SystemClock.elapsedRealtime()).append(' ').appendLine(line)
    }

    private fun diagnostic(event: String) {
        val line = "source=${triggerSource(background)} attempt=${retries + 1} $event"
        log(line)
        runCatching { BleDiagLogger.forApp(app).log("HCE_RELAY", line) }
    }

    private fun actionLog(request: KeyAction): String {
        val rke = SnowballWire.rke(request)
        return "action=${request.name.lowercase()}(${rke.func}/${rke.state})"
    }

    private fun post(delay: Long = 0, block: () -> Unit) {
        handler.postDelayed({
            if (!done && !cancelled.get()) {
                try { block() } catch (failure: Exception) {
                    finish("relay-error-${failure.javaClass.simpleName}")
                }
            }
        }, delay)
    }

    private fun onLinkTask(link: Int, delay: Long = 0, block: () -> Unit) = post(delay) {
        if (generation == link) block()
    }

    private fun <T> applet(work: () -> T, receive: (T) -> Unit) {
        val link = generation
        appletThread.execute {
            if (cancelled.get() || generation != link) return@execute
            try {
                val result = work()
                onLinkTask(link) { receive(result) }
            } catch (_: Exception) {
                onLinkTask(link) { finish("applet-failed") }
            }
        }
    }

    override fun start(mac: String, seconds: Long) = begin(mac, seconds, false)

    override fun startBackground(mac: String, canRetry: () -> Boolean) = begin(mac, 45, true, canRetry)

    private fun begin(mac: String, seconds: Long, silent: Boolean, canRetry: () -> Boolean = { true }) = post {
        if (started) return@post
        startedMs = SystemClock.elapsedRealtime()
        handshakeDeadlineMs = startedMs + seconds * 1_000L
        retryAllowed = canRetry
        check(!silent || action == null)
        background = silent
        started = true
        current?.finish("replaced")
        current = this
        target = requireNotNull(normalizeMac(mac)).chunked(2).joinToString(":")
        require(seconds in 1..3600)
        val mode = action?.let(::actionLog) ?: "connect-only"
        log("start $mode source=${triggerSource(silent)} target=${mask(target)}")
        onLink(BleLinkState.CONNECTING)
        post(seconds * 1000) {
            if (!silent || phase == Phase.HANDSHAKE || phase == Phase.CONFIRMING) finish("window-exhausted")
        }
        val power = app.getSystemService(PowerManager::class.java)
        wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fulwin:ble-relay")
        wakeLock?.setReferenceCounted(false)
        wakeLock?.acquire(seconds * 1000 + 30_000)
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) return@post finish("no-adapter")
        // Discovery belongs to the foreground service. A manual request also knows the exact MAC.
        connect(adapter.getRemoteDevice(target))
    }

    override fun readRssi(receive: (Int) -> Unit) = post {
        if (phase != Phase.READY || !acceptingAction.get() || writes.active != null || rssiListener != null) return@post
        if (gatt?.readRemoteRssi() == true) {
            rssiListener = receive
            onLinkTask(generation, 2500) {
                if (rssiListener === receive) {
                    rssiListener = null
                    drainWriteQueue()
                }
            }
        }
    }

    private fun handshakeWindowExceeded(nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        handshakeDeadlineExceeded(nowMs, handshakeDeadlineMs, phase == Phase.HANDSHAKE || phase == Phase.CONFIRMING)

    private fun connect(device: BluetoothDevice) {
        if (handshakeWindowExceeded()) return finish("window-exhausted")
        if (deviceId.isBlank()) return finish("missing-device-id")
        val link = ++generation
        onLinkTask(link, 60_000) { if (lastFrame == null) finish("connection-timeout") }
        // Self-test uses synthetic data and must finish before SELECT starts the real session.
        val test = selfTest && retries == 0
        applet({
            if (!SnowballHce.initParams(deviceId)) return@applet null
            val report = if (test) runSelfTest() else null
            report to (1..3).any { process(SELECT_APDU).endsWith("9000") }
        }) { result ->
            val (report, selected) = result ?: return@applet finish("init-params-failed")
            report?.let(::log)
            if (!selected) return@applet finish("local-select-failed")
            connectWhenBonded(device, link)
        }
    }

    private fun connectWhenBonded(device: BluetoothDevice, link: Int) {
        val initialState = device.bondState
        if (initialState == BluetoothDevice.BOND_BONDED) return openGatt(device, link)
        if (background) return finish("bond-required")

        onLink(BleLinkState.AWAITING_BOND)
        val receiver = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                onLinkTask(link) {
                    if (bondReceiver !== this) return@onLinkTask
                    val changed = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (changed?.address != device.address) return@onLinkTask
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                        BluetoothDevice.BOND_BONDED -> openGatt(device, link)
                        BluetoothDevice.BOND_NONE -> finish("bond-failed")
                    }
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(receiver, filter)
        bondReceiver = receiver
        onLinkTask(link, 30_000) {
            if (bondReceiver === receiver) finish("bond-timeout")
        }

        // Pairing may have started or finished while the receiver was being registered.
        if (initialState == BluetoothDevice.BOND_NONE && device.bondState == BluetoothDevice.BOND_NONE) {
            if (device.createBond()) return
        }
        when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> openGatt(device, link)
            BluetoothDevice.BOND_BONDING -> Unit
            else -> finish("bond-failed")
        }
    }

    private fun stopBondWait() {
        val receiver = bondReceiver ?: return
        bondReceiver = null
        runCatching { app.unregisterReceiver(receiver) }
    }

    private fun openGatt(device: BluetoothDevice, link: Int) {
        if (bondReceiver != null) {
            stopBondWait()
            onLink(BleLinkState.CONNECTING)
        }
        stageMs = SystemClock.elapsedRealtime()
        gattAttempted = true
        gatt = device.connectGatt(app, false, Callback(link), BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) finish("connect-failed")
    }

    private fun process(apdu: String) = SnowballHce.responseOf(SnowballHce.process(apdu, initialCard)).uppercase()

    /** GET DATA built from the installed card: the applet matches 9F1E against EF01's vSeId. */
    private fun selftestGetData(): String {
        val vSeId = SnowballWire.vSeIdOf(initialCard) ?: "0102030405060708090A0B0C0D0E0F10"
        return SnowballWire.getDataApdu(vSeId, ByteArray(8).also { java.security.SecureRandom().nextBytes(it) })
    }

    private fun runSelfTest(): String {
        process(SELECT_APDU)
        process(selftestGetData())
        val rke = SnowballWire.rke(action ?: KeyAction.LOCK)
        val plain = BleFrameCodec.hex(SnowballWire.rkePlain(rke.func, rke.state))
        val sealed = SnowballWire.stripSw(process(SnowballWire.SEAL + plain))
        val ok = sealed.length == 32 && SnowballWire.stripSw(process(SnowballWire.OPEN + sealed)).equals(plain, true)
        return "selftest roundtrip=$ok"
    }

    private fun closeGatt() {
        generation++
        stopBondWait()
        val active = gatt
        gatt = null
        rssiListener = null
        writes.clear()
        writeChar = null
        notifyChar = null
        mtu = 23
        mtuAttempts = 0
        mtuSettled = false
        pendingFrames.clear()
        discovering = false
        lastFrame = null
        busy = false
        acceptingAction.set(false)
        command = null
        phase = Phase.HANDSHAKE
        runCatching { active?.disconnect() }
        runCatching { active?.close() }
    }

    // A rejected request retries immediately. Accepted requests may never produce a callback.
    private fun requestMtu(g: BluetoothGatt) {
        if (mtuAttempts == 0) stageMs = SystemClock.elapsedRealtime()
        val attempt = ++mtuAttempts
        val requested = runCatching { g.requestMtu(247) }.getOrDefault(false)
        log("mtu-request target=247 attempt=$attempt accepted=$requested")
        if (!requested) return retryMtuOrFallback(g)
        onLinkTask(generation, 2000) {
            if (!mtuSettled && attempt == mtuAttempts) {
                log("mtu-timeout attempt=$attempt")
                retryMtuOrFallback(g)
            }
        }
    }

    private fun retryMtuOrFallback(g: BluetoothGatt) {
        if (mtuAttempts < 5) return requestMtu(g)
        log("mtu-fallback attempt=$mtuAttempts")
        settleMtu()
    }

    private fun settleMtu() {
        diagnostic("mtu=$mtu mtuMs=${SystemClock.elapsedRealtime() - stageMs} requests=$mtuAttempts")
        mtuSettled = true
        while (pendingFrames.isNotEmpty() && !done && !cancelled.get()) {
            onFrame(pendingFrames.removeFirst())
        }
    }

    private fun onNotification(value: ByteArray) {
        if (mtuSettled) onFrame(value) else pendingFrames.addLast(value)
    }

    private fun discover(g: BluetoothGatt) {
        discovering = true
        onLink(BleLinkState.DISCOVERING_SERVICES)
        stageMs = SystemClock.elapsedRealtime()
        if (!g.discoverServices()) finish("discover-failed")
    }

    private fun connectionLost(g: BluetoothGatt, status: Int, reason: String) {
        val now = SystemClock.elapsedRealtime()
        val expired = handshakeWindowExceeded(now)
        val delay = if (expired) null else handshakeRetryDelayMs(
            background, phase == Phase.HANDSHAKE, action == null && command == null, retries,
        )
        diagnostic("$reason status=$status phase=$phase elapsedMs=${now - startedMs} retryMs=${delay ?: 0}")
        if (expired) return finish("window-exhausted")
        if (delay == null) return finish(reason)
        val device = g.device
        closeGatt()
        // Keep the session busy throughout the short wait, including for the discovery owner.
        onLink(BleLinkState.CONNECTING)
        onLinkTask(generation, delay) {
            if (handshakeWindowExceeded()) return@onLinkTask finish("window-exhausted")
            if (!retryAllowed()) return@onLinkTask finish("request-expired")
            retries++
            connect(device)
        }
    }

    private inner class Callback(private val link: Int) : BluetoothGattCallback() {
        private fun active(g: BluetoothGatt, block: () -> Unit) = onLinkTask(link) {
            if (g === gatt) block()
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = active(g) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                if (!discovering) {
                    diagnostic("connected status=$status connectMs=${SystemClock.elapsedRealtime() - stageMs}")
                    discover(g)
                }
            } else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionLost(g, status, "disconnected")
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) = active(g) {
            val listener = rssiListener
            rssiListener = null
            drainWriteQueue()
            if (status == BluetoothGatt.GATT_SUCCESS && rssi in -127..-1) listener?.invoke(rssi)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = active(g) {
            if (mtuAttempts == 0 || mtuSettled) return@active
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                this@HceRelay.mtu = mtu
                log("mtu=$mtu (attempt $mtuAttempts)")
                settleMtu()
            } else {
                diagnostic("mtu-negotiation status=$status mtu=$mtu request=$mtuAttempts")
                retryMtuOrFallback(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = active(g) {
            if (writeChar != null) return@active
            diagnostic("services status=$status discoveryMs=${SystemClock.elapsedRealtime() - stageMs}")
            if (status != BluetoothGatt.GATT_SUCCESS) return@active connectionLost(g, status, "services-failed")
            val service = g.getService(KEY_SERVICE) ?: return@active finish("no-key-service")
            writeChar = service.getCharacteristic(KEY_WRITE) ?: return@active finish("no-key-write")
            val notify = service.getCharacteristic(KEY_NOTIFY) ?: return@active finish("no-key-notify")
            notifyChar = notify
            val desc = notify.getDescriptor(CLIENT_CONFIG) ?: return@active finish("no-cccd")
            if (!g.setCharacteristicNotification(notify, true)) return@active finish("notify-failed")
            val value = when {
                notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                notify.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 ->
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> return@active finish("notify-unsupported")
            }
            onLink(BleLinkState.AUTHENTICATING)
            stageMs = SystemClock.elapsedRealtime()
            enqueue(RelayWrites.Job(desc, "cccd", value))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = active(g) {
            diagnostic("cccd status=$status cccdMs=${SystemClock.elapsedRealtime() - stageMs}")
            if (acknowledged(d, status) && d.uuid == CLIENT_CONFIG) {
                onLinkTask(link, 300) { requestMtu(g) }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            active(g) { acknowledged(c, status) }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val bytes = value.copyOf()
            active(g) { if (c === notifyChar) onNotification(bytes) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val bytes = c.value?.copyOf() ?: return
            active(g) { if (c === notifyChar) onNotification(bytes) }
        }
    }

    private fun enqueue(job: RelayWrites.Job) {
        if (done || cancelled.get()) return
        writes.enqueue(job)
        drainWriteQueue()
    }

    @Suppress("DEPRECATION")
    private fun drainWriteQueue() {
        if (done || cancelled.get() || rssiListener != null) return
        val g = gatt ?: return
        val job = writes.startNext() ?: return
        val bytes = job.bytes
        val queued = when (val target = job.target) {
            is BluetoothGattDescriptor -> if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(target, bytes) == BluetoothStatusCodes.SUCCESS
            } else {
                target.value = bytes
                g.writeDescriptor(target)
            }
            is BluetoothGattCharacteristic -> {
                // `g34.java:108-116`: never truncate and never retry — refuse the frame and abort.
                val limit = maxOf(20, mtu - 3)
                if (bytes.size > limit) {
                    log("frame-too-large(len=${bytes.size},mtu=$mtu)")
                    return finish("frame-too-large")
                }
                val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(target, bytes, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    target.writeType = type
                    target.value = bytes
                    g.writeCharacteristic(target)
                }
            }
            else -> error("unknown operation")
        }
        log("tx ${job.label} len=${bytes.size} queued=$queued")
        evidence.recordAttempt(queued)
        if (!queued) return finish("write-failed(${job.label})")
        if (job.label == "command") phase = Phase.WAITING_CHALLENGE
        if (job.label == "execute") phase = Phase.WAITING_RESULT
        onLinkTask(generation, 2000) {
            if (writes.active === job) finish("write-timeout(${job.label})")
        }
    }

    private fun acknowledged(target: Any, status: Int): Boolean {
        val success = status == BluetoothGatt.GATT_SUCCESS
        val job = writes.acknowledge(target, success) ?: return false
        evidence.recordCallback(success)
        if (!success) {
            diagnostic("write-failed label=${job.label} status=$status")
            finish("write-failed(${job.label})")
            return false
        }
        drainWriteQueue()
        return true
    }

    private fun sendReply(label: String, flags: Int, body: ByteArray, onSuccess: (() -> Unit)? = null) {
        val target = writeChar ?: return finish("no-key-write")
        enqueue(RelayWrites.Job(target, label, BleFrameCodec.buildPeer(flags, body), onSuccess))
    }

    private fun onFrame(value: ByteArray) {
        val peer = BleFrameCodec.parsePeer(value) ?: return log(
            "rx-unparsed len=${value.size} head=${BleFrameCodec.hex(value.copyOf(minOf(12, value.size)))}"
        )
        val now = SystemClock.elapsedRealtime()
        if (value.contentEquals(lastFrame) && now - lastFrameMs < 600L) return
        lastFrame = value
        lastFrameMs = now
        onLinkTask(generation, 30_000) {
            if (lastFrame === value && (action != null || phase == Phase.HANDSHAKE)) finish("vehicle-idle")
        }
        log("rx flags=${peer.flags} len=${value.size}")
        when (peer.flags) {
            SnowballWire.FLAGS_COMMAND -> onCommand(peer.body)
            SnowballWire.FLAGS_ENCRYPTED -> onEncrypted(peer.body)
        }
    }

    private fun sendDeviceInfo() {
        SnowballWire.deviceInfoBody(SnowballWire.deviceLabel(Build.MODEL))?.let {
            sendReply("device-info", SnowballWire.FLAGS_REPLY, it)
        }
    }

    private fun sendCalibration() {
        val body = SnowballWire.calibrationBody(activeCalibration) ?: return log("no-calibration")
        sendReply("calibration", SnowballWire.FLAGS_REPLY, body)
    }

    private fun onCommand(body: ByteArray) {
        if (SnowballWire.isDeviceBlockRequest(body)) {
            val kind = body[4].toInt() and 0xFF
            log("rx device-block kind=$kind")
            when (kind) {
                4 -> sendDeviceInfo()
                1 -> sendCalibration()
            }
            return
        }
        val apdu = SnowballWire.apduOf(body) ?: return
        val hex = BleFrameCodec.hex(apdu).uppercase()
        if (hex.startsWith("8080") && (apdu.size <= 5 || (apdu[4].toInt() and 255) != apdu.size - 5)) {
            return finish("invalid-auth-length")
        }
        if (busy || phase != Phase.HANDSHAKE) return finish("unexpected-apdu")
        busy = true
        applet({
            process(hex).ifEmpty {
                process(SELECT_APDU)
                process(hex)
            }
        }) { result ->
            busy = false
            if (result.isEmpty()) {
                return@applet finish("apdu-rejected(sw=----,apdu=${hex.take(4)})")
            }
            if (result.length % 2 != 0) {
                return@applet finish("apdu-invalid(apdu=${hex.take(4)})")
            }
            // Answer first, then gate the state transition on the status word (`y34.java:380-396`):
            // the reference implementation writes the reply and only afterwards checks for 9000,
            // aborting the session (ERROR) when the trailer is anything else — "认证数据失败".
            log("apdu=${hex.take(4)} sw=${result.takeLast(4)} mtu=$mtu")
            sendReply("apdu", SnowballWire.FLAGS_REPLY, SnowballWire.replyBody(BleFrameCodec.bytes(result)))
            if (done) return@applet
            if (!result.endsWith("9000")) {
                log("  applet-sw ${result.takeLast(4)} after ${hex.take(4)} — 认证数据失败, aborting session")
                return@applet finish("apdu-rejected(sw=${result.takeLast(4)},apdu=${hex.take(4)})")
            }
            when {
                hex.startsWith("80CA") -> {
                    // Per hajirui y34.java:401-428, 80CA only keeps the session in AUTHENTICATING;
                    // never send RKE commands until 8080 mutual auth succeeds.
                    onLinkTask(generation, 10_000) {
                        if (phase == Phase.HANDSHAKE) finish("auth-timeout(no-8080)")
                    }
                }
                hex.startsWith("8080") -> {
                    phase = Phase.CONFIRMING
                    // The serial queue can only acknowledge confirm after the 8080 reply succeeded.
                    sendReply("confirm", SnowballWire.FLAGS_ACK, SnowballWire.CONFIRM_BODY) {
                        if (done || cancelled.get() || phase != Phase.CONFIRMING) return@sendReply
                        diagnostic("authenticated authTotalMs=${SystemClock.elapsedRealtime() - startedMs}")
                        phase = Phase.READY
                        acceptingAction.set(action == null)
                        if (action == null) releasePower()
                        onLink(BleLinkState.AUTHENTICATED)
                        if (action != null) onLinkTask(generation, 600) { pushCommand(action) }
                    }
                    if (activeCalibration.isNotBlank()) sendCalibration()
                    sendDeviceInfo()
                }
            }
        }
    }

    private fun seal(label: String, plain: ByteArray) {
        applet({ SnowballWire.stripSw(process(SnowballWire.SEAL + BleFrameCodec.hex(plain))) }) { sealed ->
            if (sealed.length != 32) return@applet finish("seal-failed")
            sendReply(label, SnowballWire.FLAGS_ENCRYPTED_REPLY, BleFrameCodec.bytes(sealed))
        }
    }

    override fun sendAction(action: KeyAction, automatic: Boolean): Boolean {
        if (cancelled.get() || !acceptingAction.compareAndSet(true, false)) return false
        post {
            log("${actionLog(action)} source=${triggerSource(automatic)}")
            pushCommand(action)
        }
        return true
    }

    private fun pushCommand(request: KeyAction) {
        check(!busy && phase == Phase.READY)
        if (action == null) wakeLock?.acquire(35_000)
        val rke = SnowballWire.rke(request)
        command = rke
        phase = Phase.SEALING_COMMAND
        // Idle authenticated sessions use the overall window. Bound each command separately.
        if (action == null) onLinkTask(generation, 30_000) {
            if (command === rke) finish("vehicle-idle")
        }
        seal("command", SnowballWire.rkePlain(rke.func, rke.state))
    }

    private fun onEncrypted(blob: ByteArray) {
        val rke = command ?: return
        val expected = phase
        if ((expected != Phase.WAITING_CHALLENGE && expected != Phase.WAITING_RESULT) || blob.size != 16) return
        applet({ SnowballWire.stripSw(process(SnowballWire.OPEN + BleFrameCodec.hex(blob))) }) { hex ->
            if (command !== rke || phase != expected) return@applet
            if (hex.length != 32) return@applet finish("open-failed")
            val opened = BleFrameCodec.bytes(hex)
            val challenge = SnowballWire.challengeOf(opened)
            if (challenge != null) {
                if (expected != Phase.WAITING_CHALLENGE) return@applet
                phase = Phase.SEALING_EXECUTE
                seal("execute", SnowballWire.executePlain(rke.func, rke.state, challenge))
            } else if (expected == Phase.WAITING_RESULT && opened[0].toInt() == 2 && opened[1].toInt() == 3) {
                val ok = SnowballWire.executedOk(opened)
                val result = if (ok) "vehicle-acked" else "vehicle-rejected"
                if (action != null) return@applet finish(result, ok)
                log(result)
                command = null
                phase = Phase.READY
                releasePower()
                acceptingAction.set(true)
                onOutcome(ok, result)
            }
        }
    }

    override fun stop() {
        if (cancelled.compareAndSet(false, true)) handler.post { finish("cancelled") }
    }

    private fun releasePower() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
    }

    private fun finish(reason: String, success: Boolean = false) {
        if (done) return
        done = true
        cancelled.set(true)
        handler.removeCallbacksAndMessages(null)
        closeGatt()
        releasePower()
        wakeLock = null
        if (current === this) current = null
        val summary = "${action ?: "connect-only"} $reason connectionSource=${triggerSource(background)} ${evidence.summary()}"
        log(summary)
        runCatching { onLink(BleLinkState.DISCONNECTED) }
        runCatching { onOutcome(success, reason) }
        runCatching { BleDiagLogger.forApp(app).log("HCE_RELAY", summary) }
        val text = transcript.toString()
        runCatching {
            val file = File(app.filesDir, "relay.log")
            if (file.exists()) file.copyTo(File(app.filesDir, "relay.previous.log"), overwrite = true)
            file.writeText(text)
        }
        runCatching { onLog?.invoke(text) }
    }
}
