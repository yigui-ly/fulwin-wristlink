package io.github.yigui.fulwin.digitalkey

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private fun mainExecutor(): Executor {
    val handler = Handler(Looper.getMainLooper())
    return Executor { handler.post(it) }
}

private fun androidLink(context: Context): ProbeLink = object : ProbeLink {
    private val link = AndroidBleKeyLink(context)
    override fun start(vehicle: BleVehicleContext, receive: (ProbeUpdate) -> Unit) =
        link.startProbeAndConnect(vehicle) { state, result -> receive(ProbeUpdate(state, result)) }
    override fun disconnect() = link.disconnect()
    override fun close() = link.close()
}

private fun Context?.androidId() = this?.let { Settings.Secure.getString(it.contentResolver, Settings.Secure.ANDROID_ID) }

private fun provisioner(session: StatusCredentials, token: String, serial: String): SnbpsProvisioner {
    val usable = token.takeUnless {
        (SnbpsIdentity.jwtExpiry(it) ?: Long.MAX_VALUE) <= System.currentTimeMillis() / 1000
    }.orEmpty()
    return SnbpsProvisioner(SnbpsIdentity(usable, requireNotNull(session.sdkToken), serial,
        accountId = SnbpsIdentity.jwtClaim(token, "ntspUserId").orEmpty(),
        deviceId = SnbpsIdentity.jwtClaim(token, "deviceId").orEmpty()))
}

enum class BackgroundConnectResult { AUTHENTICATED, FAILED, CANCELLED }

/** Mutations run on a single worker. Listen for their resulting snapshots. */
class WatchDigitalKeyController internal constructor(
    private val environment: () -> BleEnvironment, private val vault: KeyStoreView,
    private val link: ProbeLink, private val callbacks: Executor, private val worker: Executor,
    private val diag: BleDiagLogger = BleDiagLogger(null),
    private val loadConfig: () -> BleLocalConfig? = { null },
    private val deviceId: () -> String? = { null },
    private val provisioningClient: IngeekProvisioningClient = IngeekProvisioningClient(),
    private val cacheConfig: (String) -> Unit = {},
    private val snbpsAuthToken: (String) -> String? = { null },
    private val cacheSnbpsAuthToken: (String, String) -> Unit = { _, _ -> },
    private val snbpsSerialNumber: () -> String = { "" },
    private val relayContext: Context? = null,
    private val importer: ClassicKeyMaterialImporter? = null,
    private val issueCard: (BleVehicleContext, StatusCredentials, String, String, () -> Unit) -> IssuedCard =
        { vehicle, session, token, serial, beforeApply ->
            provisioner(session, token, serial).issue(vehicle.vin, session.phone, relayContext.androidId(), beforeApply)
        },
    newRelay: ((String, Boolean, KeyAction) -> KeyRelay)? = null,
    private val legacyCardFile: File? = relayContext?.let { File(it.filesDir, "card.json") },
    private val legacyCard: () -> String? = { legacyCardFile?.takeIf(File::isFile)?.readText() },
    newConnectedRelay: ((String) -> KeyRelay)? = null,
    private val listKeys: (String, StatusCredentials, String, String) -> List<RemoteKeyItem> = { vin, session, token, serial ->
        provisioner(session, token, serial).listKeys(vin, session.phone, relayContext.androidId())
    },
    private val calibrationWorker: Executor = Executors.newSingleThreadExecutor(),
    private val fetchCalibration: (String, String?, StatusCredentials, String, String) -> String? =
        { vin, cardId, session, token, serial ->
            provisioner(session, token, serial).fetchCalibration(vin, cardId, session.phone, relayContext.androidId())
        },
    private val newHceRelay: (String, Boolean, KeyAction?, String, String) -> KeyRelay = { card, test, action, id, calibration ->
        val injected = if (action == null) newConnectedRelay?.invoke(card) else newRelay?.invoke(card, test, action)
        injected ?: HceRelay(requireNotNull(relayContext), card, test, action, deviceId = id, calibrationHex = calibration)
    }
) : AutoCloseable {
    constructor(context: Context, callbackExecutor: Executor = mainExecutor(), materialVerifier: ClassicMaterialVerifier? = null) : this(
        BleEnvironmentChecker(context)::check, DigitalKeyVault(context), androidLink(context),
        callbackExecutor, Executors.newSingleThreadExecutor(), BleDiagLogger.forApp(context),
        BleLocalConfigStore(context.applicationContext, DigitalKeyVault(context))::load,
        DigitalKeyVault(context)::deviceFingerprint,
        cacheConfig = DigitalKeyVault(context)::cacheConfig,
        snbpsAuthToken = DigitalKeyVault(context)::snbpsAuthToken,
        cacheSnbpsAuthToken = DigitalKeyVault(context)::cacheSnbpsAuthToken,
        snbpsSerialNumber = DigitalKeyVault(context)::snbpsSerialNumber,
        relayContext = context.applicationContext,
        importer = ClassicKeyMaterialImporter({ context.getExternalFilesDir("config") }, materialVerifier,
            DigitalKeyVault(context)::importMaterial)
    )

    companion object {
        /** Reserved synthetic scope. The host assigns it only in its offline demo session. */
        const val DEMO_ACCOUNT_SCOPE = "demo"
    }
    fun logEvent(tag: String, message: String) = diag.log(tag, message)
    /** Host hook for showing the relay transcript on the watch itself. */
    var onRelayLog: ((String) -> Unit)? = null
    fun addTestMarker(note: String = "车旁手动标记") = diag.mark(note)
    fun diagLogCount(): Int = diag.entryCount()
    fun diagLogDirectory(): String = diag.logDirectoryPath()

    private val listeners = CopyOnWriteArraySet<(KeySnapshot) -> Unit>()
    @Volatile private var snapshot = KeySnapshot()
    @Volatile private var closed = false
    private var session = 0L
    @Volatile private var relay: KeyRelay? = null
    private var stopAfterCommand = false
    private var backgroundRelay = false
    private var backgroundHandshake: CompletableFuture<BackgroundConnectResult>? = null

    private var probing = false
    private var autoConnectPaused = false
    private var startingBackground = false
    private var pendingCalibration: CompletableFuture<String?>? = null
    private var pendingBle: KeyOperationRecord? = null
    private var usingLegacyCard = false
    private var requestedDemo = false
    private var activationBlocked = false
    private var config: BleLocalConfig? = null
    private var credentials = StatusCredentials(null, null, null)
    private var initialized: InitializedStatusSession? = null
    private var probeAuth = 0

    fun reloadLocalConfig() = submit {
        var invalidConfig = false
        val summary = try {
            config = loadConfig()
            config?.summary ?: "未找到本地配置"
        } catch (_: Exception) {
            config = null
            invalidConfig = true
            "配置无效、已过期或无法读取"
        }
        val masked = try { mask(deviceId()) } catch (_: Exception) { "—" }
        diag.log("CONFIG", "loaded=${config != null}")
        refresh(snapshot.copy(localConfigLoaded = config != null, localConfigSummary = summary,
            deviceIdMasked = masked, remoteStatusSummary = null))
        if (invalidConfig) return@submit
        val detail = try {
            importer?.import(snapshot.vehicle, credentials.phone, deviceId(), config)
        } catch (failure: ImportRejected) {
            diag.log("IMPORT", failure.reason)
            record("IMPORT", failure.reason)
            return@submit
        } catch (_: Exception) {
            record("IMPORT", "无法读取导入文件或写入加密仓")
            return@submit
        }
        if (detail != null) {
            diag.log("IMPORT", detail)
            refresh(snapshot)
            publish(snapshot.copy(blockerMessage = detail, lastOperation = KeyOperationRecord("IMPORT", "LOCAL",
                System.currentTimeMillis(), KeyOperationStatus.VERIFIED, detail)))
        }
    }

    fun updateSessionCredentials(phone: String?, sdkToken: String?, dtspUserId: String?,
                                 accessToken: String? = null) = submit {
        if (phone != credentials.phone || sdkToken != credentials.sdkToken ||
            dtspUserId != credentials.userId || accessToken != credentials.accessToken) {
            val identityChanged = phone != credentials.phone || dtspUserId != credentials.userId
            cancelPendingCalibration()
            initialized = null
            credentials = StatusCredentials(phone, sdkToken, dtspUserId, accessToken)
            val next = if (identityChanged && (relay != null ||
                (snapshot.link != BleLinkState.IDLE && snapshot.link != BleLinkState.DISCONNECTED))) {
                invalidate()
                snapshot.copy(link = BleLinkState.DISCONNECTED, probe = null)
            } else snapshot
            publish(next.copy(remoteStatusSummary = null, remoteKeys = emptyList()))
        }
    }

    /** Supplied by the provider that initialized this watch. Cleared on account/credential changes. */
    fun updateInitializedStatusSession(value: InitializedStatusSession?) = submit {
        initialized = value
        publish(snapshot.copy(remoteStatusSummary = null))
    }

    fun queryRemoteKeyStatus() = submit { readRemoteKeyStatus() }

    fun refreshRemoteKeys() = submit {
        fun unavailable(message: String) {
            publish(snapshot.copy(remoteKeys = emptyList(), remoteStatusSummary = message))
        }
        val vehicle = snapshot.vehicle ?: return@submit unavailable("请先选择车辆")
        if (vehicle.accountScope == DEMO_ACCOUNT_SCOPE) return@submit unavailable("演示车辆无法查询云端钥匙")
        if (credentials.sdkToken.isNullOrBlank() || vehicle.vin.length != 17) {
            return@submit unavailable("请先登录并确认车辆识别码")
        }
        val keys = try {
            val token = snbpsAuthToken(vehicle.accountScope).orEmpty()
            val serial = snbpsSerialNumber()
            require(serial.isNotBlank())
            val localId = snapshot.localKey?.cardId?.takeUnless { it == "—" }
            listKeys(vehicle.vin, credentials, token, serial).map { key ->
                if (key.keyId == localId) key.copy(isCurrentDevice = true) else key
            }
        } catch (_: Exception) {
            return@submit unavailable("云端钥匙列表查询失败")
        } finally {
            calibrationFor(vehicle)
        }
        publish(snapshot.copy(remoteKeys = keys, remoteStatusSummary = if (keys.isEmpty()) "本车暂无云端钥匙" else null))
    }

    private fun cancelPendingCalibration() {
        val previous = pendingCalibration
        pendingCalibration = null
        previous?.cancel(false)
    }

    /** Never wait for the network on the controller worker. Share one lookup across refresh and BLE. */
    private fun calibrationFor(vehicle: BleVehicleContext): String {
        val local = snapshot.localKey ?: return ""
        if (local.source != "snowball" || snapshot.provisioning != ProvisioningState.LOCAL_MATERIAL_READY) return ""
        try {
            SnowballWire.validCalibration(vault.calibrationHex(vehicle))?.let { return it }
            val sessionCredentials = credentials
            if (sessionCredentials.sdkToken.isNullOrBlank() || vehicle.vin.length != 17) return ""
            pendingCalibration?.let { return it.getNow(null).orEmpty() }
            val token = snbpsAuthToken(vehicle.accountScope).orEmpty()
            val serial = snbpsSerialNumber().takeIf { it.isNotBlank() } ?: return ""
            val cardId = local.cardId.takeUnless { it.isBlank() || it == "—" }
            val request = CompletableFuture.supplyAsync({
                SnowballWire.validCalibration(fetchCalibration(vehicle.vin, cardId, sessionCredentials, token, serial))
            }, calibrationWorker)
            pendingCalibration = request
            request.whenComplete { hex, _ ->
                submit {
                    if (pendingCalibration !== request) return@submit
                    pendingCalibration = null
                    if (hex == null || snapshot.vehicle != vehicle || snapshot.localKey != local) return@submit
                    try {
                        vault.saveCalibration(vehicle, hex)
                    } catch (_: Exception) {
                        diag.log("SNBPS", "calibration cache failed")
                    }
                    relay?.updateCalibration(hex)
                }
            }
            return request.getNow(null).orEmpty()
        } catch (_: Exception) {
            return ""
        }
    }

    private fun readRemoteKeyStatus() {
        val local = config
        val selected = snapshot.vehicle
        val auth = initialized
        val missing = credentials.missing()
        val message = when {
            selected == null -> "请先选择车辆"
            selected.accountScope == DEMO_ACCOUNT_SCOPE -> "演示车辆无法查询云端状态"
            local == null -> "缺少有效领钥服务配置"
            local.vin != selected.vin -> "配置与当前车辆不匹配"
            local.expiresAtSeconds <= System.currentTimeMillis() / 1000 -> "领钥服务配置已过期"
            missing != null -> missing
            auth == null -> "缺少本表已初始化的 SDK 授权会话"
            else -> try {
                val code = provisioningClient.queryStatus(local, selected.vin, requireNotNull(deviceId()), credentials, auth)
                when (code) {
                    0 -> "本车暂无可下载钥匙"
                    1, 2 -> "云端状态允许下载（$code）"
                    3 -> "云端钥匙已撤销"
                    4 -> "云端钥匙已过期"
                    5 -> "云端钥匙已冻结"
                    6 -> "云端钥匙无效"
                    else -> "云端返回未知状态（$code）"
                }
            } catch (_: Exception) { "查询失败，云端钥匙状态未知" }
        }
        publish(snapshot.copy(remoteStatusSummary = message))
    }

    /** Debug probe with an injected config; caches it in the vault first. */
    fun probeInitializeWithConfig(json: String, authMode: Int = 0) = submit {
        probeAuth = authMode
        try {
            cacheConfig(json)
            config = loadConfig()
            Log.i("IngeekProbe", "config cached loaded=${config != null} authMode=$authMode")
        } catch (t: Throwable) {
            Log.i("IngeekProbe", "config failed ${t.message}")
        }
        runProbe()
    }

    /** Debug probe: 00 initialize, then 35 status. Never downloads or replaces key material. */
    fun probeInitialize() = submit { runProbe() }

    /** Read-only SNBPS probe: capability query and key list. Never applies for a key. */
    fun probeSnbps(vinOverride: String? = null, authTokenOverride: String? = null) = submit {
        val vin = vinOverride?.trim()?.takeIf { it.length == 17 } ?: snapshot.vehicle?.vin
        if (vin.isNullOrBlank()) { Log.i("SnbpsProbe", "no-vin"); return@submit }
        authTokenOverride?.trim()?.takeIf { it.isNotEmpty() }?.let {
            try {
                snapshot.vehicle?.let { vehicle -> cacheSnbpsAuthToken(vehicle.accountScope, it) }
                Log.i("SnbpsProbe", "token cached exp=${SnbpsIdentity.jwtExpiry(it)}")
            } catch (t: Throwable) { Log.i("SnbpsProbe", "token cache failed $t") }
        }
        val authToken = authTokenOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: try { snapshot.vehicle?.accountScope?.let(snbpsAuthToken) } catch (_: Throwable) { null }
        if (authToken.isNullOrBlank()) { Log.i("SnbpsProbe", "no-auth-token"); return@submit }
        val tokenExp = SnbpsIdentity.jwtExpiry(authToken)
        if (tokenExp != null && tokenExp * 1000 <= System.currentTimeMillis()) {
            Log.i("SnbpsProbe", "auth-token expired at $tokenExp"); return@submit
        }
        val tsp = credentials.sdkToken
        if (tsp.isNullOrBlank()) { Log.i("SnbpsProbe", "no-tsp-token"); return@submit }
        val serial = try { snbpsSerialNumber() } catch (_: Throwable) { "" }
        val identity = try {
            SnbpsIdentity(authToken = authToken, tspToken = tsp, serialNumber = serial,
                accountId = SnbpsIdentity.jwtClaim(authToken, "ntspUserId").orEmpty(),
                deviceId = SnbpsIdentity.jwtClaim(authToken, "deviceId").orEmpty())
        } catch (t: Throwable) {
            Log.i("SnbpsProbe", "identity failed ${t.javaClass.simpleName}: ${t.message}"); return@submit
        }
        val client = SnbpsClient(identity)
        try {
            val masked = vin.take(3) + "****" + vin.takeLast(4)
            Log.i("SnbpsProbe", "start vin=$masked serialLen=${serial.length} acct=${identity.accountId} exp=$tokenExp")
            val q = client.querySupportProto(vin)
            Log.i("SnbpsProbe", "querySupportProto http=${q.code} ok=${q.ok} body=${q.body.take(700)}")
            if (q.ok) {
                val protocols = q.json?.optJSONObject("body")?.optJSONArray("vehicleSupportProtocols")
                    ?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                publish(snapshot.copy(remoteStatusSummary = "SNBPS 支持协议 ${protocols.joinToString("/")}"))
            } else {
                publish(snapshot.copy(remoteStatusSummary = "SNBPS 能力查询失败 ${q.code}"))
            }
            for (type in listOf("1", "2", "3")) {
                val l = client.listByVinAndType(vin, type)
                Log.i("SnbpsProbe", "list type=$type http=${l.code} body=${l.body.take(500)}")
            }
        } catch (t: Throwable) {
            Log.i("SnbpsProbe", "failed ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun notifyUser(text: String) {
        val ctx = relayContext ?: return
        Handler(Looper.getMainLooper()).post {
            try {
                android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {}
            try {
                val v = ctx.getSystemService(android.os.Vibrator::class.java)
                if (v != null && v.hasVibrator()) {
                    v.vibrate(android.os.VibrationEffect.createOneShot(140, 120))
                }
            } catch (_: Throwable) {}
        }
    }

    /** Debug probe: connect to the vehicle and relay incoming frames to the bundled card applet. */
    fun startHceRelay(mac: String, cardJson: String?, seconds: Long = 300, selfTest: Boolean = false) = submit {
        performLocal(KeyAction.UNLOCK, mac, cardJson, seconds, selfTest, debug = true)
    }

    /** Debug probe: drive the bundled Snowball HCE applet locally. No cloud, no key change. */
    fun probeHce(cardJson: String?, apduHex: String?, step: String?, paramsJson: String?) = submit {
        Log.i("HceProbe", "library=${SnowballHce.status}")
        if (step == "selftest" || step == null) Log.i("HceProbe", SnowballHce.selfTest())
        if (step == "init" || step == null) {
            val params = paramsJson ?: "{}"
            Log.i("HceProbe", "initParams len=${params.length} ok=${SnowballHce.initParams(params)}")
            return@submit
        }
        if (cardJson.isNullOrBlank()) { Log.i("HceProbe", "no card json"); return@submit }
        Log.i("HceProbe", "card json length=${cardJson.length}")
        if (step == "cardid") {
            Log.i("HceProbe", SnowballHce.cardId(cardJson))
            return@submit
        }
        if (step == "vseid") {
            Log.i("HceProbe", SnowballHce.vSeId(cardJson))
            return@submit
        }
        if (step == "swap") {
            Log.i("HceProbe", "swap initiate")
            Log.i("HceProbe", SnowballHce.process(apduHex ?: "", cardJson, paramsJson ?: ""))
            return@submit
        }
        if (step == "apdus") {
            // Comma separated APDU list, run in one applet instance so session state carries over.
            val list = apduHex ?: "00A404000DA00000086849434345444B7631"
            for (apdu in list.split(",")) {
                val one = apdu.trim()
                if (one.isEmpty()) continue
                val reply = SnowballHce.process(one, cardJson, paramsJson ?: "")
                Log.i("HceProbe", "apdu=$one -> $reply")
            }
            return@submit
        }
        if (step == "rke") {
            // Full unlock command path through the bundled applet, without the car: SELECT, GET DATA,
            // seal the RKE command, open it again. Any 6Axx/6985 here means a car trip would fail.
            // The GET DATA below uses the captured frame shape with every card/vehicle identifier
            // replaced by a same-length synthetic value; no real vSeId is kept in the source.
            Log.i("HceProbe", "rke: select -> ${SnowballHce.responseOf(SnowballHce.process(
                "00A404000DA00000086849434345444B7631", cardJson, paramsJson ?: ""))}")
            // 9F1E 必须等于卡内 EF01 记录的 vSeId，否则 applet 回 6985；从卡里读，代码里不留真实标识。
            val vSeId = SnowballWire.vSeIdOf(cardJson)
            if (vSeId == null) {
                Log.i("HceProbe", "rke: 卡片缺少 EF01，无法构造 GET DATA")
                return@submit
            }
            val rnd = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
            Log.i("HceProbe", "rke: vSeId=${vSeId.take(8)}… rnd=${BleFrameCodec.hex(rnd)}")
            val gpo = SnowballHce.responseOf(SnowballHce.process(
                SnowballWire.getDataApdu(vSeId, rnd), cardJson, paramsJson ?: ""))
            Log.i("HceProbe", "rke: get-data -> ${gpo.length / 2}B ${gpo.takeLast(8)}")
            val plain = SnowballWire.rkePlain(SnowballWire.RKE_UNLOCK_FUNC, SnowballWire.RKE_UNLOCK_STATE)
            val plainHex = BleFrameCodec.hex(plain).uppercase()
            Log.i("HceProbe", "rke: plain=$plainHex")
            val sealed = SnowballWire.stripSw(SnowballHce.responseOf(SnowballHce.process(
                SnowballWire.SEAL + plainHex, cardJson, paramsJson ?: "")))
            Log.i("HceProbe", "rke: seal=${sealed.length / 2}B $sealed")
            if (sealed.length == 32) {
                val opened = SnowballWire.stripSw(SnowballHce.responseOf(SnowballHce.process(
                    SnowballWire.OPEN + sealed, cardJson, paramsJson ?: "")))
                Log.i("HceProbe", "rke: open=${opened.length / 2}B $opened roundtrip=${opened == plainHex}")
            }
            return@submit
        }
        if (step == "process") {
            Log.i("HceProbe", "initParams(card) -> ${SnowballHce.initParams(cardJson)}")
            Log.i("HceProbe", SnowballHce.process(
                apduHex ?: "00A404000EA00000086849434345444B7631", cardJson, paramsJson ?: ""))
            return@submit
        }
        if (step == "process2") {
            Log.i("HceProbe", "process2 init-empty -> ${SnowballHce.initParams("")}")
            Log.i("HceProbe", SnowballHce.process(apduHex ?: "00A404000EA00000086849434345444B7631", cardJson,
                paramsJson ?: """{"readerId":"","readerType":"","readerRnd":""}"""))
            return@submit
        }
    }

    /** Debug probe: register this watch as an Ingeek (银基) VCK device. Never downloads a key. */
    fun probeVck() = submit {
        val token = credentials.sdkToken
        val uid = credentials.userId
        val phone = credentials.phone
        if (token.isNullOrBlank() || uid.isNullOrBlank() || phone.isNullOrBlank()) {
            Log.i("VckProbe", "missing credentials token=${token != null} uid=$uid phone=${phone != null}")
            return@submit
        }
        val deviceId = try { deviceId() } catch (_: Throwable) { null }
        if (deviceId.isNullOrBlank()) { Log.i("VckProbe", "no-device-id"); return@submit }
        try {
            val keyPair = VckDeviceKey.obtain()
            val client = VckClient(VckIdentity(token, uid, phone, deviceId))
            Log.i("VckProbe", "start deviceLen=${deviceId.length} rsa=${keyPair.public.algorithm}")
            val reg = client.registerDevice(keyPair)
            Log.i("VckProbe", "register ok=${reg.ok} code=${reg.code}")
            val app = client.queryApp()
            Log.i("VckProbe", "queryApp ok=${app.ok} code=${app.code}")
            val ping = client.ping()
            Log.i("VckProbe", "ping ok=${ping.ok} code=${ping.code}")
            publish(snapshot.copy(remoteStatusSummary = "银基设备登记 ${if (reg.ok) "成功" else "失败(${reg.code})"}"))
        } catch (t: Throwable) {
            Log.i("VckProbe", "failed ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Debug probe: ask SNBPS to bootstrap this watch as a new device (no auth token needed). */
    fun probeSnbpsEnroll(vinOverride: String? = null) = submit {
        val tsp = credentials.sdkToken
        if (tsp.isNullOrBlank()) { Log.i("SnbpsProbe", "enroll: no-tsp-token"); return@submit }
        // 只读探针：VIN 由调用方注入，仓库里不留真实 VIN。
        val probeVin = vinOverride?.takeIf { it.isNotBlank() }
        if (probeVin == null) { Log.i("SnbpsProbe", "enroll: no-vin"); return@submit }
        val serial = try { snbpsSerialNumber() } catch (_: Throwable) { "" }
        val identity = SnbpsIdentity(
            authToken = "", tspToken = tsp, serialNumber = serial, deviceId = serial,
        )
        try {
            Log.i("SnbpsProbe", "enroll start deviceNoLen=${serial.length}")
            val secret = SnbpsClient(identity).applySecret()
            Log.i("SnbpsProbe", "applySecret http=${secret.code} body=${secret.body.take(600)}")
            val q = SnbpsClient(identity).querySupportProto(probeVin)
            Log.i("SnbpsProbe", "querySupportProto(no token) http=${q.code} body=${q.body.take(300)}")
        } catch (t: Throwable) {
            Log.i("SnbpsProbe", "enroll failed ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** The debug entry point follows the same selected-vehicle and encrypted-storage rules. */
    fun provisionSnbpsCard(vinOverride: String? = null, authTokenOverride: String? = null) = submit {
        if (!vinOverride.isNullOrBlank() && vinOverride.trim() != snapshot.vehicle?.vin) {
            record("ACTIVATE", "开卡车辆与当前选择不一致")
        } else activate(authTokenOverride?.trim()?.takeIf { it.isNotEmpty() })
    }

    private fun runProbe() {
        val vehicle = snapshot.vehicle
        if (vehicle == null) { Log.i("IngeekProbe", "no-vehicle"); return }
        val local = try { config ?: loadConfig() } catch (_: Throwable) { null }
        if (local == null) { Log.i("IngeekProbe", "no-config"); return }
        val missing = credentials.missing()
        if (missing != null) { Log.i("IngeekProbe", "missing=$missing"); return }
        val device = try { deviceId() } catch (_: Throwable) { null }
        if (device == null) { Log.i("IngeekProbe", "no-device"); return }
        try {
            Log.i("IngeekProbe", "vehicle host=${vehicle.hostName} dk=${vehicle.dkType}/${vehicle.dkVersion} mac=${vehicle.maskedMac()}")
            val tee = Base64.encodeToString(classicRecipientPublicKeyForEnrollment().encoded, Base64.NO_WRAP)
            val cfg = if (local.vin == vehicle.vin) local else local.withVin(vehicle.vin)
            Log.i("IngeekProbe", "start deviceLen=${device.length} tee=${tee.length} vin=${vehicle.maskedVin()} endpoint=${cfg.endpoint.host}")
            val session = provisioningClient.initialize(cfg, device, tee, credentials,
                Build.VERSION.RELEASE, Build.MODEL, Build.BRAND, probeAuth)
            initialized = session
            publish(snapshot.copy(remoteStatusSummary = "00 初始化成功"))
            Log.i("IngeekProbe", "00 ok authLen=${session.authorization.length}")
            val code = provisioningClient.queryStatus(cfg, vehicle.vin, device, credentials, session)
            Log.i("IngeekProbe", "35 status=$code")
            publish(snapshot.copy(remoteStatusSummary = "35 返回状态 $code"))
        } catch (t: Throwable) {
            Log.i("IngeekProbe", "failed ${t.javaClass.simpleName}: ${t.message}")
            publish(snapshot.copy(remoteStatusSummary = "探测失败: ${t.message}"))
        }
    }

    @Synchronized private fun submit(onClosed: () -> Unit = {}, action: () -> Unit) {
        if (closed) onClosed() else worker.execute { if (closed) onClosed() else action() }
    }
    fun currentSnapshot(): KeySnapshot = snapshot
    @Synchronized fun addListener(listener: (KeySnapshot) -> Unit) {
        if (!closed && listeners.add(listener)) dispatch(listener, snapshot)
    }
    fun removeListener(listener: (KeySnapshot) -> Unit) {
        listeners.remove(listener)
    }
    private fun dispatch(listener: (KeySnapshot) -> Unit, value: KeySnapshot) {
        callbacks.execute {
            if (!closed && listener in listeners && value === snapshot) listener(value)
        }
    }
    private fun publish(value: KeySnapshot) {
        val next = value.copy(updatedAtEpochMs = System.currentTimeMillis(),
            autoConnectPaused = autoConnectPaused, backgroundSession = backgroundRelay,
            commandInFlight = pendingBle?.let { it.action != "CONNECT" } == true,
            canSendCommand = relay != null && pendingBle == null &&
                value.link == BleLinkState.AUTHENTICATED && value.canConnectLocally)
        val old = snapshot
        if (old.provisioning != next.provisioning || old.link != next.link || old.blocker != next.blocker)
            diag.log("STATE", "provisioning=${old.provisioning}->${next.provisioning} link=${old.link}->${next.link} blocker=${old.blocker}->${next.blocker}")
        snapshot = next
        listeners.forEach { dispatch(it, next) }
    }
    private fun finishBackgroundHandshake(result: BackgroundConnectResult) {
        val pending = backgroundHandshake ?: return
        backgroundHandshake = null
        pending.complete(result)
    }

    private fun invalidate() {
        session++
        finishBackgroundHandshake(BackgroundConnectResult.CANCELLED)
        val active = relay
        relay = null
        stopAfterCommand = false
        backgroundRelay = false
        probing = false
        usingLegacyCard = false
        if (active != null) {
            active.stop()
            val last = pendingBle
            pendingBle = null
            if (last != null) {
                val detail = if (last.action == "CONNECT") "连接已取消" else "连接已取消，车辆结果未确认"
                publish(snapshot.copy(link = BleLinkState.DISCONNECTED,
                    lastOperation = last.copy(status = KeyOperationStatus.UNKNOWN, detail = detail)))
            }
        }
        link.disconnect()
    }
    fun updateVehicleContext(context: BleVehicleContext?) = submit { selectVehicle(context) }

    /** Restore only an explicitly selected, locally issued key. No network or account tokens. */
    fun restoreOfflineVehicle(accountScope: String? = null) = submit {
        val saved = try { vault.offlineVehicle() } catch (_: Exception) { null }
        selectVehicle(saved?.takeIf { accountScope.isNullOrBlank() || it.accountScope == accountScope }, remember = false)
    }

    private fun selectVehicle(context: BleVehicleContext?, remember: Boolean = true) {
        diag.log("KEY", "updateVehicleContext maskedVin=${context?.maskedVin()}")
        if (context != snapshot.vehicle) {
            autoConnectPaused = false
            cancelPendingCalibration()
            invalidate()
            if (snapshot.vehicle != null && snapshot.vehicle?.accountScope != context?.accountScope) {
                credentials = StatusCredentials(null, null, null)
                initialized = null
            }
            activationBlocked = false
            if (context != null && context.accountScope != DEMO_ACCOUNT_SCOPE) {
                requestedDemo = false
                if (remember) try { vault.rememberVehicle(context) }
                catch (_: Exception) { diag.log("KEY", "offline selection unavailable") }
            }
            refresh(KeySnapshot(vehicle = context, demoSimulation = requestedDemo && context?.accountScope == DEMO_ACCOUNT_SCOPE,
                localConfigLoaded = snapshot.localConfigLoaded, localConfigSummary = snapshot.localConfigSummary,
                deviceIdMasked = snapshot.deviceIdMasked))
        } else refresh(snapshot)
    }

    fun refreshKeyStatus() = submit {
        diag.log("KEY", "refreshKeyStatus")
        refresh(snapshot)
    }

    fun deleteLocalKey() = submit {
        val vehicle = snapshot.vehicle
        if (vehicle == null || vehicle.accountScope == DEMO_ACCOUNT_SCOPE) {
            return@submit record("DELETE", if (vehicle == null) "请先选择车辆" else "演示车辆无法删除钥匙")
        }
        invalidate()
        val time = System.currentTimeMillis()
        val result = try {
            val legacy = legacyCardFile?.takeIf(File::isFile)?.takeIf { file ->
                val card = try { JSONObject(file.readText()) } catch (_: org.json.JSONException) { return@takeIf false }
                card.opt("vin") == vehicle.vin &&
                    (!card.has("accountScope") || card.opt("accountScope") == vehicle.accountScope)
            }
            cancelPendingCalibration()
            val removed = vault.deleteKey(vehicle)
            if (legacy != null) check(legacy.delete())
            if (!removed && legacy == null) {
                KeyOperationRecord("DELETE", "LOCAL", time, KeyOperationStatus.REJECTED, "未找到当前车辆的本表钥匙")
            } else {
                activationBlocked = false
                KeyOperationRecord("DELETE", "LOCAL", time, KeyOperationStatus.VERIFIED, "已清除本表蓝牙钥匙（不影响手机原钥匙）")
            }
        } catch (_: Exception) {
            KeyOperationRecord("DELETE", "LOCAL", time, KeyOperationStatus.REJECTED, "未能清除本表蓝牙钥匙，请核对本地记录")
        }
        refresh(snapshot.copy(link = BleLinkState.DISCONNECTED, probe = null, lastOperation = result,
            remoteStatusSummary = null))
    }

    private fun refresh(base: KeySnapshot, checkedEnvironment: BleEnvironment? = null) {
        val vehicle = base.vehicle
        if (vehicle?.accountScope == DEMO_ACCOUNT_SCOPE) {
            publish(base.copy(blocker = KeyBlocker.MISSING_KEY_MATERIAL, blockerMessage =
                if (base.demoSimulation) "离线演示 · 仅模拟前台探测" else "离线演示 · 模拟探测已关闭"))
            return
        }
        val env = checkedEnvironment ?: environment()
        if (env.bluetooth != base.bluetoothEnabled || env.location != base.locationEnabled || env.missing != base.missingPermissions)
            diag.log("ENV", "bluetooth=${env.bluetooth} location=${env.location} missing=${env.missing}")
        val stored = try { vehicle?.let(vault::status) ?: VaultStatus() } catch (_: Exception) {
            val wasRelaying = relay != null
            invalidate()
            publish(base.copy(link = BleLinkState.DISCONNECTED, issuerVerified = null, localKey = null,
                lastOperation = if (wasRelaying) snapshot.lastOperation else base.lastOperation,
                provisioning = ProvisioningState.OUTCOME_UNKNOWN, blocker = KeyBlocker.MISSING_KEY_MATERIAL,
                blockerMessage = "本表加密仓无法读取，钥匙状态待核对", missingPermissions = env.missing,
                bluetoothEnabled = env.bluetooth, locationEnabled = env.location))
            return
        }
        val provisioning = when {
            stored.provisioning != ProvisioningState.UNKNOWN -> stored.provisioning
            vehicle == null -> ProvisioningState.UNKNOWN
            (activationBlocked || !vehicle.hasBleConfig) && config?.vin != vehicle.vin -> ProvisioningState.MISSING_CONFIG
            else -> ProvisioningState.UNKNOWN
        }
        val blocker = when {
            vehicle == null -> KeyBlocker.NO_VEHICLE_SELECTED
            checkedEnvironment != null && env.blocker != KeyBlocker.NONE -> env.blocker
            activationBlocked && provisioning == ProvisioningState.MISSING_CONFIG -> KeyBlocker.MISSING_PROVISIONING_CONFIG
            env.blocker != KeyBlocker.NONE -> env.blocker
            provisioning == ProvisioningState.MISSING_CONFIG -> KeyBlocker.MISSING_PROVISIONING_CONFIG
            stored.snowball && provisioning == ProvisioningState.LOCAL_MATERIAL_READY -> KeyBlocker.NONE
            activationBlocked && config?.vin == vehicle.vin -> KeyBlocker.VENDOR_SDK_REQUIRED
            provisioning == ProvisioningState.LOCAL_MATERIAL_READY -> KeyBlocker.VENDOR_SDK_REQUIRED
            else -> KeyBlocker.MISSING_KEY_MATERIAL
        }
        val reason = when (blocker) {
            KeyBlocker.NONE -> ""
            KeyBlocker.NO_VEHICLE_SELECTED -> "请先选择车辆"
            KeyBlocker.BLE_NOT_SUPPORTED -> "手表未提供 BLE 功能"
            KeyBlocker.MISSING_PERMISSIONS -> "前台探测需要运行时权限"
            KeyBlocker.BLUETOOTH_DISABLED -> "请打开蓝牙"
            KeyBlocker.LOCATION_DISABLED -> "请打开系统定位以扫描附近设备"
            KeyBlocker.MISSING_PROVISIONING_CONFIG -> "缺少受邀钥匙开通服务配置或厂商 SDK"
            KeyBlocker.VENDOR_SDK_REQUIRED -> if (provisioning == ProvisioningState.LOCAL_MATERIAL_READY)
                "已有本机材料，等待厂商认证接口" else "已加载配置，开通需要本表的厂商领钥接口"
            else -> if (provisioning == ProvisioningState.OUTCOME_UNKNOWN) "上次开通结果待对账" else "本表缺少有效钥匙材料"
        }
        val active = relay != null || base.link in setOf(BleLinkState.AUTHENTICATED, BleLinkState.AUTHENTICATING)
        val usable = (stored.provisioning == ProvisioningState.LOCAL_MATERIAL_READY &&
            (!backgroundRelay || (stored.snowball && stored.issuerVerified == true && stored.passive))) ||
            (usingLegacyCard && stored.provisioning == ProvisioningState.UNKNOWN)
        val next = if (active && (!usable || env.blocker != KeyBlocker.NONE)) {
            invalidate()
            base.copy(link = BleLinkState.DISCONNECTED, lastOperation = snapshot.lastOperation)
        } else base
        publish(next.copy(provisioning = provisioning, passiveModeEnabled = stored.passive, issuerVerified = stored.issuerVerified,
            localKey = stored.localKey,
            missingPermissions = env.missing, bluetoothEnabled = env.bluetooth, locationEnabled = env.location,
            blocker = blocker, blockerMessage = reason))
    }

    fun activateInvitedKey() = submit { activate() }

    private fun activate(tokenOverride: String? = null) {
        val vehicle = snapshot.vehicle
        if (vehicle == null || vehicle.accountScope == DEMO_ACCOUNT_SCOPE) {
            return record("ACTIVATE", if (vehicle == null) "请先选择车辆" else "离线演示无法开通钥匙")
        }
        if (relay != null) return record("ACTIVATE", "请先结束当前蓝牙操作")
        refresh(snapshot)
        when (snapshot.provisioning) {
            ProvisioningState.OUTCOME_UNKNOWN -> return record("ACTIVATE", "上次开通结果待对账")
            ProvisioningState.LOCAL_MATERIAL_READY, ProvisioningState.EXPIRED, ProvisioningState.REVOKED ->
                return record("ACTIVATE", "本表已有钥匙记录，请先核对现有钥匙")
            else -> Unit
        }
        if (credentials.sdkToken.isNullOrBlank() || vehicle.vin.length != 17) {
            activationBlocked = true
            publish(snapshot.copy(provisioning = ProvisioningState.MISSING_CONFIG))
            return record("ACTIVATE", "请先登录并确认车辆识别码", KeyBlocker.MISSING_PROVISIONING_CONFIG)
        }
        invalidate()
        activationBlocked = false
        val submitted = KeyOperationRecord("ACTIVATE", "SNBPS", System.currentTimeMillis(),
            KeyOperationStatus.SUBMITTED, "正在向签发服务申请钥匙")
        publish(snapshot.copy(provisioning = ProvisioningState.PROVISIONING, link = BleLinkState.IDLE,
            blocker = KeyBlocker.NONE, blockerMessage = "", lastOperation = submitted, remoteStatusSummary = null))
        var pending: String? = null
        try {
            val token = tokenOverride ?: snbpsAuthToken(vehicle.accountScope).orEmpty()
            val serial = snbpsSerialNumber()
            require(serial.isNotBlank())
            val issued = issueCard(vehicle, credentials, token, serial) {
                // From key/apply onwards a timeout may leave a real key on the server.
                check(!closed)
                pending = vault.beginProvisioning(vehicle)
            }
            // SNBPS supplies no independent expiry in the issue response. The applet and vehicle
            // still enforce the card's own validity. Only a CMAC-verified issuance reaches here.
            vault.saveSnowballCard(vehicle, requireNotNull(pending), issued.cardJsonWithDKey, issued.cardId,
                deviceId = issued.deviceId, calibrationHex = issued.calibrationHex)
            (issued.refreshedAuthToken ?: tokenOverride)?.let {
                try { cacheSnbpsAuthToken(vehicle.accountScope, it) }
                catch (_: Exception) { diag.log("SNBPS", "token cache failed") }
            }
            val detail = "蓝牙钥匙已保存到本表加密仓"
            refresh(snapshot.copy(lastOperation = submitted.copy(status = KeyOperationStatus.VERIFIED, detail = detail),
                remoteStatusSummary = detail))
        } catch (failure: Exception) {
            val response = failure as? SnbpsProvisionException
            val stage = response?.stage
            if (response != null && stage == "apply" && response.httpCode in 200..299 &&
                response.businessCode.isNotBlank() && response.businessCode != "200") {
                // Only a definite rejection before issuance can safely clear the pending record.
                pending?.let { id ->
                    try {
                        vault.reconcileRejected(vehicle, id)
                        pending = null
                    } catch (_: Exception) { diag.log("SNBPS", "reconciliation failed") }
                }
            }
            diag.log("SNBPS", "issuance failed stage=$stage type=${failure.javaClass.simpleName}")
            val detail = when {
                pending != null -> "开通未完成，请先核对服务端钥匙状态"
                stage == "auth" -> "钥匙服务登录失败，请重新登录"
                else -> "蓝牙钥匙开通失败，请检查账号和网络"
            }
            refresh(snapshot.copy(lastOperation = submitted.copy(status = KeyOperationStatus.REJECTED, detail = detail),
                remoteStatusSummary = detail))
        }
    }

    fun startProbeOrConnect() = submit {
        diag.log("KEY", "startProbeOrConnect source=manual")
        val vehicle = snapshot.vehicle ?: return@submit refresh(snapshot)
        if (relay != null || probing) return@submit
        invalidate()
        if (vehicle.accountScope == DEMO_ACCOUNT_SCOPE) {
            if (!snapshot.demoSimulation) return@submit refresh(snapshot)
            val result = BleProbeResult("演示设备", null, -57, "UNKNOWN", listOf(SERVICE_CLASSIC_FFF0.toString()),
                true, true, true, false, System.currentTimeMillis(), "离线演示 · 模拟服务发现")
            publish(snapshot.copy(link = BleLinkState.DISCONNECTED, probe = result))
            return@submit
        }
        val env = environment()
        refresh(snapshot.copy(link = BleLinkState.IDLE, probe = null), env)
        if (env.blocker != KeyBlocker.NONE) return@submit
        val token = session
        probing = true
        link.start(vehicle) { event ->
            submit {
                if (token == session) {
                    if (event.state == BleLinkState.DISCONNECTED) probing = false
                    refresh(snapshot.copy(link = event.state, probe = event.result))
                }
            }
        }
    }
    fun disconnect() = submit {
        diag.log("KEY", "disconnect source=manual link=${snapshot.link}")
        autoConnectPaused = true
        invalidate()
        refresh(snapshot.copy(link = BleLinkState.DISCONNECTED))
    }

    private fun record(action: String, detail: String, blocker: KeyBlocker = snapshot.blocker) {
        if (startingBackground) return
        val demo = snapshot.vehicle?.accountScope == DEMO_ACCOUNT_SCOPE
        publish(snapshot.copy(blocker = blocker, blockerMessage = detail, lastOperation = KeyOperationRecord(
            action, if (demo) "DEMO" else "BLE", System.currentTimeMillis(), KeyOperationStatus.REJECTED, detail)))
    }
    /** Authenticate the local card without issuing a vehicle command. */
    fun connectBleKey() = submit { autoConnectPaused = false; performLocal(null) }
    fun perform(action: KeyAction) = submit { autoConnectPaused = false; performLocal(action) }

    /** Resolve exactly once, even when rapid link transitions coalesce into one listener snapshot. */
    fun connectInBackground(expected: BleVehicleContext, stillValid: () -> Boolean = { true }):
        CompletableFuture<BackgroundConnectResult> {
        val result = CompletableFuture<BackgroundConnectResult>()
        val requested = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - requested) / 1_000_000L
        fun reject(reason: String) {
            diag.log("KEY", "connect rejected source=auto reason=$reason link=${snapshot.link} elapsedMs=${elapsedMs()}")
        }
        fun valid(): Boolean {
            if (stillValid()) return true
            reject("expired_request")
            return false
        }
        submit(onClosed = { result.complete(BackgroundConnectResult.CANCELLED) }) {
            try {
                val rejected = when {
                    snapshot.vehicle != expected -> "vehicle_mismatch"
                    relay != null || probing -> "link_busy"
                    autoConnectPaused -> "auto_paused"
                    !snapshot.passiveModeEnabled -> "passive_disabled"
                    !snapshot.canConnectLocally -> "cannot_connect_locally"
                    else -> null
                }
                if (rejected != null) return@submit reject(rejected)
                if (!valid()) return@submit
                startingBackground = true
                performLocal(null, automatic = true, stillValid = ::valid, handshake = result)
            } catch (_: Exception) {
                reject("preparation_failed")
            } finally {
                startingBackground = false
                if (backgroundHandshake !== result) result.complete(BackgroundConnectResult.CANCELLED)
            }
        }
        return result
    }

    /** Notification stop pauses reconnection until the next explicit connection or vehicle selection. */
    fun pauseBackground(expected: BleVehicleContext) = submit {
        if (snapshot.vehicle == expected) {
            autoConnectPaused = true
            publish(snapshot)
            releaseBackground()
        }
    }

    fun stopBackgroundConnection() = submit { releaseBackground() }

    private fun releaseBackground() {
        if (backgroundRelay && pendingBle != null) stopAfterCommand = true
        else if (backgroundRelay) {
            invalidate()
            refresh(snapshot.copy(link = BleLinkState.DISCONNECTED))
        }
    }

    fun readConnectedRssi(receive: (Int) -> Unit) = submit {
        val active = relay ?: return@submit
        if (!snapshot.canSendCommand) return@submit
        active.readRssi { rssi ->
            callbacks.execute { if (!closed && snapshot.canSendCommand && relay === active) receive(rssi) }
        }
    }

    /** Never reconnect a stale automatic command, or send it to a newly selected vehicle. */
    fun performForVehicle(expected: BleVehicleContext, action: KeyAction, requireConnected: Boolean,
                          automatic: Boolean = false, stillValid: () -> Boolean = { true }) {
        val original = relay
        submit {
            if (snapshot.vehicle != expected || !snapshot.canConnectLocally || !stillValid()) return@submit
            if ((automatic || requireConnected) && (relay !== original || !snapshot.canSendCommand)) return@submit
            performLocal(action, seconds = 25, automatic = automatic,
                stillValid = { snapshot.canConnectLocally && stillValid() })
        }
    }

    private fun performLocal(action: KeyAction?, requestedMac: String? = null, suppliedCard: String? = null,
                             seconds: Long = 180, selfTest: Boolean = false, debug: Boolean = false,
                             automatic: Boolean = false, stillValid: () -> Boolean = { true },
                             handshake: CompletableFuture<BackgroundConnectResult>? = null) {
        val background = automatic && action == null
        val operation = action?.name ?: "CONNECT"
        if (probing) return record(operation, "正在探测车辆")
        val vehicle = snapshot.vehicle ?: return record(operation, "请先选择车辆", KeyBlocker.NO_VEHICLE_SELECTED)
        if (vehicle.accountScope == DEMO_ACCOUNT_SCOPE) {
            return record(operation, "离线演示无法连接蓝牙钥匙或发送车辆指令", KeyBlocker.NOT_AUTHENTICATED)
        }
        val existing = relay
        if (existing != null && (action == null || debug || pendingBle != null ||
                snapshot.link != BleLinkState.AUTHENTICATED)) {
            return record(operation, "已有蓝牙操作正在进行")
        }
        val env = environment()
        refresh(snapshot, env)
        if (background && (!snapshot.passiveModeEnabled || !snapshot.canConnectLocally)) return
        if (!stillValid()) return
        if (env.blocker != KeyBlocker.NONE) return record(operation, snapshot.blockerMessage, env.blocker)
        if (snapshot.provisioning == ProvisioningState.LOCAL_MATERIAL_READY &&
            snapshot.blocker == KeyBlocker.VENDOR_SDK_REQUIRED) {
            return record(operation, "当前钥匙需要厂商认证接口", KeyBlocker.NOT_AUTHENTICATED)
        }
        val mac = normalizeMac(vehicle.bleMac)
        if (mac == null || (requestedMac != null && normalizeMac(requestedMac) != mac)) {
            return record(operation, "请确认当前车辆的蓝牙地址", KeyBlocker.MISSING_PROVISIONING_CONFIG)
        }
        if (snapshot.provisioning in setOf(ProvisioningState.EXPIRED, ProvisioningState.REVOKED,
                ProvisioningState.OUTCOME_UNKNOWN, ProvisioningState.PROVISIONING)) {
            return record(operation, "当前钥匙状态不可用", KeyBlocker.MISSING_KEY_MATERIAL)
        }
        if (existing != null && action != null) {
            // refresh() can invalidate a session. Never retry a command on a replacement link.
            val request = KeyOperationRecord(operation, "BLE", System.currentTimeMillis(),
                KeyOperationStatus.SUBMITTED, "正在等待车辆确认")
            pendingBle = request
            if (existing !== relay || !existing.sendAction(action, automatic)) {
                pendingBle = null
                return record(operation, "蓝牙钥匙连接不可用", KeyBlocker.NOT_AUTHENTICATED)
            }
            diag.log("HCE_RELAY", "sendAction action=$operation source=${triggerSource(automatic)}")
            if (pendingBle === request) {
                publish(snapshot.copy(blocker = KeyBlocker.NONE, blockerMessage = "", lastOperation = request))
            }
            return
        }
        var legacy = false
        val card = try {
            vault.snowballCardJson(vehicle) ?: if (snapshot.provisioning != ProvisioningState.LOCAL_MATERIAL_READY &&
                vault.allowsLegacyCard()) {
                legacy = true
                (suppliedCard ?: legacyCard())?.takeIf { json ->
                    val item = JSONObject(json)
                    (!item.has("vin") || item.getString("vin") == vehicle.vin) &&
                        (!item.has("accountScope") || item.getString("accountScope") == vehicle.accountScope) &&
                        !(item.opt("dKey") as? String).isNullOrBlank()
                }
            } else null
        } catch (_: Exception) {
            return record(operation, "无法读取本表钥匙", KeyBlocker.MISSING_KEY_MATERIAL)
        }
        if (card.isNullOrBlank()) return record(operation, "本表缺少可认证的蓝牙钥匙", KeyBlocker.NOT_AUTHENTICATED)

        invalidate()
        val token = session
        val submitted = KeyOperationRecord(operation, "BLE", System.currentTimeMillis(),
            KeyOperationStatus.SUBMITTED, "正在连接车辆")
        try {
            val relayDeviceId = vault.snowballDeviceId(vehicle) { source, length ->
                diag.log("HCE_RELAY", "deviceId source=$source len=$length")
            }
            val calibration = if (legacy) "" else calibrationFor(vehicle)
            if (!stillValid()) return
            val active = newHceRelay(card, selfTest, action, relayDeviceId.orEmpty(), calibration)
            relay = active
            backgroundRelay = background
            backgroundHandshake = handshake
            pendingBle = submitted.takeUnless { background }
            usingLegacyCard = legacy
            active.onLink = { state ->
                submit {
                    if (session != token || relay !== active || state == snapshot.link) return@submit
                    if (state == BleLinkState.AUTHENTICATED)
                        finishBackgroundHandshake(BackgroundConnectResult.AUTHENTICATED)
                    if (action == null && state == BleLinkState.AUTHENTICATED && pendingBle === submitted) {
                        pendingBle = null
                        publish(snapshot.copy(link = state, lastOperation = submitted.copy(
                            status = KeyOperationStatus.VERIFIED, detail = "蓝牙钥匙已认证")))
                    } else publish(snapshot.copy(link = state))
                }
            }
            active.onOutcome = { success, detail ->
                submit {
                    if (session != token || relay !== active) return@submit
                    val keepConnected = !stopAfterCommand && action == null && (detail == "vehicle-acked" || detail == "vehicle-rejected")
                    if (stopAfterCommand) {
                        stopAfterCommand = false
                        active.stop()
                    }
                    if (!keepConnected) {
                        val cancelled = !active.gattAttempted || detail == "cancelled" ||
                            detail == "replaced" || detail == "request-expired"
                        finishBackgroundHandshake(if (cancelled) BackgroundConnectResult.CANCELLED
                            else BackgroundConnectResult.FAILED)
                        relay = null
                        backgroundRelay = false
                        usingLegacyCard = false
                    }
                    val pending = pendingBle
                    if (pending == null) {
                        // Expiry while idle must not replace the last vehicle receipt.
                        if (!keepConnected) {
                            publish(snapshot.copy(link = BleLinkState.DISCONNECTED))
                        }
                        return@submit
                    }
                    pendingBle = null
                    val status = when {
                        success -> KeyOperationStatus.VEHICLE_ACKED
                        pending.action == "CONNECT" -> KeyOperationStatus.REJECTED
                        detail in setOf("disconnected", "window-exhausted", "vehicle-idle") || detail.startsWith("write-timeout") ->
                            KeyOperationStatus.UNKNOWN
                        else -> KeyOperationStatus.REJECTED
                    }
                    val message = when (status) {
                        KeyOperationStatus.VEHICLE_ACKED -> "车辆已确认操作"
                        KeyOperationStatus.UNKNOWN -> "未收到车辆确认，请核对车辆状态"
                        else -> if (detail == "auth-timeout(no-8080)") {
                            "车端未发起认证（未收到 8080），请核对钥匙有效性"
                        } else if (detail == "vehicle-rejected") {
                            "车辆拒绝了操作"
                        } else {
                            "蓝牙操作失败（$detail）"
                        }
                    }
                    if (debug) notifyUser(message)
                    publish(snapshot.copy(link = if (keepConnected) snapshot.link else BleLinkState.DISCONNECTED,
                        lastOperation = pending.copy(status = status, detail = message),
                        remoteStatusSummary = if (debug) message else snapshot.remoteStatusSummary))
                }
            }
            active.onLog = { text ->
                submit { if (session == token) callbacks.execute { if (!closed) onRelayLog?.invoke(text) } }
            }
            publish(snapshot.copy(link = BleLinkState.CONNECTING, blocker = KeyBlocker.NONE,
                blockerMessage = "", lastOperation = if (background) snapshot.lastOperation else submitted, probe = null))
            if (debug) notifyUser("联调已开始，请靠近车门等待")
            val address = mac.chunked(2).joinToString(":")
            diag.log("HCE_RELAY", "start action=$operation source=${triggerSource(automatic)}")
            if (background) active.startBackground(address) {
                !closed && relay === active && !snapshot.autoConnectPaused && snapshot.passiveModeEnabled && stillValid()
            } else active.start(address, seconds)
        } catch (_: Exception) {
            invalidate()
            publish(snapshot.copy(link = BleLinkState.DISCONNECTED,
                lastOperation = if (background) snapshot.lastOperation else
                    submitted.copy(status = KeyOperationStatus.REJECTED, detail = "蓝牙连接启动失败")))
        }
    }
    fun setPassiveMode(enabled: Boolean) = submit {
        diag.log("KEY", "setPassiveMode $enabled")
        val vehicle = snapshot.vehicle ?: return@submit refresh(snapshot)
        if (vehicle.accountScope == DEMO_ACCOUNT_SCOPE) {
            publish(snapshot.copy(passiveModeEnabled = enabled, blockerMessage = "离线演示 · 后台发现尚未启用"))
        } else {
            try { vault.setPassive(vehicle, enabled) } catch (_: Exception) {
                publish(snapshot.copy(blockerMessage = "本表加密仓无法保存感应偏好"))
                return@submit
            }
            if (enabled) autoConnectPaused = false
            refresh(snapshot.copy(passiveModeEnabled = enabled))
        }
    }
    fun setDemoSimulation(enabled: Boolean) = submit {
        diag.log("KEY", "setDemoSimulation $enabled")
        val vehicle = snapshot.vehicle
        if (vehicle != null && vehicle.accountScope != DEMO_ACCOUNT_SCOPE) return@submit
        requestedDemo = enabled
        if (vehicle != null && enabled != snapshot.demoSimulation) {
            invalidate()
            refresh(KeySnapshot(vehicle = vehicle, demoSimulation = enabled, localConfigLoaded = snapshot.localConfigLoaded,
                localConfigSummary = snapshot.localConfigSummary, deviceIdMasked = snapshot.deviceIdMasked))
        }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        listeners.clear()
        worker.execute {
            cancelPendingCalibration()
            credentials = StatusCredentials(null, null, null)
            initialized = null
            config = null
            invalidate()
            link.close()
        }
        (worker as? ExecutorService)?.shutdown()
        (calibrationWorker as? ExecutorService)?.shutdownNow()
    }
}
