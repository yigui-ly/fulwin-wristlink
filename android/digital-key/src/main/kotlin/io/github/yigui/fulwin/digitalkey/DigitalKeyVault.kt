package io.github.yigui.fulwin.digitalkey

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class VaultStatus(val provisioning: ProvisioningState = ProvisioningState.UNKNOWN, val passive: Boolean = false,
                       val issuerVerified: Boolean? = null, val snowball: Boolean = false,
                       val localKey: LocalKeySummary? = null)
internal interface KeyStoreView {
    fun rememberVehicle(vehicle: BleVehicleContext) = Unit
    fun offlineVehicle(): BleVehicleContext? = null
    fun status(vehicle: BleVehicleContext): VaultStatus
    fun deleteKey(vehicle: BleVehicleContext): Boolean = error("Vault unavailable")
    fun setPassive(vehicle: BleVehicleContext, enabled: Boolean)
    fun snowballCardJson(vehicle: BleVehicleContext): String? = null
    fun calibrationHex(vehicle: BleVehicleContext): String? = null
    fun saveCalibration(vehicle: BleVehicleContext, calibrationHex: String) = Unit
    fun snowballDeviceId(vehicle: BleVehicleContext, onResolved: (String, Int) -> Unit = { _, _ -> }): String? = null
    fun allowsLegacyCard(): Boolean = false
    fun beginProvisioning(vehicle: BleVehicleContext): String = error("Vault unavailable")
    fun reconcileRejected(vehicle: BleVehicleContext, operationId: String): Unit = error("Vault unavailable")
    fun saveSnowballCard(vehicle: BleVehicleContext, operationId: String, cardJsonWithDKey: String,
                         metadata: String, validFrom: Long = System.currentTimeMillis(),
                         expires: Long = Long.MAX_VALUE, issuerVerified: Boolean = true,
                         deviceId: String = "", calibrationHex: String = ""): Unit = error("Vault unavailable")
}

/** Single-process store. All instances serialize complete read/modify/write transactions. */
class DigitalKeyVault(
    context: Context, private val alias: String = "wristlink.digitalkey.v1",
    directory: File = context.noBackupFilesDir
) : KeyStoreView {
    private companion object { val lock = Any() }
    private val vault = AtomicFile(File(directory, "digital_key_vault.enc"))

    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Digital key vault key unavailable" }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    private fun read(): JSONObject {
        val bytes = try { vault.openRead().use { it.readBytes() } } catch (e: FileNotFoundException) {
            if (vault.baseFile.exists() || File(vault.baseFile.path + ".bak").exists()) throw e
            return JSONObject()
        }
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }

    private fun write(root: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        val encrypted = cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8))
        val out = vault.startWrite()
        try {
            out.write(cipher.iv)
            out.write(encrypted)
            out.fd.sync()
            vault.finishWrite(out)
        } catch (error: Throwable) {
            vault.failWrite(out)
            throw error
        }
    }

    fun deviceFingerprint(): String = synchronized(lock) {
        val root = read()
        if (root.has("identity")) root.getString("identity")
        else UUID.randomUUID().toString().also { write(root.put("identity", it)) }
    }
    fun maskedFingerprint() = mask(deviceFingerprint())

    internal fun cachedConfig(): String? = synchronized(lock) {
        read().opt("bleConfig") as? String
    }

    internal fun cacheConfig(config: String) = synchronized(lock) {
        val root = read()
        if (root.opt("bleConfig") != config) write(root.put("bleConfig", config))
    }

    /** SNBPS ES256 device token obtained from the official app; bearer credential, expires. */
    internal fun snbpsAuthToken(scope: String): String? = synchronized(lock) {
        read().snbpsAuthToken(scope)
    }

    internal fun cacheSnbpsAuthToken(scope: String, token: String) = synchronized(lock) {
        val root = read()
        val tokens = root.optJSONObject("snbpsTokens") ?: JSONObject()
        if (tokens.opt(scope) != token) {
            root.remove("snbpsAuthToken")
            write(root.put("snbpsTokens", tokens.put(scope, token)))
        }
    }

    /** Stable per-install identifier used as the SNBPS serial number and device id. */
    internal fun snbpsSerialNumber(): String = synchronized(lock) {
        val root = read()
        (root.opt("snbpsSerial") as? String)?.let { return@synchronized it }
        val fresh = (1..32).map { "0123456789abcdefghijklmnopqrstuvwxyz"[(Math.random() * 36).toInt()] }
            .joinToString("")
        write(root.put("snbpsSerial", fresh))
        fresh
    }

    private fun record(root: JSONObject, vehicle: BleVehicleContext): JSONObject? =
        root.optJSONObject("accounts")?.optJSONObject(vehicle.accountScope)?.optJSONObject(vehicle.vin)

    private fun change(vehicle: BleVehicleContext, edit: (JSONObject) -> Unit) = synchronized(lock) {
        val root = read()
        fun child(parent: JSONObject, name: String): JSONObject =
            parent.optJSONObject(name) ?: JSONObject().also { parent.put(name, it) }
        edit(child(child(child(root, "accounts"), vehicle.accountScope), vehicle.vin))
        write(root)
    }

    override fun status(vehicle: BleVehicleContext): VaultStatus = synchronized(lock) {
        record(read(), vehicle)?.vaultStatus() ?: VaultStatus()
    }

    // Keep the last selection inside the existing encrypted vault. Never guess among accounts.
    override fun rememberVehicle(vehicle: BleVehicleContext) = synchronized(lock) {
        val root = read()
        val selection = JSONObject().put("scope", vehicle.accountScope).put("vin", vehicle.vin)
            .put("mac", normalizeMac(vehicle.bleMac)).put("model", vehicle.vehicleName)
        if (root.optJSONObject("selection")?.toString() != selection.toString()) {
            write(root.put("selection", selection))
        }
    }

    override fun offlineVehicle(): BleVehicleContext? = synchronized(lock) { read().offlineVehicle() }

    fun localKeySummary(vehicle: BleVehicleContext): LocalKeySummary? = synchronized(lock) {
        record(read(), vehicle)?.localKeySummary()
    }

    override fun deleteKey(vehicle: BleVehicleContext): Boolean = synchronized(lock) {
        val root = read()
        if (!root.removeKeyRecord(vehicle)) return@synchronized false
        write(root)
        true
    }

    override fun saveSnowballCard(vehicle: BleVehicleContext, operationId: String, cardJsonWithDKey: String,
                                  metadata: String, validFrom: Long, expires: Long, issuerVerified: Boolean,
                                  deviceId: String, calibrationHex: String) =
        change(vehicle) {
            it.storeSnowball(operationId, cardJsonWithDKey, metadata, validFrom, expires, issuerVerified,
                deviceId, calibrationHex)
        }

    override fun calibrationHex(vehicle: BleVehicleContext): String? = synchronized(lock) {
        record(read(), vehicle)?.calibrationHex()
    }

    override fun saveCalibration(vehicle: BleVehicleContext, calibrationHex: String) =
        change(vehicle) { it.storeCalibration(calibrationHex) }

    override fun snowballCardJson(vehicle: BleVehicleContext): String? = synchronized(lock) {
        record(read(), vehicle)?.snowballJson()
    }

    override fun snowballDeviceId(vehicle: BleVehicleContext, onResolved: (String, Int) -> Unit): String? = synchronized(lock) {
        val root = read()
        record(root, vehicle).snowballDeviceId({ root.snbpsAuthToken(vehicle.accountScope) }, ::snbpsSerialNumber, onResolved)
    }

    override fun allowsLegacyCard(): Boolean = synchronized(lock) { read().allowsLegacySnowball() }

    internal fun importMaterial(material: ValidatedKeyMaterial) = change(material.vehicle) {
        val claims = material.claims
        val time = System.currentTimeMillis()
        if (time !in claims.validFromMs until claims.expiresMs) throw ImportRejected("钥匙不在有效期内")
        if (it.has("pending")) throw ImportRejected("上次开通结果待对账")
        val wrapped = Base64.getEncoder().encodeToString(material.carrier)
        if (it.has("material") && it.optString("material") != wrapped) throw ImportRejected("本表已有其他材料")
        it.put("material", wrapped).put("validFrom", claims.validFromMs).put("expires", claims.expiresMs)
            .put("issuerVerified", claims.issuerVerified).put("metadata", claims.keyId)
    }
    override fun setPassive(vehicle: BleVehicleContext, enabled: Boolean) = change(vehicle) { it.put("passive", enabled) }

    /** Persist before contacting a provider. A pending operation requires explicit reconciliation. */
    override fun beginProvisioning(vehicle: BleVehicleContext): String {
        val id = UUID.randomUUID().toString()
        change(vehicle) {
            check(!it.has("pending") && !it.has("material"))
            it.put("pending", id).put("submittedAt", System.currentTimeMillis())
        }
        return id
    }
    fun pendingOperation(vehicle: BleVehicleContext): String? = synchronized(lock) {
        record(read(), vehicle)?.takeIf { it.has("pending") }?.getString("pending")
    }
    fun completeProvisioning(vehicle: BleVehicleContext, operationId: String, material: ByteArray,
                             metadata: String, expiresAtEpochMs: Long?) = change(vehicle) {
        require(it.getString("pending") == operationId && material.isNotEmpty())
        it.put("material", Base64.getEncoder().encodeToString(material)).put("metadata", metadata)
        it.put("expires", expiresAtEpochMs)
        it.remove("pending")
        it.remove("submittedAt")
    }
    override fun reconcileRejected(vehicle: BleVehicleContext, operationId: String) = change(vehicle) {
        require(it.getString("pending") == operationId)
        it.remove("pending")
        it.remove("submittedAt")
    }
    fun material(vehicle: BleVehicleContext): ByteArray? = synchronized(lock) {
        if (status(vehicle).provisioning != ProvisioningState.LOCAL_MATERIAL_READY) null
        else Base64.getDecoder().decode(record(read(), vehicle)!!.getString("material"))
    }
    fun metadata(vehicle: BleVehicleContext): String? = synchronized(lock) {
        record(read(), vehicle)?.takeIf { it.has("metadata") }?.getString("metadata")
    }
}

internal fun JSONObject.offlineVehicle(): BleVehicleContext? {
    val selected = optJSONObject("selection") ?: return null
    val account = selected.optString("scope").takeIf { it.isNotBlank() && it != WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE } ?: return null
    val vin = selected.optString("vin").takeIf(String::isNotBlank) ?: return null
    val mac = normalizeMac(selected.optString("mac")) ?: return null
    val status = optJSONObject("accounts")?.optJSONObject(account)?.optJSONObject(vin)?.vaultStatus() ?: return null
    if (!status.snowball || status.issuerVerified != true || status.provisioning != ProvisioningState.LOCAL_MATERIAL_READY) return null
    return BleVehicleContext(account, vin, selected.optString("model"), bleMac = mac, hasBleConfig = true)
}

internal fun JSONObject.removeKeyRecord(vehicle: BleVehicleContext): Boolean {
    val vehicles = optJSONObject("accounts")?.optJSONObject(vehicle.accountScope) ?: return false
    // A pending issuance may already exist on the server. Only reconciliation can clear it.
    check(vehicles.optJSONObject(vehicle.vin)?.has("pending") != true)
    return vehicles.remove(vehicle.vin) != null
}

internal fun JSONObject.localKeySummary(): LocalKeySummary? {
    if (isNull("material")) return null
    return LocalKeySummary(
        cardId = (opt("metadata") as? String)?.takeIf { it.isNotBlank() } ?: "—",
        validFromMs = opt("validFrom")?.toString()?.toLongOrNull(),
        // Issuance uses Long.MAX_VALUE when the issuer supplied no expiry.
        expiresMs = opt("expires")?.toString()?.toLongOrNull()?.takeUnless { it == Long.MAX_VALUE },
        issuerVerified = opt("issuerVerified") as? Boolean,
        source = if (optString("format") == "snowball") "snowball" else "classic"
    )
}

internal fun JSONObject.vaultStatus(now: Long = System.currentTimeMillis()): VaultStatus {
    val provisioning = when {
        has("pending") -> ProvisioningState.OUTCOME_UNKNOWN
        optLong("validFrom", 0) > now -> ProvisioningState.UNKNOWN
        has("expires") && getLong("expires") <= now -> ProvisioningState.EXPIRED
        has("material") && has("validFrom") && has("expires") && opt("issuerVerified") is Boolean ->
            ProvisioningState.LOCAL_MATERIAL_READY
        else -> ProvisioningState.UNKNOWN
    }
    return VaultStatus(provisioning, optBoolean("passive", optString("format") == "snowball"), opt("issuerVerified") as? Boolean,
        optString("format") == "snowball", localKeySummary())
}

internal fun JSONObject.calibrationHex(): String? = SnowballWire.validCalibration(opt("calibration") as? String)

internal fun JSONObject.storeCalibration(hex: String) {
    require(optString("format") == "snowball" && !isNull("material") && !has("pending"))
    put("calibration", requireNotNull(SnowballWire.validCalibration(hex)))
}

internal fun JSONObject.storeSnowball(operationId: String, json: String, metadata: String,
                                     validFrom: Long, expires: Long, issuerVerified: Boolean, deviceId: String = "",
                                     calibrationHex: String = "") {
    require(getString("pending") == operationId && !has("material"))
    require(validFrom < expires)
    require(!(JSONObject(json).opt("dKey") as? String).isNullOrBlank())
    put("format", "snowball")
    put("deviceId", deviceId)
    put("calibration", SnowballWire.validCalibration(calibrationHex).orEmpty())
    put("material", Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8)))
    put("metadata", metadata).put("validFrom", validFrom).put("expires", expires)
    put("issuerVerified", issuerVerified)
    remove("pending")
    remove("submittedAt")
}

// Older vaults stored a single token. Reading it must not assign it to the current account.
internal fun JSONObject.snbpsAuthToken(scope: String): String? =
    (optJSONObject("snbpsTokens")?.opt(scope) as? String)?.takeIf { it.isNotBlank() }
        ?: (opt("snbpsAuthToken") as? String)?.takeIf { it.isNotBlank() }

// A refreshed account token can identify a different device. Prefer the ID used to issue this card.
internal fun JSONObject?.snowballDeviceId(
    authToken: () -> String?, serialNumber: () -> String, onResolved: (String, Int) -> Unit = { _, _ -> }
): String? {
    fun resolved(source: String, value: String?) =
        value?.takeIf { it.isNotBlank() }?.also { onResolved(source, it.length) }
    return resolved("card", this?.opt("deviceId") as? String)
        ?: resolved("jwt", authToken()?.let { SnbpsIdentity.jwtClaim(it, "deviceId") })
        ?: resolved("serial", serialNumber())
}

internal fun JSONObject.snowballJson(): String? {
    val status = vaultStatus()
    if (!status.snowball || status.provisioning != ProvisioningState.LOCAL_MATERIAL_READY) return null
    return String(Base64.getDecoder().decode(getString("material")), Charsets.UTF_8)
}

// A legacy file has no reliable owner. Never use it to bypass another account's card or pending operation.
internal fun JSONObject.allowsLegacySnowball(): Boolean {
    val accounts = optJSONObject("accounts") ?: return true
    for (scope in accounts.keys()) {
        val vehicles = accounts.getJSONObject(scope)
        for (vin in vehicles.keys()) {
            val item = vehicles.getJSONObject(vin)
            if (item.has("material") || item.has("pending")) return false
        }
    }
    return true
}
